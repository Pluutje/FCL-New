package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class LowEpisodesTest {

    private val min = 60_000L

    /** One reading every 5 minutes. [bgAt] gives the BG for a minute. */
    private fun rows(totalMin: Int, bgAt: (Int) -> Double): List<LowBurden.Row> =
        (0..totalMin step 5).map { LowBurden.Row(it * min, bgAt(it), 1.0) }

    @Test
    fun `no low gives no episode`() {
        assertThat(LowEpisodes.find(rows(600) { 6.0 })).isEmpty()
    }

    @Test
    fun `one low with calm recovery is an episode without second low`() {
        val list = LowEpisodes.find(rows(600) { m -> if (m in 60..75) 3.6 else if (m < 60) 5.0 else 6.5 })
        assertThat(list).hasSize(1)
        val e = list[0]
        assertThat(e.complete).isTrue()
        assertThat(e.secondLow).isFalse()
        assertThat(e.lowestBg).isWithin(1e-9).of(3.6)
        assertThat(e.minutesHigh).isEqualTo(0.0)
    }

    @Test
    fun `a low that comes back after recovery is a second low`() {
        val list = LowEpisodes.find(rows(700) { m ->
            when (m) {
                in 60..75 -> 3.6
                in 76..120 -> 6.0
                in 150..165 -> 2.8
                else -> 5.5
            }
        })
        // The second low starts more than 60 minutes after the first one, so it is its own episode too.
        assertThat(list).hasSize(2)
        assertThat(list[0].secondLow).isTrue()
        assertThat(list[0].secondLowestBg).isWithin(1e-9).of(2.8)
    }

    @Test
    fun `low readings without recovery in between are not a second low`() {
        val list = LowEpisodes.find(rows(600) { m ->
            when (m) {
                in 60..75 -> 3.6
                in 76..100 -> 4.2
                in 101..115 -> 3.7
                else -> 5.5
            }
        })
        assertThat(list[0].secondLow).isFalse()
    }

    @Test
    fun `a new low within 60 minutes is the same episode`() {
        val list = LowEpisodes.find(rows(600) { m -> if (m in 60..65 || m in 90..95) 3.7 else 5.5 })
        assertThat(list).hasSize(1)
    }

    @Test
    fun `episode without 4 hours of data after it is not complete`() {
        val list = LowEpisodes.find(rows(200) { m -> if (m in 60..75) 3.6 else 6.0 })
        assertThat(list).hasSize(1)
        assertThat(list[0].complete).isFalse()
    }

    @Test
    fun `minutes above 10 and highest BG are measured after the low`() {
        val list = LowEpisodes.find(rows(600) { m ->
            when {
                m in 60..75 -> 3.6
                m in 100..160 -> 11.0
                m < 60 -> 5.0
                else -> 6.0
            }
        })
        val e = list[0]
        assertThat(e.maxBg).isWithin(1e-9).of(11.0)
        // Readings from 100 to 160 every 5 minutes: 13 readings of 5 minutes each.
        assertThat(e.minutesHigh).isWithin(1e-9).of(65.0)
    }
}
