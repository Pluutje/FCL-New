package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class LatePotTest {

    private val day = 86_400_000L
    private val now = 100L * day

    private fun meal(startMs: Long, rise: Double, u240: Double) =
        StoredMeal(startMs + 3_600_000L, startMs, 5.0, 5.0 + rise, 60, 0, 1.0, 2.0, 3.0, u240, 0, 5.0)

    private val usual = LatePot.Usual(4.0, 2.0, 20)

    @Test
    fun sliderZeroIsOffAndHundredIsTheStrongestBrake() {
        assertThat(LatePot.potShare(0).isNaN()).isTrue()
        assertThat(LatePot.potShare(100)).isWithin(1e-9).of(LatePot.POT_SHARE_FULL)
        assertThat(LatePot.potShare(150)).isWithin(1e-9).of(LatePot.POT_SHARE_FULL)
        // 85 percent is about the pot 0.7 of the simulation
        assertThat(LatePot.potShare(85)).isWithin(0.01).of(0.7)
    }

    @Test
    fun aHigherSliderGivesASmallerPot() {
        var prev = LatePot.potShare(5)
        for (p in 10..100 step 5) {
            val cur = LatePot.potShare(p)
            assertThat(cur).isLessThan(prev)
            prev = cur
        }
    }

    @Test
    fun theUsualMealIsTheMedianOfTheLast28Days() {
        val meals = (0 until 15).map { meal(now - (it + 1) * day, rise = 3.0 + it * 0.1, u240 = (3.0 + it * 0.1) * 2.0) } +
            meal(now - 40 * day, rise = 9.0, u240 = 1.0) + // too old
            meal(now - 2 * day, rise = 1.5, u240 = 6.0) // too small a rise
        val u = LatePot.usualFrom(meals, now)!!
        assertThat(u.meals).isEqualTo(15)
        assertThat(u.riseMmol).isWithin(1e-9).of(3.7)
        assertThat(u.uPerMmol).isWithin(1e-9).of(2.0)
    }

    @Test
    fun tooFewMealsGiveNoUsualMeal() {
        val meals = (0 until LatePot.MIN_MEALS - 1).map { meal(now - (it + 1) * day, 4.0, 8.0) }
        assertThat(LatePot.usualFrom(meals, now)).isNull()
    }

    @Test
    fun thePotGrowsWithABigRise() {
        assertThat(LatePot.potU(usual, 0.7, 2.0)).isWithin(1e-9).of(0.7 * 2.0 * 4.0)
        assertThat(LatePot.potU(usual, 0.7, 5.0)).isWithin(1e-9).of(0.7 * 2.0 * 6.0)
    }

    @Test
    fun theBrakeOnlyWorksLateInTheMealAndFadesInAndOut() {
        assertThat(LatePot.timeWeight(0.0)).isEqualTo(0.0)
        assertThat(LatePot.timeWeight(LatePot.FROM_MIN)).isEqualTo(0.0)
        assertThat(LatePot.timeWeight(LatePot.FROM_MIN + LatePot.FADE_MIN / 2)).isWithin(1e-9).of(0.5)
        assertThat(LatePot.timeWeight(LatePot.FROM_MIN + LatePot.FADE_MIN)).isEqualTo(1.0)
        assertThat(LatePot.timeWeight(LatePot.END_MIN)).isEqualTo(1.0)
        assertThat(LatePot.timeWeight(LatePot.END_MIN + LatePot.FADE_MIN)).isEqualTo(0.0)
        var prev = 0.0
        var m = LatePot.FROM_MIN
        while (m <= LatePot.FROM_MIN + LatePot.FADE_MIN) {
            val w = LatePot.timeWeight(m)
            assertThat(w - prev).isLessThan(0.06) // no jump for a step of 1 minute
            prev = w
            m += 1.0
        }
    }

    @Test
    fun withRoomInThePotNothingIsCut() {
        assertThat(LatePot.cutDose(1.0, 0.025, 10.0, 2.0, 1.0, 0.0)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun aFullPotCutsTheDoseDownToTheBasalShare() {
        assertThat(LatePot.cutDose(1.0, 0.025, 6.0, 6.0, 1.0, 0.0)).isWithin(1e-9).of(0.025)
        assertThat(LatePot.cutDose(1.0, 0.025, 6.0, 9.0, 1.0, 0.0)).isWithin(1e-9).of(0.025)
    }

    @Test
    fun earlyInTheMealOrWithAHangingBgNothingIsCut() {
        assertThat(LatePot.cutDose(1.0, 0.025, 6.0, 9.0, 0.0, 0.0)).isWithin(1e-9).of(1.0)
        assertThat(LatePot.cutDose(1.0, 0.025, 6.0, 9.0, 1.0, 1.0)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun theCutIsSmoothAndNeverMakesTheDoseBigger() {
        var prev = LatePot.cutDose(1.0, 0.025, 6.0, 7.5, 1.0, 0.0)
        var given = 7.5
        while (given >= 3.0) {
            val d = LatePot.cutDose(1.0, 0.025, 6.0, given, 1.0, 0.0)
            assertThat(d).isAtMost(1.0)
            assertThat(d).isAtLeast(prev - 1e-12) // less given, more room, never a smaller dose
            assertThat(d - prev).isLessThan(0.05) // no jump for a step of 0.01 U
            prev = d
            given -= 0.01
        }
    }

    @Test
    fun theHangWeightIsTheMeasureOfCard8() {
        assertThat(LatePot.hangWeight(0.0, 9.5, 6.0)).isWithin(1e-9).of(DayPlateau.flatFactor(0.0) * DayPlateau.heightFactor(9.5, 6.0))
        assertThat(LatePot.hangWeight(3.0, 9.5, 6.0)).isEqualTo(0.0) // rising: brake can work
    }

    @Test
    fun aNewEpisodeStartsAMealAndTheInsulinIsCounted() {
        var m = LatePot.follow(null, -1L, 0L, 5.0, 5.0, 0.0)
        assertThat(m).isNull()
        m = LatePot.follow(null, 7L, 0L, 5.4, 4.8, 0.5)
        assertThat(m!!.startMs).isEqualTo(0L)
        assertThat(m.lowBg).isWithin(1e-9).of(4.8)
        assertThat(m.givenU).isEqualTo(0.0) // the insulin of the cycle before the start does not count
        m = LatePot.follow(m, 7L, 300_000L, 6.0, 9.9, 1.2)
        m = LatePot.follow(m, -1L, 600_000L, 7.0, 9.9, 0.8) // episode ended: the meal is still followed
        assertThat(m!!.givenU).isWithin(1e-9).of(2.0)
    }

    @Test
    fun aNewEpisodeSoonAfterTheStartIsTheSameMeal() {
        var m = LatePot.follow(null, 7L, 0L, 5.0, 5.0, 0.0)
        m = LatePot.follow(m, 8L, 30 * 60_000L, 8.0, 5.0, 1.0)
        assertThat(m!!.startMs).isEqualTo(0L)
        assertThat(m.givenU).isWithin(1e-9).of(1.0)
        m = LatePot.follow(m, 9L, 100 * 60_000L, 6.0, 5.5, 1.0)
        assertThat(m!!.startMs).isEqualTo(100 * 60_000L) // new meal after the gap
        assertThat(m.givenU).isEqualTo(0.0)
    }

    @Test
    fun theMealIsDroppedAfterTheEnd() {
        var m = LatePot.follow(null, 7L, 0L, 5.0, 5.0, 0.0)
        m = LatePot.follow(m, -1L, ((LatePot.END_MIN + LatePot.FADE_MIN + 1) * 60_000).toLong(), 5.0, 5.0, 0.0)
        assertThat(m).isNull()
    }

    @Test
    fun theLowestBgFollowsALowerBg() {
        var m = LatePot.follow(null, 7L, 0L, 5.0, 4.8, 0.0)
        m = LatePot.follow(m, 7L, 300_000L, 4.5, 9.0, 0.0)
        assertThat(m!!.lowBg).isWithin(1e-9).of(4.5)
    }

    @Test
    fun theNearestEventIsFoundForTheCsv() {
        val events = listOf(LatePot.Event(1_000L, 6.0, 1.0, 0.1), LatePot.Event(400_000L, 6.0, 0.5, 0.3))
        assertThat(LatePot.nearest(events, 390_000L, LatePot.CSV_TOLERANCE_MS)?.cutU).isEqualTo(0.3)
        assertThat(LatePot.nearest(events, 200_000L, 50_000L)).isNull()
    }
}
