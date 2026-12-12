package com.memcplay.app.memc

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The MEMC engine.
 *
 * VLC decodes into [inputTexture] (a SurfaceTexture) instead of drawing on screen. Every real
 * frame is copied, a brightness pyramid is built, and motion vectors to the previous frame are
 * found on the GPU (see [MemcShaders]). On every screen refresh (Choreographer), the engine
 * works out which moment of the video should be on screen, a little behind the
 * decoder (90 ms, or 160 ms with the AI engine) so the next real frame is already known, and
 * draws either a real frame or a new in-between frame. With the AI engine, RIFE's motion is
 * used for every pair it finishes in time and the fast engine covers the rest. VLC's sound and subtitles are delayed by the same amount, so they stay in
 * sync.
 *
 * All GL work runs on one thread. Public methods may be called from any thread.
 */
class MemcRenderer(private val callbacks: Callbacks, context: android.content.Context) {

    private val appContext = context.applicationContext
    private val assets = appContext.assets

    interface Callbacks {
        /** The surface VLC should decode into. Called on the main thread. */
        fun onInputReady(texture: SurfaceTexture)
        /** Status for the UI. Called on the main thread. */
        fun onStatus(status: MemcStatus)
    }

    private val thread = HandlerThread("memc-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    // region Settings (written on any thread, read on the GL thread)

    @Volatile private var targetFps = 60
    @Volatile private var strength = MemcSmoothness.HIGH.strength
    @Volatile private var aspect = AspectMode.FIT
    /** Show real frames only (Picture-in-Picture, or the device is hot). */
    @Volatile private var passthrough = false
    @Volatile private var pausedForHeat = false
    /** Highest quality step allowed by heat / battery saver (0 = best). */
    @Volatile private var stepCap = 0
    @Volatile private var refreshHz = 60f
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var sar = 1f
    /** AI engine (RIFE) on; the fast engine still covers any frame RIFE hasn't finished. */
    @Volatile private var aiEngine = false

    // endregion

    // region GL state (GL thread only)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outW = 0
    private var outH = 0
    private var supported = true

    private var inputTexture: SurfaceTexture? = null
    private var oesTex = 0
    private val stMatrix = FloatArray(16)

    private var vao = 0
    private var progCopy = 0
    private var progLuma1 = 0
    private var progLumaDown = 0
    private var progMotion = 0
    private var progMedian = 0
    private var progStats = 0
    private var progInterp = 0
    private var progShow = 0
    private var progRife = 0
    private var progDownscale = 0
    private val uniformCache = HashMap<Long, Int>()

    private class Target(val tex: Int, val fbo: Int, val w: Int, val h: Int)

    private class Slot(val color: Target, val luma: Array<Target>)

    private var procW = 0
    private var procH = 0
    private val levelSize = Array(LEVELS.size) { IntArray(2) }
    private val gridSize = Array(LEVELS.size) { IntArray(2) }
    private var slots: Array<Slot> = emptyArray()
    private var fields: Array<Target> = emptyArray()
    private var rawLevels: Array<Target> = emptyArray()
    private var medLevels: Array<Target> = emptyArray()
    private var stats: Target? = null
    private var dummyField: Target? = null
    private val statsBuffer: ByteBuffer = ByteBuffer.allocateDirect(STATS_W * STATS_H * 4).order(ByteOrder.nativeOrder())
    private var qualityStep = 0
    private var startStep = 0

    // AI engine state (GL thread only, except where noted).
    private var rife: RifeEngine? = null
    private var rifeSmall: Target? = null
    private var rifeW = 0
    private var rifeH = 0
    /** When the current RIFE size finished loading (its first seconds don't count for keeping up). */
    private var rifeLoadedAt = 0L
    /** The start size was chosen from the speed test for this video's frame rate. */
    /** RIFE had to go down a size in this video: it doesn't try bigger again (no up-down swings). */
    private var rifeSteppedDown = false
    private var rifeSizeChosen = false
    private val rifeInputs = arrayOfNulls<ByteBuffer>(SLOTS)
    private val rifeInputSize = Array(SLOTS) { IntArray(2) }
    private class RifeOut(var flow: Int = 0, var mask: Int = 0, var w: Int = 0, var h: Int = 0)
    private val rifeOuts = Array(FIELD_SLOTS) { RifeOut() }
    private var rifePending: Long = -1
    private var rifeMillis = 0f
    private var rifeFrames = 0
    private var fastFrames = 0
    private var aiShare = -1
    private var aiUnavailable = false
    private var shareWindowStart = 0L

    // endregion

    // region Frame timeline (GL thread only)

    private class Frame(val seq: Long, val slot: Int, val time: Long) {
        /** Vectors to the previous frame were found and it isn't a scene cut. */
        var pairUsable = false
        var hasPyramid = false
        /** RIFE's motion for the pair ending at this frame is uploaded. */
        var rifeReady = false
        var rifeW = 0
        var rifeH = 0
        /** Engine the pair ending here was first drawn with (0 not yet, 1 RIFE, 2 Fast): kept for the whole pair. */
        var drawnWith = 0
    }

    private val frames = ArrayDeque<Frame>()
    private val clock = FrameClock()
    private var seq = 0L
    private var framesSeen = 0
    private var lastDrawKey = ""
    private var lastVsync = 0L
    private var late = 0
    private var vsyncs = 0
    private var windowStart = 0L
    private var lastStatus: MemcStatus? = null
    private var started = false
    private var startedAt = 0L

    // endregion

    // region Public API

    fun start() = handler.post {
        if (started) return@post
        started = true
        startedAt = System.nanoTime()
        if (!initGl()) {
            supported = false
            report(MemcStatus(MemcStatus.State.UNSUPPORTED))
        }
        pendingOutput?.let { (s, w, h) -> pendingOutput = null; applyOutput(s, w, h) }
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    /** The screen surface to draw on; waits until the GL thread has switched (the old one may be going away). */
    fun setOutput(surface: Surface?, width: Int, height: Int) {
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            try { applyOutput(surface, width, height) } finally { done.countDown() }
        }
        done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private var pendingOutput: Triple<Surface?, Int, Int>? = null

    private fun applyOutput(surface: Surface?, width: Int, height: Int) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) {
            pendingOutput = Triple(surface, width, height)
            return
        }
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(eglDisplay, window)
            window = EGL14.EGL_NO_SURFACE
        }
        outW = width
        outH = height
        if (surface != null && surface.isValid) {
            window = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
                ?: EGL14.EGL_NO_SURFACE
        }
        lastDrawKey = ""
    }

    fun setVideoSize(width: Int, height: Int, sarNum: Int, sarDen: Int) = handler.post {
        if (width <= 0 || height <= 0) return@post
        val newSar = if (sarNum > 0 && sarDen > 0) sarNum.toFloat() / sarDen else 1f
        val changed = width != videoW || height != videoH
        videoW = width
        videoH = height
        sar = newSar
        inputTexture?.setDefaultBufferSize(width, height)
        if (changed && supported && eglContext != EGL14.EGL_NO_CONTEXT) allocate(qualityStep.coerceAtLeast(stepCap))
        lastDrawKey = ""
    }

    /** Fast or AI engine. */
    fun setEngine(ai: Boolean) = handler.post {
        if (aiEngine == ai) return@post
        aiEngine = ai
        lastStatus = null
        lastDrawKey = ""
        aiShare = -1
        aiDelayNs = FrameClock.AI_DISPLAY_DELAY_NS
        rifeLatencyCount = 0
        if (ai) ensureRife() else frames.forEach { it.rifeReady = false }
    }

    /**
     * AI picture delay: starts at 160 ms and grows (up to 400 ms) when RIFE needs longer on this
     * device, so its results arrive before their frames are due.
     */
    @Volatile private var aiDelayNs = FrameClock.AI_DISPLAY_DELAY_NS
    private val rifeLatencies = LongArray(10)
    private var rifeLatencyCount = 0
    private var rifeFailures = 0
    private var lowerDelaySince = 0L

    private val delayNs: Long get() = if (aiEngine && !aiUnavailable) aiDelayNs else FrameClock.DISPLAY_DELAY_NS

    fun setTarget(fps: Int) { targetFps = fps; handler.post { lastDrawKey = ""; lastStatus = null } }
    fun setStrength(value: Float) { strength = value; handler.post { lastDrawKey = "" } }
    fun setAspect(mode: AspectMode) { aspect = mode; handler.post { lastDrawKey = "" } }
    fun setRefreshRate(hz: Float) { if (hz > 1f) refreshHz = hz }
    /** Whether the video is playing; "no frames" is only judged while it plays. */
    fun setPlaying(on: Boolean) = handler.post {
        if (on && !playing && framesSeen == 0) startedAt = System.nanoTime()
        playing = on
    }

    @Volatile private var playing = false

    fun setPassthrough(on: Boolean) { passthrough = on; handler.post { lastDrawKey = ""; lastStatus = null } }

    /**
     * The app went to the background or Picture-in-Picture (false), or came back (true). Away,
     * RIFE rests and nothing counts towards keeping up; back, it gets a fresh start: warm-up runs
     * (the model is reloaded), the 3 s grace, and another try if it had failed (as on iPhone).
     */
    fun setForeground(visible: Boolean) = handler.post {
        if (inBackground == !visible) return@post
        inBackground = !visible
        rifeFrames = 0; fastFrames = 0; shareWindowStart = System.nanoTime(); aiShare = -1
        if (visible && aiEngine) {
            rifeFailures = 0
            rifeLoadFailures = 0
            aiUnavailable = false
            val engine = rife
            if (engine != null) loadRife(engine.model ?: RifeModel.FAST, force = true) else ensureRife()
        }
        lastStatus = null
        lastDrawKey = ""
    }

    @Volatile private var inBackground = false
    private var rifeLoadFailures = 0

    /** Heat / power from the player: 0 normal, 1 warm or battery saver (lighter), 2 hot (pause). */
    fun setDeviceLoad(level: Int) = handler.post {
        pausedForHeat = level >= 2
        stepCap = if (level >= 1) 1 else 0
        if (supported && procW > 0 && qualityStep < stepCap) allocate(stepCap)
        lastStatus = null
        lastDrawKey = ""
    }

    /** Runs the screen loop only while VLC is drawing through MEMC. */
    fun setActive(on: Boolean) = handler.post {
        if (active == on) return@post
        active = on
        val c = Choreographer.getInstance()
        c.removeFrameCallback(frameCallback)
        if (on) {
            frames.clear()
            clock.reset()
            framesSeen = 0
            startedAt = System.nanoTime()
            lastStatus = null
            lastDrawKey = ""
            c.postFrameCallback(frameCallback)
        }
    }

    private var active = true

    fun release() {
        handler.post {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            releaseGl()
            thread.quitSafely()
        }
    }

    // endregion

    // region GL setup

    private fun initGl(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) || count[0] == 0) return false
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false
        pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) return false

        // The input surface always works (frames are at least shown as they are).
        oesTex = genTexture()
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(oesTex)
        if (videoW > 0) st.setDefaultBufferSize(videoW, videoH)
        st.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        inputTexture = st
        main.post { callbacks.onInputReady(st) }

        val buf = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0); vao = ids[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glGenBuffers(1, ids, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, buf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)

        progCopy = program(MemcShaders.COPY_OES) ?: return false
        progShow = program(MemcShaders.SHOW) ?: return false

        // Motion vectors are stored as half floats; drawing into them needs this.
        val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        if (!ext.contains("GL_EXT_color_buffer_half_float") && !ext.contains("GL_EXT_color_buffer_float")) {
            Log.w(TAG, "No half-float render targets: MEMC off")
            return false
        }
        progLuma1 = program(MemcShaders.LUMA_FIRST) ?: return false
        progLumaDown = program(MemcShaders.LUMA_DOWN) ?: return false
        progMotion = program(MemcShaders.MOTION) ?: return false
        progMedian = program(MemcShaders.MEDIAN) ?: return false
        progStats = program(MemcShaders.STATS) ?: return false
        progInterp = program(MemcShaders.INTERPOLATE) ?: return false
        progRife = program(MemcShaders.RIFE_INTERP) ?: return false
        progDownscale = program(MemcShaders.DOWNSCALE) ?: return false

        startStep = DeviceProfile.startStep(GLES30.glGetString(GLES30.GL_RENDERER) ?: "")
        qualityStep = startStep
        Log.i(TAG, "GPU ${GLES30.glGetString(GLES30.GL_RENDERER)}, start step $startStep")
        if (videoW > 0) allocate(startStep)
        return true
    }

    private fun releaseGl() {
        rife?.release()
        rife = null
        freeRifeTargets()
        freeTargets()
        inputTexture?.release()
        inputTexture = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, window)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        window = EGL14.EGL_NO_SURFACE
    }

    /** (Re)creates every texture for quality [step]; the timeline starts again. */
    private fun allocate(step: Int) {
        freeTargets()
        qualityStep = step.coerceIn(0, DeviceProfile.AREAS.size - 1)
        val (w, h) = DeviceProfile.processingSize(videoW, videoH, DeviceProfile.AREAS[qualityStep])
        procW = w
        procH = h
        val color = { Target2(w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, true) }
        var lw = w
        var lh = h
        for (i in LEVELS.indices) {
            lw = (lw + 1) / 2; lh = (lh + 1) / 2
            levelSize[i][0] = lw; levelSize[i][1] = lh
            val stride = LEVELS[i].stride
            gridSize[i][0] = (lw + stride - 1) / stride
            gridSize[i][1] = (lh + stride - 1) / stride
        }
        slots = Array(SLOTS) {
            Slot(color(), Array(LEVELS.size) { i ->
                Target2(levelSize[i][0], levelSize[i][1], GLES30.GL_R8, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, true)
            })
        }
        val half = { gw: Int, gh: Int, linear: Boolean ->
            Target2(gw, gh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, linear)
        }
        fields = Array(FIELD_SLOTS) { half(gridSize[0][0], gridSize[0][1], true) }
        rawLevels = Array(LEVELS.size) { i -> half(gridSize[i][0], gridSize[i][1], false) }
        medLevels = Array(LEVELS.size) { i -> half(gridSize[i][0], gridSize[i][1], false) }
        stats = Target2(STATS_W, STATS_H, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, false)
        dummyField = half(1, 1, false)
        frames.clear()
        lastDrawKey = ""
        late = 0; vsyncs = 0; windowStart = 0L
        Log.i(TAG, "Processing at ${w}x$h (step $qualityStep)")
    }

    @Suppress("FunctionName")
    private fun Target2(w: Int, h: Int, internal: Int, format: Int, type: Int, linear: Boolean): Target {
        val tex = genTexture()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, null)
        val filter = if (linear) GLES30.GL_LINEAR else GLES30.GL_NEAREST
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val ids = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ids[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) Log.w(TAG, "Framebuffer incomplete: $status (${w}x$h)")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return Target(tex, ids[0], w, h)
    }

    private fun freeTargets() {
        val all = mutableListOf<Target>()
        slots.forEach { all += it.color; all += it.luma }
        all += fields; all += rawLevels; all += medLevels
        stats?.let { all += it }
        dummyField?.let { all += it }
        for (t in all) {
            GLES30.glDeleteTextures(1, intArrayOf(t.tex), 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(t.fbo), 0)
        }
        slots = emptyArray(); fields = emptyArray(); rawLevels = emptyArray(); medLevels = emptyArray()
        stats = null; dummyField = null
        procW = 0; procH = 0
    }

    private fun genTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        return ids[0]
    }

    private fun compile(type: Int, body: String): Int {
        // An #extension line has to come right after #version.
        val trimmed = body.trimStart()
        val source = if (trimmed.startsWith("#extension")) {
            "#version 300 es\n" + trimmed.substringBefore('\n') + "\nprecision highp float;\nprecision highp int;\n" +
                trimmed.substringAfter('\n')
        } else MemcShaders.HEADER + body
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, source)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(TAG, "Shader error: ${GLES30.glGetShaderInfoLog(s)}")
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun program(fragment: String): Int? {
        val vs = compile(GLES30.GL_VERTEX_SHADER, MemcShaders.VERTEX)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragment)
        if (vs == 0 || fs == 0) return null
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glBindAttribLocation(p, 0, "aPos")
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (ok[0] == 0) {
            Log.e(TAG, "Link error: ${GLES30.glGetProgramInfoLog(p)}")
            return null
        }
        return p
    }

    private fun u(program: Int, name: String): Int {
        val key = (program.toLong() shl 32) xor name.hashCode().toLong()
        return uniformCache.getOrPut(key) { GLES30.glGetUniformLocation(program, name) }
    }

    private fun bindTex(program: Int, name: String, unit: Int, tex: Int, target: Int = GLES30.GL_TEXTURE_2D) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(target, tex)
        GLES30.glUniform1i(u(program, name), unit)
    }

    private fun drawInto(target: Target?, program: Int, quadX: Float = 1f, quadY: Float = 1f) {
        if (target != null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
            GLES30.glViewport(0, 0, target.w, target.h)
        }
        GLES30.glUniform2f(u(program, "uQuad"), quadX, quadY)
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    // endregion

    // region New real frames

    private fun interpolationWanted(): Boolean =
        supported && procW > 0 && targetFps > 0 && !passthrough && !pausedForHeat &&
            sourceFps() < targetFps * 0.95

    private fun sourceFps(): Double = clock.sourceFps

    private fun onFrameAvailable() {
        val st = inputTexture ?: return
        if (eglContext == EGL14.EGL_NO_CONTEXT) return
        if (!EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) return
        try {
            st.updateTexImage()
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed", e)
            return
        }
        st.getTransformMatrix(stMatrix)
        // MediaCodec gives each frame the moment it should be shown (same clock as
        // System.nanoTime); use it when it looks like that, else the arrival time.
        val now = System.nanoTime()
        val stamp = st.timestamp
        val raw = if (stamp > 0 && kotlin.math.abs(stamp - now) < 400_000_000L) stamp else now
        framesSeen++

        if (procW == 0) {
            // Size not reported yet: assume 16:9 until VLC tells us.
            if (videoW == 0) { videoW = 1280; videoH = 720 }
            allocate(max(startStep, stepCap))
        }

        val (time, continuous) = clock.arrive(raw)

        val slotIndex = (seq % SLOTS).toInt()
        val slot = slots[slotIndex]
        // 1. Copy the decoded frame.
        GLES30.glUseProgram(progCopy)
        bindTex(progCopy, "uTex", 0, oesTex, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        GLES30.glUniformMatrix4fv(u(progCopy, "uSt"), 1, false, stMatrix, 0)
        drawInto(slot.color, progCopy)

        val frame = Frame(seq, slotIndex, time)
        val prev = frames.lastOrNull()
        if (interpolationWanted()) {
            buildPyramid(slot)
            frame.hasPyramid = true
            if (prev != null && prev.hasPyramid && continuous) {
                frame.pairUsable = findMotion(slots[prev.slot], slot, fields[(seq % FIELD_SLOTS).toInt()])
            }
            if (aiActive()) {
                copyForRife(slot, slotIndex)
                if (frame.pairUsable) rifePending = frame.seq
            }
        }
        frames.addLast(frame)
        while (frames.size > KEEP_FRAMES) frames.removeFirst()
        seq++
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        submitRife()
    }

    // region AI engine (RIFE)

    private fun aiActive() = aiEngine && rife?.ready == true && !aiUnavailable && !inBackground

    private fun ensureRife() {
        if (rife != null) return
        val engine = RifeEngine(assets)
        rife = engine
        aiUnavailable = false
        rifeSizeChosen = false; rifeSteppedDown = false
        loadRife(RifeModel.FAST)
    }

    /** Loads a RIFE size (with warm-up); the fast engine covers every frame meanwhile. */
    private fun loadRife(m: RifeModel, force: Boolean = false) {
        val engine = rife ?: return
        if (!force && engine.model == m && !engine.failed) return   // already loaded, or loading
        rifePending = -1
        engine.load(m, m.runOnGpu(appContext)) { ok ->
            handler.post {
                if (!ok) {
                    // Often just a busy moment (e.g. right after Picture-in-Picture): try again in
                    // 2 s, up to 3 times, before settling on the fast engine (as on iPhone).
                    rifeLoadFailures++
                    if (rifeLoadFailures >= 3) {
                        aiUnavailable = true
                        Log.w(TAG, "RIFE couldn't load ($rifeLoadFailures tries): using the fast engine")
                    } else if (!inBackground) {
                        handler.postDelayed({
                            if (aiEngine && !inBackground && rife?.ready != true) loadRife(m, force = true)
                        }, 2000)
                    }
                } else {
                    rifeLoadFailures = 0
                    Log.i(TAG, "RIFE ${m.label} on ${engine.device} (${if (engine.onGpu) "GPU" else "CPU"})")
                }
                rifeLoadedAt = System.nanoTime()
                rifeFrames = 0; fastFrames = 0; shareWindowStart = System.nanoTime()
                lastStatus = null
                lastDrawKey = ""
            }
        }
    }

    /** RIFE's working size: the loaded model's (frames are stretched to it). */
    private fun rifeSize(): Pair<Int, Int> {
        val m = rife?.model ?: RifeModel.FAST
        return m.width to m.height
    }

    /**
     * Keep-up rules (like the iPhone app): once the frame rate is known, start at the largest
     * size the speed test says fits; after a 3 s grace period, if more than 1 in 3 new frames
     * had to come from the fast engine, use the faster size.
     */
    private fun checkRifeKeepUp(share: Int) {
        val engine = rife ?: return
        if (!engine.ready || aiUnavailable) return
        if (!rifeSizeChosen && framesSeen >= 12) {
            rifeSizeChosen = true
            val wanted = RifeModel.startFor(appContext, sourceFps())
            if (wanted != engine.model) {
                Log.i(TAG, "Speed test: ${wanted.label} fits ${sourceFps().roundToInt()} fps")
                loadRife(wanted)
                return
            }
        }
        if (inBackground || System.nanoTime() - rifeLoadedAt < 3_000_000_000L) return
        // A size picked in Settings stays (the fast engine fills what RIFE misses); Auto steps down.
        val current = engine.model ?: return
        if (RifeModel.chosen(appContext) != null) return
        if (share in 0 until 67 && current.ordinal > 0) {
            val smaller = RifeModel.entries[current.ordinal - 1]
            Log.i(TAG, "RIFE ${current.label} behind (AI $share%): using ${smaller.label}")
            rifeSteppedDown = true
            loadRife(smaller)
        } else if (!rifeSteppedDown && share >= 95 && current.ordinal < RifeModel.entries.size - 1 &&
            System.nanoTime() - rifeLoadedAt > 10_000_000_000L
        ) {
            // Well ahead for 10 s: try the next size up if it should still fit (as RIFE 4.6 did in 1.2).
            val bigger = RifeModel.entries[current.ordinal + 1]
            val budget = 0.85f * 1000f / sourceFps().toFloat().coerceAtLeast(1f)
            val area = bigger.width.toFloat() * bigger.height / (current.width.toFloat() * current.height)
            val expected = bigger.savedMillis(appContext) ?: (rifeMillis * area)
            if (rifeMillis > 0f && expected <= budget && bigger.width <= procW) {
                Log.i(TAG, "RIFE ${current.label} ahead (${rifeMillis.toInt()} ms): trying ${bigger.label}")
                loadRife(bigger)
            }
        }
    }

    /** Small RGBA copy of a frame for RIFE, read back to memory. */
    private fun copyForRife(slot: Slot, slotIndex: Int) {
        val (w, h) = rifeSize()
        var small = rifeSmall
        if (small == null || small.w != w || small.h != h) {
            small?.let { GLES30.glDeleteTextures(1, intArrayOf(it.tex), 0); GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0) }
            small = Target2(w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, true)
            rifeSmall = small
        }
        GLES30.glUseProgram(progDownscale)
        bindTex(progDownscale, "uTex", 0, slot.color.tex)
        drawInto(small, progDownscale)
        var buf = rifeInputs[slotIndex]
        if (buf == null || buf.capacity() < w * h * 4) {
            buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            rifeInputs[slotIndex] = buf
        }
        buf!!.position(0)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        buf.position(0)
        rifeInputSize[slotIndex][0] = w
        rifeInputSize[slotIndex][1] = h
    }

    /** Starts RIFE on the newest pair waiting, if it is free (older waiting pairs are left to the fast engine). */
    private fun submitRife() {
        val engine = rife ?: return
        if (rifePending < 0 || !engine.idle) return
        val b = frames.firstOrNull { it.seq == rifePending }
        val idx = frames.indexOf(b)
        val a = if (idx > 0) frames[idx - 1] else null
        rifePending = -1
        if (a == null || b == null) return
        val ia = rifeInputs[a.slot] ?: return
        val ib = rifeInputs[b.slot] ?: return
        val (wa, ha) = rifeInputSize[a.slot].let { it[0] to it[1] }
        if (rifeInputSize[b.slot][0] != wa || rifeInputSize[b.slot][1] != ha) return
        val shownFrom = b.time
        engine.submit(b.seq, ia.duplicate(), ib.duplicate(), wa, ha) { result ->
            // Latency counts from the frame's arrival, even if RIFE is so slow it's already gone.
            if (result != null) handler.post { noteRifeLatency(System.nanoTime() - shownFrom) }
            handler.post { onRifeResult(result) }
        }
    }

    private fun onRifeResult(result: RifeEngine.Result?) {
        val engine = rife ?: return
        if (result == null) {
            // Errors on every run: this device's driver can't run the model. Use the fast engine.
            if (++rifeFailures >= 3) {
                aiUnavailable = true
                lastStatus = null
                Log.w(TAG, "RIFE failed $rifeFailures times: using the fast engine")
                return
            }
            submitRife()
            return
        }
        rifeFailures = 0
        rifeMillis = result.millis
        val frame = frames.firstOrNull { it.seq == result.seq }
        if (frame != null && eglContext != EGL14.EGL_NO_CONTEXT &&
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) {
            val out = rifeOuts[(result.seq % FIELD_SLOTS).toInt()]
            if (out.w != result.width || out.h != result.height || out.flow == 0) {
                if (out.flow != 0) GLES30.glDeleteTextures(2, intArrayOf(out.flow, out.mask), 0)
                out.flow = floatTexture(result.width, result.height, GLES30.GL_RGBA16F, GLES30.GL_RGBA)
                out.mask = floatTexture(result.width, result.height, GLES30.GL_R16F, GLES30.GL_RED)
                out.w = result.width
                out.h = result.height
            }
            val data = result.data
            data.position(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, out.flow)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, result.width, result.height, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
            data.position(result.width * result.height * 4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, out.mask)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, result.width, result.height, GLES30.GL_RED, GLES30.GL_FLOAT, data.slice())
            frame.rifeReady = true
            frame.rifeW = result.width
            frame.rifeH = result.height
            lastDrawKey = ""
        }
        engine.recycle(result.data)
        submitRife()
    }

    /**
     * A pair (a, b) is on screen from a.time + delay to b.time + delay, and RIFE's result for it
     * exists from b.time + latency. To be used for the whole pair: delay ≥ latency + one frame.
     * Grows straight away, shrinks only after 5 s of room; limited by the frames kept.
     */
    private fun noteRifeLatency(latency: Long) {
        rifeLatencies[rifeLatencyCount % rifeLatencies.size] = latency
        rifeLatencyCount++
        val n = min(rifeLatencyCount, rifeLatencies.size)
        if (n < 4) return
        val p80 = rifeLatencies.copyOf(n).sortedArray()[(n * 8) / 10]
        val step = 40_000_000L
        val maxDelay = min(MAX_AI_DELAY_NS, (KEEP_FRAMES - 2) * clock.periodNs)
        val wanted = ((p80 + clock.periodNs + 20_000_000L + step - 1) / step * step)
            .coerceIn(FrameClock.AI_DISPLAY_DELAY_NS, max(FrameClock.AI_DISPLAY_DELAY_NS, maxDelay))
        val now = System.nanoTime()
        if (wanted > aiDelayNs) {
            Log.i(TAG, "RIFE latency ${p80 / 1_000_000} ms: picture delay ${aiDelayNs / 1_000_000} → ${wanted / 1_000_000} ms")
            aiDelayNs = wanted
            lowerDelaySince = 0L
            lastStatus = null
        } else if (wanted < aiDelayNs - step) {
            if (lowerDelaySince == 0L) lowerDelaySince = now
            if (now - lowerDelaySince > 5_000_000_000L) {
                aiDelayNs -= step
                lowerDelaySince = 0L
                lastStatus = null
            }
        } else lowerDelaySince = 0L
    }

    private fun floatTexture(w: Int, h: Int, internal: Int, format: Int): Int {
        val tex = genTexture()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internal, w, h, 0, format, GLES30.GL_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return tex
    }

    private fun freeRifeTargets() {
        rifeSmall?.let { GLES30.glDeleteTextures(1, intArrayOf(it.tex), 0); GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0) }
        rifeSmall = null
        for (o in rifeOuts) {
            if (o.flow != 0) GLES30.glDeleteTextures(2, intArrayOf(o.flow, o.mask), 0)
            o.flow = 0; o.mask = 0; o.w = 0; o.h = 0
        }
    }

    // endregion

    private fun buildPyramid(slot: Slot) {
        var src = slot.color
        for (i in LEVELS.indices) {
            val prog = if (i == 0) progLuma1 else progLumaDown
            GLES30.glUseProgram(prog)
            bindTex(prog, "uTex", 0, src.tex)
            GLES30.glUniform2f(u(prog, "uSrcSize"), src.w.toFloat(), src.h.toFloat())
            drawInto(slot.luma[i], prog)
            src = slot.luma[i]
        }
    }

    /** Coarse-to-fine block matching between two frames; false for a scene cut. */
    private fun findMotion(a: Slot, b: Slot, out: Target): Boolean {
        var parent: Target? = null
        for (i in LEVELS.indices.reversed()) {
            val level = LEVELS[i]
            GLES30.glUseProgram(progMotion)
            bindTex(progMotion, "uA", 0, a.luma[i].tex)
            bindTex(progMotion, "uB", 1, b.luma[i].tex)
            bindTex(progMotion, "uParent", 2, (parent ?: dummyField!!).tex)
            GLES30.glUniform2f(u(progMotion, "uLevelSize"), levelSize[i][0].toFloat(), levelSize[i][1].toFloat())
            GLES30.glUniform1f(u(progMotion, "uScale"), (1 shl (i + 1)).toFloat())
            GLES30.glUniform1f(u(progMotion, "uStride"), level.stride.toFloat())
            if (parent != null) {
                GLES30.glUniform2i(u(progMotion, "uParentGrid"), gridSize[i + 1][0], gridSize[i + 1][1])
                GLES30.glUniform1f(u(progMotion, "uParentStride"), LEVELS[i + 1].stride * 2f)
            } else {
                GLES30.glUniform2i(u(progMotion, "uParentGrid"), 1, 1)
                GLES30.glUniform1f(u(progMotion, "uParentStride"), 1f)
            }
            GLES30.glUniform1i(u(progMotion, "uHasParent"), if (parent != null) 1 else 0)
            GLES30.glUniform1i(u(progMotion, "uSearch"), level.search)
            GLES30.glUniform1f(u(progMotion, "uLambda"), level.lambda)
            GLES30.glUniform1f(u(progMotion, "uTie"), level.tie)
            drawInto(rawLevels[i], progMotion)

            // Vector median; the finest level's result goes into the kept field.
            val dest = if (i == 0) out else medLevels[i]
            GLES30.glUseProgram(progMedian)
            bindTex(progMedian, "uField", 0, rawLevels[i].tex)
            GLES30.glUniform2i(u(progMedian, "uGrid"), gridSize[i][0], gridSize[i][1])
            drawInto(dest, progMedian)
            parent = dest
        }

        // Scene-cut check from a tiny summary.
        val s = stats!!
        GLES30.glUseProgram(progStats)
        bindTex(progStats, "uField", 0, out.tex)
        GLES30.glUniform2i(u(progStats, "uGrid"), gridSize[0][0], gridSize[0][1])
        GLES30.glUniform2f(u(progStats, "uOut"), STATS_W.toFloat(), STATS_H.toFloat())
        drawInto(s, progStats)
        statsBuffer.position(0)
        GLES30.glReadPixels(0, 0, STATS_W, STATS_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, statsBuffer)
        var cost = 0.0
        var bad = 0.0
        for (i in 0 until STATS_W * STATS_H) {
            cost += (statsBuffer.get(i * 4).toInt() and 0xFF)
            bad += (statsBuffer.get(i * 4 + 1).toInt() and 0xFF)
        }
        val n = STATS_W * STATS_H * 255.0
        cost = cost / n / 4.0
        bad /= n
        return !(bad > CUT_BAD_SHARE || cost > CUT_MEAN_COST)
    }

    // endregion

    // region Showing frames

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            Choreographer.getInstance().postFrameCallback(this)
            try {
                onVsync(frameTimeNanos)
            } catch (e: Exception) {
                Log.w(TAG, "Frame failed", e)
            }
        }
    }

    private fun onVsync(vsync: Long) {
        trackPerformance(vsync)
        updateStatus()
        if (window == EGL14.EGL_NO_SURFACE || frames.isEmpty() || procW == 0) return
        val wanted = interpolationWanted()
        val entries = frames.map { FrameClock.Entry(it.seq, it.time) }
        val pick = clock.pick(entries, vsync - delayNs, targetFps, refreshHz, strength) { id ->
            wanted && frames.firstOrNull { it.seq == id }?.pairUsable == true
        } ?: return
        val a = frames.first { it.seq == pick.a }
        val b = if (pick.b >= 0) frames.first { it.seq == pick.b } else null
        val phase = pick.phase
        val interpolate = b != null
        val key = if (interpolate) "${a.seq}-${b!!.seq}-${(phase * 1000).roundToInt()}-$outW-$aspect-${b.rifeReady && b.drawnWith != 2}"
            else "${a.seq}-$outW-$aspect"
        if (key == lastDrawKey) return
        if (!EGL14.eglMakeCurrent(eglDisplay, window, window, eglContext)) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val (qx, qy) = quadScale()
        val rifeOut = if (b != null && b.rifeReady && aiActive()) rifeOuts[(b.seq % FIELD_SLOTS).toInt()] else null
        // One engine per pair of real frames: switching from Fast to RIFE halfway through a pair
        // (when RIFE's result arrives late) makes the picture jump back and forth, a wobble.
        val useRife = b != null && rifeOut != null && rifeOut.w == b.rifeW && rifeOut.h == b.rifeH && b.drawnWith != 2
        if (b != null && b.drawnWith == 0) b.drawnWith = if (useRife) 1 else 2
        if (b != null && rifeOut != null && useRife) {
            GLES30.glUseProgram(progRife)
            bindTex(progRife, "uA", 0, slots[a.slot].color.tex)
            bindTex(progRife, "uB", 1, slots[b.slot].color.tex)
            bindTex(progRife, "uFlow", 2, rifeOut.flow)
            bindTex(progRife, "uMask", 3, rifeOut.mask)
            GLES30.glUniform2f(u(progRife, "uProcSize"), procW.toFloat(), procH.toFloat())
            GLES30.glUniform2f(u(progRife, "uFlowScale"), procW.toFloat() / rifeOut.w, procH.toFloat() / rifeOut.h)
            GLES30.glUniform1f(u(progRife, "uPhase"), phase)
            drawInto(null, progRife, qx, qy)
            rifeFrames++
        } else if (b != null) {
            if (aiActive()) fastFrames++
            GLES30.glUseProgram(progInterp)
            bindTex(progInterp, "uA", 0, slots[a.slot].color.tex)
            bindTex(progInterp, "uB", 1, slots[b.slot].color.tex)
            bindTex(progInterp, "uField", 2, fields[(b.seq % FIELD_SLOTS).toInt()].tex)
            GLES30.glUniform2f(u(progInterp, "uProcSize"), procW.toFloat(), procH.toFloat())
            GLES30.glUniform1f(u(progInterp, "uPhase"), phase)
            drawInto(null, progInterp, qx, qy)
        } else {
            GLES30.glUseProgram(progShow)
            bindTex(progShow, "uA", 0, slots[a.slot].color.tex)
            drawInto(null, progShow, qx, qy)
        }
        EGL14.eglSwapBuffers(eglDisplay, window)
        lastDrawKey = key
    }

    /** Size of the picture on screen for Fit / Fill / Stretch, as a fraction of the view. */
    private fun quadScale(): Pair<Float, Float> {
        if (aspect == AspectMode.STRETCH || outW == 0 || outH == 0 || videoW == 0) return 1f to 1f
        val video = videoW * sar / videoH
        val view = outW.toFloat() / outH
        val wider = video > view
        return when (aspect) {
            AspectMode.FIT -> if (wider) 1f to view / video else video / view to 1f
            else -> if (wider) video / view to 1f else 1f to view / video
        }
    }

    /** Lowers the quality step when the device misses screen refreshes while interpolating. */
    private fun trackPerformance(vsync: Long) {
        val period = (1e9 / refreshHz).toLong()
        if (lastVsync != 0L && interpolationWanted()) {
            vsyncs++
            if (vsync - lastVsync > period * 3 / 2) late++
        }
        lastVsync = vsync
        if (windowStart == 0L) windowStart = vsync
        if (vsync - windowStart > 2_000_000_000L) {
            if (vsyncs > 30 && late * 5 > vsyncs && qualityStep < DeviceProfile.AREAS.size - 1) {
                Log.i(TAG, "Missed $late of $vsyncs refreshes: lowering quality")
                allocate(qualityStep + 1)
            }
            late = 0; vsyncs = 0; windowStart = vsync
        }
    }

    private fun updateStatus() {
        // Share of in-between frames made by RIFE over the last 2 seconds, in steps of 5%.
        val now = System.nanoTime()
        if (shareWindowStart == 0L) shareWindowStart = now
        if (now - shareWindowStart > 2_000_000_000L) {
            val total = rifeFrames + fastFrames
            if (total > 0) aiShare = (rifeFrames * 100f / total / 5).roundToInt() * 5
            rifeFrames = 0; fastFrames = 0; shareWindowStart = now
            if (aiEngine) checkRifeKeepUp(if (total > 0) aiShare else -1)
        }
        val status = when {
            !supported -> MemcStatus(MemcStatus.State.UNSUPPORTED)
            pausedForHeat -> MemcStatus(MemcStatus.State.PAUSED_HEAT)
            framesSeen == 0 && playing && System.nanoTime() - startedAt > 4_000_000_000L -> MemcStatus(MemcStatus.State.NO_FRAMES)
            framesSeen < 8 -> MemcStatus(MemcStatus.State.STARTING)
            sourceFps() >= targetFps * 0.95 -> MemcStatus(MemcStatus.State.ALREADY_SMOOTH, roundFps(sourceFps()))
            else -> {
                val (rw, rh) = if (aiActive()) rifeSize() else (0 to 0)
                MemcStatus(MemcStatus.State.RUNNING, roundFps(sourceFps()), min(targetFps, refreshHz.roundToInt()), procW, procH,
                    aiShare = if (aiActive()) aiShare.coerceAtLeast(0) else -1, aiWidth = rw, aiHeight = rh,
                    aiMillis = if (aiActive()) (rifeMillis / 10).roundToInt() * 10 else 0,
                    aiUnavailable = aiEngine && aiUnavailable, delayMs = (delayNs / 1_000_000).toInt())
            }
        }
        if (status != lastStatus) {
            lastStatus = status
            main.post { callbacks.onStatus(status) }
        }
    }

    /** Rounds the measured rate to a common one (23.976, 25, 29.97…) so the status doesn't flicker. */
    private fun roundFps(fps: Double): Double {
        val common = doubleArrayOf(23.976, 24.0, 25.0, 29.97, 30.0, 48.0, 50.0, 59.94, 60.0)
        val near = common.minByOrNull { kotlin.math.abs(it - fps) }!!
        return if (kotlin.math.abs(near - fps) < 1.2) near else Math.round(fps).toDouble()
    }

    private fun report(status: MemcStatus) {
        lastStatus = status
        main.post { callbacks.onStatus(status) }
    }

    // endregion

    /** Settings for one pyramid level; must match tools/memc_test.py. */
    data class Level(val stride: Int, val search: Int, val lambda: Float, val tie: Float)

    companion object {
        private const val TAG = "MEMC"

        /** How far the picture runs behind the decoder (sound and subtitles are delayed to match). */
        fun delayFor(ai: Boolean) = FrameClock.delayFor(ai)

        /** Levels at 1/2, 1/4, 1/8 and 1/16 of the processing size. */
        val LEVELS = listOf(
            Level(4, 2, 0.003f, 0.004f),
            Level(8, 2, 0.003f, 0.004f),
            Level(8, 2, 0.003f, 0.004f),
            Level(8, 7, 0.0015f, 0.004f),
        )

        private const val KEEP_FRAMES = FrameClock.KEEP_FRAMES
        private const val SLOTS = KEEP_FRAMES + 2
        private const val FIELD_SLOTS = KEEP_FRAMES + 2
        /** Widths RIFE can work at (height follows the video's shape). */
        private const val MAX_AI_DELAY_NS = 400_000_000L
        private const val STATS_W = 16
        private const val STATS_H = 9

        /** Scene-cut limits, measured on test clips (cuts: > 0.2 / > 0.06; normal: < 0.03 / < 0.01). */
        private const val CUT_BAD_SHARE = 0.12
        private const val CUT_MEAN_COST = 0.035
    }
}
