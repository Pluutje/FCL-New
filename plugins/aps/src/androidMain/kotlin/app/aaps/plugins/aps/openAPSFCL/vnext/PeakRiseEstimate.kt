package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * The rise that the BG still has to go, estimated from the last five minutes and from the BG itself.
 *
 * The old peak floor puts a fixed 1.2 mmol on top of the BG. Measured over five weeks of logs, in the
 * cycles where that floor is active, the real rise over the next 30 minutes has a median of 0.30 mmol:
 * the constant overstates it. Its mean absolute error is 0.91 mmol and its correlation with the real
 * rise is 0.00. This estimate scores 0.58 and 0.40 on the same cycles (25/12/2026).
 *
 * The weights come from a fit over those five weeks, checked by leaving one week out at a time
 * (r = +0.36 against +0.02 for the constant), and the estimate rises with the last five minutes and
 * falls with the BG, in one direction over the whole range.
 *
 * The floor only ever goes UP, never down. Measured on 25 paired simulations (25/12/2026), letting it
 * go down as well gave nothing: TITR +0.10 (p=0.83) with time under 4.5 +0.41, and one case where the
 * time under 3.9 doubled while TITR fell 2.95. The reason is that the old 1.2 is not only an estimate
 * but a calibration constant: the hard gates further on (8.5, 9.5, 11, 12.5) were tuned against it. In
 * the 87 percent of cycles where the estimate is lower, nothing new is known anyway, so those cycles
 * stay bit for bit as they were. The card acts only in the 12.8 percent where the estimate is higher,
 * which are the real fast rises; there a predicted peak over 11.5 was right 99.1 percent of the time.
 */
object PeakRiseEstimate {

    /** Fitted over five weeks of logs, 25/12/2026: 1.53 + 1.81 * delta5m - 0.15 * bg. */
    const val BASE = 1.53
    const val PER_DELTA5M = 1.81
    const val PER_BG = -0.15

    /** A floor under the BG itself says nothing, so the estimate never goes below zero. */
    const val MIN_MMOL = 0.0

    /** And never above this: over five weeks the fit passes 2.5 in 0.2 percent of the cycles. */
    const val MAX_MMOL = 2.5

    /** The old fixed floor. This is what strength 0 gives, so the card starts bit for bit as before. */
    const val OLD_FIXED = 1.2

    /** The estimated rise still to come, in mmol, bounded by [MIN_MMOL] and [MAX_MMOL]. */
    fun estimate(delta5m: Double, bgNow: Double): Double {
        if (!delta5m.isFinite() || !bgNow.isFinite()) return OLD_FIXED
        return (BASE + PER_DELTA5M * delta5m + PER_BG * bgNow).coerceIn(MIN_MMOL, MAX_MMOL)
    }

    /**
     * The mmol that the peak floor puts on top of the BG now. [strength] 0 gives the old 1.2 exactly,
     * 1 gives the estimate where that is higher than 1.2, and in between it slides over without a step.
     * Never below 1.2: see the note on the calibration constant above.
     */
    fun floorExtra(delta5m: Double, bgNow: Double, strength: Double): Double {
        val s = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        if (s <= 0.0) return OLD_FIXED
        val omhoog = maxOf(OLD_FIXED, estimate(delta5m, bgNow))
        return OLD_FIXED + (omhoog - OLD_FIXED) * s
    }
}
