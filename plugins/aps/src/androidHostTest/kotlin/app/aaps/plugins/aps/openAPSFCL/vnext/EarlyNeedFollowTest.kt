package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class EarlyNeedFollowTest {

    @Test
    fun `strength 0 gives the old target`() {
        assertThat(EarlyNeedFollow.cutShare(0.0, 1.0, 0.0)).isEqualTo(0.0)
        assertThat(EarlyNeedFollow.followedTarget(4.3, 0.3, 0.0)).isEqualTo(4.3)
    }

    @Test
    fun `a strong rise keeps its full early dose also when the cover is full`() {
        assertThat(EarlyNeedFollow.cutShare(1.0, 1.0, 0.9)).isEqualTo(0.0)
        assertThat(EarlyNeedFollow.cutShare(1.0, 1.0, 0.35)).isEqualTo(0.0)
    }

    @Test
    fun `a weak rise with full cover cuts at most the largest share`() {
        assertThat(EarlyNeedFollow.cutShare(1.0, 1.0, 0.1)).isWithin(1e-9).of(EarlyNeedFollow.MAX_CUT)
        assertThat(EarlyNeedFollow.cutShare(1.0, 0.0, 0.1)).isEqualTo(0.0)
    }

    @Test
    fun `the slider already has an effect in its low half and is gradual`() {
        assertThat(EarlyNeedFollow.sliderCut(0.0)).isEqualTo(0.0)
        assertThat(EarlyNeedFollow.sliderCut(0.1)).isWithin(0.01).of(0.25)
        assertThat(EarlyNeedFollow.sliderCut(0.2)).isWithin(0.01).of(0.36)
        assertThat(EarlyNeedFollow.sliderCut(0.5)).isWithin(0.01).of(0.57)
        assertThat(EarlyNeedFollow.sliderCut(1.0)).isWithin(1e-9).of(EarlyNeedFollow.MAX_CUT)
        assertThat(EarlyNeedFollow.sliderCut(1.5)).isWithin(1e-9).of(EarlyNeedFollow.MAX_CUT)
        var last = 0.0
        var s = 0.0
        while (s <= 1.0) {
            val c = EarlyNeedFollow.sliderCut(s)
            assertThat(c).isAtLeast(last)
            last = c
            s += 0.01
        }
    }

    @Test
    fun `the target stays between the floor and the old target`() {
        for (target in listOf(0.2, 1.0, 4.3)) {
            for (share in listOf(0.0, 0.4, 0.8, 1.0)) {
                val t = EarlyNeedFollow.followedTarget(target, 0.3, share)
                assertThat(t).isAtMost(target + 1e-9)
                assertThat(t).isAtLeast(minOf(0.3, target) - 1e-9)
            }
        }
    }

    @Test
    fun `the weak rise weight is gradual`() {
        var last = 1.0
        var rise = 0.0
        while (rise <= 0.5) {
            val w = EarlyNeedFollow.weakRiseWeight(rise)
            assertThat(w).isAtMost(last)
            assertThat(last - w).isLessThan(0.2)
            last = w
            rise += 0.01
        }
    }
}
