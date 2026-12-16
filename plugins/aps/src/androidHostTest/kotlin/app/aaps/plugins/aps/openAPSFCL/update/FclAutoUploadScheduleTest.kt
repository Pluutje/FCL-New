package app.aaps.plugins.aps.openAPSFCL.update

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FclAutoUploadScheduleTest {

    private val now = 1_000_000_000_000L
    private val hour = 3_600_000L
    private val day = 24 * hour

    @Test
    fun `switch off is never due`() {
        assertThat(FclAutoUploadSchedule.isDue(false, now, null, null, false)).isFalse()
        assertThat(FclAutoUploadSchedule.isDue(false, now, now - 10 * day, now - 10 * day, false)).isFalse()
    }

    @Test
    fun `first time is due at once`() {
        assertThat(FclAutoUploadSchedule.isDue(true, now, null, null, false)).isTrue()
    }

    @Test
    fun `after a good upload it waits 4 days`() {
        assertThat(FclAutoUploadSchedule.isDue(true, now, now - 3 * day, now - 3 * day, false)).isFalse()
        assertThat(FclAutoUploadSchedule.isDue(true, now, now - 4 * day, now - 4 * day, false)).isTrue()
        assertThat(FclAutoUploadSchedule.isDue(true, now, now - 5 * day, now - 5 * day, false)).isTrue()
    }

    @Test
    fun `after a failed try it waits 6 hours, not 4 days`() {
        val lastOk = now - 10 * day
        assertThat(FclAutoUploadSchedule.isDue(true, now, lastOk, now - 5 * hour, true)).isFalse()
        assertThat(FclAutoUploadSchedule.isDue(true, now, lastOk, now - 6 * hour, true)).isTrue()
    }

    @Test
    fun `a first try that failed is tried again after 6 hours`() {
        assertThat(FclAutoUploadSchedule.isDue(true, now, null, now - hour, true)).isFalse()
        assertThat(FclAutoUploadSchedule.isDue(true, now, null, now - 7 * hour, true)).isTrue()
    }
}
