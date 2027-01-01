package dev.navis.agent

import dev.navis.agent.coordinator.TaskCoordinator
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.executor.ActionExecutor
import dev.navis.agent.executor.ExecutionResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.ObservationSource
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.ChatTarget
import dev.navis.agent.planner.CloudMultiModelPlanner
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.PolicyEngine
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.ProtocolErrorCode
import dev.navis.agent.providers.InstalledAppInfo
import dev.navis.agent.providers.OkHttpCloudLlmClient
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenSource
import dev.navis.agent.verifier.ResultVerifier
import dev.navis.agent.verifier.VerificationResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatNavigationTest {
    private val qq = "com.tencent.mobileqq"
    private val goal = TaskGoal("chat", "Chat", "帮我打开QQ，切换到晴岚的聊天界面", setOf(qq))
    private fun label(id: String, name: String, y: Int, parent: String? = null, click: Boolean = false) =
        UiNode(id, "Text", "TextView", text = name, parentId = parent, isClickable = click,
            bounds = UiBounds(40, y, 780, y + 70))

    private fun frame(vararg nodes: UiNode, pkg: String = qq) =
        ObservationSnapshot("screen", 0, pkg, windowId = 1, displayWidth = 900, displayHeight = 2000, nodes = nodes.toList())

    private val search = label("query", "", 140).copy(isEditable = true, hintText = "搜索联系人")
    private val list = label("list", "", 270).copy(isScrollable = true, bounds = UiBounds(0, 270, 900, 1850))
    private val send = label("send", "发送", 1730, click = true)
    private val draft = label("draft", "已有草稿", 1730).copy(isEditable = true, hintText = "输入消息")
    private fun thread(name: String = "晴岚") = frame(label("title", name, 105), draft, send)
    private val entry = label("search", "搜索", 148, click = true)
    private val home = frame(entry, label("static", "晴岚", 254), label("other", "晴岚读书", 370, click = true))

    private inner class Phone(var page: ObservationSnapshot, val dispatch: (AgentAction) -> ObservationSnapshot?) :
        ObservationSource, ScreenSource, ActionExecutor {
        val calls = mutableListOf<AgentAction>()
        var returnFrames = 0
        private val planner = CloudMultiModelPlanner(
            { error("Chat routing must stay local") }, { null }, { null }, OkHttpCloudLlmClient(), this,
            { listOf(InstalledAppInfo("com.miui.weather2", "天气"), InstalledAppInfo(qq, "QQ")) }
        )
        val coordinator = TaskCoordinator(this, this, PolicyEngine(), this)
        val state get() = coordinator.state.value
        suspend fun run(instruction: String = goal.instruction) =
            coordinator.startTask(goal.copy(instruction = instruction), planner).join()
        override fun isConnected() = true
        override fun isAvailable() = false
        override suspend fun captureFrame() = ScreenCaptureResult.Unavailable("offline")
        override suspend fun captureObservation(excludePackageName: String?) = when (returnFrames) {
            2 -> frame(label("host", "Navis", 160), pkg = requireNotNull(excludePackageName))
            1 -> page.copy(windowTitle = "transition")
            else -> page
        }
        override suspend fun awaitUiSettle(timeoutMs: Long) { if (returnFrames > 0) returnFrames-- }
        override suspend fun execute(envelope: ActionEnvelope, observation: ObservationSnapshot): ExecutionResult {
            calls.add(envelope.action)
            page = dispatch(envelope.action) ?: return ExecutionResult.Failed(ProtocolErrorCode.UNSUPPORTED_ACTION, "unavailable")
            return ExecutionResult.Dispatched("ok")
        }
    }

    @Test fun opensExactDeepRowWithoutReadingOrSendingTheDraft() = runBlocking {
        val layers = (1..9).map { i -> label("l$i", "", 510, if (i == 1) "row" else "l${i - 1}") }
        val result = frame(search.copy(text = "晴岚"), list, label("section", "联系人", 280),
            label("prefix", "晴岚读书", 375, "list", true), label("row", "", 510, "list", true),
            *layers.toTypedArray(), label("name", "晴岚", 510, "l9"),
            label("history", "聊天记录", 660), label("old", "晴岚", 770, "list", true))
        val phone = Phone(frame(label("launcher", "桌面", 120), pkg = "launcher")) { action ->
            when (action) {
                AgentAction.OpenApp(qq) -> home
                AgentAction.Click("search"), is AgentAction.Wait -> frame(search)
                AgentAction.SetText("query", "晴岚") -> result
                AgentAction.Click("name") -> thread()
                else -> null
            }
        }
        phone.run()
        assertEquals(phone.state.takeoverPrompt.toString(), TaskStatus.COMPLETED, phone.state.status)
        assertEquals(4, phone.calls.count { it !is AgentAction.Wait })
        assertTrue(phone.calls[2] is AgentAction.Wait)
        assertNull(phone.state.readBackFinalText)
        assertFalse(phone.state.toString().contains("已有草稿"))
    }

    @Test fun leavesTheWrongChatAndOpensTheExactRowWithoutEditingItsDraft() = runBlocking {
        val phone = Phone(thread("晴岚读书")) { action ->
            when (action) {
                AgentAction.Back -> frame(list, label("match", "晴岚", 560, "list", true))
                AgentAction.Click("match") -> thread()
                else -> null
            }
        }
        phone.run("打开QQ并切换到「晴岚」的聊天界面")
        assertEquals(TaskStatus.COMPLETED, phone.state.status)
        assertEquals(listOf(AgentAction.Back, AgentAction.Click("match")), phone.calls)
    }

    @Test fun sameNameNeedsAChoiceBoundToTheVisibleRows() = runBlocking {
        val results = frame(search.copy(text = "晴岚"), list,
            label("one", "晴岚", 355, "list", true), label("two", "晴岚", 490, "list", true))
        for (changed in listOf(false, true)) {
            val phone = Phone(results) { thread() }
            phone.run()
            val choice = requireNotNull(phone.state.pendingChoice)
            assertEquals(2, choice.options.size)
            phone.returnFrames = 2
            if (changed) phone.page = home
            phone.coordinator.submitUserChoice(choice.selectionKey, choice.options.last())!!.join()
            if (changed) {
                assertTrue(phone.calls.isEmpty())
                assertEquals(TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
            } else {
                assertEquals(listOf(AgentAction.Click("two")), phone.calls)
                assertEquals(TaskStatus.COMPLETED, phone.state.status)
            }
        }
    }

    private fun qqResults(vararg names: String): ObservationSnapshot {
        fun UiNode.resource(id: String) = copy(viewIdResourceName = "$qq:id/$id")
        fun section(id: String, title: String, top: Int) = arrayOf(
            label("${id}Box", "", top, "list").resource("title_container"),
            label("${id}Wrap", "", top, "${id}Box"),
            label(id, title, top, "${id}Wrap").resource("title")
        )
        val contacts = names.flatMapIndexed { i, text ->
            val top = 420 + 162 * i
            listOf(label("row$i", "", top, "list", true),
                label("contact$i", text, top, "row$i").resource("title"),
                label("info$i", "来自好友", top + 72, "row$i").resource("subtitle"))
        }
        return frame(label("layout", "", 230).resource("result_layout"), list.copy(className = "AbsListView"),
            *section("contacts", "联系人", 300), *contacts.toTypedArray(),
            *section("groups", "群聊", 980), label("group", "晴岚", 1090, "list", true).resource("title"),
            *section("history", "聊天记录", 1200), label("record", "晴岚", 1320, "list", true).resource("title"),
            *section("web", "搜索更多", 1490), label("shortcut", "晴岚", 1620, "list", true).resource("title"))
    }

    @Test fun qqBindsTheOnlyFilteredContactAndVerifiesTheFullTitleEvenAfterTheEditorDisappears() = runBlocking {
        for (title in listOf("同学晴岚", "室友晴岚", "晴岚")) {
            val phone = Phone(frame(search)) { action ->
                when (action) {
                    AgentAction.SetText("query", "晴岚") -> qqResults("同学晴岚")
                    AgentAction.Click("contact0") -> thread(title)
                    is AgentAction.Wait -> thread(title)
                    else -> null
                }
            }
            phone.run()
            val expected = if (title == "同学晴岚") TaskStatus.COMPLETED else TaskStatus.WAITING_USER_TAKEOVER
            assertEquals(phone.state.takeoverPrompt.toString(), expected, phone.state.status)
            assertEquals(listOf(AgentAction.SetText("query", "晴岚"), AgentAction.Click("contact0")),
                phone.calls.filterNot { it is AgentAction.Wait })
        }
    }

    @Test fun qqFrequentResultsRequireAContactBadgeOnTheSameClickableRow() = runBlocking {
        for (badge in listOf("联系人", "群聊", "聊天记录", null)) {
            val mixed = qqResults("同学晴岚", "小组").nodes.map {
                when (it.nodeId) {
                    "contacts" -> it.copy(text = "最常使用")
                    "info0" -> it.copy(text = badge)
                    "info1" -> it.copy(text = "联系人")
                    else -> it
                }
            }
            val phone = Phone(frame(search)) { action ->
                if (action == AgentAction.Click("contact0")) thread("同学晴岚") else frame(*mixed.toTypedArray())
            }
            phone.run()
            val person = badge == "联系人"
            assertEquals(if (person) TaskStatus.COMPLETED else TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
            assertEquals(if (person) 1 else 0, phone.calls.count { it is AgentAction.Click })
        }
    }

    @Test fun aRejectedContactClickOnlyFallsBackOnAnUnchangedUnobstructedRow() = runBlocking {
        for (scenario in listOf("stable", "overlap", "replacement", "alreadyOpen")) {
            val results = qqResults("同学晴岚")
            val visible = when (scenario) {
                "overlap" -> frame(*results.nodes.toTypedArray(), label("other", "更多", 420, click = true))
                else -> results
            }
            lateinit var phone: Phone
            phone = Phone(frame(search)) { action ->
                when (action) {
                    AgentAction.SetText("query", "晴岚") -> visible
                    AgentAction.Click("contact0") -> {
                        if (scenario == "replacement") phone.page = qqResults("另一位晴岚")
                        if (scenario == "alreadyOpen") phone.page = thread("同学晴岚")
                        null
                    }
                    is AgentAction.Tap -> thread("同学晴岚")
                    else -> null
                }
            }
            phone.run()
            val opened = scenario == "stable" || scenario == "alreadyOpen"
            assertEquals(if (opened) TaskStatus.COMPLETED else TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
            assertEquals(1, phone.calls.count { it is AgentAction.Click })
            assertEquals(if (scenario == "stable") 1 else 0, phone.calls.count { it is AgentAction.Tap })
        }
    }

    @Test fun qqWaitsForTheSettledBatchBeforeResolvingAName() = runBlocking {
        fun rows(vararg names: String) = frame(search.copy(text = "晴岚"), *qqResults(*names).nodes.toTypedArray())
        val phone = Phone(frame(search)) { action ->
            if (action is AgentAction.SetText) rows("同学晴岚") else rows("同学晴岚", "室友晴岚")
        }
        phone.run()
        assertEquals(TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
        assertTrue(phone.calls.none { it is AgentAction.Click || it is AgentAction.Tap })
    }

    @Test fun qqDoesNotRepeatTheQueryWhileAnEmptyListLoads() = runBlocking {
        val loading = frame(label("result", "", 225).copy(viewIdResourceName = "$qq:id/result_layout"), list)
        var waits = 0
        val phone = Phone(frame(search)) { action ->
            when (action) {
                AgentAction.SetText("query", "晴岚") -> loading
                is AgentAction.Wait -> if (++waits == 2) qqResults("同学晴岚") else loading
                AgentAction.Click("contact0") -> thread("同学晴岚")
                else -> null
            }
        }
        phone.run()
        assertEquals(TaskStatus.COMPLETED, phone.state.status)
        assertEquals(1, phone.calls.count { it is AgentAction.SetText })
    }

    @Test fun qqNeverSelectsAmbiguousSuffixesOrSecondaryResults() = runBlocking {
        val stale = frame(search, *qqResults("同学晴岚").nodes.toTypedArray())
        val noAction = frame(*qqResults("同学晴岚").nodes.map {
            if (it.nodeId == "row0") it.copy(isClickable = false) else it
        }.toTypedArray())
        for (page in listOf(qqResults(), qqResults("同学晴岚", "室友晴岚"), qqResults("晴岚读书"), stale, noAction)) {
            val phone = Phone(frame(search)) { page }
            phone.run()
            assertEquals(TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
            assertEquals(listOf(AgentAction.SetText("query", "晴岚")), phone.calls.filterNot { it is AgentAction.Wait })
        }
        val previous = qqResults("同学晴岚")
        val old = Phone(previous) { previous }
        old.run()
        assertEquals(TaskStatus.WAITING_USER_TAKEOVER, old.state.status)
        assertTrue(old.calls.all { it is AgentAction.Wait })
    }

    @Test fun ignoresMessagePreviewsPartialNamesAndOldSearchText() = runBlocking {
        val results = frame(search.copy(text = "晴岚"), list, label("row", "", 380, "list", true),
            label("who", "晴岚读书", 380, "row"), label("preview", "晴岚", 478, "row"))
        val occupied = frame(search.copy(text = "其他搜索"), label("result", "晴岚", 430, click = true))
        for (page in listOf(results, occupied, frame(draft), frame(label("login", "登录", 600, click = true)))) {
            val phone = Phone(page) { page }
            phone.run()
            assertEquals(TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
            assertTrue(phone.calls.size <= 1 && phone.calls.all { it is AgentAction.Wait || it == AgentAction.Back })
        }
    }

    @Test fun firstRunAgreementIsNotAContactEvenWhenAButtonMatchesTheName() = runBlocking {
        val dialog = frame(label("title", "用户协议及隐私政策概要", 739),
            label("decline", "不同意", 1272, click = true), label("accept", "同意", 1272, click = true))
        val phone = Phone(dialog) { null }
        phone.run("打开QQ，切换到同意的聊天界面")
        assertTrue(phone.calls.isEmpty())
        assertEquals(TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
        assertTrue(requireNotNull(phone.state.takeoverPrompt).reason.contains("隐私政策"))
    }

    @Test fun profileEntryOpensAChatButNeverClicksAComposerButton() = runBlocking {
        val title = label("title", "晴岚", 110)
        val profileLink = label("enter", "发消息", 1580, click = true)
        val phone = Phone(frame(title, profileLink)) { thread() }
        phone.run()
        assertEquals(listOf(AgentAction.Click("enter")), phone.calls)
        assertEquals(TaskStatus.COMPLETED, phone.state.status)
        val existing = Phone(frame(title, draft, profileLink, send)) { null }
        existing.run()
        assertEquals(TaskStatus.COMPLETED, existing.state.status)
        assertTrue(existing.calls.isEmpty())
    }

    @Test fun unsupportedClickStopsOnceAndResumeReadsTheNewScreen() = runBlocking {
        val phone = Phone(home) { null }
        phone.run()
        assertEquals(listOf(AgentAction.Click("search")), phone.calls)
        assertEquals(TaskStatus.WAITING_USER_TAKEOVER, phone.state.status)
        phone.page = thread()
        phone.coordinator.resume()!!.join()
        assertEquals(TaskStatus.COMPLETED, phone.state.status)
        assertEquals(1, phone.calls.size)
    }

    @Test fun touchOnlyRowsRequireAnUnobstructedList() = runBlocking {
        val result = label("item", "晴岚", 440, "list")
        val field = search.copy(text = "晴岚")
        val shortList = list.copy(isScrollable = false, className = "android.widget.ScrollView")
        for (container in listOf(list, shortList)) {
            val phone = Phone(frame(field, container, label("header", "联系人", 299), result)) { thread() }
            phone.run()
            assertTrue(phone.calls.single() is AgentAction.Tap)
            assertEquals(TaskStatus.COMPLETED, phone.state.status)
        }
        val blocked = Phone(frame(field, list, result, label("block", "删除", 440, click = true))) { thread() }
        blocked.run()
        assertTrue(blocked.calls.isEmpty())
        assertEquals(TaskStatus.WAITING_USER_TAKEOVER, blocked.state.status)
    }

    @Test fun verifiesTheApplicationTitleInputAreaAndSendCounterTogether() {
        val verifier = ResultVerifier()
        val target = ChatTarget(qq, "晴岚")
        assertEquals("和平", ChatTarget.parse(qq, "切换到和平的聊天界面")?.name)
        assertNull(ChatTarget.parse(qq, "打开晴岚的聊天界面，发送一条消息"))
        val sent = frame(*thread().nodes.toTypedArray(), label("count", "模拟发送次数：1", 550))
        for (bad in listOf(thread("晴岚读书"), thread().copy(packageName = "other"), sent,
            frame(label("name", "晴岚", 107), search), frame(label("name", "晴岚", 107)),
            frame(label("name", "晴岚", 107), search.copy(hintText = "密码", isPassword = true)))) {
            assertTrue(verifier.verifyCompletion(qq, emptyMap(), bad, target) is VerificationResult.Conflict)
        }
    }
}
