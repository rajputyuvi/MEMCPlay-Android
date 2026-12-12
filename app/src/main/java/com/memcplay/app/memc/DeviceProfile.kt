package com.memcplay.app.memc

import android.app.Activity
import android.os.Build
import android.view.Display
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What this device can do for MEMC. */
object DeviceProfile {

    /** Processing sizes (pixel counts) from most to least detailed. */
    val AREAS = intArrayOf(1920 * 1080, 1280 * 720, 960 * 540)

    /**
     * Quality step to start at, from the GPU name. Snapdragon 870 (Adreno 650) and newer
     * flagship-class GPUs start at full HD; the engine steps down by itself if a device
     * can't keep up.
     */
    fun startStep(renderer: String): Int {
        val r = renderer.lowercase()
        Regex("""adreno[^0-9]*(\d{3})""").find(r)?.let {
            val n = it.groupValues[1].toInt()
            return when {
                n >= 640 -> 0          // Snapdragon 865/870/888 and newer
                n >= 616 -> 1          // Snapdragon 7xx-class
                else -> 2
            }
        }
        if (r.contains("immortalis") || r.contains("xclipse")) return 0
        Regex("""mali-g(\d{2,3})""").find(r)?.let {
            val n = it.groupValues[1].toInt()
            return when {
                n in 76..99 || n >= 710 -> 0   // Dimensity / Exynos / Tensor flagships
                n >= 57 -> 1
                else -> 2
            }
        }
        return 1
    }

    /** RIFE's starting width step (index into the renderer's widths: 192, 256, 320, 384 …) from the GPU tier. */
    fun rifeStartStep(gpuStep: Int): Int = when (gpuStep) {
        0 -> 3      // Snapdragon 870-class: 384 px
        1 -> 1      // 256 px
        else -> 0   // 192 px
    }

    /** Processing size for a video: its own size, or scaled down to fit [area] pixels. */
    fun processingSize(videoW: Int, videoH: Int, area: Int): Pair<Int, Int> {
        val w = if (videoW > 0) videoW else 1280
        val h = if (videoH > 0) videoH else 720
        if (w.toLong() * h <= area) return even(w) to even(h)
        val aspect = w.toDouble() / h
        val pw = sqrt(area * aspect)
        return even(pw.roundToInt()) to even((pw / aspect).roundToInt())
    }

    private fun even(v: Int) = maxOf(16, v and 7.inv())

    /** The highest refresh rate this screen offers (for example 144 on a Xiaomi Pad 6). */
    fun maxRefreshRate(display: Display?): Float {
        display ?: return 60f
        return display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
    }

    /**
     * Asks for the screen mode with the highest refresh rate at the current resolution, so
     * 90/120/144 fps can actually be shown. [fps] 0 goes back to the system's choice.
     */
    fun requestRefreshRate(activity: Activity, fps: Int) {
        val display = activity.window.decorView.display ?: return
        val attrs = activity.window.attributes
        if (fps <= 0) {
            attrs.preferredDisplayModeId = 0
            attrs.preferredRefreshRate = 0f
        } else {
            val current = display.mode
            val modes = display.supportedModes.filter {
                it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
            }
            // The lowest rate that is a whole multiple of (or at least) the wanted fps.
            val best = modes.filter { it.refreshRate + 0.5f >= fps }
                .minByOrNull { it.refreshRate } ?: modes.maxByOrNull { it.refreshRate }
            if (best != null) {
                attrs.preferredDisplayModeId = best.modeId
                attrs.preferredRefreshRate = best.refreshRate
            }
        }
        activity.window.attributes = attrs
    }

    val summary: String
        get() = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
}
