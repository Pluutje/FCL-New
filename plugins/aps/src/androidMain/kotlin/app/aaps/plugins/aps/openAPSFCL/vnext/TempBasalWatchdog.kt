package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Timer that stops a high temp basal when no new cycle comes (3/12/2026).
 *
 * WHY: FCL sends almost the whole dose as a temp basal rate for one cycle of 5 minutes (rate = dose / 5 minutes).
 * The pump keeps this rate until the next cycle replaces it, and the minimum temp time that can be sent to the pump
 * is 30 minutes. When the next BG value is late, the high rate keeps running. On 3/12/2026 at 20:45 the rate was 22.2 U/h
 * and the next cycle came after 9 minutes, so 3.33 U was given instead of 1.95 U. The old safety nets only work inside
 * a cycle, so they cannot act when no cycle starts.
 *
 * HOW: after a cycle that sets a rate of at least [MIN_RATE_UH], a timer starts. A new cycle stops the timer. When the
 * timer ends first, the temp basal is cancelled (rate 0).
 *  - The wait is [CYCLE_MINUTES] plus a grace time. The grace time makes the extra insulin in a late cycle at most about
 *    [MAX_EXTRA_U]: grace = [MAX_EXTRA_U] / (rate per minute), between [MIN_GRACE_MINUTES] and [MAX_GRACE_MINUTES].
 *    So a high rate gets a short grace time and a low rate a longer one. It changes smoothly with the rate.
 *    The rates are real U/h. With U200 insulin the pump can run up to 50 U/h, where one minute is 0.83 U, so the
 *    shortest grace time is only half a minute (0.42 U at 50 U/h).
 *  - In the CSVs of 3/12/2026 nearly all cycles come after 4.5 to 5.5 minutes (Rick 95%, Ecko 97%), so a normal cycle
 *    does not reach the timer.
 *
 * LIMIT: when the pump connection fails, the cancel cannot reach the pump. The temp basal then runs for its 30 minutes.
 *
 * The calculation is pure and tested. The cases in which the timer cancelled a temp basal are stored and written to the CSV
 * (`watchdog_cancel`, `watchdog_rate_uh`).
 */
object TempBasalWatchdog {

    /** Below this rate (U/h) no timer is started: a late cycle can add little. */
    const val MIN_RATE_UH = 3.0

    const val CYCLE_MINUTES = 5.0

    /** About the most extra insulin (U) that a late cycle may add before the timer cancels. */
    const val MAX_EXTRA_U = 0.25

    const val MIN_GRACE_MINUTES = 0.5
    const val MAX_GRACE_MINUTES = 5.0

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 1000
    private const val PREFS = "fcl_temp_basal_watchdog"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"

    /** One cancel by the timer. [cycleStartMs] is the start of the cycle that set the rate, so it matches a CSV row. */
    data class Event(val cycleStartMs: Long, val rateUh: Double, val waitedMinutes: Double)

    /** Grace time in minutes after the cycle time. */
    fun graceMinutes(rateUh: Double): Double {
        if (!rateUh.isFinite() || rateUh <= 0.0) return MAX_GRACE_MINUTES
        return (MAX_EXTRA_U / (rateUh / 60.0)).coerceIn(MIN_GRACE_MINUTES, MAX_GRACE_MINUTES)
    }

    /** Minutes to wait for a new cycle before the cancel, or null when the rate is too low for a timer. */
    fun waitMinutes(rateUh: Double): Double? {
        if (!rateUh.isFinite() || rateUh < MIN_RATE_UH) return null
        return CYCLE_MINUTES + graceMinutes(rateUh)
    }

    fun waitMillis(rateUh: Double): Long? = waitMinutes(rateUh)?.let { (it * 60_000.0).toLong() }

    // ── Events (log only, for the CSV) ────────────────────────────────────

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
        }.sortedBy { it.cycleStartMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.cycleStartMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") { "${it.cycleStartMs}$SEP${it.rateUh}$SEP${it.waitedMinutes}" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_EVENTS, text).apply()
    }

    /** The event closest to [timestampMs] within [toleranceMs], for the CSV export. */
    fun nearest(sorted: List<Event>, timestampMs: Long, toleranceMs: Long): Event? {
        var best: Event? = null
        var bestD = Long.MAX_VALUE
        for (e in sorted) {
            val d = abs(e.cycleStartMs - timestampMs)
            if (d <= toleranceMs && d < bestD) {
                best = e
                bestD = d
            }
            if (e.cycleStartMs - timestampMs > toleranceMs) break
        }
        return best
    }
}
