package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class CoverIsfTest {

    @Test
    fun `factor is one at and below target`() {
        assertThat(CoverIsf.factorAbove(0.0)).isEqualTo(1.0)
        assertThat(CoverIsf.factorAbove(-1.0)).isEqualTo(1.0)
    }

    @Test
    fun `factor is unchanged up to 7 above target`() {
        assertThat(CoverIsf.factorAbove(3.0)).isWithin(1e-9).of(0.67)
        assertThat(CoverIsf.factorAbove(7.0)).isWithin(1e-9).of(0.50)
    }

    @Test
    fun `factor keeps falling above 7 and stays above the last point`() {
        assertThat(CoverIsf.factorAbove(10.0)).isWithin(1e-9).of(0.42)
        assertThat(CoverIsf.factorAbove(13.0)).isWithin(1e-9).of(0.36)
        assertThat(CoverIsf.factorAbove(30.0)).isWithin(1e-9).of(0.36)
    }

    @Test
    fun `factor never rises when the BG gets higher`() {
        var previous = 1.0
        var x = 0.0
        while (x <= 20.0) {
            val f = CoverIsf.factorAbove(x)
            assertThat(f).isAtMost(previous + 1e-12)
            assertThat(previous - f).isLessThan(0.05)
            previous = f
            x += 0.1
        }
    }

    // 19/12/2026: part of the cover curve also counts for the peak IOB brake

    @Test
    fun theBrakeIsOffByDefault() {
        // 19/12/2026: the default went to 0 after the week runs, see the kdoc at brakeBlend. At 0 the
        // scale is 1.0 everywhere, so the peak IOB brake works exactly as it did before 19/12.
        assertThat(CoverIsf.DEFAULT_BRAKE_BLEND).isEqualTo(0.0)
        CoverIsf.brakeBlend = CoverIsf.DEFAULT_BRAKE_BLEND
        assertThat(CoverIsf.brakeIobScale(5.4, 5.4)).isWithin(1e-9).of(1.0)
        assertThat(CoverIsf.brakeIobScale(10.4, 5.4)).isWithin(1e-9).of(1.0)
        assertThat(CoverIsf.brakeIobScale(20.0, 5.4)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun theBrakeScaleIsOneAtTargetAndSmallerAboveIt() {
        val before = CoverIsf.brakeBlend
        try {
            CoverIsf.brakeBlend = 0.5
            assertThat(CoverIsf.brakeIobScale(5.4, 5.4)).isWithin(1e-9).of(1.0)
            assertThat(CoverIsf.brakeIobScale(4.0, 5.4)).isWithin(1e-9).of(1.0)
            // BG 10.4 with target 5.4 is 5.0 above it: the curve is about 0.56, half of that is about 0.78
            assertThat(CoverIsf.brakeIobScale(10.4, 5.4)).isWithin(0.02).of(0.78)
            assertThat(CoverIsf.brakeIobScale(10.4, 5.4)).isGreaterThan(CoverIsf.factor(10.4, 5.4))
        } finally {
            CoverIsf.brakeBlend = before
        }
    }

    @Test
    fun aBlendOfZeroChangesNothingAndOneIsTheWholeCurve() {
        val before = CoverIsf.brakeBlend
        try {
            CoverIsf.brakeBlend = 0.0
            assertThat(CoverIsf.brakeIobScale(12.0, 5.4)).isWithin(1e-9).of(1.0)
            CoverIsf.brakeBlend = 1.0
            assertThat(CoverIsf.brakeIobScale(12.0, 5.4)).isWithin(1e-9).of(CoverIsf.factor(12.0, 5.4))
        } finally {
            CoverIsf.brakeBlend = before
        }
    }

    @Test
    fun theBrakeScaleFallsSmoothlyWithTheBg() {
        // With a blend set, so this still checks the shape of the curve and not just a flat 1.0
        CoverIsf.brakeBlend = 0.5
        var bg = 5.4
        var prev = CoverIsf.brakeIobScale(bg, 5.4)
        while (bg <= 20.0) {
            val x = CoverIsf.brakeIobScale(bg, 5.4)
            assertThat(x).isAtMost(prev + 1e-12)
            assertThat(prev - x).isLessThan(0.02)
            prev = x
            bg += 0.1
        }
        CoverIsf.brakeBlend = CoverIsf.DEFAULT_BRAKE_BLEND
    }
}
