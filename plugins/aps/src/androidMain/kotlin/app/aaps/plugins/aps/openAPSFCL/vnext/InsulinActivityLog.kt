package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Log only (4/12/2026): the insulin activity and the IOB that still acts in the next 60 minutes, for the CSV.
 *
 * Nothing in the dosing uses these values. After about a week we can check which of IOB, activity or near-term IOB
 * predicts the BG peak and the BG nadir best.
 *  - [activity] is `IobTotal.activity` of the AAPS IOB calculation at the start of the cycle (insulin units per minute).
 *    It is the same model as the yellow activity line in the BG graph.
 *  - [iobNext60] is the IOB now minus the IOB in 60 minutes (no new insulin). This is the part of the IOB that acts in the
 *    next hour.
 */
object InsulinActivityLog {

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 1000
    private const val PREFS = "fcl_insulin_activity_log"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"

    /** [cycleStartMs] is the start of the cycle, so it matches a CSV row. */
    data class Event(val cycleStartMs: Long, val activity: Double, val iobNext60: Double)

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
        val text = all.joinToString("\n") { "${it.cycleStartMs}$SEP${it.activity}$SEP${it.iobNext60}" }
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
