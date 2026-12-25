package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class BigMealEarlyPeakTest {

    @Test
    fun strengthZeroAddsNothing() {
        for (rise in listOf(0.0, 1.0, 1.5, 3.0)) {
            for (age in listOf(0, 10, 30, 60)) {
                assertThat(BigMealEarlyPeak.lift(rise, age, 0.0)).isEqualTo(0.0)
            }
        }
    }

    @Test
    fun aMealThatIsNotRunningBigGetsNothing() {
        for (rise in listOf(0.0, 0.4, 0.8, BigMealEarlyPeak.RISE_START)) {
            assertThat(BigMealEarlyPeak.lift(rise, 10, 1.0)).isEqualTo(0.0)
        }
    }

    @Test
    fun aBigMealEarlyGetsTheWholeMeasuredLift() {
        assertThat(BigMealEarlyPeak.lift(BigMealEarlyPeak.RISE_FULL, 10, 1.0))
            .isWithin(1e-9).of(BigMealEarlyPeak.MAX_LIFT_MMOL)
        assertThat(BigMealEarlyPeak.lift(3.5, 0, 1.0)).isWithin(1e-9).of(BigMealEarlyPeak.MAX_LIFT_MMOL)
    }

    @Test
    fun itIsGoneOnceTheMealIsNoLongerYoung() {
        assertThat(BigMealEarlyPeak.lift(3.0, BigMealEarlyPeak.GONE_AFTER_MIN.toInt(), 1.0)).isEqualTo(0.0)
        assertThat(BigMealEarlyPeak.lift(3.0, 60, 1.0)).isEqualTo(0.0)
        assertThat(BigMealEarlyPeak.lift(3.0, 180, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun itIsStillWholeAtTheEndOfItsFullWindow() {
        assertThat(BigMealEarlyPeak.lift(3.0, BigMealEarlyPeak.FULL_UNTIL_MIN.toInt(), 1.0))
            .isWithin(1e-9).of(BigMealEarlyPeak.MAX_LIFT_MMOL)
    }

    @Test
    fun itSlidesInWithTheRiseWithoutAStep() {
        var previous = 0.0
        var biggest = 0.0
        val step = (BigMealEarlyPeak.RISE_FULL - BigMealEarlyPeak.RISE_START) / 50.0
        var rise = BigMealEarlyPeak.RISE_START
        while (rise <= BigMealEarlyPeak.RISE_FULL) {
            val now = BigMealEarlyPeak.lift(rise, 10, 1.0)
            biggest = maxOf(biggest, now - previous)
            previous = now
            rise += step
        }
        assertThat(biggest).isLessThan(BigMealEarlyPeak.MAX_LIFT_MMOL / 10.0)
    }

    @Test
    fun itFadesOutWithTheAgeWithoutAStep() {
        var previous = BigMealEarlyPeak.lift(3.0, BigMealEarlyPeak.FULL_UNTIL_MIN.toInt(), 1.0)
        var biggest = 0.0
        for (age in BigMealEarlyPeak.FULL_UNTIL_MIN.toInt()..BigMealEarlyPeak.GONE_AFTER_MIN.toInt()) {
            val now = BigMealEarlyPeak.lift(3.0, age, 1.0)
            biggest = maxOf(biggest, previous - now)
            previous = now
        }
        assertThat(biggest).isLessThan(BigMealEarlyPeak.MAX_LIFT_MMOL / 5.0)
    }

    @Test
    fun itOnlyGrowsWithTheRiseAndWithTheStrength() {
        var previous = -1.0
        for (rise in listOf(0.0, 1.0, 1.2, 1.4, 1.6, 1.8, 2.0, 4.0)) {
            val now = BigMealEarlyPeak.lift(rise, 10, 1.0)
            assertThat(now).isAtLeast(previous)
            previous = now
        }
        previous = -1.0
        for (strength in listOf(0.0, 0.1, 0.5, 0.9, 1.0)) {
            val now = BigMealEarlyPeak.lift(2.0, 10, strength)
            assertThat(now).isAtLeast(previous)
            previous = now
        }
    }

    @Test
    fun itOnlyShrinksAsTheMealGetsOlder() {
        var previous = Double.MAX_VALUE
        for (age in listOf(0, 10, 20, 30, 35, 40, 45, 90)) {
            val now = BigMealEarlyPeak.lift(2.5, age, 1.0)
            assertThat(now).isAtMost(previous)
            previous = now
        }
    }

    @Test
    fun itNeverLowersAndNeverPassesWhatWasMeasured() {
        for (rise in listOf(-1.0, 0.0, 1.5, 2.0, 10.0)) {
            for (age in listOf(-5, 0, 25, 44, 1000)) {
                for (strength in listOf(0.0, 0.3, 1.0)) {
                    val lift = BigMealEarlyPeak.lift(rise, age, strength)
                    assertThat(lift).isAtLeast(0.0)
                    assertThat(lift).isAtMost(BigMealEarlyPeak.MAX_LIFT_MMOL)
                }
            }
        }
    }

    @Test
    fun halfStrengthGivesHalfTheLift() {
        assertThat(BigMealEarlyPeak.lift(3.0, 10, 0.5))
            .isWithin(1e-9).of(BigMealEarlyPeak.MAX_LIFT_MMOL / 2.0)
    }

    @Test
    fun aValueThatIsNotANumberAddsNothing() {
        assertThat(BigMealEarlyPeak.lift(Double.NaN, 10, 1.0)).isEqualTo(0.0)
        assertThat(BigMealEarlyPeak.lift(Double.POSITIVE_INFINITY, 10, 1.0)).isEqualTo(0.0)
        assertThat(BigMealEarlyPeak.lift(2.0, 10, Double.NaN)).isEqualTo(0.0)
    }

    @Test
    fun aStrengthOutsideItsRangeIsHeldInside() {
        assertThat(BigMealEarlyPeak.lift(3.0, 10, 4.0)).isWithin(1e-9).of(BigMealEarlyPeak.MAX_LIFT_MMOL)
        assertThat(BigMealEarlyPeak.lift(3.0, 10, -3.0)).isEqualTo(0.0)
    }
}
