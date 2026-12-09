package app.aaps.plugins.aps.openAPSFCL.sim

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * Replays a logged FCL day through the real algorithm. Only runs when the environment variable
 * `FCL_SIM_LOG` points to a log CSV, so the normal CI run skips it. The log stays outside the repository.
 *
 * Optional variables: `FCL_SIM_OUT` (output file, default in the temp folder), `FCL_SIM_FIRST` (first row, default 0)
 * and `FCL_SIM_ROWS` (number of rows, default 2000).
 *
 * Run (Windows, PowerShell):
 *   $env:FCL_SIM_LOG = "D:\_AAPS-AS\zip files\FCLvNext_Log_607307_2026-12-08_0832.csv"
 *   ./gradlew.bat :plugins:aps:testAndroidHostTest --tests "*FclSimReplayTest*" --no-daemon > build.log 2>&1
 * The summary is written next to the output file as `<out>.summary.txt`.
 */
class FclSimReplayTest {

    @Test
    @EnabledIfEnvironmentVariable(named = "FCL_SIM_LOG", matches = ".+")
    fun replayLoggedDay() {
        val log = System.getenv("FCL_SIM_LOG")
        val out = System.getenv("FCL_SIM_OUT") ?: (System.getProperty("java.io.tmpdir") + "/fcl_sim_replay.csv")
        val first = System.getenv("FCL_SIM_FIRST")?.toIntOrNull() ?: 0
        val rows = System.getenv("FCL_SIM_ROWS")?.toIntOrNull() ?: 2000

        // A fresh copy of the algorithm classes, so no variable of an earlier run is left over.
        val loader = IsolatedLoader(javaClass.classLoader, "app.aaps.plugins.aps.")
        val driver = loader.loadClass("app.aaps.plugins.aps.openAPSFCL.sim.FclSimDriver")
        // The settings JSON of the same export, next to the CSV (name ends in _settings.json). Empty = defaults.
        val settings = System.getenv("FCL_SIM_SETTINGS")
            ?: log.removeSuffix(".csv").plus("_settings.json").takeIf { File(it).exists() }
            ?: ""
        val method = driver.getMethod(
            "replay", String::class.java, String::class.java, String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        )
        try {
            val summary = method.invoke(null, log, settings, out, first, rows) as String
            println(summary)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
