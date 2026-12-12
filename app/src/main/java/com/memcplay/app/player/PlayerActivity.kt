package com.memcplay.app.player

import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Rational
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.memcplay.app.data.LibraryStore
import com.memcplay.app.data.MediaItem
import com.memcplay.app.memc.DeviceProfile
import com.memcplay.app.memc.MemcSmoothness
import com.memcplay.app.memc.MemcTarget
import com.memcplay.app.ui.MemcTheme
import org.videolan.libvlc.util.VLCVideoLayout

/** Full-screen player. A separate activity so it can go into Picture-in-Picture on its own. */
class PlayerActivity : ComponentActivity() {

    private lateinit var store: LibraryStore
    private lateinit var item: MediaItem
    private lateinit var controller: PlayerController
    private lateinit var memcView: SurfaceView
    private val inPip = mutableStateOf(false)
    private var powerManager: PowerManager? = null
    private var thermalListener: Any? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.addSubtitleFile(uri, displayName(uri) ?: "Subtitles")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.memcplay.app.data.CrashReports.install(this)
        super.onCreate(savedInstanceState)
        store = LibraryStore.get(this)
        val id = intent.getStringExtra(EXTRA_ID)
        val found = id?.let { store.item(it) }
        if (found == null) {
            finish()
            return
        }
        item = found

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        volumeControlStream = AudioManager.STREAM_MUSIC

        // Layers, bottom to top: VLC's own view (MEMC off), the MEMC picture, VLC's subtitles
        // over the MEMC picture, and the controls.
        val root = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val match = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val videoLayout = VLCVideoLayout(this)
        memcView = SurfaceView(this).apply { visibility = View.GONE }
        val subsView = SurfaceView(this).apply {
            setZOrderMediaOverlay(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            visibility = View.GONE
        }
        root.addView(videoLayout, match)
        root.addView(memcView, match)
        root.addView(subsView, match)

        controller = PlayerController(this, videoLayout, memcView, subsView)
        controller.onProgress = { position, duration -> store.updateProgress(item.id, position, duration) }
        controller.onMessage = { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        controller.onRefreshNeed = { fps -> applyRefreshRate(fps) }

        memcView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                controller.attachMemcSurface(holder.surface, width, height)
                setSurfaceFrameRate(controller.memcTarget.fps)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                controller.attachMemcSurface(null, 0, 0)
            }
        })

        val overlay = ComposeView(this).apply {
            setContent {
                MemcTheme {
                    PlayerScreen(
                        controller = controller,
                        title = item.title,
                        subtitleFallback = item.subtitle,
                        inPip = inPip.value,
                        onClose = { finish() },
                        onPip = { enterPip() },
                        onLoadSubtitle = { pickSubtitle.launch(arrayOf("*/*")) },
                        onRotate = { landscape ->
                            requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        },
                        maxRefresh = DeviceProfile.maxRefreshRate(display()),
                        onPlayingChanged = { updatePipParams() },
                        onMemcChanged = {
                            store.saveMemc(item.id, controller.memcTarget.fps, controller.memcSmoothness.value)
                        },
                    )
                }
            }
        }
        root.addView(overlay, match)
        setContentView(root)
        hideSystemBars()

        val saved = store.item(item.id) ?: item
        controller.setRefreshRate(display()?.refreshRate ?: 60f)
        controller.load(saved, saved.lastPosition, MemcTarget.from(saved.memcTarget), MemcSmoothness.from(saved.memcSmoothness))
        watchDisplay()
        watchDeviceLoad()
        updatePipParams()
    }

    @Suppress("DEPRECATION")
    private fun display() = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay

    private fun hideSystemBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // region Refresh rate (90/120/144 Hz for MEMC)

    private fun applyRefreshRate(fps: Int) {
        DeviceProfile.requestRefreshRate(this, fps)
        setSurfaceFrameRate(fps)
    }

    private fun setSurfaceFrameRate(fps: Int) {
        if (Build.VERSION.SDK_INT < 30) return
        val surface = memcView.holder.surface ?: return
        if (!surface.isValid) return
        runCatching {
            surface.setFrameRate(fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
        }
    }

    private fun watchDisplay() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                display()?.let { controller.setRefreshRate(it.refreshRate) }
            }
        }
        dm.registerDisplayListener(listener, null)
        displayListener = listener
    }

    // endregion

    // region Heat and battery saver

    private fun watchDeviceLoad() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        powerManager = pm
        if (Build.VERSION.SDK_INT >= 29) {
            val listener = PowerManager.OnThermalStatusChangedListener { updateLoad() }
            pm.addThermalStatusListener(listener)
            thermalListener = listener
        }
        updateLoad()
    }

    private fun updateLoad() {
        val pm = powerManager ?: return
        val thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else 0
        val level = when {
            thermal >= PowerManager.THERMAL_STATUS_SEVERE -> 2
            thermal >= PowerManager.THERMAL_STATUS_MODERATE || pm.isPowerSaveMode -> 1
            else -> 0
        }
        controller.setDeviceLoad(level)
    }

    override fun onResume() {
        super.onResume()
        if (::controller.isInitialized) updateLoad()
    }

    // endregion

    // region Picture-in-Picture

    private fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < 26) return null
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(controller.isPlaying).setSeamlessResizeEnabled(true)
        return b.build()
    }

    fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= 26) pipParams()?.let { runCatching { setPictureInPictureParams(it) } }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < 26) return
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, "Picture-in-Picture isn't available on this device.", Toast.LENGTH_SHORT).show()
            return
        }
        pipParams()?.let { runCatching { enterPictureInPictureMode(it) } }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ enters PiP by itself (auto-enter); older versions need this.
        if (Build.VERSION.SDK_INT in 26..30 && controller.isPlaying) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
        controller.setPictureInPicture(isInPictureInPictureMode)
    }

    // endregion

    override fun onStart() {
        super.onStart()
        if (::controller.isInitialized) controller.setForeground(true)
    }

    override fun onStop() {
        super.onStop()
        if (!::controller.isInitialized) return
        controller.setForeground(false)
        // Closing the PiP window, or leaving without PiP, pauses.
        if (!isInPictureInPictureModeCompat()) controller.pause()
    }

    private fun isInPictureInPictureModeCompat() = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode

    override fun onDestroy() {
        if (::controller.isInitialized) {
            controller.release()
            displayListener?.let { (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
            if (Build.VERSION.SDK_INT >= 29) {
                (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let {
                    powerManager?.removeThermalStatusListener(it)
                }
            }
        }
        super.onDestroy()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    companion object {
        const val EXTRA_ID = "itemId"
    }
}
