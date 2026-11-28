package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import kotlin.math.abs

class CircadianIsfTest {

    private val trough = 3 * 60 // 03:00

    @Test
    fun lowestAtTroughAndHighestTwelveHoursLater() {
        assertThat(CircadianIsf.factor(trough, trough, 20)).isWithin(1e-9).of(0.8)
        assertThat(CircadianIsf.factor(trough + 720, trough, 20)).isWithin(1e-9).of(1.2)
        assertThat(CircadianIsf.factor(trough + 360, trough, 20)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun averageOverTheDayIsOne() {
        val avg = (0 until 1440).map { CircadianIsf.factor(it, trough, 25) }.average()
        assertThat(avg).isWithin(1e-6).of(1.0)
    }

    @Test
    fun noStepBetweenNeighbourMinutes() {
        val steps = (0 until 1439).map { abs(CircadianIsf.factor(it + 1, trough, 25) - CircadianIsf.factor(it, trough, 25)) }
        assertThat(steps.max()).isLessThan(0.002)
    }

    @Test
    fun amplitudeIsClamped() {
        assertThat(CircadianIsf.factor(trough, trough, 90)).isWithin(1e-9).of(0.75)
        assertThat(CircadianIsf.factor(trough, trough, 0)).isWithin(1e-9).of(0.9)
    }

    @Test
    fun tddReferenceFollowsTheDynamicIsfFormula() {
        // 1800 / (40 * ln(108 / 55 + 1)) = 1800 / (40 * 1.0863) = 41.4 mg/dL = 2.30 mmol/L (peak 75 gives divisor 55)
        assertThat(CircadianIsf.tddReferenceIsfMmol(40.0, 108.0, 75)!!).isWithin(0.01).of(2.30)
        // A higher TDD gives a lower ISF.
        assertThat(CircadianIsf.tddReferenceIsfMmol(80.0, 108.0, 75)!!)
            .isLessThan(CircadianIsf.tddReferenceIsfMmol(40.0, 108.0, 75)!!)
    }

    @Test
    fun tddIndicationIsARangeAroundTheRule() {
        val rule = CircadianIsf.tddReferenceIsfMmol(40.0, 108.0, 75)!!
        val indication = CircadianIsf.tddIndication(40.0, 108.0, 75)!!
        assertThat(indication.lowMmol).isWithin(1e-9).of(rule / 0.85)
        assertThat(indication.highMmol).isWithin(1e-9).of(rule / 0.5)
        assertThat(indication.scaleCenterMmol).isGreaterThan(indication.lowMmol)
        assertThat(indication.scaleCenterMmol).isLessThan(indication.highMmol)
        assertThat(CircadianIsf.tddIndication(0.0, 108.0, 75)).isNull()
    }

    @Test
    fun tddReferenceRejectsBadInput() {
        assertThat(CircadianIsf.tddReferenceIsfMmol(0.0, 108.0, 75)).isNull()
        assertThat(CircadianIsf.tddReferenceIsfMmol(Double.NaN, 108.0, 75)).isNull()
        assertThat(CircadianIsf.tddReferenceIsfMmol(40.0, 0.0, 75)).isNull()
    }

    @Test
    fun nightMiddleHandlesMidnight() {
        assertThat(CircadianIsf.nightMiddleMinute(22 * 60, 7 * 60)).isEqualTo(2 * 60 + 30)
        assertThat(CircadianIsf.nightMiddleMinute(1 * 60, 5 * 60)).isEqualTo(3 * 60)
    }

    @Test
    fun fitsTunedProfileWithinSmallError() {
        // Real tuned profile (mmol/L per U), average 4.04. Night 22:00-07:00 gives the lowest point at 02:30.
        val profile = listOf(3.4, 3.3, 3.2, 3.1, 3.2, 3.4, 3.6, 3.7, 4.0, 4.2, 4.5, 4.6, 4.7, 4.8, 4.9, 4.8, 4.7, 4.6, 4.5, 4.4, 4.2, 3.9, 3.7, 3.5)
        val mean = profile.average()
        val trough = CircadianIsf.nightMiddleMinute(22 * 60, 7 * 60)
        profile.forEachIndexed { hour, actual ->
            val modelled = mean * CircadianIsf.factor(hour * 60 + 30, trough, 20)
            assertThat(modelled).isWithin(0.3).of(actual)
        }
    }
}
