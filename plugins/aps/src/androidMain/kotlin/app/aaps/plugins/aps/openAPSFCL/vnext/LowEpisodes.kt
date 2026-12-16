package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Finds the low BG episodes in the cycle rows, and measures what happened in the 4 hours after each one (15/12/2026).
 * It is used by [ReboundBrakeAdvisor] (experiment 6, the brake after a low BG).
 *
 * An episode starts at a BG under [LOW_BG] when there was no such BG in the 60 minutes before. It ends at the last reading of
 * the same run of low readings. The outcome is measured only when there is data for [OUTCOME_HOURS] hours after the end.
 */
object LowEpisodes {

    const val LOW_BG = 3.9

    /** After a low, the BG must be above this before a new low counts as a second low (mmol/L). */
    const val RECOVER_BG = 4.5

    /** Minutes without a low before a new low starts a new episode. */
    const val GAP_MIN = 60

    const val OUTCOME_HOURS = 4

    /** BG above this counts as overshoot (mmol/L). */
    const val HIGH_BG = 10.0

    /** A step between two readings counts for at most this many minutes. */
    private const val MAX_STEP_MIN = 10.0

    private const val MS_PER_MIN = 60_000L

    data class Episode(
        val startMs: Long,
        val endMs: Long,
        val lowestBg: Double,
        /** True when there is data for [OUTCOME_HOURS] hours after the end. The fields below are only valid then. */
        val complete: Boolean,
        /** The BG went above [RECOVER_BG] and then under [LOW_BG] again within [OUTCOME_HOURS] hours. */
        val secondLow: Boolean = false,
        /** Lowest BG of the second low. NaN when there is none. */
        val secondLowestBg: Double = Double.NaN,
        /** Highest BG in the [OUTCOME_HOURS] hours after the end. */
        val maxBg: Double = Double.NaN,
        /** Minutes above [HIGH_BG] in the [OUTCOME_HOURS] hours after the end. */
        val minutesHigh: Double = 0.0
    )

    /** [rows] must be sorted by time. */
    fun find(rows: List<LowBurden.Row>): List<Episode> {
        val result = ArrayList<Episode>()
        if (rows.isEmpty()) return result
        val lastTs = rows.last().timestampMs
        var lastLowEnd = Long.MIN_VALUE
        var i = 0
        while (i < rows.size) {
            val r = rows[i]
            if (r.bg >= LOW_BG) { i++; continue }
            // A run of low readings.
            var j = i
            var lowest = r.bg
            while (j + 1 < rows.size && rows[j + 1].bg < LOW_BG) { j++; lowest = minOf(lowest, rows[j].bg) }
            val startsNew = lastLowEnd == Long.MIN_VALUE || r.timestampMs - lastLowEnd >= GAP_MIN * MS_PER_MIN
            val endMs = rows[j].timestampMs
            if (startsNew) result.add(measure(rows, r.timestampMs, endMs, lowest, lastTs))
            lastLowEnd = endMs
            i = j + 1
        }
        return result
    }

    private fun measure(rows: List<LowBurden.Row>, startMs: Long, endMs: Long, lowest: Double, lastTs: Long): Episode {
        val untilMs = endMs + OUTCOME_HOURS * 60 * MS_PER_MIN
        if (lastTs < untilMs) return Episode(startMs, endMs, lowest, complete = false)
        var recovered = false
        var secondLow = false
        var secondLowest = Double.NaN
        var maxBg = Double.NEGATIVE_INFINITY
        var minutesHigh = 0.0
        var prevTs = endMs
        for (r in rows) {
            if (r.timestampMs <= endMs) continue
            if (r.timestampMs > untilMs) break
            if (r.bg > RECOVER_BG) recovered = true
            if (recovered && r.bg < LOW_BG) {
                secondLow = true
                secondLowest = if (secondLowest.isNaN()) r.bg else minOf(secondLowest, r.bg)
            }
            maxBg = maxOf(maxBg, r.bg)
            val step = ((r.timestampMs - prevTs) / MS_PER_MIN.toDouble()).coerceIn(0.0, MAX_STEP_MIN)
            if (r.bg > HIGH_BG) minutesHigh += step
            prevTs = r.timestampMs
        }
        if (maxBg == Double.NEGATIVE_INFINITY) maxBg = Double.NaN
        return Episode(startMs, endMs, lowest, true, secondLow, secondLowest, maxBg, minutesHigh)
    }
}
