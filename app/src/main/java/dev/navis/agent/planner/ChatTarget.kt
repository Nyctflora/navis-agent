package dev.navis.agent.planner

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiNode
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.NormalizedPoint
import java.text.Normalizer

/** Navigation stages are consumed only after the coordinator's freshness check. */
enum class NavigationStep {
    LAUNCH, WAIT_APP, LEAVE_THREAD, SHOW_MESSAGES, SEARCH, WAIT_SEARCH, SETTLE_SEARCH, FILTER, WAIT_RESULTS, WAIT_EMPTY_RESULTS,
    OPEN_RESULT, OPEN_PROFILE, WAIT_THREAD
}

/** Handle a request to open a conversation locally, without drafting or sending anything. */
data class ChatTarget(val packageName: String, val name: String) {
    companion object {
        private val instruction = Regex(
            """^(?:(?:然后|接着|再|并且|并|后|帮我|请)[，,\s]*)*(?:切换到|切换至|切到|进入|打开|点开|跳转到|跳到|前往|找到|搜索|查找)\s*(?:(?:与|和|跟)(?=[\s「“"《‘])\s*)?(.{1,64}?)\s*的?\s*(?:聊天|会话|对话)(?:界面|页面|窗口|对话框|框|页)?[吧呀。！!]*$"""
        )
        private val quotes = charArrayOf(' ', '「', '」', '“', '”', '"', '《', '》', '‘', '’')
        private val whitespace = Regex("""\s+""")
        private fun clean(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .trim().trim(*quotes).replace(whitespace, " ")

        fun parse(packageName: String, tail: String): ChatTarget? {
            val contact = instruction.matchEntire(tail.trim())?.groupValues?.get(1) ?: return null
            val name = clean(contact)
            if (name.isBlank() || name.any { it in "，,。；;\n" }) return null
            return ChatTarget(packageName, name)
        }

        private val searchId = Regex("""(?:search|query|keyword)""")
        private val searchLabels = Regex("""(?:搜索(?:框|按钮|好友|联系人|聊天记录|qq号|手机号|群聊)?|查找联系人|search)(?:[,、/ :].*)?""")
        private val agreementTitles = setOf("用户协议及隐私政策概要", "用户协议与隐私政策", "隐私保护指引", "隐私政策")
        private val agreementActions = setOf("同意", "不同意", "同意并继续", "同意并登录", "拒绝")
        private val loginLabels = setOf("登录", "立即登录", "同意并登录", "手机号登录", "登录QQ", "登录或注册")
        private val nameId = Regex("""(?:^|_)(?:name|nickname|nick|title)(?:_|$)""")
        private val sectionTitles = setOf("消息", "联系人", "聊天", "好友", "群聊", "朋友", "最近联系人", "最近聊天", "通讯录")
        private val unrelated = setOf("聊天记录", "搜索历史", "搜索建议", "历史搜索", "相关搜索", "聊天内容", "公众号", "网络结果")
        private val previewId = Regex("""preview|snippet|summary|subtitle|last_msg|message_text|signature|timestamp|suggestion""")
        private val qqContactHeaders = setOf("联系人", "好友")
        private val messageTools = setOf("发送", "表情", "切换到语音输入", "切换到按住说话", "按住说话", "切换到键盘")
    }

    private fun UiNode.id() = viewIdResourceName.orEmpty().substringAfterLast('/').lowercase()
    private fun UiNode.label() = displayLabel.takeIf(String::isNotBlank)?.let(::clean).orEmpty()
    private fun UiNode.named(): Boolean {
        if (isEditable || isPassword || previewId.containsMatchIn(id())) return false
        if (label() == name) return true
        // Merged accessibility labels can include a badge or status after the contact.
        if (!text.isNullOrBlank() || contentDescription.isNullOrBlank()) return false
        val parts = contentDescription.split('，', ',', '\n', limit = 3)
        return parts.size > 1 && (clean(parts[0]) == name ||
            (clean(parts[0]) in sectionTitles && clean(parts[1]) == name))
    }

    private class Surface(
        val screen: ObservationSnapshot, val visible: List<UiNode>, val search: List<UiNode>,
        val composer: Boolean, val title: Boolean, val agreement: Boolean
    ) {
        val open get() = !agreement && title && composer && search.isEmpty()
    }

    private fun inspect(screen: ObservationSnapshot): Surface {
        val visible = screen.nodes.filter {
            it.isVisibleToUser && it.isEnabled && !it.isPassword && it.bounds.isValid &&
                it.bounds.centerX in 0 until screen.displayWidth && it.bounds.centerY in 0 until screen.displayHeight
        }
        val search = visible.filter { it.isEditable && isSearch(it, screen) }
        val tools = visible.any { !it.isEditable && it.bounds.centerY > screen.displayHeight * .38f && it.label() in messageTools }
        val composer = visible.any { n ->
            n.bounds.centerY > screen.displayHeight * .38f &&
                ((n.isEditable && n !in search && (tools || n.id().contains("input") ||
                    n.hintText?.contains("消息") == true)) || (!n.isEditable && n.label() == "按住说话"))
        }
        val title = visible.any { n ->
            n.bounds.centerY < screen.displayHeight * .2f && n.named() && n.label() == name && !inList(screen, n)
        }
        val agreement = visible.any { !it.isEditable && it.label() in agreementTitles } &&
            visible.any { !it.isEditable && it.label() in agreementActions && screen.clickTargetOf(it) != null }
        return Surface(screen, visible, search, composer, title, agreement)
    }

    fun isOpen(screen: ObservationSnapshot): Boolean {
        if (screen.packageName != packageName || !screen.isReadable()) return false
        return inspect(screen).open
    }

    private fun isSearch(node: UiNode, screen: ObservationSnapshot): Boolean {
        if (node.bounds.centerY > screen.displayHeight * .34f) return false
        return (searchId.containsMatchIn(node.id()) && (node.isEditable || node.label().isBlank())) ||
            listOfNotNull(node.hintText, node.contentDescription, node.text.takeUnless { node.isEditable })
                .any { searchLabels.matches(clean(it).lowercase()) }
    }

    private fun inList(screen: ObservationSnapshot, node: UiNode, filteredContacts: Boolean = false): Boolean {
        var current = node
        repeat(ObservationSnapshot.MAX_ACTION_PARENTS) {
            current = screen.parentOf(current) ?: return false
            if (current.isScrollable || current.className.endsWith("RecyclerView") ||
                current.className.endsWith("ListView")) return true
            // A short search result may fit entirely in a non-scrolling ScrollView.
            if (filteredContacts && current.className.endsWith("ScrollView")) return true
        }
        return false
    }

    // Reject a message preview below a different row title, including apps with no resource IDs.
    private fun isRowTitle(view: Surface, node: UiNode, row: UiNode?): Boolean {
        if (row === node || nameId.containsMatchIn(node.id())) return true
        return view.visible.none { other ->
            other !== node && other !== row && !other.isEditable && !other.text.isNullOrBlank() &&
                other.label() != name && (nameId.containsMatchIn(other.id()) ||
                (other.bounds.bottom <= node.bounds.top && other.bounds.left in node.bounds.left until node.bounds.right)) &&
                (if (row != null) view.screen.clickTargetOf(other) === row
                    else node.parentId != null && node.parentId == other.parentId)
        }
    }

    // QQ also returns groups containing this person, message excerpts and web search shortcuts.
    // Only the title of a contact row is evidence; bind a short name to its full title for this run.
    private fun qqContacts(view: Surface): List<UiNode> {
        val screen = view.screen
        val titles = view.visible.filter { it.id() == "title" && !it.isEditable && !it.isCheckable }
        val headers = titles.filter { node ->
            val parent = screen.parentOf(node)
            parent != null && (parent.id() == "title_container" || screen.parentOf(parent)?.id() == "title_container")
        }.sortedBy { it.bounds.top }
        // A previously opened person moves to a mixed section. Its type must belong to this row.
        val contactRows = view.visible.asSequence()
            .filter { !it.isEditable && it.id() != "title" && it.label() in qqContactHeaders }
            .mapNotNull { screen.clickTargetOf(it)?.nodeId }.toSet()
        return titles.filter { node ->
            if (node in headers || !inList(screen, node, filteredContacts = true)) return@filter false
            val section = headers.lastOrNull { it.bounds.bottom <= node.bounds.top }?.label()
            section in qqContactHeaders ||
                (section == "最常使用" && screen.clickTargetOf(node)?.nodeId in contactRows)
        }
    }

    private fun openContact(view: Surface, node: UiNode): PlannerOutput {
        val row = view.screen.clickTargetOf(node)
        if (row == null || row.isCheckable || row.isEditable || row.isScrollable) {
            return pause("无法安全打开这位联系人的会话。")
        }
        return PlannerOutput.ProposeAction(
            AgentAction.Click(node.nodeId), ActionExpectation.NodeStateChanged(node.nodeId),
            "打开匹配的联系人", navigationStep = NavigationStep.OPEN_RESULT, openedChat = copy(name = node.label())
        )
    }

    // A recycled QQ row can advertise ACTION_CLICK and then reject it. Never touch a nearby row.
    internal fun contactPoint(screen: ObservationSnapshot, nodeId: String): NormalizedPoint? {
        if (screen.packageName != packageName || packageName != "com.tencent.mobileqq") return null
        val node = qqContacts(inspect(screen)).singleOrNull { it.label() == name } ?: return null
        if (node.nodeId != nodeId) return null
        val row = screen.clickTargetOf(node) ?: return null
        val x = node.bounds.centerX
        val y = node.bounds.centerY
        if (x !in row.bounds.left until row.bounds.right || y !in row.bounds.top until row.bounds.bottom) return null
        val ancestors = generateSequence(row, screen::parentOf)
            .take(ObservationSnapshot.MAX_ACTION_PARENTS).map { it.nodeId }.toSet()
        if (screen.nodes.any { n ->
                n.isVisibleToUser && x in n.bounds.left until n.bounds.right && y in n.bounds.top until n.bounds.bottom &&
                    (n.isEditable || n.isCheckable || n.isPassword || !n.isEnabled ||
                        (n.isClickable && n.nodeId !in ancestors))
            }) return null
        return NormalizedPoint(x.toFloat() / screen.displayWidth, y.toFloat() / screen.displayHeight)
    }

    private fun pause(reason: String) = PlannerOutput.RequestTakeover(reason, "请手动打开目标聊天，再点“继续任务”。")

    private fun move(step: NavigationStep, action: AgentAction, reason: String,
                     expect: ActionExpectation = ActionExpectation.None) =
        PlannerOutput.ProposeAction(action, expect, reason, navigationStep = step)

    private fun wait(input: PlannerInput, step: NavigationStep, reason: String): PlannerOutput =
        if (step in input.visited) pause(reason) else move(step, AgentAction.Wait(650), "等待页面更新")

    private fun choose(view: Surface, node: UiNode, step: NavigationStep, reason: String): PlannerOutput {
        val screen = view.screen
        val anchor = screen.clickTargetOf(node)
        if (anchor != null && !anchor.isEditable && !anchor.isCheckable) {
            return move(step, AgentAction.Click(node.nodeId), reason, ActionExpectation.NodeStateChanged(node.nodeId))
        }
        // A custom-drawn list may expose text and touch bounds without ACTION_CLICK.
        // Only allow a visible exact row in a real list, never arbitrary static text.
        if (step != NavigationStep.OPEN_RESULT || anchor != null) return pause("这里没有可操作的入口。")
        val x = node.bounds.centerX
        val y = node.bounds.centerY
        if (screen.nodes.any { it.isVisibleToUser && (it.isEditable || it.isPassword || it.isCheckable ||
                it.isClickable || !it.isEnabled) && x in it.bounds.left until it.bounds.right &&
                y in it.bounds.top until it.bounds.bottom }) return pause("联系人所在位置有其他控件。")
        return move(step, AgentAction.Tap(NormalizedPoint(x.toFloat() / screen.displayWidth,
            y.toFloat() / screen.displayHeight)), reason, ActionExpectation.ViewportChanged)
    }

    fun next(input: PlannerInput): PlannerOutput {
        val screen = input.observation
        val visited = input.visited
        if (screen.packageName != packageName) {
            if (visited.isNotEmpty()) {
                return wait(input, NavigationStep.WAIT_APP, "目标应用还没有进入前台。")
            }
            return move(NavigationStep.LAUNCH, AgentAction.OpenApp(packageName), "打开目标应用",
                ActionExpectation.WindowPackage(packageName))
        }
        if (!screen.isReadable()) return pause("暂时无法读取应用界面。")
        val view = inspect(screen)
        val nodes = view.visible
        if (view.agreement) return PlannerOutput.RequestTakeover(
            "应用正在显示用户协议或隐私政策。", "请先自行阅读并选择。进入消息列表后，点“继续任务”。"
        )
        if (view.open) {
            return PlannerOutput.CompleteCandidate("已进入“$name”的聊天界面。", emptyMap(), this)
        }
        if (nodes.any { !it.isEditable && it.label() in loginLabels && screen.clickTargetOf(it) != null } &&
            view.search.isEmpty()) return pause("请先在应用中完成登录。")

        if (view.title && !view.composer && view.search.isEmpty() && NavigationStep.OPEN_PROFILE !in visited) {
            val enter = nodes.singleOrNull { it.label() == "发消息" && screen.clickTargetOf(it) != null }
            if (enter != null && nodes.none { it.isEditable }) {
                return choose(view, enter, NavigationStep.OPEN_PROFILE, "从资料页打开聊天")
            }
        }
        if (NavigationStep.OPEN_RESULT in visited || NavigationStep.OPEN_PROFILE in visited) {
            return wait(input, NavigationStep.WAIT_THREAD, "未能核对聊天标题和输入区。")
        }
        if (view.composer && view.search.isEmpty()) {
            if (NavigationStep.LEAVE_THREAD in visited || view.title) return pause("当前聊天与目标不一致。")
            val back = nodes.singleOrNull { n ->
                !n.isEditable && n.label() == "返回" && n.bounds.centerY < screen.displayHeight * .2f &&
                    n.bounds.centerX < screen.displayWidth * .3f && screen.clickTargetOf(n) != null
            }
            if (back != null) return choose(view, back, NavigationStep.LEAVE_THREAD, "返回会话列表")
            return move(NavigationStep.LEAVE_THREAD, AgentAction.Back, "返回会话列表")
        }
        if (view.search.size > 1) return pause("有多个搜索框，请先选定联系人搜索。")
        val field = view.search.singleOrNull()
        val typed = field?.text.orEmpty().trim()
        if (typed.isNotEmpty() && typed != name) return pause("搜索框里已有其他内容。")
        val sections = nodes.filter { !it.isEditable && (it.label() in sectionTitles || it.label() in unrelated) }
        val contacts = if (packageName == "com.tencent.mobileqq" && nodes.any { it.id() == "result_layout" }) {
            qqContacts(view)
        } else null
        if (contacts != null && field != null && typed.isBlank() && NavigationStep.FILTER in visited) {
            return wait(input, NavigationStep.WAIT_RESULTS, "未能确认搜索内容，请重新搜索。")
        }
        // The first batch may be replaced while QQ is still populating the other sections.
        if (contacts != null && typed == name && NavigationStep.FILTER in visited &&
            NavigationStep.WAIT_RESULTS !in visited) {
            return move(NavigationStep.WAIT_RESULTS, AgentAction.Wait(600), "等待搜索结果稳定")
        }
        val results = (contacts ?: nodes).filter { n ->
            if (!n.named() || n.isCheckable || n.isScrollable) return@filter false
            val section = sections.filter { it.bounds.top < n.bounds.top }.maxByOrNull { it.bounds.top }
            if (section?.label() in unrelated) return@filter false
            val row = screen.clickTargetOf(n)
            if (!isRowTitle(view, n, row)) return@filter false
            val listed = inList(screen, n, filteredContacts = typed == name && section != null)
            if (row == null) listed && (section != null || typed == name)
            else (listed || section != null || typed == name) &&
                !row.isEditable && !row.isCheckable && !row.isScrollable
        }.distinctBy { screen.clickTargetOf(it)?.nodeId ?: it.nodeId }.sortedBy { it.bounds.top }
        if (results.size > 1) {
            if (results.any { screen.clickTargetOf(it) == null }) return pause("发现多个同名联系人。")
            return PlannerOutput.AskUser("要打开哪一个“$name”？",
                results.mapIndexed { i, _ -> "第${i + 1}项 · $name" }, "chat:${screen.observationId}",
                "请按列表从上到下的顺序选择。", results.map { it.nodeId })
        }
        results.singleOrNull()?.let {
            return if (contacts != null) openContact(view, it)
                else choose(view, it, NavigationStep.OPEN_RESULT, "打开匹配的会话")
        }

        // QQ can hide the query editor once results arrive. Require our own filter step then.
        val filtered = typed == name || (field == null && NavigationStep.FILTER in visited)
        if (contacts != null && filtered && name.codePointCount(0, name.length) >= 2) {
            val matches = contacts.filter { it.label().endsWith(name) && it.label() != name }
            if (matches.size > 1) return pause("有多位联系人使用相同简称，请输入完整备注。")
            matches.singleOrNull()?.let { return openContact(view, it) }
        }

        if (field != null && NavigationStep.FILTER !in visited && typed != name) {
            // The QQ search field can be editable before its query listener is ready.
            if (packageName == "com.tencent.mobileqq" && NavigationStep.SEARCH in visited &&
                NavigationStep.SETTLE_SEARCH !in visited && NavigationStep.WAIT_SEARCH !in visited) {
                return move(NavigationStep.SETTLE_SEARCH, AgentAction.Wait(520), "等待搜索框就绪")
            }
            return move(NavigationStep.FILTER, AgentAction.SetText(field.nodeId, name), "搜索联系人",
                ActionExpectation.FieldEquals(field.nodeId, name))
        }
        if (field != null || NavigationStep.FILTER in visited) {
            if (contacts?.isEmpty() == true && NavigationStep.WAIT_RESULTS in visited &&
                NavigationStep.WAIT_EMPTY_RESULTS !in visited && nodes.none { it.id() == "title" }) {
                return move(NavigationStep.WAIT_EMPTY_RESULTS, AgentAction.Wait(1100), "等待联系人列表加载")
            }
            return wait(input, NavigationStep.WAIT_RESULTS, "没有找到名称完全匹配的联系人。")
        }
        if (NavigationStep.SEARCH in visited) {
            return wait(input, NavigationStep.WAIT_SEARCH, "未找到可确认的联系人搜索框。")
        }
        val search = nodes.filter { !it.isEditable && isSearch(it, screen) && screen.clickTargetOf(it) != null }
            .distinctBy { screen.clickTargetOf(it)?.nodeId }
        if (search.size == 1) return choose(view, search.single(), NavigationStep.SEARCH, "打开应用内搜索")
        val messages = nodes.singleOrNull { it.label() in setOf("消息", "聊天", "微信") &&
            it.bounds.centerY > screen.displayHeight * .78f && !it.isSelected && screen.clickTargetOf(it) != null }
        if (messages != null && NavigationStep.SHOW_MESSAGES !in visited) {
            return choose(view, messages, NavigationStep.SHOW_MESSAGES, "查看会话列表")
        }
        return wait(input, NavigationStep.WAIT_APP, "没有找到联系人或搜索入口。")
    }
}
