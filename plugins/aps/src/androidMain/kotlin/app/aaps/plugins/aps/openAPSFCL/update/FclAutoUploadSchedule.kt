package app.aaps.plugins.aps.openAPSFCL.update

import java.util.concurrent.TimeUnit

/**
 * When the automatic upload of the log must run. Pure logic, no Android types, so it is easy to test.
 *
 * - After a good upload: wait [INTERVAL_MS] (4 days). The uploaded file holds the last 7 days, so there is overlap and a
 *   missed upload leaves no gap.
 * - After a failed upload (or when the upload is not set up): try again after [RETRY_MS] (6 hours).
 */
object FclAutoUploadSchedule {

    val INTERVAL_MS: Long = TimeUnit.DAYS.toMillis(4)
    val RETRY_MS: Long = TimeUnit.HOURS.toMillis(6)

    fun isDue(enabled: Boolean, nowMs: Long, lastOkMs: Long?, lastTryMs: Long?, lastFailed: Boolean): Boolean {
        if (!enabled) return false
        if (lastFailed && lastTryMs != null) return nowMs - lastTryMs >= RETRY_MS
        if (lastOkMs == null) return true
        return nowMs - lastOkMs >= INTERVAL_MS
    }
}
