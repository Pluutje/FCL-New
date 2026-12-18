package app.aaps.plugins.aps.openAPSFCL.vnext

import kotlin.math.roundToInt

/**
 * Advice for a Temp Override preset that is used for a meal, for example "Moeilijke maaltijd" (16/12/2026).
 *
 * A preset has two settings: the extra insulin (U) that is released when the rise is confirmed, and the strength (x1.5 for
 * 150 percent). Both are settings of the user, there is no slider. The advisor never changes them. It only measures what
 * happened after each use of the preset and gives a hint.
 *
 * One use of a preset is a SESSION: a run of cycles with the override on ([MAX_GAP_MIN] minutes of gap are bridged). The meal
 * starts at the first release of the extra insulin. For each session it measures, in the [OUTCOME_HOURS] hours after the start:
 * the highest BG, the lowest BG after that peak, and the insulin that was delivered.
 *
 * The sessions with the same settings as the last session are the recent ones. Sessions with other settings are the reference
 * (only shown). So a change of a setting starts a new period by itself, with no stored history.
 *
 * Rules (one step at a time, and the low BG counts heavier than the high BG):
 *  - Lower: one session with a lowest BG under [SEVERE_LOW_BG], or at least [MIN_SESSIONS] sessions of which at least half
 *    ended under [LOW_BG]. First lower the extra insulin by [EXTRA_STEP_U]. When there is no extra insulin to lower, lower the
 *    strength by [MUL_STEP].
 *  - Raise: at least [MIN_SESSIONS_RAISE] sessions, none under [SAFE_BG], and at least half with a peak of [HIGH_PEAK_BG] or
 *    more. Raise the extra insulin by [RAISE_STEP_U] (only when the preset has extra insulin).
 *  - Else keep.
 *
 * It cannot see what the user ate, or what the user did to avoid a low BG. A user who eats against a low BG makes the lowest
 * BG look better than the insulin was. Read the advice as a hint.
 */
object OverrideAdvisor {

    const val OUTCOME_HOURS = 5
    const val DOSE_HOURS = 4
    /**
     * 17/12/2026 06:00 UTC: the override changed from three portions to one pool. A use before this time worked in another way, so
     * its result says nothing about the settings now. Such a use is only shown as "other settings". Raise this value when the
     * override code changes again in a way that changes the dose.
     */
    const val CODE_CHANGE_MS = 1_797_487_200_000L

    const val MAX_GAP_MIN = 15
    const val MAX_BRIDGE_MIN = 45
    private const val END_MARGIN_MIN = 5
    const val KEEP_DAYS = 90

    const val MIN_SESSIONS = 3
    const val MIN_SESSIONS_RAISE = 4
    const val RECENT_SESSIONS = 6

    const val SEVERE_LOW_BG = 3.0
    const val LOW_BG = 3.5
    const val SAFE_BG = 4.5
    const val HIGH_PEAK_BG = 12.0

    const val EXTRA_STEP_U = 1.0
    const val RAISE_STEP_U = 0.5
    const val MAX_EXTRA_U = 10.0
    const val MUL_STEP = 0.25
    const val MIN_MUL = 1.0

    private const val MS_PER_MIN = 60_000L
    private const val MS_PER_HOUR = 60L * MS_PER_MIN
    private const val MS_PER_DAY = 24L * MS_PER_HOUR
    private const val BEFORE_START_MIN = 10L

    /** One cycle: the log of the override joined with BG, IOB and the insulin that the pump delivered. */
    data class Row(
        val timestampMs: Long,
        val bg: Double,
        val iob: Double,
        val deliveredU: Double,
        val active: Boolean,
        val preset: String?,
        val effectiveMul: Double,
        /** The extra insulin that is not yet delivered. At the start of a session it is the whole extra. */
        val pendingExtraU: Double,
        /** The part of the extra insulin that was released in this cycle. */
        val portionU: Double,
        /** Minutes left of the override, or -1 when it is not known. Used to join the parts of one session. */
        val remainingMin: Int = -1
    )

    data class Session(
        val preset: String,
        val startMs: Long,
        /** The first release of the extra insulin, or the start of the session when there is none. */
        val anchorMs: Long,
        val extraU: Double,
        val mul: Double,
        /** True when there is data for [OUTCOME_HOURS] hours after [anchorMs]. The fields below are only valid then. */
        val complete: Boolean,
        val peakBg: Double = Double.NaN,
        val lowestBg: Double = Double.NaN,
        val deliveredU: Double = 0.0
    ) {
        /** The settings of the preset. Two sessions with the same key had the same settings. */
        val settingsKey: String get() = "${(extraU * 10).roundToInt()}/${(mul * 100).roundToInt()}"
    }

    data class Stats(
        val sessions: Int,
        val lows: Int,
        val lowestBg: Double,
        val meanPeakBg: Double,
        val meanDeliveredU: Double
    )

    data class Signals(
        val preset: String,
        val extraU: Double,
        val mul: Double,
        val recent: Stats,
        val reference: Stats,
        /** The highest BG of the recent sessions, and how many reached [HIGH_PEAK_BG]. */
        val highPeaks: Int,
        val severeLow: Boolean,
        val anyUnderSafe: Boolean
    )

    sealed class Advice {
        /** No use of a preset in the last [KEEP_DAYS] days. */
        object NoSessions : Advice()
        data class NotEnoughData(val signals: Signals) : Advice()
        data class Keep(val signals: Signals) : Advice()
        data class LowerExtra(val toExtraU: Double, val signals: Signals) : Advice()
        data class LowerStrength(val toMul: Double, val signals: Signals) : Advice()
        data class RaiseExtra(val toExtraU: Double, val signals: Signals) : Advice()
    }

    /** [rows] must be sorted by time. */
    fun findSessions(rows: List<Row>): List<Session> {
        val result = ArrayList<Session>()
        if (rows.isEmpty()) return result
        val lastTs = rows.last().timestampMs
        var i = 0
        while (i < rows.size) {
            val first = rows[i]
            val name = first.preset?.trim()
            if (!first.active || name.isNullOrEmpty()) { i++; continue }
            var lastActive = i
            var extra = first.pendingExtraU
            var mul = first.effectiveMul
            var anchor: Long? = if (first.portionU > 0.0) first.timestampMs else null
            var k = i + 1
            while (k < rows.size && rows[k].timestampMs - rows[lastActive].timestampMs <= MAX_BRIDGE_MIN * MS_PER_MIN) {
                val r = rows[k]
                val gapMin = (r.timestampMs - rows[lastActive].timestampMs) / MS_PER_MIN
                if (r.active && r.preset?.trim() == name && continues(rows[lastActive], r, gapMin)) {
                    lastActive = k
                    extra = maxOf(extra, r.pendingExtraU + r.portionU)
                    mul = maxOf(mul, r.effectiveMul)
                    if (anchor == null && r.portionU > 0.0) anchor = r.timestampMs
                } else if (r.active) {
                    break
                }
                k++
            }
            val start = first.timestampMs
            val anchorMs = anchor ?: start
            result.add(measure(rows, name, start, anchorMs, extra, mul, lastTs))
            i = lastActive + 1
        }
        return result
    }

    /**
     * True when [next] is the same session as [last]. A gap of up to [MAX_GAP_MIN] minutes is always bridged. A longer gap (up to
     * [MAX_BRIDGE_MIN]) is bridged only when the time left counts down as it should: the old session had not ended yet, and the
     * time left now is not more than before. Else it is a new use of the preset. (17/12/2026: cycles with a wrong "off"
     * in the log cut one lunch in two sessions.)
     */
    private fun continues(last: Row, next: Row, gapMin: Long): Boolean {
        if (gapMin <= MAX_GAP_MIN) return true
        if (last.remainingMin < 0 || next.remainingMin < 0) return false
        return last.remainingMin > END_MARGIN_MIN && next.remainingMin <= last.remainingMin &&
            last.remainingMin - next.remainingMin <= gapMin + END_MARGIN_MIN
    }

    private fun measure(rows: List<Row>, preset: String, startMs: Long, anchorMs: Long, extra: Double, mul: Double, lastTs: Long): Session {
        val untilMs = anchorMs + OUTCOME_HOURS * MS_PER_HOUR
        if (lastTs < untilMs) return Session(preset, startMs, anchorMs, extra, mul, complete = false)
        var peak = Double.NEGATIVE_INFINITY
        var peakTs = anchorMs
        var delivered = 0.0
        val doseFrom = anchorMs - BEFORE_START_MIN * MS_PER_MIN
        val doseUntil = anchorMs + DOSE_HOURS * MS_PER_HOUR
        for (r in rows) {
            if (r.timestampMs < doseFrom) continue
            if (r.timestampMs > untilMs) break
            if (r.timestampMs <= doseUntil) delivered += r.deliveredU
            if (r.timestampMs >= anchorMs && r.timestampMs <= anchorMs + 3 * MS_PER_HOUR && r.bg > peak) {
                peak = r.bg; peakTs = r.timestampMs
            }
        }
        if (peak == Double.NEGATIVE_INFINITY) return Session(preset, startMs, anchorMs, extra, mul, complete = false)
        val lowest = rows.filter { it.timestampMs in peakTs..untilMs }.minOfOrNull { it.bg } ?: Double.NaN
        return Session(preset, startMs, anchorMs, extra, mul, true, peak, lowest, delivered)
    }

    fun evaluate(sessions: List<Session>, nowMs: Long, codeChangeMs: Long = CODE_CHANGE_MS): Advice {
        val inRange = sessions.filter { it.startMs >= nowMs - KEEP_DAYS * MS_PER_DAY }
        val latest = inRange.maxByOrNull { it.startMs } ?: return Advice.NoSessions
        val ofPreset = inRange.filter { it.preset == latest.preset && it.complete }
        val currentKey = (ofPreset.maxByOrNull { it.startMs } ?: latest).settingsKey
        // Only uses since the last change of the override code count as recent (see `CODE_CHANGE_MS`).
        fun isRecent(s: Session) = s.settingsKey == currentKey && s.startMs >= codeChangeMs
        val recent = ofPreset.filter { isRecent(it) }.sortedByDescending { it.startMs }.take(RECENT_SESSIONS)
        val reference = ofPreset.filter { !isRecent(it) }
        val shown = ofPreset.maxByOrNull { it.startMs } ?: latest

        val severe = recent.any { it.lowestBg < SEVERE_LOW_BG }
        val s = Signals(
            preset = latest.preset, extraU = shown.extraU, mul = shown.mul,
            recent = stats(recent), reference = stats(reference),
            highPeaks = recent.count { it.peakBg >= HIGH_PEAK_BG },
            severeLow = severe,
            anyUnderSafe = recent.any { it.lowestBg < SAFE_BG }
        )

        val lows = s.recent.lows
        val tooLow = severe || (recent.size >= MIN_SESSIONS && lows * 2 >= recent.size)
        if (tooLow) {
            if (shown.extraU - EXTRA_STEP_U >= 0.0 && shown.extraU > 0.0) {
                return Advice.LowerExtra(maxOf(0.0, shown.extraU - EXTRA_STEP_U), s)
            }
            if (shown.mul - MUL_STEP >= MIN_MUL) return Advice.LowerStrength(shown.mul - MUL_STEP, s)
            return Advice.Keep(s)
        }
        if (recent.size < MIN_SESSIONS) return Advice.NotEnoughData(s)

        val canRaise = recent.size >= MIN_SESSIONS_RAISE && !s.anyUnderSafe && s.highPeaks * 2 >= recent.size &&
            shown.extraU > 0.0 && shown.extraU + RAISE_STEP_U <= MAX_EXTRA_U
        if (canRaise) return Advice.RaiseExtra(shown.extraU + RAISE_STEP_U, s)
        return Advice.Keep(s)
    }

    private fun stats(list: List<Session>): Stats {
        if (list.isEmpty()) return Stats(0, 0, Double.NaN, Double.NaN, 0.0)
        return Stats(
            sessions = list.size,
            lows = list.count { it.lowestBg < LOW_BG },
            lowestBg = list.minOf { it.lowestBg },
            meanPeakBg = list.map { it.peakBg }.average(),
            meanDeliveredU = list.map { it.deliveredU }.average()
        )
    }

    /** The multiplier as a percentage, for a text. */
    fun mulPercent(mul: Double): Int = (mul * 100).roundToInt()
}
