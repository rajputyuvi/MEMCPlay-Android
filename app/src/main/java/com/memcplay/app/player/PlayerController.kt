package com.memcplay.app.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.memcplay.app.data.MediaItem
import com.memcplay.app.memc.AspectMode
import com.memcplay.app.memc.FrameClock
import com.memcplay.app.memc.MemcEngine
import com.memcplay.app.memc.MemcRenderer
import com.memcplay.app.memc.MemcSmoothness
import com.memcplay.app.memc.MemcStatus
import com.memcplay.app.memc.MemcTarget
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IVLCVout
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

/**
 * The player's brain: plays through libVLC and switches between two outputs.
 *
 * - Plain: VLC draws straight into [videoLayout] (MEMC off). Normal playback never touches
 *   the MEMC code.
 * - MEMC: VLC decodes into the [MemcRenderer]'s SurfaceTexture, the renderer draws real and
 *   in-between frames into [memcView], and VLC draws subtitles into [subsView]. Sound and
 *   subtitles are delayed to match the renderer's picture delay.
 *
 * Switching reopens the video at the same moment (like the iPhone app does with VLC).
 */
class PlayerController(
    private val context: Context,
    private val videoLayout: VLCVideoLayout,
    private val memcView: SurfaceView,
    private val subsView: SurfaceView,
) : PlayerUi {
    data class Track(val id: Int, val name: String)

    // region State shown by the UI (main thread)

    override var isPlaying by mutableStateOf(false); private set
    override var isBuffering by mutableStateOf(true); private set
    override var currentTime by mutableStateOf(0.0); private set
    override var duration by mutableStateOf(0.0); private set
    override var rate by mutableFloatStateOf(1f); private set
    override var isHoldingSpeed by mutableStateOf(false); private set
    override var errorMessage by mutableStateOf<String?>(null)
    override var subtitleTracks by mutableStateOf<List<Track>>(emptyList()); private set
    override var audioTracks by mutableStateOf<List<Track>>(emptyList()); private set
    override var selectedSubtitle by mutableIntStateOf(-1); private set
    override var selectedAudio by mutableIntStateOf(-1); private set
    override var externalSubtitleName by mutableStateOf<String?>(null); private set
    override var subtitleDelay by mutableStateOf(0.0); private set
    override var volumeBoost by mutableIntStateOf(100); private set
    override var aspect by mutableStateOf(AspectMode.FIT); private set
    override var memcTarget by mutableStateOf(MemcTarget.ORIGINAL); private set
    override var memcSmoothness by mutableStateOf(MemcSmoothness.HIGH); private set
    override var memcStatus by mutableStateOf<MemcStatus?>(null); private set
    /** Fast or AI (RIFE) engine; one choice for all videos. */
    override var memcEngine by mutableStateOf(MemcEngine.from(prefs.getInt(PREF_ENGINE, 0))); private set
    /** True while VLC is drawing through the MEMC renderer. */
    var memcActive by mutableStateOf(false); private set

    /** Saves progress (position, duration) for the library. */
    var onProgress: ((Double, Double) -> Unit)? = null
    /** Called when MEMC switches the screen's refresh rate need (0 = system default). */
    var onRefreshNeed: ((Int) -> Unit)? = null
    /** One-off messages for a toast. */
    var onMessage: ((String) -> Unit)? = null

    // endregion

    private val main = Handler(Looper.getMainLooper())
    private val prefs get() = context.getSharedPreferences("memc", Context.MODE_PRIVATE)
    private val libVLC = LibVLC(context, arrayListOf(
        "--audio-time-stretch",
        "--http-reconnect",
        "--network-caching=1500",
        "--sub-autodetect-file",
    ))
    private val player = MediaPlayer(libVLC)
    private var item: MediaItem? = null
    private var openFile: ParcelFileDescriptor? = null
    private var externalSubtitle: Uri? = null
    private var renderer: MemcRenderer? = null
    private var memcInput: SurfaceTexture? = null
    private var pendingMemcOpen = false
    private var plainAttached = false
    private var memcAttached = false
    private var rateBeforeHold = 1f
    private var restoreTracks = false
    private var released = false
    private var lastSaved = 0L
    private var isPip = false

    init {
        player.setEventListener(::onEvent)
    }

    // region Loading

    fun load(item: MediaItem, startAt: Double, target: MemcTarget, smoothness: MemcSmoothness) {
        this.item = item
        memcSmoothness = smoothness
        if (target != MemcTarget.ORIGINAL) {
            // Start straight in MEMC mode once the renderer's input surface exists.
            memcTarget = target
            ensureRenderer()
            if (memcInput == null) {
                pendingMemcOpen = true
                pendingStart = startAt
                return
            }
            open(startAt, memc = true, paused = false)
        } else {
            open(startAt, memc = false, paused = false)
        }
    }

    private var pendingStart = 0.0

    private fun open(startAt: Double, memc: Boolean, paused: Boolean) {
        val item = item ?: return
        if (player.hasMedia()) player.stop()
        detachOutputs()
        attachOutputs(memc)

        val media = makeMedia(item) ?: run {
            errorMessage = "This video can't be opened. It may have been moved or deleted."
            return
        }
        media.setHWDecoderEnabled(true, false)
        if (startAt > 1) media.addOption(":start-time=${"%.3f".format(java.util.Locale.ROOT, startAt)}")
        if (paused) media.addOption(":start-paused")
        player.media = media
        media.release()
        externalSubtitle?.let { player.addSlave(IMedia.Slave.Type.Subtitle, it, true) }
        player.play()
        player.setVideoScale(scaleFor(aspect))
        if (rate != 1f) player.rate = rate
        player.volume = volumeBoost
        currentTime = startAt
        isBuffering = true
    }

    private fun makeMedia(item: MediaItem): Media? = runCatching {
        val uri = item.uri
        openFile?.close()
        openFile = null
        when {
            item.source == MediaItem.Source.STREAM -> Media(libVLC, uri)
            uri.scheme == "content" -> {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
                openFile = pfd
                Media(libVLC, pfd.fileDescriptor)
            }
            else -> Media(libVLC, uri)
        }
    }.onFailure { Log.w(TAG, "Can't open ${item.location}", it) }.getOrNull()

    private fun attachOutputs(memc: Boolean) {
        if (memc) {
            val input = memcInput ?: return
            memcView.visibility = android.view.View.VISIBLE
            subsView.visibility = android.view.View.VISIBLE
            videoLayout.visibility = android.view.View.GONE
            val vout = player.vlcVout
            vout.setVideoSurface(input)
            vout.setSubtitlesView(subsView)
            val w = subsView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
            val h = subsView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
            vout.setWindowSize(w, h)
            vout.attachViews(IVLCVout.OnNewVideoLayoutListener { _, width, height, visibleWidth, visibleHeight, sarNum, sarDen ->
                val vw = if (visibleWidth > 0) visibleWidth else width
                val vh = if (visibleHeight > 0) visibleHeight else height
                renderer?.setVideoSize(vw, vh, sarNum, sarDen)
            })
            memcAttached = true
            memcActive = true
            renderer?.setActive(true)
            renderer?.setTarget(memcTarget.fps)
            onRefreshNeed?.invoke(memcTarget.fps)
        } else {
            videoLayout.visibility = android.view.View.VISIBLE
            memcView.visibility = android.view.View.GONE
            subsView.visibility = android.view.View.GONE
            player.attachViews(videoLayout, null, true, false)
            plainAttached = true
            memcActive = false
            memcStatus = null
            renderer?.setActive(false)
            onRefreshNeed?.invoke(0)
        }
    }

    private fun detachOutputs() {
        if (plainAttached) { player.detachViews(); plainAttached = false }
        if (memcAttached) { player.vlcVout.detachViews(); memcAttached = false }
    }

    private fun reopen(memc: Boolean) {
        val wasPlaying = player.isPlaying || isBuffering
        val at = if (player.time > 0) player.time / 1000.0 else currentTime
        restoreTracks = true
        open(at, memc, paused = !wasPlaying)
    }

    // endregion

    // region Events

    private fun onEvent(event: MediaPlayer.Event) {
        if (released) return
        when (event.type) {
            MediaPlayer.Event.Playing -> {
                isPlaying = true
                isBuffering = false
                applyDelays()
                renderer?.setPlaying(true)
            }
            MediaPlayer.Event.Paused -> { isPlaying = false; renderer?.setPlaying(false); saveProgress(force = true) }
            MediaPlayer.Event.Stopped -> { isPlaying = false; renderer?.setPlaying(false) }
            MediaPlayer.Event.Buffering -> isBuffering = event.buffering < 100f
            MediaPlayer.Event.TimeChanged -> {
                currentTime = event.timeChanged / 1000.0
                if (isBuffering && player.isPlaying) isBuffering = false
                saveProgress(force = false)
            }
            MediaPlayer.Event.LengthChanged -> duration = event.lengthChanged / 1000.0
            MediaPlayer.Event.EndReached -> {
                isPlaying = false
                onProgress?.invoke(0.0, duration)
                currentTime = 0.0
            }
            MediaPlayer.Event.EncounteredError -> {
                errorMessage = "VLC couldn't play this video. The file may be damaged, or the stream is offline."
                isBuffering = false
            }
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> refreshTracks()
        }
    }

    private fun refreshTracks() {
        val spu = player.spuTracks?.map { Track(it.id, it.name ?: "Track ${it.id}") }.orEmpty()
        val audio = player.audioTracks?.map { Track(it.id, it.name ?: "Track ${it.id}") }.orEmpty()
        subtitleTracks = spu.filter { it.id >= 0 }
        audioTracks = audio.filter { it.id >= 0 }
        if (restoreTracks && audioTracks.isNotEmpty()) {
            // After reopening for MEMC on/off, keep the user's choices.
            restoreTracks = false
            if (selectedAudio >= 0) player.setAudioTrack(selectedAudio)
            if (selectedSubtitle >= -1) player.setSpuTrack(selectedSubtitle)
        }
        selectedSubtitle = player.spuTrack
        selectedAudio = player.audioTrack
    }

    /** VLC's own delays: the MEMC picture runs a little late, so sound and subtitles wait too. */
    private fun applyDelays() {
        val status = memcStatus
        val ai = memcEngine == MemcEngine.AI && status?.aiUnavailable != true
        // The renderer reports its current delay (the AI engine can lengthen it on slow GPUs).
        val delayNs = status?.delayMs?.takeIf { it > 0 }?.let { it * 1_000_000L } ?: FrameClock.delayFor(ai)
        val memcDelayUs = if (memcActive) delayNs / 1000 else 0L
        player.setAudioDelay(memcDelayUs)
        player.setSpuDelay(memcDelayUs + (subtitleDelay * 1_000_000).toLong())
    }

    private fun saveProgress(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaved < 5000) return
        lastSaved = now
        if (duration > 0 || currentTime > 0) onProgress?.invoke(currentTime, duration)
    }

    // endregion

    // region Controls

    override fun togglePlay() {
        if (player.isPlaying) player.pause()
        else {
            if (!player.hasMedia() || player.playerState == 6 /* Ended */) reopenAt(0.0) else player.play()
        }
    }

    private fun reopenAt(seconds: Double) {
        open(seconds, memcActive, paused = false)
    }

    override fun seek(seconds: Double) {
        val t = seconds.coerceIn(0.0, if (duration > 0) duration else Double.MAX_VALUE)
        if (player.playerState == 6) { reopenAt(t); return }
        player.setTime((t * 1000).toLong(), false)
        currentTime = t
    }

    override fun skip(by: Double) = seek(currentTime + by)

    override fun changeRate(value: Float) {
        rate = value
        player.rate = value
    }

    override fun beginHoldSpeed() {
        if (!player.isPlaying) return
        rateBeforeHold = rate
        isHoldingSpeed = true
        player.rate = 2f
    }

    override fun endHoldSpeed() {
        if (!isHoldingSpeed) return
        isHoldingSpeed = false
        player.rate = rateBeforeHold
    }

    override fun changeAspect(mode: AspectMode) {
        aspect = mode
        player.setVideoScale(scaleFor(mode))
        renderer?.setAspect(mode)
    }

    private fun scaleFor(mode: AspectMode) = when (mode) {
        AspectMode.FIT -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
        AspectMode.FILL -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
        AspectMode.STRETCH -> MediaPlayer.ScaleType.SURFACE_FILL
    }

    override fun selectSubtitle(id: Int) {
        player.setSpuTrack(id)
        selectedSubtitle = player.spuTrack
    }

    override fun selectAudio(id: Int) {
        player.setAudioTrack(id)
        selectedAudio = player.audioTrack
    }

    /** Adds a .srt/.vtt/.ass file. VLC can't read content:// for subtitles, so it's copied first. */
    fun addSubtitleFile(uri: Uri, name: String) {
        val copy = runCatching {
            val ext = name.substringAfterLast('.', "srt").lowercase()
            val file = File(context.cacheDir, "subtitle-${System.currentTimeMillis()}.$ext")
            context.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
            Uri.fromFile(file)
        }.getOrNull()
        if (copy == null) {
            onMessage?.invoke("That subtitle file couldn't be read.")
            return
        }
        externalSubtitle = copy
        externalSubtitleName = name
        player.addSlave(IMedia.Slave.Type.Subtitle, copy, true)
    }

    override fun adjustSubtitleDelay(by: Double) {
        subtitleDelay = ((subtitleDelay + by) * 10).let { Math.round(it) / 10.0 }
        applyDelays()
    }

    override fun changeVolumeBoost(percent: Int) {
        volumeBoost = percent
        player.volume = percent
    }

    // endregion

    // region MEMC

    private fun ensureRenderer() {
        if (renderer != null) return
        val r = MemcRenderer(object : MemcRenderer.Callbacks {
            override fun onInputReady(texture: SurfaceTexture) {
                if (released) return
                memcInput = texture
                if (pendingMemcOpen) {
                    pendingMemcOpen = false
                    if (player.hasMedia()) reopen(memc = true) else open(pendingStart, memc = true, paused = false)
                }
            }

            override fun onStatus(status: MemcStatus) {
                if (released || !memcActive) return
                val delayChanged = status.aiUnavailable != (memcStatus?.aiUnavailable == true) ||
                    (status.delayMs > 0 && status.delayMs != memcStatus?.delayMs)
                memcStatus = status
                if (delayChanged) applyDelays()
                when (status.state) {
                    // Nothing came through: go back to normal playback for this video.
                    MemcStatus.State.NO_FRAMES, MemcStatus.State.UNSUPPORTED -> {
                        onMessage?.invoke(status.text)
                        memcTarget = MemcTarget.ORIGINAL
                        reopen(memc = false)
                    }
                    else -> {}
                }
            }
        }, context)
        r.setStrength(memcSmoothness.strength)
        r.setEngine(memcEngine == MemcEngine.AI)
        r.setAspect(aspect)
        r.setTarget(memcTarget.fps)
        r.setPassthrough(isPip)
        renderer = r
        r.start()
    }

    fun attachMemcSurface(surface: android.view.Surface?, width: Int, height: Int) {
        renderer?.setOutput(surface, width, height)
    }

    fun setRefreshRate(hz: Float) {
        refreshHz = hz
        renderer?.setRefreshRate(hz)
    }

    private var refreshHz = 60f

    override fun changeMemcTarget(target: MemcTarget) {
        if (target == memcTarget) return
        val wasOff = memcTarget == MemcTarget.ORIGINAL
        memcTarget = target
        when {
            target == MemcTarget.ORIGINAL -> if (memcActive || memcAttached) reopen(memc = false)
            wasOff -> {
                ensureRenderer()
                renderer?.setRefreshRate(refreshHz)
                memcStatus = MemcStatus(MemcStatus.State.STARTING)
                if (memcInput != null) reopen(memc = true) else pendingMemcOpen = true
            }
            else -> {
                renderer?.setTarget(target.fps)
                onRefreshNeed?.invoke(target.fps)
            }
        }
    }

    override fun changeMemcSmoothness(value: MemcSmoothness) {
        memcSmoothness = value
        renderer?.setStrength(value.strength)
    }

    override fun changeMemcEngine(value: MemcEngine) {
        if (value == memcEngine) return
        memcEngine = value
        prefs.edit().putInt(PREF_ENGINE, value.value).apply()
        renderer?.setEngine(value == MemcEngine.AI)
        applyDelays()
    }

    /** Picture-in-Picture: real frames only (small window, less battery). */
    fun setPictureInPicture(active: Boolean) {
        isPip = active
        renderer?.setPassthrough(active)
        renderer?.setForeground(!active)
    }

    /** The player screen is visible (false when the app is in the background). */
    fun setForeground(visible: Boolean) {
        if (!isPip) renderer?.setForeground(visible)
    }

    /** 0 normal, 1 warm / battery saver, 2 hot. */
    fun setDeviceLoad(level: Int) {
        renderer?.setDeviceLoad(level)
    }

    // endregion

    fun pause() { if (player.isPlaying) player.pause() }

    fun release() {
        if (released) return
        saveProgress(force = true)
        released = true
        player.setEventListener(null)
        runCatching { player.stop() }
        detachOutputs()
        player.release()
        libVLC.release()
        renderer?.release()
        renderer = null
        openFile?.close()
        openFile = null
        main.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val TAG = "Player"
        private const val PREF_ENGINE = com.memcplay.app.ui.ENGINE_KEY
    }
}
