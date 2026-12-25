package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class EarlyDecayFloorTest {

    @Test
    fun theFloorIsWholeAtTheStartOfAMeal() {
        assertThat(EarlyDecayFloor.floor(0.0)).isWithin(1e-9).of(EarlyDecayFloor.DEFAULT_FLOOR)
        assertThat(EarlyDecayFloor.floor(10.0)).isWithin(1e-9).of(EarlyDecayFloor.DEFAULT_FLOOR)
        assertThat(EarlyDecayFloor.floor(EarlyDecayFloor.FULL_MIN)).isWithin(1e-9).of(EarlyDecayFloor.DEFAULT_FLOOR)
    }

    @Test
    fun theEveningOf20December() {
        // That evening the existing floor stood at 0.43 fifteen minutes into the meal and at 0.24 at twenty-five
        // minutes. At the default of 0.30 this card is BELOW the first one, so there it changes nothing, and it lifts
        // the second one only a little. This test records that, so nobody reads the card as a fix for that meal.
        assertThat(EarlyDecayFloor.floor(15.0)).isLessThan(0.43)
        assertThat(EarlyDecayFloor.floor(25.0)).isGreaterThan(0.24)
        assertThat(EarlyDecayFloor.floor(25.0)).isWithin(0.005).of(0.269)
    }

    @Test
    fun itFadesOutWithTheAgeOfTheMeal() {
        assertThat(EarlyDecayFloor.floor(EarlyDecayFloor.ZERO_MIN)).isEqualTo(0.0)
        assertThat(EarlyDecayFloor.floor(60.0)).isEqualTo(0.0)
        assertThat(EarlyDecayFloor.floor(180.0)).isEqualTo(0.0)
        val halfway = EarlyDecayFloor.floor((EarlyDecayFloor.FULL_MIN + EarlyDecayFloor.ZERO_MIN) / 2.0)
        assertThat(halfway).isWithin(0.02).of(EarlyDecayFloor.DEFAULT_FLOOR / 2.0)
        // no step anywhere
        var previous = EarlyDecayFloor.floor(0.0)
        var m = 0.0
        while (m <= 60.0) {
            val f = EarlyDecayFloor.floor(m)
            assertThat(f).isAtMost(previous + 1e-12)
            assertThat(previous - f).isLessThan(0.03)
            previous = f
            m += 0.5
        }
    }

    @Test
    fun theLevelCanBeTurnedOffAndTuned() {
        val before = EarlyDecayFloor.floorLevel
        try {
            EarlyDecayFloor.floorLevel = 0.0
            assertThat(EarlyDecayFloor.floor(0.0)).isEqualTo(0.0)
            assertThat(EarlyDecayFloor.floor(10.0)).isEqualTo(0.0)
            EarlyDecayFloor.floorLevel = 0.70
            assertThat(EarlyDecayFloor.floor(10.0)).isWithin(1e-9).of(0.70)
            EarlyDecayFloor.floorLevel = 2.0
            assertThat(EarlyDecayFloor.floor(10.0)).isEqualTo(1.0)
        } finally {
            EarlyDecayFloor.floorLevel = before
        }
    }

    /** The floor after the turn is off by default, so nothing changes until it is switched on. */
    @Test
    fun theFloorAfterTheTurnIsOffByDefault() {
        assertThat(EarlyDecayFloor.DEFAULT_AFTER_TURN).isEqualTo(0.0)
        assertThat(EarlyDecayFloor.afterTurnStrength).isEqualTo(EarlyDecayFloor.DEFAULT_AFTER_TURN)
        assertThat(EarlyDecayFloor.afterTurn(0.08, 30.0)).isEqualTo(0.08)
    }

    @Test
    fun theRealCaseOf23December() {
        val before = EarlyDecayFloor.afterTurnStrength
        try {
            EarlyDecayFloor.afterTurnStrength = 1.0
            // 23/12 18:59: floor lifted the decay to 0.19, the turn cut put it back to 0.08, meal 30 minutes old.
            val lifted = EarlyDecayFloor.afterTurn(0.08, 30.0)
            assertThat(lifted).isWithin(0.005).of(EarlyDecayFloor.floor(30.0))
            assertThat(lifted).isGreaterThan(0.18)
            // Half strength gives half the way back.
            EarlyDecayFloor.afterTurnStrength = 0.5
            assertThat(EarlyDecayFloor.afterTurn(0.08, 30.0)).isWithin(1e-9).of(0.08 + (lifted - 0.08) * 0.5)
        } finally {
            EarlyDecayFloor.afterTurnStrength = before
        }
    }

    @Test
    fun itNeverLowersAndLetsAnOldMealAlone() {
        val before = EarlyDecayFloor.afterTurnStrength
        try {
            EarlyDecayFloor.afterTurnStrength = 1.0
            // Already above the floor: untouched.
            assertThat(EarlyDecayFloor.afterTurn(0.90, 25.0)).isEqualTo(0.90)
            // Older than ZERO_MIN: no floor left, so untouched however low the decay is.
            assertThat(EarlyDecayFloor.afterTurn(0.04, EarlyDecayFloor.ZERO_MIN)).isEqualTo(0.04)
            assertThat(EarlyDecayFloor.afterTurn(0.04, 90.0)).isEqualTo(0.04)
            // And it fades out between FULL_MIN and ZERO_MIN instead of stopping at once.
            val young = EarlyDecayFloor.afterTurn(0.04, EarlyDecayFloor.FULL_MIN)
            val middle = EarlyDecayFloor.afterTurn(0.04, (EarlyDecayFloor.FULL_MIN + EarlyDecayFloor.ZERO_MIN) / 2.0)
            assertThat(young).isGreaterThan(middle)
            assertThat(middle).isGreaterThan(0.04)
            assertThat(EarlyDecayFloor.afterTurn(Double.NaN, 25.0)).isNaN()
        } finally {
            EarlyDecayFloor.afterTurnStrength = before
        }
    }

    @Test
    fun weirdNumbersGiveNoFloor() {
        assertThat(EarlyDecayFloor.floor(Double.NaN)).isEqualTo(0.0)
        assertThat(EarlyDecayFloor.floor(-5.0)).isEqualTo(0.0)
        assertThat(EarlyDecayFloor.ageWeight(Double.NaN)).isEqualTo(0.0)
    }
}
