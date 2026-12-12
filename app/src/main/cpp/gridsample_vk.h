// MEMC Play: GPU GridSample for the RIFE model (see gridsample.comp).
#pragma once
#include "layer.h"
#include "pipeline.h"

class GridSampleVk : public ncnn::Layer {
public:
    GridSampleVk();
    int load_param(const ncnn::ParamDict& pd) override;
    int create_pipeline(const ncnn::Option& opt) override;
    int destroy_pipeline(const ncnn::Option& opt) override;
    int forward(const std::vector<ncnn::Mat>& bottom_blobs, std::vector<ncnn::Mat>& top_blobs, const ncnn::Option& opt) const override;
    int forward(const std::vector<ncnn::VkMat>& bottom_blobs, std::vector<ncnn::VkMat>& top_blobs, ncnn::VkCompute& cmd, const ncnn::Option& opt) const override;

private:
    int sample_type = 1;
    int padding_mode = 1;
    int align_corner = 0;
    int permute_fusion = 0;
    ncnn::Pipeline* pipeline = nullptr;
};
