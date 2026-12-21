package app.aaps.plugins.aps.openAPSFCL.sim

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/**
 * Closed loop runs on a real logged day. Only runs when `FCL_SIM_LOG` is set, like [FclSimReplayTest].
 *
 * It runs a few scenarios, each with a fresh copy of the algorithm, and writes `loop_<name>.csv` and
 * `loop_<name>.csv.summary.txt` in the folder of `FCL_SIM_OUT` (default: temp folder).
 *
 *  - check_*: doses of the real day go into the body model. The BG must come out as the real BG, in every world.
 *  - isfNNN : the algorithm doses. NNN is the strength of the body: 100 = the ISF of the log, 070 = insulin works
 *    30 percent weaker, 130 = 30 percent stronger. The data cannot tell which is true, so we test all of them.
 *    Each world explains the real day exactly, with the real doses.
 */
class FclSimLoopTest {

    /** `FCL_SIM_OVERRIDE` = one change, for example `store:fcl_experiment_strengths:day_plateau=50`. */
    private val overrides: String = System.getenv("FCL_SIM_OVERRIDE") ?: ""

    /** `FCL_SIM_SCENARIOS` = the names to run, separated by commas. Empty = all of them. */
    private val wanted: Set<String> = System.getenv("FCL_SIM_SCENARIOS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    fun closedLoopScenarios() {
        val log = System.getenv("FCL_SIM_LOG")
        val outDir = File(System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim")).let {
            if (it.extension.isNotEmpty()) it.parentFile else it
        }
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: ""

        // name, isfScale, mealScale, useAlgorithm
        val scenarios = listOf(
            Scenario("check_070", 0.7, 1.0, false),
            Scenario("check_130", 1.3, 1.0, false),
            Scenario("isf070", 0.7, 1.0, true),
            Scenario("isf085", 0.85, 1.0, true),
            Scenario("isf100", 1.0, 1.0, true),
            Scenario("isf115", 1.15, 1.0, true),
            Scenario("isf130", 1.3, 1.0, true)
        )
        val all = StringBuilder()
        if (overrides.isNotBlank()) all.append("overrides: $overrides\n")
        for (s in scenarios.filter { wanted.isEmpty() || it.name in wanted }) {
            val out = File(outDir, "loop_${s.name}.csv").path
            all.append("=== ${s.name} ===\n").append(run(log, settings, out, s)).append('\n')
        }
        File(outDir, "loop_all.summary.txt").writeText(all.toString())
        println(all)
    }

    private class Scenario(val name: String, val isfScale: Double, val mealScale: Double, val useAlgorithm: Boolean)

    private fun run(log: String, settings: String, out: String, s: Scenario): String =
        FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, out, s.isfScale, s.mealScale, s.useAlgorithm, overrides)
}
