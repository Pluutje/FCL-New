package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.OverrideAdvisor.Advice
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class OverrideAdvisorTest {

    private val min = 60_000L
    private val hour = 60 * min
    private val day = 24 * hour
    private val now = 100 * day

    /**
     * Rows every 5 minutes for 7 hours from [startMs]. The override is on for the first 4 hours with [extra] U in
     * three portions at 10 minutes after the start. BG rises to [peak] after 60 minutes, then falls to [nadir] at 4 hours.
     */
    private fun session(
        startMs: Long, extra: Double = 6.5, mul: Double = 1.5, peak: Double = 13.0, nadir: Double = 4.0,
        preset: String? = "Moeilijke maaltijd ", deliveredPerCycle: Double = 0.2
    ): List<OverrideAdvisor.Row> =
        (0..84).map { n ->
            val m = n * 5
            val bg = when {
                m <= 60 -> 7.0 + (peak - 7.0) * m / 60.0
                m <= 240 -> peak - (peak - nadir) * (m - 60) / 180.0
                else -> nadir + (m - 240) * 0.01
            }
            val active = m <= 240
            val portion = when (m) { 10 -> extra * 0.5; 15 -> extra * 0.3; 20 -> extra * 0.2; else -> 0.0 }
            val released = when { m < 10 -> 0.0; m < 15 -> extra * 0.5; m < 20 -> extra * 0.8; else -> extra }
            OverrideAdvisor.Row(
                timestampMs = startMs + m * min, bg = bg, iob = 1.0, deliveredU = if (m in 10..60) deliveredPerCycle + portion else 0.0,
                active = active, preset = if (active) preset else null, effectiveMul = if (active) mul else 1.0,
                pendingExtraU = if (active) extra - released else 0.0, portionU = portion
            )
        }

    private fun sessions(vararg daysAgo: Double, extra: Double = 6.5, mul: Double = 1.5, peak: Double = 13.0, nadir: Double = 4.0) =
        daysAgo.flatMap { d -> session(now - (d * day).toLong(), extra, mul, peak, nadir) }.sortedBy { it.timestampMs }

    private fun advice(rows: List<OverrideAdvisor.Row>, codeChangeMs: Long = 0L) =
        OverrideAdvisor.evaluate(OverrideAdvisor.findSessions(rows), now, codeChangeMs)

    @Test
    fun `uses from before the code change are only reference`() {
        // Four low uses, all older than the code change: no recent use, so no advice from them.
        val rows = sessions(30.0, 25.0, 20.0, 15.0, nadir = 2.5)
        assertThat(advice(rows, codeChangeMs = now - 10 * day)).isInstanceOf(Advice.NotEnoughData::class.java)
        assertThat(advice(rows, codeChangeMs = 0L)).isInstanceOf(Advice.LowerExtra::class.java)
    }

    @Test
    fun `no use of a preset gives no sessions`() {
        val rows = (0..100).map { OverrideAdvisor.Row(now - it * 5 * min, 6.0, 1.0, 0.0, false, null, 1.0, 0.0, 0.0) }.reversed()
        assertThat(advice(rows)).isEqualTo(Advice.NoSessions)
    }

    @Test
    fun `a session measures peak, lowest BG after the peak and the insulin`() {
        val s = OverrideAdvisor.findSessions(session(now - 20 * day, peak = 13.0, nadir = 3.2))
        assertThat(s).hasSize(1)
        assertThat(s[0].complete).isTrue()
        assertThat(s[0].extraU).isWithin(1e-9).of(6.5)
        assertThat(s[0].mul).isWithin(1e-9).of(1.5)
        assertThat(s[0].peakBg).isWithin(1e-9).of(13.0)
        assertThat(s[0].lowestBg).isWithin(1e-9).of(3.2)
        // 6.5 U of extra plus 11 cycles of 0.2 U (10 to 60 minutes).
        assertThat(s[0].deliveredU).isWithin(1e-6).of(6.5 + 11 * 0.2)
    }

    /** The session rows with [remainingMin] counting down from 240, and cycles from minute 100 to 115 wrongly logged as off. */
    private fun sessionWithLongGap(withRemaining: Boolean): List<OverrideAdvisor.Row> {
        val start = now - 20 * day
        return session(start).map {
            val m = ((it.timestampMs - start) / min).toInt()
            val r = it.copy(remainingMin = if (withRemaining && it.active) 240 - m else -1)
            if (m in 100..115) r.copy(active = false) else r
        }
    }

    @Test
    fun `a gap of 20 minutes is one session when the time left counts down`() {
        val s = OverrideAdvisor.findSessions(sessionWithLongGap(withRemaining = true))
        assertThat(s).hasSize(1)
        assertThat(s[0].extraU).isWithin(1e-9).of(6.5)
    }

    @Test
    fun `a gap of 20 minutes without the time left is two sessions`() {
        assertThat(OverrideAdvisor.findSessions(sessionWithLongGap(withRemaining = false)).size).isEqualTo(2)
    }

    @Test
    fun `a short gap in the override is still one session`() {
        val rows = session(now - 20 * day).map {
            if (it.timestampMs == now - 20 * day + 100 * min || it.timestampMs == now - 20 * day + 105 * min) it.copy(active = false) else it
        }
        assertThat(OverrideAdvisor.findSessions(rows)).hasSize(1)
    }

    @Test
    fun `a session without data for 5 hours is not complete`() {
        val rows = session(now - 2 * hour)
            .filter { it.timestampMs <= now }
        val s = OverrideAdvisor.findSessions(rows)
        assertThat(s).hasSize(1)
        assertThat(s[0].complete).isFalse()
    }

    @Test
    fun `too few sessions is not enough data`() {
        assertThat(advice(sessions(10.0, 5.0, nadir = 4.0))).isInstanceOf(Advice.NotEnoughData::class.java)
    }

    @Test
    fun `one session under 3 gives lower extra at once`() {
        val a = advice(sessions(5.0, nadir = 2.8))
        assertThat(a).isInstanceOf(Advice.LowerExtra::class.java)
        assertThat((a as Advice.LowerExtra).toExtraU).isWithin(1e-9).of(5.5)
        assertThat(a.signals.severeLow).isTrue()
    }

    @Test
    fun `half of the sessions under 3,5 gives lower extra`() {
        val rows = (session(now - 15 * day, nadir = 3.2) + session(now - 10 * day, nadir = 3.3) + session(now - 5 * day, nadir = 4.8))
            .sortedBy { it.timestampMs }
        val a = advice(rows)
        assertThat(a).isInstanceOf(Advice.LowerExtra::class.java)
        assertThat((a as Advice.LowerExtra).signals.recent.lows).isEqualTo(2)
    }

    @Test
    fun `one low in three sessions is keep`() {
        val rows = (session(now - 15 * day, nadir = 3.2) + session(now - 10 * day, nadir = 4.2) + session(now - 5 * day, nadir = 4.8))
            .sortedBy { it.timestampMs }
        assertThat(advice(rows)).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `no extra insulin to lower gives lower strength`() {
        val a = advice(sessions(15.0, 10.0, 5.0, extra = 0.0, mul = 1.5, nadir = 3.2))
        assertThat(a).isInstanceOf(Advice.LowerStrength::class.java)
        assertThat((a as Advice.LowerStrength).toMul).isWithin(1e-9).of(1.25)
    }

    @Test
    fun `high peaks and no low gives raise extra, but only after 4 sessions`() {
        val three = advice(sessions(15.0, 10.0, 5.0, peak = 13.0, nadir = 5.0))
        assertThat(three).isInstanceOf(Advice.Keep::class.java)
        val four = advice(sessions(20.0, 15.0, 10.0, 5.0, peak = 13.0, nadir = 5.0))
        assertThat(four).isInstanceOf(Advice.RaiseExtra::class.java)
        assertThat((four as Advice.RaiseExtra).toExtraU).isWithin(1e-9).of(7.0)
    }

    @Test
    fun `raise is not advised when one session ended under 4,5`() {
        val rows = (sessions(20.0, 15.0, 10.0, peak = 13.0, nadir = 5.0) + session(now - 5 * day, peak = 13.0, nadir = 4.2))
            .sortedBy { it.timestampMs }
        assertThat(advice(rows)).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `a change of the settings starts a new period`() {
        // Three old sessions with 6.5 U ended low. The preset was changed to 5.0 U and was used twice, both fine.
        val old = sessions(30.0, 25.0, 20.0, extra = 6.5, nadir = 3.2)
        val new = sessions(10.0, 5.0, extra = 5.0, nadir = 4.6)
        val a = advice((old + new).sortedBy { it.timestampMs })
        assertThat(a).isInstanceOf(Advice.NotEnoughData::class.java)
        val s = (a as Advice.NotEnoughData).signals
        assertThat(s.recent.sessions).isEqualTo(2)
        assertThat(s.reference.sessions).isEqualTo(3)
        assertThat(s.extraU).isWithin(1e-9).of(5.0)
    }

    @Test
    fun `the tuning table for the real week gives lower extra`() {
        // The four sessions of the week of 11 to 16 December 2026: nadirs 3.04, 3.96, 3.20 and 3.15.
        val rows = (
            session(now - 12 * day, nadir = 3.04) + session(now - 9 * day, nadir = 3.96) +
                session(now - 5 * day, nadir = 3.20) + session(now - 1 * day, nadir = 3.15)
            ).sortedBy { it.timestampMs }
        val a = advice(rows)
        assertThat(a).isInstanceOf(Advice.LowerExtra::class.java)
        assertThat((a as Advice.LowerExtra).signals.recent.lows).isEqualTo(3)
    }
}
