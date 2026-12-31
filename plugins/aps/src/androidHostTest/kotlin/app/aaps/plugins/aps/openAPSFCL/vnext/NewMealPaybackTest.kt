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

    @Test
    fun aFlatBgHoldsNothingBack() {
        assertThat(NewMealPayback.riseHold(0.0)).isEqualTo(0.0)
        assertThat(NewMealPayback.riseHold(-0.3)).isEqualTo(0.0)
        assertThat(NewMealPayback.riseHold(NewMealPayback.HOLD_FROM_DELTA)).isEqualTo(0.0)
    }

    @Test
    fun aClearRiseHoldsEverythingBack() {
        assertThat(NewMealPayback.riseHold(NewMealPayback.HOLD_FULL_DELTA)).isEqualTo(1.0)
        assertThat(NewMealPayback.riseHold(0.41)).isEqualTo(1.0)
        assertThat(NewMealPayback.riseHold(Double.NaN)).isEqualTo(0.0)
    }

    @Test
    fun theHoldOnlyGrowsWithTheRise() {
        var vorige = -1.0
        for (delta in listOf(-0.1, 0.0, 0.05, 0.10, 0.15, 0.20, 0.25, 0.40)) {
            val h = NewMealPayback.riseHold(delta)
            assertThat(h).isAtLeast(vorige)
            vorige = h
        }
    }

    /** The case of 30/12/2026: a balance of 1.73 U and a rise of 0.41 mmol per 5 minutes. */
    @Test
    fun theRiseOfThatDayTakesNothingBack() {
        val r = NewMealPayback.payback(1.70, 1.73, 0.15, NewMealPayback.riseHold(0.41))
        assertThat(r.cutU).isEqualTo(0.0)
        assertThat(r.balanceAfterU).isEqualTo(1.73)
    }

    @Test
    fun aHalfwayRiseTakesBackAPart() {
        val vol = NewMealPayback.payback(2.0, 1.0, 0.0, 0.0).cutU
        val half = NewMealPayback.payback(2.0, 1.0, 0.0, 0.5).cutU
        assertThat(half).isWithin(1e-9).of(vol * 0.5)
    }

    @Test
    fun withoutAHoldNothingChanges() {
        for (dose in listOf(0.5, 2.0, 6.0)) {
            for (balance in listOf(0.1, 1.0, 4.0)) {
                val oud = NewMealPayback.payback(dose, balance, 0.15)
                val nieuw = NewMealPayback.payback(dose, balance, 0.15, 0.0)
                assertThat(nieuw.cutU).isEqualTo(oud.cutU)
                assertThat(nieuw.balanceAfterU).isEqualTo(oud.balanceAfterU)
            }
        }
    }

    @Test
    fun aHoldNeverTakesBackMoreThanNoHold() {
        for (hold in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            for (balance in listOf(0.2, 1.0, 3.0)) {
                val r = NewMealPayback.payback(2.0, balance, 0.15, hold)
                val geen = NewMealPayback.payback(2.0, balance, 0.15, 0.0)
                assertThat(r.cutU).isAtMost(geen.cutU + 1e-9)
                assertThat(r.balanceAfterU).isAtLeast(geen.balanceAfterU - 1e-9)
            }
        }
    }
}
