package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * A meal is not over while the BG still stands above where it started (23/12/2026, the user).
 *
 * WHY: on 20/12 the meal clock started at 07:57 at BG 5.8, the BG crept to 6.2, and at 08:37 the episode
 * was ended at 5.9 - above its own start, not back down. Thirty minutes of nothing followed, the IOB ran
 * to zero, and at 09:12 a NEW meal was found. The first real dose came at 09:17, eighty minutes after the
 * food. The BG then went to 15.7 while the step brake held every later dose under 0.8 U.
 *
 * Everything this algorithm does early in a meal hangs on that clock: the early-meal floor, the commit
 * sequence, the new-meal payback. Ending the episode while the BG is still raised throws all of it away
 * at the one moment the meal is about to come back.
 *
 * WHAT IT IS BUILT ON: over five weeks of the user's own logs (182 meals that were under 8 mmol an hour
 * in, 15 of which later went over 11), a BG that sits at least 1.0 mmol above its own episode start
 * during minutes 30 to 75 picks out 46 meals, of which 20 percent later go over 11 against 8 percent for
 * all of them - 2.4 times. Those meals are also LESS likely to go low afterwards, 17 percent against 24,
 * so this is not the usual trade of the high side against the low side.
 *
 * It is a weak predictor: 80 percent of what it picks does fine on its own. That is why the action is
 * small - the clock is kept running, no dose is added. If no second wave comes, the dosing follows the
 * flat BG as before and nothing extra is given.
 *
 * WHAT: [extraMinutes] says how much longer the episode may live once the algorithm wants to end it. The
 * weight rises smoothly between [ABOVE_FROM] and [ABOVE_TO] mmol over the episode start, so there is no
 * step, and it is capped at [MAX_EXTRA_MIN]. [DEFAULT_STRENGTH] is 0, so nothing changes until it is
 * switched on.
 *
 * It is fed the MEAN BG of the quiet phase, minutes [QUIET_FROM_MIN] to [QUIET_TO_MIN] of the meal, which
 * is the stretch the rule was measured on - not the BG of the ending cycle
 * (corrected 23/12/2026 after the first measurement). Over the same five weeks, 43 percent of meals stood
 * 1.0 or more over their start during minutes 30 to 75, but only 21 percent still did at the moment the
 * clock was dropped - the median there is exactly 0.00, because the clock is usually let go once the BG
 * HAS come back. Reading the ending cycle therefore missed almost every meal the rule was built for: 19
 * of 25 paired simulation runs came out identical to the line.
 *
 * Known from the same data: this would not have caught 20/12 07:57 itself, which stood only 0.5 mmol over
 * its start. It catches 9 of the 15 late waves, not all of them.
 *
 * MEASURED AND LEFT OFF (23/12/2026). Five weeks, both arms, five insulin worlds, 25 pairs, card 11 at 65.
 * The hold really fired this time: 23 of the 25 pairs differed and 65 percent of all cycles changed. The
 * outcome did not improve - every estimate leans the wrong way and none of them is significant:
 * insulin +0.40 U a week (12 higher, 11 lower), tight range 4-8 -0.76 (10 higher, 13 lower), time over 10
 * +0.19 (13 higher, 9 lower), time under 4.5 +0.29.
 *
 * WHY, and this is worth keeping: with the clock held open the dose went DOWN about as often as up
 * (12-01 isf100, first 40 differing cycles: 23 up, 17 down; 14:25 went 1.70 -> 0.37 U and 18:30 went
 * 2.55 -> 0.33 U). A running clock means the meal is OLD, so the commit decay has counted up and the
 * anchor caps sit in their late state. Letting the episode end and be found again RESETS that decay, and
 * that reset is what delivers the big fresh first dose - on 20/12 the 4.67 U at 09:17 came precisely
 * because the clock had been dropped at 08:37.
 *
 * So the re-detection is not the defect. The damage on 20/12 was the thirty minutes of nothing between
 * 08:37 and 09:12 at a flat BG of 5.9, which is about dosing on a flat BG, not about the clock. Anyone
 * picking this up again should aim there and not at the episode boundary.
 */
object MealNotOverYet {

    /** mmol over the episode start where the hold starts to count, and where it counts whole. */
    const val ABOVE_FROM = 0.6
    const val ABOVE_TO = 1.4

    /** The episode is never held alive longer than this past the moment the algorithm wanted to end it. */
    const val MAX_EXTRA_MIN = 60.0

    /** The quiet phase of a meal, in minutes from its start: the stretch the judgement is made over. */
    const val QUIET_FROM_MIN = 30
    const val QUIET_TO_MIN = 75

    @Volatile
    var strength: Double = DEFAULT_STRENGTH

    const val DEFAULT_STRENGTH = 0.0

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** 0 to 1: how far the BG still stands over the start of this meal, scaled by the strength. */
    fun weight(bgNow: Double, episodeStartBg: Double): Double {
        if (!bgNow.isFinite() || !episodeStartBg.isFinite()) return 0.0
        val s = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        if (s <= 0.0) return 0.0
        return smooth01((bgNow - episodeStartBg - ABOVE_FROM) / (ABOVE_TO - ABOVE_FROM)) * s
    }

    /** Minutes the episode may still live after the algorithm wanted to end it. 0 = end it now. */
    fun extraMinutes(bgNow: Double, episodeStartBg: Double): Double =
        MAX_EXTRA_MIN * weight(bgNow, episodeStartBg)

    /** True while the episode is held alive: the BG is still up and the extra time is not used up. */
    fun keepAlive(bgNow: Double, episodeStartBg: Double, minutesSinceEndWanted: Double): Boolean {
        if (!minutesSinceEndWanted.isFinite() || minutesSinceEndWanted < 0.0) return false
        return minutesSinceEndWanted < extraMinutes(bgNow, episodeStartBg)
    }
}
