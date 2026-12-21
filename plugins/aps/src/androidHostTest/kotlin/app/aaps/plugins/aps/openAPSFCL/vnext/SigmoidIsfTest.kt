package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The tests of `TrioTests/OpenAPSSwiftTests/DynamicISFTests.swift` (Trio), with the BG in mmol/L. Trio works in mg/dL:
 * 100 mg/dL = 5.556 mmol/L, 120 = 6.667. Trio multiplies the difference in mg/dL by 0.0555, which is the same as taking the
 * difference in mmol/L, so the numbers must come out the same.
 */
class SigmoidIsfTest {

    private val mgdl = 1.0 / 18.0

    private fun r(bgMgdl: Double, targetMgdl: Double = 100.0, min: Double = 0.7, max: Double = 1.2, af: Double = 0.5) =
        SigmoidIsf.ratio(bgMgdl * mgdl, targetMgdl * mgdl, af, min, max)

    @Test
    fun theSigmoidOfTrioAtBg120WithTarget100() {
        assertThat(r(120.0)).isWithin(0.005).of(1.06)
    }

    @Test
    fun aCeilingOfExactlyOne() {
        assertThat(r(120.0, max = 1.0)).isWithin(0.005).of(0.99)
    }

    @Test
    fun aFloorOfExactlyOne() {
        assertThat(r(120.0, min = 1.0)).isWithin(0.005).of(1.01)
    }

    @Test
    fun withAFloorOfOneTheCurveStillFollowsTheBg() {
        assertThat(r(40.0, min = 1.0)).isWithin(0.005).of(1.0)
        assertThat(r(70.0, min = 1.0)).isWithin(0.005).of(1.0)
        assertThat(r(100.0, min = 1.0)).isWithin(0.005).of(1.0)
        assertThat(r(180.0, min = 1.0)).isWithin(0.005).of(1.06)
        assertThat(r(250.0, min = 1.0)).isWithin(0.005).of(1.15)
        assertThat(r(250.0, min = 1.0)).isAtMost(1.2)
    }

    @Test
    fun anotherTargetMovesTheWholeCurve() {
        assertThat(r(120.0, targetMgdl = 80.0)).isWithin(0.005).of(1.11)
    }

    // Our own checks

    @Test
    fun theRatioIsExactlyOneAtTarget() {
        for (t in listOf(4.5, 5.4, 6.0, 7.0)) {
            assertThat(SigmoidIsf.ratio(t, t, 0.5)).isWithin(1e-9).of(1.0)
        }
    }

    @Test
    fun anAdjustmentFactorOfZeroIsOffAtEveryBg() {
        for (bg in listOf(3.0, 4.0, 5.4, 8.0, 12.0, 20.0)) {
            assertThat(SigmoidIsf.ratio(bg, 5.4, 0.0)).isWithin(1e-9).of(1.0)
        }
    }

    @Test
    fun aboveTargetMoreInsulinAndBelowTargetLess() {
        assertThat(SigmoidIsf.ratio(8.0, 5.4, 0.5)).isGreaterThan(1.0)
        assertThat(SigmoidIsf.ratio(4.0, 5.4, 0.5)).isLessThan(1.0)
        // the ISF goes the other way: smaller above target, bigger below it
        assertThat(SigmoidIsf.adjustedIsf(4.24, 8.0, 5.4, 0.5)).isLessThan(4.24)
        assertThat(SigmoidIsf.adjustedIsf(4.24, 4.0, 5.4, 0.5)).isGreaterThan(4.24)
    }

    @Test
    fun theRatioStaysBetweenTheLimitsAndRisesSmoothly() {
        var bg = 2.0
        var prev = SigmoidIsf.ratio(bg, 5.4, 0.5) // the start value, not 0: the first step is a step, not the whole ratio
        while (bg <= 25.0) {
            val x = SigmoidIsf.ratio(bg, 5.4, 0.5)
            assertThat(x).isAtLeast(SigmoidIsf.MIN_RATIO)
            assertThat(x).isAtMost(SigmoidIsf.MAX_RATIO)
            assertThat(x).isAtLeast(prev - 1e-12)
            assertThat(x - prev).isLessThan(0.02) // no jump for a step of 0.1 mmol/L
            prev = x
            bg += 0.1
        }
    }

    @Test
    fun aStrongerAdjustmentFactorGivesMoreInsulinSoonerAboveTarget() {
        assertThat(SigmoidIsf.ratio(8.0, 5.4, 1.0)).isGreaterThan(SigmoidIsf.ratio(8.0, 5.4, 0.5))
        assertThat(SigmoidIsf.ratio(4.0, 5.4, 1.0)).isLessThan(SigmoidIsf.ratio(4.0, 5.4, 0.5))
    }

    @Test
    fun nonsenseInputGivesTheIsfUnchanged() {
        assertThat(SigmoidIsf.ratio(Double.NaN, 5.4, 0.5)).isEqualTo(1.0)
        assertThat(SigmoidIsf.ratio(8.0, 5.4, 0.5, minRatio = 1.3, maxRatio = 1.5)).isEqualTo(1.0) // floor above 1
        assertThat(SigmoidIsf.ratio(8.0, 5.4, 0.5, minRatio = 0.5, maxRatio = 0.9)).isEqualTo(1.0) // ceiling below 1
        assertThat(SigmoidIsf.adjustedIsf(0.0, 8.0, 5.4, 0.5)).isEqualTo(0.0)
    }
}
