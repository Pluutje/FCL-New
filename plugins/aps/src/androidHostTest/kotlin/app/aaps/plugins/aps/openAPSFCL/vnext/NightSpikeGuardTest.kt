package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NightSpikeGuardTest {

    @Test
    fun `by day nothing is cut, also with low consistency`() {
        assertThat(NightSpikeGuard.factor(0.45, 0.0)).isEqualTo(1.0)
    }

    @Test
    fun `at night a smooth curve is not cut`() {
        assertThat(NightSpikeGuard.factor(0.80, 1.0)).isEqualTo(1.0)
        assertThat(NightSpikeGuard.factor(0.70, 1.0)).isEqualTo(1.0)
    }

    @Test
    fun `at night a noisy curve gets the minimum factor`() {
        assertThat(NightSpikeGuard.factor(0.45, 1.0)).isWithin(1e-9).of(NightSpikeGuard.MIN_FACTOR)
        assertThat(NightSpikeGuard.factor(0.30, 1.0)).isWithin(1e-9).of(NightSpikeGuard.MIN_FACTOR)
    }

    @Test
    fun `the spike of 17 December is cut to about half or less`() {
        assertThat(NightSpikeGuard.factor(0.55, 1.0)).isLessThan(0.55)
        assertThat(NightSpikeGuard.factor(0.47, 1.0)).isLessThan(0.25)
    }

    @Test
    fun `the factor changes smoothly with consistency and with the night fraction`() {
        var last = NightSpikeGuard.factor(0.40, 1.0)
        var c = 0.41
        while (c <= 0.75) {
            val f = NightSpikeGuard.factor(c, 1.0)
            assertThat(f).isAtLeast(last)
            assertThat(f - last).isLessThan(0.05)
            last = f
            c += 0.01
        }
        assertThat(NightSpikeGuard.factor(0.5, 0.5)).isGreaterThan(NightSpikeGuard.factor(0.5, 1.0))
        assertThat(NightSpikeGuard.factor(0.5, 0.5)).isLessThan(1.0)
    }
}
