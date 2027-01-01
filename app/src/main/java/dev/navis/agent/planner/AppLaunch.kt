package dev.navis.agent.planner

import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.providers.InstalledAppInfo
import dev.navis.agent.providers.AppScope
import java.text.Normalizer

/** 明确的启动指令先在手机上解析。未找到或范围外的名称绝不交给模型猜测。 */
internal object AppLaunch {
    private val launch = Regex("""^(?:(?:你好|麻烦你?|请你?|帮我|给我|我想|替我)[，,\s]*){0,4}(?:打开|启动|运行|切换到|切到|open\s+)(?:一下)?\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val reversedLaunch = Regex("""^(?:请|帮我|请帮我)?把\s*(.+?)\s*(?:打开|启动)(?:一下)?$""")
    private val boundary = Regex("""[,，。;；!！?？\n]|(?:然后|接着|并且|帮我|(?:并|再|后)?(?:进入|切换到|切换至|前往|切到|跳转到|跳到|查看|查一下|搜索|发消息给|找到|打开|点开|查找))""")
    private val spaces = Regex("""\s+""")
    private val appSuffix = Regex("""(?:应用程序|应用|软件|app)$""")
    private val aliases = mapOf(
        "微信" to "com.tencent.mm", "wechat" to "com.tencent.mm", "weixin" to "com.tencent.mm",
        "企业微信" to "com.tencent.wework", "wecom" to "com.tencent.wework",
        "微信读书" to "com.tencent.weread", "qq" to "com.tencent.mobileqq",
        "支付宝" to "com.eg.android.AlipayGphone", "alipay" to "com.eg.android.AlipayGphone",
        "系统设置" to "com.android.settings", "设置" to "com.android.settings"
    )

    private fun name(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .trim(' ', '「', '」', '“', '”', '"', '《', '》', '‘', '’').lowercase().replace(spaces, "")

    /** 先按完整名称匹配，避免把“微信读书”截断成“微信”。不使用包名后缀或相似度。 */
    private fun matches(key: String, apps: List<InstalledAppInfo>): List<InstalledAppInfo> {
        if (key.isEmpty()) return emptyList()
        aliases[key]?.let { pkg -> return apps.filter { it.packageName == pkg } }
        apps.firstOrNull { it.packageName.equals(key, true) }?.let { return listOf(it) }
        return apps.filter { name(it.label) == key }
    }

    /** 只向远端提供本次提及的应用和当前前台应用，避免“全部”模式上传整份安装列表。 */
    fun relevant(input: PlannerInput, installed: List<InstalledAppInfo>): Set<String> {
        val text = name(input.goal.instruction)
        return installed.asSequence().filter { app ->
            app.packageName in input.goal.allowedPackages && (
                app.packageName == input.observation.packageName ||
                    app.label.isNotBlank() && text.contains(name(app.label)) ||
                    text.contains(app.packageName.lowercase()) ||
                    aliases.any { (alias, pkg) -> pkg == app.packageName && text.contains(alias) })
        }.map { it.packageName }.toSet()
    }

    private data class Match(
        val label: String, val tail: String, val candidates: List<InstalledAppInfo>, val installed: Boolean
    ) {
        val issue get() = when {
            !installed -> "未找到“$label”，请检查应用名称和安装状态。"
            candidates.isEmpty() -> "“$label”未在允许范围内，请在“应用范围”勾选它。"
            else -> null
        }
    }

    private fun lookup(text: String, installed: List<InstalledAppInfo>, allowed: Set<String>): Match? {
        val command = text.trim().trimEnd('。', '!', '！', '?', '？', '，', ',')
        val request = (launch.matchEntire(command) ?: reversedLaunch.matchEntire(command))
            ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val separator = boundary.find(request, startIndex = 1)?.range?.first ?: request.length
        val exact = matches(name(request), installed)
        val cut = if (exact.isNotEmpty()) request.length else separator
        val raw = request.take(cut).trim()
        val tail = request.drop(cut).trimStart('，', ',', '。', '；', ';', ' ', '\n')
        val key = name(raw)
        val found = exact.ifEmpty { if (cut != request.length) matches(key, installed) else emptyList() }
            .ifEmpty { if (appSuffix.containsMatchIn(key)) matches(key.replace(appSuffix, ""), installed) else emptyList() }
        return Match(raw, tail, found.filter { it.packageName in allowed }, found.isNotEmpty())
    }

    /** 输入框保留原文供用户直接修正，规划时仍按当前安装状态再核对一次。 */
    fun issue(text: String, scope: AppScope) = lookup(text, scope.apps, scope.selected)?.issue

    sealed interface Route
    data class Pause(val response: PlannerOutput) : Route

    /** Keep the contact, search results and conversation content out of provider input. */
    data class Tool(val app: InstalledAppInfo, val chat: ChatTarget?) : Route {
        val operation get() = if (chat == null) "OPEN_APP" else "OPEN_CHAT"

        fun run(input: PlannerInput): PlannerOutput {
            if (chat != null) {
                val resolved = input.openedChat?.takeIf { it.packageName == app.packageName }
                return (resolved ?: chat).next(input)
            }
            if (input.observation.packageName == app.packageName) {
                return PlannerOutput.CompleteCandidate("已打开“${app.label}”。", emptyMap())
            }
            if (input.historySummary.any { it.packageName == app.packageName }) {
                return PlannerOutput.RequestTakeover("“${app.label}”离开了前台。", "请检查应用能否正常打开。")
            }
            return PlannerOutput.ProposeAction(
                AgentAction.OpenApp(app.packageName), ActionExpectation.WindowPackage(app.packageName), "打开${app.label}"
            )
        }
    }

    fun bind(input: PlannerInput, installed: List<InstalledAppInfo>): Route? {
        val match = lookup(input.goal.instruction, installed, input.goal.allowedPackages) ?: return null
        match.issue?.let { return Pause(PlannerOutput.RequestTakeover(it, "请修改指令或应用范围后重新开始。")) }
        val (raw, tail, allowed) = match
        val choice = "launch:" + name(raw)
        fun label(app: InstalledAppInfo) = "${app.label} · ${app.packageName}"
        val answer = input.userSelections[choice]
        val target = if (answer != null) {
            allowed.find { label(it) == answer }
                ?: return Pause(PlannerOutput.RequestTakeover("所选应用已不可用。", "请重新选择应用。"))
        } else allowed.singleOrNull() ?: return Pause(PlannerOutput.AskUser(
            "要打开哪个“$raw”？", allowed.map(::label), choice, "发现同名应用，请按包名选择。"
        ))
        val chat = ChatTarget.parse(target.packageName, tail)
        if (chat == null && tail.isNotEmpty() &&
            (input.observation.packageName == target.packageName ||
                input.historySummary.any { it.packageName == target.packageName })) return null
        return Tool(target, chat)
    }
}
