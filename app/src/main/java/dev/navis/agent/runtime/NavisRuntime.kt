package dev.navis.agent.runtime

import android.content.Context
import androidx.compose.runtime.Composable
import dev.navis.agent.coordinator.CoordinatorHooks
import dev.navis.agent.coordinator.TaskCoordinator
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.edge.AndroidDeviceMemoryProvider
import dev.navis.agent.edge.EdgeModelManager
import dev.navis.agent.edge.JvmReferenceInt8Backend
import dev.navis.agent.edge.LocalEdgePlanner
import dev.navis.agent.edge.NativeArm64NeonBackend
import dev.navis.agent.edge.NavisEdgeNative
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.ObservationSource
import dev.navis.agent.planner.CloudMultiModelPlanner
import dev.navis.agent.planner.CloudUsageRecorder
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.PolicyEngine
import dev.navis.agent.providers.CloudCallResult
import dev.navis.agent.providers.CloudLlmClient
import dev.navis.agent.providers.AppDirectory
import dev.navis.agent.planner.AppLaunch
import kotlinx.coroutines.channels.Channel
import dev.navis.agent.providers.ModelConfigRepository
import dev.navis.agent.providers.OkHttpCloudLlmClient
import dev.navis.agent.realtime.AndroidDuplexAudioEngine
import dev.navis.agent.realtime.LiveSessionCoordinator
import dev.navis.agent.realtime.MediaProjectionScreenStreamer
import dev.navis.agent.realtime.NavisLiveForegroundService
import dev.navis.agent.realtime.OkHttpMossLiveTransport
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenSource
import dev.navis.agent.security.AndroidKeystoreSecretStore
import dev.navis.agent.service.AndroidActionExecutor
import dev.navis.agent.service.AndroidScreenSource
import dev.navis.agent.service.NavisAccessibilityService
import dev.navis.agent.update.AppUpdates
import dev.navis.agent.providers.FloatingPreferences
import androidx.core.content.edit
import dev.navis.agent.verifier.ResultVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** 调试能力由构建变体提供，正式版不装载测试规划器和调试界面。 */
interface DebugToolsContract {
    val isDebugToolsEnabled: Boolean
    fun createDemoGoal(): TaskGoal?
    fun createDemoPlanner(): Planner?
    fun getCoordinatorHooks(): CoordinatorHooks

    @Composable
    fun DebugLabContent(runtime: NavisRuntime)
}

/** 进程级依赖入口。共用任务调度器，模型、网络与实时音视频按需初始化。 */
class NavisRuntime private constructor(
    val appContext: Context
) {
    val debugTools: DebugToolsContract = DebugToolsFactory.create()

    val floating by lazy { FloatingPreferences(appContext) }
    val secretStore by lazy { AndroidKeystoreSecretStore(appContext) }
    val modelConfigRepo by lazy { ModelConfigRepository(appContext, secretStore) }
    val cloudLlmClient: CloudLlmClient by lazy { OkHttpCloudLlmClient() }

    val observationSource: ObservationSource = object : ObservationSource {
        override fun isConnected(): Boolean = NavisAccessibilityService.instance != null

        override suspend fun captureObservation(excludePackageName: String?): ObservationSnapshot? {
            return NavisAccessibilityService.instance?.captureCurrentObservation(excludePackageName)
        }

        override suspend fun awaitUiSettle(timeoutMs: Long) {
            NavisAccessibilityService.instance?.awaitUiSettle(timeoutMs)
        }
    }

    private val rawScreenSource = AndroidScreenSource { NavisAccessibilityService.instance }

    @Volatile
    var faultInjectScreenshotFailure: Boolean = false

    @Volatile
    var faultInjectPlannerDelayMs: Long = 0L

    val screenSource: ScreenSource = object : ScreenSource {
        override fun isAvailable(): Boolean = rawScreenSource.isAvailable()

        override suspend fun captureFrame(): ScreenCaptureResult {
            if (faultInjectScreenshotFailure) {
                return ScreenCaptureResult.Failed("调试故障注入：模拟截图失败 (A06)")
            }
            return rawScreenSource.captureFrame()
        }

        override suspend fun captureWindow(target: ObservationSnapshot): ScreenCaptureResult =
            if (faultInjectScreenshotFailure) captureFrame() else rawScreenSource.captureWindow(target)
    }

    val policyEngine: PolicyEngine = PolicyEngine()
    val actionExecutor = AndroidActionExecutor { NavisAccessibilityService.instance }
    val verifier: ResultVerifier = ResultVerifier()

    private val runtimeHooks = object : CoordinatorHooks {
        override suspend fun beforePlannerProposal(stepIndex: Int) {
            val d = faultInjectPlannerDelayMs
            if (d > 0L) delay(d)
            debugTools.getCoordinatorHooks().beforePlannerProposal(stepIndex)
        }

        override fun shouldProbeScreenshot(): Boolean = faultInjectScreenshotFailure
    }

    val coordinator: TaskCoordinator = TaskCoordinator(
        observationSource = observationSource,
        screenSource = screenSource,
        policyEngine = policyEngine,
        actionExecutor = actionExecutor,
        verifier = verifier,
        selfPackageName = appContext.packageName,
        hooks = runtimeHooks
    )

    val mossLiveTransport by lazy { OkHttpMossLiveTransport() }
    val duplexAudioEngine by lazy { AndroidDuplexAudioEngine() }
    val screenVideoStreamer by lazy { MediaProjectionScreenStreamer(appContext) }

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val edgePrefs by lazy { appContext.getSharedPreferences("edge", Context.MODE_PRIVATE) }

    fun saveThreshold() = edgePrefs.edit {
        putFloat("confidence", edgeModelManager.state.value.minConfidenceThreshold)
    }

    val edgeModelManager: EdgeModelManager by lazy {
        EdgeModelManager(
            modelsDir = File(appContext.filesDir, "models"),
            assetExtractor = { targetFile ->
                runCatching {
                    appContext.assets.open(EdgeModelManager.BUNDLED_ASSET_PATH).use { input ->
                        // 完整写入后再替换，进程中断时保留上一个可用模型。
                        val temp = File(targetFile.parentFile, targetFile.name + ".part")
                        temp.outputStream().use { output -> input.copyTo(output) }
                        check(temp.renameTo(targetFile))
                    }
                    true
                }.getOrDefault(false)
            },
            backend = if (NavisEdgeNative.isNativeLibraryAvailable) {
                NativeArm64NeonBackend()
            } else {
                JvmReferenceInt8Backend()
            },
            memoryProvider = AndroidDeviceMemoryProvider(appContext)
        ).apply { setMinConfidenceThreshold(edgePrefs.getFloat("confidence", state.value.minConfidenceThreshold)) }
    }

    /** 首页与悬浮窗共用启动检查，悬浮任务默认禁止提交。 */
    fun startInstruction(
        text: String, offline: Boolean, allowSubmit: Boolean = false, onError: (String) -> Unit = {}
    ): Boolean {
        val scope = directory.state.value
        val instruction = text.trim()
        if (instruction.isBlank() || !scope.loaded || scope.selected.isEmpty() ||
            !observationSource.isConnected() || coordinator.state.value.status.active) return false
        AppLaunch.issue(instruction, scope)?.let {
            onError(it)
            return false
        }
        if (!offline) {
            val config = modelConfigRepo.config.value
            if (!config.isPlannerConfigured || !config.allowSendTree) return false
        }
        val prefix = if (offline) "edge" else "cloud"
        val goal = TaskGoal(
            taskId = "$prefix-${System.currentTimeMillis()}", title = instruction.take(28),
            instruction = instruction, allowedPackages = scope.selected, allowSubmit = allowSubmit
        )
        if (offline) startOfflineEdgeTask(goal) else coordinator.startTask(goal, createCloudPlanner())
        return true
    }

    fun createEdgePlanner(): LocalEdgePlanner {
        return LocalEdgePlanner(
            modelManager = edgeModelManager,
            installedAppsProvider = { directory.state.value.apps }
        )
    }

    /** 按应用 UID 采样离线任务前后的流量，其他并发网络请求也会计入。 */
    fun startOfflineEdgeTask(goal: TaskGoal): Job {
        edgeModelManager.beginOfflineNetworkAudit()
        val job = coordinator.startTask(goal, createEdgePlanner())
        runtimeScope.launch {
            job.join()
            edgeModelManager.snapshotOfflineNetworkDelta()
        }
        return job
    }

    val liveCoordinator: LiveSessionCoordinator by lazy {
        LiveSessionCoordinator(
            transport = mossLiveTransport,
            audioController = duplexAudioEngine,
            screenController = screenVideoStreamer,
            taskCoordinator = coordinator,
            plannerFactory = { createCloudPlanner() },
            onForegroundServiceState = { micActive, screenActive ->
                when {
                    micActive || screenActive -> NavisLiveForegroundService.start(appContext, micActive, screenActive)
                    else -> NavisLiveForegroundService.stop(appContext)
                }
            }
        )
    }

    val directory = AppDirectory(appContext, runtimeScope)
    // 从悬浮控制条回到应用时，即使原来停在二级设置页，也直接显示任务。
    internal val taskPageRequests = Channel<Unit>(Channel.CONFLATED)
    val updates by lazy { AppUpdates(appContext, runtimeScope) }

    fun createCloudPlanner(): CloudMultiModelPlanner {
        val recorder = object : CloudUsageRecorder {
            override fun onPlannerCall(promptTokens: Int, completionTokens: Int, latencyMs: Long, skippedVision: Boolean) {
                modelConfigRepo.recordPlannerCall(promptTokens, completionTokens, latencyMs, skippedVision)
            }

            override fun onVisionCall(promptTokens: Int, completionTokens: Int, latencyMs: Long) {
                modelConfigRepo.recordVisionCall(promptTokens, completionTokens, latencyMs)
            }

            override fun onError(summary: String) {
                modelConfigRepo.recordError(summary)
            }
        }
        return CloudMultiModelPlanner(
            configProvider = { modelConfigRepo.config.value },
            plannerApiKeyProvider = { modelConfigRepo.getPlannerApiKey() },
            visionApiKeyProvider = { modelConfigRepo.getVisionApiKey() },
            llmClient = cloudLlmClient,
            screenSource = screenSource,
            installedAppsProvider = { directory.state.value.apps },
            usageRecorder = recorder
        )
    }

    suspend fun probePlannerEndpoint(): String {
        val cfg = modelConfigRepo.config.value
        val key = modelConfigRepo.getPlannerApiKey().orEmpty()
        modelConfigRepo.updatePlannerProbeStatus("探测中…")
        val status = when (val res = cloudLlmClient.probePlanner(cfg.plannerEndpoint, key, cfg.timeoutSeconds, cfg.disableThinking)) {
            is CloudCallResult.Success ->
                "连接成功"
            is CloudCallResult.Failure ->
                "失败 · ${res.message}"
        }
        modelConfigRepo.updatePlannerProbeStatus(status)
        return status
    }

    suspend fun probeVisionEndpoint(): String {
        val cfg = modelConfigRepo.config.value
        val key = modelConfigRepo.getVisionApiKey().orEmpty()
        modelConfigRepo.updateVisionProbeStatus("探测中…")
        val status = when (val res = cloudLlmClient.probeVision(cfg.visionEndpoint, key, cfg.timeoutSeconds, cfg.disableThinking)) {
            is CloudCallResult.Success ->
                "连接成功"
            is CloudCallResult.Failure ->
                "失败 · ${res.message}"
        }
        modelConfigRepo.updateVisionProbeStatus(status)
        return status
    }

    suspend fun probeRealtimeEndpoint(): String {
        val cfg = modelConfigRepo.config.value
        val key = modelConfigRepo.getRealtimeApiKey().orEmpty()
        modelConfigRepo.updateRealtimeProbeStatus("探测中…")
        val res = mossLiveTransport.probeSession(
            wsUrl = cfg.realtimeWsUrl,
            apiKey = key,
            timeoutSeconds = cfg.timeoutSeconds.coerceAtMost(20)
        )
        val status = if (res.ok) "连接成功" else "连接失败，请检查地址和密钥。"
        modelConfigRepo.updateRealtimeProbeStatus(status)
        return status
    }

    companion object {
        @Volatile
        private var instance: NavisRuntime? = null

        fun getOrInit(context: Context): NavisRuntime {
            return instance ?: synchronized(this) {
                instance ?: NavisRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}
