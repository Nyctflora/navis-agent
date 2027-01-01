package dev.navis.agent.coordinator

import dev.navis.agent.executor.ActionExecutor
import dev.navis.agent.executor.ExecutionContext
import dev.navis.agent.executor.ExecutionResult
import dev.navis.agent.memory.TaskMemory
import dev.navis.agent.perception.LocateResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.ObservationSource
import dev.navis.agent.perception.SemanticNodeMatcher
import dev.navis.agent.perception.SensitiveRedactor
import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.ChatTarget
import dev.navis.agent.planner.NavigationStep
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.ConfirmationRequest
import dev.navis.agent.policy.PolicyDecision
import dev.navis.agent.policy.PolicyEngine
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.ActionReceipt
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.NormalizedPoint
import dev.navis.agent.protocol.ProtocolErrorCode
import dev.navis.agent.protocol.ProtocolJson
import dev.navis.agent.protocol.ReceiptStatus
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenSource
import dev.navis.agent.verifier.ResultVerifier
import dev.navis.agent.verifier.VerificationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 任务调度入口。所有规划器都经过读屏、决策、策略、执行和回读验证。 */
class TaskCoordinator(
    private val observationSource: ObservationSource,
    private val screenSource: ScreenSource,
    private val policyEngine: PolicyEngine,
    private val actionExecutor: ActionExecutor,
    private val verifier: ResultVerifier = ResultVerifier(),
    private val selfPackageName: String = "dev.navis.agent",
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val hooks: CoordinatorHooks = NoOpCoordinatorHooks
) {
    private val _state = MutableStateFlow(TaskRunSnapshot())
    val state: StateFlow<TaskRunSnapshot> = _state.asStateFlow()

    private val revisionCounter = AtomicLong(0L)
    private val stepSequence = AtomicInteger(0)
    private val isStoppedFlag = AtomicBoolean(false)

    private var activeGoal: TaskGoal? = null
    private var activePlanner: Planner? = null
    private var activeMemory: TaskMemory? = null
    private var activeJob: Job? = null
    private var activeBudgetAccumulatedMs: Long = 0L
    private var activeSegmentStartMs: Long? = null
    private var pendingEnvelopeAwaitingConfirmation: ActionEnvelope? = null
    private var pendingObservationAwaitingConfirmation: ObservationSnapshot? = null

    private val stateLock = Any()

    companion object {
        private const val MAX_SET_TEXT_FAILURES = 3
        private const val MAX_SAME_ACTION_NO_PROGRESS = 2
        private const val MAX_STALE_RETRIES_PER_TASK = 6
    }

    /** 开始新任务，清空旧记忆和授权，并分配新的修订号。 */
    fun startTask(goal: TaskGoal, planner: Planner): Job {
        val myRevision: Long
        synchronized(stateLock) {
            cancelRunningJobLocked()
            policyEngine.invalidateGrants()
            isStoppedFlag.set(false)
            stepSequence.set(0)
            activeBudgetAccumulatedMs = 0L
            activeSegmentStartMs = clockMs()
            pendingEnvelopeAwaitingConfirmation = null
            pendingObservationAwaitingConfirmation = null

            activeGoal = goal
            activePlanner = planner
            activeMemory = TaskMemory(goal)
            myRevision = revisionCounter.incrementAndGet()

            publishStateLocked(
                status = TaskStatus.RUNNING,
                stepLabel = "初始化任务并检查连接",
                reason = "",
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = null,
                latestObservation = null,
                screenshotStatus = "未触发"
            )
        }
        return launchLoop(myRevision)
    }

    /** 暂停计时，保留已验证的结果与尚未处理的选择。 */
    fun pause(reason: String = "用户已暂停任务") {
        synchronized(stateLock) {
            if (_state.value.status != TaskStatus.RUNNING &&
                _state.value.status != TaskStatus.WAITING_USER_CHOICE &&
                _state.value.status != TaskStatus.WAITING_USER_CONFIRMATION &&
                _state.value.status != TaskStatus.WAITING_USER_TAKEOVER
            ) {
                return
            }
            freezeActiveClockLocked()
            revisionCounter.incrementAndGet()
            cancelRunningJobLocked()
            publishStateLocked(
                status = TaskStatus.PAUSED,
                stepLabel = "已暂停",
                reason = reason,
                pendingChoice = _state.value.pendingChoice,
                pendingConfirmation = null,
                takeoverPrompt = null
            )
        }
    }

    /** 交出页面控制权。恢复时重新观察，避免使用接管前的坐标。 */
    fun requestUserTakeover(
        reason: String = "已交由用户手动接管",
        suggestedUserAction: String = "处理完后点“继续任务”。"
    ) {
        synchronized(stateLock) {
            if (activeGoal == null) return
            freezeActiveClockLocked()
            revisionCounter.incrementAndGet()
            cancelRunningJobLocked()
            publishStateLocked(
                status = TaskStatus.WAITING_USER_TAKEOVER,
                stepLabel = "等待用户接管",
                reason = reason,
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = TakeoverPrompt(reason, suggestedUserAction)
            )
        }
    }

    /** 先使执行凭据失效，再取消协程；迟到的响应无法继续派发动作。 */
    fun stop(reason: String = "用户已停止任务") {
        synchronized(stateLock) {
            freezeActiveClockLocked()
            isStoppedFlag.set(true)
            revisionCounter.incrementAndGet()
            cancelRunningJobLocked()
            policyEngine.invalidateGrants(activeGoal?.taskId)
            pendingEnvelopeAwaitingConfirmation = null
            pendingObservationAwaitingConfirmation = null

            val lastVerified = activeMemory?.lastVerifiedSummary ?: "尚未执行动作"
            publishStateLocked(
                status = TaskStatus.STOPPED,
                stepLabel = "已停止",
                reason = "$reason（最后已核实状态：$lastVerified）",
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = null
            )
        }
    }

    /** 仅允许从暂停或接管状态恢复，恢复前先检查无障碍服务。 */
    fun resume(): Job? {
        val myRevision: Long
        synchronized(stateLock) {
            val currentStatus = _state.value.status
            if (currentStatus != TaskStatus.PAUSED &&
                currentStatus != TaskStatus.WAITING_USER_TAKEOVER
            ) {
                return null
            }
            if (activeGoal == null || activePlanner == null || activeMemory == null) return null
            if (!observationSource.isConnected()) {
                publishStateLocked(
                    status = TaskStatus.PAUSED,
                    stepLabel = "等待无障碍服务恢复",
                    reason = "无障碍服务尚未连接，请在系统设置中启用后再继续。",
                    pendingChoice = null,
                    pendingConfirmation = null,
                    takeoverPrompt = null
                )
                return null
            }
            // A manual intervention starts a new retry window, not a new task budget.
            activeMemory?.resetRetryWindow()
            isStoppedFlag.set(false)
            activeSegmentStartMs = clockMs()
            myRevision = revisionCounter.incrementAndGet()
            publishStateLocked(
                status = TaskStatus.RUNNING,
                stepLabel = "恢复执行并重新读屏",
                reason = "",
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = null
            )
        }
        return launchLoop(myRevision)
    }

    /** 记录与当前问题绑定的选项，避免沿用旧页面的选择。 */
    fun submitUserChoice(selectionKey: String, selectedOption: String): Job? {
        val selectedTarget: SelectedTarget?
        val myRevision: Long
        synchronized(stateLock) {
            val snapshot = _state.value
            if (snapshot.status != TaskStatus.WAITING_USER_CHOICE) return null
            val choice = snapshot.pendingChoice ?: return null
            val index = choice.options.indexOf(selectedOption)
            if (choice.selectionKey != selectionKey || selectedOption.isBlank() ||
                (choice.options.isNotEmpty() && index < 0)) return null
            val memory = activeMemory ?: return null
            selectedTarget = if (choice.nodeIds.isEmpty()) {
                memory.recordUserSelection(selectionKey, selectedOption)
                null
            } else {
                val before = snapshot.latestObservation ?: return null
                val id = choice.nodeIds.getOrNull(index) ?: return null
                val position = before.nodes.indexOfFirst { it.nodeId == id }
                if (position < 0) return null
                SelectedTarget(before, position)
            }
            memory.updateLastVerifiedSummary("用户已选择：$selectedOption")
            isStoppedFlag.set(false)
            activeSegmentStartMs = clockMs()
            myRevision = revisionCounter.incrementAndGet()
            publishStateLocked(
                status = TaskStatus.RUNNING,
                stepLabel = "已收到用户选择，继续执行",
                reason = "",
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = null
            )
        }
        return launchLoop(myRevision, target = selectedTarget)
    }

    /** 审批单个敏感动作。授权只对当前任务、页面和动作内容有效。 */
    fun respondToConfirmation(approved: Boolean): Job? {
        val myRevision: Long
        synchronized(stateLock) {
            if (_state.value.status != TaskStatus.WAITING_USER_CONFIRMATION) return null
            val req = _state.value.pendingConfirmation ?: return null
            if (!approved) {
                stop("用户拒绝了敏感操作确认：${req.targetSummary}")
                return null
            }
            policyEngine.recordUserConfirmation(req)
            isStoppedFlag.set(false)
            activeSegmentStartMs = clockMs()
            // 保留确认时的修订号，使授权只适用于这一步。
            myRevision = revisionCounter.get()
            publishStateLocked(
                status = TaskStatus.RUNNING,
                stepLabel = "已确认，执行授权动作",
                reason = "",
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = null
            )
        }
        return launchLoop(myRevision, resumeConfirmedEnvelope = true)
    }

    /** 锁屏或服务断开时中止派发，保留可恢复的执行状态。 */
    fun onExternalInterrupt(reason: String) {
        synchronized(stateLock) {
            if (_state.value.status == TaskStatus.RUNNING) {
                pause(reason)
            }
        }
    }

    /** 更新目标使旧决策失效，并让新规划器读取当前页面。 */
    fun updateGoal(newGoal: TaskGoal, planner: Planner? = null): Job? {
        val myRevision: Long
        synchronized(stateLock) {
            val effectivePlanner = planner ?: activePlanner ?: return null
            freezeActiveClockLocked()
            cancelRunningJobLocked()
            policyEngine.invalidateGrants(activeGoal?.taskId)
            activeGoal = newGoal
            activePlanner = effectivePlanner
            activeMemory = TaskMemory(newGoal)
            isStoppedFlag.set(false)
            activeSegmentStartMs = clockMs()
            myRevision = revisionCounter.incrementAndGet()
            publishStateLocked(
                status = TaskStatus.RUNNING,
                stepLabel = "目标已更新，重新读屏核对",
                reason = "",
                pendingChoice = null,
                pendingConfirmation = null,
                takeoverPrompt = null
            )
        }
        return launchLoop(myRevision)
    }

    /** 释放本次任务引用和记录，回到空闲状态。 */
    fun resetToIdle() {
        synchronized(stateLock) {
            cancelRunningJobLocked()
            isStoppedFlag.set(false)
            policyEngine.invalidateGrants()
            activeGoal = null
            activePlanner = null
            activeMemory = null
            activeBudgetAccumulatedMs = 0L
            activeSegmentStartMs = null
            _state.value = TaskRunSnapshot()
        }
    }

    private data class SelectedTarget(val before: ObservationSnapshot, val position: Int)

    private fun launchLoop(
        expectedRevision: Long,
        resumeConfirmedEnvelope: Boolean = false,
        target: SelectedTarget? = null
    ): Job {
        // 先登记再启动，旧版本的协程不能覆盖新任务的取消句柄。
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            runLoop(expectedRevision, resumeConfirmedEnvelope, target)
        }
        synchronized(stateLock) {
            if (isRevisionActive(expectedRevision)) activeJob = job else job.cancel()
        }
        job.start()
        return job
    }

    private suspend fun runLoop(
        myRevision: Long,
        resumeConfirmedEnvelope: Boolean,
        target: SelectedTarget?
    ) {
        val visited = mutableSetOf<NavigationStep>()
        var openedChat: ChatTarget? = null
        var pendingTarget = target
        var staleRecoveryCount = 0
        var executePendingConfirmed = resumeConfirmedEnvelope
        var returning = _state.value.latestObservation?.takeIf { it.packageName != selfPackageName }

        try {
            while (isRevisionActive(myRevision)) {
                val goal = synchronized(stateLock) { activeGoal } ?: return
                val planner = synchronized(stateLock) { activePlanner } ?: return
                val memory = synchronized(stateLock) { activeMemory } ?: return

                if (!observationSource.isConnected()) {
                    synchronized(stateLock) {
                        if (isRevisionActive(myRevision)) {
                            freezeActiveClockLocked()
                            revisionCounter.incrementAndGet()
                            publishStateLocked(
                                status = TaskStatus.PAUSED,
                                stepLabel = "无障碍服务已断开",
                                reason = "执行期间无障碍服务已断开，请重新启用后点“继续任务”。"
                            )
                        }
                    }
                    return
                }

                // 暂停期间的墙钟时间不计入执行预算。
                val remainingSteps = goal.maxSteps - memory.executedStepIds.size
                val remainingTimeMs = goal.maxExecutionTimeMs - currentActiveElapsedMs()
                if (remainingSteps <= 0 || remainingTimeMs <= 0L) {
                    finalizeWithBudgetExhausted(myRevision, memory, remainingSteps, remainingTimeMs)
                    return
                }

                updateRunningStepLabel(myRevision, "正在读取当前页面快照")
                val previous = returning
                returning = null
                val obs = if (previous == null) observationSource.captureWhenReady(selfPackageName)
                    else captureAfterReturn(previous.takeIf { pendingTarget != null || executePendingConfirmed })

                val screenshotStatus = if (hooks.shouldProbeScreenshot()) {
                    probeScreenshotStatus()
                } else {
                    if (screenSource.isAvailable()) "可用（按需）" else "不可用（仅组件树）"
                }

                if (!isRevisionActive(myRevision)) {
                    recordLateDiscardIfStopped(memory)
                    return
                }

                obs?.let {
                    verifier.extractSimulatedSendCount(it)?.let { count ->
                        memory.observedSimulatedSendCount = count
                    }
                }

                if (obs == null || !obs.isReadable()) {
                    val reason = when {
                        obs == null -> "暂时读不到页面，请切回目标应用。"
                        obs.isProtectedWindow -> "当前页面受系统保护，请手动完成这一步。"
                        else -> "当前页面没有可操作的内容。"
                    }
                    synchronized(stateLock) {
                        if (isRevisionActive(myRevision)) {
                            freezeActiveClockLocked()
                            revisionCounter.incrementAndGet()
                            publishStateLocked(
                                status = TaskStatus.WAITING_USER_TAKEOVER,
                                stepLabel = "页面不可读，请求接管",
                                reason = reason,
                                takeoverPrompt = TakeoverPrompt(
                                    reason = reason,
                                    suggestedUserAction = "准备好后点“继续任务”。"
                                ),
                                latestObservation = obs,
                                screenshotStatus = screenshotStatus
                            )
                        }
                    }
                    return
                }

                synchronized(stateLock) {
                    if (isRevisionActive(myRevision)) {
                        publishStateLocked(
                            status = TaskStatus.RUNNING,
                            stepLabel = "正在规划下一步（${obs.packageName.substringAfterLast('.')}）",
                            reason = "",
                            latestObservation = obs,
                            screenshotStatus = screenshotStatus
                        )
                    }
                }

                // 每次读屏都会分配新序号。复核同一窗口及完整控件树后，仅执行原始授权动作。
                if (executePendingConfirmed) {
                    executePendingConfirmed = false
                    val (confirmed, before) = synchronized(stateLock) {
                        if (!isRevisionActive(myRevision)) return
                        val pending = pendingEnvelopeAwaitingConfirmation to pendingObservationAwaitingConfirmation
                        pendingEnvelopeAwaitingConfirmation = null
                        pendingObservationAwaitingConfirmation = null
                        pending
                    }
                    if (confirmed == null || before == null || !before.sameInteractiveScreen(obs)) {
                        policyEngine.invalidateGrants(goal.taskId)
                        requestTakeoverInternal(myRevision, "确认期间页面已变化，请核对后继续。", obs)
                        return
                    }
                    if (!evaluateAndExecuteEnvelope(confirmed, before, goal, memory, myRevision)) return
                    continue
                }

                hooks.beforePlannerProposal(stepSequence.get())
                if (!isRevisionActive(myRevision)) return

                // 同名条目只消费一次。核对完整页面，使用新快照的节点编号，再走常规策略和派发检查。
                val fromChoice = pendingTarget != null
                val proposal = pendingTarget?.let { choice ->
                    pendingTarget = null
                    if (!choice.before.sameInteractiveScreen(obs)) {
                        requestTakeoverInternal(myRevision, "选择期间页面已变化，请核对后继续。", obs)
                        return
                    }
                    val nodeId = obs.nodes[choice.position].nodeId
                    PlannerOutput.ProposeAction(
                        AgentAction.Click(nodeId), ActionExpectation.NodeStateChanged(nodeId), "点击所选条目"
                    )
                } ?: planner.proposeNext(
                    PlannerInput(
                        goal = goal,
                        observation = obs,
                        extractedFields = memory.extractedFields,
                        userSelections = memory.userSelections,
                        historySummary = memory.history.takeLast(12),
                        remainingSteps = remainingSteps,
                        remainingTimeMs = remainingTimeMs,
                        consecutiveNoProgressCount = memory.consecutiveNoProgressCount,
                        visited = visited.toSet(),
                        openedChat = openedChat
                    )
                )

                // 中断或换目标后，丢弃迟到的模型响应。
                if (!isRevisionActive(myRevision)) {
                    recordLateDiscardIfStopped(memory)
                    return
                }

                when (proposal) {
                    is PlannerOutput.AskUser -> {
                        val stepId = nextStepId()
                        val receipt = ActionReceipt(
                            stepId = stepId,
                            revision = myRevision,
                            actionType = "ASK_USER",
                            status = ReceiptStatus.AWAITING_USER,
                            elapsedMs = 0L,
                            beforeObservationId = obs.observationId,
                            afterObservationId = null,
                            redactedEvidence = proposal.question
                        )
                        memory.recordReceipt(receipt, obs.packageName, "ASK_USER: ${proposal.question}")
                        synchronized(stateLock) {
                            if (isRevisionActive(myRevision)) {
                                freezeActiveClockLocked()
                                revisionCounter.incrementAndGet()
                                publishStateLocked(
                                    status = TaskStatus.WAITING_USER_CHOICE,
                                    stepLabel = "等待用户选择",
                                    reason = proposal.reason,
                                    pendingChoice = proposal,
                                    latestObservation = obs,
                                    screenshotStatus = screenshotStatus
                                )
                            }
                        }
                        return
                    }

                    is PlannerOutput.RequestTakeover -> {
                        val stepId = nextStepId()
                        val receipt = ActionReceipt(
                            stepId = stepId,
                            revision = myRevision,
                            actionType = "REQUEST_TAKEOVER",
                            status = ReceiptStatus.AWAITING_USER,
                            elapsedMs = 0L,
                            beforeObservationId = obs.observationId,
                            afterObservationId = null,
                            redactedEvidence = proposal.reason
                        )
                        memory.recordReceipt(receipt, obs.packageName, "TAKEOVER: ${proposal.reason}")
                        synchronized(stateLock) {
                            if (isRevisionActive(myRevision)) {
                                freezeActiveClockLocked()
                                revisionCounter.incrementAndGet()
                                publishStateLocked(
                                    status = TaskStatus.WAITING_USER_TAKEOVER,
                                    stepLabel = "请求用户接管",
                                    reason = proposal.reason,
                                    takeoverPrompt = TakeoverPrompt(
                                        reason = proposal.reason,
                                        suggestedUserAction = proposal.suggestedUserAction
                                    ),
                                    latestObservation = obs,
                                    screenshotStatus = screenshotStatus
                                )
                            }
                        }
                        return
                    }

                    is PlannerOutput.CompleteCandidate -> {
                        val stepId = nextStepId()
                        val expectedComposite = proposal.expectedFieldValues["draft_text"]
                            ?: proposal.expectedFieldValues.values.joinToString("，")
                        memory.expectedFinalText = expectedComposite

                        val verifyOutcome = verifier.verifyCompletion(
                            expectedPackage = goal.destinationPackage,
                            expectedFieldValues = proposal.expectedFieldValues,
                            chat = proposal.chat,
                            currentObservation = obs
                        )
                        when (verifyOutcome) {
                            is VerificationResult.Verified -> {
                                memory.readBackFinalText = verifyOutcome.readBackValue
                                memory.updateLastVerifiedSummary(proposal.summary)
                                memory.recordReceipt(
                                    ActionReceipt(
                                        stepId = stepId,
                                        revision = myRevision,
                                        actionType = "FINISH",
                                        status = ReceiptStatus.VERIFIED,
                                        elapsedMs = 0L,
                                        beforeObservationId = obs.observationId,
                                        afterObservationId = obs.observationId,
                                        redactedEvidence = verifyOutcome.evidence
                                    ),
                                    obs.packageName,
                                    "FINISH: ${proposal.summary}"
                                )
                                synchronized(stateLock) {
                                    if (isRevisionActive(myRevision)) {
                                        freezeActiveClockLocked()
                                        publishStateLocked(
                                            status = TaskStatus.COMPLETED,
                                            stepLabel = "任务已完成",
                                            reason = proposal.summary,
                                            latestObservation = obs,
                                            screenshotStatus = screenshotStatus
                                        )
                                    }
                                }
                                return
                            }

                            is VerificationResult.Conflict,
                            is VerificationResult.NoChange,
                            is VerificationResult.Unverifiable -> {
                                memory.recordReceipt(
                                    ActionReceipt(
                                        stepId = stepId,
                                        revision = myRevision,
                                        actionType = "FINISH",
                                        status = ReceiptStatus.VERIFICATION_CONFLICT,
                                        elapsedMs = 0L,
                                        beforeObservationId = obs.observationId,
                                        afterObservationId = obs.observationId,
                                        redactedEvidence = verifyOutcome.evidence,
                                        errorCode = ProtocolErrorCode.VERIFICATION_FAILED
                                    ),
                                    obs.packageName,
                                    "FINISH_REJECTED"
                                )
                                synchronized(stateLock) {
                                    if (isRevisionActive(myRevision)) {
                                        freezeActiveClockLocked()
                                        publishStateLocked(
                                            status = TaskStatus.PARTIAL_COMPLETED,
                                            stepLabel = "复核未通过，任务仅部分完成",
                                            reason = verifyOutcome.evidence,
                                            latestObservation = obs,
                                            screenshotStatus = screenshotStatus
                                        )
                                    }
                                }
                                return
                            }
                        }
                    }

                    is PlannerOutput.ProposeAction -> {
                        if (proposal.extractedUpdates.isNotEmpty()) {
                            memory.putExtractedFields(proposal.extractedUpdates)
                            val extractedText = memory.extractedFields.values.joinToString("，") { it.value }
                            memory.updateLastVerifiedSummary("已提取字段：$extractedText")
                        }

                        val stepId = nextStepId()
                        val targetPackage = (proposal.action as? AgentAction.OpenApp)?.packageName ?: obs.packageName
                        val envelope = ActionEnvelope(
                            version = ActionEnvelope.PROTOCOL_VERSION,
                            taskId = goal.taskId,
                            revision = myRevision,
                            stepId = stepId,
                            observationId = obs.observationId,
                            packageName = targetPackage,
                            action = proposal.action,
                            expect = proposal.expect
                        )

                        // 派发前重新读屏，无法唯一重定位时重新规划。
                        if (requiresLiveWindowFreshness(envelope.action)) {
                            val liveObs = observationSource.captureObservation(excludePackageName = selfPackageName)
                            if (!isRevisionActive(myRevision)) {
                                recordLateDiscardIfStopped(memory)
                                return
                            }
                            // 同名条目按用户选定的位置派发，必须再次确认整页未变。
                            val fresh = liveObs != null && if (fromChoice || proposal.navigationStep != null) obs.sameInteractiveScreen(liveObs)
                                else isActionStillFresh(envelope.action, obs, liveObs)
                            if (!fresh) {
                                staleRecoveryCount += 1
                                val staleReason = buildStaleReason(obs, liveObs)
                                memory.recordReceipt(
                                    ActionReceipt(
                                        stepId = stepId,
                                        revision = myRevision,
                                        actionType = ProtocolJson.actionTypeName(envelope.action),
                                        status = ReceiptStatus.DISCARDED_STALE,
                                        elapsedMs = 0L,
                                        beforeObservationId = obs.observationId,
                                        afterObservationId = liveObs?.observationId,
                                        redactedEvidence = staleReason,
                                        errorCode = ProtocolErrorCode.STALE_OBSERVATION
                                    ),
                                    obs.packageName,
                                    "DISCARDED_STALE"
                                )
                                synchronized(stateLock) {
                                    if (isRevisionActive(myRevision)) {
                                        publishStateLocked(
                                            status = TaskStatus.RUNNING,
                                            stepLabel = "页面已变化，丢弃旧定位并重读",
                                            reason = staleReason,
                                            latestObservation = liveObs ?: obs,
                                            screenshotStatus = screenshotStatus
                                        )
                                    }
                                }
                                if (staleRecoveryCount >= MAX_STALE_RETRIES_PER_TASK) {
                                    requestTakeoverInternal(
                                        myRevision = myRevision,
                                        reason = "前台窗口或屏幕方向连续变化，已安全拦截误点，请手动稳定页面后继续。",
                                        latestObservation = liveObs ?: obs
                                    )
                                    return
                                }
                                continue
                            }
                        }

                        proposal.navigationStep?.let(visited::add)
                        if (proposal.navigationStep == NavigationStep.OPEN_RESULT) openedChat = proposal.openedChat
                        if (fromChoice) visited.add(NavigationStep.OPEN_RESULT)
                        val shouldContinue = evaluateAndExecuteEnvelope(
                            envelope = envelope,
                            searching = proposal.navigationStep == NavigationStep.FILTER,
                            contact = proposal.openedChat,
                            planningObs = obs,
                            goal = goal,
                            memory = memory,
                            myRevision = myRevision
                        )
                        if (!shouldContinue) return
                    }
                }
            }
        } catch (ce: CancellationException) {
            val memory = synchronized(stateLock) { activeMemory }
            if (memory != null && isStoppedFlag.get()) {
                synchronized(stateLock) {
                    publishStateLocked(
                        status = _state.value.status,
                        stepLabel = _state.value.currentStepLabel,
                        reason = _state.value.stopOrCompletionReason
                    )
                }
            }
            throw ce
        } catch (e: Throwable) {
            synchronized(stateLock) {
                if (isRevisionActive(myRevision)) {
                    freezeActiveClockLocked()
                    publishStateLocked(
                        status = TaskStatus.FAILED,
                        stepLabel = "执行发生异常",
                        reason = "协调器异常：${e.message ?: e::class.java.simpleName}"
                    )
                }
            }
        }
    }

    // Moving the task UI behind the target is asynchronous. Never dispatch a stored
    // selection against the host placeholder while the original window is returning.
    private suspend fun captureAfterReturn(expected: ObservationSnapshot?): ObservationSnapshot? {
        var screen = observationSource.captureWhenReady(selfPackageName)
        for (attempt in 1..6) {
            // During a task transition Android can expose the original window with
            // a temporary title and clipped bounds. Retry reads, never the click.
            if (screen != null && screen.packageName != selfPackageName &&
                (expected == null || screen.packageName != expected.packageName ||
                    screen.windowId != expected.windowId || expected.sameInteractiveScreen(screen))) break
            if (!observationSource.isConnected()) return null
            observationSource.awaitUiSettle(250)
            screen = observationSource.captureWhenReady(selfPackageName)
        }
        return screen
    }

    private suspend fun evaluateAndExecuteEnvelope(
        envelope: ActionEnvelope,
        planningObs: ObservationSnapshot,
        goal: TaskGoal,
        memory: TaskMemory,
        myRevision: Long,
        searching: Boolean = false,
        contact: ChatTarget? = null
    ): Boolean {
        val remainingSteps = goal.maxSteps - memory.executedStepIds.size
        val remainingTimeMs = goal.maxExecutionTimeMs - currentActiveElapsedMs()

        val decision = policyEngine.evaluate(
            envelope = envelope,
            goal = goal,
            currentObservation = planningObs,
            expectedRevision = revisionCounter.get(),
            executedStepIds = memory.executedStepIds,
            remainingSteps = remainingSteps,
            remainingTimeMs = remainingTimeMs
        )

        when (decision) {
            is PolicyDecision.Denied -> {
                memory.recordReceipt(
                    ActionReceipt(
                        stepId = envelope.stepId,
                        revision = myRevision,
                        actionType = ProtocolJson.actionTypeName(envelope.action),
                        status = ReceiptStatus.REJECTED_BY_POLICY,
                        elapsedMs = 0L,
                        beforeObservationId = planningObs.observationId,
                        afterObservationId = null,
                        redactedEvidence = decision.reason,
                        errorCode = decision.errorCode
                    ),
                    planningObs.packageName,
                    "DENIED(${decision.errorCode.name})"
                )

                if (decision.errorCode == ProtocolErrorCode.UNSUPPORTED_ACTION ||
                    decision.errorCode == ProtocolErrorCode.SENSITIVE_SCREEN_BLOCKED ||
                    decision.errorCode == ProtocolErrorCode.PACKAGE_NOT_ALLOWED
                ) {
                    requestTakeoverInternal(
                        myRevision = myRevision,
                        reason = decision.reason,
                        latestObservation = planningObs
                    )
                    return false
                }

                if (decision.errorCode == ProtocolErrorCode.PROHIBITED_SIDE_EFFECT) {
                    synchronized(stateLock) {
                        if (isRevisionActive(myRevision)) {
                            freezeActiveClockLocked()
                            publishStateLocked(
                                status = TaskStatus.STOPPED,
                                stepLabel = "已拦截越权副作用动作",
                                reason = decision.reason,
                                latestObservation = planningObs
                            )
                        }
                    }
                    return false
                }

                if (decision.errorCode == ProtocolErrorCode.REVISION_MISMATCH) {
                    memory.incrementLateRepliesDiscarded()
                    return false
                }

                synchronized(stateLock) {
                    if (isRevisionActive(myRevision)) {
                        freezeActiveClockLocked()
                        publishStateLocked(
                            status = TaskStatus.FAILED,
                            stepLabel = "本地策略拒绝执行",
                            reason = decision.reason,
                            latestObservation = planningObs
                        )
                    }
                }
                return false
            }

            is PolicyDecision.RequireConfirmation -> {
                synchronized(stateLock) {
                    if (isRevisionActive(myRevision)) {
                        freezeActiveClockLocked()
                        pendingEnvelopeAwaitingConfirmation = envelope
                        pendingObservationAwaitingConfirmation = planningObs
                        publishStateLocked(
                            status = TaskStatus.WAITING_USER_CONFIRMATION,
                            stepLabel = "等待用户确认敏感动作",
                            reason = decision.request.consequenceSummary,
                            pendingConfirmation = decision.request,
                            latestObservation = planningObs
                        )
                    }
                }
                return false
            }

            PolicyDecision.Allowed -> Unit
        }

        // 派发前最后一次检查停止标记，避免把旧动作带入新任务。
        if (!isRevisionActive(myRevision) || isStoppedFlag.get()) {
            memory.incrementLateRepliesDiscarded()
            return false
        }

        val planner = synchronized(stateLock) {
            if (!isRevisionActive(myRevision)) return false
            activePlanner?.takeIf { it.isCurrent(goal) } ?: run {
                requestUserTakeover("模型或应用范围已变更。", "请核对配置后继续任务。")
                return false
            }
        }
        val actionLabel = ProtocolJson.actionTypeName(envelope.action)
        val targetHint = describeActionTarget(envelope.action, planningObs)
        updateRunningStepLabel(myRevision, "执行 $actionLabel$targetHint (${envelope.stepId})")
        memory.markStepExecuted(envelope.stepId)

        val execContext = ExecutionContext(
            allowSubmit = goal.allowSubmit,
            prohibitedKeywords = goal.prohibitedKeywords,
            isStillActive = { isRevisionActive(myRevision) && !isStoppedFlag.get() && planner.isCurrent(goal) }
        )

        val execStart = clockMs()
        var executionResult = actionExecutor.execute(envelope, planningObs, execContext)
        // Only a rejected, locally resolved contact click may fall back, once, on the same screen.
        if (contact != null && !goal.allowSubmit && envelope.action is AgentAction.Click &&
            executionResult is ExecutionResult.Failed && executionResult.errorCode == ProtocolErrorCode.UNSUPPORTED_ACTION &&
            execContext.isStillActive()) {
            observationSource.awaitUiSettle(timeoutMs = 350L)
            val fresh = observationSource.captureObservation(selfPackageName)
            if (fresh != null && execContext.isStillActive()) {
                if (contact.isOpen(fresh)) {
                    executionResult = ExecutionResult.Dispatched("已进入会话")
                } else if (planningObs.sameInteractiveScreen(fresh)) {
                    val point = contact.contactPoint(planningObs, envelope.action.nodeId)
                    if (point != null) {
                        val tap = envelope.copy(observationId = fresh.observationId, action = AgentAction.Tap(point),
                            expect = ActionExpectation.ViewportChanged)
                        val verdict = policyEngine.evaluate(tap, goal, fresh, myRevision, emptySet(),
                            remainingSteps, goal.maxExecutionTimeMs - currentActiveElapsedMs())
                        if (verdict == PolicyDecision.Allowed && execContext.isStillActive()) {
                            executionResult = actionExecutor.execute(tap, fresh, execContext)
                        }
                    }
                }
            }
        }
        val execElapsed = (clockMs() - execStart).coerceAtLeast(0L)

        if (isStoppedFlag.get() && !isRevisionActive(myRevision)) {
            memory.recordReceipt(
                ActionReceipt(
                    stepId = envelope.stepId,
                    revision = myRevision,
                    actionType = actionLabel,
                    status = ReceiptStatus.CANCELLED,
                    elapsedMs = execElapsed,
                    beforeObservationId = planningObs.observationId,
                    afterObservationId = null,
                    redactedEvidence = "动作执行期间任务已被停止。",
                    errorCode = ProtocolErrorCode.USER_STOPPED
                ),
                planningObs.packageName,
                "$actionLabel (interrupted)"
            )
            return false
        }

        when (executionResult) {
            is ExecutionResult.ServiceDisconnected -> {
                memory.recordReceipt(
                    ActionReceipt(
                        stepId = envelope.stepId,
                        revision = myRevision,
                        actionType = actionLabel,
                        status = ReceiptStatus.EXECUTION_FAILED,
                        elapsedMs = execElapsed,
                        beforeObservationId = planningObs.observationId,
                        afterObservationId = null,
                        redactedEvidence = executionResult.reason,
                        errorCode = ProtocolErrorCode.SERVICE_DISCONNECTED
                    ),
                    planningObs.packageName,
                    "$actionLabel (disconnected)"
                )
                synchronized(stateLock) {
                    if (isRevisionActive(myRevision)) {
                        freezeActiveClockLocked()
                        revisionCounter.incrementAndGet()
                        publishStateLocked(
                            status = TaskStatus.PAUSED,
                            stepLabel = "无障碍服务已断开",
                            reason = executionResult.reason
                        )
                    }
                }
                return false
            }

            is ExecutionResult.Failed -> {
                memory.recordReceipt(
                    ActionReceipt(
                        stepId = envelope.stepId,
                        revision = myRevision,
                        actionType = actionLabel,
                        status = ReceiptStatus.EXECUTION_FAILED,
                        elapsedMs = execElapsed,
                        beforeObservationId = planningObs.observationId,
                        afterObservationId = null,
                        redactedEvidence = executionResult.reason,
                        errorCode = executionResult.errorCode
                    ),
                    planningObs.packageName,
                    "$actionLabel (failed)"
                )

                if (executionResult.errorCode == ProtocolErrorCode.UNSUPPORTED_ACTION) {
                    requestTakeoverInternal(myRevision, executionResult.reason, planningObs)
                    return false
                }
                if (envelope.action is AgentAction.SetText) {
                    val failures = memory.recordSetTextFailure()
                    if (failures >= MAX_SET_TEXT_FAILURES) {
                        finishWithIncompleteSetText(myRevision, memory, executionResult.reason, planningObs)
                        return false
                    }
                }

                val sig = "${planningObs.screenFingerprint}|${ProtocolJson.stableActionHash(envelope.action)}"
                memory.recordProgress(sig, madeProgress = false)
                if (memory.consecutiveSameActionNoProgressCount >= MAX_SAME_ACTION_NO_PROGRESS) {
                    requestTakeoverInternal(
                        myRevision = myRevision,
                        reason = "同一动作连续 ${memory.consecutiveSameActionNoProgressCount} 次执行失败：${executionResult.reason}",
                        latestObservation = planningObs
                    )
                    return false
                }
                return true
            }

            is ExecutionResult.Dispatched -> {
                observationSource.awaitUiSettle()
                if (!isRevisionActive(myRevision)) {
                    recordLateDiscardIfStopped(memory)
                    return false
                }

                var afterObs = observationSource.captureWhenReady(selfPackageName) ?: run {
                    memory.recordReceipt(
                        ActionReceipt(
                            stepId = envelope.stepId,
                            revision = myRevision,
                            actionType = actionLabel,
                            status = ReceiptStatus.EXECUTED_UNVERIFIED,
                            elapsedMs = execElapsed,
                            beforeObservationId = planningObs.observationId,
                            afterObservationId = null,
                            redactedEvidence = "动作已派发，但未能读取后续观察快照。",
                            errorCode = ProtocolErrorCode.SCREEN_UNREADABLE
                        ),
                        planningObs.packageName,
                        "$actionLabel (unverified)"
                    )
                    requestTakeoverInternal(
                        myRevision = myRevision,
                        reason = "动作执行后页面无法读取，已暂停等待人工核实。",
                        latestObservation = planningObs
                    )
                    return false
                }

                verifier.extractSimulatedSendCount(afterObs)?.let { count ->
                    memory.observedSimulatedSendCount = count
                }

                var verifyResult = verifier.verifyStep(envelope, planningObs, afterObs)

                // 转场初期仍可能读到原来的列表。先补读两次，导航操作不补点。
                val click = envelope.action is AgentAction.Click ||
                    (envelope.action as? AgentAction.ScrollToFind)?.autoClick == true
                for (attempt in 1..3) {
                    if (!click || verifyResult !is VerificationResult.NoChange ||
                        !planningObs.sameInteractiveScreen(afterObs)) break
                    if (attempt == 3) {
                        // 仅兼容忽略无障碍点击的自绘按键。新快照、剩余预算和权限均需重新核对。
                        if (goal.allowSubmit) break
                        val tap = centerTap(envelope, afterObs) ?: break
                        val verdict = policyEngine.evaluate(tap, goal, afterObs, myRevision, emptySet(),
                            remainingSteps, goal.maxExecutionTimeMs - currentActiveElapsedMs())
                        if (verdict != PolicyDecision.Allowed || !execContext.isStillActive()) break
                        if (actionExecutor.execute(tap, afterObs, execContext) !is ExecutionResult.Dispatched) break
                    }
                    observationSource.awaitUiSettle(timeoutMs = 350L)
                    if (!isRevisionActive(myRevision)) return false
                    val fresh = observationSource.captureWhenReady(selfPackageName) ?: break
                    if (!isRevisionActive(myRevision)) return false
                    afterObs = fresh
                    verifier.extractSimulatedSendCount(fresh)?.let { memory.observedSimulatedSendCount = it }
                    verifyResult = verifier.verifyStep(envelope, planningObs, fresh)
                    if (attempt == 3 && verifyResult is VerificationResult.Verified) {
                        verifyResult = verifyResult.copy(evidence = "已自动降级节点中心物理点击并复核：${verifyResult.evidence}")
                    }
                }

                val sig = "${planningObs.screenFingerprint}|${ProtocolJson.stableActionHash(envelope.action)}"

                when (verifyResult) {
                    is VerificationResult.Verified -> {
                        memory.recordProgress(sig, madeProgress = true)
                        if (envelope.action is AgentAction.SetText) {
                            memory.resetSetTextFailures()
                            if (searching) {
                                memory.updateLastVerifiedSummary("已核对联系人搜索词。")
                            } else {
                                memory.expectedFinalText = envelope.action.text
                                memory.readBackFinalText = verifyResult.readBackValue
                                memory.updateLastVerifiedSummary("草稿已写入并回读核对：${SensitiveRedactor.redactText(verifyResult.readBackValue)}")
                            }
                        } else if (envelope.action is AgentAction.OpenApp) {
                            memory.updateLastVerifiedSummary("已进入 ${afterObs.packageName}")
                        }
                        memory.recordReceipt(
                            ActionReceipt(
                                stepId = envelope.stepId,
                                revision = myRevision,
                                actionType = actionLabel,
                                status = ReceiptStatus.VERIFIED,
                                elapsedMs = execElapsed,
                                beforeObservationId = planningObs.observationId,
                                afterObservationId = afterObs.observationId,
                                redactedEvidence = "${targetHint.trim()} ${verifyResult.evidence}".trim()
                            ),
                            afterObs.packageName,
                            "$actionLabel$targetHint -> OK"
                        )
                        synchronized(stateLock) {
                            if (isRevisionActive(myRevision)) {
                                publishStateLocked(
                                    status = TaskStatus.RUNNING,
                                    stepLabel = "$actionLabel 复核通过",
                                    reason = "",
                                    latestObservation = afterObs
                                )
                            }
                        }
                        return true
                    }

                    is VerificationResult.NoChange -> {
                        memory.recordProgress(sig, madeProgress = false)
                        memory.recordReceipt(
                            ActionReceipt(
                                stepId = envelope.stepId,
                                revision = myRevision,
                                actionType = actionLabel,
                                status = ReceiptStatus.VERIFICATION_NO_CHANGE,
                                elapsedMs = execElapsed,
                                beforeObservationId = planningObs.observationId,
                                afterObservationId = afterObs.observationId,
                                redactedEvidence = "${targetHint.trim()} ${verifyResult.evidence}".trim(),
                                errorCode = ProtocolErrorCode.VERIFICATION_FAILED
                            ),
                            afterObs.packageName,
                            "$actionLabel$targetHint -> NO_CHANGE"
                        )

                        if (envelope.action is AgentAction.SetText) {
                            val failures = memory.recordSetTextFailure()
                            if (failures >= MAX_SET_TEXT_FAILURES) {
                                finishWithIncompleteSetText(myRevision, memory, verifyResult.evidence, afterObs)
                                return false
                            }
                        } else if (envelope.action !is AgentAction.Scroll &&
                            memory.consecutiveSameActionNoProgressCount >= MAX_SAME_ACTION_NO_PROGRESS
                        ) {
                            requestTakeoverInternal(
                                myRevision = myRevision,
                                reason = "相同页面与动作连续 ${memory.consecutiveSameActionNoProgressCount} 次无进展：${verifyResult.evidence}",
                                latestObservation = afterObs
                            )
                            return false
                        }
                        return true
                    }

                    is VerificationResult.Conflict -> {
                        memory.recordProgress(sig, madeProgress = false)
                        if (!searching) memory.readBackFinalText = verifyResult.readBackValue
                        memory.recordReceipt(
                            ActionReceipt(
                                stepId = envelope.stepId,
                                revision = myRevision,
                                actionType = actionLabel,
                                status = ReceiptStatus.VERIFICATION_CONFLICT,
                                elapsedMs = execElapsed,
                                beforeObservationId = planningObs.observationId,
                                afterObservationId = afterObs.observationId,
                                redactedEvidence = verifyResult.evidence,
                                errorCode = ProtocolErrorCode.VERIFICATION_FAILED
                            ),
                            afterObs.packageName,
                            "$actionLabel -> CONFLICT"
                        )
                        if (envelope.action is AgentAction.SetText) {
                            val failures = memory.recordSetTextFailure()
                            if (failures >= MAX_SET_TEXT_FAILURES) {
                                finishWithIncompleteSetText(myRevision, memory, verifyResult.evidence, afterObs)
                                return false
                            }
                        } else if (memory.consecutiveSameActionNoProgressCount >= MAX_SAME_ACTION_NO_PROGRESS) {
                            requestTakeoverInternal(
                                myRevision = myRevision,
                                reason = "动作执行后结果冲突：${verifyResult.evidence}",
                                latestObservation = afterObs
                            )
                            return false
                        }
                        return true
                    }

                    is VerificationResult.Unverifiable -> {
                        memory.recordProgress(sig, madeProgress = false)
                        memory.recordReceipt(
                            ActionReceipt(
                                stepId = envelope.stepId,
                                revision = myRevision,
                                actionType = actionLabel,
                                status = ReceiptStatus.EXECUTED_UNVERIFIED,
                                elapsedMs = execElapsed,
                                beforeObservationId = planningObs.observationId,
                                afterObservationId = afterObs.observationId,
                                redactedEvidence = verifyResult.evidence,
                                errorCode = ProtocolErrorCode.VERIFICATION_FAILED
                            ),
                            afterObs.packageName,
                            "$actionLabel -> UNVERIFIABLE"
                        )
                        if (envelope.action is AgentAction.SetText) {
                            val failures = memory.recordSetTextFailure()
                            if (failures >= MAX_SET_TEXT_FAILURES) {
                                finishWithIncompleteSetText(myRevision, memory, verifyResult.evidence, afterObs)
                                return false
                            }
                        } else {
                            requestTakeoverInternal(
                                myRevision = myRevision,
                                reason = verifyResult.evidence,
                                latestObservation = afterObs
                            )
                            return false
                        }
                        return true
                    }
                }
            }
        }
    }

    private fun centerTap(envelope: ActionEnvelope, frame: ObservationSnapshot): ActionEnvelope? {
        val click = envelope.action as? AgentAction.Click ?: return null
        if (envelope.expect != ActionExpectation.None) return null
        val key = frame.findNode(click.nodeId) ?: return null
        if (!key.isVisibleToUser || !key.isEnabled || !key.isClickable || key.isCheckable ||
            key.isPassword || key.isEditable || !key.bounds.isValid) return null
        val x = key.bounds.centerX
        val y = key.bounds.centerY
        if (x !in 0 until frame.displayWidth || y !in 0 until frame.displayHeight) return null
        val point = NormalizedPoint(x.toFloat() / frame.displayWidth, y.toFloat() / frame.displayHeight)
        return envelope.copy(observationId = frame.observationId, action = AgentAction.Tap(point))
    }

    private fun finishWithIncompleteSetText(
        myRevision: Long,
        memory: TaskMemory,
        detail: String,
        latestObservation: ObservationSnapshot
    ) {
        val status = if (memory.extractedFields.isNotEmpty()) {
            TaskStatus.PARTIAL_COMPLETED
        } else {
            TaskStatus.FAILED
        }
        synchronized(stateLock) {
            if (isRevisionActive(myRevision)) {
                freezeActiveClockLocked()
                publishStateLocked(
                    status = status,
                    stepLabel = "写入核对未通过（已达重试上限）",
                    reason = "输入内容连续 ${memory.setTextFailureCount} 次未通过回读核对：$detail",
                    latestObservation = latestObservation
                )
            }
        }
    }

    private fun finalizeWithBudgetExhausted(
        myRevision: Long,
        memory: TaskMemory,
        remainingSteps: Int,
        remainingTimeMs: Long
    ) {
        val status = if (memory.extractedFields.isNotEmpty()) {
            TaskStatus.PARTIAL_COMPLETED
        } else {
            TaskStatus.FAILED
        }
        synchronized(stateLock) {
            if (isRevisionActive(myRevision)) {
                freezeActiveClockLocked()
                publishStateLocked(
                    status = status,
                    stepLabel = "达到执行预算上限",
                    reason = "已达到任务执行上限（剩余步数=$remainingSteps，剩余耗时=${remainingTimeMs}ms）。"
                )
            }
        }
    }

    private fun requestTakeoverInternal(
        myRevision: Long,
        reason: String,
        latestObservation: ObservationSnapshot?
    ) {
        synchronized(stateLock) {
            if (isRevisionActive(myRevision)) {
                freezeActiveClockLocked()
                revisionCounter.incrementAndGet()
                publishStateLocked(
                    status = TaskStatus.WAITING_USER_TAKEOVER,
                    stepLabel = "等待用户接管",
                    reason = reason,
                    takeoverPrompt = TakeoverPrompt(
                        reason = reason,
                        suggestedUserAction = "处理好当前页面后，点“继续任务”。"
                    ),
                    latestObservation = latestObservation
                )
            }
        }
    }

    private suspend fun probeScreenshotStatus(): String {
        return when (val cap = screenSource.captureFrame()) {
            is ScreenCaptureResult.Success -> "成功 (${cap.metadata.width}x${cap.metadata.height})"
            is ScreenCaptureResult.ProtectedWindow -> "受保护窗口（${cap.reason}）"
            is ScreenCaptureResult.Unavailable -> "不可用（${cap.reason}）"
            is ScreenCaptureResult.Failed -> "截图失败，已降级仅使用组件树（${cap.reason}）"
        }
    }

    private fun requiresLiveWindowFreshness(action: AgentAction): Boolean = when (action) {
        is AgentAction.Click,
        is AgentAction.LongClick,
        is AgentAction.SetText,
        is AgentAction.Scroll,
        is AgentAction.ScrollToFind,
        is AgentAction.Tap,
        is AgentAction.Swipe,
        AgentAction.Back -> true
        else -> false
    }

    private fun isActionStillFresh(
        action: AgentAction,
        planningObs: ObservationSnapshot,
        liveObs: ObservationSnapshot
    ): Boolean {
        if (liveObs.packageName != planningObs.packageName) return false
        if (liveObs.rotation != planningObs.rotation) return false
        if (liveObs.windowId != planningObs.windowId) return false
        if (liveObs.displayWidth != planningObs.displayWidth || liveObs.displayHeight != planningObs.displayHeight) {
            return false
        }
        return when (action) {
            is AgentAction.Click -> SemanticNodeMatcher.relocate(planningObs, action.nodeId, liveObs) is LocateResult.Unique
            is AgentAction.LongClick -> SemanticNodeMatcher.relocate(planningObs, action.nodeId, liveObs) is LocateResult.Unique
            is AgentAction.SetText -> SemanticNodeMatcher.relocate(planningObs, action.nodeId, liveObs) is LocateResult.Unique
            is AgentAction.Scroll -> SemanticNodeMatcher.relocate(planningObs, action.nodeId, liveObs) is LocateResult.Unique
            is AgentAction.ScrollToFind -> SemanticNodeMatcher.relocate(planningObs, action.containerNodeId, liveObs) is LocateResult.Unique
            is AgentAction.Tap,
            is AgentAction.Swipe,
            AgentAction.Back -> liveObs.screenFingerprint == planningObs.screenFingerprint
            else -> true
        }
    }

    private fun buildStaleReason(
        planningObs: ObservationSnapshot,
        liveObs: ObservationSnapshot?
    ): String {
        if (liveObs == null) return "派发前页面快照丢失，已丢弃过期动作。"
        return when {
            liveObs.packageName != planningObs.packageName ->
                "前台应用已切换（${planningObs.packageName} -> ${liveObs.packageName}），已丢弃旧定位防止误点。"
            liveObs.rotation != planningObs.rotation ->
                "屏幕方向已旋转（${planningObs.rotation} -> ${liveObs.rotation}），已丢弃旧定位防止误点。"
            liveObs.windowId != planningObs.windowId ->
                "活动窗口已变化（${planningObs.windowId} -> ${liveObs.windowId}），已丢弃旧定位。"
            else ->
                "目标控件在最新页面中已移动或消失，已丢弃旧定位并重新读屏。"
        }
    }

    private fun recordLateDiscardIfStopped(memory: TaskMemory) {
        synchronized(stateLock) {
            if (activeMemory !== memory) return
            memory.incrementLateRepliesDiscarded()
            publishStateLocked(
                status = _state.value.status,
                stepLabel = _state.value.currentStepLabel,
                reason = _state.value.stopOrCompletionReason
            )
        }
    }

    private fun describeActionTarget(action: AgentAction, obs: ObservationSnapshot): String {
        val nodeId = when (action) {
            is AgentAction.Click -> action.nodeId
            is AgentAction.LongClick -> action.nodeId
            is AgentAction.SetText -> action.nodeId
            is AgentAction.Scroll -> action.nodeId
            is AgentAction.ScrollToFind -> action.containerNodeId
            else -> null
        }
        return when (action) {
            is AgentAction.OpenApp -> " [${action.packageName.substringAfterLast('.')}]"
            is AgentAction.ScrollToFind -> " [\"${action.query}\"]"
            else -> {
                val n = nodeId?.let { obs.findNode(it) } ?: return ""
                val res = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
                val lbl = SensitiveRedactor.redactText(n.displayLabel, n.isPassword).take(24)
                val tag = listOf(lbl, res).filter { it.isNotBlank() }.joinToString("/")
                if (tag.isNotBlank()) " [$nodeId:$tag]" else " [$nodeId]"
            }
        }
    }

    private fun nextStepId(): String {
        val idx = stepSequence.incrementAndGet()
        return "step-${idx.toString().padStart(2, '0')}"
    }

    private fun isRevisionActive(expectedRevision: Long): Boolean {
        return !isStoppedFlag.get() && revisionCounter.get() == expectedRevision
    }

    private fun currentActiveElapsedMs(): Long {
        synchronized(stateLock) {
            val runningDelta = activeSegmentStartMs?.let { (clockMs() - it).coerceAtLeast(0L) } ?: 0L
            return activeBudgetAccumulatedMs + runningDelta
        }
    }

    private fun freezeActiveClockLocked() {
        val start = activeSegmentStartMs
        if (start != null) {
            activeBudgetAccumulatedMs += (clockMs() - start).coerceAtLeast(0L)
            activeSegmentStartMs = null
        }
    }

    private fun cancelRunningJobLocked() {
        val job = activeJob
        activeJob = null
        job?.cancel()
    }

    private fun updateRunningStepLabel(myRevision: Long, label: String) {
        synchronized(stateLock) {
            if (isRevisionActive(myRevision)) {
                publishStateLocked(
                    status = TaskStatus.RUNNING,
                    stepLabel = label,
                    reason = ""
                )
            }
        }
    }

    private fun publishStateLocked(
        status: TaskStatus,
        stepLabel: String,
        reason: String,
        pendingChoice: PendingUserChoice? = _state.value.pendingChoice,
        pendingConfirmation: ConfirmationRequest? = _state.value.pendingConfirmation,
        takeoverPrompt: TakeoverPrompt? = _state.value.takeoverPrompt,
        latestObservation: ObservationSnapshot? = _state.value.latestObservation,
        screenshotStatus: String = _state.value.latestScreenshotStatus
    ) {
        val goal = activeGoal
        val memory = activeMemory
        val elapsed = activeBudgetAccumulatedMs + (activeSegmentStartMs?.let { (clockMs() - it).coerceAtLeast(0L) } ?: 0L)
        _state.value = TaskRunSnapshot(
            taskId = goal?.taskId.orEmpty(),
            title = goal?.title.orEmpty(),
            instruction = goal?.instruction.orEmpty(),
            allowedPackages = goal?.allowedPackages.orEmpty(),
            revision = revisionCounter.get(),
            status = status,
            currentStepLabel = stepLabel,
            stepsExecuted = memory?.executedStepIds?.size ?: 0,
            maxSteps = goal?.maxSteps ?: TaskGoal.DEFAULT_MAX_STEPS,
            elapsedActiveMs = elapsed,
            maxExecutionTimeMs = goal?.maxExecutionTimeMs ?: TaskGoal.DEFAULT_MAX_EXECUTION_TIME_MS,
            extractedFields = memory?.extractedFields.orEmpty(),
            receipts = memory?.receipts.orEmpty(),
            lastVerifiedSummary = memory?.lastVerifiedSummary ?: "尚未执行任务",
            stopOrCompletionReason = reason,
            expectedFinalText = memory?.expectedFinalText,
            readBackFinalText = memory?.readBackFinalText,
            simulatedSendCount = memory?.observedSimulatedSendCount,
            lateRepliesDiscardedCount = memory?.lateRepliesDiscardedCount ?: 0,
            dispatchedAfterStopCount = memory?.dispatchedAfterStopCount ?: 0,
            pendingChoice = pendingChoice,
            pendingConfirmation = pendingConfirmation,
            takeoverPrompt = takeoverPrompt,
            latestObservation = latestObservation.takeIf { status.active },
            latestScreenshotStatus = screenshotStatus
        )
    }
}
