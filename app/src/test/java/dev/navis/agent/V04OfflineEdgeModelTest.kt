package dev.navis.agent

import dev.navis.agent.coordinator.TaskCoordinator
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.edge.DeviceMemoryProvider
import dev.navis.agent.edge.EdgeFailureKind
import dev.navis.agent.edge.EdgeLoadCode
import dev.navis.agent.edge.EdgeModelManager
import dev.navis.agent.edge.JvmReferenceInt8Backend
import dev.navis.agent.edge.LocalEdgePlanner
import dev.navis.agent.executor.ActionExecutor
import dev.navis.agent.executor.ExecutionResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.ObservationSource
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.PolicyEngine
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.providers.InstalledAppInfo
import dev.navis.agent.providers.AppScope
import dev.navis.agent.planner.AppLaunch
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** 读取真实 INT8 权重，在模拟界面上验证规划、低置信度、模型损坏与重名选择。 */
class V04OfflineEdgeModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun bundledModelSourceFile(): File {
        val candidates = listOf(
            File("src/main/assets/models/navis_nano_v1_int8.navisbin"),
            File("app/src/main/assets/models/navis_nano_v1_int8.navisbin")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Bundled INT8 model asset not found in ${candidates.map { it.absolutePath }}")
    }

    private fun createManager(
        availRamBytes: Long = 6L * 1024L * 1024L * 1024L
    ): EdgeModelManager {
        val src = bundledModelSourceFile()
        return EdgeModelManager(
            modelsDir = tempFolder.newFolder("models_${System.nanoTime()}"),
            assetExtractor = { target ->
                src.copyTo(target, overwrite = true)
                true
            },
            backend = JvmReferenceInt8Backend(),
            memoryProvider = object : DeviceMemoryProvider {
                override fun availableRamBytes(): Long = availRamBytes
                override fun usedHeapMb(): Double = 24.5
                override fun uidNetworkBytes(): Pair<Long, Long> = 12_345L to 67_890L
            },
            deviceLabel = "JVM Test Harness"
        )
    }

    @Test
    fun edgeModelHandlesMissingCorruptChecksumAndOomGracefully() {
        val mgr = createManager()

        // 1. Missing model file
        val missingFile = File(tempFolder.root, "does_not_exist.navisbin")
        assertEquals(EdgeLoadCode.MODEL_MISSING, mgr.loadModelFile(missingFile))
        assertEquals(EdgeFailureKind.MODEL_MISSING, mgr.state.value.failureKind)
        assertFalse(mgr.state.value.ready)

        // 2. Bad magic / format mismatch
        val badFormat = File(tempFolder.root, "bad_magic.navisbin").apply {
            writeBytes("NOTNAVIS_GARBAGE_BYTES_0123456789".toByteArray())
        }
        assertEquals(EdgeLoadCode.FORMAT_INVALID, mgr.loadModelFile(badFormat))
        assertEquals(EdgeFailureKind.FORMAT_INVALID, mgr.state.value.failureKind)

        // 3. Corrupted payload -> CRC32 mismatch
        val corrupt = File(tempFolder.root, "corrupt_crc.navisbin")
        val raw = bundledModelSourceFile().readBytes()
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        corrupt.writeBytes(raw)
        assertEquals(EdgeLoadCode.CHECKSUM_MISMATCH, mgr.loadModelFile(corrupt))
        assertEquals(EdgeFailureKind.FORMAT_INVALID, mgr.state.value.failureKind)

        // 4. Out of memory guard (32 MB available < 96 MB required)
        val lowRamMgr = createManager(availRamBytes = 32L * 1024L * 1024L)
        val validTarget = lowRamMgr.defaultModelFile().apply {
            parentFile?.mkdirs()
            bundledModelSourceFile().copyTo(this, overwrite = true)
        }
        assertEquals(EdgeLoadCode.OUT_OF_MEMORY, lowRamMgr.loadModelFile(validTarget))
        assertEquals(EdgeFailureKind.OUT_OF_MEMORY, lowRamMgr.state.value.failureKind)

        // 5. Recovery restores bundled INT8 weights cleanly
        assertEquals(EdgeLoadCode.OK, mgr.restoreBundledModel())
        assertTrue(mgr.state.value.ready)
        assertEquals(EdgeFailureKind.NONE, mgr.state.value.failureKind)
    }

    @Test
    fun offlineEdgePlannerCompletesUnseenSettingsTaskWithZeroNetworkTraffic() = settingsTask()

    @Test
    fun sameLabelChoiceClicksOnlyTheSecondRequestedItem() = settingsTask(duplicate = true)

    @Test
    fun replacedWindowInvalidatesAnEarlierChoice() = settingsTask(duplicate = true, changeWindow = true)

    private fun settingsTask(duplicate: Boolean = false, changeWindow: Boolean = false) = runBlocking {
        var window = 10
        val clicked = mutableListOf<String>()
        val mgr = createManager()
        assertEquals(EdgeLoadCode.OK, mgr.ensureBundledModelLoaded())
        mgr.beginOfflineNetworkAudit()

        var screenStage = 0 // 0=HostShell, 1=SettingsHome, 2=MyDevice
        val obsSeq = AtomicInteger(0)

        val obsSource = object : ObservationSource {
            override fun isConnected(): Boolean = true
            override suspend fun captureObservation(excludePackageName: String?): ObservationSnapshot {
                val id = "edge-obs-${obsSeq.incrementAndGet()}"
                return when (screenStage) {
                    0 -> ObservationSnapshot(
                        observationId = id,
                        timestampMs = 1000L,
                        packageName = "dev.navis.agent",
                        windowId = -1,
                        displayWidth = 1200,
                        displayHeight = 2670,
                        nodes = listOf(
                            UiNode("self_shell", "HostShell", "HostShell", text = "Navis Host Shell", bounds = UiBounds(0, 0, 1200, 2670))
                        )
                    )
                    1 -> ObservationSnapshot(
                        observationId = id,
                        timestampMs = 2000L,
                        packageName = "com.android.settings",
                        windowId = window,
                        displayWidth = 1200,
                        displayHeight = 2670,
                        nodes = listOf(
                            UiNode("n_list", "ScrollContainer", "androidx.recyclerview.widget.RecyclerView", isScrollable = true, bounds = UiBounds(0, 200, 1200, 2500)),
                            UiNode("n_dev", "Text", "android.widget.TextView", text = "我的设备", isClickable = true, bounds = UiBounds(60, 320, 1140, 480)),
                            UiNode("n_bt", "Text", "android.widget.TextView", text = if (duplicate) "我的设备" else "蓝牙", isClickable = true, bounds = UiBounds(60, 500, 1140, 640)),
                            UiNode("n_wifi", "Text", "android.widget.TextView", text = "WLAN", isClickable = true, bounds = UiBounds(60, 660, 1140, 800))
                        )
                    )
                    else -> ObservationSnapshot(
                        observationId = id,
                        timestampMs = 3000L,
                        packageName = "com.android.settings",
                        windowId = 11,
                        displayWidth = 1200,
                        displayHeight = 2670,
                        nodes = listOf(
                            UiNode("n_hdr", "Text", "android.widget.TextView", text = "Xiaomi HyperOS", bounds = UiBounds(200, 200, 1000, 320)),
                            UiNode("n_lbl_name", "Text", "android.widget.TextView", text = "设备名称", bounds = UiBounds(80, 1500, 400, 1580)),
                            UiNode("n_val_name", "Text", "android.widget.TextView", text = "TestDevice", bounds = UiBounds(750, 1500, 1120, 1580))
                        )
                    )
                }
            }

            override suspend fun awaitUiSettle(timeoutMs: Long) {}
        }

        val executor = object : ActionExecutor {
            override suspend fun execute(envelope: ActionEnvelope, observation: ObservationSnapshot): ExecutionResult {
                when (val a = envelope.action) {
                    is AgentAction.OpenApp -> if (a.packageName == "com.android.settings") screenStage = 1
                    is AgentAction.Click -> {
                        clicked += a.nodeId
                        screenStage = 2
                    }
                    else -> Unit
                }
                return ExecutionResult.Dispatched("OK")
            }
        }

        val installedApps = listOf(
            InstalledAppInfo("com.android.settings", "设置"),
            InstalledAppInfo("com.android.deskclock", "时钟"),
            InstalledAppInfo("com.miui.calculator", "计算器"),
            InstalledAppInfo("com.miui.weather2", "天气")
        )

        val coordinator = TaskCoordinator(
            observationSource = obsSource,
            screenSource = object : ScreenSource {
                override fun isAvailable(): Boolean = false
                override suspend fun captureFrame(): ScreenCaptureResult = ScreenCaptureResult.Unavailable("offline")
            },
            policyEngine = PolicyEngine(),
            actionExecutor = executor
        )

        val goal = TaskGoal(
            taskId = "edge-settings-offline",
            title = "Offline Settings",
            instruction = "打开设置，进入我的设备查看手机名称后告诉我",
            allowedPackages = installedApps.map { it.packageName }.toSet(),
            allowSubmit = false
        )

        coordinator.startTask(goal, LocalEdgePlanner(mgr) { installedApps }).join()
        if (duplicate) {
            val choice = requireNotNull(coordinator.state.value.pendingChoice)
            assertEquals(2, choice.options.distinct().size)
            assertEquals(null, coordinator.submitUserChoice("old", choice.options.last()))
            assertEquals(null, coordinator.submitUserChoice(choice.selectionKey, "missing"))
            if (changeWindow) window++
            requireNotNull(coordinator.submitUserChoice(choice.selectionKey, choice.options.last())).join()
            if (changeWindow) {
                assertEquals(TaskStatus.WAITING_USER_TAKEOVER, coordinator.state.value.status)
                assertTrue(clicked.isEmpty())
                return@runBlocking
            }
        }
        assertEquals(listOf(if (duplicate) "n_bt" else "n_dev"), clicked)
        val (dTx, dRx) = mgr.snapshotOfflineNetworkDelta()
        val snap = coordinator.state.value

        assertEquals(
            "Expected COMPLETED, got ${snap.status}: reason=${snap.stopOrCompletionReason}, receipts=${snap.receipts.map { "${it.actionType}:${it.status}:${it.redactedEvidence}" }}",
            TaskStatus.COMPLETED,
            snap.status
        )
        assertTrue("Expected TestDevice in summary: ${snap.stopOrCompletionReason}", snap.stopOrCompletionReason.contains("TestDevice"))
        assertEquals(0L, dTx)
        assertEquals(0L, dRx)
        // 首步按应用名直达，只有页面导航和读取信息需要两次模型推理。
        assertEquals(2, mgr.state.value.inferenceCount)

    }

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
        val planner = LocalEdgePlanner(createManager()) { apps }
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
        val planner = LocalEdgePlanner(createManager()) { installed }
        val limited = launchInput("打开微信", listOf(weather, books))
        val denied = planner.proposeNext(limited) as PlannerOutput.RequestTakeover
        assertTrue(denied.reason.contains("允许范围"))
        val missing = LocalEdgePlanner(createManager()) { listOf(weather, books) }
        for (text in listOf("打开微信", "请帮我打开微信，进入通讯录", "打开微信克隆版", "打开一个没有安装的应用")) {
            val output = missing.proposeNext(launchInput(text, listOf(weather, books)))
            assertTrue(text, output is PlannerOutput.RequestTakeover)
        }
    }

    @Test
    fun exactNamesBeatPrefixesAndVerifyTheForegroundPackage() = runBlocking {
        val installed = listOf(weather, books, wechat, InstalledAppInfo("com.tencent.wework", "企业微信")) +
            List(200) { InstalledAppInfo("sample.app$it", "应用$it") }
        val planner = LocalEdgePlanner(createManager()) { installed.reversed() }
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
        val planner = LocalEdgePlanner(createManager()) { listOf(one, two, weather) }
        val ask = planner.proposeNext(input) as PlannerOutput.AskUser
        val answer = ask.options.single { it.contains(two.packageName) }
        val anotherOrder = LocalEdgePlanner(createManager()) { listOf(two, weather, one) }
        val choice = input.copy(userSelections = mapOf(ask.selectionKey to answer))
        val proposal = anotherOrder.proposeNext(choice) as PlannerOutput.ProposeAction
        assertEquals(AgentAction.OpenApp(two.packageName), proposal.action)
        val removed = LocalEdgePlanner(createManager()) { listOf(one, weather) }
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
    fun explicitNavigationRecognizesTheSelectedTabAndNeverStartsTheTimer() = runBlocking {
        val clock = InstalledAppInfo("com.google.android.deskclock", "时钟")
        val manager = createManager()
        val planner = LocalEdgePlanner(manager) { listOf(clock) }
        val tab = UiNode("tab", "Container", "FrameLayout", contentDescription = "秒表",
            isClickable = true, bounds = UiBounds(540, 1766, 720, 1946))
        val timer = UiNode("start", "Button", "Button", text = "开始", isClickable = true,
            bounds = UiBounds(342, 1514, 558, 1730))
        val screen = ObservationSnapshot("clock", 0L, clock.packageName, windowId = 2,
            displayWidth = 900, displayHeight = 2000, nodes = listOf(tab, timer))
        val input = PlannerInput(
            TaskGoal("clock-task", "Clock", "打开时钟，进入秒表", setOf(clock.packageName)),
            screen, emptyMap(), emptyMap(), emptyList(), 8, 20_000
        )
        val click = planner.proposeNext(input) as PlannerOutput.ProposeAction
        assertEquals(AgentAction.Click(tab.nodeId), click.action)
        val selected = screen.copy(nodes = listOf(tab.copy(isClickable = false, isSelected = true), timer))
        val done = planner.proposeNext(input.copy(observation = selected)) as PlannerOutput.CompleteCandidate
        assertEquals("秒表", done.expectedFieldValues["page"])
        assertFalse(manager.backend.isLoaded)
    }

    @Test
    fun settingsPageRequiresVisibleEvidenceAndDistinguishesTheListRow() = runBlocking {
        val app = InstalledAppInfo("com.android.settings", "设置")
        val planner = LocalEdgePlanner(createManager()) { listOf(app) }
        val row = UiNode("row", "Container", "LinearLayout", isClickable = true, bounds = UiBounds(0, 80, 900, 232))
        val layout = UiNode("layout", "Container", "LinearLayout", parentId = row.nodeId, bounds = row.bounds)
        val label = UiNode("label", "Text", "TextView", text = "电池", viewIdResourceName = "android:id/title",
            parentId = layout.nodeId, bounds = UiBounds(60, 96, 310, 196))
        val screen = ObservationSnapshot("list", 0L, app.packageName, windowTitle = "设置",
            displayWidth = 900, displayHeight = 2000, nodes = listOf(row, layout, label))
        val input = PlannerInput(TaskGoal("battery", "Battery", "打开设置，进入电池", setOf(app.packageName)),
            screen, emptyMap(), emptyMap(), emptyList(), 4, 10_000)
        assertEquals(row.nodeId, screen.clickTargetOf(label)?.nodeId)
        val isolated = screen.copy(nodes = listOf(row, layout.copy(isScrollable = true), label))
        assertEquals(null, isolated.clickTargetOf(label))
        val choice = planner.proposeNext(input) as PlannerOutput.ProposeAction
        assertEquals(AgentAction.Click(label.nodeId), choice.action)
        val toolbar = UiNode("toolbar", "Container", "FrameLayout", contentDescription = "电池",
            viewIdResourceName = "com.android.settings:id/collapsing_toolbar", bounds = UiBounds(0, 128, 900, 531))
        val opened = screen.copy(windowTitle = "电池", nodes = listOf(toolbar))
        val done = planner.proposeNext(input.copy(observation = opened)) as PlannerOutput.CompleteCandidate
        assertEquals("电池", done.expectedFieldValues["page"])
        assertFalse(planner.proposeNext(input.copy(observation = opened.copy(nodes = listOf(row)))) is PlannerOutput.CompleteCandidate)
    }

    @Test
    fun offlineEdgePlannerRefusesBlindClickOnLowConfidence() = runBlocking {
        val mgr = createManager()
        assertEquals(EdgeLoadCode.OK, mgr.ensureBundledModelLoaded())
        mgr.setMinConfidenceThreshold(0.90f) // 提高阈值验证接管逻辑

        val ambiguousObs = ObservationSnapshot(
            observationId = "amb-1",
            timestampMs = 1000L,
            packageName = "com.unknown.app",
            windowId = 5,
            displayWidth = 1200,
            displayHeight = 2670,
            nodes = listOf(
                UiNode("n1", "Button", "android.widget.Button", text = "甲按钮", isClickable = true, bounds = UiBounds(50, 400, 400, 520)),
                UiNode("n2", "Button", "android.widget.Button", text = "乙按钮", isClickable = true, bounds = UiBounds(50, 600, 400, 720))
            )
        )
        val planner = LocalEdgePlanner(mgr) {
            listOf(InstalledAppInfo("com.unknown.app", "未知应用"))
        }
        val out = planner.proposeNext(
            PlannerInput(
                goal = TaskGoal(
                    taskId = "edge-lowconf",
                    title = "Unknown",
                    instruction = "点那个看不懂的图标",
                    allowedPackages = setOf("com.unknown.app")
                ),
                observation = ambiguousObs,
                extractedFields = emptyMap(),
                userSelections = emptyMap(),
                historySummary = emptyList(),
                remainingSteps = 10,
                remainingTimeMs = 60_000L
            )
        )
        assertTrue("Expected RequestTakeover on low confidence/unknown UI, got $out", out is PlannerOutput.RequestTakeover)
    }
}
