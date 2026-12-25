package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class PeakRiseEstimateTest {

    @Test
    fun atStrengthZeroNothingChangesAtAll() {
        // The whole point of the card: the measurement is only worth something if the off arm is the old code.
        for (delta5m in listOf(0.0, 0.2, 0.6, 1.3, 2.5)) {
            for (bg in listOf(4.0, 6.2, 10.5, 12.7, 18.0)) {
                assertThat(PeakRiseEstimate.floorExtra(delta5m, bg, 0.0))
                    .isWithin(1e-9).of(PeakRiseEstimate.OLD_FLOOR_MMOL)
            }
        }
    }

    @Test
    fun theTwoMealMomentsOfTwentyFourDecemberComeOutAsMeasured() {
        // 19:09, BG 10.5 with a rise of 1.3 per 5 min: the old floor said 1.2, the fit says 2.30.
        assertThat(PeakRiseEstimate.estimate(1.3, 10.5)).isWithin(0.01).of(2.30)
        // 17:34, BG 6.2 with a rise of 0.2: close to the old floor, so little changes early in a quiet meal.
        assertThat(PeakRiseEstimate.estimate(0.2, 6.2)).isWithin(0.01).of(0.96)
    }

    @Test
    fun aFasterRiseAlwaysAsksForMoreAndAHigherBgAlwaysForLess() {
        // The user's design rule (16/12/2026): a slider must keep its effect in one direction.
        var previous = -1.0
        for (delta5m in listOf(0.0, 0.2, 0.4, 0.8, 1.2, 1.6)) {
            val now = PeakRiseEstimate.estimate(delta5m, 8.0)
            assertThat(now).isAtLeast(previous)
            previous = now
        }
        var last = 99.0
        for (bg in listOf(5.0, 7.0, 9.0, 11.0, 13.0, 16.0)) {
            val now = PeakRiseEstimate.estimate(1.0, bg)
            assertThat(now).isAtMost(last)
            last = now
        }
    }

    @Test
    fun theEstimateStaysInsideItsGuards() {
        // A runaway rise may not hand the dose chain an unbounded amount of work.
        assertThat(PeakRiseEstimate.estimate(9.0, 5.0)).isEqualTo(PeakRiseEstimate.MAX_RISE)
        // And at a high BG with a flat rise the floor must not disappear, or the prediction becomes the plain BG.
        assertThat(PeakRiseEstimate.estimate(0.0, 25.0)).isEqualTo(PeakRiseEstimate.MIN_RISE)
    }

    @Test
    fun halfWayGivesHalfTheStep() {
        val full = PeakRiseEstimate.estimate(1.3, 10.5)
        val half = PeakRiseEstimate.floorExtra(1.3, 10.5, 0.5)
        assertThat(half).isWithin(1e-9).of(PeakRiseEstimate.OLD_FLOOR_MMOL + 0.5 * (full - PeakRiseEstimate.OLD_FLOOR_MMOL))
        // At the top of the climb the blend goes the other way, towards less than the old floor.
        assertThat(PeakRiseEstimate.floorExtra(0.4, 12.7, 1.0)).isLessThan(PeakRiseEstimate.OLD_FLOOR_MMOL)
    }

    @Test
    fun badNumbersFallBackToTheOldFloorInsteadOfBreakingThePrediction() {
        assertThat(PeakRiseEstimate.estimate(Double.NaN, 8.0)).isEqualTo(PeakRiseEstimate.OLD_FLOOR_MMOL)
        assertThat(PeakRiseEstimate.estimate(0.5, Double.NaN)).isEqualTo(PeakRiseEstimate.OLD_FLOOR_MMOL)
        assertThat(PeakRiseEstimate.floorExtra(0.5, 8.0, Double.NaN)).isEqualTo(PeakRiseEstimate.OLD_FLOOR_MMOL)
        assertThat(PeakRiseEstimate.floorExtra(0.5, 8.0, 5.0))
            .isWithin(1e-9).of(PeakRiseEstimate.estimate(0.5, 8.0))
    }
}
