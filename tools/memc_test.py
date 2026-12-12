#!/usr/bin/env python3
"""
Runs the Android MEMC shaders (app/src/main/java/.../memc/MemcShaders.kt) on a PC with
OpenGL, to check the interpolation without a phone.

It takes a 60 fps clip, keeps every other frame (= a 30 fps video), builds the missing
middle frames with MEMC and compares them with the real ones (PSNR, higher is better),
next to a plain 50/50 blend and to repeating the previous frame.

    pip install moderngl numpy pillow
    python3 tools/memc_test.py clip60.mp4 [--frames 20] [--size 1280x720] [--out outdir]

The level settings below must match MemcRenderer.LEVELS.
"""
import argparse
import os
import re
import subprocess
import sys

import moderngl
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
SHADERS_KT = os.environ.get("MEMC_SHADERS") or os.path.join(HERE, "..", "app", "src", "main", "java", "com", "memcplay", "app", "memc", "MemcShaders.kt")

# (stride in level pixels, search radius, lambda, tie) for levels 1/2, 1/4, 1/8, 1/16 — same as MemcRenderer.
LEVELS = [(4, 2, 0.003, 0.004), (8, 2, 0.003, 0.004), (8, 2, 0.003, 0.004), (8, 7, 0.0015, 0.004)]
if os.environ.get("MEMC_LEVELS"):
    LEVELS = eval(os.environ["MEMC_LEVELS"])
MEDIAN_EACH = os.environ.get("MEMC_MEDIAN_EACH", "1") == "1"


def load_shaders():
    text = open(SHADERS_KT).read()
    found = dict(re.findall(r'const val (\w+) = """(.*?)"""', text, re.S))
    header = "#version 330\n"
    return {k: header + v for k, v in found.items()}


def read_frames(path, size, count):
    w, h = size
    cmd = ["ffmpeg", "-v", "error", "-i", path, "-vf", f"scale={w}:{h}", "-frames:v", str(count),
           "-f", "rawvideo", "-pix_fmt", "rgb24", "-"]
    raw = subprocess.run(cmd, capture_output=True, check=True).stdout
    frames = np.frombuffer(raw, np.uint8).reshape(-1, h, w, 3)
    return frames[:, ::-1].copy()  # GL is bottom-up


class Memc:
    def __init__(self, ctx, size, shaders):
        self.ctx = ctx
        self.w, self.h = size
        S = shaders
        vs = S["VERTEX"]
        prog = lambda fs: ctx.program(vertex_shader=vs, fragment_shader=fs)
        self.p_luma1 = prog(S["LUMA_FIRST"])
        self.p_lumad = prog(S["LUMA_DOWN"])
        self.p_motion = prog(S["MOTION"])
        self.p_median = prog(S["MEDIAN"])
        self.p_stats = prog(S["STATS"])
        self.p_interp = prog(S["INTERPOLATE"])
        quad = ctx.buffer(np.array([-1, -1, 1, -1, -1, 1, 1, 1], "f4"))
        self.vaos = {}
        for name in ["p_luma1", "p_lumad", "p_motion", "p_median", "p_stats", "p_interp"]:
            p = getattr(self, name)
            self.vaos[name] = ctx.vertex_array(p, [(quad, "2f", "aPos")])
            if "uQuad" in p:
                p["uQuad"].value = (1.0, 1.0)
        # Level sizes.
        self.lv = []
        lw, lh = self.w, self.h
        for _ in range(4):
            lw, lh = (lw + 1) // 2, (lh + 1) // 2
            self.lv.append((lw, lh))
        self.grids = [((self.lv[i][0] + s - 1) // s, (self.lv[i][1] + s - 1) // s) for i, (s, *_) in enumerate(LEVELS)]

    def tex(self, size, comps, dtype="f1", linear=True):
        t = self.ctx.texture(size, comps, dtype=dtype)
        f = moderngl.LINEAR if linear else moderngl.NEAREST
        t.filter = (f, f)
        t.repeat_x = t.repeat_y = False
        return t

    def run(self, name, target, **uniforms):
        p = getattr(self, name)
        unit = 0
        for k, v in uniforms.items():
            if k not in p:
                continue
            if isinstance(v, moderngl.Texture):
                v.use(unit)
                p[k].value = unit
                unit += 1
            else:
                p[k].value = v
        fbo = self.ctx.framebuffer([target])
        fbo.use()
        self.ctx.viewport = (0, 0) + target.size
        self.vaos[name].render(moderngl.TRIANGLE_STRIP)
        fbo.release()

    def pyramid(self, color):
        levels = []
        src, size = color, (self.w, self.h)
        for i, s in enumerate(self.lv):
            t = self.tex(s, 1)
            self.run("p_luma1" if i == 0 else "p_lumad", t, uTex=src, uSrcSize=size)
            levels.append(t)
            src, size = t, s
        return levels

    def motion(self, pa, pb):
        parent = None
        for i in reversed(range(4)):
            stride, search, lam, tie = LEVELS[i]
            grid = self.grids[i]
            out = self.tex(grid, 4, "f2", linear=False)
            dummy = parent or self.tex((1, 1), 4, "f2", linear=False)
            pgrid = self.grids[i + 1] if parent is not None else (1, 1)
            pstride = LEVELS[i + 1][0] * 2.0 if parent is not None else 1.0
            self.run("p_motion", out, uA=pa[i], uB=pb[i], uParent=dummy,
                     uLevelSize=self.lv[i], uScale=float(2 ** (i + 1)), uStride=float(stride),
                     uParentGrid=pgrid, uParentStride=pstride, uHasParent=1 if parent is not None else 0,
                     uSearch=search, uLambda=lam, uTie=tie)
            if MEDIAN_EACH and i > 0:
                med = self.tex(grid, 4, "f2", linear=False)
                self.run("p_median", med, uField=out, uGrid=grid)
                out.release()
                out = med
            parent = out
        smooth = self.tex(self.grids[0], 4, "f2", linear=True)
        self.run("p_median", smooth, uField=parent, uGrid=self.grids[0])
        stats = self.tex((16, 9), 4)
        self.run("p_stats", stats, uField=smooth, uGrid=self.grids[0], uOut=(16.0, 9.0))
        s = np.frombuffer(stats.read(), np.uint8).reshape(9, 16, 4)
        return smooth, s[..., 0].mean() / 255.0 / 4.0, s[..., 1].mean() / 255.0

    def interpolate(self, a, b, field, phase):
        out = self.tex((self.w, self.h), 4)
        self.run("p_interp", out, uA=a, uB=b, uField=field, uProcSize=(float(self.w), float(self.h)), uPhase=phase)
        return np.frombuffer(out.read(), np.uint8).reshape(self.h, self.w, 4)[..., :3]


def psnr(x, y):
    mse = np.mean((x.astype(np.float32) - y.astype(np.float32)) ** 2)
    return 99.0 if mse == 0 else 10 * np.log10(255.0 ** 2 / mse)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("clip")
    ap.add_argument("--frames", type=int, default=21)
    ap.add_argument("--size", default="1280x720")
    ap.add_argument("--out", default=None)
    ap.add_argument("--step", type=int, default=2, help="keep every Nth frame; test the N-1 moments between (2 = middle only)")
    args = ap.parse_args()
    size = tuple(int(v) for v in args.size.split("x"))

    ctx = moderngl.create_standalone_context(backend="egl")
    memc = Memc(ctx, size, load_shaders())
    frames = read_frames(args.clip, size, args.frames)
    if args.out:
        os.makedirs(args.out, exist_ok=True)

    rows = []
    n = args.step
    for k in range(0, len(frames) - n, n):
        a_np, b_np = frames[k], frames[k + n]
        a = memc.tex(size, 3); a.write(a_np.tobytes())
        b = memc.tex(size, 3); b.write(b_np.tobytes())
        field, mean_cost, bad = memc.motion(memc.pyramid(a), memc.pyramid(b))
        for j in range(1, n):
            truth = frames[k + j]
            mid = memc.interpolate(a, b, field, j / n)
            blend = (a_np * (1 - j / n) + b_np * (j / n)).astype(np.uint8)
            rows.append((psnr(mid, truth), psnr(blend, truth), psnr(a_np if j * 2 <= n else b_np, truth), mean_cost, bad))
        if args.out and k < 8:
            from PIL import Image
            for name, img in [("memc", mid), ("truth", truth), ("blend", blend)]:
                Image.fromarray(img[::-1]).save(os.path.join(args.out, f"{k:03d}_{name}.png"))
            vec = np.frombuffer(field.read(), np.float16).reshape(field.size[1], field.size[0], 4)
            np.save(os.path.join(args.out, f"{k:03d}_field.npy"), vec.astype(np.float32))
        for t in (a, b, field):
            t.release()

    r = np.array(rows)
    if os.environ.get("MEMC_VERBOSE"):
        for i, row in enumerate(rows):
            if row[4] > 0.03 or row[0] < row[1]:
                print(f"  pair {i:3d}: memc {row[0]:.2f} blend {row[1]:.2f} repeat {row[2]:.2f} cost {row[3]:.4f} bad {row[4]:.3f}")
    print(f"{os.path.basename(args.clip)} @ {size[0]}x{size[1]}, {len(rows)} middle frames")
    print(f"  MEMC   PSNR {r[:, 0].mean():6.2f} dB  (min {r[:, 0].min():.2f})")
    print(f"  blend  PSNR {r[:, 1].mean():6.2f} dB")
    print(f"  repeat PSNR {r[:, 2].mean():6.2f} dB")
    print(f"  scene-cut stats: mean cost {r[:, 3].mean():.4f} (max {r[:, 3].max():.4f}), bad share {r[:, 4].mean():.3f} (max {r[:, 4].max():.3f})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
