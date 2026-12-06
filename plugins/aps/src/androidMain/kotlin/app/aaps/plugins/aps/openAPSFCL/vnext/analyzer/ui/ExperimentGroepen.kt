package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ui

import android.content.Context
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.aaps.plugins.aps.R
import app.aaps.plugins.aps.openAPSFCL.vnext.DowntrendPass
import app.aaps.plugins.aps.openAPSFCL.vnext.DowntrendPassLog
import app.aaps.plugins.aps.openAPSFCL.vnext.EarlyExperimentWeights
import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths
import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths.Experiment
import app.aaps.plugins.aps.openAPSFCL.vnext.InsulinBudget
import app.aaps.plugins.aps.openAPSFCL.vnext.IobRelativeLog
import app.aaps.plugins.aps.openAPSFCL.vnext.NewMealPayback
import app.aaps.plugins.aps.openAPSFCL.vnext.NightPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.ReboundBrake
import kotlin.math.roundToInt

/**
 * The tab "Experimenteel" has three group cards (16/11/2026). Each group does one kind of thing, and has one to three
 * strength sliders. Change one slider at a time inside a group. The strength logic is the same as before
 * ([ExperimentStrengths]): 0 = off (the default), raising needs the PIN.
 *
 *  1. Start of the meal: more insulin in the first 30 minutes ([Experiment.T1_BOOST]).
 *  2. During the rise: looser brakes ([Experiment.IOB_RELAX], [Experiment.DOWNTREND_PASS]).
 *  3. Extra careful: less insulin ([Experiment.REBOUND_BRAKE]).
 *
 * Since 3/12/2026 [Experiment.SLOW_RISE], [Experiment.EARLY_ALERT] and [Experiment.COVER_DECAY] have a fixed strength in
 * the code (no card), and the experiment for fast meals was removed.
 */

/** Group card: [content] gets a function to call after a strength was changed, so the header can count the active sliders. */
@Composable
private fun GroepKaart(
    titleRes: Int,
    introRes: Int,
    hintRes: Int,
    experiments: List<Experiment>,
    content: @Composable ColumnScope.(onChange: () -> Unit) -> Unit
) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val active = remember(version) { experiments.count { ExperimentStrengths.percent(context, it) > 0 } }
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    ExperimentKaart(
        title = stringResource(titleRes),
        badge = stringResource(if (active > 0) R.string.fcl_card_adjusts else R.string.fcl_card_signals),
        extraLine = stringResource(R.string.fcl_group_state, active, experiments.size)
    ) {
        Text(stringResource(introRes), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(hintRes), style = MaterialTheme.typography.labelSmall, color = headColor)
        Text(stringResource(R.string.fcl_strength_scale), style = MaterialTheme.typography.labelSmall, color = headColor)
        content { version++ }
    }
}

/** Group 1: the start of the meal. */
@Composable
fun GroepMaaltijdStartKaart(context: Context) {
    GroepKaart(
        R.string.fcl_group_start_title, R.string.fcl_group_start_intro, R.string.fcl_group_start_hint,
        listOf(Experiment.T1_BOOST)
    ) { onChange ->
        T1Sectie(context, onChange)
    }
}

/** Group 2: looser brakes during the rise. */
@Composable
fun GroepRemmenLosserKaart(context: Context) {
    GroepKaart(
        R.string.fcl_group_loosen_title, R.string.fcl_group_loosen_intro, R.string.fcl_group_loosen_hint,
        listOf(Experiment.IOB_RELAX, Experiment.DOWNTREND_PASS)
    ) { onChange ->
        IobRelaxSectie(context, onChange)
        DowntrendSectie(context, onChange)
    }
}

/** Group 3: extra careful, less insulin. */
@Composable
fun GroepVoorzichtigKaart(context: Context) {
    GroepKaart(
        R.string.fcl_group_careful_title, R.string.fcl_group_careful_intro, R.string.fcl_group_careful_hint,
        listOf(Experiment.REBOUND_BRAKE)
    ) { onChange ->
        ReboundSectie(context, onChange)
    }
}

/**
 * The card "Eerder gegeven insuline terugnemen" (3/12/2026): the extra share (0 to 50 percent, default 15) that is
 * taken back after the gradual new-meal reset gave an advance. See [NewMealPayback]. The advance itself is always
 * paid back one to one, the slider is only the extra.
 */
@Composable
fun NewMealPaybackKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.NEWMEAL_PAYBACK)) }
    val events = remember { NewMealPayback.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_payback_title),
        badge = stringResource(R.string.fcl_card_adjusts),
        extraLine = stringResource(R.string.fcl_payback_state, strength)
    ) {
        Text(stringResource(R.string.fcl_payback_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_payback_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.NEWMEAL_PAYBACK, strength, { strength = it },
            R.string.fcl_payback_title, R.string.fcl_payback_slider_intro, R.string.fcl_payback_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_payback_effect, 1.0 + strength / 100.0), style = MaterialTheme.typography.bodySmall)
            }
        ) {
            val advances = events.filter { it.advanceU > 0.005 }
            if (advances.isEmpty() && events.none { it.paybackU > 0.005 }) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.fcl_payback_results, STRENGTH_WINDOW_DAYS, advances.size,
                                    advances.sumOf { it.advanceU }.toFloat(), events.sumOf { it.paybackU }.toFloat()),
                     style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * The card "Nacht: hangende BG sneller laten zakken" (4/12/2026): at night the TAPER CLAMP ceiling goes up a little when the
 * BG hangs above target. The slider is the largest share (0 to 25 percent) of the gap that may be released. The card also
 * learns a quality (0.3 to 1.0) itself. See [NightPlateau].
 */
@Composable
fun NightPlateauKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.NIGHT_PLATEAU)) }
    val quality = remember { NightPlateau.quality(context) }
    val events = remember { NightPlateau.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_nightplateau_title),
        badge = stringResource(R.string.fcl_card_adjusts),
        extraLine = stringResource(R.string.fcl_nightplateau_state, strength, (quality * 100).roundToInt())
    ) {
        Text(stringResource(R.string.fcl_nightplateau_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_nightplateau_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.NIGHT_PLATEAU, strength, { strength = it },
            R.string.fcl_nightplateau_title, R.string.fcl_nightplateau_slider_intro, R.string.fcl_nightplateau_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_nightplateau_effect, (strength * quality).roundToInt()), style = MaterialTheme.typography.bodySmall)
            }
        ) {
            val released = events.filter { it.releasedU > 0.005 }
            if (released.isEmpty()) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.fcl_nightplateau_results, STRENGTH_WINDOW_DAYS, released.size,
                                    released.sumOf { it.releasedU }.toFloat()),
                     style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun sinceMs(): Long = System.currentTimeMillis() - STRENGTH_WINDOW_DAYS * 86_400_000L

@Composable
private fun T1Sectie(context: Context, onChange: () -> Unit) {
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.T1_BOOST)) }
    StrengthSectie(
        context, Experiment.T1_BOOST, strength, { strength = it; onChange() },
        R.string.fcl_t1_title, R.string.fcl_t1_intro, R.string.fcl_t1_note,
        belowSlider = {
            val bonus = EarlyExperimentWeights.BONUS_AT_100 * strength
            Text(stringResource(R.string.fcl_t1_effect, bonus.toFloat()), style = MaterialTheme.typography.bodySmall)
        }
    )
}

@Composable
private fun IobRelaxSectie(context: Context, onChange: () -> Unit) {
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.IOB_RELAX)) }
    val loosened = remember {
        IobRelativeLog.loadEvents(context).count {
            it.timestampMs >= sinceMs() && it.relaxWeight > 0.01 && !it.factorOriginal.isNaN() && it.factorRel > it.factorOriginal
        }
    }
    val hasReference = remember { !InsulinBudget.reference(context).isNaN() }
    StrengthSectie(
        context, Experiment.IOB_RELAX, strength, { strength = it; onChange() },
        R.string.fcl_iobrelax_title, R.string.fcl_iobrelax_intro, R.string.fcl_iobrelax_note,
        belowSlider = {
            if (!hasReference) {
                Text(stringResource(R.string.fcl_iobrelax_no_reference), style = MaterialTheme.typography.bodySmall,
                     color = MaterialTheme.colorScheme.error)
            }
        }
    ) {
        if (loosened == 0) {
            Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(stringResource(R.string.fcl_iobrelax_results, STRENGTH_WINDOW_DAYS, loosened), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun DowntrendSectie(context: Context, onChange: () -> Unit) {
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.DOWNTREND_PASS)) }
    val events = remember { DowntrendPassLog.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    StrengthSectie(
        context, Experiment.DOWNTREND_PASS, strength, { strength = it; onChange() },
        R.string.fcl_downpass_title, R.string.fcl_downpass_intro, R.string.fcl_downpass_note,
        belowSlider = {
            val maxPass = DowntrendPass.maxPass(strength / 100.0) * 100.0
            Text(stringResource(R.string.fcl_downpass_effect, maxPass.toInt()), style = MaterialTheme.typography.bodySmall)
        }
    ) {
        if (events.isEmpty()) {
            Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(stringResource(R.string.fcl_downpass_results, STRENGTH_WINDOW_DAYS, events.size, events.sumOf { it.doseU }.toFloat()),
                 style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ReboundSectie(context: Context, onChange: () -> Unit) {
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.REBOUND_BRAKE)) }
    val events = remember { ReboundBrake.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    StrengthSectie(
        context, Experiment.REBOUND_BRAKE, strength, { strength = it; onChange() },
        R.string.fcl_rebound_title, R.string.fcl_rebound_intro, R.string.fcl_rebound_note,
        belowSlider = {
            val maxCut = ReboundBrake.maxCut(strength / 100.0) * 100.0
            Text(stringResource(R.string.fcl_rebound_effect, maxCut.roundToInt()), style = MaterialTheme.typography.bodySmall)
        }
    ) {
        if (events.isEmpty()) {
            Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(stringResource(R.string.fcl_rebound_results, STRENGTH_WINDOW_DAYS, events.size, events.sumOf { it.cutU }.toFloat()),
                 style = MaterialTheme.typography.bodySmall)
        }
    }
}
