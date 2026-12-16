package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.T1BoostAdvisor.Advice
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class T1BoostAdvisorTest {

    private val day = 24L * 60 * 60 * 1000
    private val hour = 60L * 60 * 1000
    private val now = 100 * day

    private class Item(val meal: StoredMeal, val result: LowBurden.Result, val boostU: Double)

    private fun item(daysAgo: Double, rise: Double, result: LowBurden.Result, boostU: Double = 0.5): Item {
        val start = now - (daysAgo * day).toLong()
        val meal = StoredMeal(
            peakMs = start + hour, startMs = start, bgStart = 6.0, bgPeak = 6.0 + rise, riseMin = 60, lagMin = 10,
            u30 = 1.0, u60 = 2.0, u120 = 3.0, u240 = 4.0, hangMin = 0, lowAfter = 5.0
        )
        return Item(meal, result, boostU)
    }

    private val calm = LowBurden.Result(burden = 0.0, lowestBg = 5.0)

    private fun recent(n: Int, rise: Double = 5.0, burden: Double = 0.0, first: LowBurden.Result? = null) =
        (0 until n).map { item(0.3 + it * 0.4, rise, if (it == 0 && first != null) first else LowBurden.Result(burden, 5.0)) }

    /** Meals from before the change (6 days ago and older). */
    private fun reference(n: Int, rise: Double = 5.5, burden: Double = 0.0, boostU: Double = 0.5) =
        (0 until n).map { item(6.0 + it * 0.5, rise, LowBurden.Result(burden, 5.0), boostU) }

    private fun advice(
        recent: List<Item>,
        reference: List<Item>,
        boost: AdvisorKnob = AdvisorKnob(50, 0, 150, 5),
        changedAtMs: Long? = now - 5 * day
    ): Advice {
        val all = recent + reference
        return T1BoostAdvisor.evaluate(
            meals = all.map { it.meal },
            events = all.map { EarlyExperimentLog.Event(it.meal.startMs + 20 * 60_000L, it.boostU, 0) },
            outcomes = all.associate { it.meal.peakMs to it.result },
            boost = boost, changedAtMs = changedAtMs, nowMs = now
        )
    }

    @Test
    fun `slider off gives no advice`() {
        assertThat(advice(recent(8), reference(10), boost = AdvisorKnob(0, 0, 150, 5))).isEqualTo(Advice.Off)
    }

    @Test
    fun `fewer than 6 boost meals is not enough data`() {
        val result = advice(recent(5), reference(10))
        assertThat(result).isInstanceOf(Advice.NotEnoughData::class.java)
        assertThat((result as Advice.NotEnoughData).signals.recent.meals).isEqualTo(5)
    }

    @Test
    fun `a calm period with enough meals raises by one step`() {
        val result = advice(recent(8), reference(10))
        assertThat(result).isInstanceOf(Advice.Raise::class.java)
        assertThat((result as Advice.Raise).toPercent).isEqualTo(55)
    }

    @Test
    fun `clearly more low area lowers fast with only 3 meals`() {
        val result = advice(recent(3, burden = 30.0), reference(10, burden = 2.0))
        assertThat(result).isInstanceOf(Advice.Lower::class.java)
        assertThat((result as Advice.Lower).toPercent).isEqualTo(45)
        assertThat(result.signals.severeLow).isFalse()
    }

    @Test
    fun `one deep low with insulin on board is enough`() {
        val deep = LowBurden.Result(burden = 8.0, lowestBg = 2.8)
        val result = advice(recent(2, first = deep), reference(10))
        assertThat(result).isInstanceOf(Advice.Lower::class.java)
        assertThat((result as Advice.Lower).signals.severeLow).isTrue()
    }

    @Test
    fun `lowering never goes under the minimum`() {
        val result = advice(recent(4, burden = 30.0), reference(10, burden = 2.0), boost = AdvisorKnob(5, 0, 150, 5))
        assertThat((result as Advice.Lower).toPercent).isEqualTo(0)
    }

    @Test
    fun `a low in the last 48 hours stops raising`() {
        val near = LowBurden.Result(burden = 1.0, lowestBg = 3.4)
        assertThat(advice(recent(8, first = near), reference(10))).isInstanceOf(Advice.Keep::class.java)
    }

    @Test
    fun `at the maximum the advice is to talk to the developer`() {
        val result = advice(recent(8), reference(10), boost = AdvisorKnob(150, 0, 150, 5))
        assertThat(result).isInstanceOf(Advice.AtMaximum::class.java)
        assertThat((result as Advice.AtMaximum).maxPercent).isEqualTo(150)
    }

    @Test
    fun `when the rise is no longer lower than the reference more gives nothing`() {
        val result = advice(recent(12, rise = 5.4), reference(10, rise = 5.5))
        assertThat(result).isInstanceOf(Advice.NoMoreGain::class.java)
    }

    @Test
    fun `without a known change there is no stop message`() {
        val result = advice(recent(12, rise = 5.4), reference(10, rise = 5.5), changedAtMs = null)
        assertThat(result).isNotInstanceOf(Advice.NoMoreGain::class.java)
    }

    @Test
    fun `meals without extra insulin from the experiment are not recent meals`() {
        val none = (0 until 8).map { item(0.3 + it * 0.4, 5.0, calm, boostU = 0.0) }
        val result = advice(none, reference(10))
        assertThat((result as Advice.NotEnoughData).signals.recent.meals).isEqualTo(0)
    }

    @Test
    fun `a tiny boost does not make a boost meal`() {
        val tiny = (0 until 8).map { item(0.3 + it * 0.4, 5.0, calm, boostU = 0.02) }
        val result = advice(tiny, reference(10))
        assertThat((result as Advice.NotEnoughData).signals.recent.meals).isEqualTo(0)
    }

    @Test
    fun `the boost of a meal is the sum from just before the start to the peak`() {
        val m = item(1.0, 5.0, calm).meal
        val events = listOf(
            EarlyExperimentLog.Event(m.startMs - 5 * 60_000L, 0.1, 0),
            EarlyExperimentLog.Event(m.startMs + 10 * 60_000L, 0.2, 0),
            EarlyExperimentLog.Event(m.peakMs + 60_000L, 0.4, 0)
        )
        assertThat(T1BoostAdvisor.boostU(events, m)).isWithin(1e-9).of(0.3)
    }
}
