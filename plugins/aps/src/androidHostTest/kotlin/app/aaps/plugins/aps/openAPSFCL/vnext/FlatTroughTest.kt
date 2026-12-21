package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FlatTroughTest {

    /** One cycle of the caller: keeps the IOB top, the best drop and the stretch gate, then steps the minutes. */
    private class Walker(private val startBg: Double = 7.0, private val target: Double = 5.4) {
        var minutes = 0.0
        var iobPeak = 0.0
        var dropBest = 0.0
        var stretchGate = 1.0
        var bgAtStart = startBg

        fun step(recentSlope: Double, iobRatio: Double, bg: Double = startBg, elapsed: Double = 5.0): Double {
            if (minutes <= 0.0) {
                iobPeak = 0.0
                dropBest = 0.0
                bgAtStart = bg
                stretchGate = 1.0
            }
            iobPeak = maxOf(iobPeak, iobRatio)
            dropBest = maxOf(dropBest, FlatTrough.iobDropWeight(iobPeak, iobRatio))
            stretchGate = FlatTrough.nextStretchGate(stretchGate, bg - bgAtStart, bg - target, recentSlope)
            minutes = FlatTrough.nextMinutes(minutes, recentSlope, elapsed)
            return FlatTrough.weight(minutes, dropBest, stretchGate)
        }
    }

    @Test
    fun aFlatBgCountsAndAFastRisingBgDoesNot() {
        assertThat(FlatTrough.notRisingWeight(-0.78)).isEqualTo(1.0)
        assertThat(FlatTrough.notRisingWeight(0.41)).isEqualTo(1.0)
        assertThat(FlatTrough.notRisingWeight(4.57)).isEqualTo(0.0)
        // In between it fades, it does not jump
        val mid = FlatTrough.notRisingWeight(1.25)
        assertThat(mid).isGreaterThan(0.2)
        assertThat(mid).isLessThan(0.8)
    }

    @Test
    fun theMinutesBuildWhileFlatAndBurnWhileRising() {
        var m = 0.0
        repeat(6) { m = FlatTrough.nextMinutes(m, recentSlope = -0.2, elapsedMinutes = 5.0) }
        assertThat(m).isEqualTo(30.0)
        // A clear rise takes them away again, at BURN_RATE of the build speed
        m = FlatTrough.nextMinutes(m, recentSlope = 5.0, elapsedMinutes = 5.0)
        assertThat(m).isWithin(0.01).of(30.0 - 5.0 * FlatTrough.BURN_RATE)
        assertThat(FlatTrough.nextMinutes(0.0, recentSlope = 5.0, elapsedMinutes = 5.0)).isEqualTo(0.0)
    }

    @Test
    fun theMinutesAreCapped() {
        var m = 0.0
        repeat(40) { m = FlatTrough.nextMinutes(m, recentSlope = 0.0, elapsedMinutes = 5.0) }
        assertThat(m).isEqualTo(FlatTrough.MAX_MINUTES)
    }

    @Test
    fun aShortFlatStretchIsNotATrough() {
        val w = Walker()
        // 20 minutes flat with the IOB coming down: too short
        assertThat(w.step(-0.2, 0.26)).isEqualTo(0.0)
        assertThat(w.step(-0.2, 0.22)).isEqualTo(0.0)
        assertThat(w.step(-0.2, 0.18)).isEqualTo(0.0)
        assertThat(w.step(-0.2, 0.14)).isEqualTo(0.0)
    }

    @Test
    fun aFlatStretchWithoutIobComingDownIsNotATrough() {
        val w = Walker()
        var last = 0.0
        repeat(14) { last = w.step(recentSlope = -0.2, iobRatio = 0.30) }
        assertThat(w.minutes).isGreaterThan(FlatTrough.MINUTES_TO)
        assertThat(last).isEqualTo(0.0)
    }

    @Test
    fun aFlatStretchWithAlmostNoInsulinIsOnlyAWeakTrough() {
        val w = Walker()
        var last = 0.0
        // The IOB halves, but from a top that was never meaningful: this stretch was not held flat by
        // insulin, so it says much less than the same stretch with real insulin in it. It fades, it
        // does not cut off: a rise that got almost no insulin has almost no decay to undo either.
        listOf(0.04, 0.035, 0.03, 0.028, 0.025, 0.022, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02)
            .forEach { last = w.step(recentSlope = -0.2, iobRatio = it) }
        assertThat(w.minutes).isGreaterThan(FlatTrough.MINUTES_TO)
        assertThat(last).isLessThan(0.4)

        // The same stretch with a real IOB top is a whole trough
        val real = Walker()
        var realLast = 0.0
        repeat(14) { realLast = real.step(recentSlope = -0.2, iobRatio = 0.30 - it * 0.012) }
        assertThat(realLast).isWithin(0.02).of(1.0)
        assertThat(realLast).isGreaterThan(last)
    }

    @Test
    fun theMorningOf19December() {
        // The real cycles of 19/12/2026 08:42 to 10:02: rise read as a meal, 3.55 U given, then the BG
        // stood still between 6.7 and 7.2 while the IOB ratio came down from 0.26 to 0.13. The old
        // trough needed a fall of 1.0 mmol and the BG fell 0.1, so it never confirmed.
        val w = Walker()
        val flat = listOf(
            2.32 to 0.26, 0.47 to 0.25, -0.78 to 0.24, -0.40 to 0.23, -0.03 to 0.22,
            0.67 to 0.20, 0.78 to 0.20, 0.55 to 0.19, 0.41 to 0.17, 1.04 to 0.16,
            0.92 to 0.16, 0.70 to 0.15, -0.26 to 0.14, -0.11 to 0.13
        )
        var last = 0.0
        flat.forEach { (slope, iob) -> last = w.step(slope, iob) }
        // After the flat hour this is a whole trough
        assertThat(last).isWithin(0.02).of(1.0)

        // 09:52 and 09:57: the croissant takes off, the IOB goes back up from the first dose
        val w0952 = w.step(recentSlope = 1.80, iobRatio = 0.12)
        assertThat(w0952).isWithin(0.02).of(1.0)
        val w0957 = w.step(recentSlope = 4.57, iobRatio = 0.14)
        assertThat(w0957).isWithin(0.02).of(1.0)
        // 10:02: the IOB ratio is above its old top again, and the trough still holds because the
        // drop is kept. A fresh reading would have thrown it away here.
        val w1002 = w.step(recentSlope = 6.23, iobRatio = 0.27)
        assertThat(w1002).isGreaterThan(0.9)
        assertThat(FlatTrough.iobDropWeight(0.26, 0.27)).isEqualTo(0.0)

        // Together with NewMealReset this is a reset at the front of the meal, not at the peak
        val reset0957 = w0957 * NewMealReset.weight(slope = 1.76, recentSlope = 4.57, iobRatio = 0.14)
        val reset1002 = w1002 * NewMealReset.weight(slope = 2.73, recentSlope = 6.23, iobRatio = 0.27)
        assertThat(reset0957).isWithin(0.05).of(0.62)
        assertThat(reset1002).isWithin(0.05).of(0.96)
        // 10:07: the IOB ceiling of NewMealReset ends it by itself
        val w1007 = w.step(recentSlope = 6.14, iobRatio = 0.52)
        assertThat(w1007 * NewMealReset.weight(slope = 3.45, recentSlope = 6.14, iobRatio = 0.52)).isEqualTo(0.0)
    }

    @Test
    fun theCreditFadesOverALongRiseInsteadOfOnAFixedWindow() {
        val w = Walker()
        repeat(14) { w.step(recentSlope = -0.2, iobRatio = 0.30 - it * 0.012) }
        val atStart = FlatTrough.weight(w.minutes, w.dropBest, w.stretchGate)
        var previous = atStart
        repeat(12) {
            val now = w.step(recentSlope = 6.0, iobRatio = 0.20)
            assertThat(now).isAtMost(previous + 1e-9)
            previous = now
        }
        assertThat(previous).isLessThan(atStart)
    }

    @Test
    fun aSlowSteadyClimbIsNotFlat() {
        // Rick 12/12 09:11 to 10:06: the BG went 8.6 to 11.2 over about an hour while every single
        // five-minute slope stayed small, so the old version read it as flat and gave weight 1.00.
        val w = Walker(startBg = 8.6)
        var last = 0.0
        var bg = 8.6
        repeat(14) {
            bg += 0.19
            last = w.step(recentSlope = 1.1, iobRatio = 0.40 - it * 0.012, bg = bg)
        }
        // The minutes do build (the per-cycle slope is small), so it is the net gate that stops this
        assertThat(w.minutes).isGreaterThan(FlatTrough.MINUTES_FROM)
        assertThat(w.stretchGate).isLessThan(0.01)
        assertThat(last).isLessThan(0.01)
    }

    @Test
    fun theNetGateFreezesWhenTheNewRiseStarts() {
        // 19/12: the stretch itself moved 6.8 to 7.2, so the gate is open. From 09:52 the croissant
        // takes off and the BG runs away from the start of the stretch, but that move belongs to the
        // new meal, not to the stretch, so the gate must hold what it had.
        val w = Walker(startBg = 6.8)
        val flat = listOf(
            0.47 to 6.8, -0.78 to 6.7, -0.40 to 6.7, -0.03 to 6.7, 0.67 to 6.8,
            0.78 to 6.9, 0.55 to 6.9, 0.41 to 6.9, 1.04 to 7.1, 0.92 to 7.1,
            0.70 to 7.2, -0.26 to 7.1, -0.11 to 7.1
        )
        var iob = 0.26
        flat.forEach { (slope, bg) ->
            w.step(recentSlope = slope, iobRatio = iob, bg = bg)
            iob -= 0.01
        }
        assertThat(w.stretchGate).isGreaterThan(0.95)

        // 09:57 and 10:02: BG 8.1 and 8.6, net 1.3 and 1.8 from the start, but clearly rising
        w.step(recentSlope = 4.57, iobRatio = 0.14, bg = 8.1)
        w.step(recentSlope = 6.23, iobRatio = 0.27, bg = 8.6)
        assertThat(w.stretchGate).isGreaterThan(0.95)
    }

    @Test
    fun aFlatStretchFarAboveTargetIsNotAFinishedMeal() {
        // Rick 12/12 16:06 to 16:31: 80 minutes between 14.1 and 14.4 with the IOB coming down. Flat,
        // and the net move was only 0.9, so the net gate let it through. But at 14.3 the carbs are not
        // done, the insulin lost. Those firings pushed his readings below 3.9 from 1.45 to 1.92 percent.
        val w = Walker(startBg = 13.2)
        var last = 0.0
        val bgs = listOf(13.4, 13.6, 13.8, 13.9, 14.0, 14.0, 14.1, 14.1, 14.2, 14.2, 14.3, 14.3, 14.3, 14.4)
        var iob = 0.42
        bgs.forEach {
            last = w.step(recentSlope = 0.3, iobRatio = iob, bg = it)
            iob -= 0.015
        }
        assertThat(w.minutes).isGreaterThan(FlatTrough.MINUTES_TO)
        assertThat(w.stretchGate).isLessThan(0.01)
        assertThat(last).isLessThan(0.01)

        // The level alone decides it: near target the same stretch counts fully
        assertThat(FlatTrough.levelWeight(14.3 - 5.4)).isEqualTo(0.0)
        assertThat(FlatTrough.levelWeight(7.1 - 5.4)).isEqualTo(1.0)
        assertThat(FlatTrough.levelWeight(0.0)).isEqualTo(1.0)
        assertThat(FlatTrough.levelWeight(-2.0)).isEqualTo(1.0)
    }

    @Test
    fun theSimulationSwitchTurnsTheWholeRouteOff() {
        val before = FlatTrough.strength
        try {
            val w = Walker()
            var on = 0.0
            repeat(14) { on = w.step(recentSlope = -0.2, iobRatio = 0.30 - it * 0.012) }
            assertThat(on).isWithin(0.02).of(1.0)

            FlatTrough.strength = 0.0
            val off = Walker()
            var last = 0.0
            repeat(14) { last = off.step(recentSlope = -0.2, iobRatio = 0.30 - it * 0.012) }
            assertThat(last).isEqualTo(0.0)

            FlatTrough.strength = 0.5
            val half = Walker()
            var mid = 0.0
            repeat(14) { mid = half.step(recentSlope = -0.2, iobRatio = 0.30 - it * 0.012) }
            assertThat(mid).isWithin(0.02).of(0.5)
        } finally {
            FlatTrough.strength = before
        }
    }

    @Test
    fun weirdNumbersGiveZero() {
        assertThat(FlatTrough.notRisingWeight(Double.NaN)).isEqualTo(0.0)
        assertThat(FlatTrough.nextMinutes(Double.NaN, 0.0, 5.0)).isEqualTo(0.0)
        assertThat(FlatTrough.nextMinutes(10.0, 0.0, Double.NaN)).isEqualTo(0.0)
        assertThat(FlatTrough.timeWeight(Double.NaN)).isEqualTo(0.0)
        assertThat(FlatTrough.iobDropWeight(Double.NaN, 0.1)).isEqualTo(0.0)
        assertThat(FlatTrough.iobDropWeight(0.3, Double.NaN)).isEqualTo(0.0)
        assertThat(FlatTrough.iobDropWeight(0.0, 0.0)).isEqualTo(0.0)
        assertThat(FlatTrough.weight(50.0, Double.NaN, 1.0)).isEqualTo(0.0)
        assertThat(FlatTrough.weight(50.0, 1.0, Double.NaN)).isEqualTo(0.0)
        assertThat(FlatTrough.netWeight(Double.NaN)).isEqualTo(0.0)
        assertThat(FlatTrough.nextStretchGate(Double.NaN, 0.0, 0.0, 0.0)).isEqualTo(0.0)
        assertThat(FlatTrough.levelWeight(Double.NaN)).isEqualTo(0.0)
    }
}
