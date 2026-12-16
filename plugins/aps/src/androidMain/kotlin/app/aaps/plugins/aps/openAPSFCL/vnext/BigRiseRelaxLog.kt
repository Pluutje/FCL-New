package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Log of the experiment BIG_RISE_RELAX (card 2). It stores the cycles in which the card gave a part of the brake back.
 * This is only for the CSV log, so we can see later how much insulin the card gave.
 */
object BigRiseRelaxLog {

    /** One cycle in which the card gave back a part of the brake. */
    data class Event(
        val timestampMs: Long,
        /** How much the brake factor went up (0 to 1). */
        val brakeGiven: Double,
        /** The extra insulin of this cycle (U). */
        val givenU: Double
    )

    /** Extra insulin per cycle that is not worth to store (U). */
    const val MIN_STORE_U = 0.005

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val PREFS = "fcl_big_rise_relax_log"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"

    /** The extra insulin of one cycle: the dose with the relaxed brake minus the dose with the original brake. */
    fun givenU(decidedDose: Double, originalBrake: Double, relaxedBrake: Double, doseStrengthMul: Double): Double =
        (decidedDose * (relaxedBrake - originalBrake) * doseStrengthMul).coerceAtLeast(0.0)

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
        val text = all.joinToString("\n") { "${it.timestampMs}$SEP${it.brakeGiven}$SEP${it.givenU}" }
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
