package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class PeakRiseEstimateTest {

    @Test
    fun strengthZeroIsTheOldFixedFloor() {
        for (delta in listOf(-0.5, 0.0, 0.3, 1.0, 2.0)) {
            for (bg in listOf(5.0, 8.0, 12.0)) {
                assertThat(PeakRiseEstimate.floorExtra(delta, bg, 0.0)).isEqualTo(PeakRiseEstimate.OLD_FIXED)
            }
        }
    }

    @Test
    fun strengthOneIsTheEstimateWhereItAsksForMore() {
        // snelle stijging: de schatting ligt boven 1,2 en wordt dan volledig gevolgd
        assertThat(PeakRiseEstimate.estimate(0.6, 8.0)).isGreaterThan(PeakRiseEstimate.OLD_FIXED)
        assertThat(PeakRiseEstimate.floorExtra(0.6, 8.0, 1.0))
            .isWithin(1e-9).of(PeakRiseEstimate.estimate(0.6, 8.0))
    }

    @Test
    fun theFloorNeverGoesBelowTheOldConstant() {
        for (delta in listOf(-1.0, -0.2, 0.0, 0.2, 0.3, 0.5)) {
            for (bg in listOf(5.0, 8.2, 11.0, 16.0)) {
                for (s in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
                    assertThat(PeakRiseEstimate.floorExtra(delta, bg, s))
                        .isAtLeast(PeakRiseEstimate.OLD_FIXED)
                }
            }
        }
        // de mediane cyclus krijgt dus gewoon de oude 1,2, hoe hoog de schuif ook staat
        assertThat(PeakRiseEstimate.floorExtra(0.30, 8.2, 1.0)).isEqualTo(PeakRiseEstimate.OLD_FIXED)
    }

    @Test
    fun itSlidesOverWithoutAStep() {
        val oud = PeakRiseEstimate.OLD_FIXED
        val schatting = maxOf(oud, PeakRiseEstimate.estimate(1.2, 7.0))
        assertThat(PeakRiseEstimate.floorExtra(1.2, 7.0, 0.5))
            .isWithin(1e-9).of(oud + (schatting - oud) * 0.5)
        // halverwege ligt precies tussen de twee uiteinden in
        val half = PeakRiseEstimate.floorExtra(1.2, 7.0, 0.5)
        assertThat(half).isGreaterThan(minOf(oud, schatting) - 1e-9)
        assertThat(half).isLessThan(maxOf(oud, schatting) + 1e-9)
    }

    @Test
    fun itRisesWithTheLastFiveMinutesAndFallsWithTheBg() {
        var vorige = -1.0
        for (delta in listOf(-0.2, 0.0, 0.2, 0.4, 0.6, 0.8, 1.0)) {
            val nu = PeakRiseEstimate.estimate(delta, 8.0)
            assertThat(nu).isAtLeast(vorige)
            vorige = nu
        }
        vorige = 99.0
        for (bg in listOf(5.0, 6.0, 7.0, 8.0, 9.0, 10.0, 12.0)) {
            val nu = PeakRiseEstimate.estimate(0.6, bg)
            assertThat(nu).isAtMost(vorige)
            vorige = nu
        }
    }

    @Test
    fun itStaysInsideItsBounds() {
        assertThat(PeakRiseEstimate.estimate(5.0, 4.0)).isEqualTo(PeakRiseEstimate.MAX_MMOL)
        assertThat(PeakRiseEstimate.estimate(-5.0, 20.0)).isEqualTo(PeakRiseEstimate.MIN_MMOL)
        for (delta in listOf(-3.0, 0.0, 3.0)) {
            for (bg in listOf(3.0, 8.0, 20.0)) {
                val v = PeakRiseEstimate.estimate(delta, bg)
                assertThat(v).isAtLeast(PeakRiseEstimate.MIN_MMOL)
                assertThat(v).isAtMost(PeakRiseEstimate.MAX_MMOL)
            }
        }
    }

    @Test
    fun weirdNumbersFallBackToTheOldFloor() {
        assertThat(PeakRiseEstimate.estimate(Double.NaN, 8.0)).isEqualTo(PeakRiseEstimate.OLD_FIXED)
        assertThat(PeakRiseEstimate.estimate(0.5, Double.NaN)).isEqualTo(PeakRiseEstimate.OLD_FIXED)
        assertThat(PeakRiseEstimate.floorExtra(0.5, 8.0, Double.NaN)).isEqualTo(PeakRiseEstimate.OLD_FIXED)
    }

    @Test
    fun theMedianCycleGetsALowerFloorThanTheOldConstant() {
        // mediaan van de cycli waarin de vloer actief is: delta5m 0,30 en BG 8,2 (vijf weken log)
        assertThat(PeakRiseEstimate.estimate(0.30, 8.2)).isLessThan(PeakRiseEstimate.OLD_FIXED)
        // en een echte snelle stijging komt er juist boven
        assertThat(PeakRiseEstimate.estimate(1.00, 7.0)).isGreaterThan(PeakRiseEstimate.OLD_FIXED)
    }
}
