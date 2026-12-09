package app.aaps.plugins.aps.openAPSFCL.sim

import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/**
 * Moves one setting at a time (the other settings stay as in the settings file of the user) and runs the
 * closed loop on a real logged day. The learners are switched off, or they would move the setting back.
 * Result: `sensitivity.csv` in the folder of `FCL_SIM_OUT`, one line per world and variation.
 *
 * Only runs when `FCL_SIM_LOG` is set. `FCL_SIM_WORLDS` is a list of body strengths, default "1.0"
 * (insulin works as the ISF of the log says). Example: "0.85,1.0,1.15".
 */
class FclSimSensitivityTest {

    private companion object {

        const val RUN_TIMEOUT_MS = 400_000L
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    fun oneSettingAtATime() {
        val log = System.getenv("FCL_SIM_LOG")
        val outDir = File(System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim")).let {
            if (it.extension.isNotEmpty()) it.parentFile else it
        }
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: error("The settings file is needed: it holds the values to move.")
        val worlds = (System.getenv("FCL_SIM_WORLDS") ?: "1.0").split(',').map { it.trim().toDouble() }

        val variations = LinkedHashMap<String, String>()
        variations["base"] = ""
        // Tuning values of the user, each 20 percent lower and higher
        val tuning = JSONObject(File(settings).readText()).getJSONObject("tuning")
        for (key in tuning.keys().asSequence().filter { it.startsWith("fcl_vnext_") }.toList()) {
            val v = tuning.getDouble(key)
            variations["${key.removePrefix("fcl_vnext_")}_x0.8"] = "$key=${v * 0.8}"
            variations["${key.removePrefix("fcl_vnext_")}_x1.2"] = "$key=${v * 1.2}"
        }
        // Settings that gave little or no change in the first week: moved far, to see if they do anything.
        // (Four settings that did nothing at all were removed from the code on 8/12/2026.)
        val inert = listOf("early_boost_min_confidence", "early_peak_bias_mmol", "early_boost_factor")
        for (name in inert) {
            val key = "fcl_vnext_$name"
            if (!tuning.has(key)) continue
            val v = tuning.getDouble(key)
            variations["${name}_x0.2"] = "$key=${v * 0.2}"
            variations["${name}_x3.0"] = "$key=${v * 3.0}"
        }
        // The three main sliders (the limits of the app are 80-125, 80-120 and 70-130)
        variations["sterkte_104"] = "fcl_vnext_sterkte=104"
        variations["sterkte_125"] = "fcl_vnext_sterkte=125"
        variations["timing_100"] = "fcl_vnext_timing=100"
        variations["timing_110"] = "fcl_vnext_timing=110"
        variations["volhoudendheid_113"] = "fcl_vnext_volhoudendheid=113"
        variations["volhoudendheid_130"] = "fcl_vnext_volhoudendheid=130"
        // The experiment cards that can be moved
        val cards = "store:fcl_experiment_strengths"
        variations["t1_boost_100"] = "$cards:t1_boost=100"
        variations["t1_boost_150"] = "$cards:t1_boost=150"
        variations["rebound_brake_0"] = "$cards:rebound_brake=0"
        variations["rebound_brake_40"] = "$cards:rebound_brake=40"
        variations["night_plateau_0"] = "$cards:night_plateau=0"
        variations["night_plateau_25"] = "$cards:night_plateau=25"
        variations["big_rise_relax_50"] = "$cards:big_rise_relax=50"
        variations["big_rise_relax_100"] = "$cards:big_rise_relax=100"

        // Every run loads its own copy of the algorithm classes. After about 25 runs the memory of the test is full and it
        // crawls. So a run does at most [maxRuns] new variations and skips the ones that are done. Start it again until
        // "all done" shows. The result of a run is its summary file, the table is made from those files.
        val maxRuns = System.getenv("FCL_SIM_MAX_RUNS")?.toIntOrNull() ?: 10
        var runs = 0
        fun summaryFile(world: Double, name: String) = File(outDir, "sens/${world}_$name.csv.summary.txt")

        loop@ for (world in worlds) {
            for ((name, overrides) in variations) {
                // A run that timed out is not done: the cause is a full memory, so it is tried again in a new session
                if (summaryFile(world, name).let { it.exists() && !it.readText().startsWith("KPI;TIMEOUT") }) continue
                if (runs >= maxRuns) break@loop
                val out = File(outDir, "sens/${world}_$name.csv").path
                // A run takes about 10 seconds. A run that takes 3 minutes is stuck, and that is a result too.
                val classLoader = javaClass.classLoader!!
                val worker = Thread { FclSimRunner.closedLoop(classLoader, log, settings, out, world, 1.0, true, overrides, freezeLearners = true) }
                worker.isDaemon = true
                var failure: Throwable? = null
                worker.setUncaughtExceptionHandler { _, e -> failure = e }
                worker.start()
                worker.join(RUN_TIMEOUT_MS)
                if (worker.isAlive) {
                    summaryFile(world, name).apply { parentFile?.mkdirs() }.writeText("KPI;TIMEOUT\n")
                    break@loop // the stuck thread may still touch the clock, so stop here and start the test again
                }
                failure?.let { summaryFile(world, name).apply { parentFile?.mkdirs() }.writeText("KPI;ERROR ${it.javaClass.simpleName}\n") }
                runs++
                System.gc()
            }
        }

        val table = StringBuilder("world;variation;totalU;meanBg;pctBelow3.9;pctInRange;pctAbove10;rescues;leadMean;leadMedian\n")
        var missing = 0
        for (world in worlds) {
            for (name in variations.keys) {
                val f = summaryFile(world, name)
                if (!f.exists() || f.readText().startsWith("KPI;TIMEOUT")) { missing++; continue }
                val kpi = f.readLines().firstOrNull { it.startsWith("KPI;") }
                table.append("$world;$name;").append(kpi?.removePrefix("KPI;") ?: "FAILED").append('\n')
            }
        }
        File(outDir, "sensitivity.csv").writeText(table.toString())
        File(outDir, "sensitivity.status.txt").writeText(if (missing == 0) "all done\n" else "$missing variations still to run, start again\n")
        println(table)
    }
}
