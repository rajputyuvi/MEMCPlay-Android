"""Like convert_ncnn.py, but folds each ResConv's per-channel scale (beta) into its convolution
(conv(x) * beta == conv'(x) with weights and bias times beta): same output, fewer GPU steps."""
import os, sys, torch
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import convert_rife_ios as R
import pnnx

def fold(module):
    for m in module.modules():
        if isinstance(m, R.ResConv) and not getattr(m, 'folded', False):
            b = m.beta.data.view(-1)
            m.conv.weight.data *= b.view(-1, 1, 1, 1)
            if m.conv.bias is not None:
                m.conv.bias.data *= b
            m.folded = True
R.ResConv.forward = lambda self, x: self.relu(self.conv(x) + x)

pkl, out = sys.argv[1], sys.argv[2]
sizes = [tuple(int(v) for v in s.split('x')) for s in sys.argv[3].split(',')]
model = R.load(pkl, '425lite')
fold(model)
motion = R.MotionOnly(model.net, model.scales).eval()
os.makedirs(out, exist_ok=True)
for w, h in sizes:
    ex = (torch.rand(1, 3, h, w), torch.rand(1, 3, h, w), torch.full((1, 1, 1, 1), 0.5))
    with torch.no_grad():
        pnnx.export(motion, os.path.join(out, f"rife425_{w}x{h}.pt"), ex)
    print("exported", w, h)
