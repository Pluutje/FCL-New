package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NightPlateauWeightsTest {

    private val cuts = mapOf(
        "PERSIST" to 0.4, "PEAK_SUPPRESSION" to 0.2, "FALLBACK_TURN_VETO" to 0.3, "COMMIT_DECAY_ANCHOR_CAPS" to 1.0, "IOB_STEP_BRAKE" to 0.5
    )

    @Test
    fun `the default weights count the old three brakes and the fallback veto in a normal cycle`() {
        val w = NightPlateau.LAYER_DEFAULT_WEIGHTS
        val expected = (NightPlateau.PLATEAU_LAYERS + "FALLBACK_TURN_VETO").sumOf { cuts[it] ?: 0.0 }
        assertThat(NightPlateau.weightedCut(cuts, w, commitCycle = false)).isWithin(1e-9).of(expected)
    }

    @Test
    fun `in a commit cycle only the commit brake counts`() {
        assertThat(NightPlateau.weightedCut(cuts, NightPlateau.LAYER_DEFAULT_WEIGHTS, commitCycle = true)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun `a weight scales the cut of that brake only`() {
        val w = NightPlateau.LAYER_DEFAULT_WEIGHTS + mapOf("FALLBACK_TURN_VETO" to 0.5)
        val base = NightPlateau.weightedCut(cuts, NightPlateau.LAYER_DEFAULT_WEIGHTS, false)
        assertThat(NightPlateau.weightedCut(cuts, w, false)).isWithin(1e-9).of(base - 0.15)
    }

    @Test
    fun `the commit brake counts only in a commit cycle`() {
        val w = NightPlateau.LAYER_DEFAULT_WEIGHTS
        assertThat(NightPlateau.weightedCut(cuts, w, true)).isWithin(1e-9).of(1.0)
        val normal = NightPlateau.weightedCut(cuts, w, false)
        assertThat(normal).isWithin(1e-9).of(0.9)
    }

    @Test
    fun `a weight outside 0 to 1 is held inside`() {
        val w = NightPlateau.LAYER_DEFAULT_WEIGHTS + mapOf("PERSIST" to 5.0)
        assertThat(NightPlateau.weightedCut(cuts, w, false)).isWithin(1e-9).of(0.9)
    }

    @Test
    fun `brakes outside the list are never released`() {
        val only = mapOf("IOB_STEP_BRAKE" to 3.0)
        assertThat(NightPlateau.weightedCut(only, NightPlateau.LAYER_DEFAULT_WEIGHTS, false)).isEqualTo(0.0)
    }

    @Test
    fun `the slider factor becomes a share of at most MAX_SHARE`() {
        assertThat(NightPlateau.effectiveStrength(0.0)).isEqualTo(0.0)
        assertThat(NightPlateau.effectiveStrength(1.0)).isEqualTo(NightPlateau.MAX_SHARE)
        assertThat(NightPlateau.effectiveStrength(0.5)).isWithin(1e-9).of(NightPlateau.MAX_SHARE / 2)
        assertThat(NightPlateau.effectiveStrength(3.0)).isEqualTo(NightPlateau.MAX_SHARE)
    }
}
