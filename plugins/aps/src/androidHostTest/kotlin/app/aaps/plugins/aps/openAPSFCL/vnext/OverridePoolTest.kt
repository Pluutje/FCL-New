package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class OverridePoolTest {

    @Test
    fun `nothing is released without a rise`() {
        assertThat(OverridePool.requestU(6.5, 0.0, 0.0, 0.0)).isEqualTo(0.0)
        assertThat(OverridePool.requestU(6.5, 0.05, 0.05, 0.0)).isEqualTo(0.0)
    }

    @Test
    fun `an empty pool releases nothing`() {
        assertThat(OverridePool.requestU(0.0, 0.8, 0.8, 0.0)).isEqualTo(0.0)
        assertThat(OverridePool.requestU(0.03, 0.8, 0.8, 0.0)).isEqualTo(0.0)
    }

    @Test
    fun `a fast rise releases a big first part early`() {
        val u = OverridePool.requestU(6.5, 0.8, 0.8, 0.0)
        assertThat(u).isWithin(1e-9).of(6.5 * OverridePool.MAX_PART)
    }

    @Test
    fun `a flattening rise stops the release`() {
        assertThat(OverridePool.requestU(3.0, 0.3, 0.8, 0.0)).isEqualTo(0.0)
        assertThat(OverridePool.requestU(3.0, 0.7, 0.8, 0.0)).isGreaterThan(0.0)
    }

    @Test
    fun `insulin on board that covers the rise stops the release`() {
        assertThat(OverridePool.requestU(3.0, 0.10, 0.10, 4.0)).isEqualTo(0.0)
        assertThat(OverridePool.requestU(3.0, 0.10, 0.10, 1.0)).isGreaterThan(0.0)
    }

    @Test
    fun `the cover is not used while the rise is fast`() {
        // 17 December 13:27: rise 0.49 per 5 minutes, cover 3.35. Before this change the release was 0.
        assertThat(OverridePool.requestU(3.3, 0.49, 0.49, 3.35)).isGreaterThan(1.0)
        assertThat(OverridePool.requestU(3.3, 0.8, 0.8, 5.0)).isWithin(1e-9).of(3.3 * OverridePool.MAX_PART)
        // A slow rise with the same cover is still stopped.
        assertThat(OverridePool.requestU(3.3, 0.10, 0.49, 3.35)).isEqualTo(0.0)
    }

    @Test
    fun `a rise from the first minutes already releases a part`() {
        assertThat(OverridePool.requestU(3.5, 0.18, 0.18, 3.8)).isGreaterThan(0.0)
    }

    @Test
    fun `release changes smoothly with the rise and with the cover`() {
        var last = 0.0
        var d = 0.0
        while (d <= 0.8) {
            val u = OverridePool.requestU(6.5, d, 0.8, 0.0)
            assertThat(u).isAtLeast(last)
            assertThat(u - last).isLessThan(0.6)
            last = u
            d += 0.01
        }
        var lastC = OverridePool.requestU(6.5, 0.15, 0.15, 1.0)
        var c = 1.0
        while (c <= 3.2) {
            val u = OverridePool.requestU(6.5, 0.15, 0.15, c)
            assertThat(u).isAtMost(lastC)
            assertThat(lastC - u).isLessThan(0.5)
            lastC = u
            c += 0.05
        }
    }

    @Test
    fun `the multiplier fades to 100 percent when the pool is nearly empty`() {
        assertThat(OverridePool.multiplierKeep(1.5, 6.5, 6.5)).isWithin(1e-9).of(1.5)
        assertThat(OverridePool.multiplierKeep(1.5, 0.0, 6.5)).isWithin(1e-9).of(1.0)
        val half = OverridePool.multiplierKeep(1.5, 0.8, 6.5)
        assertThat(half).isGreaterThan(1.0)
        assertThat(half).isLessThan(1.5)
    }

    @Test
    fun `a multiplier of 100 percent or lower is never changed`() {
        assertThat(OverridePool.multiplierKeep(0.7, 0.0, 6.5)).isEqualTo(0.7)
        assertThat(OverridePool.multiplierKeep(1.0, 0.0, 6.5)).isEqualTo(1.0)
        assertThat(OverridePool.multiplierExtraU(2.0, 0.7)).isEqualTo(0.0)
    }

    @Test
    fun `a negative pool is taken out evenly and never passes the maximum`() {
        var remaining = -1.5
        var total = 0.0
        repeat(20) {
            val u = OverridePool.negativeRequestU(remaining, -1.5)
            assertThat(u).isAtMost(0.0)
            total += u
            remaining -= u
        }
        assertThat(total).isWithin(0.06).of(-1.5)
        assertThat(OverridePool.negativeRequestU(-1.5, -1.5)).isWithin(1e-9).of(-1.5 / OverridePool.NEGATIVE_CYCLES)
        assertThat(OverridePool.negativeRequestU(0.0, -1.5)).isEqualTo(0.0)
        assertThat(OverridePool.negativeRequestU(-1.0, 2.0)).isEqualTo(0.0)
    }

    @Test
    fun `multiplier extra insulin is the surplus above 100 percent`() {
        assertThat(OverridePool.multiplierExtraU(2.0, 1.5)).isWithin(1e-9).of(1.0)
    }

    /**
     * Noodle meal of 16 December in simplified form: a fast rise that flattens after about 30 minutes.
     * The pool (6.5 U) is used in the first cycles and then stops. The total can never pass the maximum.
     */
    @Test
    fun `noodle case - big early release, then it stops, total stays inside the maximum`() {
        val deltas = listOf(0.3, 0.7, 0.9, 0.8, 0.6, 0.4, 0.3, 0.2, 0.1, 0.0)
        var remaining = 6.5
        var peak = 0.0
        val given = mutableListOf<Double>()
        for (d in deltas) {
            peak = maxOf(peak, d)
            val u = OverridePool.requestU(remaining, d, peak, 0.5)
            given += u
            remaining -= u
        }
        println("noodle release per cycle: " + given.joinToString { "%.2f".format(it) })
        assertThat(given.sum()).isAtMost(6.5)
        assertThat(given.take(3).sum()).isGreaterThan(given.drop(3).sum())
        assertThat(given.drop(6).sum()).isLessThan(0.1)
    }
}
