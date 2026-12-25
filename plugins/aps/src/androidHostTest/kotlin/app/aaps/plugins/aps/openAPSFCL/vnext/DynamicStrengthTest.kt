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

    @Test
    fun `the relative margin is a share of the setting, so it fits a slider`() {
        val mid = (DynamicStrength.CONSISTENCY_FROM + DynamicStrength.CONSISTENCY_TO) / 2.0
        // The middle, and an unknown consistency, give exactly the setting.
        assertThat(DynamicStrength.aroundRelative(1.0, mid)).isWithin(1e-9).of(1.0)
        assertThat(DynamicStrength.aroundRelative(1.0, Double.NaN)).isWithin(1e-9).of(1.0)
        assertThat(DynamicStrength.aroundRelative(0.25, mid)).isWithin(1e-9).of(0.25)
        // At the top of the slider the swing is 15 percent of 1.0.
        assertThat(DynamicStrength.aroundRelative(1.0, 0.0)).isWithin(1e-9).of(0.85)
        assertThat(DynamicStrength.aroundRelative(1.0, 1.0)).isWithin(1e-9).of(1.15)
        // Low down it is 15 percent of a small number, not the fixed 0.15 that would swing 0.25 to 0.10 and 0.40.
        assertThat(DynamicStrength.aroundRelative(0.25, 0.0)).isWithin(1e-9).of(0.2125)
        assertThat(DynamicStrength.aroundRelative(0.25, 1.0)).isWithin(1e-9).of(0.2875)
        assertThat(DynamicStrength.around(0.25, 0.0)).isWithin(1e-9).of(0.10)
        // Off stays off, and nothing goes below zero.
        assertThat(DynamicStrength.aroundRelative(0.0, 0.0)).isEqualTo(0.0)
        assertThat(DynamicStrength.aroundRelative(0.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun `the relative margin has no step in it`() {
        var previous = DynamicStrength.aroundRelative(0.5, 0.0)
        var c = 0.0
        while (c <= 1.0) {
            val v = DynamicStrength.aroundRelative(0.5, c)
            assertThat(v).isAtLeast(previous - 1e-12)
            assertThat(v - previous).isLessThan(0.01)
            previous = v
            c += 0.01
        }
    }
}
