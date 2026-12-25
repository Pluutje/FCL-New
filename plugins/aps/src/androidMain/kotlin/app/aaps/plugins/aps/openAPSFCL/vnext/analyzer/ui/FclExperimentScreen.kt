package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.aaps.plugins.aps.R

/**
 * Experimenteel-tabblad: alle proeven en metingen op één plek, in vier vaste categorieën (zie ExperimentGroepen.kt).
 * Elke kaart hoort bij precies één categorie. Elke kaart zegt zelf of hij de dosering aanpast of alleen signaleert.
 * Een nieuwe kaart komt altijd in een van deze categorieën.
 */
@Composable
fun FclExperimentScreen() {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CategorieKop(R.string.fcl_cat_start_title, R.string.fcl_cat_start_intro)
        MaaltijdStartKaart(context)
        MaaltijdStartAdviesKaart(context)
        GroteStijgingKaart(context)
        PiekVoorspellingKaart(context)
        GroteMaaltijdKaart(context)
        GroteMaaltijdBolusKaart(context)
        EersteCommitKaart(context)
        EersteCommitAdviesKaart(context)

        CategorieKop(R.string.fcl_cat_hang_title, R.string.fcl_cat_hang_intro)
        NightPlateauKaart(context)
        DayPlateauKaart(context)
        RiseWithoutDoseKaart(context)
        CoverDecayKaart(context)

        CategorieKop(R.string.fcl_cat_late_title, R.string.fcl_cat_late_intro)
        LatePotKaart(context)

        CategorieKop(R.string.fcl_cat_low_title, R.string.fcl_cat_low_intro)
        NaLageBgKaart(context)
        NaLageBgAdviesKaart(context)

        CategorieKop(R.string.fcl_cat_override_title, R.string.fcl_cat_override_intro)
        OverrideAdviesKaart(context)

        CategorieKop(R.string.fcl_cat_watch_title, R.string.fcl_cat_watch_intro)
        InsulinTimingKaart(context)
    }
}
