package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NewMealPaybackTest {

    @Test
    fun noAdvanceWhenTheOldRuleWouldHaveFiredToo() {
        assertThat(NewMealPayback.advanceShare(0.08, 1.0, oldRuleMet = true)).isEqualTo(0.0)
    }

    @Test
    fun advanceIsTheShareTheOldDecayWouldHaveCut() {
        // 16:35 on 3/12: decay 0.08 before, 0.54 after the partial reset
        assertThat(NewMealPayback.advanceShare(0.08, 0.54, oldRuleMet = false)).isWithin(0.01).of(0.85)
        assertThat(NewMealPayback.advanceShare(0.5, 1.0, oldRuleMet = false)).isWithin(1e-9).of(0.5)
    }

    @Test
    fun noAdvanceWhenTheDecayDidNotRise() {
        assertThat(NewMealPayback.advanceShare(0.6, 0.6, oldRuleMet = false)).isEqualTo(0.0)
        assertThat(NewMealPayback.advanceShare(0.6, 0.3, oldRuleMet = false)).isEqualTo(0.0)
        assertThat(NewMealPayback.advanceShare(Double.NaN, 0.5, oldRuleMet = false)).isEqualTo(0.0)
    }

    @Test
    fun paybackWithNoExtraTakesBackExactlyTheBalance() {
        val r = NewMealPayback.payback(doseU = 3.11, balanceU = 1.67, extra = 0.0)
        assertThat(r.cutU).isWithin(1e-9).of(1.67)
        assertThat(r.balanceAfterU).isWithin(1e-9).of(0.0)
    }

    @Test
    fun paybackWithExtraTakesBackMoreAndEmptiesTheBalance() {
        val r = NewMealPayback.payback(doseU = 3.11, balanceU = 1.67, extra = 0.15)
        assertThat(r.cutU).isWithin(1e-9).of(1.67 * 1.15)
        assertThat(r.balanceAfterU).isWithin(1e-9).of(0.0)
    }

    @Test
    fun paybackNeverTakesMoreThanTheFloorAllows() {
        val r = NewMealPayback.payback(doseU = 1.0, balanceU = 5.0, extra = 0.5)
        assertThat(r.cutU).isWithin(1e-9).of(0.9)
        // balance goes down by cut / 1.5
        assertThat(r.balanceAfterU).isWithin(1e-9).of(5.0 - 0.9 / 1.5)
    }

    @Test
    fun totalIsLowerByTheExtraShareOfTheAdvance() {
        // advance 1.67 U given early, later dose 3.11 U: total with payback = 3.11 - cut + advance
        val advance = 1.67
        for (extra in listOf(0.0, 0.15, 0.5)) {
            val r = NewMealPayback.payback(3.11, advance, extra)
            val netChange = advance - r.cutU
            assertThat(netChange).isWithin(1e-9).of(-extra * advance)
        }
    }

    @Test
    fun nothingToTakeBackGivesNoCut() {
        assertThat(NewMealPayback.payback(0.0, 1.0, 0.15).cutU).isEqualTo(0.0)
        assertThat(NewMealPayback.payback(1.0, 0.0, 0.15).cutU).isEqualTo(0.0)
        assertThat(NewMealPayback.payback(1.0, -2.0, 0.15).balanceAfterU).isEqualTo(0.0)
    }

    @Test
    fun paybackOnlyLowersTheDose() {
        for (dose in listOf(0.05, 0.5, 2.0, 6.0)) {
            for (balance in listOf(0.1, 1.0, 4.0)) {
                val r = NewMealPayback.payback(dose, balance, 0.3)
                assertThat(r.cutU).isAtLeast(0.0)
                assertThat(r.cutU).isAtMost(dose * 0.9 + 1e-9)
            }
        }
    }
}
