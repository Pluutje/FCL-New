package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FirstCommitExtraTest {

    private val maxSmb = 3.0
    private fun step(
        state: FirstCommitExtra.State?, episode: Long, now: Long, strength: Double, dose: Double, iobRoom: Double = 10.0,
        iob: Double = 0.0, rise: Double = 1.0, delta: Double = 0.0
    ) = FirstCommitExtra.step(state, episode, now, strength, { maxSmb }, { iobRoom }, dose, iob, rise, delta)

    @Test
    fun strengthZeroChangesNothing() {
        val r = step(null, 1L, 0L, 0.0, 2.0)
        assertThat(r.doseU).isEqualTo(2.0)
        assertThat(r.extraU).isEqualTo(0.0)
        assertThat(r.state).isNull()
    }

    @Test
    fun smallDoseIsNoCommit() {
        val r = step(null, 1L, 0L, 0.3, 0.8)
        assertThat(r.doseU).isEqualTo(0.8)
        assertThat(r.state).isNull()
    }

    @Test
    fun noEpisodeGivesNoExtra() {
        assertThat(step(null, -1L, 0L, 0.3, 1.5).doseU).isEqualTo(1.5)
    }

    @Test
    fun firstCommitGetsShareOfMaxSmb() {
        val r = step(null, 1L, 0L, 0.3, 1.5)
        assertThat(r.extraU).isWithin(1e-9).of(0.9)
        assertThat(r.doseU).isWithin(1e-9).of(2.4)
        assertThat(r.state!!.partsLeft).isEqualTo(3)
        assertThat(r.state!!.partU).isWithin(1e-9).of(0.9 * 0.5 / 3)
    }

    @Test
    fun totalNeverAboveMaxSmbOrIobRoom() {
        assertThat(step(null, 1L, 0L, 0.5, 2.5).doseU).isWithin(1e-9).of(3.0)
        assertThat(step(null, 1L, 0L, 0.5, 3.0).extraU).isEqualTo(0.0)
        assertThat(step(null, 1L, 0L, 0.5, 1.5, iobRoom = 0.4).extraU).isWithin(1e-9).of(0.4)
        assertThat(step(null, 1L, 0L, 0.5, 1.5, iobRoom = 0.0).extraU).isEqualTo(0.0)
    }

    @Test
    fun strengthAboveHalfCountsAsHalf() {
        assertThat(FirstCommitExtra.extraU(0.9, 3.0, 1.0, 10.0)).isWithin(1e-9).of(1.5)
    }

    @Test
    fun paybackSkipsOneCycleThenThreeEqualParts() {
        var r = step(null, 1L, 0L, 0.3, 1.5)
        val part = r.state!!.partU
        // cycle after the commit: nothing, whatever the dose
        r = step(r.state, 1L, 300_000L, 0.3, 1.0)
        assertThat(r.doseU).isEqualTo(1.0)
        assertThat(r.paybackU).isEqualTo(0.0)
        // next three cycles: one part each, big or small dose
        val doses = listOf(1.0, 0.05, 2.0)
        val expectedCut = listOf(part, 0.05, part)
        for (k in 0..2) {
            r = step(r.state, 1L, 600_000L + k * 300_000L, 0.3, doses[k])
            assertThat(r.paybackU).isWithin(1e-9).of(expectedCut[k])
            assertThat(r.doseU).isWithin(1e-9).of(doses[k] - expectedCut[k])
        }
        assertThat(r.state!!.partsLeft).isEqualTo(0)
        // afterwards nothing more is taken off, and no second extra dose in the same episode
        r = step(r.state, 1L, 2_000_000L, 0.3, 1.5)
        assertThat(r.paybackU).isEqualTo(0.0)
        assertThat(r.extraU).isEqualTo(0.0)
    }

    @Test
    fun noNewExtraWhilePaybackIsOpenAndNewEpisodeCanGetOneLater() {
        var r = step(null, 1L, 0L, 0.3, 1.5)
        r = step(r.state, 2L, 300_000L, 0.3, 1.5) // skip cycle, new episode id: still no extra
        assertThat(r.extraU).isEqualTo(0.0)
        // payback ends, then the new episode gets its extra dose
        for (k in 0..2) r = step(r.state, 2L, 600_000L + k * 300_000L, 0.3, 0.0)
        r = step(r.state, 2L, 2_000_000L, 0.3, 1.5)
        assertThat(r.extraU).isGreaterThan(0.0)
    }

    @Test
    fun openPaybackExpires() {
        var r = step(null, 1L, 0L, 0.3, 1.5)
        r = step(r.state, 1L, (FirstCommitExtra.PENDING_MAX_MIN + 1) * 60_000L, 0.3, 1.0)
        assertThat(r.paybackU).isEqualTo(0.0)
        assertThat(r.state!!.partsLeft).isEqualTo(0)
    }

    @Test
    fun theTotalPaybackIsTheChosenShareOfTheExtraDose() {
        for (share in listOf(0.25, 0.5, 0.75)) {
            val first = FirstCommitExtra.step(null, 1L, 0L, 0.3, { maxSmb }, { 10.0 }, 1.5, paybackShare = share)
            val total = first.state!!.partU * FirstCommitExtra.PARTS
            assertThat(total).isWithin(1e-9).of(first.extraU * share)
        }
    }

    @Test
    fun withoutAShareTheDefaultHalfIsUsed() {
        val r = step(null, 1L, 0L, 0.3, 1.5)
        assertThat(r.state!!.partU * FirstCommitExtra.PARTS).isWithin(1e-9).of(r.extraU * FirstCommitExtra.PAYBACK_SHARE)
    }

    @Test
    fun paybackNeverMakesDoseNegative() {
        var r = step(null, 1L, 0L, 0.5, 1.5)
        r = step(r.state, 1L, 300_000L, 0.5, 0.0)
        r = step(r.state, 1L, 600_000L, 0.5, 0.0)
        assertThat(r.doseU).isEqualTo(0.0)
        assertThat(r.paybackU).isEqualTo(0.0)
    }

    // 14/12/2026: the extra dose of 0.93 U on a third dose in 10 minutes, with 1.5 U on board and a BG that rose 0.11 mmol/L.

    @Test
    fun hardlyRisenBgGivesNoExtraDose() {
        val r = step(null, 1L, 0L, 0.3, 1.2, rise = 0.11)
        assertThat(r.extraU).isLessThan(0.01)
    }

    @Test
    fun extraDoseFadesInSmoothlyWithTheRise() {
        val w = listOf(0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.8).map { FirstCommitExtra.riseWeight(it) }
        assertThat(w[0]).isEqualTo(0.0)
        assertThat(w[1]).isEqualTo(0.0)
        for (i in 1 until w.size) assertThat(w[i]).isAtLeast(w[i - 1])
        assertThat(w[3]).isWithin(1e-9).of(0.5)
        assertThat(w[5]).isEqualTo(1.0)
        assertThat(w[6]).isEqualTo(1.0)
    }

    @Test
    fun halfRiseGivesHalfTheExtraDose() {
        // 0.3 mmol/L is in the middle of the fade (0.1 to 0.5): half of 0.3 x 3.0 U
        assertThat(step(null, 1L, 0L, 0.3, 1.2, rise = 0.3).extraU).isWithin(1e-9).of(0.45)
    }

    @Test
    fun insulinOnBoardCountsForTheLimitOfTheMaxSmb() {
        // IOB 1.5 + dose 1.2 = 2.7 of 3.0: only 0.3 U room, although 0.3 x 3.0 = 0.9 U was wanted
        assertThat(step(null, 1L, 0L, 0.3, 1.2, iob = 1.5).extraU).isWithin(1e-9).of(0.3)
    }

    @Test
    fun noExtraDoseWhenIobAndDoseAreAlreadyOverTheMaxSmb() {
        assertThat(step(null, 1L, 0L, 0.3, 1.8, iob = 2.5).extraU).isEqualTo(0.0)
    }

    @Test
    fun aRealMealWithLittleIobKeepsItsFullExtraDose() {
        // 14/12 07:20 case: IOB 0.27, dose 1.88, rise 0.89, 20 percent of 3.1 U
        val r = FirstCommitExtra.extraU(0.2, 3.1, 1.88, 10.0, iobU = 0.27, riseMmol = 0.89)
        assertThat(r).isWithin(1e-9).of(0.62)
    }

    @Test
    fun highAboveTargetNeedsASmallerRise() {
        // BG 10: 4.6 above target, so the needed rise is half. A rise of 0.3 is then the full size (normally half of it).
        assertThat(FirstCommitExtra.riseWeight(0.3, deltaTargetMmol = 4.6)).isWithin(1e-9).of(1.0)
        assertThat(FirstCommitExtra.riseWeight(0.3, deltaTargetMmol = 0.5)).isWithin(1e-9).of(0.5)
    }

    @Test
    fun theNeededRiseGetsSmallerSmoothlyWithTheHeight() {
        val w = listOf(0.0, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0).map { FirstCommitExtra.riseWeight(0.2, deltaTargetMmol = it) }
        for (i in 1 until w.size) assertThat(w[i]).isAtLeast(w[i - 1])
        assertThat(w[0]).isWithin(1e-9).of(FirstCommitExtra.riseWeight(0.2))
        // From 4.0 above target the needed rise does not get smaller any more
        assertThat(w.last()).isWithin(1e-9).of(w[5])
    }

    @Test
    fun aFlatBgHighAboveTargetStillGetsNoExtraDose() {
        assertThat(FirstCommitExtra.riseWeight(0.0, deltaTargetMmol = 6.0)).isEqualTo(0.0)
        assertThat(step(null, 1L, 0L, 0.3, 1.2, rise = 0.0, delta = 6.0).extraU).isEqualTo(0.0)
    }

    @Test
    fun the21_42CaseStillGetsAlmostNothingAtItsHeight() {
        // 1.93 above target, rise 0.11
        assertThat(FirstCommitExtra.riseWeight(0.11, deltaTargetMmol = 1.93)).isLessThan(0.05)
    }
}
