package app.aaps.plugins.aps.openAPSFCL.vnext

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class CommitRatioTaperTest {

    private val maxSmb = 3.534

    /** The card is off by default; these tests check the maths, so they switch it on. */
    private fun <T> aan(block: () -> T): T {
        val before = CommitRatioTaper.strength
        CommitRatioTaper.strength = 1.0
        try {
            return block()
        } finally {
            CommitRatioTaper.strength = before
        }
    }

    /** Walks a burst: doses with the minutes of pause before each one. Returns what comes out. */
    private fun loop(doses: List<Pair<Double, Double>>, newMealAt: Int = -1): List<Double> {
        var first = 0.0
        var depth = 0.0
        val out = mutableListOf<Double>()
        doses.forEachIndexed { n, (dose, pause) ->
            if (n == newMealAt) depth = 0.0
            val now = CommitRatioTaper.nextDepth(depth, pause, 0.0)
            if (first <= 0.0) {
                out.add(dose)
                if (CommitRatioTaper.opensBurst(dose, maxSmb)) {
                    first = dose
                    depth = 1.0
                }
            } else {
                val capped = CommitRatioTaper.cap(dose, first, now)
                out.add(capped)
                depth = now + 1.0
            }
        }
        return out
    }

    @Test
    fun itIsOffByDefault() {
        assertThat(CommitRatioTaper.DEFAULT_STRENGTH).isEqualTo(0.0)
        assertThat(CommitRatioTaper.strength).isEqualTo(CommitRatioTaper.DEFAULT_STRENGTH)
        assertThat(CommitRatioTaper.cap(2.09, 1.86, 1.0)).isEqualTo(2.09)
    }

    @Test
    fun theAfternoonOf21December() {
        aan {
            // 1.86, 2.09, 2.03 - flat. The user asked for "2, then 1.3, then 1".
            val out = loop(listOf(1.86 to 0.0, 2.09 to 5.0, 2.03 to 5.0))
            assertThat(out[0]).isWithin(0.01).of(1.86)
            assertThat(out[1]).isWithin(0.02).of(1.44)
            assertThat(out[2]).isWithin(0.02).of(1.15)
            assertThat(out[0]).isGreaterThan(out[1])
            assertThat(out[1]).isGreaterThan(out[2])
        }
    }

    @Test
    fun theEveningOf22DecemberOnlyLosesTheTwoThatWentBackUp() {
        aan {
            val doses = listOf(1.92 to 0.0, 1.04 to 5.0, 0.89 to 5.0, 0.84 to 5.0, 1.40 to 5.0, 1.37 to 5.0)
            val out = loop(doses)
            // The first four were already falling and are left alone.
            for (n in 0..3) assertThat(out[n]).isWithin(0.01).of(doses[n].first)
            // The fifth and sixth went back up and are brought down.
            assertThat(out[4]).isWithin(0.02).of(0.81)
            assertThat(out[5]).isWithin(0.02).of(0.69)
        }
    }

    @Test
    fun aSmallRevivalGetsMoreAndALongPauseGetsEverything() {
        aan {
            val base = listOf(1.92 to 0.0, 1.04 to 5.0, 0.89 to 5.0, 0.84 to 5.0)
            // 25 minutes of nothing: part of the ceiling is back.
            val kort = loop(base + listOf(1.40 to 25.0))
            assertThat(kort[4]).isWithin(0.03).of(1.25)
            // A full RECOVER_MIN of nothing: the first dose has done its work, nothing is capped.
            val lang = loop(base + listOf(1.40 to CommitRatioTaper.RECOVER_MIN))
            assertThat(lang[4]).isWithin(0.01).of(1.40)
        }
    }

    @Test
    fun aSmallMealIsNeverTouched() {
        aan {
            // The night meal of 22/12: the first dose never reaches START_SHARE of max SMB.
            val doses = listOf(0.57 to 0.0, 0.15 to 5.0, 0.22 to 5.0, 0.15 to 5.0, 0.10 to 5.0)
            val out = loop(doses)
            doses.forEachIndexed { n, (dose, _) -> assertThat(out[n]).isWithin(1e-9).of(dose) }
            assertThat(CommitRatioTaper.opensBurst(0.57, maxSmb)).isFalse()
            assertThat(CommitRatioTaper.opensBurst(1.77, maxSmb)).isTrue()
        }
    }

    @Test
    fun aNewMealStartsAFreshBurst() {
        aan {
            val out = loop(listOf(1.92 to 0.0, 1.04 to 5.0, 0.89 to 5.0, 1.40 to 5.0), newMealAt = 3)
            // With the burst released the fourth dose passes whole, as a second course should.
            assertThat(out[3]).isWithin(0.01).of(1.40)
        }
    }

    @Test
    fun theCeilingFallsSmoothlyAndHasAFloor() {
        assertThat(CommitRatioTaper.ceilingU(2.0, 0.0)).isEqualTo(Double.MAX_VALUE)
        var previous = Double.MAX_VALUE
        var depth = 1.0
        while (depth <= 12.0) {
            val c = CommitRatioTaper.ceilingU(2.0, depth)
            assertThat(c).isAtMost(previous)
            assertThat(c).isAtLeast(CommitRatioTaper.MIN_SHARE * 2.0 - 1e-9)
            previous = c
            depth += 0.5
        }
        assertThat(CommitRatioTaper.ceilingU(2.0, 30.0)).isWithin(1e-9).of(CommitRatioTaper.MIN_SHARE * 2.0)
    }

    @Test
    fun theStrengthScalesTheCut() {
        val before = CommitRatioTaper.strength
        try {
            CommitRatioTaper.strength = 1.0
            val whole = CommitRatioTaper.cap(2.09, 1.86, 1.0)
            assertThat(whole).isLessThan(2.09)
            CommitRatioTaper.strength = 0.5
            assertThat(CommitRatioTaper.cap(2.09, 1.86, 1.0)).isWithin(1e-9).of(2.09 - 0.5 * (2.09 - whole))
            CommitRatioTaper.strength = 0.0
            assertThat(CommitRatioTaper.cap(2.09, 1.86, 1.0)).isEqualTo(2.09)
        } finally {
            CommitRatioTaper.strength = before
        }
    }

    @Test
    fun weirdNumbersChangeNothing() {
        aan {
            assertThat(CommitRatioTaper.cap(0.0, 1.86, 2.0)).isEqualTo(0.0)
            assertThat(CommitRatioTaper.cap(1.0, 0.0, 2.0)).isEqualTo(1.0)
            assertThat(CommitRatioTaper.opensBurst(2.0, 0.0)).isFalse()
            assertThat(CommitRatioTaper.opensBurst(Double.NaN, maxSmb)).isFalse()
            assertThat(CommitRatioTaper.nextDepth(0.0, 10.0, 0.0)).isEqualTo(0.0)
            assertThat(CommitRatioTaper.nextDepth(3.0, 0.0, 1.0)).isEqualTo(0.0)
        }
    }
}
