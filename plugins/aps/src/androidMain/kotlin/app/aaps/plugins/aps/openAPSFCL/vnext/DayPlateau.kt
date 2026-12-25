package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Day plateau (experiment DAY_PLATEAU). Rebuilt on 20/12/2026 (the user).
 *
 * WHY THE REBUILD: the card as it stood almost never fired. On the evening of 19/12 the BG hung between 9.1 and 10.2 from
 * 19:00 to 22:30 with a target of 4.9. The algorithm asked 21.6 U over those three and a half hours and 8.2 U went in, of
 * which about 1.2 U was profile basal. The card itself gave 0.64 U in 5 cycles. Three throttles stacked on top of each other:
 *  1. the score (flat x height x IOB x hang) was zero in 84 percent of the high day cycles, mostly on the flat part,
 *  2. the hourly budget was 0.5 x (BG - target) / ISF, which came to 0.60 U per hour that evening,
 *  3. the card could give at most once every 15 minutes.
 * The BG only came down after a walk at 22:10. The only thing that brings a hanging BG down is more insulin.
 *
 * WHAT IT DOES NOW: every cycle, while the BG hangs above target, the card adds a part of a ceiling. The ceiling is a share
 * of max SMB, so it scales with the person instead of being a fixed amount: at [MAX_SHARE] the slider at 100 percent gives
 * 10 percent of max SMB per cycle. The part given is the product of five smooth weights, so there is no hard step anywhere:
 *
 *  - [deltaFactor]        how far above target the BG is (the user's own idea: a percentage by delta to target)
 *  - [iobRoomFactor]      how much room is left under max IOB; this is the feedback that stops the doses stacking
 *  - [notFallingFactor]   zero once the BG really falls, so the card stops as soon as it worked
 *  - [hangFactor]         how long the BG has hung; this is what keeps it a hang card and not a second dosing channel
 *  - [activityHoldFactor] zero while the user is active and for a while after
 *
 * Measured over the week of 13 to 20/12 on the real log, with the slider at 50 percent (5 percent of max SMB per cycle):
 * 4.9 U per day, 6.1 U in that evening of 19/12, and 1.1 U in all the two-hour windows before a real BG below 3.9 together.
 * Without the hang weight the same rule is active in 38 percent of all cycles instead of 20 and the dose before a low more
 * than doubles, so that weight is what makes it aim at the right thing.
 *
 * Those numbers are an UPPER BOUND. They were computed on the logged BG with the logged IOB ratio, so neither the BG feedback
 * (the card stops itself once the BG falls) nor the IOB feedback ([iobRoomFactor] closing as the extra insulin lands) is in
 * them. Only a closed loop run has both.
 *
 * WHAT STILL CUTS IT: the hypo check runs after this card, and so do max SMB and max IOB. The card gives nothing in a cycle
 * where a safety layer cut, and nothing above the hourly budget of [budgetU].
 */
object DayPlateau {

    /** Share of max SMB that the slider at 100 percent gives per cycle. */
    const val MAX_SHARE = 0.10

    /** Distance above target (mmol/L) where the dose starts, and the span over which it reaches its full share. */
    const val DELTA_FROM = 1.0
    const val DELTA_SPAN = 3.0

    /** IOB ratio (IOB / max IOB) up to which the full share is given, and where it reaches zero. */
    const val IOB_ROOM_FROM = 0.35
    const val IOB_ROOM_TO = 0.65

    /** Fall (mmol/L/h) up to which the BG still counts as not falling, and where it counts as falling. */
    const val NOT_FALLING_FROM = -0.3
    const val NOT_FALLING_TO = -1.3

    /** Minutes of hanging where the dose starts, and where it is full. */
    const val HANG_FROM = 45.0
    const val HANG_TO = 105.0

    /**
     * The ramp of [hangFactor], so it can be moved without a rebuild (23/12/2026, the user).
     *
     * WHY: over five weeks of the user's own logs, the cycles this card is meant for - inside a meal, before the
     * peak, flat, over target plus one, hanging 45 minutes or more - come to 71 minutes a day at a BG of 8.6 with
     * an IOB ratio of 0.29. In 278 of those 497 cycles the hang is between 45 and 70 minutes, and there the weight
     * of this card is 0.04: with the slider at 100 it would still give 0.29 U an hour. Only past 75 minutes does
     * the card wake up (weight 0.41) and past 110 minutes does it really work (0.87). So more than half of the
     * cycles it was built for sit under its own ramp.
     *
     * That more insulin helps there is measured, not assumed: with the slider at 65 instead of 25, over the same
     * five weeks and five insulin worlds, tight range 4-8 went up 1.90 points, rescues down 1.56 and the insulin
     * of the week DOWN 2.18 U - all six measures the same way, which a trade does not do. At 100 it turned: the
     * pressure under 5.0 went up 0.89, 18 pairs against 7, the only significant line of that table.
     *
     * MEASURED AND NOT TAKEN (23/12/2026). Ramp 30-75 against 45-105, both arms with the slider at 65, five
     * weeks, five insulin worlds, 25 pairs. All 25 pairs differed, so this was really measured. It bought
     * nothing in range - tight range 4-8 +0.14 (12 pairs up, 13 down), time over 10 -0.15 (9 up, 15 down) -
     * and it cost: insulin +1.75 U a week (17 up, 8 down) and rescues +1.68 (19 up, 6 down, p = 0.015).
     *
     * So the 278 cycles sitting under the ramp are not an unserved need. Giving them insulin earlier does not
     * flatten the plateau, it only lands in the fall that follows. The slider at 65 is the whole of the gain
     * that this card has to offer; the ramp is not where more is hiding.
     *
     * The defaults are the values from 20/12/2026, so nothing changes until the simulation moves them.
     */
    @Volatile
    var hangFrom: Double = HANG_FROM

    @Volatile
    var hangTo: Double = HANG_TO

    /** The hang counter runs above target + this, and is set back to zero below target + [HANG_RESET_BELOW]. */
    const val HANG_COUNT_ABOVE = 1.5
    const val HANG_RESET_BELOW = 1.0

    /** Cap on the hang counter, so a very long plateau cannot build an endless credit. */
    const val HANG_MAX_MIN = 240.0

    /**
     * Minutes after the last active cycle in which the card gives nothing at all, and the span over which it comes back.
     * The user asked for at least a quarter of an hour (20/12/2026). The BG answer to a walk lags, so the card has to stop
     * before the fall shows in the numbers; [notFallingFactor] cannot do that, it waits for the fall. On 19/12 the walk was
     * picked up at 22:17 and the BG turned in the same cycle, so the detection runs with the body, not behind it, but it
     * switched off again at 22:32 while the BG was still falling at 3 mmol/L/h. This hold covers that tail.
     */
    const val ACTIVITY_HOLD_MIN = 15.0
    const val ACTIVITY_FADE_MIN = 30.0

    /** Give once every this many cycles. 1 is every cycle; 2 gives the loop more time to answer before the next dose. */
    const val EVERY_N_CYCLES = 1

    /** An extra dose below this is not stored or given. */
    const val MIN_STORE_U = 0.005

    /** Height above target where the old height weight starts and the span over which it is full. Used by [LatePot]. */
    const val HEIGHT_FROM = 1.0
    const val HEIGHT_SPAN = 2.5

    /**
     * Share of max SMB that the card may give per hour. 1.0 is a real backstop: with the slider at 50 percent the heaviest
     * hour of the week of 19/12 was 2.12 U against a max SMB of 3.53, so it does not bind in normal use and only starts to
     * cut somewhere above a slider of 75 percent. The old budget (0.5 x (BG - target) / ISF) was the main brake instead of a
     * backstop: 0.60 U per hour on the evening of 19/12, which capped the whole evening at about 2 U.
     */
    @Volatile
    var budgetFactor: Double = DEFAULT_BUDGET_FACTOR

    const val DEFAULT_BUDGET_FACTOR = 1.0

    /** What the card may give in an hour (U). */
    fun budgetU(maxSmbU: Double): Double {
        if (!maxSmbU.isFinite() || maxSmbU <= 0.0) return 0.0
        return maxSmbU * budgetFactor.coerceAtLeast(0.0)
    }

    /**
     * The layers whose cut means this card gives nothing in that cycle. They run before the card, so their cut is known here.
     * DOWNTREND_GATE is not in the list because it runs after the card.
     */
    val SAFETY_LAYERS: List<String> = listOf(
        "HYPO_PROTECTION", "ACCESS_LEVEL", "POSTPEAK_LOCKOUT", "RESERVE_STASH", "PRE_RESERVE_SPLIT"
    )

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** The ceiling of one cycle (U): [sliderFactor] x [MAX_SHARE] x max SMB. */
    fun ceilingU(sliderFactor: Double, maxSmbU: Double): Double {
        if (!sliderFactor.isFinite() || !maxSmbU.isFinite() || maxSmbU <= 0.0) return 0.0
        return sliderFactor.coerceIn(0.0, 1.0) * MAX_SHARE * maxSmbU
    }

    /** 0 to 1: how far the BG is above target. */
    fun deltaFactor(bgMmol: Double, targetMmol: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite()) return 0.0
        return smooth01((bgMmol - targetMmol - DELTA_FROM) / DELTA_SPAN)
    }

    /** 0 to 1: how much room is left under max IOB. This closes as the card's own doses land. */
    fun iobRoomFactor(iobRatio: Double): Double {
        if (!iobRatio.isFinite()) return 0.0
        return 1.0 - smooth01((iobRatio - IOB_ROOM_FROM) / (IOB_ROOM_TO - IOB_ROOM_FROM))
    }

    /** 0 to 1: 1 while the BG is flat or rising, 0 once it really falls. */
    fun notFallingFactor(slopePerHour: Double): Double {
        if (!slopePerHour.isFinite()) return 0.0
        return 1.0 - smooth01((slopePerHour - NOT_FALLING_FROM) / (NOT_FALLING_TO - NOT_FALLING_FROM))
    }

    /** The hang counter after this cycle (minutes). Runs above target + [HANG_COUNT_ABOVE], back to 0 near target. */
    fun nextHangMinutes(hangMinutes: Double, bgMmol: Double, targetMmol: Double, elapsedMinutes: Double): Double {
        if (!hangMinutes.isFinite() || !bgMmol.isFinite() || !targetMmol.isFinite() || !elapsedMinutes.isFinite()) return 0.0
        val above = bgMmol - targetMmol
        if (above <= HANG_RESET_BELOW) return 0.0
        if (above <= HANG_COUNT_ABOVE) return hangMinutes.coerceIn(0.0, HANG_MAX_MIN)
        return (hangMinutes + elapsedMinutes.coerceIn(0.0, 15.0)).coerceIn(0.0, HANG_MAX_MIN)
    }

    /** 0 to 1: how long the BG has hung. */
    fun hangFactor(hangMinutes: Double): Double {
        if (!hangMinutes.isFinite()) return 0.0
        val from = if (hangFrom.isFinite()) hangFrom else HANG_FROM
        val to = if (hangTo.isFinite() && hangTo > from + 1.0) hangTo else from + 1.0
        return smooth01((hangMinutes - from) / (to - from))
    }

    /** 0 to 1: 0 while active and for [ACTIVITY_HOLD_MIN] after, then back over [ACTIVITY_FADE_MIN]. */
    fun activityHoldFactor(minutesSinceActive: Double): Double {
        if (!minutesSinceActive.isFinite() || minutesSinceActive < 0.0) return 0.0
        return smooth01((minutesSinceActive - ACTIVITY_HOLD_MIN) / ACTIVITY_FADE_MIN)
    }

    /** All the weights of this cycle together, 0 to 1. */
    fun weight(
        bgMmol: Double,
        targetMmol: Double,
        iobRatio: Double,
        slopePerHour: Double,
        hangMinutes: Double,
        minutesSinceActive: Double
    ): Double = (deltaFactor(bgMmol, targetMmol) * iobRoomFactor(iobRatio) * notFallingFactor(slopePerHour) *
        hangFactor(hangMinutes) * activityHoldFactor(minutesSinceActive)).coerceIn(0.0, 1.0)

    /** The extra dose of this cycle (U): the ceiling times [weight]. */
    fun doseU(
        sliderFactor: Double,
        maxSmbU: Double,
        bgMmol: Double,
        targetMmol: Double,
        iobRatio: Double,
        slopePerHour: Double,
        hangMinutes: Double,
        minutesSinceActive: Double
    ): Double = ceilingU(sliderFactor, maxSmbU) *
        weight(bgMmol, targetMmol, iobRatio, slopePerHour, hangMinutes, minutesSinceActive)

    /** Slope in mmol/L/h. The flat part is 0 at [FALL_FROM] and 1 at [FALL_FROM] + [FALL_SPAN] (falling side). */
    const val FALL_FROM = -1.5
    const val FALL_SPAN = 1.0

    /** The rising side: 1 at [RISE_FROM] and 0 at [RISE_FROM] + [RISE_SPAN]. */
    const val RISE_FROM = 0.0
    const val RISE_SPAN = 0.6

    /**
     * How flat the BG is, 0 to 1. Kept for [LatePot], which uses it together with [heightFactor] to see a hanging high BG.
     * Card 8 itself no longer uses it: on a plateau the slope swings too much from cycle to cycle, which is why the card
     * now looks at how LONG the BG has hung instead (see [hangFactor]).
     */
    fun flatFactor(slopePerHour: Double): Double {
        if (!slopePerHour.isFinite()) return 0.0
        val fromFall = smooth01((slopePerHour - FALL_FROM) / FALL_SPAN)
        val fromRise = 1.0 - smooth01((slopePerHour - RISE_FROM) / RISE_SPAN)
        return (fromFall * fromRise).coerceIn(0.0, 1.0)
    }

    /** Height above target, 0 to 1. Kept for [LatePot], which uses the same shape. */
    fun heightFactor(bgMmol: Double, targetMmol: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite()) return 0.0
        return smooth01((bgMmol - targetMmol - HEIGHT_FROM) / HEIGHT_SPAN)
    }

    /** One cycle in which the card gave an extra dose. [score] is [weight], [hangMin] the hang counter of that cycle. */
    data class Event(val timestampMs: Long, val score: Double, val extraU: Double, val hangMin: Double = 0.0)

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val PREFS = "fcl_day_plateau_log"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"

    fun loadEvents(context: Context): List<Event> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            // 3 fields is a line from before 18/12/2026, without the fourth value
            if (p.size != 3 && p.size != 4) return@mapNotNull null
            try {
                Event(
                    p[0].toLong(), p[1].toDouble(), p[2].toDouble(),
                    if (p.size == 4) p[3].toDouble() else 0.0
                )
            } catch (_: Exception) { null }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") {
            "${it.timestampMs}$SEP${it.score}$SEP${it.extraU}$SEP${it.hangMin}"
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_EVENTS, text).apply()
    }

    /** The event closest to [timestampMs] within [toleranceMs], for the CSV export. */
    fun nearest(sorted: List<Event>, timestampMs: Long, toleranceMs: Long): Event? {
        var best: Event? = null
        var bestD = Long.MAX_VALUE
        for (e in sorted) {
            val d = abs(e.timestampMs - timestampMs)
            if (d <= toleranceMs && d < bestD) { best = e; bestD = d }
            if (e.timestampMs - timestampMs > toleranceMs) break
        }
        return best
    }
}
