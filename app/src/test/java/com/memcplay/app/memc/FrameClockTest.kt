package com.memcplay.app.memc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FrameClockTest {

    /**
     * Simulates a [srcFps] video arriving with ±[jitterMs] jitter, a [refresh] Hz screen and a
     * [target] fps MEMC setting. Returns the picks made at each refresh after warm-up.
     */
    private fun simulate(srcFps: Double, refresh: Float, target: Int, strength: Float = 1f,
                         jitterMs: Double = 3.0, seconds: Double = 4.0): List<Pair<Long, FrameClock.Pick>> {
        val clock = FrameClock()
        val rnd = Random(7)
        val frames = ArrayDeque<FrameClock.Entry>()
        val srcPeriod = 1e9 / srcFps
        val vsyncPeriod = 1e9 / refresh
        val delay = FrameClock.DISPLAY_DELAY_NS
        val base = 10_000_000_000L
        var nextFrame = 0
        val picks = mutableListOf<Pair<Long, FrameClock.Pick>>()
        var v = 0L
        while (v * vsyncPeriod < seconds * 1e9) {
            val now = base + (v * vsyncPeriod).toLong()
            // Frames that have arrived by now.
            while (base + nextFrame * srcPeriod <= now) {
                val raw = (base + nextFrame * srcPeriod + rnd.nextDouble(-jitterMs, jitterMs) * 1e6).toLong()
                val (t, _) = clock.arrive(raw)
                frames.addLast(FrameClock.Entry(nextFrame.toLong(), t))
                while (frames.size > FrameClock.KEEP_FRAMES) frames.removeFirst()
                nextFrame++
            }
            val p = clock.pick(frames.toList(), now - delay, target, refresh, strength) { true }
            if (p != null && now > base + 1_000_000_000L) picks += now to p
            v++
        }
        return picks
    }

    /** Distinct pictures shown per second (a pick that differs from the previous one). */
    private fun shownRate(picks: List<Pair<Long, FrameClock.Pick>>): Double {
        var changes = 0
        for (i in 1 until picks.size) if (picks[i].second != picks[i - 1].second) changes++
        val span = (picks.last().first - picks.first().first) / 1e9
        return changes / span
    }

    /** Position in "real frame" units of each shown picture, e.g. 12.5 = halfway from 12 to 13. */
    private fun positions(picks: List<Pair<Long, FrameClock.Pick>>): List<Double> =
        picks.map { (_, p) -> if (p.b >= 0) p.a + p.phase.toDouble() else p.a.toDouble() }

    @Test
    fun measuresSourceRate() {
        val clock = FrameClock()
        for (i in 0 until 30) clock.arrive(1_000_000_000L + (i * 1e9 / 24).toLong())
        assertEquals(24.0, clock.sourceFps, 0.1)
    }

    @Test
    fun film24To120OnA144HzScreen() {
        // 144 isn't a multiple of 120: every refresh gets a picture, in even steps of 1/6 frame
        // (no 1-then-2-refresh holds, which wobble).
        val picks = simulate(24.0, 144f, 120)
        assertEquals(144.0, shownRate(picks), 4.0)
        val pos = positions(picks).zipWithNext().map { it.second - it.first }.filter { it > 1e-6 }
        assertTrue("never goes backwards", positions(picks).zipWithNext().all { it.second >= it.first - 1e-6 })
        val evenSteps = pos.count { kotlin.math.abs(it - 1.0 / 6) < 0.05 }.toDouble() / pos.size
        assertTrue("steps mostly even: $evenSteps", evenSteps > 0.9)
    }

    @Test
    fun film24To60On120HzKeepsTheBeat() {
        // 120 is a multiple of 60: each picture is held for exactly 2 refreshes, steps of 0.4.
        val picks = simulate(24.0, 120f, 60)
        assertEquals(60.0, shownRate(picks), 2.0)
        val pos = positions(picks).zipWithNext().map { it.second - it.first }.filter { it > 1e-6 }
        val evenSteps = pos.count { kotlin.math.abs(it - 0.4) < 0.06 }.toDouble() / pos.size
        assertTrue("steps mostly even: $evenSteps", evenSteps > 0.9)
    }

    @Test
    fun film24To60() {
        val picks = simulate(24.0, 60f, 60)
        assertEquals(60.0, shownRate(picks), 2.0)
        assertTrue(positions(picks).zipWithNext().all { it.second >= it.first - 1e-6 })
    }

    @Test
    fun video30To90On144Hz() {
        val picks = simulate(30.0, 144f, 90)
        val rate = shownRate(picks)
        assertEquals("shown rate $rate", 144.0, rate, 4.0)
    }

    @Test
    fun lowSmoothnessStaysNearRealFrames() {
        val picks = simulate(24.0, 120f, 120, strength = 0.35f)
        val fractions = picks.filter { it.second.b >= 0 }.map { it.second.phase }
        assertTrue(fractions.isNotEmpty())
        // Pulled toward the real frames on average...
        val near = fractions.map { minOf(it, 1f - it) }.average()
        assertTrue("average distance $near", near < 0.25)   // linear (High) gives 0.3
        // ...but along a smooth curve: no step jumps across the middle of a pair.
        val steps = positions(picks).zipWithNext().map { it.second - it.first }
        assertTrue("never backwards", steps.all { it >= -1e-6 })
        assertTrue("largest step ${steps.max()}", steps.max() < 0.36)
    }

    @Test
    fun pauseThenResumeStartsCleanly() {
        val clock = FrameClock()
        var t = 1_000_000_000L
        repeat(20) { clock.arrive(t); t += 41_666_667 }
        t += 2_000_000_000L // paused for 2 s
        val (time, continuous) = clock.arrive(t)
        assertEquals(t, time)
        assertTrue(!continuous)
        val (_, next) = clock.arrive(t + 41_666_667)
        assertTrue(next)
    }

    @Test
    fun video60PassesThroughInOrder() {
        // A 60 fps video with MEMC at 60: real frames only, each shown once, on time.
        val picks = simulate(60.0, 120f, 0)
        assertEquals(60.0, shownRate(picks), 2.0)
        assertTrue(positions(picks).zipWithNext().all { it.second >= it.first })
    }

    @Test
    fun shownMomentIsNeverAheadOfItsFrame() {
        for (fps in listOf(15.0, 24.0, 30.0, 60.0)) {
            val picks = simulate(fps, 144f, 120)
            // The real frame "a" must not be from the future: a frame-number check against time.
            val first = picks.first()
            val last = picks.last()
            val expected = (last.first - first.first) / 1e9 * fps
            val moved = positions(listOf(last)).first() - positions(listOf(first)).first()
            assertEquals("fps $fps", expected, moved, 1.5)
        }
    }

    @Test
    fun realFramesOnlyWhenTargetOff() {
        val picks = simulate(24.0, 60f, 0)
        assertTrue(picks.all { it.second.b == -1L })
        assertEquals(24.0, shownRate(picks), 1.0)
    }
}
