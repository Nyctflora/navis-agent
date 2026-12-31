#include <jni.h>
#include <zlib.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace {

constexpr int kDCtx = 64;
constexpr int kDNode = 64;
constexpr int kDApp = 32;
constexpr int kNumActions = 8;
constexpr uint32_t kFormatVersion = 1;
constexpr uint32_t kNumLayers = 9;
constexpr char kMagic[8] = {'N', 'A', 'V', 'I', 'S', 'N', 'N', '1'};

// 错误码与 Kotlin 的 EdgeLoadCode 保持一致。
constexpr jint kErrOk = 0;
constexpr jint kErrMissing = -1;
constexpr jint kErrFormat = -2;
constexpr jint kErrChecksum = -3;
constexpr jint kErrShape = -4;

struct Int8Layer {
    uint32_t out_dim = 0;
    uint32_t in_dim = 0;
    std::vector<float> scales;
    std::vector<float> bias;
    std::vector<int8_t> weights;  // [out_dim * in_dim]
};

struct NavisNanoModel {
    bool loaded = false;
    Int8Layer layers[kNumLayers];
    size_t total_bytes = 0;
};

std::mutex g_model_mutex;
NavisNanoModel g_model;

inline float gelu_scalar(float x) {
    constexpr float kSqrt2OverPi = 0.7978845608f;
    float x3 = x * x * x;
    return 0.5f * x * (1.0f + std::tanh(kSqrt2OverPi * (x + 0.044715f * x3)));
}

/**
 * 按输出通道反量化 INT8 权重，ARM64 路径使用 NEON 并行完成矩阵向量乘法。
 */
void linear_int8(const Int8Layer& layer, const float* x, float* y, bool apply_gelu) {
    const uint32_t out_dim = layer.out_dim;
    const uint32_t in_dim = layer.in_dim;
    const int8_t* W = layer.weights.data();
    const float* scales = layer.scales.data();
    const float* bias = layer.bias.data();

    for (uint32_t o = 0; o < out_dim; ++o) {
        const int8_t* row = W + static_cast<size_t>(o) * in_dim;
        float acc = 0.0f;
        uint32_t i = 0;

#if defined(__aarch64__)
        float32x4_t vacc0 = vdupq_n_f32(0.0f);
        float32x4_t vacc1 = vdupq_n_f32(0.0f);
        float32x4_t vacc2 = vdupq_n_f32(0.0f);
        float32x4_t vacc3 = vdupq_n_f32(0.0f);

        for (; i + 16 <= in_dim; i += 16) {
            int8x16_t qw = vld1q_s8(row + i);
            int16x8_t lo16 = vmovl_s8(vget_low_s8(qw));
            int16x8_t hi16 = vmovl_s8(vget_high_s8(qw));

            float32x4_t w0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(lo16)));
            float32x4_t w1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(lo16)));
            float32x4_t w2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(hi16)));
            float32x4_t w3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(hi16)));

            vacc0 = vfmaq_f32(vacc0, w0, vld1q_f32(x + i));
            vacc1 = vfmaq_f32(vacc1, w1, vld1q_f32(x + i + 4));
            vacc2 = vfmaq_f32(vacc2, w2, vld1q_f32(x + i + 8));
            vacc3 = vfmaq_f32(vacc3, w3, vld1q_f32(x + i + 12));
        }
        float32x4_t vsum = vaddq_f32(vaddq_f32(vacc0, vacc1), vaddq_f32(vacc2, vacc3));
        acc = vaddvq_f32(vsum);
#endif
        for (; i < in_dim; ++i) {
            acc += static_cast<float>(row[i]) * x[i];
        }
        float val = acc * scales[o] + bias[o];
        y[o] = apply_gelu ? gelu_scalar(val) : val;
    }
}

void softmax_inplace(float* v, int n) {
    float max_v = v[0];
    for (int i = 1; i < n; ++i) {
        if (v[i] > max_v) max_v = v[i];
    }
    float sum = 0.0f;
    for (int i = 0; i < n; ++i) {
        v[i] = std::exp(v[i] - max_v);
        sum += v[i];
    }
    if (sum > 0.0f) {
        float inv = 1.0f / sum;
        for (int i = 0; i < n; ++i) v[i] *= inv;
    }
}

bool read_u32_le(const uint8_t* data, size_t size, size_t& pos, uint32_t& out) {
    if (pos + 4 > size) return false;
    std::memcpy(&out, data + pos, 4);
    pos += 4;
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_dev_navis_agent_edge_NavisEdgeNative_nativeLoadModel(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jpath
) {
    if (jpath == nullptr) return kErrMissing;
    const char* cpath = env->GetStringUTFChars(jpath, nullptr);
    if (cpath == nullptr) return kErrMissing;
    std::string path(cpath);
    env->ReleaseStringUTFChars(jpath, cpath);

    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) return kErrMissing;
    std::streamsize file_size = ifs.tellg();
    if (file_size < 20 || file_size > 64 * 1024 * 1024) return kErrFormat;

    std::vector<uint8_t> buf(static_cast<size_t>(file_size));
    ifs.seekg(0, std::ios::beg);
    if (!ifs.read(reinterpret_cast<char*>(buf.data()), file_size)) return kErrFormat;

    if (std::memcmp(buf.data(), kMagic, 8) != 0) return kErrFormat;

    size_t pos = 8;
    uint32_t version = 0, num_layers = 0, expected_crc = 0;
    if (!read_u32_le(buf.data(), buf.size(), pos, version) ||
        !read_u32_le(buf.data(), buf.size(), pos, num_layers) ||
        !read_u32_le(buf.data(), buf.size(), pos, expected_crc)) {
        return kErrFormat;
    }
    if (version != kFormatVersion || num_layers != kNumLayers) return kErrFormat;

    uint32_t actual_crc = static_cast<uint32_t>(
        crc32(0L, buf.data() + pos, static_cast<uInt>(buf.size() - pos))
    );
    if (actual_crc != expected_crc) return kErrChecksum;

    // 检查九层张量的维度后再读取权重。
    constexpr uint32_t expected_shapes[kNumLayers][2] = {
        {256, kDCtx},             // act1
        {128, 256},               // act2
        {kNumActions, 128},       // act3
        {256, kDCtx + kDNode},    // node1
        {128, 256},               // node2
        {1, 128},                 // node3
        {192, kDCtx + kDApp},     // app1
        {96, 192},                // app2
        {1, 96}                   // app3
    };

    NavisNanoModel parsed;
    parsed.total_bytes = buf.size();
    for (uint32_t l = 0; l < kNumLayers; ++l) {
        uint32_t out_dim = 0, in_dim = 0;
        if (!read_u32_le(buf.data(), buf.size(), pos, out_dim) ||
            !read_u32_le(buf.data(), buf.size(), pos, in_dim)) {
            return kErrFormat;
        }
        if (out_dim != expected_shapes[l][0] || in_dim != expected_shapes[l][1]) {
            return kErrShape;
        }
        const size_t scale_bytes = static_cast<size_t>(out_dim) * sizeof(float);
        const size_t bias_bytes = static_cast<size_t>(out_dim) * sizeof(float);
        const size_t weight_bytes = static_cast<size_t>(out_dim) * in_dim;
        if (pos + scale_bytes + bias_bytes + weight_bytes > buf.size()) return kErrFormat;

        Int8Layer& layer = parsed.layers[l];
        layer.out_dim = out_dim;
        layer.in_dim = in_dim;
        layer.scales.resize(out_dim);
        layer.bias.resize(out_dim);
        layer.weights.resize(weight_bytes);

        std::memcpy(layer.scales.data(), buf.data() + pos, scale_bytes);
        pos += scale_bytes;
        std::memcpy(layer.bias.data(), buf.data() + pos, bias_bytes);
        pos += bias_bytes;
        std::memcpy(layer.weights.data(), buf.data() + pos, weight_bytes);
        pos += weight_bytes;
    }

    parsed.loaded = true;
    {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        g_model = std::move(parsed);
    }
    return kErrOk;
}

JNIEXPORT void JNICALL
Java_dev_navis_agent_edge_NavisEdgeNative_nativeUnloadModel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    std::lock_guard<std::mutex> lock(g_model_mutex);
    g_model = NavisNanoModel{};
}

JNIEXPORT jfloatArray JNICALL
Java_dev_navis_agent_edge_NavisEdgeNative_nativeInferAction(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray jctx
) {
    if (jctx == nullptr || env->GetArrayLength(jctx) != kDCtx) return nullptr;
    float ctx[kDCtx];
    env->GetFloatArrayRegion(jctx, 0, kDCtx, ctx);

    float probs[kNumActions];
    {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (!g_model.loaded) return nullptr;
        float h1[256];
        float h2[128];
        linear_int8(g_model.layers[0], ctx, h1, true);
        linear_int8(g_model.layers[1], h1, h2, true);
        linear_int8(g_model.layers[2], h2, probs, false);
    }
    softmax_inplace(probs, kNumActions);

    jfloatArray out = env->NewFloatArray(kNumActions);
    if (out != nullptr) {
        env->SetFloatArrayRegion(out, 0, kNumActions, probs);
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_dev_navis_agent_edge_NavisEdgeNative_nativeScoreNodes(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray jctx,
    jfloatArray jnodes_flat,
    jint num_nodes
) {
    if (jctx == nullptr || jnodes_flat == nullptr || num_nodes <= 0) return nullptr;
    if (env->GetArrayLength(jctx) != kDCtx) return nullptr;
    if (env->GetArrayLength(jnodes_flat) < num_nodes * kDNode) return nullptr;

    float ctx[kDCtx];
    env->GetFloatArrayRegion(jctx, 0, kDCtx, ctx);

    std::vector<float> nodes_flat(static_cast<size_t>(num_nodes) * kDNode);
    env->GetFloatArrayRegion(jnodes_flat, 0, num_nodes * kDNode, nodes_flat.data());

    std::vector<float> scores(static_cast<size_t>(num_nodes));
    {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (!g_model.loaded) return nullptr;
        float concat_buf[kDCtx + kDNode];
        std::memcpy(concat_buf, ctx, kDCtx * sizeof(float));
        float h1[256];
        float h2[128];
        float out1[1];
        for (int i = 0; i < num_nodes; ++i) {
            std::memcpy(concat_buf + kDCtx, nodes_flat.data() + static_cast<size_t>(i) * kDNode, kDNode * sizeof(float));
            linear_int8(g_model.layers[3], concat_buf, h1, true);
            linear_int8(g_model.layers[4], h1, h2, true);
            linear_int8(g_model.layers[5], h2, out1, false);
            scores[i] = out1[0];
        }
    }

    jfloatArray out = env->NewFloatArray(num_nodes);
    if (out != nullptr) {
        env->SetFloatArrayRegion(out, 0, num_nodes, scores.data());
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_dev_navis_agent_edge_NavisEdgeNative_nativeScoreApps(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray jctx,
    jfloatArray japps_flat,
    jint num_apps
) {
    if (jctx == nullptr || japps_flat == nullptr || num_apps <= 0) return nullptr;
    if (env->GetArrayLength(jctx) != kDCtx) return nullptr;
    if (env->GetArrayLength(japps_flat) < num_apps * kDApp) return nullptr;

    float ctx[kDCtx];
    env->GetFloatArrayRegion(jctx, 0, kDCtx, ctx);

    std::vector<float> apps_flat(static_cast<size_t>(num_apps) * kDApp);
    env->GetFloatArrayRegion(japps_flat, 0, num_apps * kDApp, apps_flat.data());

    std::vector<float> scores(static_cast<size_t>(num_apps));
    {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (!g_model.loaded) return nullptr;
        float concat_buf[kDCtx + kDApp];
        std::memcpy(concat_buf, ctx, kDCtx * sizeof(float));
        float h1[192];
        float h2[96];
        float out1[1];
        for (int i = 0; i < num_apps; ++i) {
            std::memcpy(concat_buf + kDCtx, apps_flat.data() + static_cast<size_t>(i) * kDApp, kDApp * sizeof(float));
            linear_int8(g_model.layers[6], concat_buf, h1, true);
            linear_int8(g_model.layers[7], h1, h2, true);
            linear_int8(g_model.layers[8], h2, out1, false);
            scores[i] = out1[0];
        }
    }

    jfloatArray out = env->NewFloatArray(num_apps);
    if (out != nullptr) {
        env->SetFloatArrayRegion(out, 0, num_apps, scores.data());
    }
    return out;
}

JNIEXPORT jstring JNICALL
Java_dev_navis_agent_edge_NavisEdgeNative_nativeGetBackendInfo(
    JNIEnv* env,
    jobject /* thiz */
) {
#if defined(__aarch64__)
    const char* info = "ARM64 NEON INT8 (libnavis_edge.so)";
#else
    const char* info = "Native C++ INT8 (libnavis_edge.so)";
#endif
    return env->NewStringUTF(info);
}

}  // extern "C"
