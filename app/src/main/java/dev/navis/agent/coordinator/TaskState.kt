package dev.navis.agent.coordinator

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.ConfirmationRequest
import dev.navis.agent.protocol.ActionReceipt

/** 界面、通知和悬浮条共享任务状态，等待选择时应打开应用，禁止直接恢复。 */
enum class TaskStatus(val label: String, val active: Boolean = false) {
    IDLE("空闲"),
    RUNNING("执行中", true),
    PAUSED("已暂停", true),
    WAITING_USER_CHOICE("等待选择", true),
    WAITING_USER_CONFIRMATION("等待确认", true),
    WAITING_USER_TAKEOVER("需要接管", true),
    COMPLETED("已完成"),
    PARTIAL_COMPLETED("部分完成"),
    STOPPED("已停止"),
    FAILED("未完成");

    val needsInput get() = this == WAITING_USER_CHOICE || this == WAITING_USER_CONFIRMATION
    val controlLabel get() = when {
        needsInput -> "查看"
        this == RUNNING -> "暂停"
        else -> "继续"
    }
}

typealias PendingUserChoice = PlannerOutput.AskUser

data class TakeoverPrompt(
    val reason: String,
    val suggestedUserAction: String
)

/**
 * 运行状态只暴露不可变快照，界面不持有执行器或无障碍控件。
 */
data class TaskRunSnapshot(
    val taskId: String = "",
    val title: String = "",
    val instruction: String = "",
    val allowedPackages: Set<String> = emptySet(),
    val revision: Long = 0L,
    val status: TaskStatus = TaskStatus.IDLE,
    val currentStepLabel: String = "空闲",
    val stepsExecuted: Int = 0,
    val maxSteps: Int = TaskGoal.DEFAULT_MAX_STEPS,
    val elapsedActiveMs: Long = 0L,
    val maxExecutionTimeMs: Long = TaskGoal.DEFAULT_MAX_EXECUTION_TIME_MS,
    val extractedFields: Map<String, ExtractedField> = emptyMap(),
    val receipts: List<ActionReceipt> = emptyList(),
    val lastVerifiedSummary: String = "尚未执行任务",
    val stopOrCompletionReason: String = "",
    val expectedFinalText: String? = null,
    val readBackFinalText: String? = null,
    val simulatedSendCount: Int? = null,
    val lateRepliesDiscardedCount: Int = 0,
    val dispatchedAfterStopCount: Int = 0,
    val pendingChoice: PendingUserChoice? = null,
    val pendingConfirmation: ConfirmationRequest? = null,
    val takeoverPrompt: TakeoverPrompt? = null,
    val latestObservation: ObservationSnapshot? = null,
    val latestScreenshotStatus: String = "未触发"
)

/**
 * 保留可注入的测试时序，正式构建默认使用空实现。
 */
interface CoordinatorHooks {
    suspend fun beforePlannerProposal(stepIndex: Int) {}
    fun shouldProbeScreenshot(): Boolean = false
}

object NoOpCoordinatorHooks : CoordinatorHooks
