#!/usr/bin/env python3
"""Makes the app's RIFE models (assets/rife/rife425_WxH.param/.bin): RIFE v4.25 lite
(Practical-RIFE, MIT), motion step only, one fixed size per model, for ncnn.

The network is the same as the iOS app's (rife_net.py = its scripts/convert_rife.py); only the
weights file is read, with torch's weights-only loader.

  curl -L -o rife.zip https://huggingface.co/Bash2X/RIFE-Models/resolve/main/RIFE_v4.25.lite.zip
  unzip -j rife.zip train_log/flownet.pkl
  echo "81cdba223fe72a120130cc8552e5d2ecac824259d406f0c15323b3decf96b8b1  flownet.pkl" | sha256sum -c
  pip install torch==2.7.0 pnnx
  python3 convert_rife_ncnn.py flownet.pkl out 512x256,768x384
  # then: ncnnoptimize out/rife425_WxH.ncnn.param out/rife425_WxH.ncnn.bin rife425_WxH.param rife425_WxH.bin 65536

Model inputs: in0, in1 (RGB 0..1, the model's size; frames are stretched to it, which tested
much better than letterboxing), in2 (timestep, 1x1x1). Output out0: 5 x H x W = motion for
frame 0 (x, y) and frame 1 (x, y) in pixels of the model's size, then the mask before sigmoid.
"""
import os
import sys

import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rife_net import load, MotionOnly  # noqa: E402
import pnnx  # noqa: E402

pkl, out = sys.argv[1], sys.argv[2]
sizes = [tuple(int(v) for v in s.split('x')) for s in sys.argv[3].split(',')]
model = load(pkl, '425lite')
motion = MotionOnly(model.net, model.scales).eval()
os.makedirs(out, exist_ok=True)
for w, h in sizes:
    assert w % 128 == 0 and h % 128 == 0, "RIFE v4.25 needs sides in multiples of 128"
    ex = (torch.rand(1, 3, h, w), torch.rand(1, 3, h, w), torch.full((1, 1, 1, 1), 0.5))
    with torch.no_grad():
        pnnx.export(motion, os.path.join(out, f"rife425_{w}x{h}.pt"), ex)
    print("exported", w, h)
