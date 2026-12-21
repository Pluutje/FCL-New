package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal
import kotlin.math.abs
import kotlin.math.max

/**
 * Late pot (experiment LATE_POT, card 9, 18/12/2026): less insulin late in a meal, when the meal has already had about as much
 * insulin as a usual meal needs.
 *
 * WHY: insulin that comes late in a meal works on in the fall after the peak. In the simulation of 67 meals of Ecko and 61 of
 * Rick (meal pot from 120 minutes, pot 0.7, no brake while the BG hangs) there were fewer lows (Ecko 17 to 13, Rick 15 to 13)
 * for a peak that was about 0.1 mmol/L higher and about 2 minutes more above 10 per meal. The early insulin is not touched:
 * the earlier the insulin, the better.
 *
 * HOW (all gradual, no hard steps):
 *  - Usual meal: the median rise and the median insulin per mmol/L of rise (u240 / rise) of the stored meals of the last
 *    [REF_DAYS] days (see MealTimingStore). With fewer than [MIN_MEALS] meals the card does nothing.
 *  - A meal starts with a new meal episode (not within [NEW_MEAL_GAP_MIN] minutes of the last start). The rise so far is
 *    measured from the lowest BG of the [LOOK_BACK_MIN] minutes before the start (and lower BG later).
 *  - Pot (U) = pot share x usual U per mmol/L x max(usual rise, [GROW] x rise so far). A big meal that rises more than usual
 *    gets a bigger pot.
 *  - All insulin of the meal counts for the pot (above the profile basal share), also the early insulin.
 *  - From [FROM_MIN] minutes after the start the brake fades in over [FADE_MIN] minutes; from [END_MIN] it fades out again over
 *    [FADE_MIN] minutes. The part of the dose above the profile basal share is multiplied by smooth(room / that part),
 *    room = pot - insulin given.
 *  - No brake while the BG hangs high: the hang weight of card 8 ([DayPlateau.flatFactor] x [DayPlateau.heightFactor]). A hanging
 *    BG means slow carbs are still there, then the late insulin is needed.
 *
 * SLIDER: 0 percent is off. 100 percent is the strongest brake: the pot is [POT_SHARE_FULL] of a usual meal. Between, the pot
 * share goes in a straight line from [POT_SHARE_OFF] (where it has hardly any effect) to [POT_SHARE_FULL]. In the simulation
 * (128 meals, 18/12/2026) 70 percent gave the best balance: fewer lows for the smallest rise of the peak and of the time above 10.
 *
 * LIMITS: only makes a dose smaller. It acts before the night plateau, the day plateau (card 8) and the Temp Override extra, so
 * those are never cut. The safety layers after it still act.
 */
object LatePot {

    /** Days of stored meals for the usual meal. */
    const val REF_DAYS = 28L

    /** Fewer meals than this: no usual meal, the card does nothing. */
    const val MIN_MEALS = 15

    /** Meals with less rise than this (mmol/L) are not used. */
    const val MIN_RISE_MMOL = 2.0

    /** The expected total rise is at least this times the rise so far. */
    const val GROW = 1.2

    /** Pot share at 100 percent (strongest brake) and the share where the slider starts (almost no effect). */
    const val POT_SHARE_FULL = 0.6
    const val POT_SHARE_OFF = 1.3

    /** Minutes after the start of the meal: the brake fades in from [FROM_MIN], is full after [FADE_MIN] more, fades out from [END_MIN]. */
    const val FROM_MIN = 120.0
    const val FADE_MIN = 30.0
    const val END_MIN = 240.0

    /** A new meal episode within this many minutes of the last start belongs to the same meal. */
    const val NEW_MEAL_GAP_MIN = 90.0

    /** The rise so far is measured from the lowest BG of this many minutes before the start. */
    const val LOOK_BACK_MIN = 90L

    /** Below this cut (U) nothing is stored in the log. */
    const val MIN_STORE_U = 0.005

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    // ── Pure calculation (tested) ─────────────────────────────────────────

    /** The usual meal: median rise (mmol/L), median insulin per mmol/L of rise (U), and the number of meals. */
    data class Usual(val riseMmol: Double, val uPerMmol: Double, val meals: Int)

    /** The usual meal of the stored meals of the last [REF_DAYS] days, null with fewer than [MIN_MEALS] meals. */
    fun usualFrom(meals: List<StoredMeal>, nowMs: Long): Usual? {
        val from = nowMs - REF_DAYS * 86_400_000L
        val ok = meals.filter { it.startMs >= from && it.rise >= MIN_RISE_MMOL && it.u240 > 0.0 }
        if (ok.size < MIN_MEALS) return null
        return Usual(median(ok.map { it.rise }), median(ok.map { it.u240 / it.rise }), ok.size)
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    /** Pot share (part of a usual meal) for a slider of [percent] (0 to 100). NaN at 0 (off). */
    fun potShare(percent: Int): Double {
        if (percent <= 0) return Double.NaN
        val s = percent.coerceAtMost(100) / 100.0
        return POT_SHARE_OFF - (POT_SHARE_OFF - POT_SHARE_FULL) * s
    }

    /** Pot (U): [share] x usual U per mmol/L x max(usual rise, [GROW] x rise so far). */
    fun potU(usual: Usual, share: Double, riseSoFarMmol: Double): Double =
        share * usual.uPerMmol * max(usual.riseMmol, GROW * riseSoFarMmol.coerceAtLeast(0.0))

    /** 0 to 1: how much the brake counts at [minutesSinceStart]. 0 before [FROM_MIN] and after [END_MIN] + [FADE_MIN]. */
    fun timeWeight(minutesSinceStart: Double): Double =
        smooth01((minutesSinceStart - FROM_MIN) / FADE_MIN) * (1.0 - smooth01((minutesSinceStart - END_MIN) / FADE_MIN))

    /** 0 to 1: how much the BG hangs high (the same measure as card 8). 1 = no brake. */
    fun hangWeight(slopePerHour: Double, bgMmol: Double, targetMmol: Double): Double =
        DayPlateau.flatFactor(slopePerHour) * DayPlateau.heightFactor(bgMmol, targetMmol)

    /**
     * The new dose. Only the part of [doseU] above [basalShareU] (the profile basal of one cycle) is cut, by the factor
     * 1 - (1 - smooth(room / part)) x [timeWeight] x (1 - [hangWeight]), room = [potU] - [givenU]. Never more than [doseU].
     */
    fun cutDose(doseU: Double, basalShareU: Double, potU: Double, givenU: Double, timeWeight: Double, hangWeight: Double): Double {
        if (!doseU.isFinite() || doseU <= 0.0) return doseU
        val above = (doseU - basalShareU.coerceAtLeast(0.0)).coerceAtLeast(0.0)
        if (above <= 0.0) return doseU
        val brake = 1.0 - smooth01((potU - givenU) / above)
        val keep = 1.0 - brake * timeWeight.coerceIn(0.0, 1.0) * (1.0 - hangWeight.coerceIn(0.0, 1.0))
        return (doseU - above * (1.0 - keep)).coerceIn(0.0, doseU)
    }

    // ── The meal being followed ───────────────────────────────────────────

    /** The meal being followed: start, the episode that started it, lowest BG, and the insulin given since the start (U). */
    data class Meal(val startMs: Long, val episodeId: Long, val lowBg: Double, val givenU: Double)

    /**
     * One cycle. A new meal starts on a new episode id ([episodeId] not -1 and not the episode of [meal]) when there is no meal
     * or the meal started at least [NEW_MEAL_GAP_MIN] minutes ago; [lowBeforeBg] is then the lowest BG of the look-back. The
     * meal is dropped after [END_MIN] + [FADE_MIN] minutes. [givenLastCycleU] is the insulin of the last cycle above the
     * profile basal; it counts from the cycle after the start.
     */
    fun follow(meal: Meal?, episodeId: Long, nowMs: Long, bgNow: Double, lowBeforeBg: Double, givenLastCycleU: Double): Meal? {
        var m = meal
        if (m != null && (nowMs - m.startMs) / 60_000.0 > END_MIN + FADE_MIN) m = null
        val newEpisode = episodeId != -1L && (m == null || m.episodeId != episodeId)
        if (newEpisode && (m == null || (nowMs - m.startMs) / 60_000.0 >= NEW_MEAL_GAP_MIN)) {
            return Meal(nowMs, episodeId, minOf(lowBeforeBg, bgNow), 0.0)
        }
        if (m == null) return null
        return m.copy(
            episodeId = if (newEpisode) episodeId else m.episodeId,
            lowBg = minOf(m.lowBg, bgNow),
            givenU = m.givenU + givenLastCycleU.coerceAtLeast(0.0)
        )
    }

    // ── Log (for the card and the CSV) ────────────────────────────────────

    /** One cycle with the brake active: the pot (U), the room left (U) and the cut (U). */
    data class Event(val timestampMs: Long, val potU: Double, val roomU: Double, val cutU: Double)

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val PREFS = "fcl_late_pot_log"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"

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
        val text = all.joinToString("\n") { listOf(it.timestampMs, it.potU, it.roomU, it.cutU).joinToString(SEP) }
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
