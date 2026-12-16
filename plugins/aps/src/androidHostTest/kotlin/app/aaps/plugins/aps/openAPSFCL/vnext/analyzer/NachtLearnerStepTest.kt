package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NachtLearnerStepTest {

    @Test
    fun `a night near target gives no step`() {
        assertThat(NachtLearner.nightStep(shareAbove = 0.2, minBg = 5.0)).isEqualTo(0.0)
    }

    @Test
    fun `a long high night without a low gives the full step up`() {
        assertThat(NachtLearner.nightStep(shareAbove = 0.9, minBg = 5.0)).isEqualTo(NachtLearner.NF_STAP)
    }

    @Test
    fun `a low BG in the night gives a step down also when the night was high`() {
        assertThat(NachtLearner.nightStep(shareAbove = 0.9, minBg = 3.4)).isEqualTo(-NachtLearner.NF_STAP)
        assertThat(NachtLearner.nightStep(shareAbove = 0.9, minBg = 3.6)).isLessThan(0.0)
    }

    @Test
    fun `the step up fades out when the lowest BG comes close to the low limit`() {
        val high = NachtLearner.nightStep(0.9, 4.2)
        val mid = NachtLearner.nightStep(0.9, 3.95)
        val low = NachtLearner.nightStep(0.9, 3.8)
        assertThat(high).isAtLeast(mid)
        assertThat(mid).isAtLeast(low)
        assertThat(low).isAtLeast(0.0)
    }

    @Test
    fun `the step up grows with the share of the night that was high`() {
        var last = -1.0
        var share = 0.0
        while (share <= 1.0) {
            val step = NachtLearner.nightStep(share, 5.0)
            assertThat(step).isAtLeast(last)
            last = step
            share += 0.05
        }
    }

    @Test
    fun `a low with the IOB not falling counts fully`() {
        assertThat(NachtLearner.lowWeight(0.0, iobFallingAtLow = false)).isEqualTo(1.0)
    }

    @Test
    fun `a low with falling IOB and little night insulin does not count`() {
        assertThat(NachtLearner.lowWeight(0.0, iobFallingAtLow = true)).isEqualTo(0.0)
        assertThat(NachtLearner.lowWeight(NachtLearner.LOW_INSULIN_NONE_U, iobFallingAtLow = true)).isEqualTo(0.0)
    }

    @Test
    fun `a low with falling IOB and much night insulin counts fully`() {
        assertThat(NachtLearner.lowWeight(NachtLearner.LOW_INSULIN_FULL_U, iobFallingAtLow = true)).isEqualTo(1.0)
        assertThat(NachtLearner.lowWeight(7.1, iobFallingAtLow = true)).isEqualTo(1.0)
    }

    @Test
    fun `the weight grows gradually with the night insulin`() {
        var last = -1.0
        var u = 0.0
        while (u <= 3.0) {
            val w = NachtLearner.lowWeight(u, iobFallingAtLow = true)
            assertThat(w).isAtLeast(last)
            last = w
            u += 0.1
        }
        val mid = NachtLearner.lowWeight(1.25, iobFallingAtLow = true)
        assertThat(mid).isGreaterThan(0.0)
        assertThat(mid).isLessThan(1.0)
    }

    @Test
    fun `a low before the night insulin gives no step down, but a low after night insulin does`() {
        // 2 Nov: low 3.5, no night insulin, IOB falling
        assertThat(NachtLearner.nightStep(0.0, 3.5, NachtLearner.lowWeight(0.0, true))).isEqualTo(0.0)
        // 12 Nov: low 3.2, 0.6 U, IOB falling
        assertThat(NachtLearner.nightStep(0.1, 3.2, NachtLearner.lowWeight(0.6, true))).isEqualTo(0.0)
        // 12 Dec: low 3.7, 7.1 U, IOB falling: counts fully (same step as without the weight)
        val full = NachtLearner.nightStep(0.24, 3.7)
        assertThat(NachtLearner.nightStep(0.24, 3.7, NachtLearner.lowWeight(7.1, true))).isEqualTo(full)
        assertThat(full).isLessThan(0.0)
    }

    @Test
    fun `a step is a multiple of 0_25`() {
        for (i in 0..20) {
            val step = NachtLearner.nightStep(i / 20.0, 4.5)
            assertThat(step * 4.0).isWithin(1e-9).of(Math.round(step * 4.0).toDouble())
        }
    }
}
