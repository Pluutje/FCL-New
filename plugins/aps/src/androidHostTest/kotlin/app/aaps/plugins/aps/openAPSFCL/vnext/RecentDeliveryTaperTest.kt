package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class RecentDeliveryTaperTest {

    /** Max SMB of the user on 21/12/2026. */
    private val maxSmb = 3.534

    /** The taper is off by default since the measurement of 21/12; these tests check the maths, so they turn it on. */
    private fun <T> aan(block: () -> T): T {
        val before = RecentDeliveryTaper.strength
        RecentDeliveryTaper.strength = 1.0
        try {
            return block()
        } finally {
            RecentDeliveryTaper.strength = before
        }
    }

    @Test
    fun itIsOffByDefault() {
        // Measured on 21/12/2026: it is a trade (fewer lows, more time above 10), not a shape fix. See the kdoc.
        assertThat(RecentDeliveryTaper.DEFAULT_STRENGTH).isEqualTo(0.0)
        assertThat(RecentDeliveryTaper.strength).isEqualTo(RecentDeliveryTaper.DEFAULT_STRENGTH)
        assertThat(RecentDeliveryTaper.factor(4.37, maxSmb)).isEqualTo(1.0)
        assertThat(RecentDeliveryTaper.factor(99.0, maxSmb)).isEqualTo(1.0)
    }

    @Test
    fun theMealOf21DecemberGetsItsShapeBack() {
        aan {
            // The three cycles that started this card. Dose given, and the insulin of the twenty minutes before it.
            // Without the taper they were 1.86, 2.09 and 2.03 U: flat, where a meal should taper.
            val cycles = listOf(
                Triple("16:37", 1.86, 0.42),
                Triple("16:42", 2.09, 2.28),
                Triple("16:47", 2.03, 4.37)
            )
            val after = cycles.map { (_, dose, recent) -> dose * RecentDeliveryTaper.factor(recent, maxSmb) }
            assertThat(after[0]).isWithin(0.02).of(1.84)
            assertThat(after[1]).isWithin(0.02).of(1.59)
            assertThat(after[2]).isWithin(0.02).of(0.91)
            // Falling, which is the whole point.
            assertThat(after[0]).isGreaterThan(after[1])
            assertThat(after[1]).isGreaterThan(after[2])
            // And a good deal less in total.
            assertThat(after.sum()).isWithin(0.05).of(4.35)
            assertThat(after.sum()).isLessThan(cycles.sumOf { it.second })
        }
    }

    @Test
    fun theFirstDoseOfAMealIsLeftAlone() {
        aan {
            // Nothing went out in the last twenty minutes: the taper must not touch the first dose.
            assertThat(RecentDeliveryTaper.factor(0.0, maxSmb)).isEqualTo(1.0)
            // A tiny amount barely counts.
            assertThat(RecentDeliveryTaper.factor(0.42, maxSmb)).isWithin(0.005).of(0.989)
        }
    }

    @Test
    fun itNeverRaisesADoseAndNeverGoesBelowItsFloor() {
        aan {
            assertThat(RecentDeliveryTaper.factor(99.0, maxSmb)).isWithin(1e-9).of(1.0 - RecentDeliveryTaper.MAX_CUT)
            var recent = 0.0
            while (recent <= 12.0) {
                val f = RecentDeliveryTaper.factor(recent, maxSmb)
                assertThat(f).isAtMost(1.0)
                assertThat(f).isAtLeast(1.0 - RecentDeliveryTaper.MAX_CUT)
                recent += 0.1
            }
        }
    }

    @Test
    fun itFallsSmoothlyWithNoStepInIt() {
        aan {
            var previous = RecentDeliveryTaper.factor(0.0, maxSmb)
            var recent = 0.0
            while (recent <= 8.0) {
                val f = RecentDeliveryTaper.factor(recent, maxSmb)
                assertThat(f).isAtMost(previous + 1e-12)
                assertThat(previous - f).isLessThan(0.02)
                previous = f
                recent += 0.05
            }
        }
    }

    @Test
    fun itScalesWithMaxSmbSoItFitsEveryUser() {
        aan {
            // The same ratio gives the same factor, whatever the user's max SMB is.
            assertThat(RecentDeliveryTaper.factor(2.28, maxSmb))
                .isWithin(1e-9).of(RecentDeliveryTaper.factor(2.28 / 2.0, maxSmb / 2.0))
            assertThat(RecentDeliveryTaper.ratio(2.28, maxSmb)).isWithin(1e-9).of(2.28 / maxSmb)
        }
    }

    @Test
    fun theStrengthTurnsItOffAndScalesTheCut() {
        val before = RecentDeliveryTaper.strength
        try {
            RecentDeliveryTaper.strength = 1.0
            val whole = RecentDeliveryTaper.factor(2.28, maxSmb)
            assertThat(whole).isLessThan(1.0)
            RecentDeliveryTaper.strength = 0.0
            assertThat(RecentDeliveryTaper.factor(2.28, maxSmb)).isEqualTo(1.0)
            assertThat(RecentDeliveryTaper.factor(99.0, maxSmb)).isEqualTo(1.0)
            RecentDeliveryTaper.strength = 0.5
            assertThat(RecentDeliveryTaper.factor(2.28, maxSmb)).isWithin(1e-9).of(1.0 - 0.5 * (1.0 - whole))
            RecentDeliveryTaper.strength = 5.0
            assertThat(RecentDeliveryTaper.factor(2.28, maxSmb)).isWithin(1e-9).of(whole)
        } finally {
            RecentDeliveryTaper.strength = before
        }
    }

    @Test
    fun weirdNumbersGiveNoCut() {
        aan {
            assertThat(RecentDeliveryTaper.factor(1.0, 0.0)).isEqualTo(1.0)
            assertThat(RecentDeliveryTaper.factor(1.0, -1.0)).isEqualTo(1.0)
            assertThat(RecentDeliveryTaper.factor(Double.NaN, maxSmb)).isEqualTo(1.0)
            assertThat(RecentDeliveryTaper.factor(-5.0, maxSmb)).isEqualTo(1.0)
            assertThat(RecentDeliveryTaper.ratio(1.0, 0.0)).isEqualTo(0.0)
        }
    }
}
