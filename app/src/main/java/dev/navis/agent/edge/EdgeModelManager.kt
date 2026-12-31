package dev.navis.agent.edge

import android.app.ActivityManager
import android.content.Context
import android.net.TrafficStats
import android.os.Build
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.max

enum class EdgeFailureKind {
    NONE,
    MODEL_MISSING,
    FORMAT_INVALID,
    OUT_OF_MEMORY,
    LOW_CONFIDENCE
}

/** 一次模型加载、推理和网络采样的状态快照。 */
data class EdgeRuntimeSnapshot(
    val ready: Boolean = false,
    val modelName: String = "Navis-Nano-Ranker v1",
    val quantization: String = "Per-Channel Symmetric INT8 (NAVISNN1)",
    val backendName: String = "未初始化",
    val modelPath: String = "",
    val modelSizeBytes: Long = 0L,
    val deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    val availableRamMb: Long = 0L,
    val coldStartMs: Long = 0L,
    val lastStepInferenceMs: Double = 0.0,
    val avgStepInferenceMs: Double = 0.0,
    val inferenceCount: Int = 0,
    val peakHeapMb: Double = 0.0,
    val lastTaskNetworkTxBytes: Long = 0L,
    val lastTaskNetworkRxBytes: Long = 0L,
    val minConfidenceThreshold: Float = 0.55f,
    val failureKind: EdgeFailureKind = EdgeFailureKind.NONE,
    val statusMessage: String = "尚未加载端侧模型（支持完全离线运行）",
    val recoveryHint: String = ""
)

interface DeviceMemoryProvider {
    fun availableRamBytes(): Long
    fun usedHeapMb(): Double
    fun uidNetworkBytes(): Pair<Long, Long>
}

class AndroidDeviceMemoryProvider(private val context: Context) : DeviceMemoryProvider {
    override fun availableRamBytes(): Long {
        val am = context.getSystemService(ActivityManager::class.java) ?: return 1024L * 1024L * 1024L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem
    }

    override fun usedHeapMb(): Double {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        return used / (1024.0 * 1024.0)
    }

    override fun uidNetworkBytes(): Pair<Long, Long> {
        val uid = Process.myUid()
        val tx = TrafficStats.getUidTxBytes(uid).takeIf { it >= 0L } ?: 0L
        val rx = TrafficStats.getUidRxBytes(uid).takeIf { it >= 0L } ?: 0L
        return tx to rx
    }
}

/** 管理私有模型文件、内存检查、后端装载和故障恢复。 */
class EdgeModelManager(
    private val modelsDir: File,
    private val assetExtractor: (targetFile: File) -> Boolean,
    val backend: NavisEdgeBackend,
    private val memoryProvider: DeviceMemoryProvider,
    private val minRequiredRamBytes: Long = 96L * 1024L * 1024L, // 为推理及临时张量预留内存
    private val deviceLabel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }
) {
    companion object {
        const val BUNDLED_ASSET_PATH = "models/navis_nano_v1_int8.navisbin"
        const val DEFAULT_MODEL_FILENAME = "navis_nano_v1_int8.navisbin"
    }

    private val _state = MutableStateFlow(
        EdgeRuntimeSnapshot(
            backendName = backend.backendName,
            deviceModel = deviceLabel,
            availableRamMb = memoryProvider.availableRamBytes() / (1024L * 1024L)
        )
    )
    val state: StateFlow<EdgeRuntimeSnapshot> = _state.asStateFlow()

    private var totalInferenceMs = 0.0
    private var auditStartTx = 0L
    private var auditStartRx = 0L

    fun defaultModelFile(): File = File(modelsDir, DEFAULT_MODEL_FILENAME)

    /** 首次运行时释放安装包内的权重，已存在的文件由后端校验。 */
    @Synchronized
    fun ensureBundledModelLoaded(): EdgeLoadCode {
        val target = defaultModelFile()
        if (!target.exists()) {
            modelsDir.mkdirs()
            assetExtractor(target)
        }
        return loadModelFile(target)
    }

    /** 重新提取内置权重，完整写入后再切换模型。 */
    @Synchronized
    fun restoreBundledModel(): EdgeLoadCode {
        modelsDir.mkdirs()
        val target = defaultModelFile()
        val ok = assetExtractor(target)
        if (!ok || !target.exists()) {
            publishFailure(
                kind = EdgeFailureKind.MODEL_MISSING,
                message = "无法从安装包恢复内置模型 $BUNDLED_ASSET_PATH",
                hint = "请重新安装 Navis 或手动导入合法的 .navisbin 模型文件。"
            )
            return EdgeLoadCode.MODEL_MISSING
        }
        return loadModelFile(target)
    }

    /** 按内存余量、文件格式、校验和、张量维度依次判断能否加载。 */
    @Synchronized
    fun loadModelFile(file: File): EdgeLoadCode {
        val availBytes = memoryProvider.availableRamBytes()
        val availMb = availBytes / (1024L * 1024L)

        if (!file.exists() || !file.isFile) {
            backend.unloadModel()
            publishFailure(
                kind = EdgeFailureKind.MODEL_MISSING,
                message = "未找到本地模型文件：${file.name}",
                hint = "点击“恢复内置 INT8 模型”或导入本地量化权重文件后重试。",
                availMb = availMb
            )
            return EdgeLoadCode.MODEL_MISSING
        }

        if (availBytes < minRequiredRamBytes) {
            backend.unloadModel()
            publishFailure(
                kind = EdgeFailureKind.OUT_OF_MEMORY,
                message = "设备可用内存不足（当前 ${availMb} MB，至少需要 ${minRequiredRamBytes / (1024 * 1024)} MB）",
                hint = "请清理后台应用释放内存，或切换至云端规划模式。",
                availMb = availMb
            )
            return EdgeLoadCode.OUT_OF_MEMORY
        }

        val t0 = System.nanoTime()
        val code = backend.loadModel(file)
        val coldMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

        if (code != EdgeLoadCode.OK) {
            val kind = when (code) {
                EdgeLoadCode.MODEL_MISSING -> EdgeFailureKind.MODEL_MISSING
                EdgeLoadCode.OUT_OF_MEMORY -> EdgeFailureKind.OUT_OF_MEMORY
                else -> EdgeFailureKind.FORMAT_INVALID
            }
            publishFailure(
                kind = kind,
                message = "端侧模型加载失败：${code.displayLabel}（${file.name}）",
                hint = "请点击“恢复内置 INT8 模型”重新校验权重文件。",
                availMb = availMb
            )
            return code
        }

        val heapMb = memoryProvider.usedHeapMb()
        _state.value = _state.value.copy(
            ready = true,
            backendName = backend.backendName,
            modelPath = file.absolutePath,
            modelSizeBytes = file.length(),
            availableRamMb = availMb,
            coldStartMs = coldMs,
            peakHeapMb = max(_state.value.peakHeapMb, heapMb),
            failureKind = EdgeFailureKind.NONE,
            statusMessage = "端侧模型就绪 · 冷启动 ${coldMs} ms · ${file.length() / 1024} KB INT8",
            recoveryHint = ""
        )
        return EdgeLoadCode.OK
    }

    /** 预热后分别运行动作、节点和应用三个输出头，采样平均延迟与进程流量。 */
    fun verifyAndBenchmarkOnDevice(iterations: Int = 20): EdgeLoadCode {
        beginOfflineNetworkAudit()
        val code = ensureBundledModelLoaded()
        if (code != EdgeLoadCode.OK) return code

        val ctx = FloatArray(EdgeFeatureExtractor.D_CTX)
        ctx[1] = 1f
        ctx[7] = 1f
        ctx[8] = 0.92f
        val nodes = FloatArray(20 * EdgeFeatureExtractor.D_NODE)
        val apps = FloatArray(8 * EdgeFeatureExtractor.D_APP)

        // 预热结果不计入平均延迟。
        backend.inferAction(ctx)
        var sumMs = 0.0
        var lastProbs: FloatArray? = null
        val n = iterations.coerceIn(1, 100)
        for (i in 0 until n) {
            val t0 = System.nanoTime()
            lastProbs = backend.inferAction(ctx)
            backend.scoreNodes(ctx, nodes, 20)
            backend.scoreApps(ctx, apps, 8)
            val dtMs = (System.nanoTime() - t0) / 1_000_000.0
            sumMs += dtMs
            recordStepInference(dtMs)
        }
        val (dTx, dRx) = snapshotOfflineNetworkDelta()
        val valid = lastProbs != null && lastProbs.size == EdgeFeatureExtractor.NUM_ACTIONS && lastProbs.all { it.isFinite() }
        if (!valid) {
            publishFailure(
                kind = EdgeFailureKind.FORMAT_INVALID,
                message = "端侧模型自检输出异常（非有限数值）",
                hint = "请点击“恢复内置”重新校验 INT8 权重文件。"
            )
            return EdgeLoadCode.FORMAT_INVALID
        }
        val avgMs = sumMs / n
        _state.value = _state.value.copy(
            statusMessage = "自检通过 · 冷启动 ${_state.value.coldStartMs} ms · 单步 ${"%.2f".format(avgMs)} ms (20 节点) · 外发 ${dTx} B/${dRx} B"
        )
        return EdgeLoadCode.OK
    }

    @Synchronized
    fun unload() {
        backend.unloadModel()
        _state.value = _state.value.copy(
            ready = false,
            statusMessage = "端侧模型已卸载释放内存"
        )
    }

    fun setMinConfidenceThreshold(threshold: Float) {
        _state.value = _state.value.copy(minConfidenceThreshold = threshold.coerceIn(0.30f, 0.90f))
    }

    fun recordStepInference(elapsedMs: Double) {
        val cur = _state.value
        val nextCount = cur.inferenceCount + 1
        totalInferenceMs += elapsedMs
        val heap = memoryProvider.usedHeapMb()
        _state.value = cur.copy(
            lastStepInferenceMs = elapsedMs,
            avgStepInferenceMs = totalInferenceMs / nextCount,
            inferenceCount = nextCount,
            peakHeapMb = max(cur.peakHeapMb, heap),
            availableRamMb = memoryProvider.availableRamBytes() / (1024L * 1024L)
        )
    }

    fun recordLowConfidence(detail: String) {
        _state.value = _state.value.copy(
            failureKind = EdgeFailureKind.LOW_CONFIDENCE,
            statusMessage = detail,
            recoveryHint = "端侧模型对当前未知界面把握不足，已安全交由你确认或可切换云端规划。"
        )
    }

    fun beginOfflineNetworkAudit() {
        val (tx, rx) = memoryProvider.uidNetworkBytes()
        auditStartTx = tx
        auditStartRx = rx
        _state.value = _state.value.copy(lastTaskNetworkTxBytes = 0L, lastTaskNetworkRxBytes = 0L)
    }

    fun snapshotOfflineNetworkDelta(): Pair<Long, Long> {
        val (tx, rx) = memoryProvider.uidNetworkBytes()
        val dTx = (tx - auditStartTx).coerceAtLeast(0L)
        val dRx = (rx - auditStartRx).coerceAtLeast(0L)
        _state.value = _state.value.copy(
            lastTaskNetworkTxBytes = dTx,
            lastTaskNetworkRxBytes = dRx
        )
        return dTx to dRx
    }

    private fun publishFailure(
        kind: EdgeFailureKind,
        message: String,
        hint: String,
        availMb: Long = memoryProvider.availableRamBytes() / (1024L * 1024L)
    ) {
        _state.value = _state.value.copy(
            ready = false,
            availableRamMb = availMb,
            failureKind = kind,
            statusMessage = message,
            recoveryHint = hint
        )
    }
}
