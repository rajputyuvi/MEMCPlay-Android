// MEMC Play: GPU GridSample for the RIFE model. Only the variant the model uses is supported:
// bilinear (sample_type 1), border padding (2), align_corners (1), permute_fusion (1).
#include "gridsample_vk.h"
#include <algorithm>
#include <cmath>
#include "paramdict.h"
#include "gpu.h"
#include "command.h"
#include "gridsample.comp.hex.h"

using namespace ncnn;

GridSampleVk::GridSampleVk() {
    one_blob_only = false;
    support_inplace = false;
    support_vulkan = true;
    support_packing = false;
    support_vulkan_packing = false;   // one value per element on the GPU too
}

int GridSampleVk::load_param(const ParamDict& pd) {
    sample_type = pd.get(0, 1);
    padding_mode = pd.get(1, 1);
    align_corner = pd.get(2, 0);
    permute_fusion = pd.get(3, 0);
    if (sample_type != 1 || padding_mode != 2 || align_corner != 1 || permute_fusion != 1) return -1;
    return 0;
}

int GridSampleVk::create_pipeline(const Option& opt) {
    if (!vkdev) return 0;
    std::vector<vk_specialization_type> specializations;
    std::vector<uint32_t> spirv;
    if (compile_spirv_module(gridsample_comp_data, sizeof(gridsample_comp_data), opt, spirv) != 0) return -1;
    pipeline = new Pipeline(vkdev);
    pipeline->set_optimal_local_size_xyz();
    return pipeline->create(spirv.data(), spirv.size() * 4, specializations);
}

int GridSampleVk::destroy_pipeline(const Option&) {
    delete pipeline;
    pipeline = nullptr;
    return 0;
}

// CPU version (used only if the GPU isn't).
int GridSampleVk::forward(const std::vector<Mat>& bottom_blobs, std::vector<Mat>& top_blobs, const Option& opt) const {
    const Mat& image = bottom_blobs[0];
    const Mat& grid = bottom_blobs[1];
    const int w = image.w, h = image.h, c = image.c;
    const int outw = grid.w, outh = grid.h;
    Mat& top = top_blobs[0];
    top.create(outw, outh, c, 4u, opt.blob_allocator);
    if (top.empty()) return -100;
    const float* gxs = grid.channel(0);
    const float* gys = grid.channel(1);
    #pragma omp parallel for num_threads(opt.num_threads)
    for (int qr = 0; qr < c * outh; qr++) {
        const int q = qr / outh, row = qr % outh;
        const Mat im = image.channel(q);
        float* o = top.channel(q);
        for (int i = row * outw; i < (row + 1) * outw; i++) {
            float sx = std::clamp((gxs[i] + 1.f) * 0.5f * (w - 1), 0.f, float(w - 1));
            float sy = std::clamp((gys[i] + 1.f) * 0.5f * (h - 1), 0.f, float(h - 1));
            int x0 = (int)std::floor(sx), y0 = (int)std::floor(sy);
            int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
            float a = sx - x0, b = sy - y0;
            float v4 = im.row(y0)[x0] * (1 - a) + im.row(y0)[x1] * a;
            float v5 = im.row(y1)[x0] * (1 - a) + im.row(y1)[x1] * a;
            o[i] = v4 * (1 - b) + v5 * b;
        }
    }
    return 0;
}

int GridSampleVk::forward(const std::vector<VkMat>& bottom_blobs, std::vector<VkMat>& top_blobs, VkCompute& cmd, const Option& opt) const {
    const VkMat& image = bottom_blobs[0];
    const VkMat& grid = bottom_blobs[1];
    if (image.elempack != 1 || grid.elempack != 1 || grid.c != 2) return -1;
    VkMat& top = top_blobs[0];
    top.create(grid.w, grid.h, image.c, image.elemsize, 1, opt.blob_vkallocator);
    if (top.empty()) return -100;

    std::vector<VkMat> bindings(3);
    bindings[0] = image;
    bindings[1] = grid;
    bindings[2] = top;
    std::vector<vk_constant_type> constants(8);
    constants[0].i = image.w;
    constants[1].i = image.h;
    constants[2].i = image.c;
    constants[3].i = (int)image.cstep;
    constants[4].i = top.w;
    constants[5].i = top.h;
    constants[6].i = (int)top.cstep;
    constants[7].i = (int)grid.cstep;
    cmd.record_pipeline(pipeline, bindings, constants, top);
    return 0;
}
