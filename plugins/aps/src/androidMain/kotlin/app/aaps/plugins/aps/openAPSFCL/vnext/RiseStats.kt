package app.aaps.plugins.aps.openAPSFCL.vnext

import kotlin.math.max

/**
 * Statistics per BG rise (3/12/2026). Pure calculation on the cycle rows, used at CSV export.
 *
 * A rise starts when recentSlope >= [START_SLOPE] and ends when the BG is [END_DROP] below the peak.
 * Only rises of at least [MIN_RISE] mmol/L are kept. The goal is to compare MANY rises on average
 * (insulin per mmol, how early the insulin comes, how deep the BG falls after the peak). One rise alone says little.
 */
object RiseStats {

    const val START_SLOPE = 3.0
    const val END_DROP = 0.6
    const val MIN_RISE = 3.0
    const val EARLY_MIN = 15
    const val NADIR_HOURS = 4
    private const val MAX_GAP_MS = 30 * 60_000L

    data class Sample(
        val timestampMs: Long,
        val bg: Double,
        val iob: Double,
        val doseU: Double,
        val recentSlope: Double
    )

    data class Rise(
        val startMs: Long,
        val bgStart: Double,
        val peakBg: Double,
        val minToPeak: Int,
        val rise: Double,
        val iobStart: Double,
        val totalU: Double,
        val uPerMmol: Double,
        val earlyShare: Double,
        /** Lowest BG up to [NADIR_HOURS] hours after the peak. */
        val nadir: Double,
        /** False when the data does not yet cover [NADIR_HOURS] hours after the peak. */
        val nadirComplete: Boolean
    )

    fun find(samples: List<Sample>): List<Rise> {
        val s = samples.filter { it.bg.isFinite() }.sortedBy { it.timestampMs }
        val result = mutableListOf<Rise>()
        var i = 0
        while (i < s.size) {
            if (!(s[i].recentSlope >= START_SLOPE)) { i++; continue }
            val start = i
            var peakIdx = i
            var j = i + 1
            while (j < s.size) {
                if (s[j].timestampMs - s[j - 1].timestampMs > MAX_GAP_MS) break
                if (s[j].bg > s[peakIdx].bg) peakIdx = j
                if (s[j].bg <= s[peakIdx].bg - END_DROP) break
                j++
            }
            val end = minOf(j, s.size - 1)
            val rise = s[peakIdx].bg - s[start].bg
            if (rise >= MIN_RISE) result += build(s, start, peakIdx, end)
            i = max(end, start) + 1
        }
        return result
    }

    private fun build(s: List<Sample>, start: Int, peak: Int, end: Int): Rise {
        val t0 = s[start].timestampMs
        val part = s.subList(start, end + 1)
        val total = part.sumOf { it.doseU }
        val early = part.filter { it.timestampMs - t0 <= EARLY_MIN * 60_000L }.sumOf { it.doseU }
        val rise = s[peak].bg - s[start].bg
        val limit = s[peak].timestampMs + NADIR_HOURS * 3_600_000L
        val after = s.filter { it.timestampMs >= s[peak].timestampMs && it.timestampMs <= limit }
        return Rise(
            startMs = t0,
            bgStart = s[start].bg,
            peakBg = s[peak].bg,
            minToPeak = ((s[peak].timestampMs - t0) / 60_000L).toInt(),
            rise = rise,
            iobStart = s[start].iob,
            totalU = total,
            uPerMmol = if (rise > 0.0) total / rise else 0.0,
            earlyShare = if (total > 1e-9) early / total else 0.0,
            nadir = after.minOfOrNull { it.bg } ?: s[peak].bg,
            nadirComplete = s.last().timestampMs >= limit
        )
    }

    fun header(sep: String): String = listOf(
        "start_utc", "bg_start", "bg_peak", "min_to_peak", "rise", "iob_start", "total_u", "u_per_mmol",
        "early_share_15min", "nadir_4h", "nadir_complete", "reset_max_w", "reset_cycles", "advance_u", "payback_u"
    ).joinToString(sep)

    fun line(sep: String, r: Rise, startText: String, events: List<NewMealPayback.Event>): String {
        val endMs = r.startMs + r.minToPeak * 60_000L + 30 * 60_000L
        val inside = events.filter { it.timestampMs in r.startMs..endMs }
        fun d(x: Double) = "%.2f".format(java.util.Locale.US, x)
        return listOf(
            startText, d(r.bgStart), d(r.peakBg), r.minToPeak.toString(), d(r.rise), d(r.iobStart), d(r.totalU),
            d(r.uPerMmol), d(r.earlyShare), d(r.nadir), r.nadirComplete.toString(),
            d(inside.maxOfOrNull { it.weight } ?: 0.0), inside.count { it.weight > 0.02 }.toString(),
            d(inside.sumOf { it.advanceU }), d(inside.sumOf { it.paybackU })
        ).joinToString(sep)
    }
}
