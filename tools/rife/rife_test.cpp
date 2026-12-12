// PC test: runs RIFE v4.6 (ncnn, CPU) on two RGB frames and dumps the in-between image,
// the final flow (blob 327, 4ch) and mask (blob 332).
// usage: rife_test model_dir a.rgb b.rgb w h t out_prefix
#include <cstdio>
#include <cmath>
#include <vector>
#include <chrono>
#include <algorithm>
#include "net.h"
#include "layer.h"

class Warp : public ncnn::Layer {
public:
    Warp() { one_blob_only = false; }
    virtual int forward(const std::vector<ncnn::Mat>& bottom, std::vector<ncnn::Mat>& top, const ncnn::Option& opt) const {
        const ncnn::Mat& img = bottom[0];
        const ncnn::Mat& flow = bottom[1];
        int w = img.w, h = img.h, c = img.c;
        ncnn::Mat& out = top[0];
        out.create(w, h, c);
        for (int q = 0; q < c; q++) {
            float* o = out.channel(q);
            const ncnn::Mat im = img.channel(q);
            const float* fx = flow.channel(0);
            const float* fy = flow.channel(1);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                float sx = x + *fx++, sy = y + *fy++;
                int x0 = (int)floorf(sx), y0 = (int)floorf(sy);
                float a = sx - x0, b = sy - y0;
                int x1 = std::clamp(x0 + 1, 0, w - 1), y1 = std::clamp(y0 + 1, 0, h - 1);
                x0 = std::clamp(x0, 0, w - 1); y0 = std::clamp(y0, 0, h - 1);
                float v4 = im.row(y0)[x0] * (1 - a) + im.row(y0)[x1] * a;
                float v5 = im.row(y1)[x0] * (1 - a) + im.row(y1)[x1] * a;
                *o++ = v4 * (1 - b) + v5 * b;
            }
        }
        return 0;
    }
};
DEFINE_LAYER_CREATOR(Warp)

static std::vector<unsigned char> readAll(const char* p) {
    FILE* f = fopen(p, "rb"); std::vector<unsigned char> d;
    fseek(f, 0, SEEK_END); d.resize(ftell(f)); fseek(f, 0, SEEK_SET);
    fread(d.data(), 1, d.size(), f); fclose(f); return d;
}

static void dump(const char* path, const ncnn::Mat& m, int w, int h) {
    FILE* f = fopen(path, "wb");
    for (int q = 0; q < m.c; q++) for (int y = 0; y < h; y++) fwrite(m.channel(q).row(y), 4, w, f);
    fclose(f);
}

int main(int argc, char** argv) {
    if (argc < 8) return 1;
    std::string dir = argv[1];
    int w = atoi(argv[4]), h = atoi(argv[5]);
    float t = atof(argv[6]);
    std::string out = argv[7];
    ncnn::Net net;
    net.opt.use_vulkan_compute = false;
    net.opt.num_threads = 2;
    net.opt.lightmode = false;
    net.register_custom_layer("rife.Warp", Warp_layer_creator);
    if (net.load_param((dir + "/flownet.param").c_str()) || net.load_model((dir + "/flownet.bin").c_str())) { fprintf(stderr, "load failed\n"); return 2; }

    auto a = readAll(argv[2]), b = readAll(argv[3]);
    int wp = (w + 31) / 32 * 32, hp = (h + 31) / 32 * 32;
    ncnn::Mat in0 = ncnn::Mat::from_pixels(a.data(), ncnn::Mat::PIXEL_RGB, w, h);
    ncnn::Mat in1 = ncnn::Mat::from_pixels(b.data(), ncnn::Mat::PIXEL_RGB, w, h);
    const float norm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
    in0.substract_mean_normalize(0, norm);
    in1.substract_mean_normalize(0, norm);
    ncnn::Mat p0, p1;
    ncnn::copy_make_border(in0, p0, 0, hp - h, 0, wp - w, ncnn::BORDER_CONSTANT, 0.f);
    ncnn::copy_make_border(in1, p1, 0, hp - h, 0, wp - w, ncnn::BORDER_CONSTANT, 0.f);
    ncnn::Mat ts(wp, hp, 1); ts.fill(t);

    auto t0 = std::chrono::steady_clock::now();
    ncnn::Extractor ex = net.create_extractor();
    ex.input("in0", p0); ex.input("in1", p1); ex.input("in2", ts);
    ncnn::Mat o, flow, mask;
    ex.extract("out0", o);
    ex.extract("327", flow);
    ex.extract("332", mask);
    double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    fprintf(stderr, "%dx%d (padded %dx%d) t=%.2f: %.0f ms, flow %dx%dx%d mask %dx%dx%d\n", w, h, wp, hp, t, ms, flow.w, flow.h, flow.c, mask.w, mask.h, mask.c);
    dump((out + ".img").c_str(), o, w, h);
    dump((out + ".flow").c_str(), flow, w, h);
    dump((out + ".mask").c_str(), mask, w, h);
    return 0;
}
