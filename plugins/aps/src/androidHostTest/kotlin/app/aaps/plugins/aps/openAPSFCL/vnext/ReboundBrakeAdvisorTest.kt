package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.ReboundBrakeAdvisor.Advice
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ReboundBrakeAdvisorTest {

    private val day = 24L * 60 * 60 * 1000
    private val hour = 60L * 60 * 1000
    private val now = 100 * day

    private val knob = AdvisorKnob(percent = 50, minPercent = 0, maxPercent = 100, stepPercent = 5)

    private fun episode(
        daysAgo: Double,
        lowest: Double = 3.6,
        secondLowest: Double = Double.NaN,
        minutesHigh: Double = 0.0,
        complete: Boolean = true
    ): LowEpisodes.Episode {
        val start = now - (daysAgo * day).toLong()
        return LowEpisodes.Episode(
            startMs = start, endMs = start + 10 * 60_000L, lowestBg = lowest, complete = complete,
            secondLow = !secondLowest.isNaN(), secondLowestBg = secondLowest, maxBg = 8.0, minutesHigh = minutesHigh
        )
    }

    /** Episodes since the change (5 days ago): [n], the first [seconds] with a second low of [secondLowest]. */
    private fun recent(n: Int, seconds: Int = 0, secondLowest: Double = 3.4, minutesHigh: Double = 0.0, lowest: Double = 3.6) =
        (0 until n).map { episode(0.5 + it * 0.4, lowest, if (it < seconds) secondLowest else Double.NaN, minutesHigh) }

    private fun reference(n: Int, seconds: Int = 0, minutesHigh: Double = 0.0) =
        (0 until n).map { episode(6.0 + it * 1.5, 3.6, if (it < seconds) 3.4 else Double.NaN, minutesHigh) }

    private fun advice(list: List<LowEpisodes.Episode>, k: AdvisorKnob = knob, changedAtMs: Long? = now - 5 * day) =
        ReboundBrakeAdvisor.evaluate(list, k, changedAtMs, now)

    @Test
    fun `slider off gives off`() {
        assertThat(advice(recent(6), AdvisorKnob(0, 0, 100, 5))).isEqualTo(Advice.Off)
    }

    @Test
    fun `too few episodes is not enough data`() {
        assertThat(advice(recent(2) + reference(10))).isInstanceOf(Advice.NotEnoughData::class.java)
    }

    @Test
    fun `one severe second low gives more brake at once`() {
        val list = listOf(episode(0.5, 3.6, secondLowest = 2.7))
        val a = advice(list)
        assertThat(a).isInstanceOf(Advice.MoreBrake::class.java)
        assertThat((a as Advice.MoreBrake).toPercent).isEqualTo(55)
        assertThat(a.signals.lowestSecondLowBg).isWithin(1e-9).of(2.7)
    }

    @Test
    fun `second low rate clearly above the reference gives more brake`() {
        val a = advice(recent(6, seconds = 3) + reference(10, seconds = 1))
        assertThat(a).isInstanceOf(Advice.MoreBrake::class.java)
    }

    @Test
    fun `second low rate like the reference gives keep`() {
        val a = advice(recent(6, seconds = 2) + reference(10, seconds = 3))
        assertThat(a).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `only one mild second low gives keep`() {
        val a = advice(recent(6, seconds = 1) + reference(10, seconds = 1))
        assertThat(a).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `more brake at the maximum says talk to the developer`() {
        val a = advice(recent(6, seconds = 3) + reference(10), AdvisorKnob(100, 0, 100, 5))
        assertThat(a).isInstanceOf(Advice.AtMaximum::class.java)
    }

    @Test
    fun `rate based advice waits for the days since the change`() {
        val a = advice(recent(6, seconds = 3) + reference(10), changedAtMs = now - 1 * day)
        assertThat(a).isNotInstanceOf(Advice.MoreBrake::class.java)
    }

    @Test
    fun `less brake needs many episodes, no second low, no recent low and clearly more minutes high`() {
        val a = advice(recent(9, minutesHigh = 80.0, lowest = 3.8) + reference(10, minutesHigh = 20.0))
        assertThat(a).isInstanceOf(Advice.LessBrake::class.java)
        assertThat((a as Advice.LessBrake).toPercent).isEqualTo(45)
    }

    @Test
    fun `less brake is not advised with one second low`() {
        val a = advice(recent(9, seconds = 1, minutesHigh = 80.0) + reference(10, minutesHigh = 20.0))
        assertThat(a).isNotInstanceOf(Advice.LessBrake::class.java)
    }

    @Test
    fun `less brake is not advised after a deep low in the last 48 hours`() {
        val deep = episode(0.2, lowest = 3.2, minutesHigh = 80.0)
        val a = advice(listOf(deep) + recent(9, minutesHigh = 80.0, lowest = 3.8).drop(1) + reference(10, minutesHigh = 20.0))
        assertThat(a).isNotInstanceOf(Advice.LessBrake::class.java)
    }

    @Test
    fun `less brake works without a reference`() {
        val a = advice(recent(4, minutesHigh = 90.0, lowest = 3.8))
        assertThat(a).isInstanceOf(Advice.LessBrake::class.java)
    }

    @Test
    fun `no second low and no overshoot is keep, the brake works`() {
        val a = advice(recent(8, minutesHigh = 10.0, lowest = 3.8) + reference(10, minutesHigh = 10.0))
        assertThat(a).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `less brake is not advised when fewer than half of the episodes overshoot`() {
        val list = recent(4, minutesHigh = 90.0, lowest = 3.8).take(1) + recent(4, minutesHigh = 10.0, lowest = 3.8).drop(1)
        assertThat(advice(list)).isNotInstanceOf(Advice.LessBrake::class.java)
    }

    @Test
    fun `less brake at the minimum is not advised`() {
        val list = recent(9, minutesHigh = 80.0, lowest = 3.8) + reference(10, minutesHigh = 20.0)
        val a = advice(list, AdvisorKnob(5, 5, 100, 5))
        assertThat(a).isNotInstanceOf(Advice.LessBrake::class.java)
    }

    @Test
    fun `episodes without outcome are not counted`() {
        val a = advice(listOf(episode(0.3, complete = false)) + recent(2))
        assertThat(a).isInstanceOf(Advice.NotEnoughData::class.java)
    }

    @Test
    fun `signals count recent and reference separately around the change`() {
        val s = ReboundBrakeAdvisor.signals(recent(4, seconds = 1) + reference(7, seconds = 2), now - 5 * day, now)
        assertThat(s.recent.episodes).isEqualTo(4)
        assertThat(s.recent.secondLows).isEqualTo(1)
        assertThat(s.reference.episodes).isEqualTo(7)
        assertThat(s.reference.secondLows).isEqualTo(2)
        assertThat(s.changeKnown).isTrue()
    }
}
