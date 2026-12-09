package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class BigRiseRelaxTest {

    @Test
    fun `strength 0 gives weight 0 and the old brake`() {
        assertThat(BigRiseRelax.weight(0.0, 14.0, 0.5, null, 0.1)).isEqualTo(0.0)
        assertThat(BigRiseRelax.relax(0.4, 0.0)).isEqualTo(0.4)
    }

    @Test
    fun `full weight on a big fast rise gives back half of the cut`() {
        val w = BigRiseRelax.weight(1.0, 13.0, 0.4, 6.0, 0.2)
        assertThat(w).isEqualTo(1.0)
        assertThat(BigRiseRelax.relax(0.4, w)).isWithin(1e-9).of(0.7)
    }

    @Test
    fun `no weight when the BG is low, flat, after a low or with high IOB`() {
        assertThat(BigRiseRelax.weight(1.0, 9.0, 0.4, null, 0.2)).isEqualTo(0.0)
        assertThat(BigRiseRelax.weight(1.0, 13.0, 0.05, null, 0.2)).isEqualTo(0.0)
        assertThat(BigRiseRelax.weight(1.0, 13.0, 0.4, 3.8, 0.2)).isEqualTo(0.0)
        assertThat(BigRiseRelax.weight(1.0, 13.0, 0.4, null, 0.9)).isEqualTo(0.0)
    }

    @Test
    fun `weight is gradual and the brake is never stricter`() {
        var last = 0.0
        var bg = 9.5
        while (bg <= 12.5) {
            val w = BigRiseRelax.weight(1.0, bg, 0.4, null, 0.2)
            assertThat(w).isAtLeast(last)
            assertThat(w - last).isLessThan(0.2)
            last = w
            bg += 0.1
        }
        for (b in listOf(0.0, 0.3, 0.8, 1.0)) {
            assertThat(BigRiseRelax.relax(b, 1.0)).isAtLeast(b)
            assertThat(BigRiseRelax.relax(b, 1.0)).isAtMost(1.0)
        }
    }

    @Test
    fun `lowest BG looks only at the last three hours`() {
        val now = 10_000_000_000L
        val history = listOf(now - 4 * 3_600_000L to 3.0, now - 60 * 60_000L to 6.0, now to 8.0)
        assertThat(BigRiseRelax.lowestInWindow(history, now)).isEqualTo(6.0)
        assertThat(BigRiseRelax.lowestInWindow(emptyList(), now)).isNull()
    }
}
