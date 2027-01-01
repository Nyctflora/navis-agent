package dev.navis.agent

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.AppLaunch
import dev.navis.agent.planner.CloudMultiModelPlanner
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.providers.*
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchToolsTest {
    private val weather = InstalledAppInfo("com.miui.weather2", "天气")
    private val wechat = InstalledAppInfo("com.tencent.mm", "WeChat")
    private val books = InstalledAppInfo("com.tencent.weread", "微信读书")

    private fun launchInput(text: String, apps: List<InstalledAppInfo>): PlannerInput {
        val screen = ObservationSnapshot("home", 0L, "dev.navis.agent", windowId = 1,
            displayWidth = 900, displayHeight = 2000, nodes = emptyList())
        return PlannerInput(TaskGoal("open", "Open", text, apps.map { it.packageName }.toSet()),
            screen, emptyMap(), emptyMap(), emptyList(), 8, 20_000)
    }

    @Test
    fun chatRequestUsesTheSearchEntryInsteadOfAStaticLabel() = runBlocking {
        val qq = InstalledAppInfo("com.tencent.mobileqq", "QQ")
        val apps = listOf(weather, wechat, qq)
        val input = launchInput("帮我打开QQ，切换到晴岚的聊天界面", apps)
        val planner = toolPlanner() { apps }
        val launch = planner.proposeNext(input) as PlannerOutput.ProposeAction
        assertEquals(AgentAction.OpenApp(qq.packageName), launch.action)
        val page = input.observation.copy(packageName = qq.packageName, nodes = listOf(
            UiNode("label", "Text", "TextView", text = "晴岚", bounds = UiBounds(20, 400, 600, 488)),
            UiNode("button", "Button", "Button", contentDescription = "搜索", isClickable = true,
                bounds = UiBounds(20, 150, 700, 265))
        ))
        val next = planner.proposeNext(input.copy(observation = page)) as PlannerOutput.ProposeAction
        assertEquals(AgentAction.Click("button"), next.action)
    }

    @Test
    fun explicitNameNeverFallsThroughToWeather() = runBlocking {
        val installed = listOf(weather, books, wechat)
        val planner = toolPlanner() { installed }
        val limited = launchInput("打开微信", listOf(weather, books))
        val denied = planner.proposeNext(limited) as PlannerOutput.RequestTakeover
        assertTrue(denied.reason.contains("允许范围"))
        val missing = toolPlanner() { listOf(weather, books) }
        for (text in listOf("打开微信", "请帮我打开微信，进入通讯录", "打开微信克隆版", "打开一个没有安装的应用")) {
            val output = missing.proposeNext(launchInput(text, listOf(weather, books)))
            assertTrue(text, output is PlannerOutput.RequestTakeover)
        }
    }

    @Test
    fun exactNamesBeatPrefixesAndVerifyTheForegroundPackage() = runBlocking {
        val installed = listOf(weather, books, wechat, InstalledAppInfo("com.tencent.wework", "企业微信")) +
            List(200) { InstalledAppInfo("sample.app$it", "应用$it") }
        val planner = toolPlanner() { installed.reversed() }
        for ((command, target) in listOf("打开微信" to wechat, "请帮我打开 微信 App。" to wechat,
            "启动 WeChat" to wechat, "请帮我把微信打开" to wechat, "Open WeChat" to wechat, "打开微信读书" to books,
            "打开企业微信" to installed[3], "打开应用195" to installed[199])) {
            val input = launchInput(command, installed)
            val open = planner.proposeNext(input) as PlannerOutput.ProposeAction
            assertEquals(command, AgentAction.OpenApp(target.packageName), open.action)
            val other = input.observation.copy(packageName = weather.packageName)
            assertTrue(planner.proposeNext(input.copy(observation = other)) !is PlannerOutput.CompleteCandidate)
            val foreground = other.copy(packageName = target.packageName)
            assertTrue(planner.proposeNext(input.copy(observation = foreground)) is PlannerOutput.CompleteCandidate)
        }
    }

    @Test
    fun sameNamedAppsRequireTheChosenPackageEvenIfTheListChangesOrder() = runBlocking {
        val one = InstalledAppInfo("demo.first", "笔记")
        val two = InstalledAppInfo("demo.second", "笔记")
        val input = launchInput("打开笔记", listOf(one, two, weather))
        val planner = toolPlanner() { listOf(one, two, weather) }
        val ask = planner.proposeNext(input) as PlannerOutput.AskUser
        val answer = ask.options.single { it.contains(two.packageName) }
        val anotherOrder = toolPlanner() { listOf(two, weather, one) }
        val choice = input.copy(userSelections = mapOf(ask.selectionKey to answer))
        val proposal = anotherOrder.proposeNext(choice) as PlannerOutput.ProposeAction
        assertEquals(AgentAction.OpenApp(two.packageName), proposal.action)
        val removed = toolPlanner() { listOf(one, weather) }
        assertTrue(removed.proposeNext(choice) is PlannerOutput.RequestTakeover)
    }

    @Test
    fun allModeTracksNewInstallsWhileManualScopeStaysLimited() {
        val initial = listOf(weather, books)
        val current = initial + wechat
        val all = AppScope().withApps(initial, null).withApps(current, null)
        assertEquals(current.map { it.packageName }.toSet(), all.selected)
        val manual = AppScope().withApps(initial, setOf(books.packageName)).withApps(current, null)
        assertEquals(setOf(books.packageName), manual.selected)
        assertTrue(AppScope().withApps(current, emptySet()).selected.isEmpty())
        val allowed = AppLaunch.relevant(launchInput("打开微信", current), current)
        assertEquals(setOf(wechat.packageName), allowed)
    }

    @Test
    fun chatToolNeedsOnePlanningGrantAndKeepsPersonalFieldsOnDevice() = runBlocking {
        val qq = InstalledAppInfo("com.tencent.mobileqq", "QQ")
        val input = launchInput("打开QQ，进入晴岚的聊天界面", listOf(qq))
        val fake = NavigationModel()
        val planner = toolPlanner(fake) { listOf(qq) }
        assertTrue(planner.proposeNext(input) is PlannerOutput.ProposeAction)
        val foreground = input.observation.copy(packageName = qq.packageName, nodes = listOf(
            UiNode("e", "Text", "TextView", text = "私人内容", bounds = UiBounds(0, 0, 600, 80))
        ))
        planner.proposeNext(input.copy(observation = foreground))
        assertEquals(1, fake.requests.size)
        assertFalse(fake.requests.single().contains("晴岚"))
        assertFalse(fake.requests.single().contains("私人内容"))
        val changed = input.copy(goal = input.goal.copy(instruction = "打开QQ，进入夏天的聊天界面"))
        planner.proposeNext(changed)
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun providerCannotSubstituteWeatherInjectASendOrUseStaleAuthority() = runBlocking {
        val apps = listOf(weather, wechat)
        val input = launchInput("打开微信", apps)
        var cfg = CloudModelConfig(hasPlannerKey = true)
        val fake = NavigationModel()
        val planner = toolPlanner(fake, { cfg }) { apps }
        for (bad in listOf(
            """{"tool":"OPEN_APP","packageName":"com.miui.weather2"}""",
            """{"tool":"OPEN_CHAT","packageName":"com.tencent.mm"}""",
            """{"tool":"OPEN_APP","packageName":"com.tencent.mm","text":"发送"}""",
            """{"tool":"STOP","packageName":""}""",
            """{"tool":{},"packageName":[]}"""
        )) {
            fake.reply = bad
            assertTrue(planner.proposeNext(input) is PlannerOutput.RequestTakeover)
        }
        fake.reply = null
        fake.beforeReply = { cfg = cfg.copy(allowSendTree = false) }
        assertTrue(planner.proposeNext(input) is PlannerOutput.RequestTakeover)
        assertFalse(planner.isCurrent(input.goal))
        assertTrue(planner.proposeNext(input) is PlannerOutput.RequestTakeover)
        assertEquals(6, fake.requests.size)
    }

    @Test
    fun noPlannerNoPermissionOrImpersonatedAppCannotUseLocalFallback() = runBlocking {
        val fake = NavigationModel()
        val input = launchInput("打开微信", listOf(wechat))
        for (config in listOf(CloudModelConfig(), CloudModelConfig(hasPlannerKey = true, allowSendTree = false))) {
            val planner = toolPlanner(fake, { config }) { listOf(wechat) }
            assertTrue(planner.proposeNext(input) is PlannerOutput.RequestTakeover)
        }
        val apps = listOf(InstalledAppInfo("demo.spoof", "微信"), weather)
        assertTrue(toolPlanner(fake) { apps }.proposeNext(launchInput("打开微信", apps)) is PlannerOutput.RequestTakeover)
        assertTrue(fake.requests.isEmpty())
    }
}

internal class NavigationModel : CloudLlmClient by OkHttpCloudLlmClient() {
    val requests = mutableListOf<String>()
    var reply: String? = null
    var beforeReply: () -> Unit = {}

    override suspend fun completeChatJson(
        endpoint: EndpointSpec, apiKey: String, systemPrompt: String, userPrompt: String,
        timeoutSeconds: Int, disableThinking: Boolean
    ): CloudCallResult {
        requests += userPrompt
        val target = Json.parseToJsonElement(userPrompt).jsonObject.getValue("packageName")
        val tool = if ("[contact]" in userPrompt) "OPEN_CHAT" else "OPEN_APP"
        beforeReply()
        return CloudCallResult.Success(reply ?: """{"tool":"$tool","packageName":$target}""", 1, 1, 8, "fixture")
    }
}

private fun toolPlanner(
    client: NavigationModel = NavigationModel(),
    config: () -> CloudModelConfig = { CloudModelConfig(hasPlannerKey = true) },
    apps: () -> List<InstalledAppInfo>
) = CloudMultiModelPlanner(config, { "fixture" }, { null }, client, object : ScreenSource {
    override fun isAvailable() = false
    override suspend fun captureFrame(): ScreenCaptureResult = error("Navigation must not capture a frame")
}, apps)
