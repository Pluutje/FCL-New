package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * A rise that gets no insulin (20/12/2026, asked for by the user).
 *
 * WHY: on the evening of 20/12 the BG went from 4.3 to 14.2 in 75 minutes and the first 40 minutes got 4.3 U of the
 * 18.3 U the algorithm itself wanted. Five cycles in a row rose by more than 1 mmol per 5 minutes while not one commit
 * above 1 U came out. Nothing single was wrong: there are thirteen multipliers behind each other in commitDose, and
 * four of them at 0.7 make 0.24 without any one of them being a mistake. Five separate repairs inside that chain were
 * measured that evening (the turn release, a cap on the commit counter, a faster delta signal, predicted_peak as a
 * discriminator, and a floor under the decay) and not one of them survived.
 *
 * SO THIS CARD DOES NOT SIT IN THAT CHAIN. It is a second path, next to the chain, in the same place as card 8: after
 * every brake has run, where only the IOB controls still follow. It asks one question - the BG is climbing hard and
 * almost nothing is coming out, for several cycles in a row - and if the answer is yes it adds a share of max SMB.
 *
 * WHAT STILL CUTS IT, and this is the whole safety story:
 *   - the IOB hard cap, the peak approach taper and the afterload guard all run AFTER this and are untouched
 *   - the card caps itself at max SMB, because the max SMB cap itself runs earlier in the cycle
 *   - the card gives nothing at all in a cycle where one of [SAFETY_LAYERS] cut, or the hypo check is on
 *   - an hourly budget of [BUDGET_FACTOR] x max SMB
 *
 * [SAFETY_LAYERS] holds more than card 8's list on purpose. REBOUND_BRAKE and POST_HYPO_BRAKE are in it because a
 * rebound after a low looks exactly like the start of a meal: on 19/12 such a rebound was read as a meal and got
 * 3.55 U for no food at all. FROZEN_BG and SENSOR_BLIP are in it because a sensor that stands still and then jumps
 * produces the largest rise this card will ever see, and none of it is real.
 *
 * THE RISE IS MEASURED FROM RAW DELTAS over 5, 10 and 15 minutes, not from recentSlope or recentDelta5m. That was
 * measured the same evening: recentDelta5m is a weighted least squares fit over four points with decay 0.65 and its
 * weighted centre sits at -4.94 minutes, so it lags a full cycle by construction. A raw delta lags nothing. All three
 * windows must be rising, so one noisy point cannot open the card.
 *
 * WHY THE SHORTFALL IS NOT A FIXED SHARE. The first build compared the dose with a fixed 30 percent of max SMB and
 * gave NOTHING at all on the very meal it was built for, at any slider setting. On 20/12 the hard cycles got 0.89,
 * 0.81 and 0.41 U - too little for a BG climbing 2 mmol per 5 minutes, but not nothing, so a fixed share closed the
 * card exactly when the rise was hardest. And the cycle after that the rise itself had dropped under the gate,
 * because those small doses did slow the rate. The complaint was never "nothing comes out", it was "far too little
 * for THIS rise", so the yardstick has to grow with the rise.
 *
 * MEASURED over the real logs of 13 to 20/12 (the user, 6.8 days) and 11 to 18/12 (Rick, 6.7 days), at slider 100:
 *
 *   the user  4.02 U a day (9 percent of the daily dose), 26 cycles a week, the BG still rose in 88 percent of them,
 *             a BG under 3.9 followed within two hours in 4 percent
 *   Rick      2.21 U a day (5 percent), 19 cycles a week, the BG still rose in 67 percent, no lows at all
 *
 * That 88 percent is the point of this card: of everything measured on the evening of 20/12 nothing else came near it
 * (a floor under the decay sat at 70 to 74 percent). The price is the 4 percent, about one firing in twenty-five.
 * On the meal of 20/12 the card puts 3.50 U into 19:00 to 19:35 at slider 50, which is what the user asked for.
 *
 * WHAT IS NOT MEASURED. All of the above is open loop, over logged cycles, so it does not say what the BG does back.
 * The closed loop has not run on this card. The slider starts at 0.
 */
object RiseWithoutDose {

    /** Layers that close the card for this cycle. More than card 8's list; see the KDoc. */
    val SAFETY_LAYERS: List<String> = listOf(
        "HYPO_PROTECTION", "ACCESS_LEVEL", "POSTPEAK_LOCKOUT", "RESERVE_STASH", "PRE_RESERVE_SPLIT",
        "REBOUND_BRAKE", "POST_HYPO_BRAKE", "FROZEN_BG", "SENSOR_BLIP"
    )

    /** At 100 percent the card adds at most this share of max SMB in one cycle. */
    const val MAX_SHARE = 0.75

    /** The hourly budget, as a multiple of max SMB. */
    const val BUDGET_FACTOR = 1.5

    /** Nothing smaller than this is worth giving or storing. */
    const val MIN_STORE_U = 0.05

    /** The rise, in mmol per 5 minutes: no weight at or under [RISE_FROM], whole weight at [RISE_TO]. */
    const val RISE_FROM = 0.40
    const val RISE_TO = 1.00

    /**
     * What a rise asks for: this much max SMB for every mmol per 5 minutes the BG climbs. A cycle counts as dosed
     * when the commanded dose reaches that. See the KDoc for why this is not a fixed share.
     */
    const val REF_PER_MMOL = 1.0

    /**
     * Minutes of rising-without-dose before the card opens: nothing at [MINUTES_FROM], whole at [MINUTES_TO]. So it
     * is half open at the second hard cycle and whole at the third. Measured on 20/12: such a rise lasts three or four
     * cycles, so a gate that waits five can never catch it.
     */
    const val MINUTES_FROM = 0.0
    const val MINUTES_TO = 10.0

    /** The counter never runs past this, and it burns off at [BURN_RATE] minutes per minute. */
    const val MAX_MINUTES = 60.0
    const val BURN_RATE = 1.0

    /** How far a CSV row may sit from an event and still be the same cycle. */
    const val CSV_TOLERANCE_MS = 150_000L

    private const val PREFS = "fcl_rise_without_dose_log"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private fun riseWeightOne(mmolPer5Min: Double): Double {
        if (!mmolPer5Min.isFinite()) return 0.0
        return smooth01((mmolPer5Min - RISE_FROM) / (RISE_TO - RISE_FROM))
    }

    /**
     * 0 to 1: how hard the BG is climbing, from the raw rise over the last 5, 10 and 15 minutes (mmol). All three are
     * turned into mmol per 5 minutes and the smallest weight wins, so every window has to agree.
     */
    fun riseWeight(delta5: Double, delta10: Double, delta15: Double): Double =
        minOf(riseWeightOne(delta5), riseWeightOne(delta10 / 2.0), riseWeightOne(delta15 / 3.0))

    /**
     * 0 to 1: how little came out this cycle, measured against what THIS rise asks for ([REF_PER_MMOL] x max SMB per
     * mmol per 5 minutes). Whole when nothing came out, 0 when the dose covers the rise.
     */
    fun shortfallWeight(commandedDoseU: Double, delta5: Double, maxSmbU: Double): Double {
        if (maxSmbU <= 0.0 || !delta5.isFinite()) return 0.0
        val reference = REF_PER_MMOL * delta5.coerceAtLeast(0.0) * maxSmbU
        if (reference <= 0.05) return 0.0
        return 1.0 - smooth01(commandedDoseU.coerceAtLeast(0.0) / reference)
    }

    /** The counter: grows while the BG climbs and nothing comes out, burns off otherwise. */
    fun nextMinutes(currentMinutes: Double, riseW: Double, shortfallW: Double, elapsedMinutes: Double): Double {
        val step = elapsedMinutes.coerceIn(0.0, 15.0)
        val open = riseW * shortfallW
        val next = currentMinutes + step * open - step * BURN_RATE * (1.0 - open)
        return next.coerceIn(0.0, MAX_MINUTES)
    }

    /** 0 to 1: how long the rise has been going without insulin. */
    fun minutesWeight(minutes: Double): Double =
        smooth01((minutes - MINUTES_FROM) / (MINUTES_TO - MINUTES_FROM))

    /** The whole weight of the card, 0 to 1. */
    fun weight(minutes: Double, riseW: Double, shortfallW: Double): Double =
        minutesWeight(minutes) * riseW * shortfallW

    /** The hourly budget in U. */
    fun budgetU(maxSmbU: Double): Double = (BUDGET_FACTOR * maxSmbU).coerceAtLeast(0.0)

    /** The ceiling of one cycle in U: slider x [MAX_SHARE] x max SMB. */
    fun ceilingU(sliderFactor: Double, maxSmbU: Double): Double =
        (sliderFactor.coerceIn(0.0, 1.0) * MAX_SHARE * maxSmbU).coerceAtLeast(0.0)

    /** What the card wants to add this cycle, before any budget or room is taken off. */
    fun doseU(
        sliderFactor: Double,
        maxSmbU: Double,
        minutes: Double,
        riseW: Double,
        shortfallW: Double
    ): Double = ceilingU(sliderFactor, maxSmbU) * weight(minutes, riseW, shortfallW)

    data class Event(val timestampMs: Long, val weight: Double, val extraU: Double, val minutes: Double)

    fun loadEvents(context: Context): List<Event> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            if (p.size != 4) return@mapNotNull null
            try {
                Event(p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toDouble())
            } catch (_: Exception) {
                null
            }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") {
            "${it.timestampMs}$SEP${it.weight}$SEP${it.extraU}$SEP${it.minutes}"
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_EVENTS, text).apply()
    }

    /** The event closest to [timestampMs] within [toleranceMs], for the CSV export. */
    fun nearest(sorted: List<Event>, timestampMs: Long, toleranceMs: Long): Event? {
        var best: Event? = null
        var bestD = Long.MAX_VALUE
        for (e in sorted) {
            val d = abs(e.timestampMs - timestampMs)
            if (d <= toleranceMs && d < bestD) {
                best = e
                bestD = d
            }
            if (e.timestampMs - timestampMs > toleranceMs) break
        }
        return best
    }
}
