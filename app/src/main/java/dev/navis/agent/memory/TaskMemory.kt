package dev.navis.agent.memory

import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.StepSummary
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.protocol.ActionReceipt
import dev.navis.agent.protocol.ProtocolErrorCode

/** 任务级内存，记录字段来源、选择、回执与无进展次数。 */
class TaskMemory(
    val goal: TaskGoal
) {
    private val _extractedFields = linkedMapOf<String, ExtractedField>()
    val extractedFields: Map<String, ExtractedField> get() = _extractedFields.toMap()

    private val _userSelections = linkedMapOf<String, String>()
    val userSelections: Map<String, String> get() = _userSelections.toMap()

    private val _executedStepIds = linkedSetOf<String>()
    val executedStepIds: Set<String> get() = _executedStepIds.toSet()

    private val _receipts = mutableListOf<ActionReceipt>()
    val receipts: List<ActionReceipt> get() = _receipts.toList()

    private val _history = mutableListOf<StepSummary>()
    val history: List<StepSummary> get() = _history.toList()

    var lastVerifiedSummary: String = "尚未执行动作"
        private set

    var consecutiveNoProgressCount: Int = 0
        private set

    var lastPageActionSignature: String? = null
        private set

    var consecutiveSameActionNoProgressCount: Int = 0
        private set

    var setTextFailureCount: Int = 0
        private set

    var lateRepliesDiscardedCount: Int = 0
        private set

    var dispatchedAfterStopCount: Int = 0
        private set

    var expectedFinalText: String? = null
    var readBackFinalText: String? = null
    var observedSimulatedSendCount: Int? = null

    fun putExtractedFields(updates: Map<String, ExtractedField>) {
        updates.forEach { (k, v) -> _extractedFields[k] = v }
    }

    fun recordUserSelection(key: String, value: String) {
        _userSelections[key] = value
    }

    fun markStepExecuted(stepId: String) {
        _executedStepIds.add(stepId)
    }

    fun recordReceipt(receipt: ActionReceipt, packageName: String, actionSummary: String) {
        _receipts.add(receipt)
        _history.add(
            StepSummary(
                stepId = receipt.stepId,
                packageName = packageName,
                actionSummary = actionSummary,
                status = receipt.status.name,
                note = receipt.redactedEvidence
            )
        )
    }

    fun updateLastVerifiedSummary(summary: String) {
        lastVerifiedSummary = summary
    }

    fun resetRetryWindow() {
        consecutiveNoProgressCount = 0
        consecutiveSameActionNoProgressCount = 0
        lastPageActionSignature = null
        resetSetTextFailures()
    }

    fun recordProgress(pageActionSignature: String, madeProgress: Boolean) {
        if (madeProgress) {
            consecutiveNoProgressCount = 0
            consecutiveSameActionNoProgressCount = 0
            lastPageActionSignature = pageActionSignature
        } else {
            consecutiveNoProgressCount += 1
            if (lastPageActionSignature == pageActionSignature) {
                consecutiveSameActionNoProgressCount += 1
            } else {
                lastPageActionSignature = pageActionSignature
                consecutiveSameActionNoProgressCount = 1
            }
        }
    }

    fun recordSetTextFailure(): Int {
        setTextFailureCount += 1
        return setTextFailureCount
    }

    fun resetSetTextFailures() {
        setTextFailureCount = 0
    }

    fun incrementLateRepliesDiscarded() {
        lateRepliesDiscardedCount += 1
    }

    fun incrementDispatchedAfterStop() {
        dispatchedAfterStopCount += 1
    }

    fun lastErrorCode(): ProtocolErrorCode {
        return _receipts.lastOrNull()?.errorCode ?: ProtocolErrorCode.NONE
    }
}
