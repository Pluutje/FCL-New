package app.aaps.plugins.aps.openAPSFCL.sim

import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * Safety net for changes in the algorithm that must not change what it does (cleaning up, merging code, splitting
 * `getAdvice` in smaller functions).
 *
 * The algorithm runs over all cycles of a real log. The inputs of every cycle come from the log, so the only thing that can
 * make the output different is the code. Per cycle the dose and the status text are kept.
 *
 *  - RECORD (`FCL_SIM_GOLDEN_RECORD=1`): runs twice and checks that both runs are exactly the same (the algorithm must be
 *    deterministic, or a comparison means nothing). Then writes the golden file.
 *  - COMPARE (default): runs once and compares with the golden file. Any difference in dose fails the test and the first
 *    differences are shown. A difference in only the status text also fails, unless `FCL_SIM_GOLDEN_IGNORE_STATUS=1`.
 *
 * Variables: `FCL_SIM_LOG` (log CSV, the test is skipped without it), `FCL_SIM_SETTINGS` (settings JSON, default next to the log),
 * `FCL_SIM_GOLDEN` (path of the golden file, required), `FCL_SIM_OUT` (folder for the working files, default the temp folder).
 *
 * Use it like this: record on the code before the change, make the change, compare. A change that is meant to change the
 * dosing (a new card, a gradual veto) must show differences here. Look at them, then record again.
 */
class FclSimGoldenTest {

    private val maxShown = 8

    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_GOLDEN", matches = ".+")
    fun goldenRun() {
        val log = System.getenv("FCL_SIM_LOG")
        val goldenFile = File(System.getenv("FCL_SIM_GOLDEN"))
        val workDir = File(System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim")).let {
            if (it.extension.isNotEmpty()) it.parentFile else it
        }
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: ""
        val record = System.getenv("FCL_SIM_GOLDEN_RECORD") == "1"
        val ignoreStatus = System.getenv("FCL_SIM_GOLDEN_IGNORE_STATUS") == "1"

        if (record) {
            val first = replay(log, settings, File(workDir, "golden_run_1.csv"))
            val second = replay(log, settings, File(workDir, "golden_run_2.csv"))
            val diffs = compare(first, second, ignoreStatus = false)
            assertWithMessage(
                "The algorithm is not deterministic: two runs on the same log differ in ${diffs.count} cycles. " +
                    "A golden file would be useless until this is understood. First differences:\n" + diffs.shown
            ).that(diffs.count).isEqualTo(0)
            goldenFile.apply { parentFile?.mkdirs() }.writeText(first.joinToString("\n", postfix = "\n"))
            println("GOLDEN RECORDED: ${first.size} cycles in ${goldenFile.path}. Two runs were identical.")
            return
        }

        assertWithMessage("No golden file at ${goldenFile.path}. Record one first with FCL_SIM_GOLDEN_RECORD=1.")
            .that(goldenFile.exists()).isTrue()
        val expected = goldenFile.readLines().filter { it.isNotBlank() }
        val actual = replay(log, settings, File(workDir, "golden_compare.csv"))
        val diffs = compare(expected, actual, ignoreStatus)
        println("GOLDEN COMPARED: ${expected.size} cycles, ${diffs.count} differ (dose in ${diffs.doseCount}, only text in ${diffs.count - diffs.doseCount}).")
        assertWithMessage(
            "The output differs from the golden file in ${diffs.count} of ${expected.size} cycles " +
                "(dose differs in ${diffs.doseCount}). First differences:\n" + diffs.shown
        ).that(diffs.count).isEqualTo(0)
    }

    private class Diffs(val count: Int, val doseCount: Int, val shown: String)

    /** Both lists hold lines `ts;dose;status`. */
    private fun compare(expected: List<String>, actual: List<String>, ignoreStatus: Boolean): Diffs {
        var count = 0
        var doseCount = 0
        val shown = StringBuilder()
        if (expected.size != actual.size) {
            count++
            shown.append("number of cycles differs: expected ${expected.size}, got ${actual.size}\n")
        }
        for (i in 0 until minOf(expected.size, actual.size)) {
            if (expected[i] == actual[i]) continue
            val e = expected[i].split(';', limit = 3)
            val a = actual[i].split(';', limit = 3)
            val doseDiffers = e.getOrNull(0) != a.getOrNull(0) || e.getOrNull(1) != a.getOrNull(1)
            val statusDiffers = e.getOrNull(2) != a.getOrNull(2)
            if (!doseDiffers && (!statusDiffers || ignoreStatus)) continue
            count++
            if (doseDiffers) doseCount++
            if (count <= maxShown) {
                shown.append("cycle ${e.getOrNull(0)}\n  expected: dose ${e.getOrNull(1)} | ${e.getOrNull(2)?.take(300)}\n")
                shown.append("  got     : dose ${a.getOrNull(1)} | ${a.getOrNull(2)?.take(300)}\n")
            }
        }
        return Diffs(count, doseCount, shown.toString())
    }

    /** Runs the replay with a fresh copy of the algorithm classes and returns the lines `ts;dose;status`. */
    private fun replay(log: String, settings: String, out: File): List<String> {
        val loader = IsolatedLoader(javaClass.classLoader, "app.aaps.plugins.aps.")
        val driver = loader.loadClass("app.aaps.plugins.aps.openAPSFCL.sim.FclSimDriver")
        val method = driver.getMethod(
            "replay", String::class.java, String::class.java, String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        )
        try {
            method.invoke(null, log, settings, out.path, 0, 1_000_000)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        // replay writes: ts_utc;bg;iob;logged_commanded;logged_final;sim_dose;sim_status
        return out.readLines().drop(1).filter { it.isNotBlank() }.map { line ->
            val p = line.split(';', limit = 7)
            "${p[0]};${p.getOrElse(5) { "" }};${p.getOrElse(6) { "" }}"
        }
    }
}
