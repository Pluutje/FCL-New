package app.aaps.plugins.aps.openAPSFCL.sim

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
 *
 * Besides the numbers per variant, the doses of 1.0 U or more that come AFTER the first commit are counted
 * (how often, how big, how soon), so we can see if it is safe to skip one or two of them to pay back the extra.
 *
 * Result in `FCL_SIM_OUT`: `safety_result.txt`, `safety_meals.csv` (per meal and variant) and `safety_later.csv` (later commits).
 */
class FclSimMealSafetyTest {

    private class Variant(val name: String, val spec: String)

    // spec after the scale: gateLo:gateHi:payback:expiryMin:minDose:delayMin:extraFrac:payFrac:parts:skip:commitMin:timeMode
    // pay = share of the extra dose that is paid back, in 3 equal parts on 3 cycles in a row, after [skip] cycles of nothing
    private fun fix(pct: Double, pay: Double, skip: Int) =
        "1.0:0:0:0:120:0:0:$pct:$pay:${if (pay > 0) 3 else 0}:$skip:0.9:1"

    // Debt mode (timeMode 2): 50 percent of the extra dose is the debt, at most 1/3 of it per cycle after 1 skipped cycle, until it
    // is paid. The step is full until [full] minutes after the extra dose and fades to 0 at [end] minutes, then the debt is dropped.
    private fun debt(pct: Double, full: Int, end: Int) =
        "1.0:0:0:0:120:0:0:$pct:0.5:0:1:0.9:2:$full:$end:4.0:5.0"

    // Optional: `FCL_SIM_VARIANTS` = names separated by commas. `base` and `fix30` always run (the meal list needs them).
    private val allVariants = listOf(
        Variant("base", "1.0:0:0:0:0:0:0:0:0:0:0:0.9:0"),
        Variant("fix30", fix(0.3, 0.0, 0)),
        Variant("fix30p50s5", fix(0.3, 0.5, 1)),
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

    private val variants: List<Variant> = System.getenv("FCL_SIM_VARIANTS")?.takeIf { it.isNotBlank() }?.let { list ->
        val wanted = list.split(',').map { it.trim() }.toSet() + setOf("base", "fix30")
        allVariants.filter { it.name in wanted }
    } ?: allVariants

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
        val partialFile = File(outDir, "safety_partial.txt").also { it.writeText("") }
        val before = 30 * 60_000L
        val after = 240 * 60_000L

        val refFiles = worlds.associateWith { File(outDir, "safety_ref_$it.csv") }
        for (w in worlds) FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, refFiles[w]!!.path, w, 1.0, false)
        val meals = FclSimMealTools.findMeals(refFiles[1.0]!!)

        val meal = StringBuilder("log;world;meal_utc;variant;valid;peak;minbg;late_u;total_u;min_high;min_low\n")
        val later = StringBuilder("log;world;meal_utc;variant;first_u;first_min;extra_u;later60;later120;later_u_120;next1_u;next2_u;paid_u;paid_min_last\n")
        val txt = StringBuilder("meals found: ${meals.size}\n")
        for (world in worlds) {
            val metrics = HashMap<String, List<FclSimMealTools.Metrics>>()
            val files = HashMap<String, File>()
            for (v in variants) {
                val spec = meals.joinToString("|") { "${it - before}:${it + after}:${v.spec}" }
                val f = File(outDir, "safety_${world}_${v.name}.csv")
                FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, f.path, world, 1.0, true, windowSpec = spec)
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
