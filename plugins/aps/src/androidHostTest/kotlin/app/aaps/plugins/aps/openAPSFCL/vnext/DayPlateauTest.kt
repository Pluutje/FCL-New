package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class DayPlateauTest {

    @Test
    fun `height factor is 0 at 1 above target and 1 at 3,5 above target`() {
        assertThat(DayPlateau.heightFactor(7.0, 6.0)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.heightFactor(9.5, 6.0)).isWithin(1e-9).of(1.0)
        assertThat(DayPlateau.heightFactor(8.25, 6.0)).isWithin(1e-9).of(0.5)
    }

    @Test
    fun `iob factor is 1 at low iob and 0 at high iob`() {
        assertThat(DayPlateau.iobFactor(1.0)).isWithin(1e-9).of(1.0)
        assertThat(DayPlateau.iobFactor(5.0)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.iobFactor(3.25)).isWithin(1e-9).of(0.5)
    }

    @Test
    fun `flat factor is 0 when falling fast or rising and 1 when flat`() {
        assertThat(DayPlateau.flatFactor(-2.0)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.flatFactor(-0.5)).isWithin(1e-9).of(1.0)
        assertThat(DayPlateau.flatFactor(0.0)).isWithin(1e-9).of(1.0)
        assertThat(DayPlateau.flatFactor(0.6)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.flatFactor(0.3)).isGreaterThan(0.0)
        assertThat(DayPlateau.flatFactor(0.3)).isLessThan(1.0)
    }

    @Test
    fun `score is 0 at night`() {
        assertThat(DayPlateau.score(1.0, 0.0, 9.5, 6.0, 1.0, 0.0)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.score(1.0, 0.0, 9.5, 6.0, 1.0, 1.0)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun `extra dose is at most the dose itself and zero after a safety cut`() {
        assertThat(DayPlateau.extraDoseU(0.7, 1.0, 1.0, 0.0)).isWithin(1e-9).of(0.7)
        assertThat(DayPlateau.extraDoseU(0.7, 1.0, 0.5, 0.0)).isWithin(1e-9).of(0.35)
        assertThat(DayPlateau.extraDoseU(0.7, 1.0, 1.0, 0.3)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.extraDoseU(0.0, 1.0, 1.0, 0.0)).isWithin(1e-9).of(0.0)
        assertThat(DayPlateau.extraDoseU(0.7, 0.0, 1.0, 0.0)).isWithin(1e-9).of(0.0)
    }

    @Test
    fun `nearest event within tolerance`() {
        val events = listOf(DayPlateau.Event(1_000L, 0.5, 0.2), DayPlateau.Event(400_000L, 0.6, 0.3))
        assertThat(DayPlateau.nearest(events, 390_000L, DayPlateau.CSV_TOLERANCE_MS)?.extraU).isEqualTo(0.3)
        assertThat(DayPlateau.nearest(events, 200_000L, 50_000L)).isNull()
    }
}
