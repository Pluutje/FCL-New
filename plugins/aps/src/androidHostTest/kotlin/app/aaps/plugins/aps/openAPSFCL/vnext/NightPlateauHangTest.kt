package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NightPlateauHangTest {

    @Test
    fun `the shortfall is the expected fall minus the real fall`() {
        // IOB went from 5.0 to 2.0 and 1.0 U was given: 4.0 U acted, ISF 3.0 gives 12 mmol/L. The BG fell 1.0.
        val s = NightPlateau.shortfall(bgThen = 10.0, bgNow = 9.0, iobThen = 5.0, iobNow = 2.0, givenSinceU = 1.0, isf = 3.0)
        assertThat(s).isWithin(1e-9).of(11.0)
    }

    @Test
    fun `a BG that fell as expected gives no shortfall`() {
        val s = NightPlateau.shortfall(bgThen = 12.0, bgNow = 9.0, iobThen = 3.0, iobNow = 2.0, givenSinceU = 0.0, isf = 3.0)
        assertThat(s).isWithin(1e-9).of(0.0)
    }

    @Test
    fun `an IOB that went up without a dose does not count as negative insulin`() {
        // A wrong IOB reading must not make a big shortfall. Absorbed insulin is never below 0.
        val s = NightPlateau.shortfall(bgThen = 9.0, bgNow = 9.5, iobThen = 1.0, iobNow = 3.0, givenSinceU = 0.0, isf = 3.0)
        assertThat(s).isWithin(1e-9).of(0.5)
    }

    @Test
    fun `unknown values give no shortfall`() {
        assertThat(NightPlateau.shortfall(Double.NaN, 9.0, 1.0, 1.0, 0.0, 3.0)).isEqualTo(0.0)
        assertThat(NightPlateau.shortfall(9.0, 9.0, 1.0, 1.0, 0.0, 0.0)).isEqualTo(0.0)
    }

    @Test
    fun `the hang factor is gradual in all three parts`() {
        // Each part alone at the start, in the middle and at the end of its ramp.
        var previous = -1.0
        for (shortfall in listOf(0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 4.0)) {
            val f = NightPlateau.hangFactor(shortfall, lowestDevMmol = 4.0, rise45 = 0.0)
            assertThat(f).isAtLeast(previous)
            previous = f
        }
        assertThat(NightPlateau.hangFactor(1.0, 4.0, 0.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangFactor(3.0, 4.0, 0.0)).isWithin(1e-9).of(1.0)
        val mid = NightPlateau.hangFactor(2.0, 4.0, 0.0)
        assertThat(mid).isGreaterThan(0.0)
        assertThat(mid).isLessThan(1.0)
    }

    @Test
    fun `the BG must have been high for the whole hour`() {
        assertThat(NightPlateau.hangFactor(10.0, lowestDevMmol = 1.0, rise45 = 0.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangFactor(10.0, lowestDevMmol = 3.0, rise45 = 0.0)).isWithin(1e-9).of(1.0)
        assertThat(NightPlateau.hangFactor(10.0, lowestDevMmol = 2.2, rise45 = 0.0)).isGreaterThan(0.0)
        assertThat(NightPlateau.hangFactor(10.0, lowestDevMmol = 2.2, rise45 = 0.0)).isLessThan(1.0)
    }

    @Test
    fun `a BG that is rising fast switches the part off, so a meal that runs is left alone`() {
        assertThat(NightPlateau.hangFactor(10.0, 4.0, rise45 = 0.4)).isWithin(1e-9).of(1.0)
        assertThat(NightPlateau.hangFactor(10.0, 4.0, rise45 = 1.0)).isGreaterThan(0.0)
        assertThat(NightPlateau.hangFactor(10.0, 4.0, rise45 = 1.0)).isLessThan(1.0)
        assertThat(NightPlateau.hangFactor(10.0, 4.0, rise45 = 1.6)).isEqualTo(0.0)
    }

    @Test
    fun `the scale of the simulation can switch the part off`() {
        val old = NightPlateau.hangScale
        try {
            NightPlateau.hangScale = 0.0
            assertThat(NightPlateau.hangFactor(10.0, 4.0, 0.0)).isEqualTo(0.0)
        } finally {
            NightPlateau.hangScale = old
        }
    }

    @Test
    fun `the extra share follows the slider, the quality, the weight and the factor`() {
        assertThat(NightPlateau.hangShare(0.0, 1.0, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangShare(1.0, 1.0, 1.0, 1.0)).isWithin(1e-9).of(NightPlateau.HANG_MAX_SHARE)
        assertThat(NightPlateau.hangShare(0.75, 0.7, 1.0, 1.0)).isWithin(1e-9).of(0.75 * 0.7 * NightPlateau.HANG_MAX_SHARE)
        assertThat(NightPlateau.hangShare(1.0, 1.0, 0.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangShare(1.0, 1.0, 1.0, 0.0)).isEqualTo(0.0)
    }

    @Test
    fun `the hourly budget follows the excess BG`() {
        // 4.5 mmol/L above target at ISF 3.0 needs 1.5 U, the budget is 1.5 times that.
        assertThat(NightPlateau.hangBudgetU(9.9, 5.4, 3.0)).isWithin(1e-9).of(1.5 * 1.5)
        assertThat(NightPlateau.hangBudgetU(5.0, 5.4, 3.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangBudgetU(9.9, 5.4, 0.0)).isEqualTo(0.0)
    }

    @Test
    fun `the release without a hang is the same as before`() {
        val old = NightPlateau.extraRelease(1.0, 0.0, 0.375, 0.7, 1.0)
        val r = NightPlateau.extraReleaseWithHang(1.0, 0.0, 0.375, 0.7, 1.0, hangShare = 0.0, budgetLeftU = 5.0)
        assertThat(r.baseU).isWithin(1e-12).of(old)
        assertThat(r.hangU).isEqualTo(0.0)
    }

    @Test
    fun `the hang part is limited by the budget`() {
        val r = NightPlateau.extraReleaseWithHang(2.0, 0.0, 0.375, 0.7, 1.0, hangShare = 0.5, budgetLeftU = 0.2)
        assertThat(r.hangU).isWithin(1e-12).of(0.2)
        val noBudget = NightPlateau.extraReleaseWithHang(2.0, 0.0, 0.375, 0.7, 1.0, hangShare = 0.5, budgetLeftU = -1.0)
        assertThat(noBudget.hangU).isEqualTo(0.0)
    }

    @Test
    fun `together never more than the cut`() {
        val r = NightPlateau.extraReleaseWithHang(1.0, 0.0, 0.5, 1.0, 1.0, hangShare = 0.9, budgetLeftU = 10.0)
        assertThat(r.totalU).isAtMost(1.0 + 1e-12)
    }

    @Test
    fun `the own dose is a share of the need and fades with the slider the factor and the weight`() {
        // 4.3 mmol/L above target at ISF 3.0 needs about 1.43 U.
        val need = (9.7 - 5.4) / 3.0
        assertThat(NightPlateau.hangDose(0.2, 1.0, 1.0, 1.0, 9.7, 5.4, 3.0)).isWithin(1e-9).of(0.2 * need)
        assertThat(NightPlateau.hangDose(0.2, 0.75, 1.0, 1.0, 9.7, 5.4, 3.0)).isWithin(1e-9).of(0.2 * 0.75 * need)
        assertThat(NightPlateau.hangDose(0.2, 1.0, 0.5, 1.0, 9.7, 5.4, 3.0)).isWithin(1e-9).of(0.2 * 0.5 * need)
        assertThat(NightPlateau.hangDose(0.2, 1.0, 1.0, 0.0, 9.7, 5.4, 3.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangDose(0.2, 0.0, 1.0, 1.0, 9.7, 5.4, 3.0)).isEqualTo(0.0)
    }

    @Test
    fun `the own dose is off at fraction zero, below target and without an ISF`() {
        assertThat(NightPlateau.hangDose(0.0, 1.0, 1.0, 1.0, 9.7, 5.4, 3.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangDose(0.2, 1.0, 1.0, 1.0, 5.0, 5.4, 3.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangDose(0.2, 1.0, 1.0, 1.0, 9.7, 5.4, 0.0)).isEqualTo(0.0)
        assertThat(NightPlateau.hangDose(0.2, 1.0, 1.0, 1.0, Double.NaN, 5.4, 3.0)).isEqualTo(0.0)
    }

    @Test
    fun `a safety layer switches both parts off`() {
        val r = NightPlateau.extraReleaseWithHang(1.0, safetyCutU = 0.3, strength = 0.5, quality = 1.0, weight = 1.0,
                                                  hangShare = 0.5, budgetLeftU = 5.0)
        assertThat(r.totalU).isEqualTo(0.0)
    }
}
