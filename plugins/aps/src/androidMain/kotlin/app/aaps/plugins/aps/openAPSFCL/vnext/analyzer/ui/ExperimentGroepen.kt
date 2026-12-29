package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.aaps.plugins.aps.R
import app.aaps.plugins.aps.openAPSFCL.vnext.BigMealBolus
import app.aaps.plugins.aps.openAPSFCL.vnext.BigRiseRelax
import app.aaps.plugins.aps.openAPSFCL.vnext.CoverDecay
import app.aaps.plugins.aps.openAPSFCL.vnext.DayPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.EarlyExperimentWeights
import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths
import app.aaps.plugins.aps.openAPSFCL.vnext.ExperimentStrengths.Experiment
import app.aaps.plugins.aps.openAPSFCL.vnext.FirstCommitExtra
import app.aaps.plugins.aps.openAPSFCL.vnext.LatePot
import app.aaps.plugins.aps.openAPSFCL.vnext.NightPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.ReboundBrake
import app.aaps.plugins.aps.openAPSFCL.vnext.RiseWithoutDose
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.MealTimingStore
import kotlin.math.roundToInt

/**
 * The tab "Experimenteel" is split in four categories (8/12/2026). Every card, now and in the future, belongs to exactly
 * one of them:
 *
 *  1. Maaltijd starten: the early insulin of a meal, earlier or smaller ([Experiment.T1_BOOST], [Experiment.BIG_RISE_RELAX],
 *     [Experiment.FIRST_COMMIT_EXTRA], [Experiment.PEAK_RISE]).
 *  2. BG hangt boven target: the BG stays too high ([Experiment.NIGHT_PLATEAU]). The part for a slowly falling BG
 *     ([Experiment.DOWNTREND_PASS]) is fixed in the code and has no card.
 *  3. Veiligheid na een lage BG: less insulin after a low ([Experiment.REBOUND_BRAKE]).
 *  4. Alleen kijken: measurements that change nothing (the insulin timing card).
 *
 * Life of a card: it starts as an experiment with a slider. When it works for both users it goes into the algorithm
 * with a fixed or self-learning strength and the card goes away. When it has no effect it is removed. Fixed since
 * 3/12/2026: [Experiment.SLOW_RISE], [Experiment.EARLY_ALERT], [Experiment.COVER_DECAY]. Fixed since 8/12/2026:
 * [Experiment.DOWNTREND_PASS], [Experiment.NEWMEAL_PAYBACK], and [Experiment.IOB_RELAX] (off).
 *
 * The strength logic is the same as before ([ExperimentStrengths]): 0 = off, raising needs the PIN.
 * Texts on the cards are plain language: no names of internal parts or settings.
 */

/** Header of a category: a title and one line that says what the cards below it are for. */
@Composable
fun CategorieKop(titleRes: Int, introRes: Int) {
    Column {
        Text(
            stringResource(titleRes), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(stringResource(introRes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Category 1: the start of the meal. */
@Composable
fun MaaltijdStartKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.T1_BOOST)) }
    ExperimentKaart(
        title = stringResource(R.string.fcl_t1_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_t1_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_t1_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.T1_BOOST, strength, { strength = it },
            R.string.fcl_t1_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false,
            belowSlider = {
                val bonus = EarlyExperimentWeights.BONUS_AT_100 * strength
                Text(stringResource(R.string.fcl_t1_effect, bonus.toFloat()), style = MaterialTheme.typography.bodySmall)
            }
        )
    }
}

/** Category 1: looser brakes on a big, fast rise. See [BigRiseRelax]. */
@Composable
fun GroteStijgingKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.BIG_RISE_RELAX)) }
    ExperimentKaart(
        title = stringResource(R.string.fcl_bigrise_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_bigrise_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_bigrise_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.BIG_RISE_RELAX, strength, { strength = it },
            R.string.fcl_bigrise_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false,
            belowSlider = {
                val giveBack = BigRiseRelax.MAX_GIVE_BACK * strength.coerceAtMost(100)
                Text(stringResource(R.string.fcl_bigrise_effect, giveBack.roundToInt()), style = MaterialTheme.typography.bodySmall)
            }
        )
    }
}

/** Category 1: the floor under the peak prediction follows the rise. See [PeakRiseEstimate]. */
@Composable
fun PiekVoorspellingKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.PEAK_RISE)) }
    ExperimentKaart(
        title = stringResource(R.string.fcl_peakrise_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_peakrise_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_peakrise_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.PEAK_RISE, strength, { strength = it },
            R.string.fcl_peakrise_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false
        )
    }
}

/**
 * Category 1: the predicted peak is lifted early in a meal that is already running big (0 to 100 percent). See [BigMealEarlyPeak].
 */
/**
 * Category 1: a pool of extra insulin for a meal that is already running big, released by the rule of the override
 * (0 to 100 percent of the max SMB, and 0 to 100 percent release speed). See [BigMealBolus].
 */
@Composable
fun GroteMaaltijdBolusKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var pool by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.BIG_MEAL_POOL)) }
    var release by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.BIG_MEAL_RELEASE)) }
    val events = remember { BigMealBolus.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_bigmealbolus_title),
        badge = stringResource(if (pool > 0 && release > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, pool)
    ) {
        Text(stringResource(R.string.fcl_bigmealbolus_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_bigmealbolus_pool), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_bigmealbolus_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.BIG_MEAL_POOL, pool, { pool = it },
            R.string.fcl_bigmealbolus_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false,
            chooseRes = R.string.fcl_bigmealbolus_choose_pool,
            belowSlider = {
                StrengthSectie(
                    context, Experiment.BIG_MEAL_RELEASE, release, { release = it },
                    R.string.fcl_bigmealbolus_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
                    showTitle = false,
                    chooseRes = R.string.fcl_bigmealbolus_choose_release,
                    results = {
                        if (events.isEmpty()) {
                            Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text(
                                stringResource(
                                    R.string.fcl_bigmealbolus_results, STRENGTH_WINDOW_DAYS, events.size,
                                    events.sumOf { it.givenU }.toFloat(),
                                    events.sumOf { it.askedU - it.givenU }.toFloat()
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                )
            }
        )
    }
}

/**
 * Card 13: fades out the split that holds a part of an early dose back while the meal is still uncertain. At 0 percent
 * nothing changes, at 100 percent the whole dose is given at once. See computePreReserveSplit in FCLvNext.kt.
 */
@Composable
fun VroegAchterhoudenKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.PRE_RESERVE_RELAX)) }
    ExperimentKaart(
        title = stringResource(R.string.fcl_prereserve_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_prereserve_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_prereserve_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.PRE_RESERVE_RELAX, strength, { strength = it },
            R.string.fcl_prereserve_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false,
            chooseRes = R.string.fcl_prereserve_choose
        )
    }
}

@Composable
fun GroteMaaltijdKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.BIG_MEAL_PEAK)) }
    ExperimentKaart(
        title = stringResource(R.string.fcl_bigmeal_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_bigmeal_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_bigmeal_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.BIG_MEAL_PEAK, strength, { strength = it },
            R.string.fcl_bigmeal_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false
        )
    }
}

/**
 * Category 1: the first commit of a meal gets a fixed extra dose (a share of the max SMB, 0 to 50 percent). Half of the extra
 * dose is taken back from the next doses. See [FirstCommitExtra].
 */
@Composable
fun EersteCommitKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.FIRST_COMMIT_EXTRA)) }
    var payback by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.FIRST_COMMIT_PAYBACK)) }
    val events = remember { FirstCommitExtra.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_firstextra_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_firstextra_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_firstextra_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.FIRST_COMMIT_EXTRA, strength, { strength = it },
            R.string.fcl_firstextra_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_firstextra_effect, strength), style = MaterialTheme.typography.bodySmall)
                StrengthSectie(
                    context, Experiment.FIRST_COMMIT_PAYBACK, payback, { payback = it },
                    R.string.fcl_firstextra_title, R.string.fcl_firstpay_intro, R.string.fcl_firstpay_note,
                    showTitle = false,
                    chooseRes = R.string.fcl_firstpay_choose,
                    belowSlider = {
                        Text(
                            stringResource(R.string.fcl_firstpay_effect, payback, strength * (100 - payback) / 100),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                )
            }
        ) {
            val given = events.filter { it.extraU > FirstCommitExtra.MIN_STORE_U }
            if (given.isEmpty()) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    stringResource(
                        R.string.fcl_firstextra_results, STRENGTH_WINDOW_DAYS, given.size, given.sumOf { it.extraU }.toFloat(),
                        events.sumOf { it.paybackU }.toFloat()
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

/**
 * Category 2: the BG stays above target at night. The slider is the largest share (0 to 25 percent) of the insulin that
 * was held back that may be released. The card also learns a trust level (0.3 to 1.0) itself. See [NightPlateau].
 */
@Composable
fun NightPlateauKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.NIGHT_PLATEAU)) }
    val quality = remember { NightPlateau.quality(context) }
    val events = remember { NightPlateau.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_nightplateau_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_nightplateau_state, strength, (quality * 100).roundToInt())
    ) {
        Text(stringResource(R.string.fcl_nightplateau_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_nightplateau_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.NIGHT_PLATEAU, strength, { strength = it },
            R.string.fcl_nightplateau_title, R.string.fcl_nightplateau_slider_intro, R.string.fcl_nightplateau_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_nightplateau_effect, (strength * NightPlateau.MAX_SHARE * quality).roundToInt()), style = MaterialTheme.typography.bodySmall)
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

/** Category 2: the BG hangs above target by day. The slider is how much of the dose that passes the brakes is added again. See [DayPlateau]. */
@Composable
fun DayPlateauKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.DAY_PLATEAU)) }
    val events = remember { DayPlateau.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_dayplateau_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_dayplateau_state, strength)
    ) {
        Text(stringResource(R.string.fcl_dayplateau_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_dayplateau_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.DAY_PLATEAU, strength, { strength = it },
            R.string.fcl_dayplateau_title, R.string.fcl_dayplateau_slider_intro, R.string.fcl_dayplateau_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_dayplateau_effect, strength), style = MaterialTheme.typography.bodySmall)
            }
        ) {
            if (events.isEmpty()) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.fcl_dayplateau_results, STRENGTH_WINDOW_DAYS, events.size,
                                    events.sumOf { it.extraU }.toFloat()),
                     style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * Card 11: the late-commit decay follows the IOB cover instead of the commit count. The slider is how much of the
 * decay comes from the cover: 0 is the old behaviour, 100 is the cover alone. See [CoverDecay].
 */
@Composable
fun CoverDecayKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.COVER_DECAY)) }
    val events = remember { CoverDecay.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_coverdecay_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_coverdecay_state, strength)
    ) {
        Text(stringResource(R.string.fcl_coverdecay_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_coverdecay_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.COVER_DECAY, strength, { strength = it },
            R.string.fcl_coverdecay_title, R.string.fcl_coverdecay_slider_intro, R.string.fcl_coverdecay_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_coverdecay_effect, strength), style = MaterialTheme.typography.bodySmall)
            }
        ) {
            if (events.isEmpty()) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.fcl_coverdecay_results, STRENGTH_WINDOW_DAYS, events.size,
                                    events.sumOf { it.deltaU }.toFloat()),
                     style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * Card 10: the BG climbs hard while almost nothing comes out. The slider is how much of max SMB may be added per
 * cycle. See [RiseWithoutDose].
 */
@Composable
fun RiseWithoutDoseKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.RISE_WITHOUT_DOSE)) }
    val events = remember { RiseWithoutDose.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_risenodose_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_risenodose_state, strength)
    ) {
        Text(stringResource(R.string.fcl_risenodose_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_risenodose_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.RISE_WITHOUT_DOSE, strength, { strength = it },
            R.string.fcl_risenodose_title, R.string.fcl_risenodose_slider_intro, R.string.fcl_risenodose_slider_note,
            showTitle = false,
            belowSlider = {
                Text(stringResource(R.string.fcl_risenodose_effect, strength), style = MaterialTheme.typography.bodySmall)
            }
        ) {
            if (events.isEmpty()) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.fcl_risenodose_results, STRENGTH_WINDOW_DAYS, events.size,
                                    events.sumOf { it.extraU }.toFloat()),
                     style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * Card 9: less insulin late in a meal (from 2 hours after the start) when the meal already had about as much insulin as a usual
 * meal. The slider is 0 (off) to 100 percent (strongest brake). See [LatePot].
 */
@Composable
fun LatePotKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.LATE_POT)) }
    val events = remember { LatePot.loadEvents(context).filter { it.timestampMs >= sinceMs() && it.cutU > LatePot.MIN_STORE_U } }
    val usual = remember {
        try {
            LatePot.usualFrom(MealTimingStore.load(context), System.currentTimeMillis())
        } catch (_: Exception) {
            null
        }
    }
    ExperimentKaart(
        title = stringResource(R.string.fcl_latepot_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_latepot_state, strength)
    ) {
        Text(stringResource(R.string.fcl_latepot_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_latepot_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        if (usual != null) {
            Text(
                stringResource(R.string.fcl_latepot_usual, usual.meals, usual.riseMmol.toFloat(), usual.uPerMmol.toFloat()),
                style = MaterialTheme.typography.labelSmall, color = headColor
            )
        } else {
            Text(stringResource(R.string.fcl_latepot_usual_none, LatePot.MIN_MEALS), style = MaterialTheme.typography.labelSmall, color = headColor)
        }
        StrengthSectie(
            context, Experiment.LATE_POT, strength, { strength = it },
            R.string.fcl_latepot_title, R.string.fcl_latepot_slider_intro, R.string.fcl_latepot_slider_note,
            showTitle = false,
            belowSlider = {
                if (strength > 0) {
                    val share = (LatePot.potShare(strength) * 100.0).roundToInt()
                    Text(stringResource(R.string.fcl_latepot_effect, strength, share), style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(stringResource(R.string.fcl_latepot_effect_off), style = MaterialTheme.typography.bodySmall)
                }
            }
        ) {
            if (events.isEmpty()) {
                Text(stringResource(R.string.fcl_strength_results_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.fcl_latepot_results, STRENGTH_WINDOW_DAYS, events.size, events.sumOf { it.cutU }.toFloat()),
                     style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Category 3: safety after a low BG. */
@Composable
fun NaLageBgKaart(context: Context) {
    val headColor = MaterialTheme.colorScheme.onSurfaceVariant
    var strength by remember { mutableIntStateOf(ExperimentStrengths.percent(context, Experiment.REBOUND_BRAKE)) }
    val events = remember { ReboundBrake.loadEvents(context).filter { it.timestampMs >= sinceMs() } }
    ExperimentKaart(
        title = stringResource(R.string.fcl_rebound_title),
        badge = stringResource(if (strength > 0) R.string.fcl_card_adjusts else R.string.fcl_card_off),
        extraLine = stringResource(R.string.fcl_strength_state, strength)
    ) {
        Text(stringResource(R.string.fcl_rebound_intro), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.fcl_rebound_note), style = MaterialTheme.typography.labelSmall, color = headColor)
        StrengthSectie(
            context, Experiment.REBOUND_BRAKE, strength, { strength = it },
            R.string.fcl_rebound_title, R.string.fcl_strength_slider_intro, R.string.fcl_strength_slider_note,
            showTitle = false,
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
}

private fun sinceMs(): Long = System.currentTimeMillis() - STRENGTH_WINDOW_DAYS * 86_400_000L
