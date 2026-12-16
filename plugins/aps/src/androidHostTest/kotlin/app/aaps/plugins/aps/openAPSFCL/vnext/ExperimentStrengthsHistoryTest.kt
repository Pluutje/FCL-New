package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths.Change
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ExperimentStrengthsHistoryTest {

    @Test
    fun `a change is added to an empty history and read back`() {
        val raw = ExperimentStrengths.appendHistory("", Change(1000L, 130, 135))
        assertThat(ExperimentStrengths.parseHistory(raw)).containsExactly(Change(1000L, 130, 135))
    }

    @Test
    fun `the newest change comes first`() {
        var raw = ""
        raw = ExperimentStrengths.appendHistory(raw, Change(1000L, 100, 110))
        raw = ExperimentStrengths.appendHistory(raw, Change(3000L, 120, 130))
        raw = ExperimentStrengths.appendHistory(raw, Change(2000L, 110, 120))
        val result = ExperimentStrengths.parseHistory(raw)
        assertThat(result.map { it.atMs }).containsExactly(3000L, 2000L, 1000L).inOrder()
    }

    @Test
    fun `only the last changes are kept`() {
        var raw = ""
        for (i in 1..30) raw = ExperimentStrengths.appendHistory(raw, Change(i * 1000L, i, i + 1), keep = 20)
        val result = ExperimentStrengths.parseHistory(raw)
        assertThat(result).hasSize(20)
        assertThat(result.first().atMs).isEqualTo(30_000L)
        assertThat(result.last().atMs).isEqualTo(11_000L)
    }

    @Test
    fun `lines that cannot be read are skipped`() {
        val result = ExperimentStrengths.parseHistory("1000:10:20;kapot;2000:20:x;3000:20:30")
        assertThat(result.map { it.atMs }).containsExactly(3000L, 1000L).inOrder()
    }

    @Test
    fun `an empty text gives an empty history`() {
        assertThat(ExperimentStrengths.parseHistory("")).isEmpty()
    }
}
