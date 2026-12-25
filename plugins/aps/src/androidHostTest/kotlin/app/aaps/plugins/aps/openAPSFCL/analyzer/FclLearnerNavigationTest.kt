package app.aaps.plugins.aps.openAPSFCL.analyzer

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerNavigation
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FclLearnerNavigationTest {

    @Test
    fun theNightTabOnlyWhenTheNightProposalIsTheOnlyOne() {
        // 23/12 07:05: a night proposal (NF 3.8 -> 4.8) and nothing on the day side.
        assertThat(FclLearnerNavigation.startsOnNight(dayPending = false, nightPending = true)).isTrue()
    }

    @Test
    fun aDayProposalKeepsTheDayTab() {
        assertThat(FclLearnerNavigation.startsOnNight(dayPending = true, nightPending = false)).isFalse()
        // Both at once: the day tab, as before, so nothing that worked changes.
        assertThat(FclLearnerNavigation.startsOnNight(dayPending = true, nightPending = true)).isFalse()
    }

    @Test
    fun nothingWaitingKeepsTheDayTab() {
        assertThat(FclLearnerNavigation.startsOnNight(dayPending = false, nightPending = false)).isFalse()
    }
}
