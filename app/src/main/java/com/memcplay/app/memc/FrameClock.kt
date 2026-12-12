package com.memcplay.app.memc

import kotlin.math.abs
import kotlin.math.min

/**
 * The timing half of MEMC, kept free of Android and GL so it can be unit-tested.
 *
 * [arrive] turns each real frame's (jittery) time into an even beat and reports whether the
 * frame follows the previous one closely (a pair worth interpolating) or comes after a pause or
 * seek. [pick] decides, for one screen refresh, which real frames are on either side of the
 * moment being shown and the in-between position, on the target rate's beat and shaped by the
 * smoothness setting.
 */
class FrameClock {

    /** Smoothed show time of each kept real frame, oldest first, with its id. */
    data class Entry(val id: Long, val time: Long)

    data class Pick(
        /** The real frame at or before the shown moment. */
        val a: Long,
        /** The real frame after it, when an in-between frame is drawn (else -1). */
        val b: Long,
        /** 0 = show [a], 1 = show [b], between = interpolate. */
        val phase: Float,
    )

    private val intervals = LongArray(9)
    private var intervalCount = 0
    private var lastRaw = 0L
    private var lastTime = 0L
    private var hasFrame = false

    /** Median gap between frames (default 30 fps until measured). */
    var periodNs = 33_333_333L
        private set

    val sourceFps: Double get() = 1e9 / periodNs

    /**
     * A real frame arrived (or is due) at [raw]. Returns its smoothed time and whether it
     * continues smoothly from the previous frame.
     */
    fun arrive(raw: Long): Pair<Long, Boolean> {
        if (hasFrame) {
            val gap = raw - lastRaw
            if (gap in 4_000_000L..250_000_000L) {
                intervals[intervalCount % intervals.size] = gap
                intervalCount++
                val n = min(intervalCount, intervals.size)
                val sorted = intervals.copyOf(n).sortedArray()
                periodNs = sorted[n / 2].coerceIn(6_900_000L, 100_000_000L)
            }
        }
        val continuous = hasFrame && raw - lastRaw <= 3 * periodNs
        val t = if (!continuous) {
            raw
        } else {
            val predicted = lastTime + periodNs
            val err = raw - predicted
            if (abs(err) > periodNs * 6 / 10) raw else predicted + err * 15 / 100
        }.let { if (hasFrame) it.coerceAtLeast(lastTime + periodNs / 2) else it }
        lastRaw = raw
        lastTime = t
        hasFrame = true
        return t to continuous
    }

    fun reset() {
        hasFrame = false
        intervalCount = 0
        lastRaw = 0L
        lastTime = 0L
        periodNs = 33_333_333L
    }

    /**
     * For the moment [shown] (already behind the decoder by the display delay): the frames
     * around it and the phase. [usable] says whether the pair ending at a frame can be
     * interpolated. [targetFps] 0 means real frames only.
     */
    fun pick(
        frames: List<Entry>,
        shown: Long,
        targetFps: Int,
        refreshHz: Float,
        strength: Float,
        usable: (Long) -> Boolean,
    ): Pick? {
        if (frames.isEmpty()) return null
        // Every new frame lands on the target rate's beat (e.g. 24 → 60 fps alternates
        // 2 and 3 frames per real frame); at or above the screen's rate, on every refresh.
        // The frames around the moment are chosen on that same beat, so one beat always
        // shows one picture.
        val interpolating = targetFps > 0
        // The beat is used only when the screen's rate is a whole multiple of it (60 on 120 Hz):
        // otherwise (60 or 120 on a 144 Hz screen) pictures would be held for 2, then 3, then 2
        // refreshes, an uneven rhythm that makes motion wobble. Then every refresh gets its own
        // picture at its exact moment instead.
        val ratio = if (targetFps > 0) refreshHz / targetFps else 0f
        val multiple = ratio >= 1.5f && kotlin.math.abs(ratio - kotlin.math.round(ratio)) < 0.04f
        val grid = if (interpolating && multiple) 1_000_000_000L / targetFps else 0L
        val rq = if (grid > 0) Math.floorDiv(shown, grid) * grid else shown
        var ia = 0
        for (i in frames.indices) if (frames[i].time <= rq) ia = i
        val a = frames[ia]
        val b = frames.getOrNull(ia + 1)
        if (b == null || !interpolating || !usable(b.id) || b.time <= a.time || rq < a.time) return Pick(a.id, -1, 0f)

        val linear = ((rq - a.time).toDouble() / (b.time - a.time)).coerceIn(0.0, 1.0).toFloat()
        // Smoothness below High keeps new pictures nearer the real frames, along a smooth curve
        // (no sudden jump across the middle of a pair, which looked like wobbling in 1.0-1.7).
        val curve = linear - (kotlin.math.sin(2.0 * Math.PI * linear) / (2.0 * Math.PI)).toFloat()
        val phase = linear + (curve - linear) * (1f - strength).coerceIn(0f, 1f)
        return when {
            phase >= 0.985f -> Pick(b.id, -1, 0f)
            phase <= 0.015f -> Pick(a.id, -1, 0f)
            else -> Pick(a.id, b.id, phase)
        }
    }

    companion object {
        /**
         * How far the picture runs behind the decoder, so the next real frame is already there
         * (sound and subtitles are delayed to match). Covers one frame of a 15 fps video plus
         * timing slack.
         */
        const val DISPLAY_DELAY_NS = 90_000_000L

        /** With the AI engine: extra time for RIFE to finish each pair before it is shown. */
        const val AI_DISPLAY_DELAY_NS = 160_000_000L

        /** Real frames kept: enough to span the longer delay even for 60 fps videos. */
        const val KEEP_FRAMES = 12

        fun delayFor(ai: Boolean) = if (ai) AI_DISPLAY_DELAY_NS else DISPLAY_DELAY_NS
    }
}
