// Runs an app RIFE model (assets/rife/rife425_WxH.*) with ncnn on two RGB frames, CPU (gpu=0) or Vulkan (gpu=1).
// usage: rife425_test model.param model.bin w h gpu a.rgb b.rgb out.bin   -> out: 5 x h x w floats (flow 4, mask logits)
#include <cstdio>
#include <chrono>
#include <vector>
#include "net.h"
#include "gpu.h"
int main(int argc, char** argv) {
    int w = atoi(argv[3]), h = atoi(argv[4]); bool gpu = atoi(argv[5]);
    ncnn::Net net;
    net.opt.use_vulkan_compute = gpu; net.opt.num_threads = 2;
    net.opt.use_fp16_packed = net.opt.use_fp16_storage = net.opt.use_fp16_arithmetic = true;
    if (net.load_param(argv[1]) || net.load_model(argv[2])) { printf("load failed\n"); return 1; }
    std::vector<unsigned char> a(w * h * 3), b(w * h * 3);
    FILE* f = fopen(argv[6], "rb"); fread(a.data(), 1, a.size(), f); fclose(f);
    f = fopen(argv[7], "rb"); fread(b.data(), 1, b.size(), f); fclose(f);
    const float norm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
    ncnn::Mat i0 = ncnn::Mat::from_pixels(a.data(), ncnn::Mat::PIXEL_RGB, w, h);
    ncnn::Mat i1 = ncnn::Mat::from_pixels(b.data(), ncnn::Mat::PIXEL_RGB, w, h);
    i0.substract_mean_normalize(nullptr, norm); i1.substract_mean_normalize(nullptr, norm);
    ncnn::Mat t(1, 1, 1); t.fill(0.5f);
    double best = 1e9; ncnn::Mat out;
    for (int run = 0; run < 3; run++) {
        auto s = std::chrono::steady_clock::now();
        ncnn::Extractor ex = net.create_extractor();
        ex.input("in0", i0); ex.input("in1", i1); ex.input("in2", t);
        int r = ex.extract("out0", out);
        double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - s).count();
        if (r) { printf("extract %d\n", r); return 2; }
        best = std::min(best, ms);
    }
    printf("out %dx%dx%d, best %.0f ms\n", out.w, out.h, out.c, best);
    f = fopen(argv[8], "wb");
    for (int q = 0; q < out.c; q++) for (int y = 0; y < out.h; y++) fwrite(out.channel(q).row(y), 4, out.w, f);
    fclose(f);
    return 0;
}
