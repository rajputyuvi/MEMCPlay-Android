#!/usr/bin/env python3
"""Compares RIFE (full size, small copy, motion applied to full frames) with the fast engine.
Build rife_test first: g++ -O2 -fopenmp -std=c++17 rife_test.cpp -I<ncnn>/include/ncnn -L<ncnn>/lib -lncnn ... -o rife_test
usage: rife_eval.py frames.npy step phases sizes pairs   (frames.npy: N x H x W x 3 uint8)
"""
import numpy as np, subprocess, sys, os
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
import memc_test, moderngl
from PIL import Image

MODEL = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'app', 'src', 'main', 'assets', 'rife-v4.6')

def psnr(x, y):
    mse = np.mean((x.astype(np.float32) - y.astype(np.float32)) ** 2)
    return 99 if mse == 0 else 10 * np.log10(255 ** 2 / mse)

def resize(img, w, h):
    return np.array(Image.fromarray(img).resize((w, h), Image.BILINEAR))

def rife(a, b, t, w, h):
    sa, sb = resize(a, w, h), resize(b, w, h)
    sa.tofile('/tmp/ra.rgb'); sb.tofile('/tmp/rb.rgb')
    r = subprocess.run([os.path.join(os.path.dirname(os.path.abspath(__file__)), 'rife_test'), MODEL, '/tmp/ra.rgb', '/tmp/rb.rgb', str(w), str(h), str(t), '/tmp/ro'], capture_output=True, text=True)
    ms = float(r.stderr.split(':')[1].split('ms')[0])
    img = np.fromfile('/tmp/ro.img', np.float32).reshape(3, h, w).transpose(1, 2, 0)
    flow = np.fromfile('/tmp/ro.flow', np.float32).reshape(4, h, w)
    mask = np.fromfile('/tmp/ro.mask', np.float32).reshape(h, w)
    return np.clip(img * 255 + 0.5, 0, 255).astype(np.uint8), flow, mask, ms

def bilinear(img, sx, sy):
    H, W = img.shape[:2]
    x0 = np.floor(sx).astype(int); y0 = np.floor(sy).astype(int)
    ax = (sx - x0)[..., None]; ay = (sy - y0)[..., None]
    x1 = np.clip(x0 + 1, 0, W - 1); y1 = np.clip(y0 + 1, 0, H - 1)
    x0 = np.clip(x0, 0, W - 1); y0 = np.clip(y0, 0, H - 1)
    f = img.astype(np.float32)
    v4 = f[y0, x0] * (1 - ax) + f[y0, x1] * ax
    v5 = f[y1, x0] * (1 - ax) + f[y1, x1] * ax
    return v4 * (1 - ay) + v5 * ay

def apply_flow_full(a, b, flow, mask, scale_t=None):
    """Upscale small RIFE flow/mask to full size and warp the full frames (what the GL shader will do)."""
    H, W = a.shape[:2]; h, w = mask.shape
    sx, sy = W / w, H / h
    up = lambda c: np.array(Image.fromarray(c).resize((W, H), Image.BILINEAR))
    f = [up(flow[i]) for i in range(4)]
    m = up(mask)[..., None]
    f0x, f0y, f1x, f1y = f[0] * sx, f[1] * sy, f[2] * sx, f[3] * sy
    if scale_t is not None:  # derive phase t from flows computed at 0.5
        t = scale_t
        f0x, f0y = f0x * (t / 0.5), f0y * (t / 0.5)
        f1x, f1y = f1x * ((1 - t) / 0.5), f1y * ((1 - t) / 0.5)
    gy, gx = np.mgrid[0:H, 0:W].astype(np.float32)
    c0 = bilinear(a, gx + f0x, gy + f0y)
    c1 = bilinear(b, gx + f1x, gy + f1y)
    return np.clip(c0 * m + c1 * (1 - m) + 0.5, 0, 255).astype(np.uint8)

def fast_engine(memc, a, b, t):
    ta = memc.tex((a.shape[1], a.shape[0]), 3); ta.write(a[::-1].tobytes())
    tb = memc.tex((a.shape[1], a.shape[0]), 3); tb.write(b[::-1].tobytes())
    field, _, _ = memc.motion(memc.pyramid(ta), memc.pyramid(tb))
    out = memc.interpolate(ta, tb, field, t)[::-1]
    for x in (ta, tb, field): x.release()
    return out

if __name__ == '__main__':
    clip, step, t_list = sys.argv[1], int(sys.argv[2]), [float(v) for v in sys.argv[3].split(',')]
    sizes = [int(s) for s in sys.argv[4].split(',')]
    pairs = [int(v) for v in sys.argv[5].split(',')]
    fr = np.load(clip)
    H, W = fr.shape[1:3]
    ctx = moderngl.create_standalone_context(backend='egl')
    memc = memc_test.Memc(ctx, (W, H), memc_test.load_shaders())
    rows = {}
    for k in pairs:
        a, b = fr[k], fr[k + step]
        for t in t_list:
            truth = fr[k + int(round(t * step))]
            res = rows.setdefault(t, {})
            res.setdefault('blend', []).append(psnr(((a.astype(np.uint16) * (1 - t) + b * t)).astype(np.uint8), truth))
            res.setdefault('fast engine', []).append(psnr(fast_engine(memc, a, b, t), truth))
            for s in sizes:
                h = int(round(H * s / W)) // 2 * 2
                img, flow, mask, ms = rife(a, b, t, s, h)
                res.setdefault(f'RIFE {s}px picture', []).append(psnr(resize(img, W, H), truth))
                res.setdefault(f'RIFE {s}px motion on full frame', []).append(psnr(apply_flow_full(a, b, flow, mask), truth))
                if t != 0.5:
                    _, f5, m5, _ = rife(a, b, 0.5, s, h)
                    res.setdefault(f'RIFE {s}px motion (one run, scaled)', []).append(psnr(apply_flow_full(a, b, f5, m5, scale_t=t), truth))
                res.setdefault(f'cpu ms {s}px', []).append(ms)
    for t, res in rows.items():
        print(f'--- phase {t} ({len(pairs)} pairs, {W}x{H})')
        for k, v in res.items():
            print(f'  {k:40s} {np.mean(v):7.2f}')
