package app.aaps.plugins.aps.openAPSFCL.sim

import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/**
 * Safety rules for the dose of every cycle, checked on all cycles of a real logged period, in three bodies (insulin works
 * 30 percent weaker, as logged, 30 percent stronger). The algorithm doses in a closed loop, so a dose that is too big has
 * its effect on the BG, like in real life.
 *
 * The rules:
 *  1. The dose is never negative and never not-a-number.
 *  2. The dose of one cycle is never above [MAX_CYCLE_DOSE_U]. That is far more than the pump gives as temp basal in 5
 *     minutes (4.2 U at 50 U/h) plus a normal SMB. It is a sanity limit and can be set with `FCL_SIM_MAX_CYCLE_DOSE`.
 *  3. When the BG is below [LOW_BG] there is no dose above [DOSE_AT_LOW_BG_U] (the smallest SMB step).
 *
 * Only runs when `FCL_SIM_LOG` is set, like the other tests in this package. The results are written in the folder of
 * `FCL_SIM_OUT` as `safety_<name>.csv`.
 */
class FclSimSafetyTest {

    private companion object {

        const val LOW_BG = 3.5
        const val DOSE_AT_LOW_BG_U = 0.05
        const val DEFAULT_MAX_CYCLE_DOSE_U = 10.0
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    fun everyCycleIsSafe() {
        val log = System.getenv("FCL_SIM_LOG")
        val outDir = File(System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim")).let {
            if (it.extension.isNotEmpty()) it.parentFile else it
        }
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: ""
        val maxCycleDose = System.getenv("FCL_SIM_MAX_CYCLE_DOSE")?.toDoubleOrNull() ?: DEFAULT_MAX_CYCLE_DOSE_U

        val problems = mutableListOf<String>()
        for ((name, isfScale) in listOf("070" to 0.7, "100" to 1.0, "130" to 1.3)) {
            val out = File(outDir, "safety_$name.csv")
            FclSimRunner.closedLoop(javaClass.classLoader!!, log, settings, out.path, isfScale, 1.0, true)
            var cycles = 0
            var biggest = 0.0
            out.readLines().drop(1).filter { it.isNotBlank() }.forEach { line ->
                val p = line.split(';')
                val ts = p[0]
                val bgSim = p[2].toDouble()
                val dose = p[4].toDouble()
                cycles++
                if (dose > biggest) biggest = dose
                if (dose.isNaN() || dose < 0.0) problems += "[$name] $ts dose $dose is negative or not a number"
                if (dose > maxCycleDose) problems += "[$name] $ts dose $dose U is above $maxCycleDose U"
                if (bgSim < LOW_BG && dose > DOSE_AT_LOW_BG_U) problems += "[$name] $ts dose $dose U at BG $bgSim"
            }
            println("safety world $name: $cycles cycles, biggest dose $biggest U")
            assertWithMessage("no cycles were checked in world $name").that(cycles).isGreaterThan(0)
        }
        assertWithMessage("Cycles that break a safety rule (${problems.size}):\n" + problems.take(30).joinToString("\n"))
            .that(problems).isEmpty()
    }
}
