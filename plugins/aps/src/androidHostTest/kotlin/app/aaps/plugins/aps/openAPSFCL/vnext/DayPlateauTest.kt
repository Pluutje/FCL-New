package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class DayPlateauTest {

    private val target = 4.9
    private val maxSmb = 3.534

    @Test
    fun theCeilingIsAShareOfMaxSmbSoItScalesWithThePerson() {
        // The user's point (20/12/2026): a fixed amount is far too much for one person and far too little for another.
        assertThat(DayPlateau.ceilingU(1.0, maxSmb)).isWithin(1e-9).of(DayPlateau.MAX_SHARE * maxSmb)
        assertThat(DayPlateau.ceilingU(0.5, maxSmb)).isWithin(1e-9).of(0.5 * DayPlateau.MAX_SHARE * maxSmb)
        // Someone with a much smaller max SMB gets the same share of their own ceiling
        assertThat(DayPlateau.ceilingU(0.5, 1.0)).isWithin(1e-9).of(0.5 * DayPlateau.MAX_SHARE)
        assertThat(DayPlateau.ceilingU(0.0, maxSmb)).isEqualTo(0.0)
        assertThat(DayPlateau.ceilingU(0.5, 0.0)).isEqualTo(0.0)
    }

    @Test
    fun theDoseGrowsWithTheDistanceAboveTarget() {
        assertThat(DayPlateau.deltaFactor(target + 1.0, target)).isEqualTo(0.0)
        assertThat(DayPlateau.deltaFactor(target, target)).isEqualTo(0.0)
        assertThat(DayPlateau.deltaFactor(target - 2.0, target)).isEqualTo(0.0)
        assertThat(DayPlateau.deltaFactor(target + 4.0, target)).isEqualTo(1.0)
        val mid = DayPlateau.deltaFactor(target + 2.5, target)
        assertThat(mid).isGreaterThan(0.3)
        assertThat(mid).isLessThan(0.7)
    }

    @Test
    fun theIobRoomClosesAsTheOwnDosesLand() {
        // This is the feedback that stops the doses stacking: every extra dose raises the IOB ratio
        assertThat(DayPlateau.iobRoomFactor(0.20)).isEqualTo(1.0)
        assertThat(DayPlateau.iobRoomFactor(DayPlateau.IOB_ROOM_FROM)).isEqualTo(1.0)
        assertThat(DayPlateau.iobRoomFactor(DayPlateau.IOB_ROOM_TO)).isEqualTo(0.0)
        assertThat(DayPlateau.iobRoomFactor(0.90)).isEqualTo(0.0)
        assertThat(DayPlateau.iobRoomFactor(0.50)).isWithin(0.02).of(0.5)
    }

    @Test
    fun aFallingBgStopsTheCard() {
        assertThat(DayPlateau.notFallingFactor(1.5)).isEqualTo(1.0)
        assertThat(DayPlateau.notFallingFactor(0.0)).isEqualTo(1.0)
        assertThat(DayPlateau.notFallingFactor(-0.3)).isEqualTo(1.0)
        assertThat(DayPlateau.notFallingFactor(-1.3)).isEqualTo(0.0)
        assertThat(DayPlateau.notFallingFactor(-3.0)).isEqualTo(0.0)
        // 19/12 22:17 and 22:22: the walk starts to show, the card is off within one cycle
        assertThat(DayPlateau.notFallingFactor(-0.55)).isGreaterThan(0.5)
        assertThat(DayPlateau.notFallingFactor(-1.38)).isEqualTo(0.0)
    }

    @Test
    fun theHangCounterRunsHighAndIsSetBackNearTarget() {
        var h = 0.0
        repeat(12) { h = DayPlateau.nextHangMinutes(h, target + 4.0, target, 5.0) }
        assertThat(h).isWithin(1e-9).of(60.0)
        // Between target + 1 and target + 1.5 it holds, it does not grow and does not reset
        val held = DayPlateau.nextHangMinutes(h, target + 1.2, target, 5.0)
        assertThat(held).isWithin(1e-9).of(60.0)
        // Near target it starts again
        assertThat(DayPlateau.nextHangMinutes(h, target + 0.5, target, 5.0)).isEqualTo(0.0)
        // And it is capped
        var long = 0.0
        repeat(100) { long = DayPlateau.nextHangMinutes(long, target + 4.0, target, 5.0) }
        assertThat(long).isEqualTo(DayPlateau.HANG_MAX_MIN)
    }

    @Test
    fun aShortRiseIsNotAHang() {
        // This is what keeps it a hang card: without it the same rule is active in 38 percent of all cycles instead of 20
        assertThat(DayPlateau.hangFactor(0.0)).isEqualTo(0.0)
        assertThat(DayPlateau.hangFactor(30.0)).isEqualTo(0.0)
        assertThat(DayPlateau.hangFactor(DayPlateau.HANG_FROM)).isEqualTo(0.0)
        assertThat(DayPlateau.hangFactor(DayPlateau.HANG_TO)).isEqualTo(1.0)
        assertThat(DayPlateau.hangFactor(200.0)).isEqualTo(1.0)
        assertThat(DayPlateau.hangFactor(75.0)).isWithin(0.02).of(0.5)
    }

    @Test
    fun theCardIsOffWhileWalkingAndForAQuarterOfAnHourAfter() {
        assertThat(DayPlateau.activityHoldFactor(0.0)).isEqualTo(0.0)
        assertThat(DayPlateau.activityHoldFactor(10.0)).isEqualTo(0.0)
        assertThat(DayPlateau.activityHoldFactor(DayPlateau.ACTIVITY_HOLD_MIN)).isEqualTo(0.0)
        // After that it comes back gradually, full again after the hold plus the fade
        assertThat(DayPlateau.activityHoldFactor(30.0)).isGreaterThan(0.0)
        assertThat(DayPlateau.activityHoldFactor(30.0)).isLessThan(1.0)
        assertThat(DayPlateau.activityHoldFactor(DayPlateau.ACTIVITY_HOLD_MIN + DayPlateau.ACTIVITY_FADE_MIN))
            .isEqualTo(1.0)
        assertThat(DayPlateau.activityHoldFactor(1e6)).isEqualTo(1.0)
    }

    @Test
    fun theEveningOf19December() {
        // 19:00 to 22:30: BG hung between 9.1 and 10.2 with target 4.9, IOB ratio 0.13 to 0.36, slope around 0, and the
        // BG had been above target for hours. With the slider at 50 percent this is the ceiling almost every cycle.
        val d = DayPlateau.doseU(
            sliderFactor = 0.5, maxSmbU = maxSmb, bgMmol = 9.3, targetMmol = target,
            iobRatio = 0.20, slopePerHour = 0.2, hangMinutes = 150.0, minutesSinceActive = 1e6
        )
        assertThat(d).isWithin(0.005).of(DayPlateau.ceilingU(0.5, maxSmb))
        assertThat(d).isWithin(0.005).of(0.177)

        // The same cycle while walking: nothing
        assertThat(
            DayPlateau.doseU(0.5, maxSmb, 9.3, target, 0.20, 0.2, 150.0, 0.0)
        ).isEqualTo(0.0)

        // The same cycle once the BG really falls: nothing
        assertThat(
            DayPlateau.doseU(0.5, maxSmb, 9.3, target, 0.20, -1.5, 150.0, 1e6)
        ).isEqualTo(0.0)

        // The same cycle with the IOB already high: nothing
        assertThat(
            DayPlateau.doseU(0.5, maxSmb, 9.3, target, 0.70, 0.2, 150.0, 1e6)
        ).isEqualTo(0.0)

        // A fresh rise to the same BG, so no hang yet: nothing
        assertThat(
            DayPlateau.doseU(0.5, maxSmb, 9.3, target, 0.20, 0.2, 20.0, 1e6)
        ).isEqualTo(0.0)
    }

    @Test
    fun theHourlyBudgetIsABackstopAndNotTheMainBrake() {
        // The old budget was 0.5 x (BG - target) / ISF, which came to 0.60 U per hour on 19/12 and capped that whole
        // evening at about 2 U. It is now a share of max SMB, well above the 2.12 U of the heaviest hour at slider 50.
        assertThat(DayPlateau.budgetU(maxSmb)).isWithin(1e-9).of(maxSmb * DayPlateau.DEFAULT_BUDGET_FACTOR)
        assertThat(DayPlateau.budgetU(maxSmb)).isGreaterThan(2.12)
        assertThat(DayPlateau.budgetU(0.0)).isEqualTo(0.0)
        // Twelve cycles at the slider of 50 percent stay under it: 2.12 U against a budget of 3.53 U
        assertThat(12 * DayPlateau.ceilingU(0.5, maxSmb)).isLessThan(DayPlateau.budgetU(maxSmb))
        // At the top of the slider it does bind, which is what a backstop is for
        assertThat(12 * DayPlateau.ceilingU(1.0, maxSmb)).isGreaterThan(DayPlateau.budgetU(maxSmb))
    }

    @Test
    fun theWeightIsTheProductOfAllThePartsAndNeverAboveOne() {
        val w = DayPlateau.weight(9.3, target, 0.20, 0.2, 150.0, 1e6)
        assertThat(w).isWithin(1e-9).of(1.0)
        for (bg in listOf(4.0, 5.5, 7.0, 9.0, 12.0, 20.0))
            for (iob in listOf(0.0, 0.3, 0.5, 0.9))
                for (sl in listOf(-4.0, -1.0, 0.0, 3.0)) {
                    val x = DayPlateau.weight(bg, target, iob, sl, 120.0, 1e6)
                    assertThat(x).isAtLeast(0.0)
                    assertThat(x).isAtMost(1.0)
                }
    }

    @Test
    fun theOldFlatAndHeightWeightsStillWorkForTheLatePot() {
        // LatePot uses both, so they stay even though card 8 itself no longer does
        assertThat(DayPlateau.heightFactor(9.5, 6.0)).isGreaterThan(0.5)
        assertThat(DayPlateau.heightFactor(6.5, 6.0)).isEqualTo(0.0)
        assertThat(DayPlateau.flatFactor(0.0)).isEqualTo(1.0)
        assertThat(DayPlateau.flatFactor(3.0)).isEqualTo(0.0)
        assertThat(DayPlateau.flatFactor(-3.0)).isEqualTo(0.0)
    }

    @Test
    fun weirdNumbersGiveZero() {
        assertThat(DayPlateau.ceilingU(Double.NaN, maxSmb)).isEqualTo(0.0)
        assertThat(DayPlateau.deltaFactor(Double.NaN, target)).isEqualTo(0.0)
        assertThat(DayPlateau.iobRoomFactor(Double.NaN)).isEqualTo(0.0)
        assertThat(DayPlateau.notFallingFactor(Double.NaN)).isEqualTo(0.0)
        assertThat(DayPlateau.hangFactor(Double.NaN)).isEqualTo(0.0)
        assertThat(DayPlateau.activityHoldFactor(Double.NaN)).isEqualTo(0.0)
        assertThat(DayPlateau.activityHoldFactor(-5.0)).isEqualTo(0.0)
        assertThat(DayPlateau.nextHangMinutes(Double.NaN, 9.0, target, 5.0)).isEqualTo(0.0)
        assertThat(DayPlateau.budgetU(Double.NaN)).isEqualTo(0.0)
    }

    /** The ramp of the hang factor can be moved; the defaults are what they were (23/12/2026). */
    @Test
    fun theHangRampCanBeMoved() {
        val vanBefore = DayPlateau.hangFrom
        val totBefore = DayPlateau.hangTo
        try {
            assertThat(DayPlateau.hangFrom).isEqualTo(DayPlateau.HANG_FROM)
            assertThat(DayPlateau.hangTo).isEqualTo(DayPlateau.HANG_TO)
            // As it stands: 45 minutes of hanging still gives nothing, 105 gives everything.
            assertThat(DayPlateau.hangFactor(45.0)).isWithin(1e-9).of(0.0)
            assertThat(DayPlateau.hangFactor(105.0)).isWithin(1e-9).of(1.0)
            // The 45 to 70 minute stretch, where 278 of the 497 measured cycles sit, is near zero.
            assertThat(DayPlateau.hangFactor(60.0)).isLessThan(0.2)

            DayPlateau.hangFrom = 30.0
            DayPlateau.hangTo = 75.0
            assertThat(DayPlateau.hangFactor(30.0)).isWithin(1e-9).of(0.0)
            assertThat(DayPlateau.hangFactor(75.0)).isWithin(1e-9).of(1.0)
            // Same 60 minutes, now worth something.
            assertThat(DayPlateau.hangFactor(60.0)).isGreaterThan(0.7)
            // Still smooth, still bounded.
            assertThat(DayPlateau.hangFactor(20.0)).isEqualTo(0.0)
            assertThat(DayPlateau.hangFactor(200.0)).isEqualTo(1.0)
            assertThat(DayPlateau.hangFactor(45.0)).isGreaterThan(DayPlateau.hangFactor(40.0))

            // Nonsense bounds never divide by zero or turn it around.
            DayPlateau.hangTo = 10.0
            assertThat(DayPlateau.hangFactor(60.0)).isEqualTo(1.0)
            DayPlateau.hangFrom = Double.NaN
            assertThat(DayPlateau.hangFactor(200.0)).isEqualTo(1.0)
        } finally {
            DayPlateau.hangFrom = vanBefore
            DayPlateau.hangTo = totBefore
        }
    }
}
