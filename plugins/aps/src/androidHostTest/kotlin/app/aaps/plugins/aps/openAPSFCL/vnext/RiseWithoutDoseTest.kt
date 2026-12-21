package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class RiseWithoutDoseTest {

    /** Max SMB of the user on 20/12/2026. */
    private val maxSmb = 3.534

    @Test
    fun everyWindowHasToAgreeThatTheBgIsRising() {
        assertThat(RiseWithoutDose.riseWeight(2.0, 4.0, 6.0)).isEqualTo(1.0)
        assertThat(RiseWithoutDose.riseWeight(1.0, 2.0, 3.0)).isEqualTo(1.0)
        assertThat(RiseWithoutDose.riseWeight(0.5, 1.0, 1.5)).isWithin(0.005).of(0.074)
        assertThat(RiseWithoutDose.riseWeight(0.4, 0.8, 1.2)).isEqualTo(0.0)
        // one noisy jump cannot open the card: the 10 and 15 minute windows say no
        assertThat(RiseWithoutDose.riseWeight(2.0, 0.2, 0.3)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.riseWeight(-1.0, -2.0, -3.0)).isEqualTo(0.0)
    }

    @Test
    fun theShortfallGrowsWithTheRise() {
        // the same dose is plenty on a mild rise and nothing on a hard one
        val mild = RiseWithoutDose.shortfallWeight(0.9, 0.3, maxSmb)
        val hard = RiseWithoutDose.shortfallWeight(0.9, 2.2, maxSmb)
        assertThat(mild).isWithin(0.005).of(0.062)
        assertThat(hard).isWithin(0.005).of(0.963)
        // a dose that covers the whole rise closes the card
        assertThat(RiseWithoutDose.shortfallWeight(maxSmb, 1.0, maxSmb)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.shortfallWeight(0.0, 1.5, maxSmb)).isEqualTo(1.0)
    }

    @Test
    fun theThreeCyclesOf20DecemberAreSeenAsAShortfall() {
        // these are the real cycles of that evening: 0.89 U at 2.2 mmol, 0.81 at 1.0, 0.41 at 1.0
        assertThat(RiseWithoutDose.shortfallWeight(0.89, 2.20, maxSmb)).isWithin(0.005).of(0.964)
        assertThat(RiseWithoutDose.shortfallWeight(0.81, 1.00, maxSmb)).isWithin(0.005).of(0.867)
        assertThat(RiseWithoutDose.shortfallWeight(0.41, 1.00, maxSmb)).isWithin(0.005).of(0.963)
        // the first build used a fixed 30 percent of max SMB and scored these at 0.07, 0.14 and 0.67, which is why it
        // gave nothing at all on this meal. They must all stay well open now.
        assertThat(RiseWithoutDose.shortfallWeight(0.89, 2.20, maxSmb)).isGreaterThan(0.8)
        assertThat(RiseWithoutDose.shortfallWeight(0.81, 1.00, maxSmb)).isGreaterThan(0.8)
        assertThat(RiseWithoutDose.shortfallWeight(0.41, 1.00, maxSmb)).isGreaterThan(0.8)
    }

    @Test
    fun itOpensAtTheSecondHardCycle() {
        val riseW = RiseWithoutDose.riseWeight(1.5, 3.0, 4.5)
        val shortfallW = RiseWithoutDose.shortfallWeight(0.0, 1.5, maxSmb)
        var minutes = 0.0
        val weights = mutableListOf<Double>()
        repeat(3) {
            minutes = RiseWithoutDose.nextMinutes(minutes, riseW, shortfallW, 5.0)
            weights.add(RiseWithoutDose.weight(minutes, riseW, shortfallW))
        }
        // half open at the second cycle, whole at the third. A rise like this lasts three or four cycles, so waiting
        // five would mean never firing at all; see the KDoc.
        assertThat(weights[0]).isWithin(1e-9).of(0.5)
        assertThat(weights[1]).isEqualTo(1.0)
        assertThat(weights[2]).isEqualTo(1.0)
    }

    @Test
    fun theCounterBurnsOffAsSoonAsTheRiseOrTheShortfallStops() {
        val riseW = RiseWithoutDose.riseWeight(1.5, 3.0, 4.5)
        var minutes = 20.0
        // at a rise of 1.5 mmol per 5 minutes a dose of one whole max SMB is still not enough to cover it: the
        // shortfall only closes at twice that. This is the point of the card.
        assertThat(RiseWithoutDose.shortfallWeight(maxSmb, 1.5, maxSmb)).isWithin(0.005).of(0.259)
        val dosed = RiseWithoutDose.shortfallWeight(maxSmb * 2.0, 1.5, maxSmb)
        assertThat(dosed).isEqualTo(0.0)
        minutes = RiseWithoutDose.nextMinutes(minutes, riseW, dosed, 5.0)
        assertThat(minutes).isWithin(1e-9).of(15.0)
        // and so does a rise that stops
        minutes = RiseWithoutDose.nextMinutes(minutes, 0.0, 1.0, 5.0)
        assertThat(minutes).isWithin(1e-9).of(10.0)
        var runaway = 0.0
        repeat(40) { runaway = RiseWithoutDose.nextMinutes(runaway, 1.0, 1.0, 5.0) }
        assertThat(runaway).isEqualTo(RiseWithoutDose.MAX_MINUTES)
        var empty = 5.0
        repeat(10) { empty = RiseWithoutDose.nextMinutes(empty, 0.0, 0.0, 5.0) }
        assertThat(empty).isEqualTo(0.0)
    }

    @Test
    fun theDoseScalesWithMaxSmbAndTheSlider() {
        val full = RiseWithoutDose.doseU(1.0, maxSmb, 10.0, 1.0, 1.0)
        assertThat(full).isWithin(0.005).of(2.651)
        assertThat(RiseWithoutDose.doseU(0.5, maxSmb, 10.0, 1.0, 1.0)).isWithin(0.005).of(1.325)
        assertThat(RiseWithoutDose.doseU(0.0, maxSmb, 10.0, 1.0, 1.0)).isEqualTo(0.0)
        // someone on half the insulin gets half the dose
        assertThat(RiseWithoutDose.doseU(1.0, maxSmb / 2.0, 10.0, 1.0, 1.0)).isWithin(1e-9).of(full / 2.0)
        assertThat(full).isAtMost(RiseWithoutDose.ceilingU(1.0, maxSmb) + 1e-9)
        assertThat(RiseWithoutDose.ceilingU(2.0, maxSmb)).isWithin(1e-9).of(RiseWithoutDose.ceilingU(1.0, maxSmb))
    }

    @Test
    fun theHourlyBudgetIsABackstop() {
        val perCycle = RiseWithoutDose.doseU(1.0, maxSmb, 10.0, 1.0, 1.0)
        val budget = RiseWithoutDose.budgetU(maxSmb)
        assertThat(budget).isWithin(0.005).of(5.301)
        // at the top of the slider the budget is worth two full cycles, so a long rise cannot keep going
        assertThat(budget / perCycle).isWithin(0.01).of(2.0)
        // at half the slider it is worth four
        assertThat(budget / RiseWithoutDose.doseU(0.5, maxSmb, 10.0, 1.0, 1.0)).isWithin(0.01).of(4.0)
    }

    @Test
    fun aReboundAndASensorJumpAreLockedOut() {
        for (layer in DayPlateau.SAFETY_LAYERS) {
            assertThat(RiseWithoutDose.SAFETY_LAYERS).contains(layer)
        }
        for (layer in listOf("REBOUND_BRAKE", "POST_HYPO_BRAKE", "FROZEN_BG", "SENSOR_BLIP")) {
            assertThat(RiseWithoutDose.SAFETY_LAYERS).contains(layer)
        }
        assertThat(RiseWithoutDose.SAFETY_LAYERS.size).isGreaterThan(DayPlateau.SAFETY_LAYERS.size)
    }

    @Test
    fun weirdNumbersGiveNothing() {
        assertThat(RiseWithoutDose.riseWeight(Double.NaN, 4.0, 6.0)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.shortfallWeight(0.0, 1.0, -1.0)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.shortfallWeight(0.0, 0.0, maxSmb)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.shortfallWeight(0.0, Double.NaN, maxSmb)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.doseU(1.0, 0.0, 10.0, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.budgetU(0.0)).isEqualTo(0.0)
        assertThat(RiseWithoutDose.minutesWeight(0.0)).isEqualTo(0.0)
    }
}
