# Copy of the iOS app's scripts/convert_rife.py (MEMCPlay repo): the RIFE v4.25 lite network
# (IFNetFast, MotionOnly). Used by convert_rife_ncnn.py so both apps run the identical model.
"""Converts RIFE (Practical-RIFE, MIT licence, github.com/hzwer/Practical-RIFE) into Core ML
models for the app: v4.25 lite (fast) and v4.26 (best quality).

Run by the build (GitHub Actions). Only the weights file (flownet.pkl) is taken from the
download, read with torch's safe weights-only loader; the network itself is written out below
(same layers as RIFE's IFNet_HDv3.py), so no downloaded code is run.

Makes one model per size; the app picks the size the iPhone can keep up with.
Inputs: img0, img1 (RGB images) and timestep (0...1). Output: the new frame (RGB image).

usage: python convert_rife.py <flownet.pkl> [<output folder>] [425lite|426]
"""
import os
import sys

import torch
import torch.nn as nn
import torch.nn.functional as F


def warp(ten_input, ten_flow):
    # Plain numbers (each model has a fixed size), so the converter sees constants.
    h, w = int(ten_flow.shape[2]), int(ten_flow.shape[3])
    in_h, in_w = int(ten_input.shape[2]), int(ten_input.shape[3])
    # Built by broadcasting a row and a column (no full-size constant grid in the model).
    horizontal = torch.linspace(-1.0, 1.0, w).view(1, 1, 1, w)
    vertical = torch.linspace(-1.0, 1.0, h).view(1, 1, h, 1)
    gx = horizontal + ten_flow[:, 0:1] / ((in_w - 1.0) / 2.0)
    gy = vertical + ten_flow[:, 1:2] / ((in_h - 1.0) / 2.0)
    g = torch.cat([gx, gy], 1).permute(0, 2, 3, 1)
    return F.grid_sample(input=ten_input, grid=g, mode="bilinear", padding_mode="border", align_corners=True)


def conv(in_planes, out_planes, kernel_size=3, stride=1, padding=1, dilation=1):
    return nn.Sequential(
        nn.Conv2d(in_planes, out_planes, kernel_size, stride, padding, dilation=dilation, bias=True),
        nn.LeakyReLU(0.2, True),
    )


class Head(nn.Module):
    def __init__(self):
        super().__init__()
        self.cnn0 = nn.Conv2d(3, 16, 3, 2, 1)
        self.cnn1 = nn.Conv2d(16, 16, 3, 1, 1)
        self.cnn2 = nn.Conv2d(16, 16, 3, 1, 1)
        self.cnn3 = nn.ConvTranspose2d(16, 4, 4, 2, 1)
        self.relu = nn.LeakyReLU(0.2, True)

    def forward(self, x):
        x = self.relu(self.cnn0(x))
        x = self.relu(self.cnn1(x))
        x = self.relu(self.cnn2(x))
        return self.cnn3(x)


class ResConv(nn.Module):
    def __init__(self, c, dilation=1):
        super().__init__()
        self.conv = nn.Conv2d(c, c, 3, 1, dilation, dilation=dilation, groups=1)
        self.beta = nn.Parameter(torch.ones((1, c, 1, 1)), requires_grad=True)
        self.relu = nn.LeakyReLU(0.2, True)

    def forward(self, x):
        return self.relu(self.conv(x) * self.beta + x)


class IFBlock(nn.Module):
    def __init__(self, in_planes, c=64):
        super().__init__()
        self.conv0 = nn.Sequential(conv(in_planes, c // 2, 3, 2, 1), conv(c // 2, c, 3, 2, 1))
        self.convblock = nn.Sequential(*[ResConv(c) for _ in range(8)])
        self.lastconv = nn.Sequential(nn.ConvTranspose2d(c, 4 * 13, 4, 2, 1), nn.PixelShuffle(2))

    def forward(self, x, flow=None, scale=1):
        x = F.interpolate(x, scale_factor=1.0 / scale, mode="bilinear", align_corners=False)
        if flow is not None:
            flow = F.interpolate(flow, scale_factor=1.0 / scale, mode="bilinear", align_corners=False) * 1.0 / scale
            x = torch.cat((x, flow), 1)
        feat = self.conv0(x)
        feat = self.convblock(feat)
        tmp = self.lastconv(feat)
        tmp = F.interpolate(tmp, scale_factor=scale, mode="bilinear", align_corners=False)
        return tmp[:, :4] * scale, tmp[:, 4:5], tmp[:, 5:]


# The two versions differ only in the last block's width and the motion scales they use.
VARIANTS = {
    "425lite": {"last_width": 24, "scales": (32, 16, 8, 4, 1), "prefix": "RIFE", "title": "v4.25 lite"},
    "426": {"last_width": 32, "scales": (16, 8, 4, 2, 1), "prefix": "RIFE426_", "title": "v4.26"},
}


class IFNet(nn.Module):
    def __init__(self, last_width=24):
        super().__init__()
        self.block0 = IFBlock(7 + 8, c=192)
        self.block1 = IFBlock(8 + 4 + 8 + 8, c=128)
        self.block2 = IFBlock(8 + 4 + 8 + 8, c=96)
        self.block3 = IFBlock(8 + 4 + 8 + 8, c=64)
        self.block4 = IFBlock(8 + 4 + 8 + 8, c=last_width)
        self.encode = Head()

    def forward(self, img0, img1, timestep, scale_list=(32, 16, 8, 4, 1)):
        t = timestep.repeat(1, 1, img0.shape[2], img0.shape[3])
        f0 = self.encode(img0)
        f1 = self.encode(img1)
        warped0, warped1 = img0, img1
        flow = mask = feat = None
        blocks = [self.block0, self.block1, self.block2, self.block3, self.block4]
        for i in range(5):
            if flow is None:
                flow, mask, feat = blocks[i](torch.cat((img0, img1, f0, f1, t), 1), None, scale=scale_list[i])
            else:
                wf0 = warp(f0, flow[:, :2])
                wf1 = warp(f1, flow[:, 2:4])
                fd, mask, feat = blocks[i](torch.cat((warped0, warped1, wf0, wf1, t, mask, feat), 1),
                                           flow, scale=scale_list[i])
                flow = flow + fd
            warped0 = warp(img0, flow[:, :2])
            warped1 = warp(img1, flow[:, 2:4])
        mask = torch.sigmoid(mask)
        return warped0 * mask + warped1 * (1 - mask)


class IFNetFast(IFNet):
    """Same network and weights, made lighter for phones: between blocks the pictures are
    warped at the size the next block works at (it shrinks its input straight away anyway),
    instead of at full size. Only the final warp is done at full size. Tiny differences from
    the original (warp-then-shrink vs shrink-then-warp), much less work and memory traffic."""

    @staticmethod
    def _run_block(block, x, flow, s):
        # IFBlock.forward without its own resizing: x (and flow) are already at 1/s size.
        if flow is not None:
            x = torch.cat((x, flow / s), 1)
        feat = block.conv0(x)
        feat = block.convblock(feat)
        tmp = block.lastconv(feat)
        return tmp[:, :4] * s, tmp[:, 4:5], tmp[:, 5:]

    def forward(self, img0, img1, timestep, scale_list=(32, 16, 8, 4, 1)):
        flow, mask = self.flow_and_mask(img0, img1, timestep, scale_list)
        warped0 = warp(img0, flow[:, :2])
        warped1 = warp(img1, flow[:, 2:4])
        mask = torch.sigmoid(mask)
        return warped0 * mask + warped1 * (1 - mask)

    def flow_and_mask(self, img0, img1, timestep, scale_list=(32, 16, 8, 4, 1)):
        """The motion (4 channels, in pixels of this size) and blend mask (before sigmoid)."""
        # Fixed sizes (each model has one size), as plain numbers so Core ML sees constants.
        h, w = int(img0.shape[2]), int(img0.shape[3])

        def rs(x, s, now=1):
            # x is at 1/now size; returns it at 1/s size (sizes known in advance, never read
            # from the tensor, so the converter sees plain constants).
            if s == now:
                return x
            return F.interpolate(x, size=(h // s, w // s), mode="bilinear", align_corners=False)

        t = timestep.repeat(1, 1, h, w)
        f0 = self.encode(img0)
        f1 = self.encode(img1)
        blocks = [self.block0, self.block1, self.block2, self.block3, self.block4]
        s = scale_list[0]
        flow, mask, feat = self._run_block(blocks[0], rs(torch.cat((img0, img1, f0, f1, t), 1), s), None, s)
        for i in range(1, 5):
            prev, s = scale_list[i - 1], scale_list[i]
            flow_s, mask_s, feat_s = rs(flow, s, prev), rs(mask, s, prev), rs(feat, s, prev)
            i0, i1, g0, g1, t_s = rs(img0, s), rs(img1, s), rs(f0, s), rs(f1, s), rs(t, s)
            w0 = warp(i0, flow_s[:, :2] / s)
            w1 = warp(i1, flow_s[:, 2:4] / s)
            wf0 = warp(g0, flow_s[:, :2] / s)
            wf1 = warp(g1, flow_s[:, 2:4] / s)
            fd, mask, feat = self._run_block(blocks[i], torch.cat((w0, w1, wf0, wf1, t_s, mask_s, feat_s), 1), flow_s, s)
            flow = flow_s + fd
        return rs(flow, 1, scale_list[4]), rs(mask, 1, scale_list[4])


class Interpolate(nn.Module):
    def __init__(self, net, scales):
        super().__init__()
        self.net = net
        self.scales = scales

    def forward(self, img0, img1, timestep):
        return torch.clamp(self.net(img0, img1, timestep, self.scales), 0.0, 1.0) * 255.0


class MotionOnly(nn.Module):
    """HD step 1: motion and mask from frames at the small size (fast, on the Neural Engine)."""

    def __init__(self, net, scales):
        super().__init__()
        self.net = net
        self.scales = scales

    def forward(self, img0, img1, timestep):
        flow, mask = self.net.flow_and_mask(img0, img1, timestep, self.scales)
        return torch.cat((flow, mask), 1)


class WarpBlend(nn.Module):
    """HD step 2: moves the full-size pixels along the motion (made 2x larger) and blends them.
    Runs in 32-bit floats so the sampling is exact at full size."""

    def __init__(self, height, width):
        super().__init__()
        self.size = (height, width)

    def forward(self, img0, img1, motion):
        m = F.interpolate(motion, size=self.size, mode="bilinear", align_corners=False)
        flow = m[:, :4] * 2.0
        mask = torch.sigmoid(m[:, 4:5])
        out = warp(img0, flow[:, :2]) * mask + warp(img1, flow[:, 2:4]) * (1 - mask)
        return torch.clamp(out, 0.0, 1.0) * 255.0


def load(weights_path, variant, fast=True):
    config = VARIANTS[variant]
    net = (IFNetFast if fast else IFNet)(config["last_width"])
    state = torch.load(weights_path, map_location="cpu", weights_only=True)
    state = {k.replace("module.", ""): v for k, v in state.items()}
    missing, unexpected = net.load_state_dict(state, strict=False)
    # Training-only layers (teacher, caltime) are expected to be left over.
    print("missing:", missing, "unused:", sorted({k.split('.')[0] for k in unexpected}))
    if missing:
        raise SystemExit("weights don't match the network")
    return Interpolate(net.eval(), config["scales"]).eval()


def check(model):
    """A square moved 8 px should come out about 4 px moved at t = 0.5."""
    h, w = 512, 896
    a = torch.zeros(1, 3, h, w); a[:, :, 200:300, 300:400] = 1
    b = torch.zeros(1, 3, h, w); b[:, :, 200:300, 308:408] = 1
    with torch.no_grad():
        mid = model(a, b, torch.full((1, 1, 1, 1), 0.5)) / 255
    cols = (mid[0, 0, 250] > 0.5).nonzero().flatten()
    print("middle frame square spans columns", int(cols.min()), "to", int(cols.max()), "(expected ~304 to ~403)")


def convert_hd(model, out_dir, variant):
    """1080p-class: motion at 896x512, picture rebuilt at 1792x1024 from the real pixels.
    The app normally does the picture step with its own Metal shader; this Core ML version of
    it is the fallback."""
    import coremltools as ct
    import numpy as np
    config = VARIANTS[variant]
    net, scales = model.net, model.scales
    sw, sh, bw, bh = 896, 512, 1792, 1024
    motion = MotionOnly(net, scales).eval()
    example = (torch.rand(1, 3, sh, sw), torch.rand(1, 3, sh, sw), torch.full((1, 1, 1, 1), 0.5))
    with torch.no_grad():
        traced = torch.jit.trace(motion, example)
    m1 = ct.convert(
        traced,
        inputs=[
            ct.ImageType(name="img0", shape=(1, 3, sh, sw), scale=1 / 255.0, color_layout=ct.colorlayout.RGB),
            ct.ImageType(name="img1", shape=(1, 3, sh, sw), scale=1 / 255.0, color_layout=ct.colorlayout.RGB),
            ct.TensorType(name="timestep", shape=(1, 1, 1, 1)),
        ],
        outputs=[ct.TensorType(name="motion", dtype=np.float16)],
        convert_to="mlprogram",
        compute_precision=ct.precision.FLOAT16,
        minimum_deployment_target=ct.target.iOS16,
    )
    m1.short_description = "RIFE " + config["title"] + " HD motion step (MIT, hzwer/Practical-RIFE)"
    m1.save(os.path.join(out_dir, config["prefix"] + "HDMotion.mlpackage"))
    blend = WarpBlend(bh, bw).eval()
    example = (torch.rand(1, 3, bh, bw), torch.rand(1, 3, bh, bw), torch.zeros(1, 5, sh, sw))
    with torch.no_grad():
        traced = torch.jit.trace(blend, example)
    m2 = ct.convert(
        traced,
        inputs=[
            ct.ImageType(name="img0", shape=(1, 3, bh, bw), scale=1 / 255.0, color_layout=ct.colorlayout.RGB),
            ct.ImageType(name="img1", shape=(1, 3, bh, bw), scale=1 / 255.0, color_layout=ct.colorlayout.RGB),
            ct.TensorType(name="motion", shape=(1, 5, sh, sw), dtype=np.float16),
        ],
        outputs=[ct.ImageType(name="frame", color_layout=ct.colorlayout.RGB)],
        convert_to="mlprogram",
        compute_precision=ct.precision.FLOAT32,
        minimum_deployment_target=ct.target.iOS16,
    )
    m2.short_description = "RIFE HD picture step (warp and blend at full size)"
    m2.save(os.path.join(out_dir, config["prefix"] + "HDBlend.mlpackage"))
    print("saved HD pair")


def convert(model, out_dir, variant):
    import coremltools as ct
    config = VARIANTS[variant]
    os.makedirs(out_dir, exist_ok=True)
    convert_hd(model, out_dir, variant)
    # Single-step models are no longer shipped (HD is faster and sharper); kept for experiments.
    for size, (w, h) in {}.items():
        name = config["prefix"] + size
        example = (torch.rand(1, 3, h, w), torch.rand(1, 3, h, w), torch.full((1, 1, 1, 1), 0.5))
        with torch.no_grad():
            traced = torch.jit.trace(model, example)
        mlmodel = ct.convert(
            traced,
            inputs=[
                ct.ImageType(name="img0", shape=(1, 3, h, w), scale=1 / 255.0, color_layout=ct.colorlayout.RGB),
                ct.ImageType(name="img1", shape=(1, 3, h, w), scale=1 / 255.0, color_layout=ct.colorlayout.RGB),
                ct.TensorType(name="timestep", shape=(1, 1, 1, 1)),
            ],
            outputs=[ct.ImageType(name="frame", color_layout=ct.colorlayout.RGB)],
            convert_to="mlprogram",
            compute_precision=ct.precision.FLOAT16,
            minimum_deployment_target=ct.target.iOS16,
        )
        mlmodel.short_description = "RIFE " + config["title"] + " frame interpolation (MIT, hzwer/Practical-RIFE)"
        path = os.path.join(out_dir, name + ".mlpackage")
        mlmodel.save(path)
        print("saved", path)


if __name__ == "__main__":
    variant = sys.argv[3] if len(sys.argv) > 3 else "425lite"
    model = load(sys.argv[1], variant)
    check(model)
    if len(sys.argv) > 2 and sys.argv[2]:
        convert(model, sys.argv[2], variant)
