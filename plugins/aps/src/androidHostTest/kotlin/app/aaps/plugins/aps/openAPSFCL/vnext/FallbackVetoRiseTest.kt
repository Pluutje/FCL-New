package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FallbackVetoRiseTest {

    private fun <T> met(stappen: Int, block: () -> T): T {
        val before = FallbackVetoRise.steps
        FallbackVetoRise.steps = stappen
        try {
            return block()
        } finally {
            FallbackVetoRise.steps = before
        }
    }

    @Test
    fun oneStepIsExactlyTheOldBehaviour() {
        assertThat(FallbackVetoRise.DEFAULT_STEPS).isEqualTo(1)
        assertThat(FallbackVetoRise.steps).isEqualTo(FallbackVetoRise.DEFAULT_STEPS)
        val bg = listOf(7.1, 7.2, 7.3, 7.3)
        assertThat(FallbackVetoRise.risePerStep(bg)).isWithin(1e-9).of(0.0)
        assertThat(FallbackVetoRise.risePerStep(listOf(7.1, 7.2, 7.3, 7.5))).isWithin(1e-9).of(0.2)
    }

    @Test
    fun theRealCaseOf17December() {
        // 06:57 and 07:02: the sensor read 8.60 twice and the whole dose went away.
        val bg = listOf(8.2, 8.4, 8.6, 8.6)
        met(1) { assertThat(FallbackVetoRise.risePerStep(bg)).isWithin(1e-9).of(0.0) }
        // Over three readings the same stretch is still a clear rise, so the dose is not wiped out.
        met(3) { assertThat(FallbackVetoRise.risePerStep(bg)).isWithin(1e-9).of((8.6 - 8.2) / 3) }
    }

    @Test
    fun aRealTurnStillGivesNothing() {
        // Coming down over the whole stretch: no rise, whatever it is measured over.
        val bg = listOf(9.4, 9.1, 8.8, 8.6)
        for (n in 1..FallbackVetoRise.MAX_STEPS) met(n) {
            assertThat(FallbackVetoRise.risePerStep(bg)).isLessThan(0.0)
        }
        // A flat top really is flat over three readings too.
        met(3) { assertThat(FallbackVetoRise.risePerStep(listOf(9.0, 9.0, 9.0, 9.0))).isWithin(1e-9).of(0.0) }
    }

    @Test
    fun itUsesWhatThereIsAndIsCapped() {
        met(3) { assertThat(FallbackVetoRise.risePerStep(listOf(7.0, 7.3))).isWithin(1e-9).of(0.3) }
        assertThat(FallbackVetoRise.risePerStep(listOf(7.0))).isEqualTo(0.0)
        assertThat(FallbackVetoRise.risePerStep(emptyList())).isEqualTo(0.0)
        met(99) {
            val bg = List(20) { 5.0 + it * 0.1 }
            assertThat(FallbackVetoRise.risePerStep(bg)).isWithin(1e-9).of(0.1)
        }
        met(0) { assertThat(FallbackVetoRise.risePerStep(listOf(7.0, 7.2))).isWithin(1e-9).of(0.2) }
        // A NaN at the newest reading means there is no rise to read, so nothing is kept.
        assertThat(FallbackVetoRise.risePerStep(listOf(7.0, 7.2, 7.4, Double.NaN))).isEqualTo(0.0)
        // One in the middle is stepped over by the span, so the stretch still reads as a rise.
        met(3) { assertThat(FallbackVetoRise.risePerStep(listOf(7.0, Double.NaN, 7.2, 7.4))).isWithin(1e-9).of(0.4 / 3) }
    }
}
