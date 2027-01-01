package dev.navis.agent.providers

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.NormalizedPoint
import dev.navis.agent.protocol.ScrollDirection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

sealed interface CloudParseOutcome {
    data class Parsed(val output: PlannerOutput) : CloudParseOutcome
    data class Invalid(val reason: String) : CloudParseOutcome
}

/** 把云端结构化响应解析为单步提案，所有控件引用都必须来自本次观察。 */
object CloudResponseParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(rawContent: String, observation: ObservationSnapshot): CloudParseOutcome = try {
        parseResponse(rawContent, observation)
    } catch (_: IllegalArgumentException) {
        CloudParseOutcome.Invalid("模型返回的字段类型有误。")
    } catch (_: IllegalStateException) {
        CloudParseOutcome.Invalid("模型返回的字段格式有误。")
    }

    private fun parseResponse(rawContent: String, observation: ObservationSnapshot): CloudParseOutcome {
        val clean = extractJsonObjectText(rawContent)
        val root = try {
            json.parseToJsonElement(clean).jsonObject
        } catch (_: IllegalArgumentException) {
            return CloudParseOutcome.Invalid("模型输出不是合法 JSON。")
        }

        val rationale = root["rationale"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val extracted = parseExtractedFields(root["extracted"] as? JsonObject, observation)
        val rawDecision = root["decision"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase()
        val actionObj = root["action"] as? JsonObject
        val actionType = actionObj?.get("type")?.jsonPrimitive?.contentOrNull?.trim()?.uppercase()

        // 兼容把结束或询问动作写入嵌套字段的服务。
        val decision = when {
            !rawDecision.isNullOrBlank() -> rawDecision
            actionType == "FINISH" -> "FINISH"
            actionType == "ASK_USER" -> "ASK_USER"
            actionType != null -> "ACTION"
            else -> return CloudParseOutcome.Invalid("缺少 decision 或 action.type 字段")
        }

        return when (decision) {
            "ASK_USER" -> {
                val question = root["question"]?.jsonPrimitive?.contentOrNull
                    ?: actionObj?.get("question")?.jsonPrimitive?.contentOrNull
                    ?: rationale.ifBlank { "需要您补充确认下一步操作" }
                val optionsArray = (root["options"] ?: actionObj?.get("options"))?.let {
                    runCatching { it.jsonArray }.getOrNull()
                }
                val options = optionsArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
                val selectionKey = root["selectionKey"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "cloud_user_choice"
                CloudParseOutcome.Parsed(
                    PlannerOutput.AskUser(
                        question = question,
                        options = options,
                        selectionKey = selectionKey,
                        reason = rationale.ifBlank { question }
                    )
                )
            }

            "REQUEST_TAKEOVER", "TAKEOVER" -> {
                val reason = root["reason"]?.jsonPrimitive?.contentOrNull
                    ?: rationale.ifBlank { "云端模型认为当前页面需要人工接管" }
                val suggestion = root["suggestedUserAction"]?.jsonPrimitive?.contentOrNull
                    ?: "请手动处理当前界面后点击“继续执行”重新读屏。"
                CloudParseOutcome.Parsed(
                    PlannerOutput.RequestTakeover(
                        reason = reason,
                        suggestedUserAction = suggestion
                    )
                )
            }

            "FINISH", "COMPLETE" -> {
                val summary = root["summary"]?.jsonPrimitive?.contentOrNull
                    ?: actionObj?.get("summary")?.jsonPrimitive?.contentOrNull
                    ?: rationale.ifBlank { "任务已完成" }
                val expectedValuesObj = (root["expectedValues"] ?: actionObj?.get("expectedValues")) as? JsonObject
                val expectedValues = linkedMapOf<String, String>()
                expectedValuesObj?.forEach { (k, v) ->
                    v.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        expectedValues[k] = it
                    }
                }
                CloudParseOutcome.Parsed(
                    PlannerOutput.CompleteCandidate(
                        summary = summary,
                        expectedFieldValues = expectedValues
                    )
                )
            }

            "ACTION" -> {
                if (actionObj == null) {
                    return CloudParseOutcome.Invalid("decision=ACTION 但缺少 action 对象")
                }
                val parsedAction = parseAction(actionObj)
                    ?: return CloudParseOutcome.Invalid("无法解析 action 参数：${actionObj}")
                val expectObj = root["expect"] as? JsonObject
                val expectation = parseExpectation(expectObj, parsedAction)
                CloudParseOutcome.Parsed(
                    PlannerOutput.ProposeAction(
                        action = parsedAction,
                        expect = expectation,
                        rationale = rationale.ifBlank { "云端规划器提议动作 ${actionType.orEmpty()}" },
                        extractedUpdates = extracted
                    )
                )
            }

            else -> CloudParseOutcome.Invalid("未知 decision 值：$decision")
        }
    }

    private fun parseAction(obj: JsonObject): AgentAction? {
        val type = obj["type"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() ?: return null
        return when (type) {
            "OPEN_APP" -> {
                val pkg = obj["packageName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                AgentAction.OpenApp(pkg)
            }
            "CLICK" -> {
                val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
                AgentAction.Click(nodeId)
            }
            "LONG_CLICK" -> {
                val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
                AgentAction.LongClick(nodeId)
            }
            "SET_TEXT" -> {
                val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
                val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: return null
                AgentAction.SetText(nodeId, text)
            }
            "SCROLL" -> {
                val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
                val dirRaw = obj["direction"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() ?: "DOWN"
                val dir = runCatching { ScrollDirection.valueOf(dirRaw) }.getOrDefault(ScrollDirection.DOWN)
                AgentAction.Scroll(nodeId, dir)
            }
            "SCROLL_TO_FIND" -> {
                val containerNodeId = obj["containerNodeId"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["nodeId"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return null
                val query = obj["query"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return null
                val exact = obj["exact"]?.jsonPrimitive?.booleanOrNull ?: true
                val autoClick = obj["autoClick"]?.jsonPrimitive?.booleanOrNull ?: false
                val maxPages = (obj["maxPages"]?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, 15)
                AgentAction.ScrollToFind(
                    containerNodeId = containerNodeId,
                    query = query,
                    exact = exact,
                    autoClick = autoClick,
                    maxPages = maxPages
                )
            }
            "TAP" -> {
                val pointObj = obj["point"] as? JsonObject
                val x = pointObj?.get("x")?.jsonPrimitive?.floatOrNull
                    ?: obj["x"]?.jsonPrimitive?.floatOrNull
                    ?: return null
                val y = pointObj?.get("y")?.jsonPrimitive?.floatOrNull
                    ?: obj["y"]?.jsonPrimitive?.floatOrNull
                    ?: return null
                AgentAction.Tap(NormalizedPoint(x, y))
            }
            "SWIPE" -> {
                val startObj = obj["start"] as? JsonObject ?: return null
                val endObj = obj["end"] as? JsonObject ?: return null
                val sx = startObj["x"]?.jsonPrimitive?.floatOrNull ?: return null
                val sy = startObj["y"]?.jsonPrimitive?.floatOrNull ?: return null
                val ex = endObj["x"]?.jsonPrimitive?.floatOrNull ?: return null
                val ey = endObj["y"]?.jsonPrimitive?.floatOrNull ?: return null
                val duration = obj["durationMs"]?.jsonPrimitive?.longOrNull ?: 320L
                AgentAction.Swipe(NormalizedPoint(sx, sy), NormalizedPoint(ex, ey), duration)
            }
            "BACK" -> AgentAction.Back
            "HOME" -> AgentAction.Home
            "WAIT" -> {
                val ms = obj["durationMs"]?.jsonPrimitive?.longOrNull ?: 1_000L
                AgentAction.Wait(ms)
            }
            else -> AgentAction.Unknown(type)
        }
    }

    private fun parseExpectation(obj: JsonObject?, action: AgentAction): ActionExpectation {
        // 回读预期必须以实际请求写入的文本为准。
        if (action is AgentAction.SetText) {
            return ActionExpectation.FieldEquals(action.nodeId, action.text)
        }
        if (obj == null) return defaultExpectationFor(action)
        val type = obj["type"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() ?: return defaultExpectationFor(action)
        return when (type) {
            "NONE" -> ActionExpectation.None
            "FIELD_EQUALS" -> {
                val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull
                    ?: (action as? AgentAction.SetText)?.nodeId
                    ?: return defaultExpectationFor(action)
                val value = obj["value"]?.jsonPrimitive?.contentOrNull
                    ?: (action as? AgentAction.SetText)?.text
                    ?: return defaultExpectationFor(action)
                ActionExpectation.FieldEquals(nodeId, value)
            }
            "TEXT_VISIBLE" -> {
                val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: return ActionExpectation.None
                ActionExpectation.TextVisible(text)
            }
            "WINDOW_PACKAGE" -> {
                val pkg = obj["packageName"]?.jsonPrimitive?.contentOrNull
                    ?: (action as? AgentAction.OpenApp)?.packageName
                    ?: return ActionExpectation.None
                ActionExpectation.WindowPackage(pkg)
            }
            "NODE_STATE_CHANGED" -> {
                val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull ?: return ActionExpectation.None
                ActionExpectation.NodeStateChanged(nodeId)
            }
            "VIEWPORT_CHANGED" -> ActionExpectation.ViewportChanged
            "COUNTER_INCREASED" -> {
                val prefix = obj["labelPrefix"]?.jsonPrimitive?.contentOrNull ?: return ActionExpectation.None
                ActionExpectation.CounterIncreased(prefix)
            }
            else -> defaultExpectationFor(action)
        }
    }

    private fun defaultExpectationFor(action: AgentAction): ActionExpectation = when (action) {
        is AgentAction.OpenApp -> ActionExpectation.WindowPackage(action.packageName)
        is AgentAction.SetText -> ActionExpectation.FieldEquals(action.nodeId, action.text)
        is AgentAction.Scroll -> ActionExpectation.ViewportChanged
        else -> ActionExpectation.None
    }

    private fun parseExtractedFields(
        obj: JsonObject?,
        observation: ObservationSnapshot
    ): Map<String, ExtractedField> {
        if (obj == null || obj.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, ExtractedField>()
        obj.forEach { (key, elem) ->
            val value = elem.jsonPrimitive.contentOrNull?.trim().orEmpty()
            if (key.isNotBlank() && value.isNotBlank()) {
                result[key] = ExtractedField(
                    key = key,
                    value = value,
                    sourcePackage = observation.packageName,
                    sourceObservationId = observation.observationId,
                    verified = true
                )
            }
        }
        return result
    }
}
