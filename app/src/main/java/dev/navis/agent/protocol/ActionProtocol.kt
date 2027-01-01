package dev.navis.agent.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 容器滚动方向。 */
@Serializable
enum class ScrollDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT
}

/** 归一化屏幕坐标，实际派发前须结合屏幕边界复核。 */
@Serializable
data class NormalizedPoint(
    val x: Float,
    val y: Float
) {
    fun isWithinBounds(): Boolean {
        return x.isFinite() && y.isFinite() && x in 0.0f..1.0f && y in 0.0f..1.0f
    }
}

/** 动作协议定义可用操作和参数边界。 */
@Serializable
sealed interface AgentAction {
    @Serializable
    @SerialName("OPEN_APP")
    data class OpenApp(
        val packageName: String
    ) : AgentAction

    @Serializable
    @SerialName("CLICK")
    data class Click(
        val nodeId: String
    ) : AgentAction

    @Serializable
    @SerialName("LONG_CLICK")
    data class LongClick(
        val nodeId: String
    ) : AgentAction

    @Serializable
    @SerialName("SET_TEXT")
    data class SetText(
        val nodeId: String,
        val text: String
    ) : AgentAction

    @Serializable
    @SerialName("SCROLL")
    data class Scroll(
        val nodeId: String,
        val direction: ScrollDirection
    ) : AgentAction

    @Serializable
    @SerialName("SCROLL_TO_FIND")
    data class ScrollToFind(
        val containerNodeId: String,
        val query: String,
        val exact: Boolean = true,
        val autoClick: Boolean = false,
        val maxPages: Int = 8
    ) : AgentAction

    @Serializable
    @SerialName("SWIPE")
    data class Swipe(
        val start: NormalizedPoint,
        val end: NormalizedPoint,
        val durationMs: Long = 320L
    ) : AgentAction

    @Serializable
    @SerialName("TAP")
    data class Tap(
        val point: NormalizedPoint
    ) : AgentAction

    @Serializable
    @SerialName("BACK")
    data object Back : AgentAction

    @Serializable
    @SerialName("HOME")
    data object Home : AgentAction

    @Serializable
    @SerialName("WAIT")
    data class Wait(
        val durationMs: Long
    ) : AgentAction

    @Serializable
    @SerialName("ASK_USER")
    data class AskUser(
        val question: String,
        val options: List<String> = emptyList()
    ) : AgentAction

    @Serializable
    @SerialName("FINISH")
    data class Finish(
        val summary: String,
        val expectedValues: Map<String, String> = emptyMap()
    ) : AgentAction

    @Serializable
    @SerialName("UNKNOWN")
    data class Unknown(
        val rawType: String
    ) : AgentAction
}

/** 声明动作执行后应从新快照观察到的结果。 */
@Serializable
sealed interface ActionExpectation {
    @Serializable
    @SerialName("NONE")
    data object None : ActionExpectation

    @Serializable
    @SerialName("FIELD_EQUALS")
    data class FieldEquals(
        val nodeId: String,
        val value: String
    ) : ActionExpectation

    @Serializable
    @SerialName("TEXT_VISIBLE")
    data class TextVisible(
        val text: String
    ) : ActionExpectation

    @Serializable
    @SerialName("WINDOW_PACKAGE")
    data class WindowPackage(
        val packageName: String
    ) : ActionExpectation

    @Serializable
    @SerialName("NODE_STATE_CHANGED")
    data class NodeStateChanged(
        val nodeId: String
    ) : ActionExpectation

    @Serializable
    @SerialName("VIEWPORT_CHANGED")
    data object ViewportChanged : ActionExpectation

    @Serializable
    @SerialName("COUNTER_INCREASED")
    data class CounterIncreased(
        val labelPrefix: String
    ) : ActionExpectation
}

/** 协调器绑定任务、修订号和观察编号，规划器不可自行修改。 */
@Serializable
data class ActionEnvelope(
    val version: Int = PROTOCOL_VERSION,
    val taskId: String,
    val revision: Long,
    val stepId: String,
    val observationId: String,
    val packageName: String,
    val action: AgentAction,
    val expect: ActionExpectation = ActionExpectation.None
) {
    companion object {
        const val PROTOCOL_VERSION: Int = 1
    }
}

@Serializable
enum class ReceiptStatus {
    VERIFIED,
    EXECUTED_UNVERIFIED,
    REJECTED_BY_POLICY,
    DISCARDED_STALE,
    EXECUTION_FAILED,
    VERIFICATION_CONFLICT,
    VERIFICATION_NO_CHANGE,
    CANCELLED,
    AWAITING_USER
}

@Serializable
enum class ProtocolErrorCode {
    NONE,
    UNSUPPORTED_VERSION,
    UNKNOWN_ACTION,
    INVALID_PARAMS,
    OUT_OF_BOUNDS,
    DUPLICATE_STEP_ID,
    STALE_OBSERVATION,
    REVISION_MISMATCH,
    PACKAGE_NOT_ALLOWED,
    PROHIBITED_SIDE_EFFECT,
    CONFIRMATION_REQUIRED,
    CONFIRMATION_INVALID,
    BUDGET_EXCEEDED,
    SENSITIVE_SCREEN_BLOCKED,
    NODE_NOT_FOUND,
    AMBIGUOUS_TARGET,
    EXECUTION_FAILED,
    VERIFICATION_FAILED,
    SERVICE_DISCONNECTED,
    USER_STOPPED,
    SCREEN_UNREADABLE,
    UNSUPPORTED_ACTION
}

/** 结构化回执保存动作结果与脱敏后的证据。 */
@Serializable
data class ActionReceipt(
    val stepId: String,
    val revision: Long,
    val actionType: String,
    val status: ReceiptStatus,
    val elapsedMs: Long,
    val beforeObservationId: String,
    val afterObservationId: String?,
    val redactedEvidence: String,
    val errorCode: ProtocolErrorCode = ProtocolErrorCode.NONE
)

/** 动作序列化及拒绝未知类型的解析入口。 */
object ProtocolJson {
    private val knownActionTypes = setOf(
        "OPEN_APP",
        "CLICK",
        "LONG_CLICK",
        "SET_TEXT",
        "SCROLL",
        "SCROLL_TO_FIND",
        "SWIPE",
        "TAP",
        "BACK",
        "HOME",
        "WAIT",
        "ASK_USER",
        "FINISH"
    )

    val json: Json = Json {
        classDiscriminator = "type"
        encodeDefaults = true
        ignoreUnknownKeys = false
        prettyPrint = false
    }

    fun encodeEnvelope(envelope: ActionEnvelope): String {
        return json.encodeToString(ActionEnvelope.serializer(), envelope)
    }

    /** 解析失败时保留错误类型，未知动作禁止进入执行路径。 */
    fun decodeEnvelope(raw: String): ActionEnvelope {
        val root = json.parseToJsonElement(raw).jsonObject
        val actionObj = root["action"]?.jsonObject
            ?: throw SerializationException("Missing 'action' object")
        val rawType = actionObj["type"]?.jsonPrimitive?.content
            ?: throw SerializationException("Missing 'action.type'")
        if (rawType !in knownActionTypes) {
            return ActionEnvelope(
                version = root["version"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                taskId = root["taskId"]?.jsonPrimitive?.content.orEmpty(),
                revision = root["revision"]?.jsonPrimitive?.content?.toLongOrNull() ?: -1L,
                stepId = root["stepId"]?.jsonPrimitive?.content.orEmpty(),
                observationId = root["observationId"]?.jsonPrimitive?.content.orEmpty(),
                packageName = root["packageName"]?.jsonPrimitive?.content.orEmpty(),
                action = AgentAction.Unknown(rawType),
                expect = ActionExpectation.None
            )
        }
        return json.decodeFromString(ActionEnvelope.serializer(), raw)
    }

    fun actionTypeName(action: AgentAction): String = when (action) {
        is AgentAction.OpenApp -> "OPEN_APP"
        is AgentAction.Click -> "CLICK"
        is AgentAction.LongClick -> "LONG_CLICK"
        is AgentAction.SetText -> "SET_TEXT"
        is AgentAction.Scroll -> "SCROLL"
        is AgentAction.ScrollToFind -> "SCROLL_TO_FIND"
        is AgentAction.Swipe -> "SWIPE"
        is AgentAction.Tap -> "TAP"
        AgentAction.Back -> "BACK"
        AgentAction.Home -> "HOME"
        is AgentAction.Wait -> "WAIT"
        is AgentAction.AskUser -> "ASK_USER"
        is AgentAction.Finish -> "FINISH"
        is AgentAction.Unknown -> "UNKNOWN(${action.rawType})"
    }

    fun stableActionHash(action: AgentAction): String {
        return json.encodeToString(AgentAction.serializer(), action)
    }
}
