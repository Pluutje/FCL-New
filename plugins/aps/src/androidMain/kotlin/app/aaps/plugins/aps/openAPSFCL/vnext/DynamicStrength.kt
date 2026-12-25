package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * A fixed strength that moves a little around its fixed value (3/12/2026).
 *
 * The cards SLOW_RISE, EARLY_ALERT and COVER_DECAY got a fixed strength, because both users had nearly the same value.
 * For EARLY_ALERT and COVER_DECAY the strength now moves smoothly around that value, with the reliability of the
 * glucose trend as the driver (the `consistency` column of the CSV):
 *  - A clean, steady trend: the strength goes up to the fixed value plus the margin.
 *  - A noisy trend: the strength goes down to the fixed value minus the margin.
 *
 * WHY this driver: [CoverDecay] already weights its effect by the BG above target, the slope and the IOB cover. A second
 * dependence on the same signals would count them twice. The reliability of the trend is not used inside those weights.
 * The strength per cycle can be worked out from the `consistency` column, so no extra CSV column is needed.
 *
 * Nothing here is a hard step: a smooth ramp between [CONSISTENCY_FROM] and [CONSISTENCY_TO].
 */
object DynamicStrength {

    /** Margin around the fixed strength, as a factor (0.15 = 15 percentage points). */
    const val MARGIN = 0.15

    /** Below this consistency the trend counts as noisy (reliability 0). */
    const val CONSISTENCY_FROM = 0.4

    /** From this consistency the trend counts as steady (reliability 1). */
    const val CONSISTENCY_TO = 0.8

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** 0.0 (noisy) to 1.0 (steady). An unknown consistency gives 0.5, so the strength stays at the fixed value. */
    fun reliability(consistency: Double): Double =
        if (!consistency.isFinite()) 0.5 else smooth01((consistency - CONSISTENCY_FROM) / (CONSISTENCY_TO - CONSISTENCY_FROM))

    /**
     * [fixed] plus or minus [MARGIN] as an absolute amount, never below 0. Reliability 0.5 gives exactly [fixed].
     * For a strength that really is fixed in the code, where the margin is a known share of a known value.
     */
    fun around(fixed: Double, consistency: Double): Double =
        (fixed + MARGIN * (2.0 * reliability(consistency) - 1.0)).coerceAtLeast(0.0)

    /**
     * [setting] plus or minus [MARGIN] as a SHARE of the setting itself, never below 0. Reliability 0.5 gives exactly
     * [setting].
     *
     * WHY a second function (21/12/2026): [around] adds a fixed 0.15, which was right while the strength was fixed in
     * the code. [CoverDecay] is a slider again since today, and there the two users want very different values: the
     * closed-loop measurement of 21/12 wants 1.00 for one and about 0.25 for the other. A fixed 0.15 is nothing at
     * 1.00 and enormous at 0.25, where it would swing the setting between 0.10 and 0.40 - and 0.50 cost that user
     * lows in all three insulin worlds. A share keeps the swing the same size wherever the slider stands.
     * [around] is left alone for EARLY_ALERT, which is still fixed in the code.
     */
    fun aroundRelative(setting: Double, consistency: Double): Double =
        (setting * (1.0 + MARGIN * (2.0 * reliability(consistency) - 1.0))).coerceAtLeast(0.0)
}
