package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerUitleg.Param
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FclLearnerChangesTest {

    private fun proposal(lcd: Double = 0.43, d: Double = 1.2) = FclLearnerPendingProposal.Proposal(
        tsMs = 0L, d = d, f = 0.77, vExtra = 0.49, refWmd = 1.0, refWff = 0.9, refEb = 1.17, refPeakBias = 1.5, refLcd = lcd,
        agg = 1, episodeCount = 3, reason = ""
    )

    @Test
    fun `only the values that changed are listed`() {
        val changes = FclLearnerUitleg.changes(proposal(lcd = 0.45), proposal(lcd = 0.43))
        assertThat(changes.map { it.param }).containsExactly(Param.LCD)
        assertThat(changes[0].was).isWithin(1e-9).of(0.43)
        assertThat(changes[0].now).isWithin(1e-9).of(0.45)
    }

    @Test
    fun `no change gives an empty list`() {
        assertThat(FclLearnerUitleg.changes(proposal(), proposal())).isEmpty()
    }

    @Test
    fun `without a live proposal all values are listed without an old value`() {
        val changes = FclLearnerUitleg.changes(proposal(), null)
        assertThat(changes).hasSize(Param.entries.size)
        assertThat(changes.all { it.was == null }).isTrue()
    }

    @Test
    fun `an empty diagnosis gets the sentence for a small adjustment`() {
        assertThat(FclLearnerUitleg.waarom("")).contains("Kleine bijstelling")
    }
}
