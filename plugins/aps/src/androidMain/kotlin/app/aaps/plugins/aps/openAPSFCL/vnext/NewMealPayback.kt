package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Pay back the advance of the gradual new-meal reset (3/12/2026).
 *
 * WHY: [NewMealReset] gives a dose earlier than the old rule did. The dose that the old decay would have cut is
 * an ADVANCE. This file keeps the advance in a balance and takes it back from the later doses of the same rise,
 * plus an extra share chosen by the user (the experiment NEWMEAL_PAYBACK, 0 to 50 percent). So the total is not
 * higher than before, and with an extra share a little lower.
 *
 * HOW (all gradual, only downward):
 *  1. In a cycle where the reset acts but the old rule would not have fired, the share of the dose that the old
 *     decay would have cut is added to the balance ([advanceShare]).
 *  2. In a later cycle (the reset does not act any more) the dose is lowered by balance x (1 + extra). At least
 *     [MIN_KEEP_SHARE] of the dose stays. The balance goes down by what was taken back, divided by (1 + extra).
 *  3. The balance ends after [EXPIRE_MINUTES] minutes, or when the meal episode ends.
 *
 * The balance is kept in memory only. After a restart it starts again at 0, so that rise is not paid back.
 */
object NewMealPayback {

    const val CSV_TOLERANCE_MS = 150_000L

    /** The balance ends this many minutes after the last advance. */
    const val EXPIRE_MINUTES = 90

    /** At least this share of the dose is always given, so a payback never takes a dose to zero. */
    const val MIN_KEEP_SHARE = 0.10

    /** An advance share below this is counted as no advance. */
    const val ADVANCE_SHARE_MIN = 0.05

    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val PREFS = "fcl_new_meal_payback_log"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"

    /** One cycle in which the reset gave an advance or a payback was taken. */
    data class Event(
        val timestampMs: Long,
        /** Weight of the reset in this cycle, 0 to 1. */
        val weight: Double,
        /** Advance added to the balance in this cycle (U). */
        val advanceU: Double,
        /** Dose taken back in this cycle (U). */
        val paybackU: Double,
        /** Balance after this cycle (U). */
        val balanceU: Double,
        /**
         * Trough weight of the flat trough in this cycle, 0 to 1 (19/12/2026, the user). 0 means the
         * trough came the old way (a fall of 1.0 mmol) or there was no trough at all. See FlatTrough.
         */
        val flatTroughW: Double = 0.0
    )

    // ── Pure calculation (tested) ─────────────────────────────────────────

    /**
     * The share (0 to 1) of the dose of this cycle that is an advance: what the old decay would have cut.
     * 0 when the old rule would have fired too (nothing was moved forward), or when the decay did not rise.
     */
    fun advanceShare(oldDecay: Double, newDecay: Double, oldRuleMet: Boolean): Double {
        if (oldRuleMet) return 0.0
        if (!oldDecay.isFinite() || !newDecay.isFinite() || newDecay <= 1e-6 || newDecay <= oldDecay) return 0.0
        return (1.0 - oldDecay / newDecay).coerceIn(0.0, 1.0)
    }

    /** Result of a payback: the dose to take back and the balance that is left. */
    data class Result(val cutU: Double, val balanceAfterU: Double)

    /** The rise holds the payback back from this delta per 5 minutes on. */
    const val HOLD_FROM_DELTA = 0.05

    /** From this delta per 5 minutes the payback is held back completely. */
    const val HOLD_FULL_DELTA = 0.25

    /**
     * How much the rise holds the payback back: 0.0 when the BG is flat or falling, 1.0 while it clearly rises
     * ([HOLD_FULL_DELTA] and up), smooth in between.
     *
     * WHY (30/12/2026, de gebruiker): the payback had no rule on the rise at all. It fired as soon as the reset
     * stopped acting, whatever the BG was doing. On 30/12 the reset gave 1.73 U in advance at 11:40 and 11:45, and
     * at 11:55 and 12:00 the whole 1.99 U was taken back again while the BG stood at 10.1 and 10.4 and still rose
     * 0.4 mmol per 5 minutes; it went on to 13.1. Net the advance had done nothing. Over the whole week of that log,
     * 81 percent of everything that was paid back (2.29 of 2.81 U) went back while the BG was still clearly rising.
     * The rule of this project is that earlier insulin beats more insulin later, so the advance now stays out while
     * the rise lasts and is settled once it flattens.
     */
    fun riseHold(delta5m: Double): Double {
        if (!delta5m.isFinite()) return 0.0
        return smooth01((delta5m - HOLD_FROM_DELTA) / (HOLD_FULL_DELTA - HOLD_FROM_DELTA))
    }

    /**
     * Takes back [balanceU] x (1 + [extra]) x (1 - [riseHold]) from [doseU], but never more than
     * (1 - [MIN_KEEP_SHARE]) of the dose. [extra] is 0.0 to 0.5, [riseHold] 0.0 to 1.0 (see [riseHold]).
     * The balance goes down by the cut divided by (1 + extra). With riseHold 0.0 nothing changes.
     */
    fun payback(doseU: Double, balanceU: Double, extra: Double, riseHold: Double = 0.0): Result {
        if (doseU <= 0.0 || balanceU <= 0.0 || !doseU.isFinite() || !balanceU.isFinite()) return Result(0.0, balanceU.coerceAtLeast(0.0))
        val hold = if (riseHold.isFinite()) riseHold.coerceIn(0.0, 1.0) else 0.0
        val factor = 1.0 + extra.coerceIn(0.0, 1.0)
        val cut = minOf(balanceU * factor * (1.0 - hold), doseU * (1.0 - MIN_KEEP_SHARE))
        val left = (balanceU - cut / factor).coerceAtLeast(0.0)
        return Result(cut, left)
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    // ── Events (log only, for the CSV) ────────────────────────────────────

    fun loadEvents(context: Context): List<Event> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            // 5 fields is a line from before 19/12/2026, without the flat-trough weight
            if (p.size != 5 && p.size != 6) return@mapNotNull null
            try {
                Event(
                    p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble(),
                    if (p.size == 6) p[5].toDouble() else 0.0
                )
            } catch (_: Exception) { null }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") {
            "${it.timestampMs}$SEP${it.weight}$SEP${it.advanceU}$SEP${it.paybackU}$SEP${it.balanceU}" +
                "$SEP${it.flatTroughW}"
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
