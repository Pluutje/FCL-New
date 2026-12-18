package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Day plateau (experiment DAY_PLATEAU, 17/12/2026): by day, when the BG hangs just above target, a part of the dose that the
 * brakes already let through is added once more.
 *
 * WHY: on 17/12 the BG stayed at 8.1 to 8.4 for about 95 minutes (20:30 to 22:05). The persistence layer asked 4.43 U in 4 cycles,
 * the other brakes cut it to 0.69 U. A replay on the week of 10 to 17/12 gave about 0.5 U per day for this rule, and no extra dose
 * in the cycles before the 4 real lows of that week.
 *
 * HOW (all gradual, no hard steps): extra dose = dose that the brakes let through x score x slider.
 * The score is the product of five smooth parts: the long-hang factor (see [NightPlateau.hangFactor]), a flat BG, the height above
 * target, a low IOB, and the day weight (1 by day, 0 at night, where the night plateau card works).
 * At slider 100 percent the dose can be at most doubled. The extra dose is zero when a safety layer cut in the same cycle or the
 * hypo check is active. It is limited by the hourly budget of the night plateau card.
 */
object DayPlateau {

    /** Slope in mmol/L/h. The flat part is 0 at [FALL_FROM] and 1 at [FALL_FROM] + [FALL_SPAN] (falling side). */
    const val FALL_FROM = -1.5
    const val FALL_SPAN = 1.0

    /** Rising side: 1 up to [RISE_FROM], 0 at [RISE_FROM] + [RISE_SPAN]. A rising BG is a meal, not a plateau. */
    const val RISE_FROM = 0.0
    const val RISE_SPAN = 0.6

    /** Height above target in mmol/L: 0 at [HEIGHT_FROM], 1 at [HEIGHT_FROM] + [HEIGHT_SPAN] (full at 3.5 above target). */
    const val HEIGHT_FROM = 1.0
    const val HEIGHT_SPAN = 2.5

    /** IOB in U: factor 1 up to [IOB_FROM], 0 at [IOB_FROM] + [IOB_SPAN]. */
    const val IOB_FROM = 1.5
    const val IOB_SPAN = 3.5

    /** Below this score the extra dose is not stored in the log (U). */
    const val MIN_STORE_U = 0.005

    fun flatFactor(slopePerHour: Double): Double {
        if (!slopePerHour.isFinite()) return 0.0
        val notFalling = smooth01((slopePerHour - FALL_FROM) / FALL_SPAN)
        val notRising = 1.0 - smooth01((slopePerHour - RISE_FROM) / RISE_SPAN)
        return notFalling * notRising
    }

    fun heightFactor(bgMmol: Double, targetMmol: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite()) return 0.0
        return smooth01((bgMmol - targetMmol - HEIGHT_FROM) / HEIGHT_SPAN)
    }

    fun iobFactor(iobU: Double): Double {
        if (!iobU.isFinite()) return 0.0
        return 1.0 - smooth01((iobU - IOB_FROM) / IOB_SPAN)
    }

    /** Score 0 to 1. [dayWeight] is 1 by day and 0 at night (1 minus the night transition). */
    fun score(hang: Double, slopePerHour: Double, bgMmol: Double, targetMmol: Double, iobU: Double, dayWeight: Double): Double =
        hang.coerceIn(0.0, 1.0) * flatFactor(slopePerHour) * heightFactor(bgMmol, targetMmol) * iobFactor(iobU) *
            dayWeight.coerceIn(0.0, 1.0)

    /** The extra dose (U). [sliderFactor] is 0 to 1. Zero when a safety layer cut ([safetyCutU] above noise). */
    fun extraDoseU(doseU: Double, score: Double, sliderFactor: Double, safetyCutU: Double): Double {
        if (!doseU.isFinite() || doseU <= 0.0 || safetyCutU > 0.005) return 0.0
        return doseU * score.coerceIn(0.0, 1.0) * sliderFactor.coerceIn(0.0, 1.0)
    }

    // ── Log (for the card and the CSV) ────────────────────────────────────

    /** One cycle in which the card gave an extra dose. */
    data class Event(val timestampMs: Long, val score: Double, val extraU: Double)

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
            if (p.size != 3) return@mapNotNull null
            try {
                Event(p[0].toLong(), p[1].toDouble(), p[2].toDouble())
            } catch (_: Exception) {
                null
            }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") { "${it.timestampMs}$SEP${it.score}$SEP${it.extraU}" }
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

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
