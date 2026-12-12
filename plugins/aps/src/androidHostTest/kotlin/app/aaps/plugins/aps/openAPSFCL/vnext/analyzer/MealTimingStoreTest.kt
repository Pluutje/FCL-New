package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MealTimingStoreTest {

    private val hourMs = 3_600_000L

    private fun episode(peakMs: Long, hangMin: Int = 60, lowAfter: Double = 5.0, startMs: Long = peakMs - hourMs) =
        InsulinTimingHistory.Episode(
            peakMs = peakMs, bgPeak = 9.0, rise = 3.5, riseMin = 60, insulinU = 5.0, lagMin = 20,
            startMs = startMs, bgStart = 5.5, u30 = 2.0, u60 = 3.0, u120 = 4.5, u240 = 5.0,
            hangMin = hangMin, lowAfter = lowAfter
        )

    @Test
    fun `a line keeps its values when it is written and read again`() {
        val meal = MealTimingStore.toStored(episode(peakMs = 10 * hourMs), nowMs = 20 * hourMs)!!
        val back = MealTimingStore.parseLine(MealTimingStore.encodeLine(meal))
        assertThat(back).isEqualTo(meal)
    }

    @Test
    fun `a broken line is skipped`() {
        assertThat(MealTimingStore.parseLine("1|2|3")).isNull()
        assertThat(MealTimingStore.parseLine("a|b|c|d|e|f|g|h|i|j|k|l")).isNull()
    }

    @Test
    fun `a meal is only stored when the outcome is complete`() {
        val peak = 10 * hourMs
        assertThat(MealTimingStore.toStored(episode(peak), nowMs = peak + 2 * hourMs)).isNull()
        assertThat(MealTimingStore.toStored(episode(peak), nowMs = peak + 5 * hourMs)).isNotNull()
        assertThat(MealTimingStore.toStored(episode(peak, hangMin = -1), nowMs = peak + 5 * hourMs)).isNull()
        assertThat(MealTimingStore.toStored(episode(peak, lowAfter = Double.NaN), nowMs = peak + 5 * hourMs)).isNull()
        assertThat(MealTimingStore.toStored(episode(peak, startMs = 0L), nowMs = peak + 5 * hourMs)).isNull()
    }

    @Test
    fun `the csv line has one value per column and uses a point and UTC times`() {
        val meal = MealTimingStore.toStored(episode(peakMs = 10 * hourMs), nowMs = 20 * hourMs)!!
        val columns = MealTimingStore.CSV_HEADER.split(";")
        val values = MealTimingStore.csvLine(meal).split(";")
        assertThat(values).hasSize(columns.size)
        assertThat(values[0]).isEqualTo("1970-01-01T10:00:00Z")
        assertThat(values[2]).isEqualTo("5.50")
        assertThat(values[columns.indexOf("share30")]).isEqualTo("0.444")
        assertThat(values[columns.indexOf("hang_min")]).isEqualTo("60")
    }

    @Test
    fun `the share of the first 30 minutes is taken from the insulin of the first 2 hours`() {
        val meal = MealTimingStore.toStored(episode(10 * hourMs), nowMs = 20 * hourMs)!!
        assertThat(meal.share30).isWithin(1e-9).of(2.0 / 4.5)
        assertThat(meal.rise).isWithin(1e-9).of(3.5)
    }
}
