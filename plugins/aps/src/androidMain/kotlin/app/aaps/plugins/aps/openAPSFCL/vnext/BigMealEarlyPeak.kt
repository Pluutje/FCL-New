package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Lifts the predicted peak early in a meal that is already proving to be a BIG one.
 *
 * A meal that will run high can be told apart early, and well. Measured over five weeks of logs
 * (25/12/2026), the rise since the start of the meal in the first twenty minutes separates the meals that
 * go on to rise 2.0 mmol or more from the rest with an AUC of 0.898, and it held on every single week on
 * its own: 0.857, 0.878, 0.932, 0.897, 0.945. Adding the slope did not make it better (0.893), so one
 * signal is enough.
 *
 * At a rise of 1.2 mmol a quarter of the meals is flagged, 77 percent of those really are big, and the
 * flag catches 71 percent of the big meals and 70 percent of the peaks over 10 mmol. Their mean peak is
 * 9.53 against 7.54 for the rest, and 38 percent of them pass 10 against 2 percent.
 *
 * In those flagged meals the prediction falls short, and only at the start:
 *
 *    0 to 20 min   -1.745   (against -0.451 in the meals that are not flagged)
 *   21 to 40 min   -0.107   (there it is already right, and better than the rest)
 *   41 to 60 min   -0.341
 *
 * Per meal the shortfall in that first window is -1.757 on average and -1.150 at the median, with 72
 * percent of the cycles below the real peak. So the lift is set to the median 1.2 mmol, not the mean: a
 * handful of very large meals pull the mean up and should not set the size for all of them.
 *
 * What this is NOT. Three other shapes were measured first and all three were wrong:
 *  - a flat amount on every rising cycle gave TITR +2.12 (p < 0.001) on 25 paired simulations, the
 *    biggest gain of the month, but cost time under 4.5 +1.74 and 2.6 rescues: an exchange rate of 1.22
 *    TITR per point of low time against the 3.43 of the ten cards together. It paid that because it also
 *    lifted on the top of the rise, where the prediction is already right (+0.130), and insulin given
 *    there arrives late.
 *  - lifting the floors under the horizon acts on half the cycles on the top as well (53.7 percent).
 *  - making the rise ramp steeper helps the SMALL meals more than the big ones (+19.2 against +15.3
 *    percent of horizon), which is the opposite of what is wanted.
 * Measured per meal rather than per cycle, the prediction is not wrong in general at all: the median meal
 * is 0.08 mmol off. The shortfall lives in a minority of meals, and this card goes there and nowhere else.
 *
 * The window runs to 45 minutes and not to 20, which is a deliberate choice and not a measurement: at 21
 * to 40 minutes the prediction is already right, so the card is then asking for insulin a little early
 * rather than correcting an error. The peak of these meals comes at 45 to 60 minutes, so insulin given at
 * 25 minutes still arrives before it. The strength decides how far that goes.
 *
 * Starts at 0, which is bit for bit the old behavior.
 */
object BigMealEarlyPeak {

    /** Where the lift starts to fade in, in mmol risen since the start of the meal. */
    const val RISE_START = 1.0

    /** Where it is at its full size. At 2.0 the horizon is fully trusted anyway. */
    const val RISE_FULL = 2.0

    /** The median shortfall measured in the first twenty minutes of a flagged meal. */
    const val MAX_LIFT_MMOL = 1.2

    /** Full size until here, in minutes since the episode started. */
    const val FULL_UNTIL_MIN = 30.0

    /** And gone from here on. */
    const val GONE_AFTER_MIN = 45.0

    /**
     * How much to add to the predicted peak, in mmol. Zero for a meal that is not running big, zero once
     * the meal is no longer young, and zero at strength 0.
     *
     * @param riseSinceStart mmol risen since the start of the episode (0.0 when there is no episode)
     * @param episodeAgeMinutes minutes since the episode started
     * @param strength 0.0 to 1.0, from the card
     */
    fun lift(riseSinceStart: Double, episodeAgeMinutes: Int, strength: Double): Double {
        if (!riseSinceStart.isFinite() || !strength.isFinite()) return 0.0
        val s = strength.coerceIn(0.0, 1.0)
        if (s <= 0.0) return 0.0
        val big = smooth01((riseSinceStart - RISE_START) / (RISE_FULL - RISE_START))
        if (big <= 0.0) return 0.0
        val young = 1.0 - smooth01((episodeAgeMinutes - FULL_UNTIL_MIN) / (GONE_AFTER_MIN - FULL_UNTIL_MIN))
        return MAX_LIFT_MMOL * big * young * s
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
