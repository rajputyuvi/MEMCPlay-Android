package com.memcplay.app.memc

import android.content.res.AssetManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * RIFE (AI frame interpolation, v4.6) through ncnn on the GPU (Vulkan), on its own thread.
 *
 * The renderer hands it two small copies of neighbouring frames; it returns RIFE's motion and
 * blend mask for the moment halfway between them. One run per pair of real frames serves every
 * in-between frame of that pair (the motion is scaled for other moments), so 120/144 fps costs
 * no more AI work than 60.
 */
class RifeEngine(private val assets: AssetManager) {

    /** A finished job: [data] holds w*h*4 interleaved flow values, then w*h mask values. */
    class Result(val seq: Long, val width: Int, val height: Int, val data: FloatBuffer, val millis: Float)

    private val thread = HandlerThread("memc-rife", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile var ready = false; private set
    @Volatile var failed = false; private set
    @Volatile var device: String = ""; private set
    @Volatile private var busy = false
    private val outputs = ArrayDeque<FloatBuffer>()

    fun start(onReady: (Boolean) -> Unit) = handler.post {
        val name = runCatching {
            loadLibrary()
            nativeInit(assets, true)
        }.onFailure { Log.w(TAG, "RIFE unavailable", it) }.getOrNull()
        ready = name != null
        failed = name == null
        device = name ?: ""
        onReady(ready)
    }

    /** True when a new job would start straight away. */
    val idle: Boolean get() = ready && !busy

    /**
     * Runs RIFE on two RGBA frames of [w]×[h]. [done] is called on the RIFE thread; null means
     * it failed. Returns false (and does nothing) when the engine is still busy.
     */
    fun submit(seq: Long, a: ByteBuffer, b: ByteBuffer, w: Int, h: Int, done: (Result?) -> Unit): Boolean {
        if (!ready || busy) return false
        busy = true
        handler.post {
            val out = takeBuffer(w * h * 5)
            val ms = runCatching { nativeFlow(a, b, w, h, out) }.getOrDefault(-1f)
            busy = false
            done(if (ms >= 0) Result(seq, w, h, out.also { it.position(0) }, ms) else null)
        }
        return true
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
            if (ready) runCatching { nativeRelease() }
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

        @JvmStatic private external fun nativeInit(assets: AssetManager, preferGpu: Boolean): String?
        @JvmStatic private external fun nativeFlow(a: ByteBuffer, b: ByteBuffer, w: Int, h: Int, out: FloatBuffer): Float
        @JvmStatic private external fun nativeUsesGpu(): Boolean
        @JvmStatic private external fun nativeRelease()
    }
}
