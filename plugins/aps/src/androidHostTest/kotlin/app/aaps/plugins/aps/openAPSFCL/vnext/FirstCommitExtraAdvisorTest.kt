package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.FirstCommitExtraAdvisor.Advice

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FirstCommitExtraAdvisorTest {

    private val day = 24L * 60 * 60 * 1000
    private val hour = 60L * 60 * 1000
    private val now = 100 * day

    private class Item(val meal: StoredMeal, val result: LowBurden.Result)

    private fun item(daysAgo: Double, rise: Double, result: LowBurden.Result): Item {
        val start = now - (daysAgo * day).toLong()
        val meal = StoredMeal(
            peakMs = start + hour, startMs = start, bgStart = 6.0, bgPeak = 6.0 + rise, riseMin = 60, lagMin = 10,
            u30 = 1.0, u60 = 2.0, u120 = 3.0, u240 = 4.0, hangMin = 0, lowAfter = 5.0
        )
        return Item(meal, result)
    }

    private val calm = LowBurden.Result(burden = 0.0, lowestBg = 5.0)

    /** Meals with an extra dose, from 0.3 days ago on. The first one can have its own result. */
    private fun recent(n: Int, rise: Double = 5.0, burden: Double = 0.0, first: LowBurden.Result? = null) =
        (0 until n).map { item(0.3 + it * 0.4, rise, if (it == 0 && first != null) first else LowBurden.Result(burden, 5.0)) }

    /** Big meals from before the change (6 days ago and older), without an extra dose. */
    private fun reference(n: Int, rise: Double = 5.5, burden: Double = 0.0) =
        (0 until n).map { item(6.0 + it * 0.5, rise, LowBurden.Result(burden, 5.0)) }

    private fun advice(
        recent: List<Item>,
        reference: List<Item>,
        extra: AdvisorKnob = AdvisorKnob(20, 0, 50, 5),
        payback: AdvisorKnob = AdvisorKnob(50, 25, 75, 5),
        changedAtMs: Long? = now - 5 * day
    ): Advice {
        val all = recent + reference
        return FirstCommitExtraAdvisor.evaluate(
            meals = all.map { it.meal },
            events = recent.map { FirstCommitExtra.Event(it.meal.startMs + 10 * 60_000L, 0.6, 0.0) },
            outcomes = all.associate { it.meal.peakMs to it.result },
            extra = extra, payback = payback, changedAtMs = changedAtMs, nowMs = now
        )
    }

    @Test
    fun `extra dose off gives no advice`() {
        assertThat(advice(recent(8), reference(10), extra = AdvisorKnob(0, 0, 50, 5))).isEqualTo(Advice.Off)
    }

    @Test
    fun `fewer than 6 meals without a low is not enough data`() {
        val result = advice(recent(5), reference(10))
        assertThat(result).isInstanceOf(Advice.NotEnoughData::class.java)
        assertThat((result as Advice.NotEnoughData).signals.recent.meals).isEqualTo(5)
    }

    @Test
    fun `less than 3 days since the last change is not enough data`() {
        val result = advice(recent(6), reference(10), changedAtMs = now - 2 * day)
        assertThat(result).isInstanceOf(Advice.NotEnoughData::class.java)
    }

    @Test
    fun `a calm period with enough meals raises the extra dose by one step`() {
        val result = advice(recent(8), reference(10))
        assertThat(result).isInstanceOf(Advice.RaiseExtra::class.java)
        assertThat((result as Advice.RaiseExtra).toPercent).isEqualTo(25)
    }

    @Test
    fun `clearly more low area lowers fast with only 3 meals and the payback goes up first`() {
        val result = advice(recent(3, burden = 30.0), reference(10, burden = 2.0))
        assertThat(result).isInstanceOf(Advice.PaybackUp::class.java)
        assertThat((result as Advice.PaybackUp).toPercent).isEqualTo(55)
        assertThat(result.signals.severeLow).isFalse()
    }

    @Test
    fun `with the payback at its maximum the extra dose goes down`() {
        val result = advice(recent(4, burden = 30.0), reference(10, burden = 2.0), payback = AdvisorKnob(75, 25, 75, 5))
        assertThat(result).isInstanceOf(Advice.LowerExtra::class.java)
        assertThat((result as Advice.LowerExtra).toPercent).isEqualTo(15)
    }

    @Test
    fun `one deep low with insulin on board is enough`() {
        val deep = LowBurden.Result(burden = 8.0, lowestBg = 2.8)
        val result = advice(recent(2, first = deep), reference(10))
        assertThat(result).isInstanceOf(Advice.PaybackUp::class.java)
        assertThat((result as Advice.PaybackUp).signals.severeLow).isTrue()
    }

    @Test
    fun `a low without insulin on board is not counted`() {
        // No minute with insulin on board: no burden and no lowest BG
        val noInsulin = LowBurden.Result(burden = 0.0, lowestBg = Double.NaN)
        val result = advice(recent(8, first = noInsulin), reference(10))
        assertThat(result).isInstanceOf(Advice.RaiseExtra::class.java)
    }

    @Test
    fun `a small dip hardly counts`() {
        val result = advice(recent(8, burden = 3.0), reference(10, burden = 2.0))
        assertThat(result).isInstanceOf(Advice.RaiseExtra::class.java)
    }

    @Test
    fun `a low in the last 48 hours stops raising`() {
        val near = LowBurden.Result(burden = 1.0, lowestBg = 3.4)
        assertThat(advice(recent(8, first = near), reference(10))).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `at the maximum of the extra dose the advice is to talk to the developer`() {
        val result = advice(recent(8), reference(10), extra = AdvisorKnob(50, 0, 50, 5))
        assertThat(result).isInstanceOf(Advice.AtMaximum::class.java)
        assertThat((result as Advice.AtMaximum).maxPercent).isEqualTo(50)
    }

    @Test
    fun `the extra dose never goes under its minimum`() {
        val result = advice(
            recent(4, burden = 30.0), reference(10, burden = 2.0),
            extra = AdvisorKnob(5, 0, 50, 5), payback = AdvisorKnob(75, 25, 75, 5)
        )
        assertThat((result as Advice.LowerExtra).toPercent).isEqualTo(0)
    }

    @Test
    fun `when the rise is no longer lower than the reference more extra dose gives nothing`() {
        val result = advice(recent(12, rise = 5.4), reference(10, rise = 5.5))
        assertThat(result).isInstanceOf(Advice.NoMoreGain::class.java)
    }

    @Test
    fun `a clearly lower rise with 12 meals still raises`() {
        val result = advice(recent(12, rise = 4.8), reference(10, rise = 5.5))
        assertThat(result).isInstanceOf(Advice.RaiseExtra::class.java)
    }

    @Test
    fun `meals without an outcome are not used`() {
        val items = recent(8)
        val result = FirstCommitExtraAdvisor.evaluate(
            meals = items.map { it.meal },
            events = items.map { FirstCommitExtra.Event(it.meal.startMs + 10 * 60_000L, 0.6, 0.0) },
            outcomes = emptyMap(),
            extra = AdvisorKnob(20, 0, 50, 5), payback = AdvisorKnob(50, 25, 75, 5), changedAtMs = now - 5 * day, nowMs = now
        )
        assertThat((result as Advice.NotEnoughData).signals.recent.meals).isEqualTo(0)
    }

    @Test
    fun `meals before the last change are the reference and not the recent meals`() {
        val result = advice(recent(8), reference(10), changedAtMs = now - 1 * day)
        assertThat(result).isInstanceOf(Advice.NotEnoughData::class.java)
    }

    @Test
    fun `without a known change there is no stop message`() {
        // The same meals as the stop message test, but the change date is not known: both periods have the same setting
        val result = advice(recent(12, rise = 5.4), reference(10, rise = 5.5), changedAtMs = null)
        assertThat(result).isNotInstanceOf(Advice.NoMoreGain::class.java)
    }

    @Test
    fun `a change older than 10 days gives no stop message`() {
        val result = advice(recent(12, rise = 5.4), reference(10, rise = 5.5), changedAtMs = now - 15 * day)
        assertThat(result).isNotInstanceOf(Advice.NoMoreGain::class.java)
    }

    @Test
    fun `the signals tell the start of the recent period and the lowest BG`() {
        val low = LowBurden.Result(burden = 1.0, lowestBg = 3.4)
        val result = advice(recent(8, first = low), reference(10)) as Advice.Keep
        assertThat(result.signals.changeKnown).isTrue()
        assertThat(result.signals.sinceMs).isEqualTo(now - 5 * day)
        assertThat(result.signals.lowestRecentBg).isWithin(1e-9).of(3.4)
        // The counts for the person who reads the card: one meal with a low out of 8, none before
        assertThat(result.signals.recent.lowMeals).isEqualTo(1)
        assertThat(result.signals.recent.lowestBg).isWithin(1e-9).of(3.4)
        assertThat(result.signals.reference.lowMeals).isEqualTo(0)
    }

    @Test
    fun `the low area counts depth and time`() {
        // 3.8 for 30 minutes (about 3) against 3.0 for 30 minutes (about 27), one row per 5 minutes
        fun rows(bg: Double) = (0 until 7).map { LowBurden.Row(60 * 60_000L + it * 5 * 60_000L, bg, 1.0) }
        val small = LowBurden.measure(rows(3.8), 0L).burden
        val deep = LowBurden.measure(rows(3.0), 0L).burden
        assertThat(small).isWithin(0.1).of(4.0)
        assertThat(deep).isGreaterThan(small * 7)
    }

    @Test
    fun `minutes with no insulin on board do not count`() {
        val rows = (0 until 7).map { LowBurden.Row(60 * 60_000L + it * 5 * 60_000L, 3.0, -0.2) }
        val result = LowBurden.measure(rows, 0L)
        assertThat(result.burden).isEqualTo(0.0)
        assertThat(result.lowestBg.isNaN()).isTrue()
    }
}
