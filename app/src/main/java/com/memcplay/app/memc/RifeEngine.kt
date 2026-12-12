package com.memcplay.app.memc

import android.content.Context
import android.content.res.AssetManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * Working sizes for RIFE v4.6 (one model, any size; frames are stretched to the size and the
 * motion is scaled back to the full picture). [fileName] is only an id for saved results.
 */
enum class RifeModel(val fileName: String, val width: Int, val height: Int, val label: String, val kind: String) {
    LIGHT("rife46_320x160", 320, 160, "320×160", "lightest"),
    FAST("rife46_448x224", 448, 224, "448×224", "fast"),
    BEST("rife46_640x320", 640, 320, "640×320", "sharp"),
    HD("rife46_896x512", 896, 512, "896×512", "HD");

    /** Speed-test result for this size on this device (ms per frame pair, faster of GPU and CPU), or null. */
    fun savedMillis(context: Context): Float? =
        listOfNotNull(savedMillis(context, true), savedMillis(context, false)).minOrNull()

    /** Speed-test result on the GPU ([gpu] true) or on the CPU's fast cores. */
    fun savedMillis(context: Context, gpu: Boolean): Float? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val k = key(gpu)
        return if (prefs.contains(k)) prefs.getFloat(k, 0f) else null
    }

    fun saveMillis(context: Context, gpu: Boolean, ms: Float?) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (ms == null) edit.remove(key(gpu)) else edit.putFloat(key(gpu), ms)
        edit.apply()
    }

    /** Where to run this size: the CPU only when the speed test found it faster than the GPU. */
    fun runOnGpu(context: Context): Boolean {
        val cpu = savedMillis(context, false) ?: return true
        val gpu = savedMillis(context, true) ?: return false
        return gpu <= cpu
    }

    private fun key(gpu: Boolean) = if (gpu) "rifeMs.$fileName" else "rifeMsCpu.$fileName"

    companion object {
        const val PREFS = "memc"
        const val VERSION = "4.6"

        /**
         * The size to start a video with: the largest whose speed-test time fits 85% of the
         * gap between the video's frames (RIFE runs once per pair of real frames, whatever the
         * target rate). Untested or nothing fits: the fast size.
         */
        fun startFor(context: Context, sourceFps: Double): RifeModel {
            chosen(context)?.let { return it }
            val budget = 0.85 * 1000.0 / sourceFps.coerceAtLeast(1.0)
            return entries.reversed().firstOrNull { m -> m.savedMillis(context)?.let { it <= budget } == true }
                ?: if (FAST.savedMillis(context) != null) LIGHT else FAST
        }

        /** The size picked in Settings, or null for Auto. */
        fun chosen(context: Context): RifeModel? {
            val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(SIZE_KEY, null)
            return entries.firstOrNull { it.fileName == name }
        }

        fun choose(context: Context, model: RifeModel?) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(SIZE_KEY, model?.fileName).apply()
        }

        private const val SIZE_KEY = "rifeSize"

        /** Colour band for a speed-test time (same idea as the iPhone app's test). */
        fun band(ms: Float): Band = when {
            ms <= 28f -> Band.GREEN     // keeps up with film (24 fps) and 30 fps videos
            ms <= 35f -> Band.ORANGE    // keeps up with film (24 fps)
            else -> Band.RED            // part of the frames; the fast engine fills in
        }
    }

    enum class Band { GREEN, ORANGE, RED }
}

/**
 * RIFE through ncnn on the GPU (Vulkan), on its own thread.
 *
 * The renderer hands it two copies of neighbouring frames at the model's size; it returns
 * RIFE's motion and blend mask for the moment halfway between them. One run per pair of real
 * frames serves every in-between frame of that pair (the motion is scaled for other moments),
 * so 120/144 fps costs no more AI work than 60.
 */
class RifeEngine(private val assets: AssetManager) {

    /** A finished job: [data] holds w*h*4 interleaved flow values, then w*h mask values. */
    class Result(val seq: Long, val width: Int, val height: Int, val data: FloatBuffer, val millis: Float)

    private val thread = HandlerThread("memc-rife", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile var ready = false; private set
    @Volatile var failed = false; private set
    @Volatile var device: String = ""; private set
    /** The size loaded (or being loaded). */
    @Volatile var model: RifeModel? = null; private set
    @Volatile private var busy = false
    /** Native model handle; touched only on the RIFE thread. */
    private var handle = 0L
    private var inA: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var inB: ByteBuffer = ByteBuffer.allocateDirect(0)
    private val outputs = ArrayDeque<FloatBuffer>()

    /** True when the loaded size runs on the GPU. */
    @Volatile var onGpu = true; private set

    /** Loads [m] (with warm-up runs) on the GPU or the CPU. [onReady] runs on the RIFE thread. */
    fun load(m: RifeModel, gpu: Boolean = true, onReady: (Boolean) -> Unit) {
        busy = true
        ready = false
        model = m
        handler.post {
            val name = runCatching {
                loadLibrary()
                if (handle != 0L) { nativeRelease(handle); handle = 0L }
                handle = nativeInit(assets, m.width, m.height, gpu)
                if (handle != 0L) nativeDevice(handle) else null
            }.onFailure { Log.w(TAG, "RIFE unavailable", it) }.getOrNull()
            onGpu = name != null && runCatching { nativeUsesGpu(handle) }.getOrDefault(false)
            ready = name != null
            failed = name == null
            device = name ?: ""
            busy = false
            onReady(ready)
        }
    }

    /** True when a new job would start straight away. */
    val idle: Boolean get() = ready && !busy

    /**
     * Runs RIFE on two RGBA frames at the loaded size. [done] is called on the RIFE thread; null
     * means it failed. Returns false (and does nothing) when busy or the size doesn't match.
     */
    fun submit(seq: Long, a: ByteBuffer, b: ByteBuffer, w: Int, h: Int, done: (Result?) -> Unit): Boolean {
        val m = model
        if (!ready || busy || m == null || m.width != w || m.height != h) return false
        if (a.capacity() < w * h * 4 || b.capacity() < w * h * 4) return false
        busy = true
        // Own copies: the renderer reuses its frame buffers, and must not change them mid-run.
        val bytes = w * h * 4
        if (inA.capacity() < bytes) {
            inA = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
            inB = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        }
        val ca = inA; val cb = inB
        ca.clear(); a.position(0); a.limit(bytes); ca.put(a); ca.position(0)
        cb.clear(); b.position(0); b.limit(bytes); cb.put(b); cb.position(0)
        handler.post {
            val out = takeBuffer(w * h * 5)
            val ms = runCatching { nativeFlow(handle, ca, cb, w, h, out) }.getOrDefault(-1f)
            busy = false
            done(if (ms >= 0) Result(seq, w, h, out.also { it.position(0) }, ms) else null)
        }
        return true
    }

    /**
     * Speed test for one size: loads it, then times [runs] passes on still frames.
     * Returns the median ms, or null if it couldn't run. Blocks; call on a background thread.
     */
    fun measure(m: RifeModel, gpu: Boolean = true, runs: Int = 6): Float? {
        val result = arrayOfNulls<Float>(1)
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            var h = 0L
            try {
                loadLibrary()
                h = nativeInit(assets, m.width, m.height, gpu)
                if (h == 0L) return@post
                if (gpu != nativeUsesGpu(h)) return@post   // asked for the GPU but there is none
                val name = nativeDevice(h)
                device = name
                val a = ByteBuffer.allocateDirect(m.width * m.height * 4).order(ByteOrder.nativeOrder())
                val b = ByteBuffer.allocateDirect(m.width * m.height * 4).order(ByteOrder.nativeOrder())
                for (i in 0 until m.width * m.height * 4) {
                    a.put(i, ((i * 7) and 255).toByte())
                    b.put(i, ((i * 7 + 24) and 255).toByte())
                }
                val out = ByteBuffer.allocateDirect(m.width * m.height * 5 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val times = (0 until runs).map { nativeFlow(h, a, b, m.width, m.height, out) }
                if (times.all { it >= 0 }) result[0] = (times.sorted()[runs / 2] * 10).roundToInt() / 10f
            } catch (t: Throwable) {
                Log.w(TAG, "speed test failed", t)
            } finally {
                runCatching { if (h != 0L) nativeRelease(h) }
                done.countDown()
            }
        }
        done.await()
        return result[0]
    }

    private fun takeBuffer(floats: Int): FloatBuffer {
        synchronized(outputs) {
            val reuse = outputs.removeFirstOrNull()
            if (reuse != null && reuse.capacity() >= floats) return reuse.also { it.clear() }
        }
        return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    /** Gives a result's buffer back once it has been uploaded. */
    fun recycle(buffer: FloatBuffer) {
        synchronized(outputs) { if (outputs.size < 3) outputs.addLast(buffer) }
    }

    fun release() {
        handler.post {
            runCatching { if (handle != 0L) nativeRelease(handle) }
            handle = 0L
            ready = false
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "RIFE"
        @Volatile private var loaded = false

        private fun loadLibrary() {
            if (!loaded) { System.loadLibrary("memcrife"); loaded = true }
        }

        @JvmStatic private external fun nativeInit(assets: AssetManager, w: Int, h: Int, preferGpu: Boolean): Long
        @JvmStatic private external fun nativeDevice(handle: Long): String
        @JvmStatic private external fun nativeFlow(handle: Long, a: ByteBuffer, b: ByteBuffer, w: Int, h: Int, out: FloatBuffer): Float
        @JvmStatic private external fun nativeUsesGpu(handle: Long): Boolean
        @JvmStatic private external fun nativeRelease(handle: Long)
    }
}
