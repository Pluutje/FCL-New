package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * One pool of extra insulin for a temporary override (17/12/2026).
 *
 * The user sets only three things per preset: strength (%), the maximum extra dose (U) and the duration.
 * The system decides itself WHEN the extra dose is given. The rule is: as early as possible and as much as
 * the rise needs, and stop quickly when the rise slows down.
 *
 * Two parts, both smooth (no on/off step):
 *
 *  1. [requestU]: how much of the pool is released in this cycle. It is a part of what is left.
 *     The part is large when the BG rises fast, and falls to 0 when
 *     - the rise is not there (yet) or it is slower than in the first part of the rise (flattening),
 *     - the insulin on board already covers the rise.
 *     The pool is only used while the rise goes on, so an early big first dose is possible.
 *  2. [multiplierKeep]: the strength (for example 150%) also gives extra insulin. That extra counts against the
 *     same pool, so the total extra insulin can never be more than the maximum. When the pool is nearly empty,
 *     the strength fades to 100%.
 *
 * Why: on 11, 13, 15 and 16 December the fixed portions (3.0, 2.0 and 1.5 U at fixed times) and the strength of
 * 150% together gave 10.9 U in 75 minutes for a noodle meal. Three of four meals ended with a BG below 4.0.
 *
 * Pure functions. The safety layers after this step (down-trend gate, caps, low BG brake) stay as they are.
 */
object OverridePool {

    /** Largest part of what is left that one cycle may release. */
    const val MAX_PART = 0.60

    /** Rise per 5 minutes (mmol/L): below [RISE_FROM] nothing is released, at [RISE_FULL] the full part. */
    const val RISE_FROM = 0.05
    const val RISE_FULL = 0.35

    /** Ratio of the rise now to the fastest rise of this meal: below [FLAT_FROM] nothing, from [FLAT_FULL] everything. */
    const val FLAT_FROM = 0.50
    const val FLAT_FULL = 0.85

    /** The fastest rise must be at least this (mmol/L per 5 min) before flattening is judged. */
    const val MIN_PEAK_DELTA = 0.30

    /** IOB cover of the rise (see FCLvNext `ovrIobCover`): full release below [COVER_FROM], none from [COVER_FULL]. */
    const val COVER_FROM = 1.5
    const val COVER_FULL = 3.0

    /**
     * The IOB cover is not used while the rise is fast. At the start of a rise the BG is still close to the target,
     * so the cover looks large, but the rise is not covered yet (17/12/2026: cover 2.8 to 3.4 at 13:22 to 13:32,
     * the BG then rose to 14.7). The cover counts less and less from [COVER_RELAX_FROM] and not at all from
     * [COVER_RELAX_FULL] (mmol/L per 5 min). The user starts the override only when carbs are coming.
     */
    const val COVER_RELAX_FROM = 0.05
    const val COVER_RELAX_FULL = 0.30

    /** The strength fades to 100% when the pool is below this part of the maximum. */
    const val MULTIPLIER_FADE_PART = 0.25

    /** A rest smaller than this (U) counts as empty. */
    const val EPS_U = 0.05

    /**
     * @param remainingU what is left in the pool (U)
     * @param delta5m the rise now (mmol/L per 5 min)
     * @param peakDelta5m the fastest rise of this meal so far (mmol/L per 5 min)
     * @param iobCover how much the insulin on board covers the rise (1.0 = about the rise)
     * @return the part of the pool to release now (U), from 0 to [remainingU]
     */
    fun requestU(remainingU: Double, delta5m: Double, peakDelta5m: Double, iobCover: Double): Double {
        if (remainingU < EPS_U) return 0.0
        val rise = smooth01((delta5m - RISE_FROM) / (RISE_FULL - RISE_FROM))
        val keepFlat = if (peakDelta5m >= MIN_PEAK_DELTA) {
            smooth01((delta5m / peakDelta5m - FLAT_FROM) / (FLAT_FULL - FLAT_FROM))
        } else 1.0
        val coverUsed = iobCover * (1.0 - smooth01((delta5m - COVER_RELAX_FROM) / (COVER_RELAX_FULL - COVER_RELAX_FROM)))
        val keepCover = 1.0 - smooth01((coverUsed - COVER_FROM) / (COVER_FULL - COVER_FROM))
        return remainingU * MAX_PART * rise * keepFlat * keepCover
    }

    /** A negative pool (less insulin, for example for sport) is taken out evenly over this many cycles (45 minutes). */
    const val NEGATIVE_CYCLES = 9

    /**
     * Part of a NEGATIVE pool to take out now (U, negative or 0). [maxExtraU] is the negative maximum of the preset.
     * There is no rise rule here: the user chose less insulin on purpose, and the low BG brakes after this step still work.
     */
    fun negativeRequestU(remainingU: Double, maxExtraU: Double): Double {
        if (remainingU > -EPS_U || maxExtraU >= 0.0) return 0.0
        return maxOf(remainingU, maxExtraU / NEGATIVE_CYCLES)
    }

    /**
     * Strength after the pool check: [multiplier] while the pool is well filled, 100% when it is nearly empty.
     * A multiplier of 1.0 or lower is never changed (an override below 100% has no pool).
     */
    fun multiplierKeep(multiplier: Double, remainingU: Double, maxExtraU: Double): Double {
        if (multiplier <= 1.0 || maxExtraU <= 0.0) return multiplier
        val keep = smooth01(remainingU / (maxExtraU * MULTIPLIER_FADE_PART))
        return 1.0 + (multiplier - 1.0) * keep
    }

    /** The extra insulin (U) that a multiplier gave on a dose of [doseBefore] U. Zero at 100% or lower. */
    fun multiplierExtraU(doseBefore: Double, multiplier: Double): Double =
        if (multiplier <= 1.0) 0.0 else doseBefore * (multiplier - 1.0)

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
