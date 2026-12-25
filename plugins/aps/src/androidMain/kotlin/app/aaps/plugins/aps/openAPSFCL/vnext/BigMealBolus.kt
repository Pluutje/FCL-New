package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Extra insulin from a small pool, early in a meal that is already proving to be a BIG one.
 *
 * This is the manual override in miniature and on its own. The user starts a positive override when they
 * know a difficult meal is coming; this card does the same thing when the BG itself shows it, and only
 * then. Two sliders, as the override also has two settings:
 *
 *  - the POOL, as a share of the max SMB, so the extra insulin of one meal can never be more than one
 *    max SMB however long the meal lasts;
 *  - the STRENGTH, which decides how fast that pool is allowed to empty.
 *
 * Both start at 0, which is bit for bit the old behavior, and either on 0 turns the card off.
 *
 * WHY THIS SHAPE. A fixed extra dose early in a meal was measured twice and bought nothing: t1_boost adds
 * 2130 U and takes 2153 U back over 25 paired simulations, net -23 U, and first_commit_extra gave TITR
 * -0.48. The release rule of the override is different in a way that matters: it gives as much as the rise
 * asks for, and it closes as soon as the rise flattens or the insulin on board already covers it. That is
 * [OverridePool.requestU], which this card reuses as it is rather than inventing a second one.
 *
 * WHICH MEALS. The flag is the same one measured for [BigMealEarlyPeak]: the rise since the start of the
 * meal, which tells the meals that go on to rise 2.0 mmol or more from the rest with an AUC of 0.898 over
 * five weeks of logs, and 0.857 to 0.945 on each week on its own (25/12/2026). At a rise of 1.2 mmol a
 * quarter of the meals is flagged, 77 percent of those really are big, their mean peak is 9.53 against
 * 7.54, and 38 percent of them pass 10 mmol against 2 percent of the rest.
 *
 * WHAT IS DELIBERATELY NOT HERE. A manual override also relaxes the low BG gates ([OverrideGateRelax]) and
 * the post-hypo brake ([OverrideBrakeScale]), which is why it always gets through. The reason that is
 * allowed is written in that code: someone who starts a positive override eats. This card has no such
 * signal, so both safety layers stay exactly as they are. The extra insulin is asked for and the guards
 * decide; what does not come through stays in the pool and is asked again next cycle, as with the
 * override's own portions.
 *
 * Lifting the predicted peak instead of giving insulin was measured on 25 pairs and gave nothing: TITR
 * +0.05 (p = 0.893) while time under 4.5 still rose 0.61. So this card takes the other route.
 */
object BigMealBolus {

    /** Where the flag starts to fade in, in mmol risen since the start of the meal. */
    const val RISE_START = 1.0

    /** And where it is fully open. */
    const val RISE_FULL = 2.0

    /** Full until here, in minutes since the meal started. */
    const val FULL_UNTIL_MIN = 30.0

    /** And closed from here on. The peak of these meals comes at 45 to 60 minutes. */
    const val GONE_AFTER_MIN = 45.0

    /** Below this there is no pool worth opening. */
    const val EPS_U = 0.01

    /**
     * How wide the card is open for this meal, 0.0 to 1.0. Zero for a meal that is not running big and zero
     * once the meal is no longer young.
     */
    fun flag(riseSinceMealStart: Double, mealMinutes: Int): Double {
        if (!riseSinceMealStart.isFinite()) return 0.0
        val big = smooth01((riseSinceMealStart - RISE_START) / (RISE_FULL - RISE_START))
        if (big <= 0.0) return 0.0
        val young = 1.0 - smooth01((mealMinutes - FULL_UNTIL_MIN) / (GONE_AFTER_MIN - FULL_UNTIL_MIN))
        return big * young
    }

    /** The whole pool for one meal, in U: a share of the max SMB, so it can never be larger than that. */
    fun poolU(maxSmbU: Double, poolFactor: Double): Double {
        if (!maxSmbU.isFinite() || !poolFactor.isFinite()) return 0.0
        return (maxSmbU.coerceAtLeast(0.0) * poolFactor.coerceIn(0.0, 1.0))
    }

    /**
     * How much of what is left to ask for in this cycle, in U. The release rule is the override's own
     * ([OverridePool.requestU]): more when the BG rises fast, nothing when the rise flattens and nothing
     * when the insulin on board already covers it.
     *
     * @param remainingU what is left of the pool
     * @param flag how wide the card is open for this meal, from [flag]
     * @param strength 0.0 to 1.0, from the strength slider
     */
    fun releaseU(
        remainingU: Double,
        delta5m: Double,
        peakDelta5m: Double,
        iobCover: Double,
        flag: Double,
        strength: Double
    ): Double {
        if (!remainingU.isFinite() || remainingU < EPS_U) return 0.0
        if (!flag.isFinite() || flag <= 0.0) return 0.0
        if (!strength.isFinite()) return 0.0
        val s = strength.coerceIn(0.0, 1.0)
        if (s <= 0.0) return 0.0
        val part = OverridePool.requestU(remainingU, delta5m, peakDelta5m, iobCover)
        val asked = part * flag.coerceIn(0.0, 1.0) * s
        return if (asked < EPS_U) 0.0 else asked
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
