package app.aaps.plugins.aps.openAPSFCL.vnext

import kotlin.math.max
import kotlin.math.min

/**
 * How low and for how long the BG was under [LOW_BG] after a meal (15/12/2026). Used by [FirstCommitExtraAdvisor].
 *
 * The burden is the area under [LOW_BG]: the depth (mmol/L under 3.9) times the minutes. A BG of 3.8 for 30 minutes counts
 * about 3, a BG of 3.0 for 30 minutes counts about 27. So a small dip hardly counts and a deep low counts a lot.
 *
 * Only minutes with insulin on board above zero count. A stable BG just under 3.9 with a negative IOB is not caused by the
 * insulin of the loop, so it is not a reason to lower the extra dose.
 */
object LowBurden {

    const val LOW_BG = 3.9

    /** The window starts this long after the start of the meal (minutes), and ends [END_MIN] minutes after it. */
    const val START_MIN = 60
    const val END_MIN = 240

    /** One cycle of the log: time, BG (mmol/L) and IOB (U). */
    data class Row(val timestampMs: Long, val bg: Double, val iob: Double)

    /** [burden] in mmol/L x minutes. [lowestBg] is the lowest BG with IOB above zero in the window, NaN when there is none. */
    data class Result(val burden: Double, val lowestBg: Double)

    /** A gap in the log longer than this (minutes) counts as this long, so a hole in the data does not count as a long low. */
    private const val MAX_STEP_MIN = 10.0

    /** [rows] must be sorted by time. [startMs] is the start of the meal. */
    fun measure(rows: List<Row>, startMs: Long): Result {
        val from = startMs + START_MIN * 60_000L
        val to = startMs + END_MIN * 60_000L
        var burden = 0.0
        var lowest = Double.NaN
        for (i in rows.indices) {
            val row = rows[i]
            if (row.timestampMs < from) continue
            if (row.timestampMs >= to) break
            if (row.iob <= 0.0) continue
            lowest = if (lowest.isNaN()) row.bg else min(lowest, row.bg)
            val next = rows.getOrNull(i + 1)?.timestampMs ?: (row.timestampMs + (MAX_STEP_MIN * 60_000L).toLong())
            val minutes = min((next - row.timestampMs) / 60_000.0, MAX_STEP_MIN)
            burden += max(0.0, LOW_BG - row.bg) * minutes
        }
        return Result(burden, lowest)
    }
}
