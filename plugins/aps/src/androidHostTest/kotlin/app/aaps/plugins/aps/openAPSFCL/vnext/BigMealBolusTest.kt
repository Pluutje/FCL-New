package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class BigMealBolusTest {

    private val rising = 0.30
    private val peakRise = 0.35

    @Test
    fun aMealThatIsNotRunningBigIsNotFlagged() {
        for (rise in listOf(0.0, 0.5, BigMealBolus.RISE_START)) {
            assertThat(BigMealBolus.flag(rise, 10)).isEqualTo(0.0)
        }
    }

    @Test
    fun aBigMealIsFullyFlaggedWhileItIsYoung() {
        assertThat(BigMealBolus.flag(BigMealBolus.RISE_FULL, 0)).isWithin(1e-9).of(1.0)
        assertThat(BigMealBolus.flag(3.0, BigMealBolus.FULL_UNTIL_MIN.toInt())).isWithin(1e-9).of(1.0)
    }

    @Test
    fun theFlagIsClosedOnceTheMealIsNoLongerYoung() {
        assertThat(BigMealBolus.flag(3.0, BigMealBolus.GONE_AFTER_MIN.toInt())).isEqualTo(0.0)
        assertThat(BigMealBolus.flag(3.0, 120)).isEqualTo(0.0)
    }

    @Test
    fun theFlagOnlyGrowsWithTheRiseAndOnlyShrinksWithTheAge() {
        var previous = -1.0
        for (rise in listOf(0.0, 1.0, 1.2, 1.5, 1.8, 2.0, 5.0)) {
            val now = BigMealBolus.flag(rise, 10)
            assertThat(now).isAtLeast(previous); previous = now
        }
        previous = Double.MAX_VALUE
        for (age in listOf(0, 20, 30, 35, 40, 45, 90)) {
            val now = BigMealBolus.flag(3.0, age)
            assertThat(now).isAtMost(previous); previous = now
        }
    }

    @Test
    fun theFlagStaysBetweenZeroAndOne() {
        for (rise in listOf(-3.0, 0.0, 1.5, 9.0)) {
            for (age in listOf(-10, 0, 25, 44, 500)) {
                val f = BigMealBolus.flag(rise, age)
                assertThat(f).isAtLeast(0.0); assertThat(f).isAtMost(1.0)
            }
        }
        assertThat(BigMealBolus.flag(Double.NaN, 10)).isEqualTo(0.0)
    }

    @Test
    fun thePoolIsAShareOfTheMaxSmbAndNeverMore() {
        assertThat(BigMealBolus.poolU(2.0, 0.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.poolU(2.0, 0.5)).isWithin(1e-9).of(1.0)
        assertThat(BigMealBolus.poolU(2.0, 1.0)).isWithin(1e-9).of(2.0)
        // Even a slider beyond its range can never give more than one max SMB.
        assertThat(BigMealBolus.poolU(2.0, 3.0)).isWithin(1e-9).of(2.0)
        assertThat(BigMealBolus.poolU(-1.0, 1.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.poolU(Double.NaN, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun nothingIsReleasedWithEitherSliderAtZero() {
        assertThat(BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, 1.0, 0.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, 0.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun nothingIsReleasedWithAnEmptyPool() {
        assertThat(BigMealBolus.releaseU(0.0, rising, peakRise, 0.0, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(-1.0, rising, peakRise, 0.0, 1.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun aRisingBgReleasesSomethingAndNeverMoreThanIsLeft() {
        val left = 2.0
        val given = BigMealBolus.releaseU(left, rising, peakRise, 0.0, 1.0, 1.0)
        assertThat(given).isGreaterThan(0.0)
        assertThat(given).isAtMost(left)
    }

    @Test
    fun aFlatteningRiseClosesThePool() {
        // The rise now is far below the fastest rise of this meal, so the override rule gives nothing.
        assertThat(BigMealBolus.releaseU(2.0, 0.05, 0.60, 0.0, 1.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun aBgThatIsNotRisingGetsNothing() {
        assertThat(BigMealBolus.releaseU(2.0, 0.0, peakRise, 0.0, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, -0.2, peakRise, 0.0, 1.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun itOnlyGrowsWithTheStrengthAndWithTheFlag() {
        var previous = -1.0
        for (s in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val now = BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, 1.0, s)
            assertThat(now).isAtLeast(previous); previous = now
        }
        previous = -1.0
        for (f in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val now = BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, f, 1.0)
            assertThat(now).isAtLeast(previous); previous = now
        }
    }

    @Test
    fun halfStrengthReleasesHalfAsMuch() {
        val whole = BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, 1.0, 1.0)
        val half = BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, 1.0, 0.5)
        assertThat(half).isWithin(1e-9).of(whole / 2.0)
    }

    @Test
    fun aValueThatIsNotANumberReleasesNothing() {
        assertThat(BigMealBolus.releaseU(Double.NaN, rising, peakRise, 0.0, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, Double.NaN, 1.0)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, peakRise, 0.0, 1.0, Double.NaN)).isEqualTo(0.0)
    }
}
