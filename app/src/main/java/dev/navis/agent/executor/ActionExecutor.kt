package dev.navis.agent.executor

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.ProtocolErrorCode

/** 区分动作已派发、执行失败和服务断开。派发后的结果由验证器判定。 */
sealed interface ExecutionResult {
    data class Dispatched(val detail: String) : ExecutionResult
    data class Failed(
        val errorCode: ProtocolErrorCode,
        val reason: String
    ) : ExecutionResult

    data class ServiceDisconnected(val reason: String) : ExecutionResult
}

/** 长操作在翻页和点击前检查取消状态及提交限制。 */
data class ExecutionContext(
    val allowSubmit: Boolean = false,
    val prohibitedKeywords: Set<String> = emptySet(),
    val isStillActive: () -> Boolean = { true }
)

/** 平台执行接口。线上使用无障碍服务，测试使用可控的虚拟界面。 */
interface ActionExecutor {
    suspend fun execute(
        envelope: ActionEnvelope,
        observation: ObservationSnapshot
    ): ExecutionResult

    suspend fun execute(
        envelope: ActionEnvelope,
        observation: ObservationSnapshot,
        context: ExecutionContext
    ): ExecutionResult = execute(envelope, observation)
}
