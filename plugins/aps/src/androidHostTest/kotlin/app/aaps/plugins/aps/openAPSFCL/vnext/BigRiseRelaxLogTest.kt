package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class BigRiseRelaxLogTest {

    @Test
    fun `extra dose is the dose times the brake difference`() {
        // Dose 1.0 U, brake 0.5 relaxed to 0.7, strength multiplier 1.0 -> 0.2 U extra.
        assertThat(BigRiseRelaxLog.givenU(1.0, 0.5, 0.7, 1.0)).isWithin(1e-9).of(0.2)
    }

    @Test
    fun `extra dose follows the dose strength multiplier`() {
        assertThat(BigRiseRelaxLog.givenU(1.0, 0.5, 0.7, 0.5)).isWithin(1e-9).of(0.1)
    }

    @Test
    fun `no extra dose when the brake did not change or went down`() {
        assertThat(BigRiseRelaxLog.givenU(1.0, 0.5, 0.5, 1.0)).isEqualTo(0.0)
        assertThat(BigRiseRelaxLog.givenU(1.0, 0.5, 0.4, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun `nearest finds the closest event inside the tolerance`() {
        val events = listOf(
            BigRiseRelaxLog.Event(1_000_000L, 0.2, 0.1),
            BigRiseRelaxLog.Event(1_300_000L, 0.3, 0.2)
        )
        assertThat(BigRiseRelaxLog.nearest(events, 1_250_000L, BigRiseRelaxLog.CSV_TOLERANCE_MS)?.givenU).isEqualTo(0.2)
        assertThat(BigRiseRelaxLog.nearest(events, 5_000_000L, BigRiseRelaxLog.CSV_TOLERANCE_MS)).isNull()
    }
}
