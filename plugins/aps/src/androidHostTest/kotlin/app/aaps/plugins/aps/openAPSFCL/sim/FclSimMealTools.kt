package app.aaps.plugins.aps.openAPSFCL.sim

import java.io.File
import java.time.Instant

/** Helpers of the meal window tests: finding the meals in a reference run, and the numbers of one window. */
internal object FclSimMealTools {

    data class Metrics(val peak: Double, val minBg: Double, val u030: Double, val u60240: Double, val uTotal: Double, val minHigh: Double, val minLow: Double)

    /**
     * Start times (ms) of meal like rises in the real BG of the reference file: BG 30 minutes later at least 1.0 higher,
     * the highest BG within 90 minutes at least 2.5 higher, and the start is not more than 0.3 above the lowest BG of the
     * 30 minutes before. At least 90 percent of the rows must be there in the 270 minutes of the window.
     */
    fun findMeals(ref: File): List<Long> {
        val rows = ref.readLines().drop(1).map { it.split(';') }.map { Instant.parse(it[0]).toEpochMilli() to it[1].toDouble() }
        val result = ArrayList<Long>()
        var nextAllowed = Long.MIN_VALUE
        for ((i, r) in rows.withIndex()) {
            val t = r.first
            if (t < nextAllowed) continue
            val prev = rows.subList(maxOf(0, i - 8), i).filter { t - it.first <= 30 * 60_000L }
            if (prev.size < 4) continue
            if (r.second > prev.minOf { it.second } + 0.3) continue
            // Not a recovery from a real low: the real BG of the 90 minutes before must stay at 3.9 or higher
            if (rows.any { it.first >= t - 90 * 60_000L && it.first <= t && it.second < 3.9 }) continue
            val next30 = rows.drop(i).firstOrNull { it.first >= t + 28 * 60_000L && it.first <= t + 35 * 60_000L } ?: continue
            if (next30.second - r.second < 1.0) continue
            val max90 = rows.subList(i, minOf(rows.size, i + 24)).filter { it.first <= t + 90 * 60_000L }.maxOf { it.second }
            if (max90 - r.second < 2.5) continue
            val inWindow = rows.count { it.first >= t - 30 * 60_000L && it.first < t + 240 * 60_000L }
            if (inWindow < 0.9 * 54) continue
            result.add(t)
            nextAllowed = t + 270 * 60_000L
        }
        return result
    }

    fun metrics(file: File, startMs: Long): Metrics {
        val rows = file.readLines().drop(1).map { it.split(';') }.map { Triple(Instant.parse(it[0]).toEpochMilli(), it[2].toDouble(), it[4].toDouble()) }
        fun inRange(from: Long, to: Long) = rows.filter { it.first >= startMs + from * 60_000L && it.first < startMs + to * 60_000L }
        val all = inRange(0, 240)
        val late = inRange(60, 240)
        return Metrics(
            peak = all.maxOf { it.second },
            minBg = late.minOf { it.second },
            u030 = inRange(0, 30).sumOf { it.third },
            u60240 = late.sumOf { it.third },
            uTotal = all.sumOf { it.third },
            minHigh = all.count { it.second > 10.0 } * 5.0,
            minLow = all.count { it.second < 3.9 } * 5.0
        )
    }
}
