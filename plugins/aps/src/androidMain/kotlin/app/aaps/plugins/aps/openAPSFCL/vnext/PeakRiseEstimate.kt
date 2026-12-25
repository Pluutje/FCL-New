package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * How much rise is still to come, for the peak prediction.
 *
 * The old peak floor used one constant: the peak is at least the BG now plus 1.2 mmol. Over five weeks of logs
 * (1884 rising cycles, measured 24/12/2026) that floor set the whole prediction in 62 percent of all rising
 * cycles, so "predicted peak" was in fact "BG now plus 1.2". Measured against the real rise over the next 30
 * minutes that number holds no information at all: r = -0.07, and the ballistic value under it r = -0.01.
 *
 * The rise over the last 5 minutes and the BG itself do hold information. Fitted on the same five weeks:
 *
 *     still to come over 30 min = 1.53 + 1.81 * delta5m - 0.15 * bg
 *
 * Tested by leaving one week out of the fit and predicting that week: r = +0.36, against r = +0.02 for the old
 * floor, whose R2 of -0.004 is worse than simply filling in the mean. On the cycles where the old floor set the
 * prediction the step is bigger: r = +0.42 against r = -0.10.
 *
 * Both inputs work in one direction only, as a slider should. The real further rise per bucket of delta5m is
 * 0.50, 0.80, 1.00 and 1.50 mmol; per bucket of BG it is 1.20, 0.60, 0.50, 0.50 and 0.40 mmol.
 *
 * Note what the BG term does: it asks for more early in a climb and less at the top. At delta5m = 1.3 with
 * BG = 10.5 it says 2.30 instead of 1.2, and at BG = 12.7 with a flattening rise only 0.34 instead of 1.2.
 *
 * Even so only 13 percent of the spread is explained, so this is better, not good.
 *
 * The strength blends between the old constant and this estimate. At 0 the value is exactly the old 1.2 and
 * nothing changes at all.
 *
 * MEASURED AND NOT TAKEN (24/12/2026). Closed loop, 25 pairs (5 weeks x 5 worlds), card at 100 against 0:
 * all 25 pairs differed, but no outcome moved. TIR -0.13, TAR +0.10, TITR -0.58, time above 13 -0.15, time
 * below 4.5 -0.11, every p above 0.2.
 *
 * The replay test, which pins the BG so both arms meet the same situation, shows why. Over 10063 cycles the
 * status text differs in 1750 of them, but the dose differs in only 72, and the net is +0.08 U a week. So in
 * 96 percent of the cycles where the prediction changes, the dose does not move at all: the peak prediction
 * hardly drives the dose. A better prediction cannot lift the early dose while that holds, so the next step
 * belongs in the dose chain, not here. The card stays at 0.
 *
 * Also measured on the second user (3597 rising cycles, 7 logs): his own fit is +1.84 +1.56 * delta5m
 * -0.14 * bg, so the shape carries over but the level does not. The slider absorbs that: best at 100 percent
 * for the first user and 80 percent for the second.
 */
object PeakRiseEstimate {

    /** The constant the old floor used. At strength 0 the blend gives exactly this. */
    const val OLD_FLOOR_MMOL = 1.2

    const val BASE = 1.53
    const val PER_DELTA5M = 1.81
    const val PER_BG = -0.15

    /** Guard: the floor never falls away fully, so the prediction can never become the plain BG. */
    const val MIN_RISE = 0.3

    /** Guard: the dose chain reads this as the work that is left, so it may not run away. */
    const val MAX_RISE = 4.0

    /** The fitted rise that is still to come, in mmol, held between [MIN_RISE] and [MAX_RISE]. */
    fun estimate(delta5m: Double, bgNow: Double): Double {
        if (!delta5m.isFinite() || !bgNow.isFinite()) return OLD_FLOOR_MMOL
        return (BASE + PER_DELTA5M * delta5m + PER_BG * bgNow).coerceIn(MIN_RISE, MAX_RISE)
    }

    /**
     * The mmol that the peak floor puts on top of the BG: the old constant at strength 0, the estimate at
     * strength 1, and a straight blend in between.
     */
    fun floorExtra(delta5m: Double, bgNow: Double, strength: Double): Double {
        val weight = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        if (weight <= 0.0) return OLD_FLOOR_MMOL
        return OLD_FLOOR_MMOL + weight * (estimate(delta5m, bgNow) - OLD_FLOOR_MMOL)
    }
}
