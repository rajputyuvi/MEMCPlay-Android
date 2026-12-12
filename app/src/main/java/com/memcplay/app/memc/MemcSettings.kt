package com.memcplay.app.memc

/** Frame rate the user wants the video shown at. */
enum class MemcTarget(val fps: Int) {
    ORIGINAL(0), FPS60(60), FPS90(90), FPS120(120), FPS144(144);

    val label: String get() = if (this == ORIGINAL) "Original" else "$fps fps"

    companion object {
        fun from(fps: Int?): MemcTarget = entries.firstOrNull { it.fps == fps } ?: ORIGINAL
    }
}

/**
 * How smooth MEMC makes motion. Full smoothing gives the "soap opera" look; lower levels keep
 * some of a film's natural cadence, like a TV's judder-reduction setting.
 */
enum class MemcSmoothness(val value: Int, val label: String, val strength: Float) {
    LOW(0, "Low (cinematic)", 0.35f),
    MEDIUM(1, "Medium", 0.65f),
    HIGH(2, "High (smoothest)", 1.0f);

    companion object {
        fun from(value: Int?): MemcSmoothness = entries.firstOrNull { it.value == value } ?: LOW
    }
}

/** How the picture fills the screen. */
enum class AspectMode(val label: String) {
    FIT("Fit"), FILL("Fill"), STRETCH("Stretch");

    val next: AspectMode get() = entries[(ordinal + 1) % entries.size]
}

/** What the MEMC engine is doing, for the player's status line. */
data class MemcStatus(
    val state: State,
    val sourceFps: Double = 0.0,
    val outputFps: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
) {
    enum class State { STARTING, RUNNING, ALREADY_SMOOTH, PAUSED_HEAT, UNSUPPORTED, NO_FRAMES }

    val text: String
        get() = when (state) {
            State.STARTING -> "MEMC starting…"
            State.RUNNING -> "MEMC ${fmt(sourceFps)} → $outputFps fps"
            State.ALREADY_SMOOTH -> "MEMC: video is already ${fmt(sourceFps)} fps"
            State.PAUSED_HEAT -> "MEMC paused: device is hot"
            State.UNSUPPORTED -> "MEMC isn't supported on this device's GPU"
            State.NO_FRAMES -> "MEMC couldn't start for this video"
        }

    private fun fmt(fps: Double): String {
        val r = Math.round(fps)
        return if (kotlin.math.abs(fps - r) < 0.15) r.toString() else String.format(java.util.Locale.ROOT, "%.1f", fps)
    }
}
