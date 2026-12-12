#!/usr/bin/env python3
"""
Compiles and links every MEMC shader with a real OpenGL ES 3.0 compiler (Mesa, headless EGL),
exactly as MemcRenderer builds them, so ES-only mistakes show up before a phone does.

    python3 tools/check_shaders_es.py
"""
import ctypes
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
KT = os.path.join(HERE, "..", "app", "src", "main", "java", "com", "memcplay", "app", "memc", "MemcShaders.kt")

egl = ctypes.CDLL("libEGL.so.1")
gles = ctypes.CDLL("libGLESv2.so.2")

EGL_NONE = 0x3038
EGL_OPENGL_ES_API = 0x30A0
EGL_CONTEXT_CLIENT_VERSION = 0x3098
EGL_RENDERABLE_TYPE = 0x3040
EGL_OPENGL_ES3_BIT = 0x40
EGL_SURFACE_TYPE = 0x3033
EGL_PBUFFER_BIT = 0x1
EGL_WIDTH, EGL_HEIGHT = 0x3057, 0x3056
GL_VERTEX_SHADER, GL_FRAGMENT_SHADER = 0x8B31, 0x8B30
GL_COMPILE_STATUS, GL_LINK_STATUS = 0x8B81, 0x8B82
GL_RENDERER, GL_VERSION, GL_EXTENSIONS = 0x1F01, 0x1F02, 0x1F03

egl.eglGetDisplay.restype = ctypes.c_void_p
egl.eglCreateContext.restype = ctypes.c_void_p
egl.eglCreatePbufferSurface.restype = ctypes.c_void_p
gles.glGetString.restype = ctypes.c_char_p


def attribs(*v):
    return (ctypes.c_int * (len(v) + 1))(*v, EGL_NONE)


def setup():
    # Headless: Mesa's "surfaceless" platform.
    egl.eglGetProcAddress.restype = ctypes.c_void_p
    proto = ctypes.CFUNCTYPE(ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)
    get_platform_display = proto(egl.eglGetProcAddress(b"eglGetPlatformDisplayEXT"))
    dpy = get_platform_display(0x31DD, None, None)
    major, minor = ctypes.c_int(), ctypes.c_int()
    assert egl.eglInitialize(ctypes.c_void_p(dpy), ctypes.byref(major), ctypes.byref(minor))
    egl.eglBindAPI(EGL_OPENGL_ES_API)
    cfg = ctypes.c_void_p()
    n = ctypes.c_int()
    if not (egl.eglChooseConfig(ctypes.c_void_p(dpy), attribs(EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT),
                                ctypes.byref(cfg), 1, ctypes.byref(n)) and n.value > 0):
        cfg = ctypes.c_void_p(0)  # EGL_KHR_no_config_context
    ctx = egl.eglCreateContext(ctypes.c_void_p(dpy), cfg, ctypes.c_void_p(0), attribs(EGL_CONTEXT_CLIENT_VERSION, 3))
    assert egl.eglMakeCurrent(ctypes.c_void_p(dpy), None, None, ctypes.c_void_p(ctx))
    print("GL:", gles.glGetString(GL_VERSION).decode(), "/", gles.glGetString(GL_RENDERER).decode())
    return gles.glGetString(GL_EXTENSIONS).decode()


def source(body, header):
    # Same rule as MemcRenderer.compile: an #extension line goes right after #version.
    t = body.lstrip()
    if t.startswith("#extension"):
        first, rest = t.split("\n", 1)
        return "#version 300 es\n" + first + "\nprecision highp float;\nprecision highp int;\n" + rest
    return header + body


def compile_shader(kind, src):
    s = gles.glCreateShader(kind)
    b = src.encode()
    arr = (ctypes.c_char_p * 1)(b)
    gles.glShaderSource(s, 1, arr, None)
    gles.glCompileShader(s)
    ok = ctypes.c_int()
    gles.glGetShaderiv(s, GL_COMPILE_STATUS, ctypes.byref(ok))
    log = ctypes.create_string_buffer(8192)
    gles.glGetShaderInfoLog(s, 8192, None, log)
    return s, ok.value == 1, log.value.decode(errors="replace")


def main():
    exts = setup()
    text = open(KT).read()
    shaders = dict(re.findall(r'const val (\w+) = """(.*?)"""', text, re.S))
    header = re.search(r'const val HEADER = "(.*?)"', text).group(1).encode().decode("unicode_escape")
    vs, ok, log = compile_shader(GL_VERTEX_SHADER, source(shaders["VERTEX"], header))
    print(f"VERTEX: {'ok' if ok else 'FAILED'} {log.strip()}")
    failed = not ok
    for name, body in shaders.items():
        if name in ("VERTEX", "HEADER"):
            continue
        if name == "COPY_OES" and "GL_OES_EGL_image_external_essl3" not in exts:
            print("COPY_OES: skipped (this driver lacks GL_OES_EGL_image_external_essl3; every Android GPU has it)")
            continue
        fs, ok, log = compile_shader(GL_FRAGMENT_SHADER, source(body, header))
        status = "ok"
        if ok:
            p = gles.glCreateProgram()
            gles.glAttachShader(p, vs)
            gles.glAttachShader(p, fs)
            gles.glBindAttribLocation(p, 0, b"aPos")
            gles.glLinkProgram(p)
            lk = ctypes.c_int()
            gles.glGetProgramiv(p, GL_LINK_STATUS, ctypes.byref(lk))
            if lk.value != 1:
                buf = ctypes.create_string_buffer(8192)
                gles.glGetProgramInfoLog(p, 8192, None, buf)
                status, ok, log = "LINK FAILED", False, buf.value.decode()
        else:
            status = "FAILED"
        failed |= not ok
        print(f"{name}: {status} {log.strip()}")
    for e in ("GL_EXT_color_buffer_half_float", "GL_EXT_color_buffer_float"):
        print(f"{e}: {'yes' if e in exts else 'no'}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
