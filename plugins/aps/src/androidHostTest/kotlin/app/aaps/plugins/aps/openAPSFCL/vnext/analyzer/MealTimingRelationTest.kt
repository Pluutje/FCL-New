package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MealTimingRelationTest {

    private var next = 0L

    private fun meal(u120: Double, share30: Double, rise: Double, hang: Int, low: Double = 5.0) = StoredMeal(
        peakMs = next++ * 100_000L, startMs = 1L, bgStart = 5.5, bgPeak = 5.5 + rise, riseMin = 60, lagMin = 20,
        u30 = u120 * share30, u60 = u120 * 0.8, u120 = u120, u240 = u120 * 1.2, hangMin = hang, lowAfter = low
    )

    /** 12 small and 12 big meals; in each size half the 6 early meals and the 6 late meals. */
    private fun meals(earlyRise: Double, earlyHang: Int, earlyLow: Double = 5.0): List<StoredMeal> {
        val list = ArrayList<StoredMeal>()
        for (size in listOf(3.0, 8.0)) {
            repeat(6) { list.add(meal(size + it * 0.01, share30 = 0.6, rise = earlyRise, hang = earlyHang, low = earlyLow)) }
            repeat(6) { list.add(meal(size + it * 0.01, share30 = 0.2, rise = 4.0, hang = 100)) }
        }
        return list
    }

    @Test
    fun `too few meals give no comparison`() {
        assertThat(MealTimingRelation.compare(meals(3.0, 60).take(10))).isNull()
    }

    @Test
    fun `meals that are too small or rise too little are not counted`() {
        val small = List(30) { meal(u120 = 1.0, share30 = 0.5, rise = 3.0, hang = 50) }
        val flat = List(30) { meal(u120 = 5.0, share30 = 0.5, rise = 1.0, hang = 50) }
        assertThat(MealTimingRelation.compare(small + flat)).isNull()
    }

    @Test
    fun `lower peak and shorter hang with early insulin is reported as clearly better`() {
        val result = MealTimingRelation.compare(meals(earlyRise = 3.0, earlyHang = 60))!!
        assertThat(result.bands).hasSize(2)
        assertThat(result.bands.all { it.earlyClearlyBetter }).isTrue()
        assertThat(result.bands.first().early.meanShare30).isGreaterThan(result.bands.first().late.meanShare30)
    }

    @Test
    fun `a small difference is not reported`() {
        val result = MealTimingRelation.compare(meals(earlyRise = 3.9, earlyHang = 95))!!
        assertThat(result.bands.none { it.earlyClearlyBetter }).isTrue()
    }

    @Test
    fun `more lows with early insulin stop the clear result`() {
        val result = MealTimingRelation.compare(meals(earlyRise = 3.0, earlyHang = 60, earlyLow = 3.5))!!
        assertThat(result.bands.none { it.earlyClearlyBetter }).isTrue()
    }

    @Test
    fun `the size of the meal does not make a link`() {
        // Early insulin only looks better because the early meals are small. Inside a size half there is no difference.
        val list = ArrayList<StoredMeal>()
        repeat(12) { list.add(meal(3.0 + it * 0.01, share30 = if (it % 2 == 0) 0.6 else 0.2, rise = 3.0, hang = 50)) }
        repeat(12) { list.add(meal(8.0 + it * 0.01, share30 = if (it % 2 == 0) 0.6 else 0.2, rise = 5.0, hang = 150)) }
        val result = MealTimingRelation.compare(list)!!
        assertThat(result.bands.none { it.earlyClearlyBetter }).isTrue()
    }
}
