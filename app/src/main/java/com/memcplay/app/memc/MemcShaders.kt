package com.memcplay.app.memc

/**
 * GLSL ES 3.00 shaders for MEMC (motion estimation / motion compensation).
 *
 * Pipeline for each new real frame:
 *  1. COPY_OES: the decoded frame (an external OES texture from VLC) is copied into a colour
 *     texture at the processing size (at most 1920×1080).
 *  2. LUMA_FIRST / LUMA_DOWN: a brightness pyramid at 1/2, 1/4, 1/8 and 1/16 size.
 *  3. MOTION: block matching from coarse to fine. Each grid point finds the motion vector v
 *     for which A(p − v/2) best matches B(p + v/2) (a "symmetric" search, so the vectors sit
 *     in the in-between frame and leave no holes). Coarse levels search widely; finer levels
 *     refine the best of the coarse candidates.
 *  4. MEDIAN: a vector median filter removes stray vectors.
 *  5. STATS: a tiny summary that the CPU reads to spot scene cuts.
 * For every shown in-between frame:
 *  6. INTERPOLATE: each screen pixel follows its motion vector back into A and forward into
 *     B and blends the two. Where they disagree (things appearing or disappearing), it takes
 *     the nearer real frame instead, which avoids double images.
 *
 * The test harness (scripts/memc_test.py) runs these same shaders on a PC.
 */
object MemcShaders {

    const val HEADER = "#version 300 es\nprecision highp float;\nprecision highp int;\n"

    /** Full-screen triangle strip; uQuad scales it for Fit/Fill/Stretch. */
    const val VERTEX = """
layout(location = 0) in vec2 aPos;
uniform vec2 uQuad;
out vec2 vUv;
void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos * uQuad, 0.0, 1.0);
}
"""

    const val COPY_OES = """
#extension GL_OES_EGL_image_external_essl3 : require
uniform samplerExternalOES uTex;
uniform mat4 uSt;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec2 uv = (uSt * vec4(vUv, 0.0, 1.0)).xy;
    outColor = vec4(texture(uTex, uv).rgb, 1.0);
}
"""

    /** Same as COPY_OES for an ordinary texture (used by the PC test). */
    const val COPY_2D = """
uniform sampler2D uTex;
in vec2 vUv;
out vec4 outColor;
void main() {
    outColor = vec4(texture(uTex, vUv).rgb, 1.0);
}
"""

    /** Colour → brightness at half size (one bilinear tap averages 2×2 pixels). */
    const val LUMA_FIRST = """
uniform sampler2D uTex;
uniform vec2 uSrcSize;
out vec4 outColor;
void main() {
    vec2 uv = (floor(gl_FragCoord.xy) * 2.0 + 1.0) / uSrcSize;
    vec3 c = texture(uTex, uv).rgb;
    outColor = vec4(dot(c, vec3(0.299, 0.587, 0.114)), 0.0, 0.0, 1.0);
}
"""

    /** Brightness → brightness at half size. */
    const val LUMA_DOWN = """
uniform sampler2D uTex;
uniform vec2 uSrcSize;
out vec4 outColor;
void main() {
    vec2 uv = (floor(gl_FragCoord.xy) * 2.0 + 1.0) / uSrcSize;
    outColor = vec4(texture(uTex, uv).r, 0.0, 0.0, 1.0);
}
"""

    /**
     * Block matching at one pyramid level. Output texel = one grid point:
     * xy = motion in processing-size pixels, z = match cost (mean brightness difference).
     */
    const val MOTION = """
uniform sampler2D uA;          // brightness of the earlier frame at this level
uniform sampler2D uB;          // brightness of the later frame at this level
uniform sampler2D uParent;     // coarser level's vectors (texelFetch)
uniform vec2 uLevelSize;       // level size in pixels
uniform float uScale;          // processing pixels per level pixel
uniform float uStride;         // level pixels between grid points
uniform ivec2 uParentGrid;     // coarser grid size
uniform float uParentStride;   // coarser grid spacing in level pixels (of this level)
uniform int uHasParent;
uniform int uSearch;           // search radius in level pixels
uniform float uLambda;         // cost per pixel of difference from the predicted vector
uniform float uTie;            // how much better a searched vector must be to replace the candidate
out vec4 outColor;

float cost(vec2 p, vec2 v) {
    vec2 h = v * 0.5;
    float sum = 0.0;
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            vec2 s = p + vec2(float(x) * 2.0 - 3.0, float(y) * 2.0 - 3.0);
            float a = texture(uA, (s - h) / uLevelSize).r;
            float b = texture(uB, (s + h) / uLevelSize).r;
            sum += abs(a - b);
        }
    }
    return sum * 0.0625;
}

vec2 parentAt(ivec2 c) {
    c = clamp(c, ivec2(0), uParentGrid - 1);
    return texelFetch(uParent, c, 0).xy / uScale;
}

void main() {
    vec2 g = floor(gl_FragCoord.xy);
    vec2 p = (g + 0.5) * uStride;
    vec2 best = vec2(0.0);
    vec2 pred = vec2(0.0);
    float bestCost = cost(p, vec2(0.0)) - 0.002;   // small preference for "no motion"

    if (uHasParent == 1) {
        ivec2 pc = ivec2(floor(p / uParentStride));
        vec2 cands[5];
        cands[0] = parentAt(pc);
        cands[1] = parentAt(pc + ivec2(1, 0));
        cands[2] = parentAt(pc + ivec2(-1, 0));
        cands[3] = parentAt(pc + ivec2(0, 1));
        cands[4] = parentAt(pc + ivec2(0, -1));
        pred = cands[0];
        for (int i = 0; i < 5; i++) {
            float c = cost(p, cands[i]) + uLambda * 0.25 * length(cands[i] - pred);
            if (c < bestCost) { bestCost = c; best = cands[i]; }
        }
    }

    // A new vector must beat the current one clearly; in flat areas (where everything
    // matches) the vector from the coarser level is kept instead of a random one.
    vec2 center = best;
    for (int dy = -8; dy <= 8; dy++) {
        if (dy < -uSearch || dy > uSearch) continue;
        for (int dx = -8; dx <= 8; dx++) {
            if (dx < -uSearch || dx > uSearch) continue;
            if (dx == 0 && dy == 0) continue;
            vec2 v = center + vec2(float(dx), float(dy));
            float c = cost(p, v) + uLambda * length(v - pred);
            if (c < bestCost - uTie) { bestCost = c; best = v; }
        }
    }

    // Half- and quarter-pixel polish around the best whole-pixel vector.
    vec2 fine = best;
    for (int r = 0; r < 2; r++) {
        float step = r == 0 ? 0.5 : 0.25;
        vec2 base = fine;
        for (int i = 0; i < 4; i++) {
            vec2 o = (i == 0 ? vec2(1.0, 0.0) : i == 1 ? vec2(-1.0, 0.0) : i == 2 ? vec2(0.0, 1.0) : vec2(0.0, -1.0)) * step;
            float c = cost(p, base + o) + uLambda * length(base + o - pred);
            if (c < bestCost) { bestCost = c; fine = base + o; }
        }
    }

    outColor = vec4(fine * uScale, cost(p, fine), 1.0);
}
"""

    /** 3×3 vector median: keeps the vector closest to its neighbours. */
    const val MEDIAN = """
uniform sampler2D uField;
uniform ivec2 uGrid;
out vec4 outColor;
void main() {
    ivec2 c = ivec2(floor(gl_FragCoord.xy));
    vec4 n[9];
    int k = 0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            n[k] = texelFetch(uField, clamp(c + ivec2(x, y), ivec2(0), uGrid - 1), 0);
            k++;
        }
    }
    int best = 4;
    float bestSum = 1e20;
    for (int i = 0; i < 9; i++) {
        float s = 0.0;
        for (int j = 0; j < 9; j++) s += length(n[i].xy - n[j].xy);
        if (s < bestSum) { bestSum = s; best = i; }
    }
    vec4 m = n[4];
    for (int i = 0; i < 9; i++) if (i == best) m = n[i];
    // Keep the centre's own match cost if its vector survived, else the chosen one's.
    outColor = vec4(m.xy, max(m.z, n[4].z * 0.5), 1.0);
}
"""

    /**
     * Scene-cut summary: each output texel averages the match cost (r) and the share of badly
     * matched blocks (g) over a region of the vector field.
     */
    const val STATS = """
uniform sampler2D uField;
uniform ivec2 uGrid;
uniform vec2 uOut;
out vec4 outColor;
void main() {
    vec2 cell = floor(gl_FragCoord.xy);
    float sum = 0.0;
    float bad = 0.0;
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            vec2 f = (cell + (vec2(float(x), float(y)) + 0.5) * 0.25) / uOut;
            ivec2 c = clamp(ivec2(f * vec2(uGrid)), ivec2(0), uGrid - 1);
            float z = texelFetch(uField, c, 0).z;
            sum += z;
            bad += z > 0.09 ? 1.0 : 0.0;
        }
    }
    outColor = vec4(clamp(sum * 0.0625 * 4.0, 0.0, 1.0), bad * 0.0625, 0.0, 1.0);
}
"""

    /** Builds an in-between frame at uPhase (0 = A, 1 = B). */
    const val INTERPOLATE = """
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uField;     // smoothed vectors, linear filtering
uniform vec2 uProcSize;
uniform float uPhase;
in vec2 vUv;
out vec4 outColor;

float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
    vec2 q = vUv * uProcSize;
    float t = uPhase;
    // Vectors belong to the halfway moment: find the halfway spot p that moves to q by time t
    // (as in RIFE_INTERP), so moving edges keep their own motion.
    vec2 p = q;
    for (int i = 0; i < 3; i++) p = q - texture(uField, p / uProcSize).xy * (t - 0.5);
    vec4 f = texture(uField, p / uProcSize);
    vec2 v = f.xy;
    vec3 ca = texture(uA, (p - 0.5 * v) / uProcSize).rgb;
    vec3 cb = texture(uB, (p + 0.5 * v) / uProcSize).rgb;
    vec3 mc = mix(ca, cb, t);

    // Disagreement between the two sides, and how well this area matched at all.
    float err = abs(luma(ca) - luma(cb));
    float w = smoothstep(0.05, 0.16, err) * 0.85 + smoothstep(0.06, 0.14, f.z) * 0.15;
    // Where the sides disagree, lean on the nearer real frame, fading over (a hard switch at
    // the halfway point made such areas pop).
    vec3 near = mix(ca, cb, smoothstep(0.25, 0.75, t));
    outColor = vec4(mix(mc, near, clamp(w, 0.0, 1.0)), 1.0);
}
"""

    /**
     * AI engine: an in-between frame from RIFE's motion and mask (found on a small copy of the
     * frames, for the halfway moment) applied to the full-size frames. For other moments the
     * motion is scaled and the mask reweighted toward the nearer frame (tested on clips with
     * the RIFE comparison in the README: better than running RIFE again for each moment).
     */
    const val RIFE_INTERP = """
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uFlow;      // xy: frame A offset, zw: frame B offset (RIFE pixels, halfway)
uniform sampler2D uMask;      // r: weight of frame A (halfway)
uniform vec2 uProcSize;
uniform vec2 uFlowScale;      // processing pixels per RIFE pixel
uniform float uPhase;
in vec2 vUv;
out vec4 outColor;
void main() {
    float t = clamp(uPhase, 0.001, 0.999);
    vec2 q = vUv * uProcSize;
    // RIFE's motion is pinned to where things are halfway between the frames. For other moments
    // find that halfway spot p first (p moves to q by time t), so edges of moving things use
    // their own motion instead of their neighbours' (that mismatch made edges wobble).
    vec2 p = q;
    for (int i = 0; i < 3; i++) {
        vec4 g = texture(uFlow, p / uProcSize);
        p = q - (g.zw - g.xy) * uFlowScale * (t - 0.5);
    }
    vec4 f = texture(uFlow, p / uProcSize);
    float m = texture(uMask, p / uProcSize).r;
    vec3 ca = texture(uA, (p + f.xy * uFlowScale) / uProcSize).rgb;
    vec3 cb = texture(uB, (p + f.zw * uFlowScale) / uProcSize).rgb;
    float w = m * (1.0 - t) / max(m * (1.0 - t) + (1.0 - m) * t, 1e-4);
    outColor = vec4(mix(cb, ca, w), 1.0);
}
"""

    /** Copies a frame at a smaller size for RIFE (plain bilinear scale). */
    const val DOWNSCALE = """
uniform sampler2D uTex;
in vec2 vUv;
out vec4 outColor;
void main() {
    outColor = vec4(texture(uTex, vUv).rgb, 1.0);
}
"""

    /** Shows one real frame as it is. */
    const val SHOW = """
uniform sampler2D uA;
in vec2 vUv;
out vec4 outColor;
void main() {
    outColor = vec4(texture(uA, vUv).rgb, 1.0);
}
"""
}
