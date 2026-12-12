// RIFE v4.25 lite (Practical-RIFE, MIT) for live MEMC, motion step only.
//
// The model (assets/rife/rife425_WxH.*, made by tools/rife/convert_rife_ncnn.py from the same
// network definition as the iOS app) takes two frames stretched to its fixed size and returns
// the motion for the moment halfway between them (4 channels: offset into frame 0 x/y, into
// frame 1 x/y, in pixels of that size) and the blend mask (weight of frame 0). The app applies
// them to the full-size frames on the GPU (MemcShaders.RIFE_INTERP), so the picture stays sharp.
// Every layer is a standard ncnn layer except GridSample (the warps), which ncnn runs only on the
// CPU; GridSampleVk (gridsample_vk.cpp) replaces it with a GPU version.
#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <algorithm>
#include "net.h"
#include "gpu.h"
#include "cpu.h"
#include "layer_type.h"
#include "gridsample_vk.h"

#define TAG "RIFE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

DEFINE_LAYER_CREATOR(GridSampleVk)

ncnn::Net* g_net = nullptr;
bool g_gpu = false;
bool g_instance = false;
int g_w = 0, g_h = 0;
std::mutex g_lock;

void release_locked() {
    delete g_net;
    g_net = nullptr;
    g_w = g_h = 0;
}

// One pass of the network on frames a and b (RGBA, g_w x g_h); writes flow + mask into dst.
// Returns milliseconds or a negative error code.
float run_locked(const unsigned char* a, const unsigned char* b, float* dst) {
    const int w = g_w, h = g_h;
    auto start = std::chrono::steady_clock::now();
    const float norm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
    ncnn::Mat in0 = ncnn::Mat::from_pixels(a, ncnn::Mat::PIXEL_RGBA2RGB, w, h);
    ncnn::Mat in1 = ncnn::Mat::from_pixels(b, ncnn::Mat::PIXEL_RGBA2RGB, w, h);
    in0.substract_mean_normalize(nullptr, norm);
    in1.substract_mean_normalize(nullptr, norm);
    ncnn::Mat timestep(1, 1, 1);
    timestep.fill(0.5f);

    ncnn::Mat out;
    {
        ncnn::Extractor ex = g_net->create_extractor();
        ex.input("in0", in0);
        ex.input("in1", in1);
        ex.input("in2", timestep);
        int r = ex.extract("out0", out);
        if (r != 0) { LOGW("extract failed: %d", r); return -3.f; }
    }
    ncnn::Mat o = out;
    if (out.elempack != 1) ncnn::convert_packing(out, o, 1);
    if (o.elemsize == 2) { ncnn::Mat f32; ncnn::cast_float16_to_float32(o, f32); o = f32; }
    if (o.elemsize != 4 || o.c < 5 || o.w != w || o.h != h) {
        LOGW("unexpected output %dx%dx%d elemsize %zu", o.w, o.h, o.c, o.elemsize);
        return -4.f;
    }
    if (dst) {
        float* f = dst;
        for (int y = 0; y < h; y++) {
            const float* c0 = o.channel(0).row(y);
            const float* c1 = o.channel(1).row(y);
            const float* c2 = o.channel(2).row(y);
            const float* c3 = o.channel(3).row(y);
            for (int x = 0; x < w; x++) { *f++ = c0[x]; *f++ = c1[x]; *f++ = c2[x]; *f++ = c3[x]; }
        }
        for (int y = 0; y < h; y++) {
            const float* m = o.channel(4).row(y);
            for (int x = 0; x < w; x++) *f++ = 1.f / (1.f + std::exp(-m[x]));  // mask logits → weight
        }
    }
    return std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - start).count();
}

}  // namespace

extern "C" {

/** Loads assets/rife/<name>.param/.bin (name like "rife425_512x256", size w x h) and warms it up. */
JNIEXPORT jstring JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeInit(JNIEnv* env, jclass, jobject assets, jstring jname, jint w, jint h, jboolean preferGpu) {
    std::lock_guard<std::mutex> guard(g_lock);
    release_locked();
    AAssetManager* mgr = AAssetManager_fromJava(env, assets);
    const char* cname = env->GetStringUTFChars(jname, nullptr);
    std::string name(cname);
    env->ReleaseStringUTFChars(jname, cname);
    if (!g_instance) { ncnn::create_gpu_instance(); g_instance = true; }
    int gpus = ncnn::get_gpu_count();
    g_gpu = preferGpu && gpus > 0;

    g_net = new ncnn::Net();
    ncnn::Option& opt = g_net->opt;
    // CPU: the fast ("big") cores only, leaving the GPU free to draw the picture.
    ncnn::set_cpu_powersave(g_gpu ? 0 : 2);
    opt.num_threads = g_gpu ? 2 : std::max(1, ncnn::get_physical_big_cpu_count());
    opt.use_vulkan_compute = g_gpu;
    opt.use_fp16_packed = true;
    opt.use_fp16_storage = true;
    opt.use_fp16_arithmetic = true;
    opt.use_packing_layout = true;
    if (g_gpu) g_net->set_vulkan_device(ncnn::get_default_gpu_index());
    g_net->register_custom_layer(ncnn::LayerType::GridSample, GridSampleVk_layer_creator);
    std::string param = "rife/" + name + ".param", bin = "rife/" + name + ".bin";
    if (g_net->load_param(mgr, param.c_str()) != 0 || g_net->load_model(mgr, bin.c_str()) != 0) {
        LOGW("model %s failed to load", name.c_str());
        release_locked();
        return nullptr;
    }
    g_w = w;
    g_h = h;
    // Warm-up: the first runs after loading are slow (GPU shaders get compiled and set up).
    std::string blank(static_cast<size_t>(w) * h * 4, '\0');
    for (int i = 0; i < 2; i++) {
        if (run_locked(reinterpret_cast<const unsigned char*>(blank.data()), reinterpret_cast<const unsigned char*>(blank.data()), nullptr) < 0) {
            LOGW("warm-up failed");
            release_locked();
            return nullptr;
        }
    }
    std::string device = g_gpu ? std::string(ncnn::get_gpu_info(ncnn::get_default_gpu_index()).device_name()) : std::string("CPU");
    LOGI("RIFE %s ready on %s (%d threads)", name.c_str(), device.c_str(), opt.num_threads);
    return env->NewStringUTF(device.c_str());
}

/**
 * rgba0/rgba1: w*h*4 bytes (direct buffers, the model's size). out: direct float buffer of w*h*5:
 * w*h*4 interleaved (f0x, f0y, f1x, f1y) in pixels of the model's size, then w*h mask (weight of
 * frame 0), for the halfway moment. Returns milliseconds, or a negative error code.
 */
JNIEXPORT jfloat JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeFlow(JNIEnv* env, jclass, jobject rgba0, jobject rgba1, jint w, jint h, jobject out) {
    std::lock_guard<std::mutex> guard(g_lock);
    if (!g_net) return -1.f;
    if (w != g_w || h != g_h) return -5.f;
    auto* p0 = static_cast<const unsigned char*>(env->GetDirectBufferAddress(rgba0));
    auto* p1 = static_cast<const unsigned char*>(env->GetDirectBufferAddress(rgba1));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(out));
    if (!p0 || !p1 || !dst) return -2.f;
    return run_locked(p0, p1, dst);
}

JNIEXPORT jboolean JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeUsesGpu(JNIEnv*, jclass) { return g_gpu; }

JNIEXPORT void JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeRelease(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> guard(g_lock);
    release_locked();
}

}  // extern "C"
