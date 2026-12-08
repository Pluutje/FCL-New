package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class OverrideGateRelaxTest {

    @Test
    fun `without a positive override the weight is 0`() {
        assertThat(OverrideGateRelax.weight(false, 6.0, 0.5)).isEqualTo(0.0)
    }

    @Test
    fun `a low or falling BG gives 0`() {
        assertThat(OverrideGateRelax.weight(true, 3.8, 0.3)).isEqualTo(0.0)
        assertThat(OverrideGateRelax.weight(true, 3.4, 0.3)).isEqualTo(0.0)
        assertThat(OverrideGateRelax.weight(true, 5.0, -0.02)).isEqualTo(0.0)
        assertThat(OverrideGateRelax.weight(true, 5.0, -0.2)).isEqualTo(0.0)
    }

    @Test
    fun `a BG that is back and not falling gives 1`() {
        assertThat(OverrideGateRelax.weight(true, 4.4, 0.10)).isWithin(1e-9).of(1.0)
        assertThat(OverrideGateRelax.weight(true, 7.0, 0.5)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun `the weight is smooth in the level`() {
        var previous = 0.0
        var bg = 3.8
        while (bg <= 4.4) {
            val w = OverrideGateRelax.weight(true, bg, 0.3)
            assertThat(w).isAtLeast(previous - 1e-12)
            assertThat(w - previous).isLessThan(0.1)
            previous = w
            bg += 0.01
        }
    }

    @Test
    fun `the weight is smooth in the delta`() {
        var previous = 0.0
        var delta = -0.02
        while (delta <= 0.08) {
            val w = OverrideGateRelax.weight(true, 5.0, delta)
            assertThat(w).isAtLeast(previous - 1e-12)
            assertThat(w - previous).isLessThan(0.1)
            previous = w
            delta += 0.002
        }
    }

    @Test
    fun `the evening of 6 12 2026`() {
        // 18:10 BG 4.0 +0.09: only a small part. 18:15 BG 4.3 +0.19: nearly full. 18:20 BG 4.6: full.
        val w1810 = OverrideGateRelax.weight(true, 4.0, 0.09)
        val w1815 = OverrideGateRelax.weight(true, 4.3, 0.19)
        val w1820 = OverrideGateRelax.weight(true, 4.6, 0.25)
        assertThat(w1810).isLessThan(0.35)
        assertThat(w1815).isGreaterThan(0.85)
        assertThat(w1820).isWithin(1e-9).of(1.0)
    }

    @Test
    fun `the access cap grows from the level cap to max SMB`() {
        assertThat(OverrideGateRelax.accessCap(0.0, 3.0, 0.0)).isEqualTo(0.0)
        assertThat(OverrideGateRelax.accessCap(0.0, 3.0, 0.5)).isWithin(1e-9).of(1.5)
        assertThat(OverrideGateRelax.accessCap(0.0, 3.0, 1.0)).isWithin(1e-9).of(3.0)
        // a cap that is already higher stays
        assertThat(OverrideGateRelax.accessCap(0.5, 3.0, 0.1)).isWithin(1e-9).of(0.5)
    }

    @Test
    fun `lerp goes from start to end`() {
        assertThat(OverrideGateRelax.lerp(4.9, 3.8, 0.0)).isWithin(1e-9).of(4.9)
        assertThat(OverrideGateRelax.lerp(4.9, 3.8, 1.0)).isWithin(1e-9).of(3.8)
        assertThat(OverrideGateRelax.lerp(4.9, 3.8, 2.0)).isWithin(1e-9).of(3.8)
    }
}
