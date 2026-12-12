package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * How a dose is split into temp basal and SMB. The pump of the FCL users does 25 U/h, and with U200 insulin that is
 * 50 U/h of real units. So in one 5 minute cycle at most 50 / 12 = 4.17 U can go as temp basal. The rest goes as SMB.
 */
class ExecuteDeliveryTest {

    private val cycleH = 5.0 / 60.0

    @Test
    fun `5 U with a 50 U per hour pump gives full basal rate and the rest as SMB`() {
        val r = executeDelivery(dose = 5.0, hybridPercentage = 100, cycleMinutes = 5, maxTempBasalRate = 50.0)
        assertThat(r.basalRate).isWithin(1e-9).of(50.0)
        // 5.0 - 4.1667 = 0.8333, rounded to the SMB step of 0.05
        assertThat(r.bolus).isWithin(1e-9).of(0.85)
        assertThat(r.deliveredTotal).isWithin(0.03).of(5.0)
    }

    @Test
    fun `with a lower pump limit more goes as SMB`() {
        val r = executeDelivery(dose = 5.0, hybridPercentage = 100, cycleMinutes = 5, maxTempBasalRate = 25.0)
        assertThat(r.basalRate).isWithin(1e-9).of(25.0)
        assertThat(r.bolus).isWithin(0.03).of(5.0 - 25.0 * cycleH)
    }

    @Test
    fun `no dose gives no basal and no bolus`() {
        val r = executeDelivery(dose = 0.0, hybridPercentage = 100, maxTempBasalRate = 50.0)
        assertThat(r.basalRate).isEqualTo(0.0)
        assertThat(r.bolus).isEqualTo(0.0)
        assertThat(r.deliveredTotal).isEqualTo(0.0)
    }

    @Test
    fun `never above the pump limit, never negative, total close to the dose`() {
        for (maxRate in listOf(15.0, 25.0, 50.0)) {
            for (hp in listOf(0, 30, 70, 100)) {
                var dose = 0.0
                while (dose <= 10.0) {
                    val r = executeDelivery(dose = dose, hybridPercentage = hp, cycleMinutes = 5, maxTempBasalRate = maxRate)
                    val msg = "dose=$dose hp=$hp max=$maxRate -> $r"
                    assertWithMessage(msg).that(r.basalRate).isAtMost(maxRate + 1e-9)
                    assertWithMessage(msg).that(r.basalRate).isAtLeast(0.0)
                    assertWithMessage(msg).that(r.bolus).isAtLeast(0.0)
                    // The SMB step of 0.05, the rate step of 0.05 U/h and a rest below the smallest SMB that is dropped
                    // make the total differ a little from the dose. A larger difference would be a real error.
                    assertWithMessage(msg).that(abs(r.deliveredTotal - dose)).isAtMost(0.08)
                    dose += 0.05
                }
            }
        }
    }
}
