package dev.navis.agent.planner

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction

/** 规划器工作模式。 */
enum class AgentMode {
    DEMO_LOCAL,
    CLOUD_MULTI_MODEL,
    REALTIME_DUPLEX
}

/** 任务目标明确限定可操作应用、提交策略与步数和时间预算。 */
data class TaskGoal(
    val taskId: String,
    val title: String,
    val instruction: String,
    val allowedPackages: Set<String>,
    val sourcePackage: String? = null,
    val destinationPackage: String? = null,
    val requiredFields: Set<String> = emptySet(),
    val prohibitedKeywords: Set<String> = DEFAULT_PROHIBITED_KEYWORDS,
    val allowSubmit: Boolean = false,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val maxExecutionTimeMs: Long = DEFAULT_MAX_EXECUTION_TIME_MS
) {
    companion object {
        const val DEFAULT_MAX_STEPS: Int = 30
        const val DEFAULT_MAX_EXECUTION_TIME_MS: Long = 180_000L

        val DEFAULT_PROHIBITED_KEYWORDS: Set<String> = setOf(
            "发送", "模拟发送", "提交", "发布", "删除", "购买", "支付", "转账", "确认付款",
            "send", "submit", "publish", "delete", "purchase", "pay", "checkout"
        )
    }
}

/** 每个提取字段都保留来源应用与观察编号，供回读验证。 */
data class ExtractedField(
    val key: String,
    val value: String,
    val sourcePackage: String,
    val sourceObservationId: String,
    val verified: Boolean = false
)

/** 只传递最近步骤的必要摘要。 */
data class StepSummary(
    val stepId: String,
    val packageName: String,
    val actionSummary: String,
    val status: String,
    val note: String
)

/** 把当前观察、任务记忆与剩余预算作为一次规划的输入。 */
data class PlannerInput(
    val goal: TaskGoal,
    val observation: ObservationSnapshot,
    val extractedFields: Map<String, ExtractedField>,
    val userSelections: Map<String, String>,
    val historySummary: List<StepSummary>,
    val remainingSteps: Int,
    val remainingTimeMs: Long,
    val consecutiveNoProgressCount: Int = 0,
    val visited: Set<NavigationStep> = emptySet(),
    val openedChat: ChatTarget? = null
)

/** 规划器只能提出下一步，不能签发本地授权或直接调用执行器。 */
sealed interface PlannerOutput {
    data class ProposeAction(
        val action: AgentAction,
        val expect: ActionExpectation = ActionExpectation.None,
        val rationale: String,
        val extractedUpdates: Map<String, ExtractedField> = emptyMap(),
        val navigationStep: NavigationStep? = null,
        val openedChat: ChatTarget? = null
    ) : PlannerOutput

    data class AskUser(
        val question: String,
        val options: List<String> = emptyList(),
        val selectionKey: String = "user_choice",
        val reason: String,
        // 本机重名选择与当前快照一一对应；云端响应没有直接附带点击目标的权限。
        val nodeIds: List<String> = emptyList()
    ) : PlannerOutput

    data class RequestTakeover(
        val reason: String,
        val suggestedUserAction: String
    ) : PlannerOutput

    data class CompleteCandidate(
        val summary: String,
        val expectedFieldValues: Map<String, String>,
        val chat: ChatTarget? = null
    ) : PlannerOutput
}

/** The dispatcher rechecks the planning context immediately before each effect. */
interface Planner {
    val id: String
    val mode: AgentMode
    fun isCurrent(goal: TaskGoal): Boolean = true
    suspend fun proposeNext(input: PlannerInput): PlannerOutput
}
