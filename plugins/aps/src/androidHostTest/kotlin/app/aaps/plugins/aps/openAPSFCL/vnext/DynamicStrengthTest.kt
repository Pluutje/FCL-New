package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class DynamicStrengthTest {

    @Test
    fun `noisy trend gives fixed minus margin and steady trend fixed plus margin`() {
        assertThat(DynamicStrength.around(0.35, 0.2)).isWithin(1e-9).of(0.20)
        assertThat(DynamicStrength.around(0.35, 0.95)).isWithin(1e-9).of(0.50)
    }

    @Test
    fun `middle of the range gives the fixed value`() {
        val mid = (DynamicStrength.CONSISTENCY_FROM + DynamicStrength.CONSISTENCY_TO) / 2.0
        assertThat(DynamicStrength.around(0.75, mid)).isWithin(1e-9).of(0.75)
        assertThat(DynamicStrength.around(0.75, Double.NaN)).isWithin(1e-9).of(0.75)
    }

    @Test
    fun `no steps and never decreasing with consistency`() {
        var previous = DynamicStrength.around(0.75, 0.0)
        var c = 0.0
        while (c <= 1.0) {
            val v = DynamicStrength.around(0.75, c)
            assertThat(v).isAtLeast(previous - 1e-12)
            assertThat(v - previous).isLessThan(0.03)
            previous = v
            c += 0.01
        }
    }

    @Test
    fun `never below zero`() {
        assertThat(DynamicStrength.around(0.05, 0.0)).isEqualTo(0.0)
    }
}
