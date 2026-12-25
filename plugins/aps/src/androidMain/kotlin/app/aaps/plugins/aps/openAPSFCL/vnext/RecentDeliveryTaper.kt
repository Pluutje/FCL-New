package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * A taper on what really went out of the pump in the last [WINDOW_MIN] minutes (21/12/2026, the user).
 *
 * WHY: the late-commit decay is supposed to stop three doses landing on top of each other at the front of a meal,
 * before the first one has started to work. Neither of the two measures it had does that job.
 *
 *  - The commit COUNT (the old decay) counts attempts, not insulin. On 20/12 at 19:03 the chain wanted 3.53 U, 0.52 U
 *    went out because other brakes took the rest, and the counter stepped on anyway. From the third commit the ceiling
 *    was 0.43 and then 0.24, so a meal was starved because of doses that were never given.
 *  - The IOB COVER (card 11) looks at the insulin that is ready for the BG that still has to come down. At the front
 *    of a meal the IOB goes up but the BG goes up too, so the need grows with it and the cover stays low. On 21/12 at
 *    16:37, 16:42 and 16:47 the cover read 0.06, 0.26 and 0.47 and let through 1.86, 2.09 and 2.03 U - 6.4 U in
 *    twenty minutes, where a whole meal of this user is about 4.9 U. Flat, where it should taper.
 *
 * What neither of them knows is that four units left the pump in the last ten minutes and are still on their way.
 * That is what this taper measures: the insulin DELIVERED in the last [WINDOW_MIN] minutes, against max SMB.
 *
 * On that meal, with the numbers below:
 *
 *   16:37  1.86 U  ->  1.84 U   (0.42 U in the twenty minutes before, so almost no cut)
 *   16:42  2.09 U  ->  1.59 U   (2.28 U before it)
 *   16:47  2.03 U  ->  0.91 U   (4.37 U before it)
 *
 * 4.34 U instead of 6.40 U, and falling instead of flat. The user put the shape he wanted as "2, then 1.3, then 1".
 *
 * It only ever LOWERS the dose, it runs after every other brake and before the IOB controls, and it says nothing
 * about a low BG: all hypo protection, max IOB and max SMB are untouched and run as they did.
 *
 * NO CSV COLUMN. The log row class is one field short of the 156 that once gave a VerifyError at startup (see the
 * comment at the end of FCLvNextCsvLogRow), and this taper needs no column: the insulin of the window is the sum of
 * `commanded_dose` over the four rows before, and the factor follows from that and max SMB. The status line
 * "RECENTE-AFLEVERING REM" names both numbers in the cycles where it acts.
 *
 * MEASURED, AND OFF BECAUSE OF IT (21/12/2026). Closed loop over a week of the user, three insulin worlds, with
 * card 11 at 25 and at 100, the taper off and on. Averages over the three worlds:
 *
 *   card 11 at  25, taper off:  dose 318.9  TIR 86.8  above 10  8.6  below 3.9 4.55  rescues 19
 *   card 11 at  25, taper ON :  dose 306.7  TIR 83.5  above 10 14.3  below 3.9 2.26  rescues 15
 *   card 11 at 100, taper off:  dose 325.6  TIR 87.3  above 10  7.5  below 3.9 5.20  rescues 23
 *   card 11 at 100, taper ON :  dose 312.4  TIR 85.4  above 10 11.7  below 3.9 2.88  rescues 18
 *
 * So it is not a shape fix, it is a trade: about 12 U a week less insulin, the lows roughly halved and four fewer
 * rescues, paid for with four to six points more time above 10. Gating it did not change that - restricting it to
 * the cycles where at least half a max SMB went out recently drops it from 28 percent of all cycles to 9 percent but
 * still removes 5.47 of the 6.28 U a day, so the insulin it takes is mostly insulin that was doing work.
 *
 * WHAT IT DOES NOT FIX, and this is why it was built. On 21/12 the three cycles were 1.86, 2.09 and 2.03 U: flat
 * where a meal should taper. Without card 11 they would have been 1.12, 0.70 and 2.03 - the third one biggest. The
 * shape was already wrong before card 11, and the 2.03 U of the third cycle came through on its own: there card 11
 * made the decay STRONGER (0.89 to 0.78), so a taper on card 11's own addition leaves it untouched. That variant was
 * worked out and dropped for exactly that reason; it gives 1.85 / 1.76 / 2.03, still flat.
 *
 * So the question "why does the third dose of a meal come out biggest" is still open, and it is not card 11's doing.
 *
 * Left in the code at strength 0, like SteepRiseRelease: it does nothing on the phone, `sim:recent_taper=1` turns it
 * on for a measurement, and the numbers above are here so nobody rebuilds it from scratch.
 */
object RecentDeliveryTaper {

    /** How far back the delivered insulin is counted, in minutes. */
    const val WINDOW_MIN = 20.0

    /** The most the taper takes off: 0.60 leaves 40 percent of the dose. */
    const val MAX_CUT = 0.60

    /** The cut is whole when the insulin of the window reaches this many times max SMB. */
    const val FULL_RATIO = 1.5

    /**
     * 0 switches the taper off (the default since the measurement of 21/12/2026, see the kdoc above), 1 is full
     * strength. A var so a simulation can compare without a rebuild.
     */
    @Volatile
    var strength: Double = DEFAULT_STRENGTH

    const val DEFAULT_STRENGTH = 0.0

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** The insulin of the window as a multiple of max SMB. 0 when max SMB is unknown. */
    fun ratio(recentU: Double, maxSmbU: Double): Double {
        if (maxSmbU <= 0.0 || !recentU.isFinite() || !maxSmbU.isFinite()) return 0.0
        return (recentU.coerceAtLeast(0.0) / maxSmbU)
    }

    /**
     * The factor on the dose, between 1 - [MAX_CUT] and 1. Never above 1: this can only make a dose smaller.
     */
    fun factor(recentU: Double, maxSmbU: Double): Double {
        val s = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        if (s <= 0.0) return 1.0
        val cut = MAX_CUT * s * smooth01(ratio(recentU, maxSmbU) / FULL_RATIO)
        return (1.0 - cut).coerceIn(1.0 - MAX_CUT, 1.0)
    }
}
