package dev.navis.agent.edge

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

enum class EdgeLoadCode(val code: Int, val displayLabel: String) {
    OK(0, "已就绪"),
    MODEL_MISSING(-1, "模型文件缺失"),
    FORMAT_INVALID(-2, "模型格式不符或损坏"),
    CHECKSUM_MISMATCH(-3, "模型校验和 (CRC32) 不匹配"),
    SHAPE_MISMATCH(-4, "模型张量维度不匹配"),
    OUT_OF_MEMORY(-5, "设备可用内存不足");

    companion object {
        fun fromNative(code: Int): EdgeLoadCode = entries.firstOrNull { it.code == code } ?: FORMAT_INVALID
    }
}

/** 原生后端和参考实现共用的模型生命周期及推理接口。 */
interface NavisEdgeBackend {
    val backendName: String
    val isLoaded: Boolean

    fun loadModel(file: File): EdgeLoadCode
    fun unloadModel()
    fun inferAction(ctx: FloatArray): FloatArray?
    fun scoreNodes(ctx: FloatArray, nodesFlat: FloatArray, numNodes: Int): FloatArray?
    fun scoreApps(ctx: FloatArray, appsFlat: FloatArray, numApps: Int): FloatArray?
}

/** 加载本地动态库并约定与 C++ 一致的参数顺序。 */
object NavisEdgeNative {
    val isNativeLibraryAvailable: Boolean = runCatching {
        System.loadLibrary("navis_edge")
        true
    }.getOrDefault(false)

    external fun nativeLoadModel(path: String): Int
    external fun nativeUnloadModel()
    external fun nativeInferAction(ctx: FloatArray): FloatArray?
    external fun nativeScoreNodes(ctx: FloatArray, nodesFlat: FloatArray, numNodes: Int): FloatArray?
    external fun nativeScoreApps(ctx: FloatArray, appsFlat: FloatArray, numApps: Int): FloatArray?
    external fun nativeGetBackendInfo(): String
}

/** ARM64 后端将连续浮点特征矩阵交给原生引擎。 */
class NativeArm64NeonBackend : NavisEdgeBackend {
    @Volatile
    private var loaded: Boolean = false

    override val backendName: String
        get() = if (NavisEdgeNative.isNativeLibraryAvailable) {
            runCatching { NavisEdgeNative.nativeGetBackendInfo() }.getOrDefault("ARM64 NEON INT8 (libnavis_edge.so)")
        } else {
            "Native Library Unavailable"
        }

    override val isLoaded: Boolean
        get() = loaded

    override fun loadModel(file: File): EdgeLoadCode {
        if (!NavisEdgeNative.isNativeLibraryAvailable) return EdgeLoadCode.FORMAT_INVALID
        if (!file.exists() || !file.isFile) return EdgeLoadCode.MODEL_MISSING
        val res = EdgeLoadCode.fromNative(NavisEdgeNative.nativeLoadModel(file.absolutePath))
        loaded = (res == EdgeLoadCode.OK)
        return res
    }

    override fun unloadModel() {
        loaded = false
        if (NavisEdgeNative.isNativeLibraryAvailable) {
            runCatching { NavisEdgeNative.nativeUnloadModel() }
        }
    }

    override fun inferAction(ctx: FloatArray): FloatArray? {
        if (!loaded) return null
        return NavisEdgeNative.nativeInferAction(ctx)
    }

    override fun scoreNodes(ctx: FloatArray, nodesFlat: FloatArray, numNodes: Int): FloatArray? {
        if (!loaded || numNodes <= 0) return null
        return NavisEdgeNative.nativeScoreNodes(ctx, nodesFlat, numNodes)
    }

    override fun scoreApps(ctx: FloatArray, appsFlat: FloatArray, numApps: Int): FloatArray? {
        if (!loaded || numApps <= 0) return null
        return NavisEdgeNative.nativeScoreApps(ctx, appsFlat, numApps)
    }
}

/** Kotlin 参考实现读取同一份量化权重，供单元测试和原生库不可用时使用。 */
class JvmReferenceInt8Backend : NavisEdgeBackend {
    companion object {
        private const val MAGIC = "NAVISNN1"
        private const val FORMAT_VERSION = 1
        private const val NUM_LAYERS = 9
        private const val SQRT_2_OVER_PI = 0.7978845608f

        private val EXPECTED_SHAPES = arrayOf(
            intArrayOf(256, EdgeFeatureExtractor.D_CTX),
            intArrayOf(128, 256),
            intArrayOf(EdgeFeatureExtractor.NUM_ACTIONS, 128),
            intArrayOf(256, EdgeFeatureExtractor.D_CTX + EdgeFeatureExtractor.D_NODE),
            intArrayOf(128, 256),
            intArrayOf(1, 128),
            intArrayOf(192, EdgeFeatureExtractor.D_CTX + EdgeFeatureExtractor.D_APP),
            intArrayOf(96, 192),
            intArrayOf(1, 96)
        )
    }

    private data class Int8Layer(
        val outDim: Int,
        val inDim: Int,
        val scales: FloatArray,
        val bias: FloatArray,
        val weights: ByteArray
    )

    @Volatile
    private var layers: Array<Int8Layer>? = null

    override val backendName: String = "JVM Reference INT8 (NAVISNN1)"
    override val isLoaded: Boolean get() = layers != null

    override fun loadModel(file: File): EdgeLoadCode {
        if (!file.exists() || !file.isFile) return EdgeLoadCode.MODEL_MISSING
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return EdgeLoadCode.FORMAT_INVALID
        if (bytes.size < 20 || bytes.size > 64 * 1024 * 1024) return EdgeLoadCode.FORMAT_INVALID
        val magic = String(bytes, 0, 8, Charsets.US_ASCII)
        if (magic != MAGIC) return EdgeLoadCode.FORMAT_INVALID

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(8)
        val version = bb.int
        val numLayers = bb.int
        val expectedCrc = bb.int.toLong() and 0xFFFFFFFFL
        if (version != FORMAT_VERSION || numLayers != NUM_LAYERS) return EdgeLoadCode.FORMAT_INVALID

        val crc = CRC32()
        crc.update(bytes, 20, bytes.size - 20)
        if (crc.value != expectedCrc) return EdgeLoadCode.CHECKSUM_MISMATCH

        val parsed = ArrayList<Int8Layer>(NUM_LAYERS)
        for (l in 0 until NUM_LAYERS) {
            if (bb.remaining() < 8) return EdgeLoadCode.FORMAT_INVALID
            val outDim = bb.int
            val inDim = bb.int
            if (outDim != EXPECTED_SHAPES[l][0] || inDim != EXPECTED_SHAPES[l][1]) {
                return EdgeLoadCode.SHAPE_MISMATCH
            }
            val needBytes = outDim * 4 + outDim * 4 + outDim * inDim
            if (bb.remaining() < needBytes) return EdgeLoadCode.FORMAT_INVALID

            val scales = FloatArray(outDim) { bb.float }
            val bias = FloatArray(outDim) { bb.float }
            val weights = ByteArray(outDim * inDim)
            bb.get(weights)
            parsed.add(Int8Layer(outDim, inDim, scales, bias, weights))
        }
        layers = parsed.toTypedArray()
        return EdgeLoadCode.OK
    }

    override fun unloadModel() {
        layers = null
    }

    override fun inferAction(ctx: FloatArray): FloatArray? {
        val ls = layers ?: return null
        if (ctx.size != EdgeFeatureExtractor.D_CTX) return null
        val h1 = linear(ls[0], ctx, gelu = true)
        val h2 = linear(ls[1], h1, gelu = true)
        val logits = linear(ls[2], h2, gelu = false)
        return softmax(logits)
    }

    override fun scoreNodes(ctx: FloatArray, nodesFlat: FloatArray, numNodes: Int): FloatArray? {
        val ls = layers ?: return null
        if (numNodes <= 0) return null
        val out = FloatArray(numNodes)
        val concat = FloatArray(EdgeFeatureExtractor.D_CTX + EdgeFeatureExtractor.D_NODE)
        System.arraycopy(ctx, 0, concat, 0, EdgeFeatureExtractor.D_CTX)
        for (i in 0 until numNodes) {
            System.arraycopy(nodesFlat, i * EdgeFeatureExtractor.D_NODE, concat, EdgeFeatureExtractor.D_CTX, EdgeFeatureExtractor.D_NODE)
            val h1 = linear(ls[3], concat, gelu = true)
            val h2 = linear(ls[4], h1, gelu = true)
            out[i] = linear(ls[5], h2, gelu = false)[0]
        }
        return out
    }

    override fun scoreApps(ctx: FloatArray, appsFlat: FloatArray, numApps: Int): FloatArray? {
        val ls = layers ?: return null
        if (numApps <= 0) return null
        val out = FloatArray(numApps)
        val concat = FloatArray(EdgeFeatureExtractor.D_CTX + EdgeFeatureExtractor.D_APP)
        System.arraycopy(ctx, 0, concat, 0, EdgeFeatureExtractor.D_CTX)
        for (i in 0 until numApps) {
            System.arraycopy(appsFlat, i * EdgeFeatureExtractor.D_APP, concat, EdgeFeatureExtractor.D_CTX, EdgeFeatureExtractor.D_APP)
            val h1 = linear(ls[6], concat, gelu = true)
            val h2 = linear(ls[7], h1, gelu = true)
            out[i] = linear(ls[8], h2, gelu = false)[0]
        }
        return out
    }

    private fun linear(layer: Int8Layer, x: FloatArray, gelu: Boolean): FloatArray {
        val out = FloatArray(layer.outDim)
        val w = layer.weights
        for (o in 0 until layer.outDim) {
            var acc = 0f
            val base = o * layer.inDim
            for (i in 0 until layer.inDim) {
                acc += w[base + i].toFloat() * x[i]
            }
            val v = acc * layer.scales[o] + layer.bias[o]
            out[o] = if (gelu) geluScalar(v) else v
        }
        return out
    }

    private fun geluScalar(x: Float): Float {
        val x3 = x * x * x
        return 0.5f * x * (1f + tanh((SQRT_2_OVER_PI * (x + 0.044715f * x3)).toDouble()).toFloat())
    }

    private fun softmax(logits: FloatArray): FloatArray {
        var maxV = logits[0]
        for (i in 1 until logits.size) if (logits[i] > maxV) maxV = logits[i]
        val out = FloatArray(logits.size)
        var sum = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - maxV).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        if (sum > 0.0) {
            for (i in out.indices) out[i] = (out[i] / sum).toFloat()
        }
        return out
    }
}
