package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * A falling ceiling over the doses that follow the first big dose of a meal (22/12/2026, the user's idea).
 *
 * WHY: on 21/12 the first three doses of a meal were 1.86, 2.09 and 2.03 U - flat, where a meal should taper. On
 * 22/12 the evening meal gave 1.92, 1.04, 0.89, 0.84 and then went back UP to 1.40 and 1.37. In both the shape is
 * wrong, and in neither does an existing brake catch it: the decay works on the commit count, the IOB brake only
 * steps in much later, and a brake on the insulin of the last twenty minutes was measured on 21/12 and cost four to
 * six points of time above 10 because it braked everywhere.
 *
 * WHAT IT DOES: the first dose of a meal that reaches [START_SHARE] of max SMB opens a burst. Every dose after it
 * may be at most [STEP] of the ceiling before it, so the ceiling falls 0.75, 0.56, 0.42, 0.32 ... of that first
 * dose, down to [MIN_SHARE]. It only ever lowers a dose.
 *
 * WHY NOT "the second and third": the user asked whether a fixed rule on dose 2 and 3 is right, and it is not. If a
 * meal gets five doses without tapering, the fourth and fifth are the problem. A falling ceiling does not care which
 * number a dose has, so a long burst keeps tapering and a short one is barely touched.
 *
 * ON THE REAL MEALS, with the numbers below:
 *
 *   21/12 afternoon  1.86 2.09 2.03            ->  1.86 1.44 1.15      (what the user asked for: "2, then 1.3, then 1")
 *   22/12 evening    1.92 1.04 0.89 0.84 1.40 1.37 -> unchanged until 0.81 and 0.69: exactly the two that went back up
 *   22/12 night      0.57 0.15 0.22 0.15 ...   ->  untouched, the first dose never reached the threshold
 *
 * TWO WAYS BACK UP, because a burst is not always over when the doses stop:
 *  - TIME: with no dose the ceiling climbs back and is whole again after [RECOVER_MIN] minutes. That is the peak time
 *    of this user's insulin, so by then the first dose has done its work. A revival after 25 minutes gets 1.25 U where
 *    an uninterrupted burst would get 0.81.
 *  - A NEW MEAL: the burst is released in proportion to the new-meal weight the algorithm itself calculates (see
 *    NewMealReset and FlatTrough). A second course scores high there and starts a fresh burst; a small revival inside
 *    the same meal scores low and stays tapered. That was the user's own distinction, and the algorithm already has
 *    a measure for it, so this card does not invent a second one.
 *
 * NOT MEASURED YET in the closed loop, and OFF by default. It belongs with card 11 at a high setting: that card makes
 * the front of a meal bigger and this one makes sure it then runs down. On its own it only takes insulin away - on
 * 22/12 it would have removed 1.84 U from a meal that went to 13.6 and needed more, not less.
 */
object CommitRatioTaper {

    /** A dose this big, as a share of max SMB, opens a burst. 0.5 x 3.534 = 1.77 U for this user. */
    const val START_SHARE = 0.50

    /** Each next dose may be this much of the ceiling before it. */
    const val STEP = 0.75

    /** The ceiling never falls below this share of the first dose. */
    const val MIN_SHARE = 0.20

    /** With no dose, the ceiling is whole again after this many minutes (the peak time of the insulin). */
    const val RECOVER_MIN = 45.0

    /** 0 is off, 1 is the full ceiling. In between, the dose is lowered part of the way. */
    @Volatile
    var strength: Double = DEFAULT_STRENGTH

    const val DEFAULT_STRENGTH = 0.0

    /** True when this dose is big enough to open a burst. */
    fun opensBurst(doseU: Double, maxSmbU: Double): Boolean =
        maxSmbU > 0.0 && doseU.isFinite() && doseU >= START_SHARE * maxSmbU

    /**
     * The depth after waiting [minutesSinceLastDose] minutes without a dose: it falls to 0 over [RECOVER_MIN].
     * [newMealWeight] (0 to 1) releases it on top of that, for a second course.
     */
    fun nextDepth(depth: Double, minutesSinceLastDose: Double, newMealWeight: Double): Double {
        if (depth <= 0.0) return 0.0
        val waited = (minutesSinceLastDose / RECOVER_MIN).coerceIn(0.0, 1.0)
        val afterTime = depth * (1.0 - waited)
        val release = newMealWeight.coerceIn(0.0, 1.0)
        return (afterTime * (1.0 - release)).coerceAtLeast(0.0)
    }

    /** The ceiling in U at this depth. Depth 0 means no ceiling yet, so the first dose is never capped. */
    fun ceilingU(firstDoseU: Double, depth: Double): Double {
        if (firstDoseU <= 0.0 || depth <= 0.0) return Double.MAX_VALUE
        val share = Math.pow(STEP, depth).coerceAtLeast(MIN_SHARE)
        return share * firstDoseU
    }

    /** The dose after the ceiling. [strength] 0 leaves it alone, 1 applies the ceiling whole. */
    fun cap(doseU: Double, firstDoseU: Double, depth: Double): Double {
        val s = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        if (s <= 0.0 || doseU <= 0.0) return doseU
        val ceiling = ceilingU(firstDoseU, depth)
        if (!ceiling.isFinite() || doseU <= ceiling) return doseU
        return doseU - s * (doseU - ceiling)
    }
}
