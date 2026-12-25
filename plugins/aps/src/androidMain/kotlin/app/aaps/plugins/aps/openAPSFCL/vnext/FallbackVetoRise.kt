package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Over how many raw readings the fallback turn veto measures the rise (23/12/2026, the user).
 *
 * WHY: the veto keeps a share of the dose that follows the LAST raw BG step alone, see
 * `fallbackTurnVeto` in FCLvNext. No rise keeps 0 percent, so one reading that repeats the number
 * before it takes the whole dose away. A sensor that rounds to 0.1 mmol over five minutes is the
 * noisiest signal in the loop, and this is the only place that reads a single step of it.
 *
 * The week of 16 to 23 December shows what that costs. The veto fired in 389 of 1999 cycles and took
 * away 79.5 U, 11.4 U a day, the third largest cut of the whole algorithm. In 258 of those cycles it
 * kept nothing at all. Of the 96 cycles where it took at least 0.20 U, 61 had the two readings exactly
 * equal and the median change over the pair was 0.00 mmol. Twice in a row on 17 December, 06:57 and
 * 07:02, a dose of 4.84 U went to zero at a BG of 8.60 that read the same number twice.
 *
 * WHAT: the same rule and the same ramp, on the rise per five minutes measured over the last [steps]
 * readings instead of over one. The dose still goes to nothing when the BG really is not rising; it
 * only stops doing that when the sensor repeats a number once. [DEFAULT_STEPS] is 1, which is the
 * behaviour from before this date to the last digit, so nothing changes until it is switched over.
 *
 * How much insulin this gives back is NOT known from the log: the veto sits in the middle of the
 * chain and the peak suppression, the taper clamp and the IOB cap come after it. Only a paired run
 * with this setting at 1 and at 3 can say that.
 */
object FallbackVetoRise {

    /** Readings the rise is measured over. 1 = the last step only, as before 23/12/2026. */
    @Volatile
    var steps: Int = DEFAULT_STEPS

    const val DEFAULT_STEPS = 1

    /** More than this is never useful: six steps is half an hour and no longer says anything about now. */
    const val MAX_STEPS = 6

    /**
     * The rise per five minutes over the last [steps] readings, from oldest to newest. Fewer readings than
     * asked for means it uses what there is. Under two readings there is no rise to measure, so 0.
     */
    fun risePerStep(values: List<Double>): Double {
        val n = values.size
        if (n < 2) return 0.0
        val span = minOf(steps.coerceIn(1, MAX_STEPS), n - 1)
        val rise = values[n - 1] - values[n - 1 - span]
        return if (rise.isFinite()) rise / span else 0.0
    }
}
