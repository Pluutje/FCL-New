package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NewMealResetTest {

    @Test
    fun fullWhenTheOldGatesAreMet() {
        // slope 3.3 and recentSlope 7.5 at low IOB: the old rule, so a full reset
        assertThat(NewMealReset.weight(slope = 3.3, recentSlope = 7.5, iobRatio = 0.26)).isEqualTo(1.0)
        assertThat(NewMealReset.weight(slope = 3.0, recentSlope = 4.0, iobRatio = 0.30)).isEqualTo(1.0)
    }

    @Test
    fun partialWhenOnlyTheFastSignalIsHigh() {
        // 3/12 16:35: slope 0.62, recentSlope 7.23
        val w1635 = NewMealReset.weight(slope = 0.62, recentSlope = 7.23, iobRatio = 0.18)
        assertThat(w1635).isWithin(0.02).of(0.5)
        // 3/12 16:40: slope 2.18, recentSlope 8.88
        val w1640 = NewMealReset.weight(slope = 2.18, recentSlope = 8.88, iobRatio = 0.18)
        assertThat(w1640).isWithin(0.03).of(0.8)
        assertThat(w1640).isGreaterThan(w1635)
    }

    @Test
    fun zeroWhenTheRiseIsNotThere() {
        assertThat(NewMealReset.weight(slope = 0.5, recentSlope = 1.0, iobRatio = 0.2)).isEqualTo(0.0)
        assertThat(NewMealReset.weight(slope = -1.5, recentSlope = 0.96, iobRatio = 0.2)).isEqualTo(0.0)
    }

    @Test
    fun highIobFadesTheWeightGradually() {
        val low = NewMealReset.weight(3.5, 8.0, 0.30)
        val mid = NewMealReset.weight(3.5, 8.0, 0.40)
        val high = NewMealReset.weight(3.5, 8.0, 0.50)
        assertThat(low).isEqualTo(1.0)
        assertThat(mid).isWithin(1e-9).of(0.5)
        assertThat(high).isEqualTo(0.0)
    }

    @Test
    fun noStepsInTheSlopes() {
        var previous = NewMealReset.weight(0.0, 6.0, 0.2)
        var slope = 0.0
        while (slope <= 4.0) {
            val w = NewMealReset.weight(slope, 6.0, 0.2)
            assertThat(w).isAtLeast(previous - 1e-9)
            // a small step of the input never gives a big step of the weight, until the old gates are met
            if (slope < 2.9) assertThat(w - previous).isLessThan(0.2)
            previous = w
            slope += 0.1
        }
    }

    @Test
    fun invalidInputGivesZero() {
        assertThat(NewMealReset.weight(Double.NaN, 5.0, 0.2)).isEqualTo(0.0)
        assertThat(NewMealReset.weight(2.0, Double.POSITIVE_INFINITY, 0.2)).isEqualTo(0.0)
    }

    @Test
    fun scaledCountNeverGrowsAndReachesZero() {
        assertThat(NewMealReset.scaledCount(7, 0.0)).isEqualTo(7)
        assertThat(NewMealReset.scaledCount(7, 0.5)).isEqualTo(3)
        assertThat(NewMealReset.scaledCount(7, 0.82)).isEqualTo(1)
        assertThat(NewMealReset.scaledCount(7, 1.0)).isEqualTo(0)
        assertThat(NewMealReset.scaledCount(0, 0.5)).isEqualTo(0)
    }

    @Test
    fun blendMovesTowardTheTarget() {
        assertThat(NewMealReset.blend(0.08, 1.0, 0.0)).isEqualTo(0.08)
        assertThat(NewMealReset.blend(0.08, 1.0, 0.5)).isWithin(1e-9).of(0.54)
        assertThat(NewMealReset.blend(0.08, 1.0, 1.0)).isEqualTo(1.0)
    }
}
