package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Experiment "early dose follows the need" (10/12/2026).
 *
 * WHY: on 9/12/2026 at 19:05 the early dose gave 3.44 U late in a weak rise (delta 0.14 mmol/L per 5 minutes, IOB cover
 * 10.5 mmol/L while about 5 was needed to reach the predicted peak). The early dose is `maxSMB x factor`, whatever
 * is already on board. The peak cap only works for a boost dose, and the cover only fades the boost factor.
 *
 * HOW: the early target is lowered toward the smallest early dose. The part that is cut is [MAX_CUT] x strength x
 * `coverWeight` x [weakRiseWeight]. `coverWeight` (see [EarlyBoostCap.coverWeight]) is 0 when the insulin on board does
 * not cover the predicted peak and 1 when it covers it by 2 mmol/L or more. The cover alone is not enough: in the
 * real data it is near 1 also at the start of big meals, where the predicted peak is only about 1 mmol/L above the BG.
 * So the cut only counts when the rise is weak too. Both parts are gradual, so there is no step.
 *
 *
 * LIMITS: strength 0 is off (the default) and gives exactly the old target. The result is never below the smallest
 * early dose and never above the old target. Every layer after the early dose (MAX_SMB_CAP, IOB cap, hypo protection)
 * stays as it is. This card only makes the dose smaller. It does not move insulin to an earlier time.
 */
object EarlyNeedFollow {

    /** Largest share of the dose above the smallest early dose that is cut, at weight 1. */
    const val MAX_CUT = 0.8

    /** The rise is weak: full weight at a rise of [WEAK_FULL] mmol/L per 5 minutes or less, no weight at [WEAK_NONE] or more. */
    const val WEAK_FULL = 0.15
    const val WEAK_NONE = 0.35

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** 1 when the rise is weak, 0 when it is strong. A strong rise at the start of a meal keeps its full early dose. */
    fun weakRiseWeight(riseMmolPer5Min: Double): Double =
        1.0 - smooth01((riseMmolPer5Min - WEAK_FULL) / (WEAK_NONE - WEAK_FULL))

    /**
     * What the slider gives: 0 to [MAX_CUT], at full cover and a weak rise. It follows the square root of the strength, so the
     * low half of the slider already has an effect you can see (10 percent gives 25 percent cut, 20 gives 36, 50 gives 57).
     * [strength] 1.0 and above counts as 1.
     */
    fun sliderCut(strength: Double): Double = MAX_CUT * sqrt(strength.coerceIn(0.0, 1.0))

    /** Cut share 0 to [MAX_CUT]: the slider, the cover and the weak rise together. */
    fun cutShare(strength: Double, coverWeight: Double, riseMmolPer5Min: Double): Double =
        sliderCut(strength) * coverWeight.coerceIn(0.0, 1.0) * weakRiseWeight(riseMmolPer5Min)

    /** New early target. Never below [floorU] (or [targetU] itself when that is lower) and never above [targetU]. */
    fun followedTarget(targetU: Double, floorU: Double, share: Double): Double {
        val floor = minOf(floorU, targetU)
        return targetU - (targetU - floor) * share.coerceIn(0.0, 1.0)
    }

    // ── Events (for the CSV log) ──────────────────────────────────────────

    /** One cycle in which the card lowered the early target. */
    data class Event(
        val timestampMs: Long,
        /** How much the early target was lowered (U). */
        val cutU: Double,
        /** The cut share that was used (0 to [MAX_CUT]). */
        val share: Double
    )

    /** A cut smaller than this (U) is not stored. */
    const val MIN_STORE_U = 0.005

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val PREFS = "fcl_early_need_follow"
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
        val text = all.joinToString("\n") { "${it.timestampMs}$SEP${it.cutU}$SEP${it.share}" }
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
