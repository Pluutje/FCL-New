package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AapsLayerGateTest {

    private val target = 100.0 // mg/dL

    @Test
    fun zeroAtAndBelowTarget() {
        assertThat(AapsLayerGate.weight(target, target)).isEqualTo(0.0)
        assertThat(AapsLayerGate.weight(target - 20.0, target)).isEqualTo(0.0)
        // 0.5 mmol/L above target is still 0
        assertThat(AapsLayerGate.weight(target + 9.0, target)).isEqualTo(0.0)
    }

    @Test
    fun fullThreeMmolAboveTargetAndNeverMore() {
        assertThat(AapsLayerGate.weight(target + 54.0, target)).isWithin(1e-9).of(1.0)
        assertThat(AapsLayerGate.weight(target + 200.0, target)).isEqualTo(1.0)
    }

    @Test
    fun risesSmoothlyWithoutAStep() {
        var previous = 0.0
        var biggestStep = 0.0
        for (mgdl in 0..70) {
            val w = AapsLayerGate.weight(target + mgdl, target)
            assertThat(w).isAtLeast(previous)
            biggestStep = maxOf(biggestStep, w - previous)
            previous = w
        }
        // one mg/dL step never moves the weight by more than a few percent
        assertThat(biggestStep).isLessThan(0.06)
    }

    @Test
    fun badInputGivesZero() {
        assertThat(AapsLayerGate.weight(Double.NaN, target)).isEqualTo(0.0)
        assertThat(AapsLayerGate.weight(150.0, Double.NaN)).isEqualTo(0.0)
    }
}
