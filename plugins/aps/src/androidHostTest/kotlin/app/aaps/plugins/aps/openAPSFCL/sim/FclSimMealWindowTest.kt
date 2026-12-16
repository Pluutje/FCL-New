package app.aaps.plugins.aps.openAPSFCL.sim

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.time.Instant
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Meal window test: what does the size of the FIRST early dose of a meal do to the insulin that comes later,
 * the total insulin and the lowest BG? Only runs when `FCL_SIM_LOG` is set.
 *
 * The meals are found in the log itself: a rise of at least 2.5 mmol/L within 90 minutes, that starts from a low point.
 * A rise after a real low (real BG below 3.9 in the 90 minutes before) is skipped: that is recovery, not a meal.
 * The sim adds no rescue carbs in this test (the real log has the real ones).
 * Rises less than 270 minutes after the start of the last one are skipped (the windows must not overlap).
 * `FCL_SIM_MEALS` (UTC start times, separated by commas) overrides this.
 *
 * For every meal, the algorithm is free from 30 minutes before to 4 hours after the start of the rise. Outside the
 * windows the doses of the real day are applied. Every window starts with the real BG and BG history. In each window the first
 * dose of 1.0 U or more (the "commit") is multiplied by 0.5, 1.0 or 1.5. The real day (logged doses) is the reference.
 * Each run is made in two worlds: insulin works as the ISF in the log says (1.0) and much weaker (0.4).
 * A meal counts only when the commit was really found (the doses of x0.5 and x1.5 differ at the first difference by 0.3 U or more).
 *
 * Result in the folder of `FCL_SIM_OUT`: `meal_window_result.txt` (all meals and the mean effect) and
 * `meal_window_meals.csv` (one line per meal and world, to add up over several logs).
 */
class FclSimMealWindowTest {


    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    fun mealWindows() {
        val log = System.getenv("FCL_SIM_LOG")
        val outDir = File(System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim")).let {
            if (it.extension.isNotEmpty()) it.parentFile else it
        }.also { it.mkdirs() }
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: ""
        val lo = 0.5
        val mid = 1.0
        val hi = 1.5
        val worlds = listOf(1.0, 0.4)
        val before = 30 * 60_000L
        val after = 240 * 60_000L

        // The reference runs (real doses) also give the real BG, to find the meals
        val refFiles = worlds.associateWith { File(outDir, "window_ref_$it.csv") }
        for (w in worlds) FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, refFiles[w]!!.path, w, 1.0, false)
        val meals = System.getenv("FCL_SIM_MEALS")?.split(',')?.map { Instant.parse(it.trim()).toEpochMilli() }
            ?: FclSimMealTools.findMeals(refFiles[1.0]!!)

        val sb = StringBuilder("meals found: ${meals.size}\n")
        val csv = StringBuilder("log;world;meal_utc;valid;peak_lo;peak_hi;minbg_lo;minbg_hi;u030_lo;u030_hi;late_lo;late_hi;total_lo;total_hi;high_lo;high_hi;low_lo;low_hi\n")
        for (world in worlds) {
            sb.append("=== world isfScale=$world ===\n")
            val ref = meals.map { FclSimMealTools.metrics(refFiles[world]!!, it) }
            val files = HashMap<Double, File>()
            val results = HashMap<Double, List<FclSimMealTools.Metrics>>()
            for (scale in listOf(lo, mid, hi)) {
                val spec = meals.joinToString("|") { "${it - before}:${it + after}:$scale" }
                val f = File(outDir, "window_${world}_$scale.csv")
                FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, f.path, world, 1.0, true, windowSpec = spec)
                files[scale] = f
                results[scale] = meals.map { FclSimMealTools.metrics(f, it) }
            }
            val valid = meals.map { commitFound(files[lo]!!, files[hi]!!, it - before) }
            sb.append("meal;valid;peak real/lo/mid/hi;minBg real/lo/mid/hi;U late real/lo/mid/hi;U total real/lo/mid/hi\n")
            for ((m, t) in meals.withIndex()) {
                val a = results[lo]!![m]; val b = results[mid]!![m]; val c = results[hi]!![m]; val r = ref[m]
                sb.append("${Instant.ofEpochMilli(t)};${if (valid[m]) "yes" else "no"};" +
                    "%.1f/%.1f/%.1f/%.1f;%.1f/%.1f/%.1f/%.1f;%.1f/%.1f/%.1f/%.1f;%.1f/%.1f/%.1f/%.1f\n".format(
                        r.peak, a.peak, b.peak, c.peak, r.minBg, a.minBg, b.minBg, c.minBg,
                        r.u60240, a.u60240, b.u60240, c.u60240, r.uTotal, a.uTotal, b.uTotal, c.uTotal
                    ))
                val x = results[lo]!![m]; val y = results[hi]!![m]
                csv.append("${File(log).name};$world;${Instant.ofEpochMilli(t)};${if (valid[m]) 1 else 0};" +
                    "%.2f;%.2f;%.2f;%.2f;%.2f;%.2f;%.2f;%.2f;%.2f;%.2f;%.0f;%.0f;%.0f;%.0f\n".format(
                        x.peak, y.peak, x.minBg, y.minBg, x.u030, y.u030, x.u60240, y.u60240, x.uTotal, y.uTotal,
                        x.minHigh, y.minHigh, x.minLow, y.minLow
                    ))
            }
            // Effect of +50% on the first commit: (x1.5 - x0.5) / 2, over the valid meals
            val idx = meals.indices.filter { valid[it] }
            sb.append("effect of +50% on the first commit (x1.5 minus x0.5, divided by 2), ${idx.size} valid meals:\n")
            if (idx.isNotEmpty()) {
                val names = listOf("peak", "minBg", "U 0-30", "U 60-240 (late)", "U total", "min>10", "min<3.9")
                val eff = idx.map { m ->
                    val a = results[lo]!![m]; val b = results[hi]!![m]
                    listOf(b.peak - a.peak, b.minBg - a.minBg, b.u030 - a.u030, b.u60240 - a.u60240, b.uTotal - a.uTotal, b.minHigh - a.minHigh, b.minLow - a.minLow).map { it / 2 }
                }
                for ((c, name) in names.withIndex()) {
                    val v = eff.map { it[c] }
                    val mean = v.average()
                    val sd = sqrt(v.sumOf { (it - mean) * (it - mean) } / maxOf(1, v.size - 1))
                    val se = sd / sqrt(v.size.toDouble())
                    sb.append("  %-16s mean %+.2f  (+-%.2f)  meals lower %d, higher %d\n".format(name, mean, se, v.count { it < -0.005 }, v.count { it > 0.005 }))
                }
            }
            sb.append("\n")
        }
        val text = sb.toString().replace(',', '.')
        File(outDir, "meal_window_result.txt").writeText(text)
        File(outDir, "meal_window_meals.csv").writeText(csv.toString().replace(',', '.'))
        println(text)
    }

    /** The commit was found when the doses of the two runs differ, and the first difference is 0.3 U or more. */
    private fun commitFound(low: File, high: File, windowStart: Long): Boolean {
        val a = doses(low); val b = doses(high)
        for (i in a.indices) {
            if (a[i].first < windowStart) continue
            val d = b.getOrNull(i)?.second?.minus(a[i].second) ?: return false
            if (abs(d) > 0.01) return abs(d) >= 0.3
            if (a[i].first > windowStart + 270 * 60_000L) return false
        }
        return false
    }

    private fun doses(file: File) = file.readLines().drop(1).map { it.split(';') }.map { Instant.parse(it[0]).toEpochMilli() to it[4].toDouble() }
}
