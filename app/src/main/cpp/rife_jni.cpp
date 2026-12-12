// RIFE v4.6 for live MEMC: runs the network on a small copy of two frames and returns only its
// final motion (blob "327": flow for frame 0 in x/y, flow for frame 1 in x/y) and blend mask
// (blob "332"). The app applies them to the full-size frames on the GPU (MemcShaders.RIFE_INTERP),
// so the picture stays sharp while the motion comes from the AI model.
#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <chrono>
#include <cstring>
#include <vector>
#include <mutex>
#include <string>
#include <algorithm>
#include "net.h"
#include "gpu.h"
#include "cpu.h"
#include "layer.h"
#include "rife_ops.h"

#define TAG "RIFE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

// RIFE's "rife.Warp" layer (from rife-ncnn-vulkan, warp.cpp) moves images by the motion found so
// far between the network's stages, on the GPU. (Version 1.1 had an empty stand-in here, assuming
// it only ran at the very end; it runs at every stage, so every run failed: "AI 0%".)
DEFINE_LAYER_CREATOR(Warp)

ncnn::Net* g_net = nullptr;
bool g_gpu = false;
bool g_instance = false;
std::mutex g_lock;

void release_locked() {
    delete g_net;
    g_net = nullptr;
}

/** One RIFE run on two RGBA frames (w x h); writes flow + mask to dst. Returns ms or a negative code. */
float run_locked(const unsigned char* p0, const unsigned char* p1, int w, int h, float* dst) {
    if (!g_net) return -1.f;
    auto start = std::chrono::steady_clock::now();

    const int wp = (w + 31) / 32 * 32;
    const int hp = (h + 31) / 32 * 32;
    const float norm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
    ncnn::Mat in0 = ncnn::Mat::from_pixels(p0, ncnn::Mat::PIXEL_RGBA2RGB, w, h);
    ncnn::Mat in1 = ncnn::Mat::from_pixels(p1, ncnn::Mat::PIXEL_RGBA2RGB, w, h);
    in0.substract_mean_normalize(nullptr, norm);
    in1.substract_mean_normalize(nullptr, norm);
    ncnn::Mat pad0, pad1;
    ncnn::copy_make_border(in0, pad0, 0, hp - h, 0, wp - w, ncnn::BORDER_CONSTANT, 0.f);
    ncnn::copy_make_border(in1, pad1, 0, hp - h, 0, wp - w, ncnn::BORDER_CONSTANT, 0.f);
    ncnn::Mat timestep(wp, hp, 1);
    timestep.fill(0.5f);

    ncnn::Mat flow, mask;
    {
        ncnn::Extractor ex = g_net->create_extractor();
        ex.input("in0", pad0);
        ex.input("in1", pad1);
        ex.input("in2", timestep);
        int r = ex.extract("327", flow);
        if (r == 0) r = ex.extract("332", mask);
        if (r != 0) { LOGW("extract failed: %d", r); return -3.f; }
    }
    // Plain fp32, one value per element.
    ncnn::Mat flow1 = flow, mask1 = mask;
    if (flow.elempack != 1) ncnn::convert_packing(flow, flow1, 1);
    if (mask.elempack != 1) ncnn::convert_packing(mask, mask1, 1);
    // Half floats from the GPU path: widen to fp32.
    if (flow1.elemsize == 2) { ncnn::Mat f32; ncnn::cast_float16_to_float32(flow1, f32); flow1 = f32; }
    if (mask1.elemsize == 2) { ncnn::Mat f32; ncnn::cast_float16_to_float32(mask1, f32); mask1 = f32; }
    if (flow1.elemsize != 4 || mask1.elemsize != 4 || flow1.c < 4 || flow1.w < w || flow1.h < h) {
        LOGW("unexpected output %dx%dx%d elemsize %zu", flow1.w, flow1.h, flow1.c, flow1.elemsize);
        return -4.f;
    }

    // Interleave flow (cropped to w x h) for a 4-channel texture, then the mask.
    float* f = dst;
    for (int y = 0; y < h; y++) {
        const float* c0 = flow1.channel(0).row(y);
        const float* c1 = flow1.channel(1).row(y);
        const float* c2 = flow1.channel(2).row(y);
        const float* c3 = flow1.channel(3).row(y);
        for (int x = 0; x < w; x++) {
            *f++ = c0[x]; *f++ = c1[x]; *f++ = c2[x]; *f++ = c3[x];
        }
    }
    for (int y = 0; y < h; y++) {
        memcpy(f, mask1.channel(0).row(y), sizeof(float) * w);
        f += w;
    }
    return std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - start).count();
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeInit(JNIEnv* env, jclass, jobject assets, jint w, jint h, jboolean preferGpu) {
    std::lock_guard<std::mutex> guard(g_lock);
    release_locked();
    AAssetManager* mgr = AAssetManager_fromJava(env, assets);
    if (!g_instance) { ncnn::create_gpu_instance(); g_instance = true; }
    int gpus = ncnn::get_gpu_count();
    g_gpu = preferGpu && gpus > 0;

    g_net = new ncnn::Net();
    ncnn::Option& opt = g_net->opt;
    opt.lightmode = false;            // keep the motion/mask blobs to read them
    // CPU: the fast ("big") cores only, leaving the GPU free to draw the picture.
    ncnn::set_cpu_powersave(g_gpu ? 0 : 2);
    opt.num_threads = g_gpu ? 2 : std::max(1, ncnn::get_physical_big_cpu_count());
    opt.use_vulkan_compute = g_gpu;
    opt.use_fp16_packed = true;
    opt.use_fp16_storage = true;
    opt.use_fp16_arithmetic = true;
    opt.use_packing_layout = true;
    if (g_gpu) g_net->set_vulkan_device(ncnn::get_default_gpu_index());
    g_net->register_custom_layer("rife.Warp", Warp_layer_creator);

    if (g_net->load_param(mgr, "rife-v4.6/flownet.param") != 0 || g_net->load_model(mgr, "rife-v4.6/flownet.bin") != 0) {
        LOGW("model failed to load");
        release_locked();
        return nullptr;
    }
    std::string device = g_gpu ? std::string(ncnn::get_gpu_info(ncnn::get_default_gpu_index()).device_name()) : std::string("CPU");
    // Warm-up at the working size: the first runs build GPU pipelines and buffers.
    {
        std::vector<unsigned char> a(size_t(w) * h * 4), b(a.size());
        for (size_t i = 0; i < a.size(); i++) { a[i] = (unsigned char)(i * 7); b[i] = (unsigned char)(i * 7 + 24); }
        std::vector<float> out(size_t(w) * h * 5);
        for (int i = 0; i < 2; i++) {
            if (run_locked(a.data(), b.data(), w, h, out.data()) < 0) { LOGW("warm-up failed"); release_locked(); return nullptr; }
        }
    }
    LOGI("RIFE 4.6 ready on %s at %dx%d (%d threads)", device.c_str(), w, h, opt.num_threads);
    return env->NewStringUTF(device.c_str());
}

/**
 * rgba0/rgba1: w*h*4 bytes (direct buffers). out: direct float buffer of w*h*5:
 * first w*h*4 interleaved (f0x, f0y, f1x, f1y) in pixels of this size, then w*h mask (weight of
 * frame 0). Flows are for the moment halfway between the frames. Returns milliseconds, or -1.
 */
JNIEXPORT jfloat JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeFlow(JNIEnv* env, jclass, jobject rgba0, jobject rgba1, jint w, jint h, jobject out) {
    std::lock_guard<std::mutex> guard(g_lock);
    if (!g_net) return -1.f;
    auto* p0 = static_cast<const unsigned char*>(env->GetDirectBufferAddress(rgba0));
    auto* p1 = static_cast<const unsigned char*>(env->GetDirectBufferAddress(rgba1));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(out));
    if (!p0 || !p1 || !dst) return -2.f;
    return run_locked(p0, p1, w, h, dst);
}

JNIEXPORT jboolean JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeUsesGpu(JNIEnv*, jclass) { return g_gpu; }

JNIEXPORT void JNICALL
Java_com_memcplay_app_memc_RifeEngine_nativeRelease(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> guard(g_lock);
    release_locked();
}

}  // extern "C"
