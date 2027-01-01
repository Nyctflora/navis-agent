package dev.navis.agent.providers

import android.content.Context
import androidx.core.content.edit
import dev.navis.agent.security.SecretStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class EndpointSpec(
    val baseUrl: String,
    val modelName: String
)

/** 仅提供可展示的配置和凭据存在状态，界面快照不含密钥。 */
data class CloudModelConfig(
    val plannerBaseUrl: String = DEFAULT_PLANNER_BASE_URL,
    val plannerModel: String = DEFAULT_PLANNER_MODEL,
    val plannerKeyHint: String = "",
    val hasPlannerKey: Boolean = false,
    val visionEnabled: Boolean = false,
    val visionBaseUrl: String = DEFAULT_VISION_BASE_URL,
    val visionModel: String = DEFAULT_VISION_MODEL,
    val visionKeyHint: String = "",
    val hasVisionKey: Boolean = false,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val maxRequestsPerTask: Int = DEFAULT_MAX_REQUESTS_PER_TASK,
    val disableThinking: Boolean = true,
    val allowSendTree: Boolean = true,
    val allowSendVision: Boolean = false,
    val realtimeWsUrl: String = DEFAULT_REALTIME_WS_URL,
    val realtimeVoiceId: String = "",
    val realtimeKeyHint: String = "",
    val hasRealtimeKey: Boolean = false,
    val allowRealtimeMic: Boolean = true,
    val allowRealtimeScreen: Boolean = false,
    val transcriptionUrl: String = DEFAULT_TRANSCRIPTION_URL,
    val transcriptionModel: String = DEFAULT_TRANSCRIPTION_MODEL,
    val hasTranscriptionKey: Boolean = false,
    val revision: Long = 0
) {
    val plannerEndpoint: EndpointSpec
        get() = EndpointSpec(plannerBaseUrl.trim().trimEnd('/'), plannerModel.trim())

    val visionEndpoint: EndpointSpec
        get() = EndpointSpec(visionBaseUrl.trim().trimEnd('/'), visionModel.trim())

    val isPlannerConfigured: Boolean
        get() = plannerBaseUrl.isNotBlank() && plannerModel.isNotBlank() && hasPlannerKey

    val isVisionConfigured: Boolean
        get() = visionEnabled && visionBaseUrl.isNotBlank() && visionModel.isNotBlank() && hasVisionKey

    val isTranscriptionConfigured: Boolean
        get() = transcriptionUrl.isNotBlank() && transcriptionModel.isNotBlank() && hasTranscriptionKey

    val isRealtimeConfigured: Boolean
        get() = realtimeWsUrl.isNotBlank() && hasRealtimeKey

    companion object {
        const val DEFAULT_PLANNER_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_PLANNER_MODEL = "deepseek-v4-pro"
        const val DEFAULT_TRANSCRIPTION_URL = "https://api.openai.com/v1/audio/transcriptions"
        const val DEFAULT_TRANSCRIPTION_MODEL = "gpt-transcribe"
        const val DEFAULT_VISION_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_VISION_MODEL = "deepseek-flash"
        const val DEFAULT_REALTIME_WS_URL = "wss://api.moss.cn/v1/realtime?model=moss-live-1.1"
        const val DEFAULT_TIMEOUT_SECONDS = 25
        const val DEFAULT_MAX_REQUESTS_PER_TASK = 25
    }
}

/** 按进程统计规划、视觉调用和延迟。 */
data class CloudUsageStats(
    val plannerCalls: Int = 0,
    val visionCalls: Int = 0,
    val visionSkippedByTreeCount: Int = 0,
    val totalPromptTokens: Int = 0,
    val totalCompletionTokens: Int = 0,
    val lastLatencyMs: Long = 0L,
    val lastPlannerProbeStatus: String = "未探测",
    val lastVisionProbeStatus: String = "未探测",
    val lastRealtimeProbeStatus: String = "未探测",
    val lastErrorSummary: String = ""
)

/** 普通配置写入偏好存储，凭据交由密钥库保护。 */
class ModelConfigRepository(
    context: Context,
    private val secretStore: SecretStore
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var revision = 0L
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<CloudModelConfig> = _config.asStateFlow()

    private val _usage = MutableStateFlow(CloudUsageStats())
    val usage: StateFlow<CloudUsageStats> = _usage.asStateFlow()

    companion object {
        private const val PREFS_NAME = "navis_model_config"
        const val KEY_PLANNER_SECRET = "planner_api_key"
        const val KEY_VISION_SECRET = "vision_api_key"
        private const val KEY_TRANSCRIPTION_SECRET = "transcription_api_key"
        private const val P_TRANSCRIPTION_URL = "transcription_url"
        private const val P_TRANSCRIPTION_MODEL = "transcription_model"
        const val KEY_REALTIME_SECRET = "realtime_api_key"

        private const val P_PLANNER_URL = "planner_base_url"
        private const val P_PLANNER_MODEL = "planner_model"
        private const val P_VISION_ENABLED = "vision_enabled"
        private const val P_VISION_URL = "vision_base_url"
        private const val P_VISION_MODEL = "vision_model"
        private const val P_TIMEOUT = "timeout_seconds"
        private const val P_MAX_REQ = "max_requests_per_task"
        private const val P_DISABLE_THINKING = "disable_thinking"
        private const val P_ALLOW_TREE = "allow_send_tree"
        private const val P_ALLOW_VISION = "allow_send_vision"
        private const val P_REALTIME_URL = "realtime_ws_url"
        private const val P_REALTIME_VOICE = "realtime_voice_id"
        private const val P_ALLOW_REALTIME_MIC = "allow_realtime_mic"
        private const val P_ALLOW_REALTIME_SCREEN = "allow_realtime_screen"
    }

    fun getPlannerApiKey(): String? = secretStore.getSecret(KEY_PLANNER_SECRET)

    fun getVisionApiKey(): String? = secretStore.getSecret(KEY_VISION_SECRET)

    @Synchronized
    fun transcriptionSecret(expected: CloudModelConfig): String? =
        if (expected == config.value) secretStore.getSecret(KEY_TRANSCRIPTION_SECRET) else null

    fun getRealtimeApiKey(): String? = secretStore.getSecret(KEY_REALTIME_SECRET)

    /** 地址改变时先撤销旧密钥，写入失败也不会把旧凭据带到其他服务。 */
    @Synchronized
    private fun saveEndpoint(
        urlKey: String, nameKey: String, secretKey: String, url: String, name: String,
        apiKey: String?, vision: Boolean? = null
    ) {
        val value = url.trim()
        val previous = prefs.getString(urlKey, null)
        val changed = previous != null && previous.trimEnd('/') != value.trimEnd('/')
        if (changed && secretStore.hasSecret(secretKey)) {
            require(!apiKey.isNullOrBlank())
            secretStore.removeSecret(secretKey)
        }
        try {
            prefs.edit {
                putString(urlKey, value)
                putString(nameKey, name.trim())
                if (vision != null) putBoolean(P_VISION_ENABLED, vision)
            }
            if (!apiKey.isNullOrBlank()) secretStore.putSecret(secretKey, apiKey.trim())
        } finally {
            _config.value = loadConfig()
        }
    }

    fun savePlannerConfig(baseUrl: String, modelName: String, newApiKey: String?) =
        saveEndpoint(P_PLANNER_URL, P_PLANNER_MODEL, KEY_PLANNER_SECRET, baseUrl, modelName, newApiKey)

    fun saveVisionConfig(enabled: Boolean, baseUrl: String, modelName: String, newApiKey: String?) =
        saveEndpoint(P_VISION_URL, P_VISION_MODEL, KEY_VISION_SECRET, baseUrl, modelName, newApiKey, enabled)

    fun saveTranscriptionConfig(url: String, model: String, apiKey: String?) =
        saveEndpoint(P_TRANSCRIPTION_URL, P_TRANSCRIPTION_MODEL, KEY_TRANSCRIPTION_SECRET, url, model, apiKey)

    fun saveRealtimeConfig(wsUrl: String, voiceId: String, newApiKey: String?) =
        saveEndpoint(P_REALTIME_URL, P_REALTIME_VOICE, KEY_REALTIME_SECRET, wsUrl, voiceId, newApiKey)

    fun saveBudgetsAndPermissions(
        timeoutSeconds: Int,
        maxRequestsPerTask: Int,
        allowSendTree: Boolean,
        allowSendVision: Boolean,
        disableThinking: Boolean = _config.value.disableThinking
    ) {
        prefs.edit {
            putInt(P_TIMEOUT, timeoutSeconds.coerceIn(10, 90))
            putInt(P_MAX_REQ, maxRequestsPerTask.coerceIn(5, 50))
            putBoolean(P_DISABLE_THINKING, disableThinking)
            putBoolean(P_ALLOW_TREE, allowSendTree)
            putBoolean(P_ALLOW_VISION, allowSendVision)
        }
        _config.value = loadConfig()
    }

    @Synchronized
    fun clearAllSecretsAndReset() {
        secretStore.clearAll()
        prefs.edit { clear() }
        _config.value = loadConfig()
        _usage.value = CloudUsageStats()
    }

    fun recordPlannerCall(promptTokens: Int, completionTokens: Int, latencyMs: Long, skippedVision: Boolean) {
        val cur = _usage.value
        _usage.value = cur.copy(
            plannerCalls = cur.plannerCalls + 1,
            visionSkippedByTreeCount = cur.visionSkippedByTreeCount + if (skippedVision) 1 else 0,
            totalPromptTokens = cur.totalPromptTokens + promptTokens,
            totalCompletionTokens = cur.totalCompletionTokens + completionTokens,
            lastLatencyMs = latencyMs,
            lastErrorSummary = ""
        )
    }

    fun recordVisionCall(promptTokens: Int, completionTokens: Int, latencyMs: Long) {
        val cur = _usage.value
        _usage.value = cur.copy(
            visionCalls = cur.visionCalls + 1,
            totalPromptTokens = cur.totalPromptTokens + promptTokens,
            totalCompletionTokens = cur.totalCompletionTokens + completionTokens,
            lastLatencyMs = latencyMs
        )
    }

    fun recordError(summary: String) {
        _usage.value = _usage.value.copy(lastErrorSummary = summary)
    }

    fun updatePlannerProbeStatus(status: String) {
        _usage.value = _usage.value.copy(lastPlannerProbeStatus = status)
    }

    fun updateVisionProbeStatus(status: String) {
        _usage.value = _usage.value.copy(lastVisionProbeStatus = status)
    }

    fun saveRealtimePermissions(allowMic: Boolean, allowScreen: Boolean) {
        prefs.edit {
            putBoolean(P_ALLOW_REALTIME_MIC, allowMic)
            putBoolean(P_ALLOW_REALTIME_SCREEN, allowScreen)
        }
        _config.value = loadConfig()
    }

    fun updateRealtimeProbeStatus(status: String) {
        _usage.value = _usage.value.copy(lastRealtimeProbeStatus = status)
    }

    fun resetUsageStats() {
        val cur = _usage.value
        _usage.value = CloudUsageStats(
            lastPlannerProbeStatus = cur.lastPlannerProbeStatus,
            lastVisionProbeStatus = cur.lastVisionProbeStatus,
            lastRealtimeProbeStatus = cur.lastRealtimeProbeStatus
        )
    }

    private fun loadConfig(): CloudModelConfig {
        return CloudModelConfig(
            revision = ++revision,
            transcriptionUrl = prefs.getString(P_TRANSCRIPTION_URL, null) ?: CloudModelConfig.DEFAULT_TRANSCRIPTION_URL,
            transcriptionModel = prefs.getString(P_TRANSCRIPTION_MODEL, null) ?: CloudModelConfig.DEFAULT_TRANSCRIPTION_MODEL,
            hasTranscriptionKey = secretStore.hasSecret(KEY_TRANSCRIPTION_SECRET),
            plannerBaseUrl = prefs.getString(P_PLANNER_URL, CloudModelConfig.DEFAULT_PLANNER_BASE_URL)
                ?: CloudModelConfig.DEFAULT_PLANNER_BASE_URL,
            plannerModel = prefs.getString(P_PLANNER_MODEL, CloudModelConfig.DEFAULT_PLANNER_MODEL)
                ?: CloudModelConfig.DEFAULT_PLANNER_MODEL,
            hasPlannerKey = secretStore.hasSecret(KEY_PLANNER_SECRET),
            visionEnabled = prefs.getBoolean(P_VISION_ENABLED, false),
            visionBaseUrl = prefs.getString(P_VISION_URL, CloudModelConfig.DEFAULT_VISION_BASE_URL)
                ?: CloudModelConfig.DEFAULT_VISION_BASE_URL,
            visionModel = prefs.getString(P_VISION_MODEL, CloudModelConfig.DEFAULT_VISION_MODEL)
                ?: CloudModelConfig.DEFAULT_VISION_MODEL,
            hasVisionKey = secretStore.hasSecret(KEY_VISION_SECRET),
            timeoutSeconds = prefs.getInt(P_TIMEOUT, CloudModelConfig.DEFAULT_TIMEOUT_SECONDS),
            maxRequestsPerTask = prefs.getInt(P_MAX_REQ, CloudModelConfig.DEFAULT_MAX_REQUESTS_PER_TASK),
            disableThinking = prefs.getBoolean(P_DISABLE_THINKING, true),
            allowSendTree = prefs.getBoolean(P_ALLOW_TREE, true),
            allowSendVision = prefs.getBoolean(P_ALLOW_VISION, false),
            realtimeWsUrl = prefs.getString(P_REALTIME_URL, CloudModelConfig.DEFAULT_REALTIME_WS_URL)
                ?: CloudModelConfig.DEFAULT_REALTIME_WS_URL,
            realtimeVoiceId = prefs.getString(P_REALTIME_VOICE, "").orEmpty(),
            hasRealtimeKey = secretStore.hasSecret(KEY_REALTIME_SECRET),
            allowRealtimeMic = prefs.getBoolean(P_ALLOW_REALTIME_MIC, true),
            allowRealtimeScreen = prefs.getBoolean(P_ALLOW_REALTIME_SCREEN, false)
        )
    }
}
