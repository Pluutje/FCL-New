package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.NightPlateau.Lock
import app.aaps.plugins.aps.openAPSFCL.vnext.NightPlateau.Sample
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NightPlateauTest {

    private val min = 60_000L

    /** Samples every 5 minutes from [startMs]: the list of BG values. */
    private fun series(startMs: Long, values: List<Double>): List<Sample> =
        values.mapIndexed { i, v -> Sample(startMs + i * 5 * min, v) }

    @Test
    fun extraReleaseIsAPartOfWhatThePlateauLayersCut() {
        // the night of 7/12/2026: wanted 0.45 U, cut to 0.03 U. Slider 15 percent, quality 0.5, weight 1.
        assertThat(NightPlateau.extraRelease(0.42, 0.0, 0.15, 0.5, 1.0)).isWithin(1e-9).of(0.42 * 0.075)
        assertThat(NightPlateau.extraRelease(0.42, 0.0, 0.25, 1.0, 1.0)).isWithin(1e-9).of(0.42 * 0.25)
    }

    @Test
    fun extraReleaseIsZeroWithoutACutOrWithASafetyCut() {
        assertThat(NightPlateau.extraRelease(0.0, 0.0, 0.25, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.extraRelease(0.42, 0.3, 0.25, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.extraRelease(0.42, 0.0, 0.0, 1.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.extraRelease(0.42, 0.0, 0.25, 1.0, 0.0)).isEqualTo(0.0)
        assertThat(NightPlateau.extraRelease(Double.NaN, 0.0, 0.25, 1.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun extraReleaseGrowsSmoothlyWithTheWeightAndIsNeverMoreThanTheCut() {
        var last = 0.0
        var w = 0.0
        while (w <= 1.0) {
            val e = NightPlateau.extraRelease(0.5, 0.0, 0.25, 1.0, w)
            assertThat(e).isAtLeast(last)
            assertThat(e).isAtMost(0.5)
            last = e
            w += 0.05
        }
    }

    @Test
    fun theTraceSumsTheCutsOfTheChosenLayers() {
        val trace = DoseCutTrace()
        trace.mark("START", 0.45)
        trace.mark("PERSIST", 0.05)
        trace.mark("HYPO_PROTECTION", 0.0)
        assertThat(trace.cutBy(NightPlateau.PLATEAU_LAYERS)).isWithin(1e-9).of(0.40)
        assertThat(trace.cutBy(NightPlateau.SAFETY_LAYERS)).isWithin(1e-9).of(0.05)
    }

    @Test
    fun lowLimitIsTheHighestOfFourAndTargetMinusOne() {
        assertThat(NightPlateau.lowLimit(5.4)).isWithin(1e-9).of(4.4)
        assertThat(NightPlateau.lowLimit(5.0)).isWithin(1e-9).of(4.0)
        assertThat(NightPlateau.lowLimit(4.2)).isWithin(1e-9).of(4.0)
        assertThat(NightPlateau.lowLimit(6.0)).isWithin(1e-9).of(5.0)
    }

    @Test
    fun weightIsZeroNearTargetAndAtTheLowLimit() {
        assertThat(NightPlateau.weight(5.4, 5.4, 0.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.weight(6.0, 5.4, 0.0, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.weight(4.4, 5.4, 0.0, 1.0)).isEqualTo(0.0)
    }

    @Test
    fun weightGrowsSmoothlyWithTheHeightAboveTarget() {
        var last = 0.0
        var bg = 5.4
        while (bg <= 8.5) {
            val w = NightPlateau.weight(bg, 5.4, 0.0, 1.0)
            assertThat(w).isAtLeast(last)
            assertThat(w - last).isLessThan(0.2)
            last = w
            bg += 0.1
        }
        assertThat(NightPlateau.weight(7.6, 5.4, 0.0, 1.0)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun weightFallsWhenTheBgFallsAndFollowsTheNightFraction() {
        val flat = NightPlateau.weight(7.5, 5.4, 0.0, 1.0)
        val falling = NightPlateau.weight(7.5, 5.4, -0.6, 1.0)
        assertThat(flat).isWithin(1e-9).of(1.0)
        assertThat(falling).isLessThan(flat)
        assertThat(falling).isGreaterThan(0.0)
        assertThat(NightPlateau.weight(7.5, 5.4, -1.3, 1.0)).isEqualTo(0.0)
        assertThat(NightPlateau.weight(7.5, 5.4, 0.0, 0.0)).isEqualTo(0.0)
        assertThat(NightPlateau.weight(7.5, 5.4, 0.0, 0.5)).isWithin(1e-9).of(0.5)
    }

    @Test
    fun releasedCeilingMovesTowardTheWantedDose() {
        assertThat(NightPlateau.releasedCeiling(0.15, 0.60, 0.25, 0.5, 1.0)).isWithin(1e-9).of(0.15 + 0.45 * 0.125)
        assertThat(NightPlateau.releasedCeiling(0.15, 0.60, 0.0, 1.0, 1.0)).isEqualTo(0.15)
        assertThat(NightPlateau.releasedCeiling(0.15, 0.60, 0.25, 1.0, 0.0)).isEqualTo(0.15)
        assertThat(NightPlateau.releasedCeiling(0.50, 0.30, 0.25, 1.0, 1.0)).isEqualTo(0.50)
        assertThat(NightPlateau.releasedCeiling(0.15, 5.0, 1.0, 1.0, 1.0)).isWithin(1e-9).of(5.0)
    }

    @Test
    fun lockStartsBelowTheLimitAndEndsAfterThirtyMinutesAboveLimitPlusMargin() {
        val limit = 4.4
        val t0 = 1_000_000L
        var lock = Lock()
        assertThat(NightPlateau.lockWeight(lock, t0)).isEqualTo(1.0)
        lock = NightPlateau.updateLock(lock, t0, 4.3, limit)
        assertThat(NightPlateau.lockWeight(lock, t0)).isEqualTo(0.0)
        // above the limit but not far enough: still locked
        lock = NightPlateau.updateLock(lock, t0 + 5 * min, 4.8, limit)
        assertThat(lock.lockedAtMs).isGreaterThan(0L)
        // far enough above for 30 minutes
        lock = NightPlateau.updateLock(lock, t0 + 10 * min, 5.4, limit)
        assertThat(lock.recoverSinceMs).isEqualTo(t0 + 10 * min)
        lock = NightPlateau.updateLock(lock, t0 + 30 * min, 5.5, limit)
        assertThat(lock.lockedAtMs).isGreaterThan(0L)
        lock = NightPlateau.updateLock(lock, t0 + 40 * min, 5.5, limit)
        assertThat(lock.lockedAtMs).isEqualTo(0L)
        // then a smooth return in 30 minutes
        assertThat(NightPlateau.lockWeight(lock, t0 + 40 * min)).isEqualTo(0.0)
        assertThat(NightPlateau.lockWeight(lock, t0 + 55 * min)).isWithin(1e-9).of(0.5)
        assertThat(NightPlateau.lockWeight(lock, t0 + 70 * min)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun aDipBackBelowTheMarginResetsTheRecoveryTimer() {
        val limit = 4.4
        val t0 = 1_000_000L
        var lock = NightPlateau.updateLock(Lock(), t0, 4.0, limit)
        lock = NightPlateau.updateLock(lock, t0 + 5 * min, 5.5, limit)
        assertThat(lock.recoverSinceMs).isEqualTo(t0 + 5 * min)
        lock = NightPlateau.updateLock(lock, t0 + 10 * min, 4.9, limit)
        assertThat(lock.recoverSinceMs).isEqualTo(0L)
        assertThat(lock.lockedAtMs).isGreaterThan(0L)
    }

    // The four lows of Ecko that the user judged on 4/12/2026 (shape only). None is a compression low.

    @Test
    fun slowFallWithEqualLevelIsNotACompressionLow() {
        // 28/11 02:20: 5.6 -> slow fall to 3.8 -> 6.0. Steps of at most 0.4, 10 minute falls of 0.6.
        val values = listOf(5.6, 5.6, 5.5, 5.5, 5.4, 5.3, 5.2, 5.0, 4.8, 4.4, 4.1, 3.8, 4.0, 4.6, 5.3, 5.7, 5.9, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0)
        val s = series(0L, values)
        val lows = NightPlateau.findLows(s, 4.4, emptyList())
        assertThat(lows).hasSize(1)
        assertThat(lows[0].compression).isFalse()
        assertThat(lows[0].counts).isTrue()
    }

    @Test
    fun aLowThatEndsFarHigherIsNotACompressionLow() {
        // 2/12: 5.4 before, 7.2 after the low
        val values = listOf(5.4, 5.4, 5.4, 5.4, 5.4, 5.3, 5.0, 4.3, 5.0, 5.8, 6.5, 7.0, 7.2, 7.2, 7.2, 7.2)
        val lows = NightPlateau.findLows(series(0L, values), 4.4, emptyList())
        assertThat(lows).hasSize(1)
        assertThat(lows[0].compression).isFalse()
    }

    @Test
    fun anAbruptShortLowWithEqualLevelIsACompressionLow() {
        // Level 6.0 before, a sudden fall of 1.5 in one step, 4 samples below the limit, back to 6.0.
        val values = listOf(6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 4.5, 3.4, 3.2, 3.5, 4.0, 5.2, 5.9, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0)
        val lows = NightPlateau.findLows(series(0L, values), 4.4, emptyList())
        assertThat(lows).hasSize(1)
        assertThat(lows[0].compression).isTrue()
        assertThat(lows[0].counts).isFalse()
    }

    @Test
    fun aCompressionLowStillCountsAfterADoseOfTheCard() {
        val values = listOf(6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 4.5, 3.4, 3.2, 3.5, 4.0, 5.2, 5.9, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0)
        val startMs = 8 * 5 * min
        val lows = NightPlateau.findLows(series(0L, values), 4.4, listOf(startMs - 60 * min))
        assertThat(lows[0].compression).isTrue()
        assertThat(lows[0].afterCardDose).isTrue()
        assertThat(lows[0].counts).isTrue()
    }

    @Test
    fun aLowWithoutKnownLevelAfterwardsIsNotACompressionLow() {
        // The night ends right after the low: no level after, so the user's rule cannot be met.
        val values = listOf(6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 4.5, 3.4, 3.2)
        val lows = NightPlateau.findLows(series(0L, values), 4.4, emptyList())
        assertThat(lows).hasSize(1)
        assertThat(lows[0].compression).isFalse()
    }

    @Test
    fun noLowsWhenTheBgStaysAboveTheLimit() {
        assertThat(NightPlateau.findLows(series(0L, List(30) { 5.2 }), 4.4, emptyList())).isEmpty()
    }

    @Test
    fun aRealLowLowersTheQualityMoreWhenDeeper() {
        val shallow = NightPlateau.nextQuality(0.8, listOf(4.2), 4.4, 4.2, 1.5)
        val deep = NightPlateau.nextQuality(0.8, listOf(3.4), 4.4, 3.4, 1.5)
        assertThat(shallow).isWithin(1e-9).of(0.8 - (0.15 + 0.10 * 0.2))
        assertThat(deep).isWithin(1e-9).of(0.8 - 0.25)
        assertThat(deep).isLessThan(shallow)
    }

    @Test
    fun theQualityNeverGoesOutsideItsRange() {
        assertThat(NightPlateau.nextQuality(0.35, listOf(3.0, 3.1), 4.4, 3.0, 1.5)).isEqualTo(NightPlateau.Q_MIN)
        assertThat(NightPlateau.nextQuality(0.95, emptyList(), 4.4, 6.0, 2.0)).isEqualTo(NightPlateau.Q_MAX)
    }

    @Test
    fun aGoodHighNightRaisesTheQualityAndAGoodLowNightDoesNot() {
        assertThat(NightPlateau.nextQuality(0.5, emptyList(), 4.4, 5.6, 1.5)).isWithin(1e-9).of(0.6)
        // low point close to the limit: no raise
        assertThat(NightPlateau.nextQuality(0.5, emptyList(), 4.4, 4.9, 1.5)).isEqualTo(0.5)
        // not high on average: no raise
        assertThat(NightPlateau.nextQuality(0.5, emptyList(), 4.4, 5.6, 0.4)).isEqualTo(0.5)
    }
}
