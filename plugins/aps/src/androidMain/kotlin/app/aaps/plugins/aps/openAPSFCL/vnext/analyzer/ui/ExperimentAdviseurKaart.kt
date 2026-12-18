package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ui

import android.content.Context
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.aaps.plugins.aps.R
import app.aaps.plugins.aps.openAPSFCL.vnext.AdvisorKnob
import app.aaps.plugins.aps.openAPSFCL.vnext.AdvisorSignals
import app.aaps.plugins.aps.openAPSFCL.vnext.AdvisorStats
import app.aaps.plugins.aps.openAPSFCL.vnext.EarlyExperimentLog
import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths
import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths.Experiment
import app.aaps.plugins.aps.openAPSFCL.vnext.FirstCommitExtra
import app.aaps.plugins.aps.openAPSFCL.vnext.FirstCommitExtraAdvisor
import app.aaps.plugins.aps.openAPSFCL.vnext.FirstCommitExtraAdvisor.Advice
import app.aaps.plugins.aps.openAPSFCL.vnext.LowBurden
import app.aaps.plugins.aps.openAPSFCL.vnext.LowEpisodes
import app.aaps.plugins.aps.openAPSFCL.vnext.OverrideAdvisor
import app.aaps.plugins.aps.openAPSFCL.vnext.ReboundBrakeAdvisor
import app.aaps.plugins.aps.openAPSFCL.vnext.T1BoostAdvisor
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.MealTimingStore
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal
import app.aaps.plugins.aps.openAPSFCL.vnext.database.FCLAnalyzerDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Advice cards (15/12/2026). Each one sits directly under the experiment card whose slider it advises, in another colour, with
 * the same title. Closed, it shows the advice in one line. Open, it shows why and the numbers. The advice comes from
 * [T1BoostAdvisor] and [FirstCommitExtraAdvisor] (fixed rules, no API key). The advisor never changes a slider.
 */

/** Advice for card 1 "Extra insuline bij een aanhoudende stijging". Place it under [MaaltijdStartKaart]. */
@Composable
fun MaaltijdStartAdviesKaart(context: Context) {
    val experiment = Experiment.T1_BOOST
    val boost = remember { knob(context, experiment) }
    val data = rememberAdvisorData(context)
    val advice = remember(data) {
        data?.let {
            T1BoostAdvisor.evaluate(
                meals = it.meals,
                events = EarlyExperimentLog.loadEvents(context),
                outcomes = it.outcomes,
                boost = boost,
                changedAtMs = ExperimentStrengths.changedAtMs(context, experiment),
                nowMs = it.nowMs
            )
        }
    }
    val view: AdviceView = when (val a = advice) {
        null -> AdviceView(stringResource(R.string.fcl_ai_exp_loading))
        is T1BoostAdvisor.Advice.Off -> AdviceView(stringResource(R.string.fcl_ai_summary_off), offText = stringResource(R.string.fcl_ai_t1_off))
        is T1BoostAdvisor.Advice.NotEnoughData ->
            AdviceView(stringResource(R.string.fcl_ai_summary_nodata), signals = a.signals, reason = noDataReason(a.signals))
        is T1BoostAdvisor.Advice.Keep ->
            AdviceView(stringResource(R.string.fcl_ai_t1_adv_keep, boost.percent), signals = a.signals, reason = keepReason(a.signals))
        is T1BoostAdvisor.Advice.Lower -> AdviceView(
            stringResource(R.string.fcl_ai_t1_adv_lower, a.toPercent), actionable = true, signals = a.signals, reason = lowReason(a.signals)
        )
        is T1BoostAdvisor.Advice.Raise -> AdviceView(
            stringResource(R.string.fcl_ai_t1_adv_raise, a.toPercent), actionable = true, signals = a.signals, reason = raiseReason(a.signals)
        )
        is T1BoostAdvisor.Advice.AtMaximum -> AdviceView(
            stringResource(R.string.fcl_ai_t1_adv_at_max, a.maxPercent), actionable = true, signals = a.signals,
            reason = stringResource(R.string.fcl_ai_why_at_max)
        )
        is T1BoostAdvisor.Advice.NoMoreGain ->
            AdviceView(stringResource(R.string.fcl_ai_t1_adv_no_gain), signals = a.signals, reason = noGainReason(a.signals))
    }
    val strengthLabel = stringResource(R.string.fcl_ai_slider_strength)
    AdviesKaart(
        stringResource(R.string.fcl_t1_title), view, stringResource(R.string.fcl_ai_t1_note),
        history = { changesOf(context, listOf(experiment to strengthLabel)) },
        other = OtherChangesInput(context, listOf(experiment))
    )
}

/** Advice for card 4 "Extra insuline bij de eerste grote dosis". Place it under [EersteCommitKaart]. */
@Composable
fun EersteCommitAdviesKaart(context: Context) {
    val extraExperiment = Experiment.FIRST_COMMIT_EXTRA
    val paybackExperiment = Experiment.FIRST_COMMIT_PAYBACK
    val extra = remember { knob(context, extraExperiment) }
    val payback = remember { knob(context, paybackExperiment) }
    val data = rememberAdvisorData(context)
    val advice = remember(data) {
        data?.let {
            val changedAt = listOfNotNull(
                ExperimentStrengths.changedAtMs(context, extraExperiment),
                ExperimentStrengths.changedAtMs(context, paybackExperiment)
            ).maxOrNull()
            FirstCommitExtraAdvisor.evaluate(
                meals = it.meals,
                events = FirstCommitExtra.loadEvents(context),
                outcomes = it.outcomes,
                extra = extra,
                payback = payback,
                changedAtMs = changedAt,
                nowMs = it.nowMs
            )
        }
    }
    val view: AdviceView = when (val a = advice) {
        null -> AdviceView(stringResource(R.string.fcl_ai_exp_loading))
        is Advice.Off -> AdviceView(stringResource(R.string.fcl_ai_summary_off), offText = stringResource(R.string.fcl_ai_exp_off))
        is Advice.NotEnoughData ->
            AdviceView(stringResource(R.string.fcl_ai_summary_nodata), signals = a.signals, reason = noDataReason(a.signals))
        is Advice.Keep -> AdviceView(stringResource(R.string.fcl_ai_exp_adv_keep), signals = a.signals, reason = keepReason(a.signals))
        is Advice.PaybackUp -> AdviceView(
            stringResource(R.string.fcl_ai_exp_adv_payback_up, a.toPercent), actionable = true, signals = a.signals,
            reason = stringResource(R.string.fcl_ai_two_sentences, lowReason(a.signals), stringResource(R.string.fcl_ai_why_payback_first))
        )
        is Advice.LowerExtra -> AdviceView(
            stringResource(R.string.fcl_ai_exp_adv_lower_extra, a.toPercent), actionable = true, signals = a.signals,
            reason = stringResource(R.string.fcl_ai_two_sentences, lowReason(a.signals), stringResource(R.string.fcl_ai_why_payback_max))
        )
        is Advice.RaiseExtra -> AdviceView(
            stringResource(R.string.fcl_ai_exp_adv_raise_extra, a.toPercent), actionable = true, signals = a.signals,
            reason = raiseReason(a.signals)
        )
        is Advice.AtMaximum -> AdviceView(
            stringResource(R.string.fcl_ai_exp_adv_at_max, a.maxPercent), actionable = true, signals = a.signals,
            reason = stringResource(R.string.fcl_ai_why_at_max)
        )
        is Advice.NoMoreGain -> AdviceView(stringResource(R.string.fcl_ai_exp_adv_no_gain), signals = a.signals, reason = noGainReason(a.signals))
    }
    val extraLabel = stringResource(R.string.fcl_ai_slider_extra)
    val paybackLabel = stringResource(R.string.fcl_ai_slider_payback)
    AdviesKaart(
        stringResource(R.string.fcl_firstextra_title), view, stringResource(R.string.fcl_ai_exp_note),
        history = { changesOf(context, listOf(extraExperiment to extraLabel, paybackExperiment to paybackLabel)) },
        other = OtherChangesInput(context, listOf(extraExperiment, paybackExperiment))
    )
}

/** Advice for card 6 "Veiligheid na een lage BG". Place it under [NaLageBgKaart]. */
@Composable
fun NaLageBgAdviesKaart(context: Context) {
    val experiment = Experiment.REBOUND_BRAKE
    val brake = remember { knob(context, experiment) }
    var episodes by remember { mutableStateOf<List<LowEpisodes.Episode>?>(null) }
    var nowMs by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        val now = System.currentTimeMillis()
        episodes = withContext(Dispatchers.IO) { loadEpisodes(context, now) }
        nowMs = now
    }
    val advice = remember(episodes) {
        episodes?.let { ReboundBrakeAdvisor.evaluate(it, brake, ExperimentStrengths.changedAtMs(context, experiment), nowMs) }
    }
    val view: AdviceView = when (val a = advice) {
        null -> AdviceView(stringResource(R.string.fcl_ai_exp_loading))
        is ReboundBrakeAdvisor.Advice.Off ->
            AdviceView(stringResource(R.string.fcl_ai_summary_off), offText = stringResource(R.string.fcl_ai_rb_off))
        is ReboundBrakeAdvisor.Advice.NotEnoughData -> AdviceView(
            stringResource(R.string.fcl_ai_rb_summary_nodata), episodes = a.signals,
            reason = stringResource(R.string.fcl_ai_rb_why_nodata, a.signals.recent.episodes, ReboundBrakeAdvisor.MIN_EPISODES_MORE)
        )
        is ReboundBrakeAdvisor.Advice.Keep -> AdviceView(
            stringResource(R.string.fcl_ai_rb_adv_keep, brake.percent), episodes = a.signals,
            reason = if (a.signals.recent.secondLows == 0 && a.signals.recent.overshoots == 0 && a.signals.recent.episodes >= ReboundBrakeAdvisor.MIN_EPISODES_MORE) {
                stringResource(R.string.fcl_ai_rb_why_working, a.signals.recent.episodes)
            } else {
                stringResource(R.string.fcl_ai_rb_why_keep)
            }
        )
        is ReboundBrakeAdvisor.Advice.MoreBrake -> AdviceView(
            stringResource(R.string.fcl_ai_rb_adv_more, a.toPercent), actionable = true, episodes = a.signals, reason = moreReason(a.signals)
        )
        is ReboundBrakeAdvisor.Advice.LessBrake -> AdviceView(
            stringResource(R.string.fcl_ai_rb_adv_less, a.toPercent), actionable = true, episodes = a.signals,
            reason = stringResource(R.string.fcl_ai_rb_why_less, a.signals.recent.overshoots, a.signals.recent.episodes)
        )
        is ReboundBrakeAdvisor.Advice.AtMaximum -> AdviceView(
            stringResource(R.string.fcl_ai_rb_adv_at_max, a.maxPercent), actionable = true, episodes = a.signals, reason = moreReason(a.signals)
        )
    }
    val strengthLabel = stringResource(R.string.fcl_ai_slider_strength)
    AdviesKaart(
        stringResource(R.string.fcl_rebound_title), view, stringResource(R.string.fcl_ai_rb_note),
        history = { changesOf(context, listOf(experiment to strengthLabel)) },
        other = OtherChangesInput(context, listOf(experiment))
    )
}

@Composable
private fun moreReason(s: ReboundBrakeAdvisor.Signals) =
    if (s.severeSecondLow) {
        stringResource(R.string.fcl_ai_rb_why_severe, s.lowestSecondLowBg.toFloat())
    } else {
        stringResource(R.string.fcl_ai_rb_why_more, s.recent.secondLows, s.recent.episodes)
    }

private suspend fun loadEpisodes(context: Context, now: Long): List<LowEpisodes.Episode> {
    val from = now - (ReboundBrakeAdvisor.RECENT_DAYS + ReboundBrakeAdvisor.REFERENCE_DAYS + 1) * DAY_MS
    val rows = FCLAnalyzerDatabase.getInstance(context).cycleLogDao()
        .getLowRows(from, now + 60_000L)
        .map { LowBurden.Row(it.timestampMs, it.bg, it.iob) }
    return LowEpisodes.find(rows)
}

/** Advice for the Temp Override preset that is used for meals, for example "Moeilijke maaltijd". */
@Composable
fun OverrideAdviesKaart(context: Context) {
    var sessions by remember { mutableStateOf<List<OverrideAdvisor.Session>?>(null) }
    var nowMs by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        val now = System.currentTimeMillis()
        sessions = withContext(Dispatchers.IO) { loadOverrideSessions(context, now) }
        nowMs = now
    }
    val advice = remember(sessions) { sessions?.let { OverrideAdvisor.evaluate(it, nowMs) } }
    val view: AdviceView = when (val a = advice) {
        null -> AdviceView(stringResource(R.string.fcl_ai_exp_loading))
        is OverrideAdvisor.Advice.NoSessions ->
            AdviceView(stringResource(R.string.fcl_ai_ovr_summary_none), offText = stringResource(R.string.fcl_ai_ovr_none))
        is OverrideAdvisor.Advice.NotEnoughData -> AdviceView(
            stringResource(R.string.fcl_ai_ovr_summary_nodata), sessions = a.signals,
            reason = stringResource(R.string.fcl_ai_ovr_why_nodata, a.signals.recent.sessions, OverrideAdvisor.MIN_SESSIONS)
        )
        is OverrideAdvisor.Advice.Keep -> AdviceView(
            stringResource(R.string.fcl_ai_ovr_adv_keep, a.signals.preset), sessions = a.signals,
            reason = stringResource(R.string.fcl_ai_ovr_why_keep)
        )
        is OverrideAdvisor.Advice.LowerExtra -> AdviceView(
            stringResource(R.string.fcl_ai_ovr_adv_lower_extra, a.signals.preset, a.toExtraU.toFloat()),
            actionable = true, sessions = a.signals, reason = overrideLowReason(a.signals)
        )
        is OverrideAdvisor.Advice.LowerStrength -> AdviceView(
            stringResource(R.string.fcl_ai_ovr_adv_lower_mul, a.signals.preset, OverrideAdvisor.mulPercent(a.toMul)),
            actionable = true, sessions = a.signals, reason = overrideLowReason(a.signals)
        )
        is OverrideAdvisor.Advice.RaiseExtra -> AdviceView(
            stringResource(R.string.fcl_ai_ovr_adv_raise_extra, a.signals.preset, a.toExtraU.toFloat()),
            actionable = true, sessions = a.signals,
            reason = stringResource(R.string.fcl_ai_ovr_why_raise, a.signals.highPeaks, a.signals.recent.sessions)
        )
    }
    AdviesKaart(
        stringResource(R.string.fcl_ai_ovr_title), view, stringResource(R.string.fcl_ai_ovr_note),
        history = { emptyList() }, showHistory = false
    )
}

@Composable
private fun overrideLowReason(s: OverrideAdvisor.Signals) =
    if (s.severeLow) stringResource(R.string.fcl_ai_ovr_why_severe, s.recent.lowestBg.toFloat())
    else stringResource(R.string.fcl_ai_ovr_why_low, s.recent.lows, s.recent.sessions)

private suspend fun loadOverrideSessions(context: Context, now: Long): List<OverrideAdvisor.Session> {
    val from = now - OverrideAdvisor.KEEP_DAYS * DAY_MS
    val db = FCLAnalyzerDatabase.getInstance(context)
    val log = db.tempOverrideLogDao().getSince(from)
    if (log.none { it.active }) return emptyList()
    val byTs = log.associateBy { it.timestampMs }
    val rows = db.cycleLogDao().getOverrideOutcomeRows(from, now + 60_000L).map { c ->
        val o = byTs[c.timestampMs]
        OverrideAdvisor.Row(
            timestampMs = c.timestampMs, bg = c.bg, iob = c.iob, deliveredU = c.realDeliveredBasalU + c.realDeliveredBolusU,
            active = o?.active == true, preset = o?.presetName, effectiveMul = o?.effectiveMul ?: 1.0,
            pendingExtraU = o?.pendingExtraU ?: 0.0, portionU = o?.portionAmountU ?: 0.0,
            remainingMin = if (o?.active == true) o.remainingMinutes else -1
        )
    }
    return OverrideAdvisor.findSessions(rows)
}

// ── Data ──────────────────────────────────────────────────────────────────

/** The meals of the last days with their low BG numbers. */
private class AdvisorData(val meals: List<StoredMeal>, val outcomes: Map<Long, LowBurden.Result>, val nowMs: Long)

/** Days of the cycle log that are read: the 10 recent days and the 28 days of the reference, with some room. */
private const val LOG_DAYS = 42L
private const val DAY_MS = 24L * 60 * 60 * 1000

@Composable
private fun rememberAdvisorData(context: Context): AdvisorData? {
    var data by remember { mutableStateOf<AdvisorData?>(null) }
    LaunchedEffect(Unit) { data = withContext(Dispatchers.IO) { loadAdvisorData(context) } }
    return data
}

private suspend fun loadAdvisorData(context: Context): AdvisorData {
    val now = System.currentTimeMillis()
    val meals = MealTimingStore.load(context).filter { it.startMs >= now - LOG_DAYS * DAY_MS }
    val rows = FCLAnalyzerDatabase.getInstance(context).cycleLogDao()
        .getLowRows(now - LOG_DAYS * DAY_MS, now + 60_000L)
        .map { LowBurden.Row(it.timestampMs, it.bg, it.iob) }
    return AdvisorData(meals, meals.associate { it.peakMs to LowBurden.measure(rows, it.startMs) }, now)
}

private fun knob(context: Context, experiment: Experiment) = AdvisorKnob(
    percent = ExperimentStrengths.percent(context, experiment),
    minPercent = experiment.minPercent,
    maxPercent = experiment.maxPercent,
    stepPercent = experiment.stepPercent
)

// ── The reasons, in plain words ───────────────────────────────────────────

@Composable
private fun noDataReason(s: AdvisorSignals.Signals) = stringResource(
    R.string.fcl_ai_why_nodata, s.recent.meals, AdvisorSignals.MIN_MEALS_RAISE, s.daysSinceChange, AdvisorSignals.MIN_DAYS
)

@Composable
private fun raiseReason(s: AdvisorSignals.Signals) = stringResource(R.string.fcl_ai_why_raise, s.recent.meals)

@Composable
private fun lowReason(s: AdvisorSignals.Signals) =
    if (s.severeLow) stringResource(R.string.fcl_ai_why_severe, s.lowestRecentBg.toFloat())
    else stringResource(R.string.fcl_ai_why_morelow)

@Composable
private fun keepReason(s: AdvisorSignals.Signals) =
    if (s.recentLow) stringResource(R.string.fcl_ai_why_recent_low) else stringResource(R.string.fcl_ai_why_mild_low)

@Composable
private fun noGainReason(s: AdvisorSignals.Signals): String {
    val date = SimpleDateFormat("d MMMM", Locale.getDefault()).format(Date(s.sinceMs))
    return stringResource(R.string.fcl_ai_why_nogain, date, s.recent.medianRise.toFloat(), s.reference.medianRise.toFloat())
}

// ── The card ──────────────────────────────────────────────────────────────

/**
 * What the card shows. [summary] is the line under the title (the advice, or a short state). [actionable] is true when the
 * advice asks the user to do something: then the line is bold. [reason] and [signals] fill the open card; [offText] is shown
 * instead when the slider is off.
 */
private class AdviceView(
    val summary: String,
    val actionable: Boolean = false,
    val signals: AdvisorSignals.Signals? = null,
    val reason: String? = null,
    val offText: String? = null,
    /** The numbers of card 6 (low BG episodes). Used instead of [signals]. */
    val episodes: ReboundBrakeAdvisor.Signals? = null,
    /** The numbers of the override advice (sessions of a preset). Used instead of [signals]. */
    val sessions: OverrideAdvisor.Signals? = null
)

private const val ARROW_OPEN = "▴"
private const val ARROW_CLOSED = "▾"

/** A change of a slider with the name of the slider, for the list at the bottom of the card. */
private class NamedChange(val label: String, val change: ExperimentStrengths.Change)

/** The last 5 changes of the sliders (the newest first). With two sliders they are mixed by time. */
private fun changesOf(context: Context, sliders: List<Pair<Experiment, String>>): List<NamedChange> =
    sliders.flatMap { (experiment, label) -> ExperimentStrengths.history(context, experiment).map { NamedChange(label, it) } }
        .sortedByDescending { it.change.atMs }
        .take(HISTORY_LINES)

private const val HISTORY_LINES = 5

/** Closed, the card is a bit narrower and lines up on the right with the card above it. Open, it has the full width. */
private val CLOSED_INDENT = 14.dp

/** What is needed to list the other changes since the start of the recent period: the sliders of this card are left out. */
private class OtherChangesInput(val context: Context, val own: List<Experiment>)

/** A line under the numbers: other sliders and Learner approvals since the recent period began. They can disturb the comparison. */
@Composable
private fun OtherChangesLine(input: OtherChangesInput?, sinceMs: Long?, muted: Color) {
    if (input == null || sinceMs == null) return
    val sliders = Experiment.entries.count {
        it.fixedPercent == null && it !in input.own && (ExperimentStrengths.changedAtMs(input.context, it) ?: 0L) >= sinceMs
    }
    val learner = FclLearnerPendingProposal.approvalsSince(input.context, sinceMs)
    val date = SimpleDateFormat("d MMMM", Locale.getDefault()).format(Date(sinceMs))
    val text = if (sliders == 0 && learner == 0) stringResource(R.string.fcl_ai_other_none, date)
    else stringResource(R.string.fcl_ai_other_changes, date, sliders, learner)
    Text(text, style = MaterialTheme.typography.labelSmall, color = muted)
}

@Composable
private fun AdviesKaart(
    title: String, view: AdviceView, note: String, history: () -> List<NamedChange>, showHistory: Boolean = true,
    other: OtherChangesInput? = null
) {
    var expanded by rememberSaveable("advies:$title") { mutableStateOf(false) }
    val muted = mutedColor()
    val indent: Dp by animateDpAsState(if (expanded) 0.dp else CLOSED_INDENT, label = "adviceIndent")
    Card(
        modifier = Modifier.fillMaxWidth().padding(start = indent),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { expanded = !expanded }) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.fcl_ai_advice_label), style = MaterialTheme.typography.labelSmall, color = muted)
                    Text(
                        view.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (view.actionable) FontWeight.Bold else FontWeight.Normal
                    )
                }
                Text(
                    if (expanded) ARROW_OPEN else ARROW_CLOSED,
                    modifier = Modifier.clickable { expanded = !expanded }.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                    style = MaterialTheme.typography.titleMedium,
                    color = muted
                )
            }
            if (expanded) {
                AdviceDetails(view, note, muted, other)
                if (showHistory) HistoryList(history(), muted)
            }
        }
    }
}

@Composable
private fun mutedColor(): Color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.75f)

@Composable
private fun ColumnScope.AdviceDetails(view: AdviceView, note: String, muted: Color, other: OtherChangesInput?) {
    val signals = view.signals
    val reason = view.reason
    val episodes = view.episodes
    val sessions = view.sessions
    if (sessions != null && reason != null) {
        Text(stringResource(R.string.fcl_ai_label_why), style = MaterialTheme.typography.labelMedium, color = muted)
        Text(reason, style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(R.string.fcl_ai_ovr_settings, sessions.extraU.toFloat(), OverrideAdvisor.mulPercent(sessions.mul)),
            style = MaterialTheme.typography.labelSmall, color = muted
        )
        Text(stringResource(R.string.fcl_ai_label_numbers), style = MaterialTheme.typography.labelMedium, color = muted)
        SessionsTable(sessions, muted)
        Text(note, style = MaterialTheme.typography.labelSmall, color = muted)
        return
    }
    if (episodes != null && reason != null) {
        Text(stringResource(R.string.fcl_ai_label_why), style = MaterialTheme.typography.labelMedium, color = muted)
        Text(reason, style = MaterialTheme.typography.bodyMedium)
        if (!episodes.changeKnown) {
            Text(stringResource(R.string.fcl_ai_why_unknown_change_rb), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        Text(stringResource(R.string.fcl_ai_label_numbers), style = MaterialTheme.typography.labelMedium, color = muted)
        EpisodesTable(episodes, muted)
        OtherChangesLine(other, episodes.sinceMs, muted)
        Text(note, style = MaterialTheme.typography.labelSmall, color = muted)
        return
    }
    if (signals == null || reason == null) {
        view.offText?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        return
    }
    Text(stringResource(R.string.fcl_ai_label_why), style = MaterialTheme.typography.labelMedium, color = muted)
    Text(reason, style = MaterialTheme.typography.bodyMedium)
    if (!signals.changeKnown) {
        Text(stringResource(R.string.fcl_ai_why_unknown_change), style = MaterialTheme.typography.labelSmall, color = muted)
    }
    Text(stringResource(R.string.fcl_ai_label_numbers), style = MaterialTheme.typography.labelMedium, color = muted)
    NumbersTable(signals, muted)
    OtherChangesLine(other, signals.sinceMs, muted)
    Text(note, style = MaterialTheme.typography.labelSmall, color = muted)
}

/** The last changes of the sliders, with date and time. */
@Composable
private fun ColumnScope.HistoryList(changes: List<NamedChange>, muted: Color) {
    Text(stringResource(R.string.fcl_ai_history_title), style = MaterialTheme.typography.labelMedium, color = muted)
    if (changes.isEmpty()) {
        Text(stringResource(R.string.fcl_ai_history_none), style = MaterialTheme.typography.bodySmall)
        return
    }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    changes.forEach { c ->
        val time = format.format(Date(c.change.atMs))
        val text = if (c.change.fromPercent < 0) {
            stringResource(R.string.fcl_ai_history_line_now, time, c.label, c.change.toPercent)
        } else {
            stringResource(R.string.fcl_ai_history_line, time, c.label, c.change.fromPercent, c.change.toPercent)
        }
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NumbersTable(s: AdvisorSignals.Signals, muted: Color) {
    TableRow("", stringResource(R.string.fcl_ai_col_recent), stringResource(R.string.fcl_ai_col_reference), bold = true)
    TableRow(
        stringResource(R.string.fcl_ai_row_meals),
        stringResource(R.string.fcl_ai_value_count, s.recent.meals), stringResource(R.string.fcl_ai_value_count, s.reference.meals)
    )
    TableRow(stringResource(R.string.fcl_ai_row_low), lowMealsText(s.recent), lowMealsText(s.reference))
    TableRow(stringResource(R.string.fcl_ai_row_lowest), valueText(s.recent, s.recent.lowestBg), valueText(s.reference, s.reference.lowestBg))
    TableRow(stringResource(R.string.fcl_ai_row_rise), valueText(s.recent, s.recent.medianRise), valueText(s.reference, s.reference.medianRise))
    Text(stringResource(R.string.fcl_ai_table_period), style = MaterialTheme.typography.labelSmall, color = muted)
}

@Composable
private fun EpisodesTable(s: ReboundBrakeAdvisor.Signals, muted: Color) {
    TableRow("", stringResource(R.string.fcl_ai_col_recent), stringResource(R.string.fcl_ai_col_reference_rb), bold = true)
    TableRow(
        stringResource(R.string.fcl_ai_rb_row_episodes),
        stringResource(R.string.fcl_ai_value_count, s.recent.episodes), stringResource(R.string.fcl_ai_value_count, s.reference.episodes)
    )
    TableRow(stringResource(R.string.fcl_ai_rb_row_second), secondLowText(s.recent), secondLowText(s.reference))
    TableRow(stringResource(R.string.fcl_ai_rb_row_overshoot), overshootText(s.recent), overshootText(s.reference))
    TableRow(stringResource(R.string.fcl_ai_rb_row_high), minutesText(s.recent), minutesText(s.reference))
    TableRow(stringResource(R.string.fcl_ai_rb_row_max), episodeValue(s.recent, s.recent.meanMaxBg), episodeValue(s.reference, s.reference.meanMaxBg))
    TableRow(stringResource(R.string.fcl_ai_rb_row_lowest), episodeValue(s.recent, s.recent.lowestBg), episodeValue(s.reference, s.reference.lowestBg))
    Text(stringResource(R.string.fcl_ai_rb_table_period), style = MaterialTheme.typography.labelSmall, color = muted)
}

@Composable
private fun SessionsTable(s: OverrideAdvisor.Signals, muted: Color) {
    TableRow("", stringResource(R.string.fcl_ai_ovr_col_recent), stringResource(R.string.fcl_ai_ovr_col_reference), bold = true)
    TableRow(
        stringResource(R.string.fcl_ai_ovr_row_sessions),
        stringResource(R.string.fcl_ai_value_count, s.recent.sessions), stringResource(R.string.fcl_ai_value_count, s.reference.sessions)
    )
    TableRow(stringResource(R.string.fcl_ai_ovr_row_low), sessionLowText(s.recent), sessionLowText(s.reference))
    TableRow(stringResource(R.string.fcl_ai_ovr_row_lowest), sessionBg(s.recent, s.recent.lowestBg), sessionBg(s.reference, s.reference.lowestBg))
    TableRow(stringResource(R.string.fcl_ai_ovr_row_peak), sessionBg(s.recent, s.recent.meanPeakBg), sessionBg(s.reference, s.reference.meanPeakBg))
    TableRow(stringResource(R.string.fcl_ai_ovr_row_insulin), sessionUnits(s.recent), sessionUnits(s.reference))
    Text(stringResource(R.string.fcl_ai_ovr_table_period), style = MaterialTheme.typography.labelSmall, color = muted)
}

@Composable
private fun sessionLowText(stats: OverrideAdvisor.Stats): String =
    if (stats.sessions == 0) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_of, stats.lows, stats.sessions)

@Composable
private fun sessionBg(stats: OverrideAdvisor.Stats, value: Double): String =
    if (stats.sessions == 0 || value.isNaN()) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_mmol, value.toFloat())

@Composable
private fun sessionUnits(stats: OverrideAdvisor.Stats): String =
    if (stats.sessions == 0) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_ovr_value_units, stats.meanDeliveredU.toFloat())

@Composable
private fun secondLowText(stats: ReboundBrakeAdvisor.Stats): String =
    if (stats.episodes == 0) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_of, stats.secondLows, stats.episodes)

@Composable
private fun overshootText(stats: ReboundBrakeAdvisor.Stats): String =
    if (stats.episodes == 0) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_of, stats.overshoots, stats.episodes)

@Composable
private fun minutesText(stats: ReboundBrakeAdvisor.Stats): String =
    if (stats.episodes == 0) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_rb_value_minutes, stats.meanMinutesHigh.roundToInt())

@Composable
private fun episodeValue(stats: ReboundBrakeAdvisor.Stats, value: Double): String =
    if (stats.episodes == 0 || value.isNaN()) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_mmol, value.toFloat())

@Composable
private fun lowMealsText(stats: AdvisorStats): String =
    if (stats.meals == 0) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_of, stats.lowMeals, stats.meals)

/** A BG value with its unit, or a dash when there are no meals or no value. */
@Composable
private fun valueText(stats: AdvisorStats, value: Double): String =
    if (stats.meals == 0 || value.isNaN()) stringResource(R.string.fcl_ai_value_none)
    else stringResource(R.string.fcl_ai_value_mmol, value.toFloat())

@Composable
private fun TableRow(label: String, recent: String, reference: String, bold: Boolean = false) {
    val weight = if (bold) FontWeight.SemiBold else FontWeight.Normal
    Row(Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1.4f), style = MaterialTheme.typography.bodySmall, fontWeight = weight)
        Text(recent, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontWeight = weight)
        Text(reference, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontWeight = weight)
    }
}
