package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class BigMealBolusTest {

    private val rising = 0.30
    private val hoogGenoeg = 8.0
    private val geenLage = 0.0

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
    fun theMeasuredThresholdSitsHalfwayTheFlag() {
        // 1.2 mmol is where the flag was measured to be right in 77 percent of the meals, so the card should
        // be meaningfully open there and not just a few percent. See the KDoc of RISE_START / RISE_FULL.
        val halfway = BigMealBolus.flag(1.2, 10)
        assertThat(halfway).isGreaterThan(0.35)
        assertThat(halfway).isLessThan(0.65)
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
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 0.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 0.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
    }

    @Test
    fun nothingIsReleasedWithAnEmptyPool() {
        assertThat(BigMealBolus.releaseU(0.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(-1.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
    }

    @Test
    fun aRisingBgReleasesSomethingAndNeverMoreThanIsLeft() {
        val left = 2.0
        val given = BigMealBolus.releaseU(left, rising, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)
        assertThat(given).isGreaterThan(0.0)
        assertThat(given).isAtMost(left)
    }

    @Test
    fun aBgThatBarelyMovesGetsNothing() {
        // Below the rise floor of the override rule nothing is given, however wide the flag stands open.
        assertThat(BigMealBolus.releaseU(2.0, 0.05, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
    }

    @Test
    fun aBgThatIsNotRisingGetsNothing() {
        assertThat(BigMealBolus.releaseU(2.0, 0.0, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, -0.2, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
    }

    @Test
    fun itOnlyGrowsWithTheStrengthAndWithTheFlag() {
        var previous = -1.0
        for (s in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val now = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, s, hoogGenoeg, geenLage)
            assertThat(now).isAtLeast(previous); previous = now
        }
        previous = -1.0
        for (f in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val now = BigMealBolus.releaseU(2.0, rising, 0.0, f, 1.0, hoogGenoeg, geenLage)
            assertThat(now).isAtLeast(previous); previous = now
        }
    }

    @Test
    fun halfStrengthReleasesHalfAsMuch() {
        val whole = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)
        val half = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 0.5, hoogGenoeg, geenLage)
        assertThat(half).isWithin(1e-9).of(whole / 2.0)
    }

    @Test
    fun aValueThatIsNotANumberReleasesNothing() {
        assertThat(BigMealBolus.releaseU(Double.NaN, rising, 0.0, 1.0, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, Double.NaN, 1.0, hoogGenoeg, geenLage)).isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, Double.NaN, hoogGenoeg, geenLage)).isEqualTo(0.0)
    }

    @Test
    fun aLowBgStopsTheCardTheWayTheGateWould() {
        // 26/12/2026: without this the card gave 0.089 U at a BG of 4.9 while the dose access was BLOCKED.
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, BigMealBolus.BG_NONE_MMOL, geenLage))
            .isEqualTo(0.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, 3.5, geenLage)).isEqualTo(0.0)
        val heel = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, BigMealBolus.BG_FULL_MMOL, geenLage)
        val half = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, 4.9, geenLage)
        assertThat(half).isGreaterThan(0.0)
        assertThat(half).isLessThan(heel)
    }

    @Test
    fun theLowBgWeightOnlyGrowsWithTheBg() {
        var previous = -1.0
        for (bg in listOf(3.0, 4.4, 4.6, 4.9, 5.2, 5.4, 9.0)) {
            val now = BigMealBolus.lowBgWeight(bg)
            assertThat(now).isAtLeast(previous)
            assertThat(now).isAtMost(1.0)
            previous = now
        }
        assertThat(BigMealBolus.lowBgWeight(Double.NaN)).isEqualTo(0.0)
    }

    @Test
    fun aRecentLowScalesTheCardDownAndFullSeverityStopsIt() {
        val heel = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, 0.0)
        val half = BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, 0.5)
        assertThat(half).isWithin(1e-9).of(heel / 2.0)
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, 1.0)).isEqualTo(0.0)
        // A severity that is not a number is treated as the deepest low, not as none.
        assertThat(BigMealBolus.releaseU(2.0, rising, 0.0, 1.0, 1.0, hoogGenoeg, Double.NaN)).isEqualTo(0.0)
    }

    @Test
    fun aRiseThatHasSlowedFromItsPeakStillGetsSomething() {
        // 27/12/2026, tester log: the fastest rise of the meal was 0.98 per five minutes, and by the time the flag
        // opened the rise was 0.27 while the BG went on from 7.7 to 9.4. The card has to act there.
        val traag = BigMealBolus.releaseU(0.88, 0.27, 0.0, 1.0, 0.5, 7.7, 0.0)
        assertThat(traag).isGreaterThan(0.0)
        // And a faster rise still gets more than a slow one.
        val snel = BigMealBolus.releaseU(0.88, 0.35, 0.0, 1.0, 0.5, 7.7, 0.0)
        assertThat(snel).isGreaterThan(traag)
    }
}
