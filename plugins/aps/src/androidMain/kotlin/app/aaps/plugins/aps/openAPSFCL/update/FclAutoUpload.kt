package app.aaps.plugins.aps.openAPSFCL.update

import android.content.Context
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.plugins.aps.GeneratedFclSecrets
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclSettingsExport
import app.aaps.plugins.aps.openAPSFCL.vnext.database.FCLCycleLogRepository
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic upload of the log (CSV and settings file) to the shared Drive folder, the same way as the button "Upload CSV".
 * The switch is ON by default. When the build has no upload address, nothing is sent.
 *
 * It uses the same pattern as [FclUpdateScheduler]: [runIfDue] is called in every APS cycle, reads only SharedPreferences
 * when nothing is due, and does the work on its own thread. The dosing thread never waits for it, and an error never
 * reaches the loop. When is it due: see [FclAutoUploadSchedule].
 */
object FclAutoUpload {

    private const val PREFS_NAME = "fcl_auto_upload"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_TRY_MS = "last_try_ms"
    private const val KEY_LAST_OK_MS = "last_ok_ms"
    private const val KEY_LAST_FAILED = "last_failed"
    private const val KEY_LAST_TEXT = "last_text"

    private val running = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FclAutoUpload").apply { isDaemon = true }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Time of the last good upload (automatic or by the button), or null. */
    fun lastOkMs(context: Context): Long? = prefs(context).getLong(KEY_LAST_OK_MS, -1L).takeIf { it > 0 }

    fun lastFailed(context: Context): Boolean = prefs(context).getBoolean(KEY_LAST_FAILED, false)

    /** Short text about the last try, or null when there was none. */
    fun lastText(context: Context): String? = prefs(context).getString(KEY_LAST_TEXT, null)

    /** Call this after a good upload with the button, so the automatic upload does not send the same data again at once. */
    fun recordManualSuccess(context: Context, fileName: String) = record(context, true, fileName)

    /** Call this from every APS cycle. Returns at once. */
    fun runIfDue(context: Context, preferences: Preferences) {
        val p = prefs(context)
        val due = FclAutoUploadSchedule.isDue(
            enabled = p.getBoolean(KEY_ENABLED, true),
            nowMs = System.currentTimeMillis(),
            lastOkMs = p.getLong(KEY_LAST_OK_MS, -1L).takeIf { it > 0 },
            lastTryMs = p.getLong(KEY_LAST_TRY_MS, -1L).takeIf { it > 0 },
            lastFailed = p.getBoolean(KEY_LAST_FAILED, false)
        )
        if (!due) return
        if (!running.compareAndSet(false, true)) return

        executor.submit {
            try {
                runBlocking { upload(context, preferences) }
            } catch (e: Throwable) {
                record(context, false, "${e::class.simpleName}: ${e.message ?: ""}")
            } finally {
                running.set(false)
            }
        }
    }

    private suspend fun upload(context: Context, preferences: Preferences) {
        if (GeneratedFclSecrets.FCL_CSV_UPLOAD_URL.isBlank() || GeneratedFclSecrets.FCL_CSV_UPLOAD_SECRET.isBlank()) {
            record(context, false, "not set up")
            return
        }
        // Newest data first. If this fails, the file that is already on disk is sent.
        try {
            FCLCycleLogRepository(context, preferences).exportCsvLast7Days()
        } catch (e: Exception) {
            android.util.Log.w("FclAutoUpload", "CSV refresh failed, the existing file is sent", e)
        }
        val settingsJson = FclSettingsExport.buildAndSave(context, preferences)
        when (val result = FclCsvUploader.upload(context, settingsJson)) {
            is FclCsvUploader.Result.Success -> record(context, true, result.fileName)
            is FclCsvUploader.Result.NotConfigured -> record(context, false, "not set up")
            is FclCsvUploader.Result.CsvNotFound -> record(context, false, "no log file yet")
            is FclCsvUploader.Result.Error -> record(context, false, result.message)
        }
    }

    private fun record(context: Context, ok: Boolean, text: String) {
        val now = System.currentTimeMillis()
        val editor = prefs(context).edit()
            .putLong(KEY_LAST_TRY_MS, now)
            .putBoolean(KEY_LAST_FAILED, !ok)
            .putString(KEY_LAST_TEXT, text)
        if (ok) editor.putLong(KEY_LAST_OK_MS, now)
        editor.apply()
    }
}
