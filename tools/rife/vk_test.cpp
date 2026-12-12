// Runs the app's exact RIFE code path (app/src/main/cpp/rife_jni.cpp) on desktop Vulkan, e.g. Mesa lavapipe:
// VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.json ./vk_test model_dir w h 1 out.bin a.rgb b.rgb
#include <cstdio>
#include <cstring>
#include <vector>
#include <string>
#include "net.h"
#include "gpu.h"
#include "layer.h"
#include "rife_ops.h"
DEFINE_LAYER_CREATOR(Warp)

int main(int argc, char** argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    std::string dir = argv[1]; int w = atoi(argv[2]), h = atoi(argv[3]); bool gpu = atoi(argv[4]);
    ncnn::create_gpu_instance();
    printf("gpus %d\n", ncnn::get_gpu_count());
    ncnn::Net net;
    ncnn::Option& opt = net.opt;
    opt.lightmode = false; opt.num_threads = 2; opt.use_vulkan_compute = gpu;
    opt.use_fp16_packed = true; opt.use_fp16_storage = true; opt.use_fp16_arithmetic = true; opt.use_packing_layout = true;
    if (gpu) net.set_vulkan_device(ncnn::get_default_gpu_index());
    net.register_custom_layer("rife.Warp", Warp_layer_creator);
    int lp = net.load_param((dir + "/flownet.param").c_str());
    int lm = net.load_model((dir + "/flownet.bin").c_str());
    printf("load %d %d\n", lp, lm);
    std::vector<unsigned char> p0(w * h * 4, 255), p1(w * h * 4, 255);
    if (argc > 7) {  // real frames: RGB files
        FILE* a = fopen(argv[6], "rb"); FILE* b = fopen(argv[7], "rb");
        for (int i = 0; i < w * h; i++) { fread(&p0[i * 4], 1, 3, a); fread(&p1[i * 4], 1, 3, b); }
        fclose(a); fclose(b);
    } else for (int i = 0; i < w * h * 4; i++) { p0[i] = (i * 7) & 255; p1[i] = (i * 7 + 20) & 255; }
    const int wp = (w + 31) / 32 * 32, hp = (h + 31) / 32 * 32;
    const float norm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
    ncnn::Mat in0 = ncnn::Mat::from_pixels(p0.data(), ncnn::Mat::PIXEL_RGBA2RGB, w, h);
    ncnn::Mat in1 = ncnn::Mat::from_pixels(p1.data(), ncnn::Mat::PIXEL_RGBA2RGB, w, h);
    in0.substract_mean_normalize(nullptr, norm); in1.substract_mean_normalize(nullptr, norm);
    ncnn::Mat pad0, pad1;
    ncnn::copy_make_border(in0, pad0, 0, hp - h, 0, wp - w, ncnn::BORDER_CONSTANT, 0.f);
    ncnn::copy_make_border(in1, pad1, 0, hp - h, 0, wp - w, ncnn::BORDER_CONSTANT, 0.f);
    ncnn::Mat ts(wp, hp, 1); ts.fill(0.5f);
    ncnn::Mat flow, mask;
    ncnn::Extractor ex = net.create_extractor();
    ex.input("in0", pad0); ex.input("in1", pad1); ex.input("in2", ts);
    int r1 = ex.extract("327", flow);
    int r2 = ex.extract("332", mask);
    printf("extract %d %d\n", r1, r2);
    printf("flow w%d h%d c%d d%d dims%d elemsize%zu elempack%d\n", flow.w, flow.h, flow.c, flow.d, flow.dims, flow.elemsize, flow.elempack);
    printf("mask w%d h%d c%d dims%d elemsize%zu elempack%d\n", mask.w, mask.h, mask.c, mask.dims, mask.elemsize, mask.elempack);
    if (argc > 5 && r1 == 0) {   // dump fp32 flow+mask cropped, for comparison
        ncnn::Mat f = flow, m = mask;
        FILE* fp = fopen(argv[5], "wb");
        for (int q = 0; q < 4; q++) for (int y = 0; y < h; y++) fwrite(f.channel(q).row(y), 4, w, fp);
        for (int y = 0; y < h; y++) fwrite(m.channel(0).row(y), 4, w, fp);
        fclose(fp);
    }
    return 0;
}
