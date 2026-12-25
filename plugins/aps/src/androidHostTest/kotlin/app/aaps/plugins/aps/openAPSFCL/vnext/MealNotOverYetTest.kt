package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MealNotOverYetTest {

    private fun <T> aan(sterkte: Double = 1.0, block: () -> T): T {
        val before = MealNotOverYet.strength
        MealNotOverYet.strength = sterkte
        try {
            return block()
        } finally {
            MealNotOverYet.strength = before
        }
    }

    @Test
    fun itIsOffByDefault() {
        assertThat(MealNotOverYet.DEFAULT_STRENGTH).isEqualTo(0.0)
        assertThat(MealNotOverYet.strength).isEqualTo(MealNotOverYet.DEFAULT_STRENGTH)
        assertThat(MealNotOverYet.weight(7.4, 5.0)).isEqualTo(0.0)
        assertThat(MealNotOverYet.keepAlive(7.4, 5.0, 0.0)).isFalse()
    }

    @Test
    fun aBgStillWellOverTheStartHoldsTheClock() {
        aan {
            // The measured case: the BG sits a good mmol over where the meal started.
            assertThat(MealNotOverYet.weight(6.5, 5.0)).isGreaterThan(0.8)
            assertThat(MealNotOverYet.keepAlive(6.5, 5.0, 0.0)).isTrue()
            assertThat(MealNotOverYet.keepAlive(6.5, 5.0, 30.0)).isTrue()
            // Never past the cap.
            assertThat(MealNotOverYet.keepAlive(6.5, 5.0, MealNotOverYet.MAX_EXTRA_MIN)).isFalse()
            assertThat(MealNotOverYet.extraMinutes(6.5, 5.0)).isAtMost(MealNotOverYet.MAX_EXTRA_MIN)
        }
    }

    @Test
    fun aBgBackAtItsStartEndsTheMealAsBefore() {
        aan {
            assertThat(MealNotOverYet.weight(5.0, 5.0)).isEqualTo(0.0)
            assertThat(MealNotOverYet.weight(4.2, 5.0)).isEqualTo(0.0)
            assertThat(MealNotOverYet.keepAlive(5.0, 5.0, 0.0)).isFalse()
            // 20/12 07:57 itself: 0.5 over its start is under the ramp, so this one is NOT caught.
            assertThat(MealNotOverYet.keepAlive(5.9, 5.4, 0.0)).isFalse()
        }
    }

    @Test
    fun itFadesInInsteadOfSwitching() {
        aan {
            val laag = MealNotOverYet.extraMinutes(5.0 + MealNotOverYet.ABOVE_FROM, 5.0)
            val midden = MealNotOverYet.extraMinutes(5.0 + (MealNotOverYet.ABOVE_FROM + MealNotOverYet.ABOVE_TO) / 2, 5.0)
            val hoog = MealNotOverYet.extraMinutes(5.0 + MealNotOverYet.ABOVE_TO, 5.0)
            assertThat(laag).isWithin(1e-9).of(0.0)
            assertThat(midden).isGreaterThan(laag)
            assertThat(hoog).isGreaterThan(midden)
            assertThat(hoog).isWithin(1e-9).of(MealNotOverYet.MAX_EXTRA_MIN)
        }
    }

    @Test
    fun theStrengthScalesTheTimeAndWeirdNumbersHoldNothing() {
        aan(0.5) {
            assertThat(MealNotOverYet.extraMinutes(6.5, 5.0)).isWithin(1e-9).of(
                MealNotOverYet.MAX_EXTRA_MIN * 0.5 * MealNotOverYet.weight(6.5, 5.0) / 0.5
            )
        }
        aan {
            assertThat(MealNotOverYet.weight(Double.NaN, 5.0)).isEqualTo(0.0)
            assertThat(MealNotOverYet.weight(6.5, Double.NaN)).isEqualTo(0.0)
            assertThat(MealNotOverYet.keepAlive(6.5, 5.0, Double.NaN)).isFalse()
            assertThat(MealNotOverYet.keepAlive(6.5, 5.0, -5.0)).isFalse()
        }
    }
}
