package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import android.content.Context
import app.aaps.plugins.aps.openAPSFCL.vnext.database.FCLAnalyzerDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** One stored meal: how the BG rose, how much insulin came early, and what happened after the peak. */
data class StoredMeal(
    val peakMs: Long,
    val startMs: Long,
    val bgStart: Double,
    val bgPeak: Double,
    val riseMin: Int,
    val lagMin: Int,
    /** Insulin above the basal in the first 30, 60, 120 and 240 minutes from the start of the rise (U). */
    val u30: Double,
    val u60: Double,
    val u120: Double,
    val u240: Double,
    /** Minutes in the 3 hours after the peak with the BG above target + 1.5. */
    val hangMin: Int,
    /** Lowest BG in the 4 hours after the peak (mmol/L). */
    val lowAfter: Double
) {
    val rise: Double get() = bgPeak - bgStart

    /** Share (0..1) of the insulin of the first 2 hours that came in the first 30 minutes. NaN without insulin. */
    val share30: Double get() = if (u120 > 0.0) u30 / u120 else Double.NaN
}

/**
 * Long-term store of the meals that the insulin timing card finds (kept 400 days, at most [MAX_MEALS]).
 * The cycle log is cleaned after 90 days; this keeps one short line per meal for later comparison of the early insulin
 * with the result. It only measures. It does not change any dose.
 *
 * A meal is stored when its outcome is complete (4 hours after the peak). The store is filled once per hour from the
 * loop cycle ([onCycle]) and when the card is opened ([refresh]). The first run reads the whole cycle log.
 */
object MealTimingStore {

    private const val PREFS = "fcl_meal_timing"
    private const val KEY_MEALS = "meals_v1"
    private const val KEY_BACKFILL = "backfill_v1_done"
    private const val KEEP_MS = 400L * 24 * 60 * 60 * 1000
    const val MAX_MEALS = 1500

    /** The outcome is complete this long after the peak. */
    private const val COMPLETE_AFTER_MS = 4L * 60 * 60 * 1000 + 15 * 60 * 1000

    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val CHUNK_DAYS = 30L
    private const val BACKFILL_BLOCKS = 4

    /** Every run reads this many days back from now, so a meal that was not complete yet is found later. */
    private const val REFRESH_DAYS = 2L

    @Volatile private var lastRunHourKey = -1L
    @Volatile private var running = false
    private val scope = CoroutineScope(Dispatchers.IO)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): List<StoredMeal> {
        val raw = prefs(context).getString(KEY_MEALS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { parseLine(it) }.sortedBy { it.peakMs }
    }

    internal fun encodeLine(m: StoredMeal): String =
        "${m.peakMs}|${m.startMs}|${m.bgStart}|${m.bgPeak}|${m.riseMin}|${m.lagMin}|" +
            "${m.u30}|${m.u60}|${m.u120}|${m.u240}|${m.hangMin}|${m.lowAfter}"

    internal fun parseLine(line: String): StoredMeal? {
        val p = line.split("|")
        if (p.size != 12) return null
        return try {
            StoredMeal(
                peakMs = p[0].toLong(), startMs = p[1].toLong(), bgStart = p[2].toDouble(), bgPeak = p[3].toDouble(),
                riseMin = p[4].toInt(), lagMin = p[5].toInt(),
                u30 = p[6].toDouble(), u60 = p[7].toDouble(), u120 = p[8].toDouble(), u240 = p[9].toDouble(),
                hangMin = p[10].toInt(), lowAfter = p[11].toDouble()
            )
        } catch (_: Exception) {
            null
        }
    }

    // ── Export (goes with the CSV upload, inside the settings file, and as a CSV file in the ANALYSE folder) ──

    const val CSV_HEADER =
        "peak_utc;start_utc;bg_start;bg_peak;rise;rise_min;lag_min;u30;u60;u120;u240;share30;hang_min;low_after"

    /** One CSV line: times in UTC (ISO), numbers with a point, share30 empty when there was no insulin. */
    internal fun csvLine(m: StoredMeal): String {
        fun n(v: Double) = String.format(java.util.Locale.US, "%.2f", v)
        val share = m.share30.let { if (it.isNaN()) "" else String.format(java.util.Locale.US, "%.3f", it) }
        return listOf(
            Instant.ofEpochMilli(m.peakMs).toString(), Instant.ofEpochMilli(m.startMs).toString(),
            n(m.bgStart), n(m.bgPeak), n(m.rise), m.riseMin.toString(), m.lagMin.toString(),
            n(m.u30), n(m.u60), n(m.u120), n(m.u240), share, m.hangMin.toString(), n(m.lowAfter)
        ).joinToString(";")
    }

    /** All stored meals as CSV text (header and one line per meal). */
    fun csvText(context: Context): String =
        (listOf(CSV_HEADER) + load(context).map { csvLine(it) }).joinToString("\n") + "\n"

    /** The same lines for the settings file: one text per meal, so the pretty printing keeps one meal on one line. */
    fun exportJson(context: Context): JSONObject {
        val meals = load(context)
        return JSONObject()
            .put("columns", CSV_HEADER)
            .put("count", meals.size)
            .put("rows", JSONArray(meals.map { csvLine(it) }))
    }

    /** The meal of the analysis, or null when the outcome is not complete yet (or the start is not known). */
    internal fun toStored(e: InsulinTimingHistory.Episode, nowMs: Long): StoredMeal? {
        if (e.startMs <= 0L || e.hangMin < 0 || e.lowAfter.isNaN() || e.bgStart.isNaN()) return null
        if (nowMs - e.peakMs < COMPLETE_AFTER_MS) return null
        return StoredMeal(
            e.peakMs, e.startMs, e.bgStart, e.bgPeak, e.riseMin, e.lagMin, e.u30, e.u60, e.u120, e.u240, e.hangMin, e.lowAfter
        )
    }

    @Synchronized
    private fun merge(context: Context, found: List<StoredMeal>, nowMs: Long) {
        if (found.isEmpty()) return
        val map = load(context).associateBy { it.peakMs }.toMutableMap()
        found.forEach { map[it.peakMs] = it }
        val text = map.values.filter { nowMs - it.peakMs <= KEEP_MS }
            .sortedBy { it.peakMs }
            .takeLast(MAX_MEALS)
            .joinToString("\n") { encodeLine(it) }
        prefs(context).edit().putString(KEY_MEALS, text).apply()
    }

    /** Stores the complete meals of an analysis that was already done (the card does one when it opens). */
    fun addEpisodes(context: Context, episodes: List<InsulinTimingHistory.Episode>) {
        val now = System.currentTimeMillis()
        merge(context, episodes.mapNotNull { toStored(it, now) }, now)
    }

    /** Reads the cycle log from [fromMs] to [toMs] and stores the complete meals. Call on a background thread. */
    suspend fun refresh(context: Context, fromMs: Long, toMs: Long = System.currentTimeMillis()) {
        val now = System.currentTimeMillis()
        val dao = FCLAnalyzerDatabase.getInstance(context).cycleLogDao()
        // One day more at the start, so the first meal has insulin history.
        val rows = dao.getTimingRows(fromMs - DAY_MS, toMs + 60_000L)
        val meals = InsulinTimingHistory.analyze(rows).episodes.mapNotNull { toStored(it, now) }
        merge(context, meals, now)
    }

    /** Cheap when nothing is due: runs at most once per hour, on a background thread. */
    fun onCycle(context: Context) {
        val hourKey = System.currentTimeMillis() / 3_600_000L
        if (hourKey == lastRunHourKey || running) return
        lastRunHourKey = hourKey
        running = true
        scope.launch {
            try {
                val now = System.currentTimeMillis()
                if (!prefs(context).getBoolean(KEY_BACKFILL, false)) {
                    // First run: the whole cycle log (about 90 days), in blocks, so one slow block does not stop the rest.
                    var to = now
                    repeat(BACKFILL_BLOCKS) {
                        refresh(context, to - CHUNK_DAYS * DAY_MS, to)
                        to -= CHUNK_DAYS * DAY_MS
                    }
                    prefs(context).edit().putBoolean(KEY_BACKFILL, true).apply()
                } else {
                    refresh(context, now - REFRESH_DAYS * DAY_MS)
                }
            } catch (_: Exception) {
                // Nothing to do: the next hour tries again.
            } finally {
                running = false
            }
        }
    }
}
