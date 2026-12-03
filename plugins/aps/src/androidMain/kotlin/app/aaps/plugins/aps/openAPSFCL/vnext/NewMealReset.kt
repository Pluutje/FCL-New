package app.aaps.plugins.aps.openAPSFCL.vnext

import kotlin.math.floor

/**
 * The "new meal after a trough" reset, made gradual (3/12/2026).
 *
 * WHY: the old reset needed `slope >= 3.0` AND `recentSlope >= 4.0` AND `iobRatio <= 0.30` at the same
 * moment. `slope` is a slow signal. On 3/12 at 16:35 and 16:40 the `recentSlope` was already 7.2 and 8.9
 * (a fast new rise), but `slope` was 0.6 and 2.2. So the reset came 10 minutes late, at 16:45. Until then
 * the old meal's decay cut the doses (5 U of 6.3 U asked was cut), and then all of it came at once close
 * to the peak.
 *
 * NOW: a weight from 0 to 1. At weight 1 it is the old full reset. Below 1 the counter, the weighted
 * counter, the boost budget, the peak commit and the late decay are moved back by that share. Everything
 * that guarded the old reset stays (trough seen, consistency, cooldown, enough commits).
 *
 * Tested on the CSV logs of 26/11 to 3/12 (Ecko) and 24/11 to 1/12 (Rick): it acts on the 3/12 case
 * (weights 0.5, 0.82 and 1.0 at 16:35, 16:40 and 16:45) and on no other cycle of either week.
 */
object NewMealReset {

    /** Slope (mmol/L per hour) where the slow signal starts to count, and where it counts fully. */
    const val SLOPE_FROM = 1.0
    const val SLOPE_TO = 3.0

    /** Fast slope (mmol/L per hour) where the fast signal starts to count, and where it counts fully. */
    const val RECENT_SLOPE_FROM = 2.5
    const val RECENT_SLOPE_TO = 5.0

    /** The old hard gates. When both are met the weight is 1, as before. */
    const val OLD_SLOPE_MIN = 3.0
    const val OLD_RECENT_SLOPE_MIN = 4.0

    /** IOB ratio up to which the weight is not lowered, and where it is lowered to 0 (old gate: 0.30 hard). */
    const val IOB_RATIO_FULL = 0.30
    const val IOB_RATIO_ZERO = 0.50

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** True when the old hard gates on the slopes and the IOB ratio were all met: the old rule would have fired. */
    fun oldRuleMet(slope: Double, recentSlope: Double, iobRatio: Double): Boolean =
        slope >= OLD_SLOPE_MIN && recentSlope >= OLD_RECENT_SLOPE_MIN && iobRatio <= IOB_RATIO_FULL

    /** 0 to 1: how much of the old meal's counters is given back. Only used when a trough was seen. */
    fun weight(slope: Double, recentSlope: Double, iobRatio: Double): Double {
        if (!slope.isFinite() || !recentSlope.isFinite() || !iobRatio.isFinite()) return 0.0
        val slopeScore = smooth01((slope - SLOPE_FROM) / (SLOPE_TO - SLOPE_FROM))
        val recentScore = smooth01((recentSlope - RECENT_SLOPE_FROM) / (RECENT_SLOPE_TO - RECENT_SLOPE_FROM))
        val mixed = (slopeScore + recentScore) / 2.0
        // The old rule met both hard gates: that stays a full reset
        val oldRuleMet = slope >= OLD_SLOPE_MIN && recentSlope >= OLD_RECENT_SLOPE_MIN
        val base = if (oldRuleMet) 1.0 else mixed
        val iobRoom = 1.0 - smooth01((iobRatio - IOB_RATIO_FULL) / (IOB_RATIO_ZERO - IOB_RATIO_FULL))
        return (base * iobRoom).coerceIn(0.0, 1.0)
    }

    /** The commit counter after giving back a share [weight] of it. Never more than before. */
    fun scaledCount(count: Int, weight: Double): Int {
        if (count <= 0) return 0
        return floor(count * (1.0 - weight.coerceIn(0.0, 1.0)) + 1e-9).toInt().coerceIn(0, count)
    }

    /** A value moved from [current] toward [target] by [weight]. */
    fun blend(current: Double, target: Double, weight: Double): Double =
        current + (target - current) * weight.coerceIn(0.0, 1.0)
}
