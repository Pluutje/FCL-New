package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class SteepRiseReleaseTest {

    /** The object is off by default (see its kdoc), so every test that looks at the shape sets the strength itself. */
    private fun <T> atFullStrength(block: () -> T): T {
        val before = SteepRiseRelease.strength
        SteepRiseRelease.strength = 1.0
        try { return block() } finally { SteepRiseRelease.strength = before }
    }

    @Test
    fun itIsOffByDefault() {
        assertThat(SteepRiseRelease.DEFAULT_STRENGTH).isEqualTo(0.0)
        assertThat(SteepRiseRelease.strength).isEqualTo(0.0)
        assertThat(SteepRiseRelease.weight(10.85, 5.7)).isEqualTo(0.0)
        assertThat(SteepRiseRelease.keep(10.85, 5.7)).isEqualTo(1.0)
    }

    @Test
    fun theEveningOf20December() {
        atFullStrength {
            // 19:17: BG 10.6 with target 4.9, rising at 10.85 mmol/L per hour, and the curve fit called the turn
            // confirmed. The algorithm asked 5.06 U and 0.41 U went in. The turn must not count at all here.
            assertThat(SteepRiseRelease.weight(10.85, 10.6 - 4.9)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(10.85, 10.6 - 4.9)).isEqualTo(0.0)
            // The cycles around it, which were also cut
            assertThat(SteepRiseRelease.keep(10.25, 10.9 - 4.9)).isEqualTo(0.0)
            assertThat(SteepRiseRelease.keep(8.92, 11.1 - 4.9)).isEqualTo(0.0)
            // 19:32, the rise is easing: the turn starts to count again
            val at1932 = SteepRiseRelease.keep(7.34, 11.2 - 4.9)
            assertThat(at1932).isGreaterThan(0.0)
            assertThat(at1932).isLessThan(0.2)
        }
    }

    @Test
    fun arealPeakKeepsItsTurn() {
        atFullStrength {
            // At a peak the slope is low or negative, so nothing changes there
            assertThat(SteepRiseRelease.keep(0.0, 6.0)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(-2.0, 6.0)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(SteepRiseRelease.SLOPE_FROM, 6.0)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(2.0, 6.0)).isEqualTo(1.0)
        }
    }

    @Test
    fun nearTargetNothingIsReleased() {
        atFullStrength {
            // A fast rise just above target is the start of a meal, where the turn hardly acts anyway, and where
            // releasing it would be the least safe
            assertThat(SteepRiseRelease.keep(10.0, 0.0)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(10.0, SteepRiseRelease.DELTA_FROM)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(10.0, -2.0)).isEqualTo(1.0)
            assertThat(SteepRiseRelease.keep(10.0, SteepRiseRelease.DELTA_TO)).isEqualTo(0.0)
        }
    }

    @Test
    fun itFadesAndDoesNotStep() {
        atFullStrength {
            var previous = 0.0
            var slope = 0.0
            while (slope <= 12.0) {
                val w = SteepRiseRelease.weight(slope, 6.0)
                assertThat(w).isAtLeast(previous - 1e-12)
                assertThat(w - previous).isLessThan(0.05)
                previous = w
                slope += 0.1
            }
            assertThat(previous).isEqualTo(1.0)
            // Halfway between the two slope limits it is partial
            val mid = SteepRiseRelease.weight((SteepRiseRelease.SLOPE_FROM + SteepRiseRelease.SLOPE_TO) / 2.0, 6.0)
            assertThat(mid).isWithin(0.02).of(0.5)
        }
    }

    @Test
    fun bothPartsMustBeThere() {
        atFullStrength {
            // Steep but near target, or far above target but flat: no release either way
            assertThat(SteepRiseRelease.weight(12.0, 1.0)).isEqualTo(0.0)
            assertThat(SteepRiseRelease.weight(1.0, 12.0)).isEqualTo(0.0)
            assertThat(SteepRiseRelease.weight(12.0, 12.0)).isEqualTo(1.0)
        }
    }

    @Test
    fun theSimulationSwitchKeepsTheTurnWhole() {
        val before = SteepRiseRelease.strength
        try {
            // At 0 nothing is released, so the code behaves exactly as it did before 20/12/2026
            SteepRiseRelease.strength = 0.0
            assertThat(SteepRiseRelease.weight(10.85, 5.7)).isEqualTo(0.0)
            assertThat(SteepRiseRelease.keep(10.85, 5.7)).isEqualTo(1.0)
            // Half way it releases half of the turn
            SteepRiseRelease.strength = 0.5
            assertThat(SteepRiseRelease.keep(10.85, 5.7)).isWithin(1e-9).of(0.5)
            // And back at 1 the whole turn goes
            SteepRiseRelease.strength = 1.0
            assertThat(SteepRiseRelease.keep(10.85, 5.7)).isEqualTo(0.0)
        } finally {
            SteepRiseRelease.strength = before
        }
    }

    @Test
    fun weirdNumbersKeepTheTurnWhole() {
        assertThat(SteepRiseRelease.weight(Double.NaN, 5.0)).isEqualTo(0.0)
        assertThat(SteepRiseRelease.weight(10.0, Double.NaN)).isEqualTo(0.0)
        assertThat(SteepRiseRelease.keep(Double.NaN, Double.NaN)).isEqualTo(1.0)
    }
}
