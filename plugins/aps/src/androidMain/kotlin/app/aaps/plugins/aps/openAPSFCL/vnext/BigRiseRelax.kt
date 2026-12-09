package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Experiment "looser brakes on a big rise" (8/12/2026).
 *
 * WHY: the simulator on 5 weeks of real logs showed that the IOB step brake and the step decay brake cut the dose most on
 * big, fast rises with a high BG, where the first units are needed early. The same cuts protect well on small rises.
 *
 * HOW: the part of the dose that the two brakes cut ([relax] input = IOB factor x step decay brake) is given back in part.
 * The part that is given back is [MAX_GIVE_BACK] x [weight]. [weight] is the product of five gradual parts (0 to 1):
 *  - the strength of the card (1.0 and above counts as 1),
 *  - the BG is high: 0 at [BG_FROM], 1 at [BG_TO] mmol/L,
 *  - the BG is rising: 0 at [RISE_FROM], 1 at [RISE_TO] mmol/L per 5 minutes,
 *  - no recent low: the lowest BG of the last [LOW_WINDOW_MIN] minutes is [LOW_TO] or lower = 0, [LOW_FROM] or higher = 1,
 *  - the IOB cover is still low: 1 up to an IOB ratio of [IOB_FROM], 0 at [IOB_TO].
 *
 * LIMITS: strength 0 is off (the default) and gives exactly the old brake. The result is never stricter than the old
 * brake and never above 1.0. Every layer after this one (peak cap, max IOB, hypo protection) stays as it is.
 */
object BigRiseRelax {

    const val BG_FROM = 10.0
    const val BG_TO = 12.0
    const val RISE_FROM = 0.10
    const val RISE_TO = 0.30
    const val LOW_TO = 4.0
    const val LOW_FROM = 5.0
    const val LOW_WINDOW_MIN = 180.0
    const val IOB_FROM = 0.50
    const val IOB_TO = 0.80

    /** Largest part of the cut that is given back, at weight 1. */
    const val MAX_GIVE_BACK = 0.5

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** Weight 0 to 1. [lowestBg] is the lowest BG of the last [LOW_WINDOW_MIN] minutes, or null without readings. */
    fun weight(strength: Double, bg: Double, riseMmolPer5Min: Double, lowestBg: Double?, iobRatio: Double): Double {
        if (strength <= 0.0) return 0.0
        val bgPart = smooth01((bg - BG_FROM) / (BG_TO - BG_FROM))
        val risePart = smooth01((riseMmolPer5Min - RISE_FROM) / (RISE_TO - RISE_FROM))
        val lowPart = if (lowestBg == null) 1.0 else smooth01((lowestBg - LOW_TO) / (LOW_FROM - LOW_TO))
        val iobPart = 1.0 - smooth01((iobRatio - IOB_FROM) / (IOB_TO - IOB_FROM))
        return strength.coerceAtMost(1.0) * bgPart * risePart * lowPart * iobPart
    }

    /** New brake factor. [brake] is the old combined factor (0 to 1). Never lower than [brake], never above 1. */
    fun relax(brake: Double, weight: Double): Double {
        val b = brake.coerceIn(0.0, 1.0)
        return b + (1.0 - b) * MAX_GIVE_BACK * weight.coerceIn(0.0, 1.0)
    }

    /** Lowest BG in the last [LOW_WINDOW_MIN] minutes. [history] is a list of (time in ms, BG in mmol/L). */
    fun lowestInWindow(history: List<Pair<Long, Double>>, nowMs: Long): Double? =
        history.filter { (nowMs - it.first) / 60_000.0 in 0.0..LOW_WINDOW_MIN }.minOfOrNull { it.second }
}
