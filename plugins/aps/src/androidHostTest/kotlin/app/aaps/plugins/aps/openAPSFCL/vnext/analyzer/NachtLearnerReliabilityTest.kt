package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NachtLearnerReliabilityTest {

    @Test
    fun `a smooth BG line counts fully and a very noisy one not at all`() {
        assertThat(NachtLearner.reliability(0.80)).isEqualTo(1.0)
        assertThat(NachtLearner.reliability(0.70)).isEqualTo(1.0)
        assertThat(NachtLearner.reliability(0.45)).isEqualTo(0.0)
        assertThat(NachtLearner.reliability(0.20)).isEqualTo(0.0)
    }

    @Test
    fun `the weight changes smoothly with the consistency`() {
        var last = 0.0
        var c = 0.40
        while (c <= 0.75) {
            val w = NachtLearner.reliability(c)
            assertThat(w).isAtLeast(last)
            assertThat(w - last).isLessThan(0.06)
            last = w
            c += 0.01
        }
    }

    @Test
    fun `night of 17 December - the weighted insulin gives a small step instead of a full one`() {
        // 6.1 U in the 3 hours before the low of 3.3, but only 0.95 U came from a reliable BG line.
        val full = NachtLearner.nightStep(0.83, 3.3, NachtLearner.lowWeight(5.9, iobFallingAtLow = true))
        val weighted = NachtLearner.nightStep(0.83, 3.3, NachtLearner.lowWeight(0.95, iobFallingAtLow = true))
        assertThat(full).isEqualTo(-NachtLearner.NF_STAP)
        assertThat(weighted).isLessThan(0.0)
        assertThat(weighted).isAtLeast(-0.5)
    }
}
