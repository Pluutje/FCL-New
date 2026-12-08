package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * How much a positive override ("Moeilijke maaltijd") relaxes the low-BG dose gates, as a smooth weight 0 to 1.
 *
 * WHY (6/12/2026, the user): the override started at 18:10 with BG 4.0 after a low of 3.8. For 20 minutes the normal
 * dose was zero: zone LOW gave access BLOCKED (BG <= 4.4) and the hard floor of hypoProtection (BG < 4.9) allowed
 * no dose. Only the override portions came through. The BG went on to 14.4. Someone who starts a positive override
 * eats, so these gates must not stand in the way. If the override is still blocked, a manual bolus is better.
 *
 * Weight = level part x not-falling part. Both are smooth.
 *  - level: 0 at [BG_FROM_MMOL] and lower, 1 from [BG_FROM_MMOL] + [BG_SPAN_MMOL]
 *  - not falling: 0 at a 5 min delta of [DELTA_FROM] and lower, 1 from [DELTA_FROM] + [DELTA_SPAN]
 * A falling BG (or a BG below [BG_FROM_MMOL]) gives 0, so every gate is back at full strength at once.
 *
 * What the weight does (all smooth, see FCLvNext):
 *  - dose access: the cap grows from the level cap to maxSMB (BLOCKED: from 0)
 *  - hypoProtection: the hard floor goes down from 4.9 to [HARD_FLOOR_MMOL], the block threshold from the config
 *    value to [BLOCK_THRESHOLD_MMOL], and the carb compensation goes to [MEAL_COMPENSATION_FACTOR]
 * Without a positive override the weight is 0 and nothing changes.
 */
object OverrideGateRelax {

    const val BG_FROM_MMOL = 3.8
    const val BG_SPAN_MMOL = 0.6
    const val DELTA_FROM = -0.02
    const val DELTA_SPAN = 0.10

    /** Lowest hard floor (mmol/L) when the weight is 1. */
    const val HARD_FLOOR_MMOL = 3.8

    /** Lowest block threshold (mmol/L) of the hypo projection when the weight is 1. */
    const val BLOCK_THRESHOLD_MMOL = 4.0

    /** Share of the insulin action that counts in the hypo projection when the weight is 1 (carbs are coming). */
    const val MEAL_COMPENSATION_FACTOR = 0.55

    /** From this weight the access level counts as NORMAL (the commit path needs NORMAL). */
    const val NORMAL_ACCESS_FROM = 0.7

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    fun weight(positiveOverride: Boolean, bgNow: Double, recentDelta5m: Double): Double {
        if (!positiveOverride) return 0.0
        return smooth01((bgNow - BG_FROM_MMOL) / BG_SPAN_MMOL) *
            smooth01((recentDelta5m - DELTA_FROM) / DELTA_SPAN)
    }

    fun lerp(from: Double, to: Double, weight: Double): Double = from + (to - from) * weight.coerceIn(0.0, 1.0)

    /** Dose cap (U) of an access level that is relaxed with [weight]. [levelCap] is 0 for BLOCKED. */
    fun accessCap(levelCap: Double, maxSmb: Double, weight: Double): Double =
        maxOf(levelCap, weight.coerceIn(0.0, 1.0) * maxSmb)
}
