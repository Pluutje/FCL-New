package app.aaps.plugins.aps.openAPSFCL.sim

import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.time.Instant

/**
 * Meal window test with safety variants for an extra first commit. Only runs when `FCL_SIM_LOG` is set.
 * The meals and the windows are the same as in [FclSimMealWindowTest].
 *
 * Variants (the first commit of 0.9 U or more gets a fixed extra dose of 30 or 50 percent of the max SMB; the total stays at the max SMB):
 *  - base     : the algorithm as it is
 *  - fixNN    : extra dose of NN percent, no payback
 *  - fixNNpPPsS : the same, and PP percent of the extra dose is taken off the next 3 cycles in a row (equal parts, big or small
 *    dose), after S minutes of nothing (s5: first payback 10 minutes after the commit, s10: 15 minutes after the commit)
 *  - potMM : meal pot (18/12/2026), no extra first commit. The total insulin above the basal of a meal follows the expected
 *    total rise (the usual rise of the last 28 days, or more when the BG has already risen more), MM/10 x the usual U per mmol/L.
 *    The usual values come from `meal_timing` in the settings file. See FclSimLoop.
 *  - lpMM_FF : late pot: the same pot with MM/10, but it only cuts from FF minutes after the start of the meal (fade-in over
 *    30 minutes). The windows start 30 minutes before the meal. lpMM_FFh: the same, but no brake while the BG hangs high
 *    (the hang measure of card 8).
 *  - c9_SS : card 9 exactly as in the app (LatePot), slider SS percent.
 *  - fixNNpPPsKnM : payback later: K cycles of nothing after the commit, then M parts (18/12/2026: the rise often slows down
 *    only 25 to 40 minutes after the commit)
 *
 * Besides the numbers per variant, the doses of 1.0 U or more that come AFTER the first commit are counted
 * (how often, how big, how soon), so we can see if it is safe to skip one or two of them to pay back the extra.
 *
 * Result in `FCL_SIM_OUT`: `safety_result.txt`, `safety_meals.csv` (per meal and variant) and `safety_later.csv` (later commits).
 */
class FclSimMealSafetyTest {

    private class Variant(val name: String, val spec: String)

    /** `FCL_SIM_OVERRIDE` = one or more changes, separated by "|", for example `store:fcl_experiment_strengths:day_plateau=0`. */
    private val overrides: String = System.getenv("FCL_SIM_OVERRIDE") ?: ""

    // spec after the scale: gateLo:gateHi:payback:expiryMin:minDose:delayMin:extraFrac:payFrac:parts:skip:commitMin:timeMode
    // pay = share of the extra dose that is paid back, in 3 equal parts on 3 cycles in a row, after [skip] cycles of nothing
    private fun fix(pct: Double, pay: Double, skip: Int, parts: Int = 3) =
        "1.0:0:0:0:120:0:0:$pct:$pay:${if (pay > 0) parts else 0}:$skip:0.9:1"

    // Debt mode (timeMode 2): 50 percent of the extra dose is the debt, at most 1/3 of it per cycle after 1 skipped cycle, until it
    // is paid. The step is full until [full] minutes after the extra dose and fades to 0 at [end] minutes, then the debt is dropped.
    private fun debt(pct: Double, full: Int, end: Int) =
        "1.0:0:0:0:120:0:0:$pct:0.5:0:1:0.9:2:$full:$end:4.0:5.0"

    // Meal pot: base algorithm, fields 14 to 18 at their defaults, then the pot fields (see FclSimLoop)
    /** Card 9 as in the app: only the slider and the usual meal. */
    private fun card9(rise: Double, uPerMmol: Double, percent: Int) =
        "1.0:0:0:0:0:0:0:0:0:0:0:0.9:0:30:75:4.0:5.0:$rise:$uPerMmol:0:1.2:0:0:$percent"

    private fun pot(rise: Double, uPerMmol: Double, mul: Double, grow: Double = 1.2, fromMealMin: Int = 0, hang: Boolean = false) =
        "1.0:0:0:0:0:0:0:0:0:0:0:0.9:0:30:75:4.0:5.0:$rise:$uPerMmol:$mul:$grow:${if (fromMealMin > 0) fromMealMin + 30 else 0}:${if (hang) 1 else 0}"

    /**
     * Usual rise (median, mmol/L) and usual insulin per mmol/L (median u240 / rise) of the meals of the last 28 days.
     * `FCL_SIM_POT_USUAL` = "rise:uPerMmol" is used instead, for older settings files without `meal_timing`.
     */
    private fun usualMeal(settingsPath: String): Pair<Double, Double> {
        System.getenv("FCL_SIM_POT_USUAL")?.split(':')?.takeIf { it.size == 2 }?.let { return it[0].toDouble() to it[1].toDouble() }
        if (settingsPath.isBlank() || !File(settingsPath).exists()) return 0.0 to 0.0
        val mt = JSONObject(File(settingsPath).readText()).optJSONObject("meal_timing") ?: return 0.0 to 0.0
        val cols = mt.optString("columns").split(';')
        val iStart = cols.indexOf("start_utc")
        val iRise = cols.indexOf("rise")
        val iU = cols.indexOf("u240")
        val rowsJson = mt.optJSONArray("rows") ?: return 0.0 to 0.0
        val rows = (0 until rowsJson.length()).map { rowsJson.getString(it).split(';') }
        val last = rows.maxOfOrNull { Instant.parse(it[iStart]).toEpochMilli() } ?: return 0.0 to 0.0
        val recent = rows.filter { Instant.parse(it[iStart]).toEpochMilli() >= last - 28L * 86_400_000L }
        val rise = recent.map { it[iRise].toDouble() }.sorted()
        val upm = recent.map { it[iU].toDouble() / it[iRise].toDouble() }.sorted()
        if (rise.isEmpty()) return 0.0 to 0.0
        return rise[rise.size / 2] to upm[upm.size / 2]
    }

    // Optional: `FCL_SIM_VARIANTS` = names separated by commas. `base` and `fix30` always run (the meal list needs them).
    private val allVariants = listOf(
        Variant("base", "1.0:0:0:0:0:0:0:0:0:0:0:0.9:0"),
        Variant("fix30", fix(0.3, 0.0, 0)),
        Variant("fix30p50s5", fix(0.3, 0.5, 1)),
        Variant("fix30p50s3n4", fix(0.3, 0.5, 3, 4)),
        Variant("fix30p50s4n5", fix(0.3, 0.5, 4, 5)),
        Variant("d30_31", debt(0.3, 30, 31)),
        Variant("d30_60", debt(0.3, 30, 60)),
        Variant("d30_75", debt(0.3, 30, 75)),
        Variant("d45_90", debt(0.3, 45, 90)),
        Variant("d30_120", debt(0.3, 30, 120)),
        Variant("fix50", fix(0.5, 0.0, 0)),
        Variant("fix50p50s5", fix(0.5, 0.5, 1)),
        Variant("e30_31", debt(0.5, 30, 31)),
        Variant("e30_75", debt(0.5, 30, 75)),
        Variant("e45_90", debt(0.5, 45, 90))
    )

    private fun variantsFor(settingsPath: String): List<Variant> {
        val (rise, upm) = usualMeal(settingsPath)
        val pots = if (upm > 0.0) {
            listOf(0.8, 1.0, 1.3, 1.6).map { Variant("pot%02d".format((it * 10).toInt()), pot(rise, upm, it)) } +
                listOf(0.6 to 90, 0.7 to 90, 0.8 to 90, 0.7 to 120, 0.8 to 120).map { (mul, from) ->
                    Variant("lp%02d_%d".format((mul * 10).toInt(), from), pot(rise, upm, mul, fromMealMin = from))
                } +
                listOf(0.6 to 90, 0.6 to 120, 0.7 to 120, 0.8 to 120).map { (mul, from) ->
                    Variant("lp%02d_%dh".format((mul * 10).toInt(), from), pot(rise, upm, mul, fromMealMin = from, hang = true))
                } +
                listOf(70, 85, 100).map { Variant("c9_$it", card9(rise, upm, it)) }
        } else {
            emptyList()
        }
        val all = allVariants + pots
        return System.getenv("FCL_SIM_VARIANTS")?.takeIf { it.isNotBlank() }?.let { list ->
            val wanted = list.split(',').map { it.trim() }.toSet() + setOf("base", "fix30")
            all.filter { it.name in wanted }
        } ?: all
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    fun mealSafety() {
        val log = System.getenv("FCL_SIM_LOG")
        val outDir = File(System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim")).let {
            if (it.extension.isNotEmpty()) it.parentFile else it
        }.also { it.mkdirs() }
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: ""
        // Optional: `FCL_SIM_WORLDS` = for example `1.0` (only that world, half the time). Default: both worlds.
        val worlds = System.getenv("FCL_SIM_WORLDS")?.takeIf { it.isNotBlank() }
            ?.split(',')?.map { it.trim().toDouble() } ?: listOf(1.0, 0.4)
        val variants = variantsFor(settings)
        val (usualRise, usualUPerMmol) = usualMeal(settings)
        val partialFile = File(outDir, "safety_partial.txt").also { it.writeText("") }
        val before = 30 * 60_000L
        val after = 240 * 60_000L

        val refFiles = worlds.associateWith { File(outDir, "safety_ref_$it.csv") }
        for (w in worlds) FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, refFiles[w]!!.path, w, 1.0, false, overrides)
        val meals = FclSimMealTools.findMeals(refFiles[1.0]!!)

        val meal = StringBuilder("log;world;meal_utc;variant;valid;peak;minbg;late_u;total_u;min_high;min_low\n")
        val later = StringBuilder("log;world;meal_utc;variant;first_u;first_min;extra_u;later60;later120;later_u_120;next1_u;next2_u;paid_u;paid_min_last\n")
        val txt = StringBuilder("meals found: ${meals.size}\n")
        txt.append("usual meal (28 days): rise %.2f mmol/L, %.2f U per mmol/L\n".format(usualRise, usualUPerMmol))
        if (overrides.isNotBlank()) txt.append("overrides: $overrides\n")
        for (world in worlds) {
            val metrics = HashMap<String, List<FclSimMealTools.Metrics>>()
            val files = HashMap<String, File>()
            for (v in variants) {
                val spec = meals.joinToString("|") { "${it - before}:${it + after}:${v.spec}" }
                val f = File(outDir, "safety_${world}_${v.name}.csv")
                FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, f.path, world, 1.0, true, overrides, windowSpec = spec)
                files[v.name] = f
                metrics[v.name] = meals.map { FclSimMealTools.metrics(f, it) }
                // After every variant: a line in `safety_partial.txt`, so a long run that is stopped still gives numbers
                if (files.containsKey("fix30")) {
                    val ok = meals.indices.filter { hasCommit(files.getValue("fix30"), meals[it] - before) }
                    val x = ok.map { metrics.getValue(v.name)[it] }
                    if (x.isNotEmpty()) {
                        partialFile.appendText(
                            "world %s;%s;n=%d;peak %.2f;minBg %.2f;total U %.2f;min>10 %.1f;<3.9: %d\n".format(
                                world.toString(), v.name, x.size, x.map { it.peak }.average(), x.map { it.minBg }.average(),
                                x.map { it.uTotal }.average(), x.map { it.minHigh }.average(), x.count { it.minBg < 3.9 }
                            ).replace(',', '.')
                        )
                    }
                }
            }
            // A meal counts when the first commit was found in the plain run
            val valid = meals.map { hasCommit(files.getValue("fix30"), it - before) }
            for ((m, t) in meals.withIndex()) for (v in variants) {
                val x = metrics.getValue(v.name)[m]
                meal.append("${File(log).name};$world;${Instant.ofEpochMilli(t)};${v.name};${if (valid[m]) 1 else 0};%.2f;%.2f;%.2f;%.2f;%.0f;%.0f\n".format(x.peak, x.minBg, x.u60240, x.uTotal, x.minHigh, x.minLow))
                if (valid[m]) later.append(laterLine(File(log).name, world, t, v.name, files.getValue(v.name), t - before))
            }
            val idx = meals.indices.filter { valid[it] }
            txt.append("=== world isfScale=$world, ${idx.size} valid meals ===\n")
            txt.append("variant;mean peak;mean minBg;mean late U;mean total U;mean min>10;meals <3.9\n")
            for (v in variants) {
                val x = idx.map { metrics.getValue(v.name)[it] }
                txt.append("%-8s;%.2f;%.2f;%.2f;%.2f;%.1f;%d\n".format(v.name, x.map { it.peak }.average(), x.map { it.minBg }.average(), x.map { it.u60240 }.average(), x.map { it.uTotal }.average(), x.map { it.minHigh }.average(), x.count { it.minBg < 3.9 }))
            }
            txt.append("\n")
        }
        File(outDir, "safety_result.txt").writeText(txt.toString().replace(',', '.'))
        File(outDir, "safety_meals.csv").writeText(meal.toString().replace(',', '.'))
        File(outDir, "safety_later.csv").writeText(later.toString().replace(',', '.'))
        println(txt.toString().replace(',', '.'))
    }

    private fun commitsOf(run: File) = File(run.path + ".commits.txt").takeIf { it.exists() }?.readLines() ?: emptyList()

    private fun hasCommit(run: File, windowStart: Long) = commitsOf(run).any { it.startsWith("DOSE;$windowStart;") }

    /** One line: the first commit, the doses of 1.0 U or more after it, and what was paid back. */
    private fun laterLine(logName: String, world: Double, mealMs: Long, variant: String, run: File, windowStart: Long): String {
        val lines = commitsOf(run).filter { it.split(';').getOrNull(1) == windowStart.toString() }
        val raw = lines.filter { it.startsWith("RAW;") }.map { it.split(';') }
        val first = raw.firstOrNull { it[4] == "FIRST" } ?: return ""
        val firstMin = first[2].toLong()
        val laterDoses = raw.filter { it[4] == "LATER" }.map { it[2].toLong() - firstMin to it[3].toDouble() }.sortedBy { it.first }
        val dose = lines.firstOrNull { it.startsWith("DOSE;") }?.split(';')
        val paid = lines.filter { it.startsWith("PAID;") }.map { it.split(';') }
        return "$logName;$world;${Instant.ofEpochMilli(mealMs)};$variant;${first[3]};$firstMin;${dose?.get(4) ?: "0"};" +
            "${laterDoses.count { it.first <= 60 }};${laterDoses.count { it.first <= 120 }};${laterDoses.filter { it.first <= 120 }.sumOf { it.second }};" +
            "${laterDoses.getOrNull(0)?.second ?: 0.0};${laterDoses.getOrNull(1)?.second ?: 0.0};" +
            "${paid.sumOf { it[3].toDouble() }};${paid.lastOrNull()?.get(2) ?: ""}\n"
    }
}
