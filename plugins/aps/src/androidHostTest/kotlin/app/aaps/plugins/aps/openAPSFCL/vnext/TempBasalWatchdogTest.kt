package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TempBasalWatchdogTest {

    @Test
    fun `no timer below the minimum rate or for bad input`() {
        assertThat(TempBasalWatchdog.waitMinutes(2.9)).isNull()
        assertThat(TempBasalWatchdog.waitMinutes(0.0)).isNull()
        assertThat(TempBasalWatchdog.waitMinutes(Double.NaN)).isNull()
        assertThat(TempBasalWatchdog.waitMillis(-1.0)).isNull()
    }

    @Test
    fun `high rate waits a short grace time`() {
        // 22.2 U/h: 0.25 U / 0.37 U per minute = 0.675 minute
        assertThat(TempBasalWatchdog.waitMinutes(22.2)!!).isWithin(1e-9).of(5.0 + 0.25 / (22.2 / 60.0))
    }

    @Test
    fun `very high rate waits the minimum grace time`() {
        // 50 U/h (U200 pump): 0.25 U / 0.83 U per minute = 0.3 minute, so the minimum of 0.5 minute counts
        assertThat(TempBasalWatchdog.waitMinutes(50.0)!!).isWithin(1e-9).of(5.5)
        assertThat(TempBasalWatchdog.waitMillis(50.0)).isEqualTo(330_000L)
    }

    @Test
    fun `lowest rate waits the longest grace time`() {
        // 3 U/h: 0.25 U / 0.05 U per minute = 5 minutes
        assertThat(TempBasalWatchdog.waitMinutes(3.0)!!).isWithin(1e-9).of(10.0)
    }

    @Test
    fun `extra insulin in the grace time is at most the maximum, or one minute of the rate`() {
        var rate = 3.0
        while (rate <= 30.0) {
            val grace = TempBasalWatchdog.graceMinutes(rate)
            val extra = rate / 60.0 * grace
            val limit = maxOf(TempBasalWatchdog.MAX_EXTRA_U, rate / 60.0 * TempBasalWatchdog.MIN_GRACE_MINUTES)
            assertThat(extra).isAtMost(limit + 1e-9)
            rate += 0.5
        }
    }

    @Test
    fun `wait time only goes down when the rate goes up, without steps`() {
        var previous = TempBasalWatchdog.waitMinutes(3.0)!!
        var rate = 3.05
        while (rate <= 30.0) {
            val w = TempBasalWatchdog.waitMinutes(rate)!!
            assertThat(w).isAtMost(previous + 1e-9)
            assertThat(previous - w).isLessThan(0.2)
            previous = w
            rate += 0.05
        }
    }

    @Test
    fun `nearest finds the event of the cycle and ignores far ones`() {
        val events = listOf(
            TempBasalWatchdog.Event(1_000_000L, 22.2, 6.0),
            TempBasalWatchdog.Event(2_000_000L, 5.0, 8.0)
        )
        assertThat(TempBasalWatchdog.nearest(events, 1_010_000L, TempBasalWatchdog.CSV_TOLERANCE_MS)).isEqualTo(events[0])
        assertThat(TempBasalWatchdog.nearest(events, 1_500_000L, TempBasalWatchdog.CSV_TOLERANCE_MS)).isNull()
    }
}
