package app.aaps.plugins.aps.openAPSFCL.vnext


import android.annotation.SuppressLint
import org.joda.time.DateTime
import org.json.JSONArray
import org.json.JSONObject
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.StringKey
import app.aaps.core.keys.DoubleKey

import app.aaps.plugins.aps.GeneratedFclVersion
import app.aaps.plugins.aps.openAPSFCL.vnext.logging.FCLvNextParameterLogger
import app.aaps.plugins.aps.openAPSFCL.vnext.logging.FCLvNextProfileParameterSnapshot
import app.aaps.plugins.aps.openAPSFCL.vnext.logging.FCLvNextCsvLogRow
import app.aaps.plugins.aps.openAPSFCL.vnext.model.computeIobOvershootFactor
import app.aaps.plugins.aps.openAPSFCL.vnext.model.clampDoseByIob
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.keys.IntKey
import app.aaps.plugins.aps.openAPSFCL.vnext.database.toEntity
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DFLearner
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.MealTimingStore

import kotlin.math.abs
import kotlin.math.roundToInt

data class FCLvNextInput(
    val bgNow: Double,                          // mmol/L
    val bgHistory: List<Pair<DateTime, Double>>, // mmol/L
    val currentIOB: Double,
    val maxIOB: Double,
    val effectiveISF: Double,                   // mmol/L per U
    val targetBG: Double,                       // mmol/L
    val isNight: Boolean,
    // Geleidelijke nacht-overgang (17/07/2026): 0.0..1.0, hoeveel van
    // de nacht-instellingen al "ingeschoven" zijn t.o.v. de dag-instellingen.
    // Default gekoppeld aan isNight zodat oudere/andere call sites zonder
    // wijziging het oude harde dag/nacht-gedrag behouden.
    val nightTransitionFraction: Double = if (isNight) 1.0 else 0.0,
    val externalBolusU: Double = 0.0,           // gedetecteerde externe bolus (IOB-delta)
    // Werkelijk afgegeven insuline sinds de vorige cyclus (basaal en
    // bolus/SMB apart), via AAPS-behandelhistorie — zie FclRealDoseTracker.
    // Dekt zowel FCL's eigen doses als alles wat de oref0/SMB-fallback
    // aflevert wanneer FCL niet zelf ingrijpt. Default 0.0 voor andere/
    // oudere call sites.
    val realDeliveredBasalU: Double = 0.0,
    val realDeliveredBolusU: Double = 0.0,
    // IOB-lag compensatie: bolussen gegeven in 8-10 min geleden die nog niet
    // in de AAPS IOB-teller zijn verwerkt (pomp-lag Medtrum ~3-8 min).
    // Berekend via FclRealDoseTracker (AAPS persistenceLayer), dus inclusief
    // oref0-fallback SMBs — completer dan FCLvNext's interne deliveryHistory.
    val pendingBolusU10min: Double = 0.0,
    // Geprogrammeerde profiel-basaalstand (U/h) op dit moment — nodig om
    // realDeliveredBasalU te kunnen beoordelen (boven/op/onder profiel).
    val profileBasalUH: Double = 0.0,
    // Activiteit (stappen) — FCLActivityModule past sensMgdl en targetMgdl
    // elke cyclus aan; tot 19/06/2026 nergens gelogd.
    val activityActive: Boolean = false,
    val activityInsulinPct: Double = 100.0,
    val activityTargetAdjust: Double = 0.0,     // mmol/L
    // Schaalt alleen de oref0/SMB-fallback-laag (Laag 2), niet FCLvNext zelf.
    val aapsMultiplier: Double = 1.0,
    // ── AIGF: Activiteits Insuline Gevoeligheids Factor (14/07/2026, 
    // herontworpen 28/07/2026 — zie kdoc bij FclActivitySensitivity.kt) ─────
    // Twee losse vensters i.p.v. het oude, structureel ochtend-bevooroordeelde
    // 8-uursvenster: activityCal24h voor component A (vorige dag/naijling,
    // continu), activityCal4h voor component B (recente uren, alleen zinvol
    // rond een maaltijd). Beide berekend door DetermineBasalFCL.kt via
    // EstimatedCaloriesCalculator.caloriesInWindow(), zelfde bron/methode als
    // de bestaande 1-uurs activiteitsvelden hierboven, nu met een 24u- resp.
    // 4u-venster. -1.0 = nog geen geldige meting beschikbaar.
    // Losstaand van activityActive/activityInsulinPct/activityTargetAdjust
    // hierboven — dat is de kortetermijn-stappen-mechaniek (FCLActivityModule),
    // dit is de langetermijn-baseline-mechaniek (FclActivitySensitivity).
    val activityCal24h: Double = -1.0,
    val activityCal4h: Double = -1.0,
    // Moment (epoch ms) waarop vandaag voor het eerst ~150 stappen binnen
    // 10 minuten zijn gemeten (zie FclWakeDetector.kt) — null als dat vandaag
    // nog niet is vastgesteld. Bepaalt hoeveel van de laatste 4 uur vóór een
    // maaltijd binnen wakkere uren viel (component B's wake-weging).
    val daystartTodayMs: Long? = null,
    // ── Werkelijke pomp-max-basaal, E/u (22/07/2026) ─────────────────
    // Door DetermineBasalFCL.kt doorgegeven vanuit profile.max_basal, die op
    // zijn beurt door OpenAPSFCLPlugin.kt pomptype-bewust wordt berekend
    // (absoluut voor bijv. Metrum, %-van-profiel-basaal voor bijv. Dana).
    // 0.0 = onbekend/niet meegegeven — loadFCLvNextConfig() valt dan terug
    // op een vaste veilige default (zie daar).
    val realMaxBasalUh: Double = 0.0
)

data class FCLvNextContext(
    val input: FCLvNextInput,

    // trends
    val slope: Double,          // mmol/L per uur
    val acceleration: Double,   // mmol/L per uur²
    val consistency: Double,    // 0..1

    // ✅ NEW short-term trend
    val recentSlope: Double,     // mmol/L per uur (laatste segment)
    val recentDelta5m: Double,   // mmol/L per 5 min

    // ✅ NEW curve-fit confidence (04/07/2026) — zie FCLvNextTrends.kt
    // voor de uitleg waarom dit apart staat van `consistency`.
    val curveFitR2: Double,          // 0..1
    val curveAcceleration: Double,   // mmol/L per uur²

    // relatieve veiligheid
    val iobRatio: Double,       // currentIOB / maxIOB

    // afstand tot target
    val deltaToTarget: Double   // bgNow - targetBG
)

data class FCLvNextAdvice(
    val bolusAmount: Double,
    val basalRate: Double,
    val shouldDeliver: Boolean,

    // feedback naar determineBasal
    val effectiveISF: Double,
    val targetAdjustment: Double,

    // ✅ peak output (single source of truth for UI + logging)
    val predictedPeak: Double?,
    val peakBand: Int?,
    val peakState: String?,
    val secondDerivative: Double,

    // debug / UI
    val statusText: String,

    // ── AIGF: Activiteits Insuline Gevoeligheids Factor (14/07/2026, 
    // herontworpen 28/07/2026 in twee losse componenten — zie kdoc bij
    // FclActivitySensitivity.kt en bij de AIGF-sectie verderop in dit
    // bestand) ──────────────────────────────────────────────────────────
    // aigfActive: staat de functie AAN in Settings (geldt voor beide
    // componenten samen — één schakelaar).
    val aigfActive: Boolean = false,
    // Component A — vorige dag/naijling, continu, stuurt de afterload-
    // reductie aan. 100 = neutraal, 125 = 25% gevoeliger (minder insuline).
    val aigfAPct: Double = 100.0,
    val aigfAReasonNl: String = "",
    val aigfACurrentCal24h: Double = 0.0,
    val aigfABaselineCal24h: Double = 0.0,
    val aigfADaysOfHistory: Double = 0.0,
    // Component B — recente uren, bevroren per maaltijd-episode bij het
    // eerste écht bevestigde commit, stuurt de commit-verhoging aan (< 100
    // = meer insuline). Blijft 100 (neutraal) zolang er deze episode nog
    // geen eerste échte commit is geweest.
    val aigfBPct: Double = 100.0,
    val aigfBReasonNl: String = "",
    val aigfBCurrentCal4h: Double = 0.0,
    val aigfBBaselineCal4h: Double = 0.0,
    val aigfBDaysOfHistory: Double = 0.0,
    // Hoeveel van het 4-uursvenster vóór het laatst berekende component-B-
    // moment binnen wakkere uren viel (0..1) — puur diagnostisch, legt uit
    // waarom aigfBPct dicht bij 100 kan blijven ondanks een lage rawRatio.
    val aigfBWakeOverlapFrac: Double = 0.0,
    // Vandaag gedetecteerde "dag begon om"-tijdstip (epoch ms) via
    // FclWakeDetector — null als nog niet vastgesteld (bijv. vóór het
    // ontbijt, nog geen 150 stappen/10 min gezien).
    val aigfDaystartTodayMs: Long? = null
)

private data class DecisionResult(
    val allowed: Boolean,
    val force: Boolean,
    val dampening: Double,
    val reason: String
)

internal data class ExecutionResult(
    val bolus: Double,
    val basalRate: Double,      // U/h (temp basal command; AAPS wordt elke cycle vernieuwd)
    val deliveredTotal: Double  // bolus + (basalRate * cycleHours)
)

private enum class MealState { NONE, UNCERTAIN, CONFIRMED }
private enum class TrendState {NONE, RISING_WEAK, RISING_CONFIRMED }
private enum class PeakCategory {NONE, MILD, MEAL, HIGH, EXTREME }
private enum class BgZone { LOW, IN_RANGE, MID, HIGH, EXTREME }
// ── RESCUE (hypo-prevent carbs) DETECTOR (persistent) ──
private enum class RescueState { IDLE, ARMED, CONFIRMED }
private enum class PeakPredictionState {IDLE, WATCHING, CONFIRMED }
private enum class DoseAccessLevel {BLOCKED, MICRO_ONLY, SMALL, NORMAL }
private enum class ReserveCause {PRE_UNCERTAIN_MEAL, POST_PEAK_TOP, SHORT_TERM_DIP, RAW_BG_TURNED_ON_COMMIT }

private data class MealSignal(
    val state: MealState,
    val confidence: Double,     // 0..1
    val reason: String,
    // 12/09/2026 -- het slope+acceleratie-deel van confidence, ZONDER de
    // delta-tot-target-term. Zie kdoc bij MEAL_CONFIRM_MIN_RISE_EVIDENCE:
    // confidence alleen kan al hoog genoeg zijn puur omdat bg al lang hoog
    // staat, ook zonder een echte, verse stijging -- riseEvidence isoleert
    // het deel dat wél een echte stijging/acceleratie vereist.
    val riseEvidence: Double = 0.0
)

private data class TrendDecision(
    val state: TrendState,
    val reason: String
)

private enum class DowntrendLock { OFF, LOCKED }

private var downtrendLock: DowntrendLock = DowntrendLock.OFF
private var downtrendConfirm: Int = 0
private var plateauConfirm: Int = 0

private var topPlateauConfirm: Int = 0
private var topPlateauHold: Int = 0

private data class DowntrendGate(
    val pauseThisCycle: Boolean,   // dipje → even pauze
    val locked: Boolean,           // echte daling → lock tot plateau
    val reason: String
)

/**
 * Stap 1: simpele trend-poort die snacks/ruis weert.
 * - WEAK: probe mag, maar geen grote acties
 * - CONFIRMED: grote acties toegestaan
 */
private fun classifyTrendState(
    ctx: FCLvNextContext,
    config: FCLvNextConfig,
    sustainedHighSlopeMinutes: Double = 0.0,
    // predictedPeak: huidige piekvoorspelling (19/07/2026) — zie kdoc bij
    // dynamicConfDeltaMin hieronder. 0.0 = geen voorspelling beschikbaar (val
    // terug op het vaste, oorspronkelijke gedrag).
    predictedPeak: Double = 0.0
): TrendDecision {

    // basis betrouwbaarheid
    if (ctx.consistency < config.minConsistency) {
        return TrendDecision(TrendState.NONE, "TREND none: low consistency")
    }

    // thresholds (startwaarden; later tunen op echte meals)
    val weakSlopeMin = 0.45
    val weakAccelMin = 0.10


    val (confSlopeMin, confDeltaMinFixed) = when (config.profielNaam) {
        "AGGRESSIVE", "VERY_AGGRESSIVE" -> 0.65 to 1.2
        else -> 0.95 to 1.8
    }
    val confAccelMin = 0.18

    // ── Piek-relatieve delta-drempel (19/07/2026) ───────────────────
    // AANLEIDING: confDeltaMinFixed hierboven eist altijd dezelfde absolute
    // afstand tot target (1.8 mmol, resp. 1.2 in AGGRESSIVE), ongeacht hoe
    // hoog de maaltijd uiteindelijk gaat pieken. Bij een gematigde maaltijd
    // (voorspelde piek bijv. 7,0-7,9) wordt die 1,8 mmol vaak pas gehaald
    // NADAT de stijging alweer aan het afvlakken is — RISING_CONFIRMED (en
    // daarmee EarlyBoost stage 3, de grootste boosted commit) komt dan te
    // laat of helemaal niet, terwijl de stijging op dat moment allang
    // overtuigend was. Voorbeeld 18/07 08:12-08:32: delta bereikte 1,8 pas
    // om 08:32, terwijl de slope al vanaf 08:27 weer aan het dalen was.
    //
    // OPLOSSING: schaal de delta-eis mee met de eigen piekvoorspelling van
    // DEZE maaltijd — een fractie van de nog te overbruggen afstand tot de
    // voorspelde piek, met een vloer (nooit onder DELTA_FLOOR, voorkomt
    // bevestigen op een fractie van een mmol) en een plafond (nooit boven
    // de oorspronkelijke vaste drempel — dit pad kan de eis dus alleen
    // VERLAGEN, nooit verhogen).
    //
    // BEWUST ALLEEN toegepast op het hoofdpad (main/strongAcceleration)
    // hieronder — NIET op sustainedRiseConfirmed verderop. Simulatie op 62
    // echte episodes (week 12-19/07) liet zien dat het ook meeschalen van
    // het sustained-pad een mild, aanhoudend buikje (piek 6,3, nauwelijks
    // boven target) al na 20 minuten liet bevestigen — dat pad heeft zijn
    // eigen, bewust behouden vloer van 1.5 mmol als tegenwicht voor de
    // ruimere 15-minuten-sustain-eis.
    //
    // Getest: van de 62 episodes die week bevestigen 39 op hetzelfde moment
    // of eerder (tot 25 min eerder), geen enkele episode die voorheen nooit
    // bevestigde gaat nu ten onrechte vroeg bevestigen, op één randgeval na
    // (15/07 16:02: snelle maar kortstondige uitschieter, piek bleef op 5,8
    // hangen) — geaccepteerd risico, de overige veiligheidslagen (IOB-rem,
    // hypo-rightsizing, piek-anker-cap) blijven onverkort gelden op de
    // uiteindelijke dosis.
    val peakRoomForConfirm = (predictedPeak - ctx.input.targetBG).coerceAtLeast(0.8)
    val confDeltaMin = ((peakRoomForConfirm * 0.40).coerceAtLeast(0.60)).coerceAtMost(confDeltaMinFixed)


    val slopeEff = maxOf(ctx.slope, ctx.recentSlope * 0.6)
    val accelEff = ctx.acceleration
    val delta = ctx.deltaToTarget

    // dalend/flat -> NONE
    if (slopeEff <= 0.15 && accelEff <= 0.05) {
        return TrendDecision(
            TrendState.NONE,
            "TREND none: slope=${"%.2f".format(slopeEff)} accel=${"%.2f".format(accelEff)}"
        )
    }

    // CONFIRMED (alleen als ook delta echt boven target is)
    val strongAcceleration =
        accelEff >= (confAccelMin * 1.2) &&
            delta >= (confDeltaMin * 0.8)

    val confirmed =
        (
            slopeEff >= confSlopeMin &&
                accelEff >= confAccelMin &&
                delta >= confDeltaMin
            )
            ||
            strongAcceleration

    if (confirmed) {
        return TrendDecision(
            TrendState.RISING_CONFIRMED,
            "TREND confirmed: slope=${"%.2f".format(slopeEff)} accel=${"%.2f".format(accelEff)} delta=${"%.2f".format(delta)}"
        )
    }

    // WEAK (voorzichtig)
    val weak =
        slopeEff >= weakSlopeMin &&
            accelEff >= weakAccelMin

    // ── Sustained-rise promotie (17/07/2026) ──────────────────────────
    // De CONFIRMED-eis hierboven vereist ALTIJD accelEff >= confAccelMin (0.18),
    // ook via het strongAcceleration-pad. Een gestage ("Type B") stijging —
    // brood, rijst, een langzaam verterende maaltijd — kan aanhoudend en
    // substantieel zijn zonder ooit die versnelling te tonen, en blijft dan
    // voor de HELE episode op WEAK/allowLarge=false hangen.
    //
    // Concreet voorbeeld 17/07 11:52-13:17 (lunch): 95 minuten, BG 6,4→9,1,
    // accel bleef de hele episode onder 0,12 (drempel 0,18) terwijl delta
    // opliep tot 4,2 mmol — allowLarge (stage2/3 in computeEarlyDoseDecision)
    // werd daardoor nooit ontgrendeld, ook niet toen de interne confidence-
    // score daar al op 0,92 stond. computeEarlyDoseDecision erkent dit type
    // stijging al lang als legitiem via sustainScore/persistScore (zie kdoc
    // daar) — deze uitbreiding brengt de bovenliggende trend-poort naar
    // hetzelfde niveau, door DEZELFDE sustainedHighSlopeMinutes-teller te
    // hergebruiken (al bestaand, al bijgehouden t.b.v. sustainScore) i.p.v.
    // een nieuwe losse teller te bouwen.
    //
    // Drempel (15 min): hergebruikt VROEGE_STIJGING_SUSTAIN_MIN, dezelfde,
    // al eerder beredeneerde grens die verderop in dit bestand gebruikt wordt
    // voor de taper-reset-logica ("VROEGE STIJGING BEVESTIGD").
    // delta >= 1.5: een gestage stijging zonder reële afstand tot target
    // hoeft niet aangejaagd te worden.
    // Impliciete IOB-begrenzing: sustainedHighSlopeMinutes wordt elders al
    // op 0 gezet zodra iobRatio >= 0.40 — dit pad kan dus nooit aanslaan
    // nadat er al substantiële IOB is opgebouwd.
    // LET OP (herzien na simulatie op echte data, 17/07/2026): dit pad mag
    // NIET van 'weak' afhangen — weak vereist zelf ook al accelEff >= 0.10,
    // en juist DAAR zakt een gestage stijging vaak even onderdoor (in de
    // lunch-episode hierboven schommelde accel tussen 0,02 en 0,12, dus
    // 'weak' zelf was op veel cycli ook al false). In plaats daarvan alleen
    // slopeEff als stijgings-eis, plus een expliciete "niet duidelijk aan het
    // afvlakken/omkeren"-check (accelEff > -0.05) zodat dit pad niet alsnog
    // aanslaat vlak na een piek, terwijl sustainedHighSlopeMinutes nog even
    // naijlt (één cyclus vertraging, zie call-site).
    val sustainedRiseConfirmed =
        slopeEff >= weakSlopeMin &&
            accelEff > -0.05 &&
            sustainedHighSlopeMinutes >= VROEGE_STIJGING_SUSTAIN_MIN &&
            delta >= 1.5

    if (sustainedRiseConfirmed) {
        return TrendDecision(
            TrendState.RISING_CONFIRMED,
            "TREND confirmed (sustained): slope=${"%.2f".format(slopeEff)} " +
                "sustained=${sustainedHighSlopeMinutes.toInt()}m delta=${"%.2f".format(delta)}"
        )
    }

    if (weak) {
        return TrendDecision(
            TrendState.RISING_WEAK,
            "TREND weak: slope=${"%.2f".format(slopeEff)} accel=${"%.2f".format(accelEff)} delta=${"%.2f".format(delta)}"
        )
    }

    return TrendDecision(
        TrendState.NONE,
        "TREND none: slope=${"%.2f".format(slopeEff)} accel=${"%.2f".format(accelEff)} delta=${"%.2f".format(delta)}"
    )
}


// ─────────────────────────────────────────────
// Meal-episode peak estimator (persistent over cycles)
// ─────────────────────────────────────────────

private data class PeakEstimatorContext(
    var active: Boolean = false,
    var startedAt: DateTime? = null,
    var startBg: Double = 0.0,

    // memory features
    var maxSlope: Double = 0.0,          // mmol/L/h
    var maxAccel: Double = 0.0,          // mmol/L/h²
    var posSlopeArea: Double = 0.0,      // mmol/L (∫ max(0,slope) dt)
    var momentum: Double = 0.0,          // mmol/L (decayed posSlopeArea)
    var lastAt: DateTime? = null,

    // Hoogste bg sinds episode-start (10/09/2026, analyse gebruiker) — nodig
    // om TAIL-suppressie en de WATCHING→CONFIRMED-overgang te kunnen eisen
    // dat de bg ook daadwerkelijk gedaald is, niet alleen dat de
    // korte-termijn-slope toevallig vlak is. Zie TAIL_MIN_DECLINE_FROM_PEAK_MMOL.
    var maxBgSeen: Double = 0.0,

    // state machine
    var state: PeakPredictionState = PeakPredictionState.IDLE,
    var confirmCounter: Int = 0
)

private data class PeakEstimate(
    val state: PeakPredictionState,
    val predictedPeak: Double,
    val peakBand: Int,
    val maxSlope: Double,
    val momentum: Double,
    val riseSinceStart: Double,
    val futureDrop60: Double,
    val predictedPeakBallistic: Double,
    val peakFloorActive: Boolean,
    val peakFloorValue: Double,
    val hEff: Double,
    val iobScaleUsed: Double,
    val vUsed: Double
)


private fun classifyPeak(predictedPeak: Double): PeakCategory {
    return when {
        predictedPeak >= 17.5 -> PeakCategory.EXTREME
        predictedPeak >= 14.5 -> PeakCategory.HIGH
        predictedPeak >= 11.8 -> PeakCategory.MEAL
        predictedPeak >= 9.8  -> PeakCategory.MILD
        else -> PeakCategory.NONE
    }
}


private fun computeBgZone(ctx: FCLvNextContext): BgZone {
    val delta = ctx.deltaToTarget  // bgNow - target

    return when {
        ctx.input.bgNow <= 4.4 -> BgZone.LOW                    // absolute hypo zone
        delta <= 0.6 -> BgZone.IN_RANGE                         // dicht bij target
        delta <= 2.0 -> BgZone.MID                              // licht/matig boven target
        delta <= 4.5 -> BgZone.HIGH                             // duidelijk hoog
        else -> BgZone.EXTREME                                  // zeer hoog
    }
}

// NIEUW:
private fun computeDoseAccessLevel(
    ctx: FCLvNextContext,
    bgZone: BgZone
): DoseAccessLevel {

    return when (bgZone) {

        BgZone.LOW ->
            DoseAccessLevel.BLOCKED

        BgZone.IN_RANGE -> when {
            // Multi-meting bevestiging: slope EN recentSlope EN acceleration moeten
            // alle drie stijging bevestigen. Dit sluit sensorstoring uit (1-2 punten
            // geven hoge slope maar lage recentSlope) en vereist minimaal 3 opeenvolgende
            // metingen met stijging voordat de access wordt verhoogd.
            //
            // Upgrade IN_RANGE → SMALL bij bevestigde aanhoudende stijging:
            //   slope >= 2.5 (duidelijke stijging langetermijn)
            //   recentSlope >= 2.0 (ook recente punten bevestigen)
            //   acceleration >= 0.06 (versnelling aanwezig, geen afvlakking)
            // Dit geeft de commit-pad toegang tot smallCap (i.p.v. microCap) en laat
            // de watching-frontload via Fix C de volledige target leveren.
            //
            // 29/06/2026: bij 10:41 UTC was BG=6.7 mmol (IN_RANGE),
            // slope=3.41, maar commit werd gecapped op microCap=0.12U terwijl
            // commit-pad correct 1.31U berekende. Multi-meting eis was al voldaan
            // maar access bleef MICRO_ONLY → watchingFrontload kon niet overrijden.
            ctx.slope >= 2.5 &&
                ctx.recentSlope >= 2.0 &&
                ctx.acceleration >= 0.06 ->
                DoseAccessLevel.SMALL

            // ── Curve-fit-bevestigde stijging in-range (18/08/2026) ─────────
            // AANLEIDING: maaltijd 18/8 19:04 — toegang bleef tot en met
            // 19:09 op MICRO_ONLY hangen (BG 5,6-5,8, nog IN_RANGE t.o.v.
            // target 5,4) terwijl de vroege-boost-target al 4,80U berekende
            // en curveFitR2 om 19:09 al 0,920 was — ruim boven
            // CURVE_FIT_MIN_R2 (0,90), dezelfde drempel die elders
            // (curveConfirmtOmslag) al als "bevestigd" geldt. De sprong-
            // conditie hierboven kijkt alleen naar slope/recentSlope/
            // acceleration, niet naar de betrouwbaardere curve-fit —
            // met als gevolg dat een al bevestigde, versnellende stijging
            // toch tot ~10 minuten op microCap bleef hangen: precies het
            // venster waarin vroege insuline de meeste hefboom op de
            // latere piek heeft (insulinewerking piekt pas na 60-90 min).
            // Bewust behoudend: escaleert naar SMALL, niet direct NORMAL —
            // BG staat nog wel degelijk in range, dus de extra
            // voorzichtigheid van een kleinere cap blijft gehandhaafd;
            // alleen de MICRO-ondergrens wordt losgelaten zodra de
            // curve-fit zelf al genoeg vertrouwen geeft. Zelfde idioom
            // (curveFitR2/curveAcceleration) als curveConfirmtOmslag elders
            // in dit bestand — geen nieuw signaal, alleen hergebruikt op
            // de vroege kant van de curve i.p.v. de omslag-kant.
            //
            // ── Uitsluiting: recente hypo/rebound (18/08/2026, backtest) ────
            // Backtest over 11 dagen (13 logbestanden) liet zien dat deze
            // escalatie in 11 van de 53 gevallen waar hij daadwerkelijk iets
            // zou hebben uitgemaakt, NIET tot een echte, aanhoudende stijging
            // leidde. Drie van die mislukte gevallen (4/8 17:29, 9/8 15:41,
            // 7/8 21:17) waren geen maaltijd maar een terugveer-reactie na een
            // hypo/lage BG: curveFitR2 en curveAcceleration zien er tijdens
            // zo'n terugveer identiek "bevestigd" uit als bij een echte
            // maaltijd — de curve-fit kan dat onderscheid niet maken, alleen
            // de recente BG-geschiedenis kan dat. In alle drie gevallen was
            // BG binnen de voorgaande 30 minuten nog in de LOW-zone geweest,
            // gevolgd door een terugval (in twee van de drie tot een nieuwe,
            // diepere hypo). Daarom: geen escalatie als BG in de laatste
            // ~45 minuten (9 cycli) nog LOW is geweest — een verse maaltijd
            // start per definitie niet vanuit een net doorgemaakte hypo.
            // Raakt de oorspronkelijke aanleiding (18/8 19:04, meal na een
            // rustige avond zonder recente hypo) niet.
            ctx.curveFitR2 >= CURVE_FIT_MIN_R2 && ctx.curveAcceleration > 0.0 &&
                ctx.input.bgHistory.sortedBy { it.first.millis }.takeLast(9)
                    .none { it.second <= 4.4 } ->
                DoseAccessLevel.SMALL

            // Bestaand: enkele meting met stijging → MICRO_ONLY
            maxOf(ctx.slope, ctx.recentSlope * 0.5) >= 0.6 && ctx.acceleration >= 0.06 ->
                DoseAccessLevel.MICRO_ONLY

            else ->
                DoseAccessLevel.BLOCKED
        }

        BgZone.MID -> {
            // Combineer lange-termijn en recente slope
            val effectiveSlope = maxOf(ctx.slope, ctx.recentSlope * 0.7)
            when {
                effectiveSlope < 0.5 -> DoseAccessLevel.MICRO_ONLY
                effectiveSlope < 0.9 -> DoseAccessLevel.SMALL
                else -> DoseAccessLevel.NORMAL
            }
        }

        BgZone.HIGH ->
            DoseAccessLevel.NORMAL

        BgZone.EXTREME ->
            DoseAccessLevel.NORMAL
    }
}


private val peakEstimator = PeakEstimatorContext()

private var lastCommitAt: DateTime? = null
private var lastCommitDose: Double = 0.0

// v151 (27/10/2026): size and time of the last real commit (>= 0.40 U). Used only by the
// post-commit ceiling for non-commit doses (see POST_COMMIT_*). Not saved: after a restart
// there is no ceiling, which is the old behaviour.
private var postCommitRefU: Double = 0.0
private var postCommitRefAt: DateTime? = null

// v151: right after a commit, a normal (non-commit) dose may not be bigger than a ceiling that
// grows slowly from 0 to 90% of the commit over POST_COMMIT_WINDOW_MIN minutes.
// Reason: 27/10 11:01 commit 1.45 U, and 4 min later 1.45 U again through the taper clamp path.
// The cut fades in with the dose size (no cut below FROM, full cut from TO), so small
// follow-up doses in a real rise stay untouched. Backtest on 7 days: only that one dose was cut
// by more than 0.7 U; all other cuts are below 0.4 U and are not applied.
private const val POST_COMMIT_WINDOW_MIN = 20.0
private const val POST_COMMIT_CEIL_FRAC = 0.90
private const val POST_COMMIT_DOSE_FROM = 0.4
private const val POST_COMMIT_DOSE_TO = 0.8
private var lastCommitReason: String = ""
// Aparte tracking t.b.v. de post-big-commit afterload-laag: bewust los van
// lastCommitAt/lastCommitDose, want die laatste twee worden ook door kleine
// vervolgcommits (>= effectiveMinCommitDose, vaak 0.30U) overschreven —
// een kleine correctiedosis zou anders de herinnering aan een net-gegeven
// grote dosis (>= 1.5U) kunnen wissen, precies op het moment dat de extra
// rem het hardst nodig is. Wordt alleen bijgewerkt bij commits >= 1.5U.
private var lastBigCommitAt: DateTime? = null
private var lastBigCommitDose: Double = 0.0
// Tijdstip van de laatste earlyBoost-fire (stage2/3)
// Gebruikt om de 1-2 cycli daarna een verhoogde TBR mee te geven
// zodat de bedoelde dosis ook daadwerkelijk geleverd wordt.
private var lastEarlyBoostAt: DateTime? = null
private var lastEarlyBoostDoseU: Double = 0.0
// IOB-tracking voor externe bolus detectie
private var prevIobForExternalDetect: Double = -1.0
private var prevFclDoseForExternalDetect: Double = 0.0

private var lastReentryCommitAt: DateTime? = null

// ─────────────────────────────────────────────
// 🟧 RESERVE POOL (anti-false-dip safety)
// ─────────────────────────────────────────────
private const val RESERVE_TTL_MIN = 25          // houdbaarheid reserve
private const val RESERVE_RELEASE_CAP_FRAC = 0.35 // max % van maxSMB per cycle vrijgeven

private var reservedInsulinU: Double = 0.0
private var reserveAddedAt: DateTime? = null
private var reserveCause: ReserveCause? = null

// logging helpers (reset per cycle)
private var reserveActionThisCycle: String = "NONE"
private var reserveDeltaThisCycle: Double = 0.0

// ── EXPLOSIEVE STIJGING — per-cyclus snapshot voor CSV-logging (3-4/9/2026) ──
// Zelfde patroon als reserveActionThisCycle/reserveDeltaThisCycle hierboven:
// elke cyclus gereset, ergens dieper in getAdvice() eventueel overschreven,
// en aan het eind gelogd via cycleLogRepository.logExplosiveRise() — dat
// schrijft naar een eigen, kleine tabel (explosive_rise_log), NIET als
// extra velden op FCLCycleLogEntity (167+ velden daar, zie kdoc bij
// PostHypoBrakeLogEntity voor de reden: dat brak eerder al bij ALTER TABLE
// op fcl_cycle_log zelf). projectedMinNoInsulinThisCycle wordt ELKE cyclus
// gezet (ongeacht of de boost actief is) — puur diagnostisch, nuttig voor
// toekomstige analyse van de hypo-veiligheidsmarge in het algemeen.
private var explosiveRiseFracThisCycle: Double = 0.0
private var explosiveRiseMulThisCycle: Double = 1.0
private var explosiveRiseActiveThisCycle: Boolean = false
private var projectedMinNoInsulinThisCycle: Double = -1.0

// ── TEMP OVERRIDE — per-cyclus snapshot voor CSV-logging (11/09/2026) ──
// Zelfde patroon als explosiveRise*ThisCycle hierboven: elke cyclus
// gereset, direct na het fallback-omslag-veto-blok gezet (zie kdoc bij
// FclTempOverrideSettings.kt voor de exacte plek en reden), en aan het
// eind gelogd via cycleLogRepository.logTempOverride() — eigen, kleine
// tabel (temp_override_log), NIET als extra velden op FCLCycleLogEntity
// (167+ velden daar, zie kdoc bij PostHypoBrakeLogEntity voor de reden).
private var tempOverrideActiveThisCycle: Boolean = false
private var tempOverrideTargetPctThisCycle: Int = 100
private var tempOverrideEffectiveMulThisCycle: Double = 1.0
private var tempOverrideRemainingMinThisCycle: Int = -1

// 06/10/2026 (de gebruiker): tijdens een POSITIEVE override geen piek-IOB-rem zolang de BG nog duidelijk
// stijgt en hoog is (zie computePeakBrake). Wordt elke cyclus gezet vlak voor evaluatePostPeak.
private var tempOverrideRelaxesPeakBrake: Boolean = false
private const val OVERRIDE_PEAK_BRAKE_RELAX_MIN_BG = 10.0     // mmol/L
private const val OVERRIDE_PEAK_BRAKE_RELAX_MIN_SLOPE = 3.0   // mmol/L/u

// v142 (11/10/2026): "hoog zonder te dalen" -- hoe langer de BG boven target+2 blijft zonder
// echt te dalen, hoe meer de afbouw/absorption-rem/persist-dosis versoepelen. Gewicht 0..1:
// tijdfactor (start na 10 min, vol na 50 min) x hoogtefactor (delta 2 -> 0, delta 4 -> 1).
// Veilig: valt weg zodra de BG meer dan 0,3 mmol onder de waarde van 20 min geleden zakt.
// 10/10: BG 10,3-11,1 met late_decay_mul 0,10 (0,15 U terwijl 2,4 U gewenst) en 20 min niets
// geleverd door ABSORPTION bij BG 12,4.
private var highPlateauSince: DateTime? = null
private var highPlateauFracThisCycle: Double = 0.0
private const val HIGH_PLATEAU_MIN_DELTA_MMOL = 2.0
private const val HIGH_PLATEAU_FALL_TOLERANCE_MMOL = 0.3
private const val HIGH_PLATEAU_LOOKBACK_MIN = 20
private const val HIGH_PLATEAU_TIME_START_MIN = 10.0
private const val HIGH_PLATEAU_TIME_RAMP_MIN = 40.0
private const val HIGH_PLATEAU_HEIGHT_RAMP_MMOL = 2.0
private const val HIGH_PLATEAU_LDM_FLOOR_MAX = 0.50
private const val HIGH_PLATEAU_ABSORPTION_RELEASE_FRAC = 0.50
private const val HIGH_PLATEAU_MAX_IOB_RATIO = 0.55

// ── Plateau-houden (18/10/2026) ───────────────────────────────────────────
// AANLEIDING: 18/10 20:41-21:21 (Ecko): BG 9,8 -> 11,5 met een trage, gelijkmatige stijging van 0,2 per
// 5 min, 4 tot 6 mmol/L boven target. persistCtrl (slope <= 0,32) en sustainedRiseCtrl (slope <= 1,3)
// vuurden allebei niet: de slope was 1,5 tot 2,7 mmol/u. FCL gaf kleine doses van 0,3 U per cyclus en
// de IOB zakte van 6,4 naar 4,6 U, terwijl de BG bleef stijgen.
// Twee onderdelen, beide met hetzelfde gewicht plateauHoldBoostThisCycle (0..1):
//  1. de plateau-bodem van lateDecayMul wordt hoger (tot HOLD_LDM_EXTRA extra);
//  2. een kleine extra dosis (max HOLD_MAX_STEP_U per cyclus) die de IOB richting de hoogste IOB van de
//     laatste HOLD_PEAK_WINDOW_MIN minuten brengt. Het doel is HOLD_TARGET_BASE_FRAC van die piek en het
//     mag tot HOLD_TARGET_BASE_FRAC + HOLD_TARGET_RISE_EXTRA_FRAC stijgen als de BG echt stijgt.
// Het gewicht groeit met: tijd en hoogte (highPlateauFracThisCycle), hoever de BG boven target is,
// en hoe laag de IOB-dekking is; en het is 0 bij een dalende BG.
// Backtest (7 dagen): helpt 18/10; op 12/10 en 16/10 vuurde een eerdere, grotere versie vlak voor de
// piek. Daarom een kleine stap (0,2 U) en een zachte opbouw.
private var plateauHoldBoostThisCycle: Double = 0.0

// v150: langzame, aanhoudende stijging terwijl de IOB laag is (26/10/2026 nacht: BG 6,1 -> 9,1 in 4 uur,
// slope ~0,9, na worst en kaas). Alle bestaande bodems eisten een snellere stijging of een hoger niveau, dus
// late_decay_mul bleef 0,12-0,22 en er ging maar 0,15 U per cyclus uit terwijl 0,7 U gewenst was.
// Gewicht 0..1, groeit geleidelijk met: stijging over het laatste uur, hoogte boven target, lage IOB-ratio.
private var slowRiseWeightThisCycle: Double = 0.0

// Experiment "cover decay" (10/11/2026), see CoverDecay. Both are set again in every cycle.
// Applied: the blend was done in the commit block, so it is not done a second time at the taper clamp.
// Weight: how much of the cover decay is in the blend (0 = off), used to fade the commit cover brake.
private var coverDecayAppliedThisCycle: Boolean = false
private var coverDecayWeightThisCycle: Double = 0.0
// For the stored event at the end of the cycle: the decay before the blend, the result, and the commit dose (0 = no commit).
private var coverDecayOldMulThisCycle: Double = 0.0
private var coverDecayResultThisCycle: CoverDecay.Result? = null
private var coverDecayCommitDoseThisCycle: Double = 0.0
// 15/11/2026, log only: "still needs insulin" and the scale of the post-peak cut in this cycle (1.0 = no change).
private var coverNeedsWeightThisCycle: Double = 0.0
private var coverOmslagScaleThisCycle: Double = 1.0
// 15/11/2026, experiment IOB_RELAX: weight of the relative cover in the IOB brake and the IOB factor before it (for the CSV).
private var iobRelaxWeightThisCycle: Double = 0.0
private var iobFactorOriginalThisCycle: Double = 1.0
// 16/11/2026, experiment COVER_DECAY: the step decay brake before the experiment changed it (for the CSV).
private var stepBrakeOriginalThisCycle: Double = 1.0
// 11/11/2026: log only, see DoseCutTrace. Never changes a dose.
/** Result of the post-hypo step: the new dose, and the positive-override facts the preset steps need later. */
private class PostHypoResult(val dose: Double, val overridePositive: Boolean, val overrideBrakeSeverity: Double)

/** Result of the temp override step: the new dose and the override status that later steps read. */
private class TempOverrideResult(val dose: Double, val status: FclTempOverrideSettings.Status)

/** Result of the late and peak guards: the new dose and the late decay multiplier they may have blended. */
private class LateGuardsResult(val dose: Double, val lateDecayMul: Double)
private class PersistStageResult(val dose: Double, val persistResult: PersistentCorrectionController.Result, val persistentOverrideActive: Boolean)

/**
 * The preset portion request of one cycle. Blocks that ask for a portion and the blocks that settle it share these values.
 * [beforeDose] is the dose before the portion was added, [amount] the requested extra insulin (can be negative),
 * [id] the portion id (null = no portion this cycle), [brakeCutU] the part held back by the override brake.
 */
private class PortionState {
    var beforeDose = 0.0
    var amount = 0.0
    var id: Int? = null
    var brakeCutU = 0.0
}

private val doseCutTrace = DoseCutTrace()
private const val SLOW_RISE_WINDOW_MIN = 60
private const val SLOW_RISE_START_MMOL = 0.3      // stijging over het venster waar het gewicht begint
private const val SLOW_RISE_RAMP_MMOL = 0.8       // en hier is het volledig (1,1 mmol per uur)
private const val SLOW_RISE_HEIGHT_START = 1.5    // mmol boven target
private const val SLOW_RISE_HEIGHT_RAMP = 1.5
private const val SLOW_RISE_IOB_START = 0.25      // iobRatio waar het gewicht afneemt
private const val SLOW_RISE_IOB_RAMP = 0.20
private const val SLOW_RISE_LDM_FLOOR = 0.50      // zelfde plafond als HIGH_PLATEAU_LDM_FLOOR_MAX
private var plateauHoldPeakIob: Double = 0.0
private var plateauHoldPeakAt: DateTime? = null
/** BG moet minstens zoveel boven target zijn voor het gewicht groter dan 0 wordt, en dit is de opbouwlengte. */
private const val HOLD_NEED_START_MMOL = 4.5
private const val HOLD_NEED_RAMP_MMOL = 2.0
/** IOB x ISF / (BG boven target): vanaf dit niveau neemt het gewicht af, tot 0 na HOLD_COVER_RAMP. */
private const val HOLD_COVER_START = 3.0
private const val HOLD_COVER_RAMP = 1.5
/** Stijging per 5 min waarbij het stijgingsdeel van het gewicht vol is; bij een vlakke BG is het laag. */
private const val HOLD_RISE_START_DELTA5M = 0.03
private const val HOLD_RISE_RAMP_DELTA5M = 0.12
/** Extra bodem voor lateDecayMul bij gewicht 1. */
private const val HOLD_LDM_EXTRA = 0.25
private const val HOLD_PEAK_WINDOW_MIN = 90
private const val HOLD_TARGET_BASE_FRAC = 0.95
private const val HOLD_TARGET_RISE_EXTRA_FRAC = 0.20
private const val HOLD_MAX_STEP_U = 0.30

// ── Commit-dekkingsrem (19/10/2026) ───────────────────────────────────────
// AANLEIDING: 19/10 09:51, 12:46 en 14:46 (Ecko): een volle commit (2,5 tot 3,4 U) terwijl de IOB de BG
// al 5 tot 8 keer dekte (IOB x ISF / (BG boven target)). De BG steeg daarna maar 0,6 tot 1,1 mmol/L en
// kwam op 4,2 tot 4,8; de gebruiker moest het teveel wegeten. Bij de grote maaltijden (17/10 17:36,
// 18/10 18:41, +9,4 en +5,2) was de dekking bij de commit maar 2,1 tot 2,6 keer. Op het moment van de
// commit zijn de stijging en de verwachte piek niet te gebruiken om klein van groot te scheiden; de
// dekking wel. Regel: de commit wordt vloeiend kleiner naarmate de IOB de BG meer dekt.
// Backtest (7 dagen, 22 commits zonder override-porties): 8 commits worden kleiner (6 U per week);
// 7 daarvan werden gevolgd door een lage waarde (4,9 of lager), 0 door een stijging van 3 of meer.
// De constanten (start 3,0, afbouwlengte 5,0, maximale verlaging 0,5, ondergrens 0,5 mmol) en de formule
// staan in CoverIsf.commitCoverRatio/commitBrake, zodat de Analyzer dezelfde berekening kan gebruiken.

// ── v146: dekkings-ISF-factor (dynamische ISF voor de "hoeveel mmol dekt de IOB"-berekening) ──────────────
// Bij een hoge BG werkt een eenheid insuline minder sterk dan de ISF van het profiel zegt (AutoISF en
// DynISF doen dit ook). Gemeten in de logs (24 dagen Ecko, 8 dagen Gijs): "BG - IOB x ISF" voorspelt de
// BG 3 uur later gemiddeld 8-11 mmol te laag; met een AutoISF-achtige factor is dat ruim de helft minder.
// De factor is 1,0 bij target en zakt tot ~0,5 ver boven target. Alleen gebruikt waar de dekking
// (IOB x ISF / (BG - target)) wordt berekend: commit-dekkingsrem, plateau-houden en het IOB-plafond bij
// een override. De piek-IOB-rem blijft op de IOB-ratio. De curve staat in CoverIsf.kt.

// v142: afbouw (teller, late_decay_mul, budget) resetten als er 15 min geen maaltijd is en weinig IOB.
// 10/10 19:18-19:38: een klein bultje (0,10 U) liet late_decay_mul op 0,32 staan; de echte maaltijd
// om 20:08 kreeg daardoor 6 cycli lang te kleine doses.
private var noMealSince: DateTime? = null
private const val AFBOUW_RESET_NONE_MIN = 15
private const val AFBOUW_RESET_MAX_IOB_U = 1.5

// 24/09/2026 (de gebruiker, ronde 3; HERZIEN ronde 3-vervolg — retry+erosie)
// — +portion/+pending/+preset: gezet bij het PRESET PORTIE-AFREKENING-blok
// verderop, vlak vóór "🔟 Execution" (ná de portie-aanvraag, de afbouw-check
// én de latere veiligheidsstappen — DOWN-TREND GATE, absolute cap,
// Herstart-blokkade — zie kdoc daar), dus pas dan bekend hoeveel er dit
// cyclus ECHT is afgeleverd. logTempOverride() zelf staat daarom ook bij
// dat blok, niet meer hier bovenaan samen met de andere 4 velden — puur een
// logging-detail, geen gedragswijziging.
private var tempOverridePortionAmountThisCycle: Double = 0.0
private var tempOverridePendingExtraThisCycle: Double = 0.0
private var tempOverridePresetNameThisCycle: String? = null

// ─────────────────────────────────────────────
// ⚡ FAST-CARB micro ramp (earlier IOB without commit)
// thresholds tuned from your CSV sample
// ─────────────────────────────────────────────
// ─────────────────────────────────────────────
// 🍽️ MEAL micro ramp (earlier IOB for NORMAL meals)
// ─────────────────────────────────────────────
private const val MEAL_RISE_DELTA5M = 0.06      // mmol/5m  (vroeg, “normale” start)
private const val MEAL_RISE_SLOPE_HR = 1.0      // mmol/L/h
private const val MEAL_RISE_ACCEL = 0.08        // mmol/L/h^2

private const val MEAL_ABORT_DELTA5M = -0.04
private const val MEAL_ABORT_SLOPE_HR = -0.15
private const val MEAL_ABORT_ACCEL = -0.06

private const val MEAL_MICRO_MIN_U = 0.08
private const val MEAL_MICRO_MAX_U = 0.14

// ─────────────────────────────────────────────
// ⚡ FAST micro ramp (snelle carbs → iets hoger, maar strakker abort)
// ─────────────────────────────────────────────
private const val FAST_RISE_DELTA5M = 0.20      // mmol/5m  (echte snelle stijging)
private const val FAST_RISE_SLOPE_HR = 2.8      // mmol/L/h
private const val FAST_RISE_ACCEL = 0.14        // mmol/L/h^2

private const val FAST_ABORT_DELTA5M = -0.03
private const val FAST_ABORT_SLOPE_HR = -0.12
private const val FAST_ABORT_ACCEL = -0.05

private const val FAST_MICRO_MIN_U = 0.08
private const val FAST_MICRO_MAX_U = 0.15

// ─────────────────────────────────────────────
// Curve-fit confidence (04/07/2026)
// Gebruikt door computeEarlyBoostFactor() (peakPressureBonus, eerder/sterker
// bij bevestigde stijging) en de late-commit-decay (eerder/steiler afbouwen
// bij bevestigde, veilige afvlakking). Zie FCLvNextTrends.kt voor de fit zelf.
// ─────────────────────────────────────────────
private const val CURVE_FIT_MIN_R2 = 0.90            // onder deze R² wordt de fit niet vertrouwd
// 14/08/2026 — zie kdoc bij recentCurveFitR2History/de toepassing
// bij episodeAnyRealDeliveryDone verderop: bewust een STUK losser dan
// CURVE_FIT_MIN_R2 hierboven — dat is de drempel voor "vertrouw deze fit
// als bevestiging van een omslag", dit hier is alleen "was er de laatste
// ~20-25 minuten duidelijk sensorruis (compression-low-signatuur)". Bij
// een compression-low + snap-back terug (14/8 04:48-analyse) zakte de fit
// tot 0.25-0.57; bij alle 8 andere onderzochte, legitieme momenten bleef
// de laagste waarde in dit venster >=0.70. 0.50 zit met ruime marge
// daartussen.
private const val EARLY_DELIVERY_MIN_RECENT_R2 = 0.50
// ── EarlyBoost-veto bij afwezig/zwak maaltijdsignaal (07/09/2026, de gebruiker) ──
// AANLEIDING: incident 15:49-16:04 — een vlakke BG-schommeling (5,8→6,3 mmol,
// nooit meer dan 0,87 mmol boven target) werd bij 15:54 als UNCERTAIN-maaltijd
// gezien en kreeg de volle EarlyBoost-vermenigvuldiger (×2,75), samen 1,39U
// insuline, terwijl rise_since_meal_start achteraf maar 0,06 mmol bleek —
// geen echte maaltijd. Resultaat: een hypo die gecorrigeerd moest worden.
//
// Backtest op de meegeleverde week-CSV (154 cycli met boostActive=true) liet
// twee aparte gaten zien in de bestaande boostActive-voorwaarden (regel
// ~3389 hieronder), die tot nu toe uitsluitend op de samengestelde `conf`-
// score leunden zonder een eigen ondergrens op het maaltijdsignaal zelf:
//  1. 26 van de 154 boosts vuurden terwijl mealSignal.state == NONE (de
//     maaltijd-detector zag HELEMAAL GEEN maaltijd) — de helft daarvan zelfs
//     bij een delta_target ONDER nul (BG op of onder target). Een "maaltijd-
//     boost" heeft dan aantoonbaar geen bestaansreden.
//  2. Bij mealSignal.state == UNCERTAIN (het stadium van het incident) lag
//     de mediane delta_target van de overige 45 boosts op 1,68 mmol — het
//     incident zelf zat daar met 0,82 mmol duidelijk onder (25e percentiel
//     lag op 0,90). Een harde ondergrens van 1.0 mmol sluit het incident en
//     vergelijkbare randgevallen uit, terwijl ~72% van de overige, kennelijk
//     legitieme UNCERTAIN-boosts in deze dataset erboven bleef.
// EEN LOSSE recentSlope-ondergrens (bijv. 2.5, elders in dit bestand als
// "duidelijke, actuele stijging" gebruikt bij stage2MinByAccel) bleek NIET
// bruikbaar hiervoor: bij CONFIRMED-episodes zat al de HELFT van de
// boostActive-cycli onder die 2.5-grens (mediaan recentSlope 4,04, maar 25e
// percentiel 2,51) — dat zou legitieme, bevestigde maaltijdrespons net zo
// hard geraakt hebben als het incident. delta_target + de meal-state zelf
// bleken een veel scherper onderscheid te geven dan recentSlope alleen.
private const val EARLY_BOOST_UNCERTAIN_MIN_DELTA_MMOL = 1.0
// 15/08/2026 — zie kdoc bij lastHypoActiveAt/de reentry-
// vrijstelling: backtest tegen 41 reentry-momenten (alle logs) vond 1
// geval (6/8 10:17) dat eigenlijk een post-hypo-koolhydraatrebound was
// (hypo_active=True t/m 10:02, BG steeg daarna snel, reentry vuurde om
// 10:17) — de bestaande postHypoBrake vereist episodeHypoDebtU>0, wat
// hier 0 bleef (er werd nl. niets afgeknepen tijdens de hypo zelf, dus
// geen 'schuld' opgebouwd), dus dat mechanisme greep hier niet in. Een
// ongetemperde commit zo kort na een hypo is te riskant (diezelfde
// episode eindigde alsnog met BG 3,4 kort erna) — vandaar deze
// aparte, eenvoudige tijd-gebaseerde grens.
private const val POST_HYPO_REENTRY_GUARD_MINUTES = 30

// 15/08/2026 — koekje-episode (15/8 17:03-19:31): vroegeStijging en de
// reentry-vrijstelling gaven kort na elkaar (17:48 en 18:18) allebei een
// volledig ongetemperde reset, terwijl de daadwerkelijk waargenomen stijging
// (delta_target) nooit boven 2,26 kwam. Losstaand van de vroegeStijging-
// timing-fix hieronder (VROEGE_STIJGING_ACCEL_DECLINE_FRACTION) — dit vangt
// het STAPELEN van meerdere volledige resets op een bescheiden, uitgetopte
// stijging, ongeacht welk mechanisme de reset geeft.
//
// Uitgebreid tegen de hele historie (27/7-15/8, alle vergelijkbare momenten)
// getest: een variant die AL bij het eerste teken van een verhoogde
// dosis/stijging-verhouding ingrijpt (of die op alle commits toepast, niet
// alleen resets) blijkt niet te onderscheiden tussen dit koekje en de
// legitieme, eerder bevestigde pizza-episode (14/8) — beide hebben op hun
// eigen piekmoment een vergelijkbare verhouding. Pas als die verhouding
// MINSTENS 15 minuten ononderbroken verhoogd heeft gestaan vóórdat een
// volgende volledige reset vuurt, is het onderscheid met de pizza-episode
// (waar resets elkaar te snel opvolgen om die 15 minuten op te bouwen)
// betrouwbaar. Resultaat: raakt bij het koekje alleen de reentry-reset om
// 18:18 (0,30U→0,12U); pizza- en 31/7-episode blijven in de backtest
// volledig ongemoeid (0,00U verschil).
private const val DOSE_RATIO_FLOOR_DELTA = 1.5     // ondergrens voor de noemer (mmol), voorkomt deling door bijna-nul
private const val DOSE_RATIO_THRESHOLD = 1.5       // vanaf deze verhouding (cumulatieve dosis / grootste tot-nu-toe-waargenomen delta_target) telt de tijd mee
private const val DOSE_RATIO_SUSTAIN_MIN = 15.0     // minuten die de verhouding ononderbroken boven de drempel moet hebben gestaan
private const val DOSE_RATIO_DAMPING = 0.4          // resterende factor op een reset die deze eis niet haalt (dus 60% gedempt)

// 15/08/2026 — apart, tweede incident dezelfde avond (20:33-21:04):
// vroegeStijging vuurde om 20:44 (sustainedHighSlopeMinutes net over de
// 15-minutendrempel) met een volledige reset (3,36U) — maar op dat moment
// was de stijging zelf AL aan het uittoppen: ctx.acceleration daalde die
// cyclus al van een piek van 0,65 naar 0,33 (BG 8,2→8,3, vrijwel vlak; de
// eerstvolgende cyclus daalde BG alweer). De bestaande !curveConfirmtOmslag-
// check (20/07/2026) greep hier niet op tijd in, omdat curveAcceleration
// (de gefitte, dus vertraagde variant) pas 1-2 cycli later negatief werd
// (curve_fit_r2 bleef intussen prima, 0.92-0.98 — geen ruis, puur een
// vertragingseffect van de curve-fit zelf). Gevolg: IOB liep op tot 6,5U
// en PEAK_IOB_BRAKE moest hard ingrijpen.
//
// Nieuw, onafhankelijk signaal — ctx.acceleration zelf, vergeleken met zijn
// EIGEN meest recente piek binnen de huidige aanhoudende stijging
// (recentAccelPeakInRise, zie declaratie/bijhouden bij sustainedHighSlopeMinutes)
// — reageert per definitie niet vertraagd, want het is de ruwe cyclus-op-
// cyclus versnelling zelf, niet een gefitte afgeleide daarvan. Tegen de
// volledige historie doorgerekend (29 vergelijkbare vroegeStijging-momenten,
// 27/7-15/8): blokkeert 4 momenten (incl. dit incident), en bij alle 4 was
// BG binnen 1-2 cycli daarna al aantoonbaar aan het dalen — dus telkens
// terecht. De eerder bevestigde, legitieme momenten (pizza-golf 2 14/8
// 20:48, 31/7 19:28, en het koekje's eigen 17:48-trigger, die via het
// aparte DOSE_RATIO-mechanisme hierboven wordt afgehandeld) blijven allemaal
// ongemoeid — daar lag ctx.acceleration op het triggermoment nog op of
// vlakbij zijn eigen recente piek.
private const val VROEGE_STIJGING_ACCEL_DECLINE_FRACTION = 0.55  // acceleratie mag tot deze fractie van zijn recente piek zakken
// 04/10/2026 (de gebruiker — maaltijd 4/10 17:18-17:38): de vroege-stijging-reset ging om 17:33 voor
// het eerst aan (ramp 35%), midden in de afbouw, terwijl recentSlope al van 6,4 (piek) naar 3,8 was
// gezakt. Gevolg: lateDecayMul 0,19 -> 0,30 en een commit van 0,99U op de top, even groot als de
// eerste (1,03U). De reset is bedoeld voor een stijging die nog volop doorgaat, niet voor een die al
// afremt. De ramp wordt daarom vloeiend verzwakt naarmate recentSlope verder onder zijn eigen piek
// in deze stijging zakt: volle sterkte vanaf 80% van de piek, nul op 55% of lager.
// Teruggerekend op 7 dagen log (56 ramp-cycli): terechte momenten (3/10 10:28, 2/10 19:03) zaten
// op 85-100% van de piek en blijven onaangetast; 17:33 (60%), 1/10 13:18 (52%) en 28/9 08:13 (67%) worden gedempt.
// ── Afremming-IOB-rem (04/10/2026, de gebruiker) ─────────────────────────────────────────────
// AANLEIDING: 4/10 17:33. Ook met de ramp-demping hierboven bleef een commit van ~0,6U over, terwijl er
// al 2,65U IOB stond (= 12 mmol daling bij ISF 4,6) en de BG op 7,3 net boven target zat. Zonder
// het diner dat daarna kwam was dit een hypo geworden (BG zakte tot 4,7).
// Extra vloeiende demping, maximaal DECEL_IOB_BRAKE_MAX_CUT (0,50 = commit nooit meer dan gehalveerd), alleen als ALLE drie
// gelden: stijging remt af (recentSlope/piek van 0,85 -> 0,55), veel werkzame insuline (IOB x ISF van 8 -> 16 mmol),
// en BG dicht bij target (volle werking tot target+3,0, nul vanaf target+6,0). Zo blijft een grote maaltijd met hoge BG
// ongemoeid (10/2 19:43 en 20:13 op 12-15 mmol worden niet geraakt).
// Teruggerekend op 7 dagen (145,6U commit in CONFIRMED-maaltijden): 18 momenten gedempt, totaal -3,3U; 4 daarvan hadden
// daarna nog 1,6-2,2 mmol stijging (dosis 0,3-1,2U, gedempt met 12-38%), 14 niet.
// ── Bevroren-BG-invoer-bewaking (05/10/2026, Gijs' log 4a3555) ──────────────────────────────
// AANLEIDING: 4/10 21:11-22:28 bleef bg_mmol 77 min lang exact 8,5 (recent_slope 7,83, recentDelta5m 0,65 en
// curve_acceleration 18,62 ook niet meer veranderend) terwijl de horloge-BG (AAPS) daalde tot 3,8 en daarna 3,5.
// FCL doseerde in die tijd 17,7U. Zelfde patroon 5/10 19:09-19:44: bg 11,4 bevroren, terwijl de echte BG naar
// 16 steeg (FCL reageerde daardoor te laat). In Gijs' log komt dit 9x voor (28/9-5/10), bij Ecko 1x (0,32U).
// Signatuur: bgNow identiek aan de vorige cyclus terwijl recentDelta5m (|waarde| >= 0,3) nog beweging meldt.
// Een echte sensor geeft dat niet: identieke BG betekent delta 0. Bij FROZEN_BG_MIN_STREAK opeenvolgende
// cycli (3 identieke waarden) wordt er niet meer gedoseerd tot de BG weer verandert.
private const val FROZEN_BG_MIN_ABS_DELTA5M = 0.3
private const val FROZEN_BG_MIN_STREAK = 2
private const val FROZEN_BG_SAME_EPS = 0.05
private const val DECEL_IOB_BRAKE_MAX_CUT = 0.50

// v140 (09/10/2026): micro-dosis blokkeren onder target kort na een lage waarde.
private const val MICRO_RECENT_LOW_READINGS = 6   // ~30 minuten
private const val MICRO_RECENT_LOW_MMOL = 4.6

// v140 (09/10/2026): afbouw naar de top op basis van de laatste echte 5-minuten-stap.
// 9/10 12:48: stap +0,3 na +0,5 (60%), maar recentSlope stond op 90% van de piek, dus
// geen rem en 2,34 U op de top. Deze rem kijkt naar de stap zelf (loopt niet achter).
private const val STEP_DECEL_MIN_MAX_STEP = 0.4   // mmol/5 min: alleen bij een echte stijging
private const val STEP_DECEL_RATIO_HIGH = 0.85    // stap/max-stap: vanaf hier geen rem
private const val STEP_DECEL_RATIO_LOW = 0.55     // stap/max-stap: op of onder dit punt volle rem
private const val STEP_DECEL_MAX_CUT = 0.60
private const val STEP_DECEL_WINDOW_READINGS = 8  // ~40 minuten terugkijken voor de max-stap
private const val DECEL_IOB_BRAKE_RATIO_HIGH = 0.85
private const val DECEL_IOB_BRAKE_RATIO_LOW = 0.55
private const val DECEL_IOB_BRAKE_COVER_LOW_MMOL = 8.0
private const val DECEL_IOB_BRAKE_COVER_HIGH_MMOL = 16.0
private const val DECEL_IOB_BRAKE_NEAR_TARGET_MMOL = 3.0
private const val DECEL_IOB_BRAKE_NEAR_TARGET_RAMP_MMOL = 3.0
private const val VROEGE_STIJGING_SLOPE_KEEP_LOW = 0.55  // recentSlope/piek: op of onder dit punt geen reset meer
private const val VROEGE_STIJGING_SLOPE_KEEP_HIGH = 0.80  // recentSlope/piek: vanaf dit punt volle reset
private const val VROEGE_STIJGING_ACCEL_PEAK_MIN = 0.30          // alleen toetsen als de piek zelf betekenisvol hoog was (voorkomt ruis-triggers bij zwakke stijgingen)

// ── Gedeelde, geleidelijke "commit-urgentie" (15/08/2026) ──────────
// AANLEIDING: golf 3 van de pizza-episode (14/8 22:53) miste isReentrySignal()
// se vaste drempels op een haar na (slope=0.55 vs eis 1.0, accel=0.09 vs eis
// 0.10) — terwijl BG toen al 13,3 mmol was, ruim boven de gebruikers eigen "liever
// niet boven 12"-grens. de gebruikers verzoek: de meeste drempels die bepalen of een
// redelijk grote commit gegeven wordt, moeten GELEIDELIJK versoepelen
// naarmate BG verder boven target komt — geen klif op één cyclus/honderdste
// afstand — én de drempel moet met het ingestelde target meeschuiven (dus
// niet op een vaste BG-waarde, maar op deltaToTarget: dat is al automatisch
// target-relatief, of target nu 5,0 of 6,5 is).
//
// Anker: de gebruikers eigen streefbeeld (BG<10 normaal, tot 11 kort acceptabel,
// liever niet boven 12 — behalve bij een enkele grote/vette maaltijd, dan
// is tot 12 acceptabel). Bij zijn eigen target (5,4 overdag) komt dat neer
// op delta≈4,6/5,6/6,6. COMMIT_URGENCY_DELTA_HIGH=6,6 is dus bewust gekozen
// als "vanaf hier volledig versoepeld" — bij een ander target schuift dit
// automatisch mee, want het is een delta, geen absolute BG-waarde.
private const val COMMIT_URGENCY_DELTA_LOW = 3.0   // hieronder: 0% urgentie, volle voorzichtigheid
private const val COMMIT_URGENCY_DELTA_HIGH = 6.6  // hierboven: 100% urgentie (~BG 12 bij target 5,4)

private fun commitUrgency(deltaToTarget: Double): Double =
    smooth01(
        (deltaToTarget - COMMIT_URGENCY_DELTA_LOW) /
            (COMMIT_URGENCY_DELTA_HIGH - COMMIT_URGENCY_DELTA_LOW)
    )

// (A) Reentry-detectie: bij volle urgentie versoepelen, nooit tot nul —
// er moet altijd nog EEN reële, niet-dalende stijging blijven (dit is en
// blijft "is dit een echte hernieuwde stijging", geen vrijbrief).
private const val REENTRY_SLOPE_MIN_FLOOR = 0.35
private const val REENTRY_ACCEL_MIN_FLOOR = 0.02
// Ook de "moet minstens X minuten sinds de laatste commit"-cooldown mag
// bij hoge urgentie korter — dit was letterlijk wat golf 3 om 22:58 blokkeerde
// (slope/accel waren toen al ruim over zelfs de STATISCHE eisen).
private const val REENTRY_MIN_MINUTES_SINCE_COMMIT_FLOOR = 10

// (B) Decay-vloer: bij volle urgentie mag de vloer bijna (niet volledig)
// naar geen afbouw meer — een kleine marge (0.85 i.p.v. 1.0) blijft bewust
// staan, dit is een DOORLOPEND mechanisme (elke commit, niet eenmalig zoals
// de vrijstellingen in v60-v63), dus iets terughoudender dan die eenmalige
// vrijstellingen.
private const val COMMIT_URGENCY_MAX_DECAY_FLOOR = 0.85
private const val CURVE_FIT_EARLY_TRIGGER_MMOL = 1.5 // max. vervroeging van de piekdruk-drempel
private const val TOPPING_OUT_HYPER_REF_MMOL = 10.0  // primaire streefgrens uit doel.txt
private const val TOPPING_OUT_MARGIN_MMOL = 1.5      // marge die "ruim onder" definieert
private const val TOPPING_OUT_MAX_DECAY_BOOST = 0.25 // max. extra steilheid op effectiveDecay

// ── Leeftijd-gedempte horizon voor de piekvoorspelling (20/07/2026) ──
// AANLEIDING: incident 20/07 08:52-09:12, 1 beker chocomel. riseFrac
// (hieronder bij hEff) bereikt zijn maximum zodra riseSinceStart 2,0 mmol
// haalt — bij een snelle-suiker-stijging (chocomel) gebeurt dat al binnen
// ~20 minuten. Op dat moment kreeg hEff bijna zijn volledige, nominale
// waarde, terwijl v (de snelheid) ook al zeer hoog was (5+ mmol/u-
// equivalent) — de ballistische projectie (bgNow + v·hEff) trok die hoge
// snelheid dus over bijna het volle uur door. Concreet: om 09:02 gaf dit
// predictedPeakBallistic=12,5 (!) voor een maaltijd die uiteindelijk op
// 8,0 piekte — EarlyBoost joeg op die 9,0-voorspelling (na correctie) en
// leverde 2,90U in die ene cyclus.
//
// Het bestaande iobScale-mechanisme verkort hEff al bij hoge IOB, maar
// IOB was op dat moment nog laag (0,18 ratio) — de opbouw van IOB als
// enige rem komt te laat voor een snelle stijging. Een op curve-
// versnelling gebaseerde rem (zoals de post-omslag-vloerverlaging van
// gisteren) bleek NIET te werken: curveAcceleration was op dit moment nog
// altijd stijgend (18,53, nog geen teken van afvlakken) — de versnelling
// bevestigde de snelle stijging pas ná de grote commits.
//
// OPLOSSING: hEff mag pas zijn volledige (leeftijd-onafhankelijke) waarde
// krijgen zodra de episode al een tijd loopt — een stijging die in 10-20
// minuten al 2 mmol heeft gehaald is minder bewezen "nog lang bezig" dan
// dezelfde stijging bereikt over 40+ minuten. AGE_FRAC_FLOOR (0,40)
// voorkomt dat een jonge, maar mogelijk wél groot wordende episode
// volledig kaalgeschoren wordt — puur vertragend, nooit blokkerend.
//
// Getest (doorgerekend op echte logdata, 3 episodes 20/07): bij het
// chocomel-incident daalt predictedPeak om 09:02 van 9,0 naar 8,08 (echte
// piek: 8,0) — nagenoeg exact. Bij de twee andere verhoogde-IOB-episodes
// van dezelfde dag (piek 9,0 resp. 8,8, ook allebei met een voorspelling
// die tot 0,9-1,0 mmol boven de uiteindelijke piek uitschoot) verbetert de
// voorspelling eveneens, zonder een tegenvoorbeeld van een langzame,
// legitiem grote maaltijd die hierdoor juist te laat zou worden herkend
// — al blijft dat een aandachtspunt om na oplevering in de gaten te
// houden.
private const val AGE_FULL_TRUST_MIN = 40.0   // minuten tot hEff volledig vertrouwd wordt
private const val AGE_FRAC_FLOOR = 0.40       // nooit verder inkrimpen dan dit

// ── Post-omslag vloer-verlaging (20/07/2026) ──────────────────────
// AANLEIDING: toppingOutBoost hierboven verhoogt effectiveDecay (de
// STEILHEID van de afbouw per commit), maar de daadwerkelijke ondergrens
// (decayFloor, zie hieronder bij lateDecayMul) reageert daar NIET op — die
// hangt alleen af van iobRatio/bgStijgtNogFors en zakt nooit onder 0.10.
// Concreet incident 19/07/2026 12:22-12:27: curveConfirmtOmslag was al TRUE
// (R²=0.999/0.998, curveAcceleration=-0.91/-2.62) — de bocht was dus met
// hoge zekerheid bevestigd — maar late_decay_mul stond al vast op zijn
// vloer (0.10) en toppingOutBoost was zelf verwaarloosbaar (+0.01, want
// predictedPeak=8.3 lag vlak tegen de 8.5mmol-marge aan waar die boost op
// schaalt). Resultaat: 1,93U en 1,55U werden alsnog gegeven NA een met
// hoge zekerheid bevestigde omslag, IOB liep door naar 6,62U, en de BG
// zakte daarna hard door richting een dreigende hypo.
//
// OPLOSSING: zodra curveConfirmtOmslag TRUE is, mag de vloer zelf verder
// zakken — geschaald met hoe diep de omslag al is (|curveAcceleration|),
// niet met een harde knip op het moment van bevestigen. Dit raakt
// uitsluitend de vloer, niet de opbouwfase: bgStijgtNogFors (de vluchtklep
// voor een oprecht nieuwe/doorzettende stijging) vereist zelf expliciet
// !curveConfirmtOmslag, dus deze twee kunnen nooit tegelijk actief zijn —
// geen risico dat dit een echte tweede gang afknijpt.
private const val OMSLAG_DIEPTE_REF_MMOL = 3.0        // |curveAcceleration| voor volle verlaging
private const val POST_OMSLAG_MAX_FLOOR_CUT = 0.28    // max. verlaging van decayFloor
private const val POST_OMSLAG_ABSOLUTE_MIN_FLOOR = 0.04  // nooit volledig naar 0
// ── v88: smalle, IOB-gated tweede bodem voor lateDecayMul ──────────────────
// AANLEIDING: de BACKLOG-notitie bij commitDose verderop (v85, 30/08/2026)
// stelde een brede ondergrens over de HELE multiplier-stack voor (7 factoren
// samen, analoog aan Boost's AggressionBudget). Terugrekenen op de volledige
// historische CSV-set (9121 cycli, 27/07-30/08) liet zien dat dat idee bij
// nader inzien te grof was: van de 136 momenten waarop die stack onder 8%
// zakte terwijl BG fors boven target stond, had de mediane IOB-ratio daar al
// 0,55 — bij de meeste van die momenten was commitIobFactor dus TERECHT
// laag (er stond al veel insuline actief). Een blanco vloer had daar in
// 22,8% van de gevallen alsnog tot een lage waarde (<4,5 mmol) binnen 3 uur
// geleid, 11,4% zelfs tot een echte hypo (<4,0) — het zou dus regelmatig
// extra insuline hebben gegeven precies wanneer dat niet had gemoeten.
//
// Bij de kleine subgroep waar IOB WEL laag was (commitIobFactor ≥
// JOINT_FLOOR_MIN_COMMIT_IOB_FACTOR hieronder, n=10 in de dataset) bleek de
// onderdrukking in ALLE 10 gevallen te komen van lateDecayMul alléén, dat op
// zijn absolute bodem (POST_OMSLAG_ABSOLUTE_MIN_FLOOR hierboven, 0,04) bleef
// hangen terwijl BG nog altijd fors boven target stond — geen samenspel van
// meerdere factoren, dus geen aanleiding voor een generieke stack-vloer.
// Trefkans (BG bleef daarna stijgen): 70%. Geen van de 10 kreeg binnen 3 uur
// alsnog een lage waarde. Vandaar bewust een smalle, specifieke tweede
// bodem — alleen voor lateDecayMul, alleen wanneer IOB geen reden tot
// voorzichtigheid geeft. Zie de toepassing verderop, vlak vóór
// lastKnownLateDecayMul = lateDecayMul.
// ── Trickle-gate (v91, 02/09/2026 — herontwerp na v90-incident) ────
// AANLEIDING: v90 (02/09/2026, eerste poging) gebruikte een simpele,
// PERMANENTE per-episode vlag: zodra lateDecayMul ooit <=0,10 was geweest,
// mocht alleen nog reentry een nieuwe commit toestaan. Dat werkte voor het
// oorspronkelijke probleem (2/9 06:59-08:00, 0,66U aan late, ruis-getriggerde
// na-commits tijdens een echt rustig plateau), maar bleek FOUT in een tweede
// scenario diezelfde dag: episode 13:04-13:39, waar lateDecayMul al na 5
// commits op 0,04 stond terwijl BG nog volop en versnellend doorsteeg
// (8,3->10,1 mmol, 13:14-13:29). De vlag blokkeerde toen alle gewone commits
// tijdens die echte, actieve stijging; toen reentry uiteindelijk vuurde,
// reset de bestaande reentry-logica lateDecayMul terug naar bijna 1,0 (by
// design, voor een échte tweede golf) en leverde de opgekropte behoefte in
// één klap: 2,99U om 13:34 — een dosis die de gebruiker nog nooit in die
// mate had gezien. Root cause: een LAGE lateDecayMul betekent niet
// automatisch "we zitten na de piek in een rustig plateau" — het kan ook
// puur komen doordat er al veel commits zijn geweest tijdens een nog
// actieve, doorgaande stijging (de teller-gebaseerde afbouw kent geen
// "zijn we voorbij de piek?"-besef).
//
// OPLOSSING (v91): geen permanente vlag meer, maar een LEVENDE, elke cyclus
// opnieuw bepaalde check — en een tweede voorwaarde die specifiek onderscheidt
// "voorbij een lokale piek" van "nog aan het stijgen": ctx.deltaToTarget mag
// niet hoger zijn dan de tot nu toe in deze episode bereikte episodeMaxDeltaTargetSoFar
// (bestaand, elders al bijgehouden veld — zie de DOSE_RATIO-sectie verderop).
// Zolang delta_target een NIEUWE episode-high zet, is er per definitie geen
// sprake van een afgezakt plateau, ongeacht hoe laag lateDecayMul toevallig
// staat — de gate blijft dan uit. Zodra delta_target niet meer boven het tot
// dusver bereikte maximum uitkomt (het echte omslagpunt), EN lateDecayMul
// diep is, mag de gate weer aanslaan.
//
// Backtest (13+ dagen samengevoegde data, 20/8-2/9): met deze voorwaarde is
// het fout-geblokkeerde volume (cycli geblokkeerd terwijl delta_target zelf
// een nieuwe episode-high was) op de VOLLEDIGE dataset 0,00U — inclusief
// beide incident-episodes van 2/9 expliciet nagerekend: het oorspronkelijke
// trickle-patroon (06:59-08:00) wordt nog steeds volledig geblokkeerd, de
// 13:04-13:39-episode wordt nu GEEN ENKELE cyclus geblokkeerd. Legitiem
// trickle-volume dat nog wél wordt tegengehouden: ca. 12U over 13+ dagen
// (minder dan de eerdere, te brede v90-poging blokkeerde — bewust
// conservatiever na dit incident).
private const val LATE_DECAY_DEEP_THRESHOLD = 0.10

private const val JOINT_FLOOR_MIN_COMMIT_IOB_FACTOR = 0.80       // IOB-rem nauwelijks actief (r ≲ iobStart)
private const val LATE_DECAY_SECONDARY_FLOOR = 0.15              // was POST_OMSLAG_ABSOLUTE_MIN_FLOOR (0,04) in dit gat
private const val LATE_DECAY_SECONDARY_FLOOR_MARGIN_MMOL = 3.0   // zelfde "fors boven target"-maat als bgStijgtNogFors elders
// 20/07/2026: gedeeltelijke, vroegere versie van de post-omslag
// verlaging — al actief zodra omslagBijnaBevestigd waar is (curve-
// versnelling minstens 45% afgenomen, nog wel positief), niet pas bij
// de volledige bevestiging. Bewust een vaste, bescheiden fractie i.p.v.
// een dieptemeting zoals bij curveConfirmtOmslag — omslagBijnaBevestigd
// heeft geen natuurlijke "diepte"-maat, en dit moet een zachte,
// voorzichtige nudge blijven, geen tweede volledige rem. Anders dan een
// vroege IOB/ISF/BG-projectie is dit gebaseerd op de curve-fit zelf (de
// stijging vertraagt aantoonbaar), dus minder gevoelig voor het
// koolhydraten-blinde-vlek-probleem (zie kdoc bij bgStijgtNogFors) dan
// een projectie zou zijn.
private const val OMSLAG_BIJNA_PARTIAL_FRACTIE = 0.28  // 28% van het volle effect
// 20/07/2026: AANLEIDING — echte episode 19/07 15:17-16:32:
// curveAcceleration werd tijdelijk sterk negatief (tot -17,41) tijdens een
// gewone vertraging BINNEN een doorlopende stijging (een tussenstap in de
// absorptie, geen echte piek — de BG bleef de hele tijd stijgen, van 8,0
// naar uiteindelijk 9,7+, met slope die nooit onder de 3 kwam). De post-
// omslag-vloerverlaging hierboven greep hier onterecht in en hield
// commits ruim 20 minuten op hun minimum, precies toen een echte tweede
// golf op gang kwam. Onderscheid met een échte piek (zoals het 12:22-
// 12:27-incident dat deze vloerverlaging oorspronkelijk motiveerde): bij
// een échte piek blijft curveAcceleration verder verdiepen (elke cyclus
// negatiever); bij een tijdelijke vertraging herstelt hij (wordt minder
// negatief) al binnen 1-2 cycli. Een vaste marge (i.p.v. simpelweg "nam
// toe") filtert normale ruis tussen twee opeenvolgende cycli uit.
private const val CURVE_ACCEL_HERSTEL_MARGIN = 2.0

// ── Directe omslag-rem, vloer-onafhankelijk (20/07/2026) ──────────────
// AANLEIDING: audit-vraag "reageert het algoritme hard genoeg zodra er
// harde aanwijzingen zijn (herstel vs. echte daling)". Twee gaten
// gevonden in echte logdata (20/07, 20-7 14.40-csv, week 13-20/07):
//
// GAT 1 — vroegeStijgingBevestigd (zie verderop) reset lateDecayMul naar
// 1.0 op basis van ctx.acceleration > 0.0, een ANDER (eenvoudiger)
// signaal dan ctx.curveAcceleration/curveConfirmtOmslag hierboven, en
// checkte curveConfirmtOmslag nergens. Voorbeeld 17/07/2026 11:03:40Z:
// curveAcceleration=-2,36 (R²=0,999 — bocht met hoge zekerheid
// bevestigd) maar ctx.acceleration=+0,07 (nog net positief) — de reset
// vuurde, late_decay_mul werd 1,00, en er ging 4,90U uit vlak ná een
// bevestigde omslag. Opgelost: vroegeStijgingBevestigd vereist nu ook
// !curveConfirmtOmslag (zie kdoc daar). Omdat curveConfirmtOmslag
// curveAcceleration<=0 vereist en vroegeStijgingBevestigd altijd
// ctx.acceleration>0 vereiste, raakt dit uitsluitend de gevallen waarin
// de twee signalen UITEENLOPEN (precies de bug) — een oprechte
// hernieuwde stijging (beide signalen positief) wordt nooit geraakt.
//
// GAT 2 — de post-omslag-vloerverlaging hierboven (OMSLAG_DIEPTE_REF_MMOL
// e.v.) verlaagt alleen de VLOER (decayFloor); als de ruwe, nog niet-
// afgevlakte waarde (1 - effectiveDecay×(commitNr-1)) daar al ver boven
// zit — typisch bij lage commitNr — verandert de vloerverlaging dus
// niets. Voorbeeld 15/07/2026 17:42:02Z: curveAcceleration=-6,97 (sterk
// bevestigde omslag), BG al 10,0, IOB al 6,22U — toch ging er nog 1,79U
// uit met late_decay_mul=0,30, want de vloer (na verlaging ver onder
// 0,30) was hier simpelweg niet de bottleneck. In dezelfde dataset bleek
// late_decay_mul bij lage commitNr herhaaldelijk vast te lopen op exact
// 0,30, ONGEACHT hoe diep curveAcceleration al was (-1,54 tot -6,97) —
// de vloerverlaging schaalt wél mee met de diepte, maar had daar in de
// praktijk geen enkel effect.
//
// OPLOSSING: een DIRECTE, vermenigvuldigende rem op lateDecayMul zelf
// (niet op de vloer), die ongeacht commitNr, effectiveDecay of de
// vloer al bindend is, altijd evenredig met de al berekende omslagDiepte
// aangrijpt. Hergebruikt bewust dezelfde omslagDiepte (dus ook dezelfde
// curveAccelHerstellend-vrijstelling hierboven — geen nieuw risico op
// het al opgeloste 15:42-16:12-fout-positief) en dezelfde
// POST_OMSLAG_ABSOLUTE_MIN_FLOOR als ondergrens, zodat dit nooit verder
// afknijpt dan de al geaccepteerde veiligheidsgrens.
private const val POST_OMSLAG_DIRECT_CUT_FRACTIE = 0.60  // max. extra vermenigvuldigende rem bij volle omslagDiepte

// ── Zacht bijstel-mechanisme: vroege schatting van totale episode-
// behoefte (21/07/2026) ────────────────────────────────────────
// AANLEIDING: onderzoeksvraag of curve-vorm vroeg in een episode iets kan
// zeggen over hoeveel insuline de HELE maaltijd uiteindelijk nodig heeft —
// niet om harder/vroeger te doseren (dat doet earlyBoostFactor al), maar
// om de LATE-commit-afbouw slimmer te maken dan de vaste factor die er nu
// staat. Doorgerekend op de week 14-21/07 (70 episodes, 37 met een
// zinvol totaal ≥0,3U en duur ≥25 min, minutes_since_meal_start als
// episodegrens): bij t=10-15 min is de samenhang tussen vroege signalen
// en de uiteindelijke episode-totaaldosis zwak (R²≈0,21-0,33) — dat
// dekt de eerdere bevinding dat de eerste minuten weinig onderscheidend
// zijn. Bij t=20-25 min ontstaat een reële, KRUISGEVALIDEERDE (leave-
// one-out) samenhang: ctx.slope op t=25min alleen geeft LOOCV-R²≈0,44 —
// het beste enkelvoudige signaal, en meerdere signalen combineren maakt
// het bij deze steekproefgrootte (n=37) juist SLECHTER (overfitting).
// Mediane absolute voorspelfout ~1,1U (spreiding 0,5-1,8U) — bruikbaar
// als RICHTING, niet als precisiegetal. Vandaar bewust geen hard gedeeld
// budget, maar een bescheiden, additieve bijstelling op effectiveDecay
// (dezelfde plek als budgetDecay/toppingOutBoost hierboven), pas actief
// ná TOTAL_NEED_MIN_AGE_MINUTES (voordien is er domweg te weinig
// signaal) en begrensd tot een fractie van de totale decay-ruimte.
// SLOPE_LOW_REF/HIGH_REF zijn de p10/p90 van ctx.slope op t=25min uit
// dezelfde 37 episodes — dus data-gegrond, geen ronde aannames.
private const val TOTAL_NEED_MIN_AGE_MINUTES = 20.0    // vóór deze leeftijd geen signaal, dus geen bijstelling
private const val TOTAL_NEED_SLOPE_LOW_REF = 0.5       // p10 van slope@25min in kleine episodes
private const val TOTAL_NEED_SLOPE_HIGH_REF = 4.9      // p90 van slope@25min in grote episodes
private const val TOTAL_NEED_MAX_EXTRA_DECAY = 0.12    // max. extra effectiveDecay bij een kleine-episode-schatting

// ── Vroege-stijging-bevestiging (14/07/2026) ──────────────────────────
// Los van bgStijgtNogFors (die is en blijft bedoeld voor hernieuwde stijging
// NA een afvlakking, bijv. een 2e gang — zie kdoc bij vroegeStijgingBevestigd
// verderop). Dit mechanisme lost een ander, veelvoorkomender probleem op:
// bij een normale, doorlopende stijging (géén meervoudige maaltijd) bleef de
// "echte" grote commit té laat komen, omdat de afbouw-teller puur op
// commit-nummer werkt en bgStijgtNogFors pas afgaat zodra BG al absoluut
// target+3 mmol gepasseerd is — vaak pas ruim ná het moment waarop de
// stijging allang overtuigend bevestigd was. Zie overdracht 14/07/2026 voor
// de volledige analyse (maaltijd 05:12-05:52, vervroegde commit ~13-19 min).
private const val VROEGE_STIJGING_SUSTAIN_MIN = 15.0      // min. aanhoudend hoge slope vereist (sustainedHighSlopeMinutes)
// v120 (17/09/2026, de gebruiker) -- over hoeveel minuten de vroegeStijging-
// afbouw-reset nu geleidelijk oploopt (was: instant in 1 cyclus). Zie kdoc bij
// vroegeStijgingBevestigdSinds/vroegeStijgingRampFrac in de hoofdklasse.
//
// v120b (17/09/2026, de gebruiker, n.a.v. Rick's csv 17/9 19:13) -- VASTE
// OPBOUWTIJD VERVANGEN DOOR EEN OP recentSlope GESCHAALDE (18/09/2026) --
// AANLEIDING: Rick's maaltijd 17/9 18:33-19:18 (recentSlope 13-14 mmol/u,
// zeer duidelijke, snelle stijging) kreeg met de vaste 10 minuten pas 50% van
// de reset-sterkte na 1 cyclus -- bij zo'n onmiskenbaar signaal onnodig
// voorzichtig, met als reëel risico een hogere/langere piek omdat er relatief
// te weinig vroeg gegeven wordt. Tegelijk was de trage, 10-minuten-opbouw
// bewust zo gekozen voor het oorspronkelijke geval (Ecko 17/9 18:29,
// recentSlope ~7,5 -- een veel minder eenduidig signaal) waar snel volledig
// loslaten juist het probleem was.
// OPLOSSING: de opbouwtijd zelf schaalt nu met recentSlope -- hoe sneller/
// onmiskenbaarder de stijging, hoe korter de opbouw. Bij recentSlope<=
// VROEGE_STIJGING_RAMP_SLOPE_LOW blijft de volledige, voorzichtige
// VROEGE_STIJGING_RAMP_MIN_SLOW-opbouw gelden (Ecko's geval blijft vrijwel
// ongewijzigd: ~8,7 min i.p.v. 10); bij recentSlope>=
// VROEGE_STIJGING_RAMP_SLOPE_HIGH krimpt de opbouw tot
// VROEGE_STIJGING_RAMP_MIN_FAST (Rick's geval: ~2,6 min, dus al binnen 1
// cyclus vrijwel volledig op kracht). Nooit sneller dan dit floor, dus nooit
// een instante 1-cyclus-sprong zoals de oude code.
private const val VROEGE_STIJGING_RAMP_MIN_SLOW = 7.0  // v140: was 10 (eerder geven, de stap-afbouw beschermt de top)
private const val VROEGE_STIJGING_RAMP_MIN_FAST = 2.0
private const val VROEGE_STIJGING_RAMP_SLOPE_LOW = 5.0    // mmol/u -- onder dit punt blijft de volledige, trage opbouw gelden
private const val VROEGE_STIJGING_RAMP_SLOPE_HIGH = 15.0  // mmol/u -- vanaf dit punt geldt de snelste opbouw
private const val VROEGE_STIJGING_PLATEAU_SLOPE = 1.0     // mmol/u — onder deze ctx.slope geldt de stijging als afgevlakt; opent de deur weer voor een eventuele 2e gang

// 19/09/2026 (de gebruiker — analyse maaltijd 18/9 18:04-18:29): vroegeStijgingBevestigdSinds
// (declaratie verderop) werd tot nu toe al bij ÉÉN cyclus waarin vroegeStijgingBevestigd
// false was, direct teruggezet naar null — dus de opbouw moest daarna weer helemaal
// opnieuw beginnen. Concreet incident: curveConfirmtOmslag (onderdeel van
// vroegeStijgingBevestigd, zie daar) stond 18:14-18:29 vier cycli ACHTER ELKAAR op
// true, puur door een kortstondige knik in de nog jonge curve-fit (weinig
// datapunten) — terwijl de BG intussen gewoon doorsteeg (6,5->6,4->6,7->7,4 mmol)
// en curve_fit_r2 hoog en betrouwbaar bleef (0,95-0,997). Dezelfde soort
// ruis-gevoeligheid als bij decelTriggered (computePeakBrake(), 01/08/2026), en
// dezelfde oplossing: pas na VROEGE_STIJGING_RESET_CONFIRM_CYCLES achtereenvolgende
// cycli met vroegeStijgingBevestigd=false telt dat als een echte, bevestigde
// afvlakking i.p.v. na de eerste losse cyclus.
private const val VROEGE_STIJGING_RESET_CONFIRM_CYCLES = 2

// ── Nieuwe-maaltijd trog-detectie (RONDE 33, 03/08/2026, de gebruiker) ──────────────
// Zie de uitgebreide kdoc bij declineStreakMinutes/nieuweMaaltijdTrogBevestigd
// hieronder voor de volledige aanleiding (3/8 12:18-15:28-incident) en de
// tegen 5 dagen echte data (30/07-3/08, code-versie v51) doorgerekende
// kalibratie. Kernidee: alleen een volle "nieuwe maaltijd"-reset toestaan als
// (1) er een ECHTE, aaneengesloten daling is geweest sinds de vorige reset
// (geen korte dip), gevolgd door (2) een nieuwe, aantoonbaar STEILE stijging
// — niet zomaar "een tijdje positieve acceleratie", dat bleek in de
// doorrekening een te traag/onbetrouwbaar signaal (3 van de 9 kandidaten met
// die lossere eis waren achteraf risicovol, zie kdoc bij de toepassing).
private const val NIEUWE_MAALTIJD_DECLINE_SLOPE_MAX = -1.0      // mmol/u — recentSlope onder dit niveau telt mee voor de trog
private const val NIEUWE_MAALTIJD_DECLINE_DELTA5M_MAX = -0.15   // mmol/5m — alternatieve trog-voorwaarde
private const val NIEUWE_MAALTIJD_DECLINE_MIN_MINUTES = 20.0    // min. aaneengesloten daal-tijd vereist
private const val NIEUWE_MAALTIJD_DECLINE_MIN_DROP = 1.0        // mmol — min. daling t.o.v. het lokale hoogtepunt sinds de trog-start
// 3/12/2026: the hard gates on slope (3.0), recentSlope (4.0) and iobRatio (0.30) are now a gradual weight, see NewMealReset.
private const val NIEUWE_MAALTIJD_COMMIT_NR_MIN = 4             // alleen relevant als het gewone eenmalige mechanisme (vroegeStijgingBevestigd) al aantoonbaar verbruikt is
private const val NEW_MEAL_FULL_WEIGHT = 0.999       // from this weight the reset is the full, old one
private const val NEW_MEAL_MIN_WEIGHT = 0.02         // below this weight nothing is changed
private const val NIEUWE_MAALTIJD_COOLDOWN_MIN = 30            // min. minuten tussen twee nieuwe-maaltijd-resets (voorkomt herhaald vuren binnen dezelfde stijging)

// ── Vroege dosis bij bevestigde stijging (12/10/2026) ─────────────────────
// Idee: dezelfde insuline, maar eerder. Na de eerste commit knijpt de taper-clamp
// de dosis vaak naar ~0,15 U terwijl finalDose 1-5 U is. Hierdoor komt de insuline
// pas als BG al bijna 10 is. Deze regel geeft in het begin van een BEVESTIGDE
// stijging een deel van finalDose eerder. Het totaal blijft gelijk: de extra eenheden
// tellen mee als IOB, dus de bestaande afbouw geeft later minder.
// Backtest (Rick/Gijs/Ecko, 7 dagen): 35-75% van de triggers is een vals alarm
// (stijging stopt). Daarom: strenge trigger, BG-ondergrens en een plafond per episode.
private const val FRONTLOAD_FRACTION = 0.5            // deel van finalDose dat eerder mag komen
private const val FRONTLOAD_MAX_PER_CYCLE_U = 1.0     // plafond voor de dosis in één cyclus
private const val FRONTLOAD_MAX_EXTRA_PER_EPISODE_U = 0.6  // totaal extra boven de gewone dosis, per episode
// Dynamische grenzen: elk van de vijf signalen geeft een gewicht van 0 tot 1 (smoothRamp).
// Het zwakste gewicht (minimum) bepaalt hoeveel van de vroege dosis meegaat. Zo is er geen
// harde aan/uit-grens: bij 0,5 gewicht komt de helft van de extra dosis, bij 0 niets.
private const val FRONTLOAD_DELTA5M_FROM = 0.3          // mmol/5m: stijging, gewicht begint
private const val FRONTLOAD_DELTA5M_TO = 0.5            // gewicht volledig
private const val FRONTLOAD_IOB_RATIO_FROM = 0.45       // alleen bij weinig IOB: gewicht begint
private const val FRONTLOAD_IOB_RATIO_TO = 0.25         // gewicht volledig
private const val FRONTLOAD_PROJ_MIN_FROM = 6.0         // mmol: zonder insuline blijft BG hierboven, gewicht begint
private const val FRONTLOAD_PROJ_MIN_TO = 8.0           // gewicht volledig
private const val FRONTLOAD_BG_FROM = 7.0               // mmol: 1 mmol extra daling mag nooit een hypo geven
private const val FRONTLOAD_BG_TO = 8.0                 // gewicht volledig
private const val FRONTLOAD_ABOVE_TARGET_FROM = 0.5     // mmol boven target
private const val FRONTLOAD_ABOVE_TARGET_TO = 1.5       // gewicht volledig
private const val FRONTLOAD_MIN_WEIGHT = 0.15         // onder dit gewicht doet de regel niets

// ── Late re-entry vloer afbouwen (15/10/2026) ─────────────────────────────
// AANLEIDING: 15/10 13:23-13:33 (Ecko): re-entry stond 5 cycli aan, bij elke cyclus werd de
// vroege dosis opnieuw gestart als "stage 1" met doel 3,2 / 2,7 / 2,5 U. De BG steeg toen nog
// maar 0,14-0,20 per 5 min, de top kwam 10-20 min later. Er ging 3,35 U in op de top.
// Regel: in een re-entry, 30+ min na de maaltijdstart, telt de vloer maar voor een deel mee.
// Het deel volgt de stijging (recentDelta5m) met een gladde ramp. Een echte nieuwe piek
// (stijging 0,45+ per 5 min) houdt de volle vloer. Aan het begin van een maaltijd doet dit niets.
private const val LATE_REENTRY_MIN_MEAL_MIN = 30        // min na maaltijdstart waarna de regel meedoet
private const val LATE_REENTRY_DELTA5M_FROM = 0.10      // mmol/5 min: vloer-gewicht 0
private const val LATE_REENTRY_DELTA5M_TO = 0.45        // mmol/5 min: vloer-gewicht 1

// ── Override: afbouw van de factor + IOB-plafond bij afvlakkende stijging (16/10/2026) ──
// AANLEIDING: maaltijd 16/10 13:25-15:00 met override (portie 5 U + factor 150%). Om 14:35 kwam
// er 3,28 U bij (IOB al 5,8, stijging zakte al af); IOB op de top 8,6 U, daarna BG 4,4.
// Gewone lunches van de gebruiker hadden 4-6 U IOB op de top.
// De factor-afbouw werkt ALLEEN bij een actieve override (factor > 100%). Het IOB-plafond geldt voor
// ELKE maaltijd (17/10/2026, backtest op 137 episodes van 7 dagen: 6 maaltijden geraakt, geen enkele
// met een duidelijk hogere piek erna). Beide kunnen een dosis alleen verlagen, nooit verhogen.
// "Stijging" = recentDelta5m gedeeld door de hoogste recentDelta5m van deze maaltijd.
/** Maaltijd moet minstens zo lang lopen voor deze regels. */
private const val OVR_LATE_MIN_MEAL_MIN = 30

/**
 * Own clock of card 12 (30/12/2026, de gebruiker) -- see the kdoc at bigMealOwnStartAt.
 * The window in which the lowest BG is kept, so a restart begins at the trough.
 */
private const val BIG_MEAL_LOW_WINDOW_MIN = 30

/**
 * From this weight of [NewMealReset] the own clock of card 12 restarts. 0.60 sits under the 0.83 that the biscuit
 * of 30/12 scored and above the 0.51 of the cycle before it, so the restart lands on the cycle where the new meal
 * is clear and not on the first hint of it.
 */
private const val BIG_MEAL_RESET_WEIGHT = 0.60
/** Hoogste recentDelta5m in de maaltijd moet minstens dit zijn, anders is "afvlakken" niet te meten. */
private const val OVR_LATE_MIN_PEAK_DELTA = 0.30
/** Factor-afbouw: bij stijging >= TO is de factor vol, bij <= FROM is hij helemaal afgebouwd. */
private const val OVR_FADE_RATIO_FROM = 0.50
private const val OVR_FADE_RATIO_TO = 0.85
/** Factor waar het naartoe loopt als er al een portie is afgeleverd (terugbetaling). Anders 1,0. */
private const val OVR_FADE_FLOOR_AFTER_PORTION = 0.70
/** Afgeleverde portie (U) vanaf waar de factor onder 1,0 mag zakken. */
private const val OVR_FADE_MIN_PORTION_U = 1.0
/** Plafond wordt gezet zodra de stijging onder dit aandeel van de hoogste zakt. */
private const val OVR_CEIL_ARM_RATIO = 0.85
/** Plafond vervalt zodra de stijging weer boven dit aandeel komt (tweede golf). */
private const val OVR_CEIL_DISARM_RATIO = 0.95
/** Plafond = IOB op het moment van afvlakken + dit aandeel (met een minimum in U). */
private const val OVR_CEIL_ALLOWANCE_FRAC = 0.15
private const val OVR_CEIL_MIN_ALLOWANCE_U = 0.30
/** Plafond geldt maximaal zo lang (min) na het zetten, en alleen zolang de BG nog stijgt. */
private const val OVR_CEIL_WINDOW_MIN = 45
private const val OVR_CEIL_MIN_DELTA5M = 0.05
/**
 * Plafond geldt alleen als de IOB de BG al ruim genoeg kan laten zakken: IOB x ISF moet minstens
 * zoveel keer groter zijn als het stuk BG boven target (min 1 mmol). Zonder dit remde het plafond
 * op 10/10 21:58 een explosieve stijging (IOB 2,6 U, 'dekking' 1,5x) terwijl de BG nog 2 mmol steeg.
 */
private const val OVR_CEIL_MIN_COVER = 3.0

// ── Herstel-buffer na een bijna-hypo (12/10/2026) ─────────────────────────
// AANLEIDING: 12/10 22:23-22:38 (Ecko): BG zakte naar 4,7, daarna snel 4,9→7,9 (waarschijnlijk
// snelle koolhydraten). Het systeem las dit als maaltijd en gaf 7,4 U in 15 minuten.
// Regel: na een bijna-hypo (laagste BG in de laatste 90 min) is het totaal in een venster
// van 40 minuten beperkt tot een buffer. De buffer is DYNAMISCH:
//   - ernst: 0 bij laagste BG >= 5,2; 1 bij <= 4,4 (vloeiend).
//   - de ernst zakt weg naarmate het laagste punt langer geleden is: vol tot 30 min, 0 na 60 min.
//   - buffer in mmol: van 24 (geen bijna-hypo, ruim) naar 11 (diepe bijna-hypo), gedeeld door ISF -> eenheden.
//   - de buffer groeit mee met de stijging boven het laagste punt: x(1 + 0,5 * stijging/4 mmol).
// Backtest (7 dagen, 3 gebruikers): grijpt weinig in (0,2-1,9 U per dag ingehouden). Ecko 12/10
// 22:23-22:38 (laagste 4,7, ISF 3,7): buffer ~6 U i.p.v. de 7,4 U in 15 minuten.
// Het ingehouden deel is geen verlies: de loop rekent elke 5 min opnieuw en doseert later
// alsnog als de stijging doorzet.
private const val REBOUND_LOOKBACK_MIN = 90               // min: terugkijktijd voor het laagste punt
private const val REBOUND_SEVERITY_BG_FROM = 5.2          // mmol: laagste BG waarbij de ernst begint
private const val REBOUND_SEVERITY_BG_TO = 4.4            // mmol: laagste BG waarbij de ernst volledig is
private const val REBOUND_AGE_FADE_FROM_MIN = 60.0        // min geleden: ernst is dan 0
private const val REBOUND_AGE_FADE_TO_MIN = 30.0          // min geleden of korter: ernst volledig
private const val REBOUND_BUFFER_MMOL_NONE = 24.0         // mmol: buffer zonder bijna-hypo (ruim)
private const val REBOUND_BUFFER_MMOL_DEEP = 11.0         // mmol: buffer na diepe bijna-hypo
private const val REBOUND_RISE_GROWTH = 0.5               // extra buffer bij een stijging van REBOUND_RISE_FULL_MMOL (0,5 = +50%)
private const val REBOUND_RISE_FULL_MMOL = 4.0            // mmol stijging boven het laagste punt waarbij de buffer volledig gegroeid is
private const val REBOUND_WINDOW_MIN = 40                 // min: venster waarin de doses worden opgeteld
private const val REBOUND_MIN_SEVERITY = 0.05             // onder deze ernst doet de regel niets
// Hoeveel bgStijgtNogFors nog boven de normale afbouw mag uitkomen ALS hij
// afgaat vlak na een net-al-vervroegde grote commit, zolang er nog GEEN
// afvlakking (plateau) is geweest sinds die vervroegde commit — dus nog
// dezelfde, doorlopende stijging. 1.0 = geen demping (normaal, ongewijzigd
// gedrag — ook voor een oprecht nieuwe gang ná een plateau).
// TUNING: dit is de knop om aan te draaien als de gedempte vervolgcommit in
// de praktijk nog te groot (verhogen richting 1.0) of te klein (verlagen
// richting 0.0) blijkt. Startwaarde 0.30 gekozen op basis van doorrekening
// van de 05:37-commit in de maaltijd van 14/07/2026 (akkoord gegeven
// op 30% i.p.v. de eerder doorgerekende 50%).
private const val VROEGE_STIJGING_BGSTIJGT_DEMPING = 0.30

// ── Piek-anker-drempel (15/07/2026) ───────────────────────────────────
// PROBLEEM (ontdekt op de maaltijd van 14/07/2026, 18:32-19:02): episodePeakCommitU
// — het referentiepunt waar de taper-clamp hieronder (cappedFinalDose) alle
// latere commits aan afmeet — werd bijgewerkt door ELKE commit, ook de
// allereerste, kleine (0,64U, ~20% van maxSMB, feitelijk een correctie).
// Bij een doorlopende, nog versnellende stijging bleef de piek daardoor op
// dat te-kleine niveau vastzitten: latere cycli wilden via het energiemodel
// (finalDose) 2,74U geven, maar werden geplafonneerd op ~episodePeakCommitU
// × lateDecayMul — een kelder in plaats van een plafond op de juiste hoogte.
//
// OPLOSSING (de gebruiker, akkoord 15/07/2026): een commit telt pas als "de piek die
// de rest afkapt" als hij minstens PEAK_ANCHOR_THRESHOLD_FRAC van maxSMB is —
// bewust een PERCENTAGE i.p.v. een vast aantal U, zodat dit voor elke
// gebruiker (elke maxSMB-schaal) hetzelfde betekent. Zolang er nog geen
// enkele commit deze episode die drempel heeft gehaald, blijft
// episodePeakCommitU op 0 staan en wordt cappedFinalDose helemaal NIET
// geplafonneerd (zie cappedFinalDose hieronder) — finalDose mag dan vrij
// doorstromen, precies zoals bij de allereerste commit van de episode.
// Pas zodra een commit ≥ 75% van maxSMB daadwerkelijk gebeurt, wordt DIE het
// nieuwe anker en gaat de afbouw (lateDecayMul) vanaf dát punt werken.
//
// TUNING (de gebruikers eigen aantekening, 15/07/2026): als in de praktijk blijkt
// dat er ná het buigpunt (omslag/piek) nog te veel insuline binnenkomt — dus
// deze drempel laat de "echte" piek te makkelijk aanwijzen — dan eerst hier
// verlagen (bijv. naar 0.60-0.65), en/of lateDecayMul (effectiveDecay) na
// het ankeren harder laten aflopen. Nog niet in scherpe productiedata
// gevalideerd tegen een ná-piek-overdosering-scenario — alleen tegen het
// hier beschreven te-vroeg-plafonneren-probleem.
private const val PEAK_ANCHOR_THRESHOLD_FRAC = 0.75

// ── EXPLOSIEVE STIJGING — extra boost bij uitzonderlijk snelle BG-stijging
// (3-4/9/2026) ──────────────────────────────────────────────────────────
// AANLEIDING: maaltijd 3/9 18:39 (Gua Bao-broodjes) — recentDelta5m liep
// 18:44-18:54 op tot 1,04/1,34/1,27 mmol per 5 min (dus >1 mmol/5min,
// zeer snel). De gebruiker gaf aan dat hij dit, bij handmatig spuiten, al
// vóór BG=10 met een fors extra bolus had bijgestuurd — het huidige systeem
// reageert wel snel (via de bestaande "Force: strong rising trend"-gate),
// maar die gate haalt alleen een DEMPING weg, hij vergroot de door het
// energiemodel berekende dosis zelf niet. Er bestond dus geen mechanisme
// dat de dosis-GROOTTE zelf opschaalt naar aanleiding van een uitzonderlijk
// snelle, korte-termijn stijging (recentDelta5m/recentSlope), los van wat
// de langzamere ctx.slope al "weet".
//
// BACKTEST (3-4/9/2026, zie gesprek): eerst een naïeve, pessimistische
// aftrek-toets op 24 historische episodes (27/7-3/9) met recentDelta5m>=0,75
// tijdens een bevestigde maaltijd liet zien dat ~30% daarvan al een dunne
// BG-marge had ZONDER enige boost — een boost puur op delta5m-snelheid zou
// daar te vaak ook onveilige gevallen meenemen. Herhaald met de bestaande
// hypoProtection()-projectie (hypoNoInsulinProjection, dezelfde die al
// elders in dit bestand de strongRisingWithIob-hypo-bypass bepaalt) als
// EXTRA poort: bij alle 3 kwalificerende maaltijden in v90+ (de enige
// versies die qua overige logica vergelijkbaar genoeg zijn, 2-4/9) stond
// die projectie ruim boven 5,0 mmol (8,97-12,08) — deze poort onderscheidt
// dus terecht een verse, snel stijgende, laag-IOB situatie (veilig te
// boosten) van een risicovollere situatie met minder marge.
//
// ONTWERP (bewust conservatief, eerste versie): vloeiende (geen aan/uit)
// opschaling tussen EXPLOSIVE_RISE_LOWER en EXPLOSIVE_RISE_UPPER, met een
// kwadratische curve (EXPLOSIVE_RISE_POWER) zodat de boost dicht bij de
// ondergrens nog nauwelijks meedoet en pas richting de bovengrens echt
// oploopt — voorzichtiger dan een lineaire overgang, zoals de gebruiker
// vroeg. Extra begrensd tot maximaal EXPLOSIVE_RISE_MAX_CYCLES
// opeenvolgende cycli per episode (i.p.v. de hele episode lang), zodat de
// boost niet ongelimiteerd blijft stapelen — de bestaande PEAK_IOB_BRAKE
// (iobRatio>=0,70) blijft daarnaast gewoon actief als achtervang.
// Startwaarde EXPLOSIVE_RISE_MAX_EXTRA bewust laag (15%): het "harde"
// vergelijkbare monster (v90+) is met 3 maaltijden nog klein. Aanrader:
// eerst een aantal kwalificerende maaltijden via de CSV volgen (nieuwe
// kolommen explosive_rise_frac/mul/boost_active/projected_min_no_insulin,
// zie FCLCycleLogRepository.kt) voordat deze waarde omhoog gaat.
private const val EXPLOSIVE_RISE_LOWER = 0.75          // mmol/5min, ondergrens: 0% boost
private const val EXPLOSIVE_RISE_UPPER = 1.00          // mmol/5min, bovengrens: volle boost, geen verdere opschaling erboven
private const val EXPLOSIVE_RISE_POWER = 2.0           // >1 = kwadratisch/vloeiend-voorzichtig i.p.v. lineair
private const val EXPLOSIVE_RISE_MAX_EXTRA = 0.15      // max. 15% extra bovenop de normale commit-dosis
private const val EXPLOSIVE_RISE_MAX_IOB_RATIO = 0.50  // boven deze iobRatio geen boost (voldoende al afgeremd via commitIobFactor)
private const val EXPLOSIVE_RISE_PROJ_MIN_GATE = 5.0   // mmol/L — hypoNoInsulinProjection moet hier minimaal boven zitten
private const val EXPLOSIVE_RISE_MAX_CYCLES = 2        // max. opeenvolgende cycli per episode waarin de boost mag gelden

// ── AIGF-B eigen freeze-drempel, losstaand van PEAK_ANCHOR_THRESHOLD_FRAC
// (07/08/2026) ──────────────────────────────────────────────────────
// AANLEIDING: "Deze maaltijd: nog geen eerste bevestigd commit" bleef de
// hele maaltijd staan — ook bij de 6/8-avondmaaltijd (13,48U cumulatief,
// BG naar 14,1) haalde GEEN ENKELE losse commit ooit 75% van maxSMB (dat
// is precies het "vaak-niet-verankert-bij-gemiddelde-maaltijden"-probleem
// dat v55 al voor de dosis-cap vond — AIGF-B hergebruikte tot nu toe
// dezelfde drempel als vrijstellings-anker). Gevolg: AIGF-B (en de historie
// waarop de baseline is gebaseerd — zie de "Historie bijschrijven"-sectie
// hieronder, die dezelfde gate deelt) kreeg bij vrijwel geen enkele
// maaltijd ooit de kans om te bevriezen, ongeacht hoe groot de maaltijd
// cumulatief was.
// Backtest (11 dagen, 27/7-7/8): van de 44 momenten waarop een LOSSE
// commit ooit >=75% van maxSMB haalde, vielen de meeste 's nachts/rond
// kleine correcties; overdag, bij echte maaltijden, kwam vrijwel geen
// enkele losse commit ooit in de buurt — ook niet bij de grootste
// maaltijden van de set. Een aparte, lagere drempel specifiek voor AIGF-B
// (dat alleen "was dit een reële maaltijd" hoeft vast te stellen, niet
// "moet de dosis-cap hier al afbouwen") lost dit op zonder de dosis-
// gerelateerde PEAK_ANCHOR_THRESHOLD_FRAC (die een andere, wél gevalideerde
// functie heeft) aan te raken.
// TUNING: te vroeg bevroren (op een kleine correctie, geen echte maaltijd)
// → verhogen; nog steeds zelden/nooit bevroren → verder verlagen. Begin-
// waarde (0.35) is een eerste inschatting, niet zelf tegen historische
// AIGF-uitkomsten gevalideerd (die data bestaat niet — AIGF-B heeft tot nu
// toe vrijwel nooit gevuurd).
private const val AIGF_B_FREEZE_THRESHOLD_FRAC = 0.35

// Zie kdoc bij de toepassing in hypoProtection() ("Hypo-recovery harde
// vloer"). Los instelbaar gehouden: bij ongewenst gedrag eerst hier
// bijstellen (hoger = voorzichtiger, meer situaties geblokkeerd; lager =
// dichter bij het oude gedrag, alleen blockThreshold zelf als vloer).
private const val HYPO_CURRENT_BG_HARD_FLOOR = 4.9  // mmol/L

// ── Post-hypo-rebound rem (24/07/2026) ────────────────────────────
// AANLEIDING: 24/07 17:08-17:13 en 18:13-18:23 — een BG-stijging die volgde
// op een net afgelopen hypo-risico (episodeHypoDebtU>0: er is al minstens
// één keer deze episode een dosis teruggeknepen wegens hypoProtection) werd
// behandeld als een gewone maaltijd. mealCompensationFactor in
// hypoProtection() haalde daar nog eens 45% van de rem af, met commits van
// 2,78U en 1,56U tot gevolg terwijl de IOB-ratio al 0,25-0,50 was — vaak
// zijn dit koolhydraten die gegeten zijn om het net ontstane hypo-risico
// zelf op te vangen, geen nieuwe maaltijd. Dosering daar bovenop kan een
// nieuwe, tegenovergestelde dip veroorzaken (precies wat gebeurde: ratio
// liep door naar 0,66, hypo_active werd 10 min later weer true).
//
// Dit patroon is uit BG-vorm en IOB alleen niet betrouwbaar te onderscheiden
// van een gewone maaltijd die toevallig al een paar commits verder is (zie
// doorrekening 24/07, de gebruiker akkoord): op weekbasis (17-24/07) raakte een
// strengere aanpak ook 80-130 ogenschijnlijk normale commits. Vandaar:
// altijd afremmen zodra episodeHypoDebtU>0 bij een CONFIRMED stijging, MAAR
// met een vangnet — als de BG ondanks de rem alsnog voldoende doorstijgt
// (aanhoudend, dus met recentSlope boven de drempel) is dit toch een echte,
// doorlopende maaltijd: eenmalig de normale dosis doorlaten, daarna gaat de
// rem weer dicht. POST_HYPO_BRAKE_CATCHUP_RISE=1.0 mmol/L is bepaald door
// alle 19 vergelijkbare episodes in de week 17-24/07 door te rekenen: bij
// 1.0 mmol werden alle 10 grote, doorlopende maaltijden binnen 1-3 cycli
// gered en bleven alle 9 vlakke/kleine episodes (incl. de twee 24/07-
// incidenten zelf) terecht geremd; bij hogere drempels (2.0+) bleven ook
// duidelijk echte maaltijden te lang onterecht onderdrukt.
private const val POST_HYPO_BRAKE_CATCHUP_RISE = 1.0   // mmol/L sinds rem-activatie
private const val POST_HYPO_BRAKE_CATCHUP_SLOPE = 2.0  // recentSlope, zelfde drempel als "bevestigd stijgend" elders
// TOEVOEGING (24/07/2026): de twee incidenten die tot deze rem leidden
// vielen allebei op een relatief lage BG (7,1-7,2 mmol/L) — weinig marge als
// het toch omslaat. Een vangnet dat alleen op "genoeg gestegen" let, kan in
// theorie nog steeds een volle dosis vrijgeven terwijl de BG nog in dat
// kwetsbare gebied zit. Doorgerekend tegen dezelfde 19 episodes (17-24/07):
// bij een ondergrens van 7.0 mmol/L werden nog steeds alle 10 echte
// maaltijden gered (BG bij het daadwerkelijke vangnet-moment lag daar in de
// testweek altijd al ruim boven) — pas vanaf 7.5+ ging dat ten koste van een
// eerste, kleinere maaltijd. 7.0 kost dus niets aantoonbaars en dekt precies
// het scenario af dat de gebruiker signaleerde.
private const val POST_HYPO_BRAKE_CATCHUP_MIN_BG = 7.0 // mmol/L, ondergrens voor het vangnet

// ── Dynamische ondergrens bij overtuigend bewijs van een échte maaltijd
// (19/09/2026, de gebruiker) ──────────────────────────────────────────────
// AANLEIDING: maaltijd 18/9 18:04-18:24, direct na een echte hypo (BG tot
// 2,5 mmol, 16:34-17:49). De post-hypo-brake wapende terecht (recentLowArm),
// maar POST_HYPO_BRAKE_CATCHUP_MIN_BG hierboven is een VASTE grens: zolang
// bgNow onder de 7,0 mmol bleef (5,8->6,7 mmol, 18:04-18:24), bleef de
// geleidelijke-vrijgave-ramp verderop volledig op slot -- ongeacht hoe
// overtuigend het bewijs al was dat dit een oprechte, aanhoudende maaltijd
// was en geen rebound-overshoot: sustainedHighSlopeMinutes liep in dat
// venster al op van 22 naar 40 minuten (ruim voorbij VROEGE_STIJGING_SUSTAIN_MIN,
// hetzelfde, elders al beproefde signaal) en curve_fit_r2 bleef 0,95-0,997.
// Pas om 18:29, toen bgNow toevallig de vaste 7,0-grens passeerde, mocht de
// ramp uberhaupt beginnen -- 25 minuten nadat het bewijs al overtuigend was.
//
// OPLOSSING: laat de ondergrens continu meezakken naarmate
// sustainedHighSlopeMinutes verder oploopt (dezelfde 15-minuten-startdrempel
// als VROEGE_STIJGING_SUSTAIN_MIN, volledig ingezakt naar
// POST_HYPO_BRAKE_CATCHUP_MIN_BG_CONFIDENT bij 30 minuten aanhoudend bewijs).
// slopeOk (nog steeds vereist: recentSlope>=2,0) en de riseSinceBrake/
// catchupRise-ramp zelf blijven ONGEWIJZIGD -- dit versnelt alleen WANNEER de
// ramp in aanmerking komt, niet hoeveel hij per cyclus vrijgeeft. Bij een
// kortstondige, onzekere stijging (sustainedHighSlopeMinutes<15, zoals bij elke
// nieuwe episode) blijft de volledige, voorzichtige 7,0-grens gelden -- exact
// hetzelfde gedrag als voorheen.
// ⚠️ Eerste inschatting van 5,5 mmol als ondergrens-bij-volledig-vertrouwen —
// nog altijd ruim boven een hypo-drempel (3,9-4,4), evt. bijstellen bij een
// volgende update als er meer logdata is.
private const val POST_HYPO_BRAKE_CATCHUP_MIN_BG_CONFIDENT = 5.5 // mmol/L, ondergrens bij volledig vertrouwen dat dit een echte maaltijd is
private const val POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MAX = 30.0 // minuten -- vanaf hier volledig vertrouwen (start bij VROEGE_STIJGING_SUSTAIN_MIN=15)

// ── Sneller vertrouwen specifiek bij recentLowArm, en ook slope-eis/catchup-
// rise laten meebewegen (19/09/2026, de gebruiker — vervolg op de vloer-fix
// hierboven) ─────────────────────────────────────────────────────────────
// AANLEIDING: ook mét de vloer-fix hierboven bleef 18:04-18:24 vrijwel op
// slot. Oorzaak: genuineMealConfidence (15-30 min opbouw, gedeeld met
// VROEGE_STIJGING_SUSTAIN_MIN, dat voor een ANDER doel getuned is — een
// nieuwe stijging vanaf een stabiele bodem herkennen) kwam pas op gang
// (18:19: 0,53) net op het moment dat de VASTE slope-eis
// (POST_HYPO_BRAKE_CATCHUP_SLOPE=2,0) door de natuurlijke afvlakking van de
// curve zelf al bijna wegviel (recentSlope 2,28→1,81) — de twee bewogen
// elkaar net mis. En zelfs met beide poorten open blijft de kwadratische
// ramp log zolang catchupRise op de volle 3,5 mmol (recentLowArm) blijft
// staan: bij een rijzing van pas 0,6-0,9 mmol sinds wapenen levert dat nog
// nauwelijks iets op.
//
// OPLOSSING: bij recentLowArm specifiek (de enige route met de extra
// voorzichtige 7,0-vloer EN 3,5 mmol-catchup) bouwt genuineMealConfidence
// sneller op (5-25 min i.p.v. 15-30) — de extra voorzichtigheid zit al in de
// hogere start-drempels zelf, een traag vertrouwen bovenop díe drempels was
// dubbelop. Bij hypoDebtArm (geen bevestigde hypo, alleen right-sizing)
// blijft de bestaande, langzamere 15-30-opbouw gelden — daar was nooit een
// probleem gesignaleerd. Ditzelfde vertrouwen laat nu ook de slope-eis en de
// catchup-rise meebewegen (zie toepassing verderop), niet meer alleen de
// BG-vloer.
//
// ⚠️ VEILIGHEIDSMARGE (11/09/2026-incident, zie kdoc bij
// POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW hieronder — een snelle rebound na
// een échte hypo die binnen 2 cycli vrijwel volledig losliet op de toen nog
// vaste 1,0 mmol-drempel, gevolgd door een TWEEDE hypo 50 min later): de
// catchup-rise bij recentLowArm zakt daarom bewust NIET terug tot de normale
// 1,0 mmol, maar tot POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW_CONFIDENT (2,0)
// — een expliciete marge boven de drempel die toen tot die tweede hypo
// leidde, ook bij vol (meerdere cycli aanhoudend) vertrouwen. Dit vereist
// bovendien nog steeds meerdere cycli (5-25 min) AANHOUDEND hoge slope SINDS
// het wapenen (sustainedSinceArmed) — een eenmalige rebound-sprong van één
// cyclus (zoals 11/9) bouwt dat vertrouwen niet op.
private const val POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MIN_AFTER_LOW = 5.0  // minuten sinds wapenen, alleen bij recentLowArm
private const val POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MAX_AFTER_LOW = 25.0 // minuten sinds wapenen, alleen bij recentLowArm
private const val POST_HYPO_BRAKE_CATCHUP_SLOPE_CONFIDENT = 1.0 // recentSlope, bij vol vertrouwen (was altijd 2,0)

// ── Langere vrijgave-afstand specifiek na een écht recente hypo (11/09/2026, de gebruiker) ──
// AANLEIDING: 11/9 09:44-13:54 — een BG-rebound na een echte hypo (recentLowArm-pad,
// dus bg<=4,4 binnen de laatste 45 minuten, niet de lichtere hypoDebtArm-route) door
// snelle koolhydraten blies met +1,9 mmol in één cyclus (6,4->8,3) al meteen door de
// normale POST_HYPO_BRAKE_CATCHUP_RISE=1,0 mmol heen. Gevolg: de ratchet liet al in
// cyclus 2 (5 min na aanslaan) vrijwel volledig los, met 3,13U en 3,77U in de twee
// cycli erna — IOB piekte tot 7,6U en 50 minuten later volgde een tweede hypo (4,3
// mmol). De 1,0 mmol-drempel zelf blijft ongewijzigd (zie kdoc hierboven, 24/07): die
// is bewust laag getuned op een gewone, geleidelijke maaltijd na een lichte
// hypoDebtArm-right-sizing, en dat scenario komt met deze wijziging niet in de buurt
// van de nieuwe, hogere drempel.
//
// Specifiek ná een bevestigde, echte hypo is een snelle grote rebound juist het
// risicovolle geval, niet het geruststellende: dezelfde koolhydraten die de rebound
// veroorzaken hebben op een gegeven moment wel insuline nodig (anders loopt de BG te
// ver en te lang door), maar niet in één klap binnen één cyclus — vandaar een hogere,
// aparte rise-drempel die alleen bij recentLowArm geldt. Bij 3,5 mmol duurt volledige
// vrijgave bij een vergelijkbare rebound ca. 2-3 cycli (10-15 min) i.p.v. 1 cyclus (5
// min), met een geleidelijk oplopende tussendosis (kwadratische curve, ongewijzigd) —
// dus geen "alles-of-niets" uitstel, en de genuine hoge BG (hier 12,0 mmol) krijgt nog
// steeds tijdig volledige correctie om rustig te kunnen dalen. Rest van de ratchet
// (curve, rampDamp, auto-disarm) blijft voor beide wapen-paden identiek.
private const val POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW = 3.5  // mmol/L, alleen bij recentLowArm
// 19/09/2026 (de gebruiker) -- zie kdoc bij POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MIN_AFTER_LOW
// hierboven: bij vol, meerdere-cycli-aanhoudend vertrouwen zakt de 3,5 mmol
// hierboven mee naar dit getal -- NIET naar de normale 1,0 (de drempel die het
// 11/09-incident hieronder veroorzaakte), als expliciete marge daarboven.
private const val POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW_CONFIDENT = 2.0 // mmol/L, alleen bij recentLowArm + vol vertrouwen

// AANSCHERPING (25/07/2026) — twee nieuwe, structurele valse triggers
// gevonden binnen 24 uur na livegang (24/07 20:38-22:28 en 25/07 13:58-lunch,
// kibbeling met patat): allebei een doodgewone maaltijd, GEEN voorafgaande
// hypo — episodeHypoDebtU>0 ontstond simpelweg omdat hypoProtection() aan het
// begin van een normale maaltijd voorzichtig een dosis right-sizede, niet
// omdat er echt een hypo-risico was afgewend. In het ECHTE incident (17:08-
// 17:13) was de iobRatio op het moment van de rem-activatie al 0,25-0,50 —
// in beide valse triggers hierboven nog maar 0,03-0,07. Vandaar: de rem mag
// pas aanslaan als er ook al een relevante hoeveelheid insuline aan boord
// is, niet bij elke incidentele right-sizing. Doorgerekend tegen 21
// historische hypo-debt-episodes (hele week 18-24/07 + de 2 nieuwe): bij
// 0,25 slaat de rem nog aan bij 14 van de 21 (was 21/21), het incident blijft
// gewoon gevangen, en het maximum aan ONONDERBROKEN onderdrukking binnen een
// episode daalt met de ratchet hieronder sowieso naar <=10 minuten bij elke
// geteste drempel (was 90-120 minuten) — zie ook de kdoc bij de ratchet
// verderop voor waarom dát de eigenlijke fix is.
private const val POST_HYPO_BRAKE_ARM_MIN_IOB_RATIO = 0.25

// ── Auto-disarm voor de post-hypo-brake (03/08/2026) ──────────────
// AANLEIDING: de rem hierboven heeft geen eigen expiry — alleen een volledige
// episode-reset (episodeCommitCount etc.) zet 'm terug, en die bleef tijdens
// de maaltijd van 3/8 (18:03-21:03+) de hele tijd uit omdat de officiële
// episode-grens niet sloot (zelfde onderliggende "episode sluit niet"-
// probleem als de NIEUWE-MAALTIJD-fix hierboven adresseert, maar dan voor
// een ANDER stuk state dat die fix niet meeneemt). Gevolg: 175 minuten lang
// commandedDose geclampt op smallCorrectionMaxU terwijl BG van 7,7 naar 15,2
// doorsteeg en het eigen energiemodel (final_dose) steeds 5-10x meer wilde
// geven.
//
// Doorgerekend tegen alle hypo-debt-episodes >20 minuten in de week 27/7-3/8
// (30 episodes, code_version v43-v52): in 13 daarvan zou deze auto-disarm
// eerder hebben losgelaten (totaal 834 minuten minder onnodige onderdrukking
// over de week, waarvan 155 van de 175 minuten in de 3/8-maaltijd). In GEEN
// van die 13 gevallen kwam de BG binnen 90 minuten na het (vroegere)
// disarm-moment onder de 4,2 mmol/L — de losstaande, elke cyclus actieve
// hypoBlockThreshold-check in hypoProtection() blijft namelijk gewoon
// intact en is de eigenlijke, altijd-actuele veiligheidslaag; deze
// auto-disarm ontgrendelt alleen de EXTRA geheugen-laag erbovenop zodra BG
// al ruim boven target zit én de live check toch al "veilig" zegt. De 17
// episodes waar BG nooit boven target+3 kwam (de gevallen met een reëel
// dalend beloop nadien, laagste ooit 4,1-4,2 mmol/L) blijven onaangeroerd —
// de regel is zelf-begrenzend.
//
// Grenzen expliciet los instelbaar gehouden (zie kdoc-eis de gebruiker): mocht dit
// in de praktijk toch een keer te vroeg loslaten, eerst
// POST_HYPO_BRAKE_DISARM_ABOVE_TARGET verhogen (minder ver van hypo-zorg af
// nodig) en/of POST_HYPO_BRAKE_MIN_ARMED_MIN verhogen (langer gewapend
// blijven voor auto-disarm mag) — geen van beide raakt de losstaande
// hypoBlockThreshold-check.
private const val POST_HYPO_BRAKE_DISARM_ABOVE_TARGET = 3.0  // mmol/L boven target, vereist voor auto-disarm
private const val POST_HYPO_BRAKE_MIN_ARMED_MIN = 15         // min. minuten gewapend voordat auto-disarm mag

// ── Vlak/stijgend auto-disarm voor de post-hypo-brake (06/09/2026, de gebruiker) ──
// AANLEIDING: de rem hierboven kende maar één ontgrendel-pad (bgNow >= target+3,0).
// Bij twee maaltijden (5/9 16:29, 6/9 09:29) bleef de rem daardoor onnodig lang
// dicht: de BG steeg wel degelijk, maar bleef binnen de eerste 15-20 minuten
// onder target+3,0, dus de dosering bleef geklemd op smallCorrectionMaxU terwijl
// er allang geen dalende trend meer was.
//
// Doorgerekend tegen alle post-hypo-brake-episodes >=10 minuten in 17 dagen
// data (26 CSV's, gededupliceerd op tijdstip, 38 episodes): een aantal liep
// 40-95 minuten door terwijl de BG intussen vlak bleef of zelfs steeg (bijv.
// 27/8 13:19: 65 min. terwijl BG van 6,9 naar 8,6 steeg) — de target+3-eis
// wordt bij een BG die rond de 7-9 blijft hangen simpelweg nooit gehaald.
// Het nieuwe pad hieronder (bgNow >= 7,0 én niet gedaald t.o.v. het
// aanslag-moment) had deze gevallen sneller losgelaten.
//
// VEILIGHEID: in geen van de 38 episodes zou dit nieuwe pad hebben losgelaten
// terwijl de BG binnen de daaropvolgende 30 minuten alsnog onder 4,5 mmol/L
// kwam — de episodes die wél verder doorzakten (naar 4,4-4,9) bleven allemaal
// beschermd, omdat de BG daar al vanaf het aanslag-moment bleef dalen (dus
// nooit aan "niet gedaald t.o.v. aanslag-moment" voldeed). Kanttekening: één
// episode (4/9 10:44, 95 minuten) zakte na het gehele venster alsnog naar 4,7
// mmol/L — maar dat gebeurde al met de bestaande, maximaal voorzichtige rem
// die daar bijna niets doorliet, dus vroeger loslaten tijdens de duidelijk
// stijgende fase lijkt dat niet te hebben veroorzaakt of kunnen voorkomen.
//
// Dit pad komt BOVENOP het bestaande target+3-pad (geen van beide drempels
// hierboven is aangepast) en raakt de ratchet-vrijgave (POST_HYPO_BRAKE_
// CATCHUP_*) niet — die blijft ongewijzigd verantwoordelijk voor vrijgave
// tijdens een aanhoudende, bevestigde stijging.
private const val POST_HYPO_BRAKE_FLAT_DISARM_MIN_BG = 7.0    // mmol/L, ondergrens (zelfde als POST_HYPO_BRAKE_CATCHUP_MIN_BG)
private const val POST_HYPO_BRAKE_FLAT_DISARM_TOLERANCE = 0.3 // mmol/L, toegestane terugval t.o.v. aanslag-BG (ruismarge)

// ── Geleidelijke ratchet i.p.v. alles-of-niets (08/09/2026, de gebruiker) ──
// Vervangt de oude "clamp op smallCorrectionMaxU tot riseSinceBrake>=
// CATCHUP_RISE, dan in één keer volledig los"-ratchet (zie toepassing
// verderop) door een vloeiende curve: het toegestane aandeel van de
// berekende dosis groeit kwadratisch mee met riseSinceBrake, i.p.v. in één
// sprong. AANLEIDING: maaltijd 8/9 12:29 — de rem hield 3 cycli achtereen
// vast op 0,31U (berekend: 0,98-1,44U) en gaf toen in één keer de volledige
// 1,05U vlak op de piek (13:09) — in strijd met "zoveel mogelijk zo vroeg
// mogelijk". Backtest tegen alle 33 keer dat de rem in de week 1-8/9
// aansloeg: een kale vloeiende curve (zonder de afremming hieronder) gaf
// gemiddeld eerder en meer insuline, met in 32/33 gevallen een ruime marge
// nadien (laagste BG nadien >=5,1 mmol) — maar in 1 geval (4/9 10:44, waar
// vlak vóór het aanslaan al 3,59U in 10 minuten was gegeven) zou het +2,90U
// extra hebben gegeven in een traject dat ook mét de bestaande voorzichtige
// dosering al tot 3,9 mmol zakte.
//
// POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW/HIGH bakenen een tweede, eveneens
// vloeiende afremming af — geen harde knip — op basis van hoeveel insuline
// er VLAK VOOR het aanslaan al onderweg was (burst_delivered_10m +
// openstaande episodeHypoDebtU op het moment van aanslaan, "recente-
// agressie-score"). Bij het 4/9-incident lag die score duidelijk hoger
// (4,48) dan bij de 32 veilige gevallen (doorgaans <=3,9, ook bij
// vergelijkbare bursts op zichzelf). MAX_DAMP=0,60 remt de ramp bij de
// hoogste scores tot 60% af, maar sluit 'm nooit volledig — doorgerekend:
// het 4/9-incident zakt hiermee van +2,90U naar +0,85U extra, terwijl de
// 32 veilige gevallen samen nog ~84% van de kale-curve-winst behouden.
private const val POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW = 3.5   // burst_10m + episodeHypoDebtU bij aanslaan, U
private const val POST_HYPO_BRAKE_RECENT_AGGRESSION_HIGH = 4.5  // U
private const val POST_HYPO_BRAKE_RECENT_AGGRESSION_MAX_DAMP = 0.60  // fractie, max. afremming van rampFrac

// ── v147 (19/10/2026): post-hypo rem, drie aanpassingen ──────────────────────
// Aanleiding: maaltijd 19/10 19:00. BG was 1 uur eerder 3,6-3,9. De eerste commit van 1,75 U werd
// tot 0,33 U geknipt. Om 19:26 sloeg de rem opnieuw aan (de lage BG telde nog mee) en begon het
// tellen van de stijging opnieuw bij 8,3.
// 1. Een "recente lage BG" is nu <= 4,0 (was 4,4). Een BG van 4,0-4,4 vlak voor het eten is normaal.
// 2. De rem slaat niet aan als de BG al zo veel boven de laagste waarde van het laatste uur staat dat
//    de rem toch al helemaal los zou zijn (zelfde afstand als POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW).
// 3. Bewijs van een grote maaltijd laat de rem eerder los: snelle stijging EN ruim boven de laagste waarde.
private const val POST_HYPO_RECENT_LOW_MMOL = 4.0
private const val POST_HYPO_LOW_WINDOW_POINTS = 13          // ~60 min bij 5 min per punt
private const val POST_HYPO_RELEASE_SLOPE_START = 4.0       // mmol/u: hier begint het bewijs
private const val POST_HYPO_RELEASE_SLOPE_FULL = 8.0        // mmol/u: hier is de snelheid volledig bewezen
private const val POST_HYPO_RELEASE_RISE_START = 2.5        // mmol boven de laagste BG van het laatste uur
private const val POST_HYPO_RELEASE_RISE_FULL = 4.5
/** Een commit telt alleen mee voor de afbouw als minstens deze fractie van de bedoelde dosis wordt afgegeven. */
private const val COMMIT_COUNT_MIN_DELIVERED_FRAC = 0.5

// 4. Milde bodem voor lateDecayMul zolang de BG duidelijk stijgt ver boven target (19/10: lateDecayMul
//    0,15-0,4 terwijl de BG van 9 naar 12 steeg).
private const val RISING_LDM_FLOOR = 0.35
private const val RISING_LDM_MIN_ABOVE_TARGET = 3.0   // mmol boven target
private const val RISING_LDM_MIN_DELTA5M = 0.2        // mmol per 5 min
private const val RISING_LDM_MIN_SLOPE = 2.0          // mmol/u
// Bij een zeer steile stijging (20/10 en 22/10 lunch: 5-12 mmol/u) wordt de bodem hoger en begint hij al eerder.
private const val RISING_LDM_STEEP_SLOPE_START = 4.0  // mmol/u: hier begint de verhoging
private const val RISING_LDM_STEEP_SLOPE_FULL = 6.0   // mmol/u: hier is hij volledig
private const val RISING_LDM_STEEP_FLOOR = 0.60       // bodem bij een volledig steile stijging
private const val RISING_LDM_STEEP_MIN_ABOVE_TARGET = 1.5   // mmol boven target bij een volledig steile stijging
// v149 (24/10/2026 23:51): geen harde knip meer. De bodem groeit geleidelijk in over deze afstand boven de
// drempel, en met de slope en delta5m. Daarvoor sprong late_decay_mul in 1 cyclus van 0,12 naar 0,35 (3,5 U).
private const val RISING_LDM_RAMP_MMOL = 1.5
private const val RISING_LDM_SLOPE_RAMP = 1.0         // mmol/u, begint 0,5 onder RISING_LDM_MIN_SLOPE
private const val RISING_LDM_DELTA_RAMP = 0.2         // mmol per 5 min, begint 0,1 onder RISING_LDM_MIN_DELTA5M

// 5. Minimale dosis die meegroeit met het tekort (energy_total - IOB), alleen bij een stijgende BG ver
//    boven target. 19/10 20:06-20:36: 0,15 U per cyclus terwijl energy_total 5-6 U en IOB 3,5 U was.
private const val SHORTFALL_DOSE_FRAC = 0.35
private const val SHORTFALL_DOSE_MIN_U = 0.20
private const val SHORTFALL_DOSE_MAX_U = 0.70
private const val SHORTFALL_MIN_ABOVE_TARGET = 3.0    // mmol boven target
private const val SHORTFALL_MAX_BG = 14.0             // mmol/L, hierboven niet meer
private const val SHORTFALL_MIN_DELTA5M = 0.12        // mmol per 5 min
private const val SHORTFALL_MAX_IOB_RATIO = 0.5

// ─────────────────────────────────────────────
// WatchingFrontload delta-to-target ramp (05/07/2026)
// Vervangt de harde aan/uit-drempel op deltaToTarget door een kwadratische
// ease-in-opbouw, zodat de dosis vlak over de drempel laag begint en pas
// verderop (over WATCHING_DELTA_RAMP_WIDTH mmol) naar 100% doorgroeit.
// ─────────────────────────────────────────────
private const val WATCHING_DELTA_RAMP_WIDTH = 0.60 // mmol vanaf de drempel tot volle 100%

// ── Geleidelijke naderings-ramp vóór bgStijgtNogFors (22/07/2026) ──
// AANLEIDING (maaltijd 22/07 11:07, zelfde patroon als 22/07 05:07 een dag
// eerder): bgStijgtNogFors is een harde knip op bgNow > target+3.0. Zodra
// die drempel valt, springt cappedFinalDose in ÉÉN cyclus van het normale
// plafond (episodePeakCommitU × lateDecayMul, vaak 0,3-0,6U) naar volledig
// ongeplafonneerd (vaak 3+U) — terwijl slope vaak al 15-20+ minuten
// onafgebroken boven 1,5 zat en duidelijk versnelde. Concreet 22/07 11:07:
// 0,43U om 11:02 (delta=2,58, slope=3,63) → 3,10U om 11:07 (delta=3,01).
// de gebruikers verzoek: niet kleiner, maar eerder — een geleidelijke opbouw
// i.p.v. een klif, analoog aan hoe WATCHING_DELTA_RAMP_WIDTH hierboven een
// harde aan/uit-drempel al vervangt door een ease-in.
//
// Alleen de "hoever nog tot de bgNow-drempel"-component wordt continu; de
// signaalkwaliteits-eisen van bgStijgtNogFors zelf (slope>=1.5, geen
// (bijna-)omslag) blijven ONGEWIJZIGD een harde eis — zie
// bgStijgtNogForsNaderend verderop, die dezelfde curveConfirmtOmslag/
// omslagBijnaBevestigd-gates hergebruikt. Getoetst tegen de twee eerder
// gevalideerde "terecht onderdrukt"-incidenten (15/07 17:42, 17/07 11:03):
// bij beide is curveConfirmtOmslag al TRUE, dus bgStijgtNogForsNaderend
// blijft daar 0 — deze ramp raakt ze niet. Doorgerekend over de hele week
// (14-22/07): 32 momenten waar de ramp zou aangrijpen vóórdat bgStijgtNogFors
// zelf al TRUE is, stuk voor stuk met duidelijk verhoogde BG en aantoonbaar
// nog-niet-omgeslagen stijging.
private const val BGSTIJGT_NOG_FORS_RAMP_WIDTH = 1.0  // mmol vóór de target+3.0-drempel
private const val WATCHING_DELTA_RAMP_FLOOR = 0.10 // fractie direct op de drempel (voorkomt harde sprong)

// ─────────────────────────────────────────────
// Veiligheid / gating
// ─────────────────────────────────────────────
private const val MICRO_IOB_MAX = 0.45          // micro ramp alleen als er nog ruimte is
private const val MICRO_MIN_CONS = 0.45

// ─────────────────────────────────────────────
// 🧯 EARLY RESET (stop early momentum bij afremmen)
// ─────────────────────────────────────────────
private const val EARLY_RESET_ACCEL = -0.02   // zodra accel negatief wordt (licht)
private const val EARLY_RESET_SLOPE = 0.00    // of zodra macro slope niet meer positief is

// Minimale, daadwerkelijke daling t.o.v. peakEstimator.maxBgSeen (10/09/2026,
// analyse gebruiker) — vereist voordat TAIL-suppressie en de WATCHING→
// CONFIRMED-overgang een "vlakke korte-termijn-slope" mogen interpreteren als
// "piek voorbij, tijd om af te bouwen". Zonder deze eis werd een bg die een
// vol uur vlak op ~10,2 mmol bleef hangen (zonder ooit te dalen) hetzelfde
// behandeld als een bg die écht over de top is: TAIL blokkeerde herhaaldelijk
// 0,3-0,5U, en peak.state ging naar CONFIRMED terwijl bg niet was gezakt.
// 0.3 mmol is bewust net boven de typische CGM-meetruis (±0,1-0,2 mmol), zodat
// dit geen vals-positieve "daling" bij ruis toestaat, maar ook niet onnodig
// lang wacht op een grotere, overtuigende daling.
private const val TAIL_MIN_DECLINE_FROM_PEAK_MMOL = 0.3


// ── EARLY DOSE CONTROLLER (persistent) ──
private data class EarlyDoseContext(
    var stage: Int = 0,              // 0=none, 1=probe, 2=boost
    var lastFireAt: DateTime? = null,
    var lastConfidence: Double = 0.0,
    var boostCommitCount: Int = 0    // telt hoeveel boosted commits er al zijn geweest
)

private var earlyDose = EarlyDoseContext()

// ── PRE-PEAK IMPULSE STATE ──
private var prePeakImpulseDone: Boolean = false
private var lastSegmentAt: DateTime? = null

private var lastSmallCorrectionAt: DateTime? = null

// ── AGGRESSIE-GEHEUGEN VOOR GRAASMAALTIJDEN (13/09/2026, de gebruiker) ──
// AANLEIDING: een feestje/buffet met meerdere hapmomenten (gebak, brood,
// wrap, patat, ...) laat BG in een golfpatroon bewegen -- stijging, dan
// een korte vlakke periode of lichte dip zodra 1 hap is uitgewerkt, dan
// een nieuwe stijging zodra de volgende hap aanslaat. computeMealAggression()
// is bewust stateless (puur op de actuele cyclus gebaseerd) -- dat is
// correct EN veilig tijdens de vlakke/dippende cyclus zelf, want dan is er
// geen reden om agressief te blijven doseren. Maar analyse van 13/09/2026
// (15:00-19:40, meerdere manuele bijboluses nodig) liet zien dat de
// agressie ("a") bij elke hernieuwde stijging binnen dezelfde langdurige
// maaltijd telkens weer vanaf een lage waarde (0,3-0,6) moest opbouwen
// naar 1,0 -- 4x in die sessie -- terwijl het feitelijk gewoon dezelfde,
// doorlopende maaltijd was. Let op: activeMealEpisodeId zelf bleek in die
// data NIET te resetten (peakEstimator.active hield de episode al open) --
// het probleem zat puur in deze memoryless aggressie-formule.
//
// FIX: onthoud de laatste keer dat "a" stevig hoog was (>=
// MEAL_AGGRESSION_FLOOR_MIN_A). Bij een HERNIEUWDE stijging (mealSignal.state
// != NONE, dus niet tijdens de vlakke/dippende cyclus zelf) binnen
// MEAL_AGGRESSION_GRACE_MINUTES na dat laatste hoge moment, mag "a" niet
// lager zijn dan een lineair afbouwende vloer vanaf dat laatste niveau. Na
// de grace-periode zakt de vloer naar 0 en gedraagt de functie zich weer
// volledig zoals voorheen. Altijd actief (niet gekoppeld aan de Tijdelijke
// aanpassing-knop, zie overleg 13/09/2026) -- dit corrigeert een
// detectie-artefact en maakt het algoritme niet agressiever dan het voor 1
// aaneengesloten lange maaltijd al zou zijn.
private const val MEAL_AGGRESSION_GRACE_MINUTES = 30.0
private const val MEAL_AGGRESSION_FLOOR_MIN_A = 0.55

private var lastHighMealAggressionA: Double = 0.0
private var lastHighMealAggressionAt: DateTime? = null

// ── IOB-REM VERSOEPELING BIJ LANGDURIG HOGE BG (13/09/2026, de gebruiker) ──
// AANLEIDING: zelfde 13/09-sessie als bij het aggressie-geheugen hierboven.
// commitIobFactor (via iobDampingFactor()) kan niet onderscheiden "IOB is
// hoog omdat we al genoeg gegeven hebben, BG komt zo terug" van "IOB is
// hoog maar er komt gewoon steeds meer eten bij" -- bij een uren durende
// graasmaaltijd bleef BG desondanks in de EXTREME-zone hangen (19,2 mmol na
// 5,5 uur), terwijl commitIobFactor de dosis per cyclus juist afremde
// naarmate IOB (mede door eigen bijboluses) opliep.
//
// FIX: houdt bij hoe lang BG ONONDERBROKEN in HIGH/EXTREME zone blijft met
// duidelijke afstand tot target, mét al noemenswaardige IOB aan boord, en
// zonder dat BG duidelijk aan het dalen is (recentDelta5m niet negatief).
// Zodra die situatie langer aanhoudt dan SUSTAINED_HIGH_RELIEF_START_MIN,
// wordt commitIobFactor geleidelijk (nooit meer dan
// SUSTAINED_HIGH_RELIEF_MAX_FRAC van de resterende afstand tot 1,0) minder
// streng, tot een plateau bij SUSTAINED_HIGH_RELIEF_FULL_MIN. Zodra BG weer
// duidelijk daalt of terug in een lagere zone komt, reset de teller meteen
// -- dit is dus geen permanente versoepeling, alleen een geleidelijke,
// begrensde verlichting tijdens een aantoonbaar aanhoudende situatie. Raakt
// bewust alleen commitIobFactor (de maaltijd-commit-rem), niet de bredere
// iobFactor die finalDose in het algemeen begrenst. Altijd actief (niet
// gekoppeld aan de Tijdelijke aanpassing-knop, zie overleg 13/09/2026).
private const val SUSTAINED_HIGH_MIN_DELTA_TO_TARGET = 2.0   // mmol, alleen echt duidelijk boven target
private const val SUSTAINED_HIGH_MIN_IOB_RATIO = 0.25         // alleen relevant als er al wat IOB is
private const val SUSTAINED_HIGH_RELIEF_START_MIN = 45.0      // pas na 45 min aaneengesloten beginnen
private const val SUSTAINED_HIGH_RELIEF_FULL_MIN = 150.0      // volledig (begrensd) plateau na 2,5 uur
private const val SUSTAINED_HIGH_RELIEF_MAX_FRAC = 0.35       // nooit meer dan 35% van de rem wegnemen

private var sustainedHighDespiteIobSinceAt: DateTime? = null

private var earlyConfirmDone: Boolean = false
private var lastEpisodeExitAt: org.joda.time.DateTime? = null  // voor grace-period herstart

// Zie kdoc bij POST_HYPO_REENTRY_GUARD_MINUTES hierboven. Bewust NIET
// episode-gebonden (geen reset bij episode-grenzen) — een hypo kan net
// vóór een nieuwe episode vallen en blijft dan alsnog relevant.
private var lastHypoActiveAt: org.joda.time.DateTime? = null

// ── SensorBlip persistentie-teller ───────────────────────────────────────
// Telt hoeveel opeenvolgende cycli de blip-conditie (slowFalling+fastRising)
// aanhoudt. Een echte sensorblip is 1-2 cycli; EWMA-naloop na echte stijging
// houdt tientallen cycli aan. Na 2 cycli beschouwen we het als echte stijging.
// BLIJFT bewust top-level (22/07/2026, de gebruiker: eerste poging verplaatste dit
// naar een klasse-veld voor persistentie, maar `maybeResetEarlyOnDecel`
// hierboven is een top-level functie die deze teller rechtstreeks reset —
// die kan een klasse-veld niet bereiken. Persistentie is daarom apart
// opgelost via context-parameter-functies (zie loadSensorBlipStreakCount/
// saveSensorBlipStreakCount hieronder), aangeroepen vanuit de klasse op de
// plekken waar context wél beschikbaar is — zie FCLvNext-init en de
// increment-site verderop).
private var sensorBlipStreakCount: Int = 0

// ── Explosieve-stijging-boost teller (3-4/9/2026) ────────────────────────
// Episode-gebonden: telt hoeveel opeenvolgende cycli de EXPLOSIVE_RISE-boost
// (zie kdoc bij EXPLOSIVE_RISE_LOWER hierboven) al heeft toegepast, zodat
// deze na EXPLOSIVE_RISE_MAX_CYCLES vanzelf stopt binnen dezelfde episode.
// Bewust GEEN app-restart-persistentie zoals sensorBlipStreakCount hierboven
// (dat loste een ander, dieperliggend top-level-functie-probleem op) — hier
// volstaat een simpele reset naar 0 bij herstart: in het ergste geval mag de
// boost dan één cyclus te veel, wat ruim binnen de bestaande veiligheidsmarges
// (PEAK_IOB_BRAKE, projectedMinNoInsulin-poort) blijft.
private var explosiveRiseBoostCycles: Int = 0

// Geldigheidsduur kort houden (15 min): een streak is per ontwerp maar 1-2
// cycli relevant, dus een oudere opgeslagen waarde is toch al achterhaald
// en wordt genegeerd (val terug op 0) — zelfde redenering als bij een
// gewone binnen-episode reset.
private const val SENSOR_BLIP_STREAK_PREFS = "fcl_taper_state"
private const val SENSOR_BLIP_STREAK_KEY = "sensor_blip_streak_count"
private const val SENSOR_BLIP_STREAK_TS_KEY = "sensor_blip_streak_count_saved_at_ms"
private const val SENSOR_BLIP_STREAK_MAX_AGE_MS = 15L * 60L * 1000L

private fun loadSensorBlipStreakCount(context: android.content.Context): Int {
    val prefs = context.getSharedPreferences(SENSOR_BLIP_STREAK_PREFS, android.content.Context.MODE_PRIVATE)
    val savedAt = prefs.getLong(SENSOR_BLIP_STREAK_TS_KEY, -1L)
    if (savedAt < 0L) return 0
    val ageMs = System.currentTimeMillis() - savedAt
    return if (ageMs in 0..SENSOR_BLIP_STREAK_MAX_AGE_MS) prefs.getInt(SENSOR_BLIP_STREAK_KEY, 0) else 0
}

private fun saveSensorBlipStreakCount(context: android.content.Context, value: Int) {
    context.getSharedPreferences(SENSOR_BLIP_STREAK_PREFS, android.content.Context.MODE_PRIVATE)
        .edit()
        .putInt(SENSOR_BLIP_STREAK_KEY, value)
        .putLong(SENSOR_BLIP_STREAK_TS_KEY, System.currentTimeMillis())
        .apply()
}

// Ringebuffer: de laatste 3 ruwe BG-waarden voor de consistenticheck
private val recentBgHistory: ArrayDeque<Double> = ArrayDeque(3)

// Ringebuffer: laatste 5 curve_fit_r2-waarden (~20-25 min), gebruikt om
// een recente compression-low/sensor-ruis-episode te herkennen vóór de
// eerste-echte-commit-vrijstelling (episodeAnyRealDeliveryDone) verderop
// wordt toegekend — zie kdoc bij EARLY_DELIVERY_MIN_RECENT_R2 hierboven.
private val recentCurveFitR2History: ArrayDeque<Double> = ArrayDeque(5)

// ── Koude-start-vrijstelling voor recentCurveFitR2History (08/09/2026, de
// gebruiker) ──────────────────────────────────────────────────────────────
// AANLEIDING: 8/9 7:24-7:44 ontbijt — de "vroege stijging bevestigd"-reset
// (lateDecayMul→1.0, dé frontload-dosis) mocht pas om 7:44 vuren terwijl
// sustainedHighSlopeMinutes de 15-minutendrempel al om 7:34 haalde. Oorzaak:
// de allereerste curve-fit van de episode (7:19, r²=0,45) bleef in dit
// 5-cycli-venster zitten tot hij er om 7:44 pas uitschoof. Die eerste fit
// van een verse episode is per definitie nog gebaseerd op maar 1-2 punten en
// daardoor structureel zwak — dat is geen sensor-artefact zoals waar deze
// vrijwaring voor bedoeld is (zie kdoc bij EARLY_DELIVERY_MIN_RECENT_R2:
// een compression-low MIDDEN in een al lopende, betrouwbare fit), maar een
// onvermijdelijke opstart-eigenschap die elke episode treft.
// Backtest 1-8/9: raakt precies de 2 gevallen deze week waar de vertraging
// aantoonbaar aan deze koude-start lag (8/9 7:24-incident zelf: 10 min
// eerder; 4/9 15:54-incident: 15 min eerder) — de overige 7 onderzochte
// vertragingen bleven ongewijzigd, want die kwamen door consistency- of
// acceleratie-afvlakking, niet door deze koude start (zie ook: "het is per
// definitie altijd veiliger om hem zo vroeg mogelijk te geven" — de
// gebruiker, 8/9/2026).
// Werking: de EERSTE meting ná elke clear() wordt niet aan de geschiedenis
// toegevoegd (dus niet meegewogen in het minimum), zonder de vrijwaring
// zelf te verzwakken voor alle latere metingen in dezelfde episode.
private var recentCurveFitR2HistorySkipNext: Boolean = true

// ── Peak-brake deceleratie-tracking ──────────────────────────────────────
// recentSlope (fast lane) van de vórige cyclus, nodig om een knik/afvlakking
// te detecteren vóórdat ctx.slope (trage lane) zelf al gedaald is.
// Gebruikt door computePeakBrake() (30/06/2026, de gebruiker: consolidatie van
// peakIobBrake/watchingSlopeOk/peakApproachFactor naar één gedeelde rem).
private var prevRecentSlopeForBrake: Double? = null

// ── Peak-brake korte-termijn-delta-tracking (17/09/2026, de gebruiker) ──
// recentDelta5m (ruwe, korte-termijn 5-minuten-stijging) van de vórige
// cyclus, voor computePeakBrake()'s delta5mDecelerating hieronder. Aanleiding:
// analyse van de 16/9 15:59- en 17/9 07:19-maaltijden liet zien dat bij een
// SCHERPE piek-en-terugval recentDelta5m al 1 cyclus eerder duidelijk afvlakt
// dan curveAcceleration (dat trager/gladder is) — zie kdoc bij
// delta5mDecelerating in computePeakBrake() voor de volledige toelichting en
// backtest. Zelfde patroon als prevRecentSlopeForBrake hierboven, apart
// bijgehouden omdat recentDelta5m een ander (ruwer, korte-termijn) signaal is.
private var prevRecentDelta5mForBrake: Double? = null

// ── Peak-brake persistentie-tracking (01/08/2026) ──────────────────
// Incident 31/07 19:00 maaltijd: het ruwe deceleratiesignaal in
// computePeakBrake() (curveFit-bevestigde recentSlope-knik) sloeg meerdere
// keren vals aan tijdens een feitelijk nog stevig doorgaande stijging
// (BG 11,0→14,8 mmol in ruim een uur). Deze vlag onthoudt of dat RUWE signaal
// ook al in de vorige cyclus aanwezig was, zodat computePeakBrake() een
// 2-cycli-persistentie-eis kan hanteren — zelfde precedent als de
// sensorBlip-streak-guard elders in dit bestand.
private var prevRawDecelForBrake: Boolean = false

// ── Peak-brake hysterese-tracking (17/07/2026) ──────────────────────────────────────────────
// Incident 17/07 13:12 UTC: iobRatio flipperde cyclus-op-cyclus rond de
// suppressThreshold (0,45→0,56→0,58→0,49→0,60) — deels doordat blokkeren zelf de
// IOB laat wegzakken en vrijgeven zelf de IOB weer laat stijgen (een
// zelf-versterkende oscillatie). computePeakBrake() gaf bij iobRatio=0,49
// (net onder de drempel) meteen volledig los ("NONE"), waarna een volle,
// ongedempte commit-dosis (1,46U) werd afgeleverd vlak vóór de daadwerkelijke
// piek. Deze vlag onthoudt of de rem de vorige cyclus actief was, zodat
// computePeakBrake() een lagere "loslaat"-drempel kan hanteren dan de
// "aangrijp"-drempel (hysterese/Schmitt-trigger) i.p.v. bij de eerste
// cyclus onder de vaste drempel meteen volledig los te laten.
private var peakBrakeWasActiveLastCycle: Boolean = false

// ── Graduele omslag-detectie (13/07/2026) ──────────────────────────
// Vult curveConfirmtOmslag aan: die vereist curveAcceleration <= 0.0 (al
// negatief). Bij een net-beginnende omslag is curveAcceleration nog positief
// maar duidelijk aan het afnemen — dit signaal vangt dat eerdere moment op
// zodat bgStijgtNogFors niet nog een hele cyclus lang een grote, ongeplafonneerde
// dosis doorlaat terwijl de curve al aan het knikken is.
private var prevCurveAccelerationForOmslag: Double? = null

// ── Stale-omslag-vrijwaring (27/08/2026) ────────────────────────────
// Backtest (27/08, 23 historische episodes uit augustus): curveConfirmtOmslag
// declareert een "omslag" zodra curveAcceleration <= 0.0 (met betrouwbare
// r²) -- maar een afnemende STIJGINGSSNELHEID is normaal ruim voordat de BG
// zelf gaat afvlakken. Op 27/08 bleef de BG na zo'n vroege "omslag"
// (19:48-20:03) nog 45+ minuten fors doorstijgen (8,9->10,7 mmol/L) terwijl
// late_decay_mul naar 0,04 kelderde en elke cyclus op de vloer (0,15U) bleef
// hangen. De bestaande reentry-vrijwaring (isReentrySignal, voor "tweede
// gang/dessert") herstelde dit pas na ~20-25 minuten.
//
// Twee alternatieven doorgerekend op dezelfde 23 episodes: (1) curveConfirmtOmslag
// pas laten gelden bij recentSlope<3,0, en (2) de late_decay_mul-vloer optrekken --
// beide gaven ongeveer evenveel extra insuline bij een terechte doorgaande stijging
// als bij een echte omslag (~coin flip, geen nettoverbetering). Een 2-cycli-
// bevestiging (dezelfde voorwaarde 2x achter elkaar, <=6 min) bleek wel een rele
// verbetering: filtert de helft van de eenmalige ruis-momenten (23->14
// triggerpunten), houdt ongeveer dezelfde trefkans (8 terecht/5 fout/1 vlak), en
// bij een misser is de reactietijd nog maar ~5-10 min i.p.v. de huidige 20-25 min.
//
// Bewust een aparte, smalle vrijwaring i.p.v. curveConfirmtOmslag zelf aanpassen:
// die blijft ongewijzigd correct voor de meerderheid van de gevallen (188 van de
// 242 kandidaat-cycli in de backtest), dit raakt alleen het specifieke patroon
// "curve zegt omslag, recentSlope zegt duidelijk van niet", en alleen na 2
// bevestigende cycli, niet op een enkele meting.
private const val STALE_OMSLAG_RECENT_SLOPE_MIN = 3.0
private const val STALE_OMSLAG_CONFIRM_MAX_GAP_MIN = 6
private var prevStaleOmslagCandidate: Boolean = false
private var prevStaleOmslagCandidateAt: DateTime? = null


private val persistCtrl = PersistentCorrectionController(
    cooldownCycles = 3,        // of 2, jij kiest
    maxBolusFraction = 0.30
)

// 24/09/2026 (de gebruiker — analyse 23/9 appeltaart+ribeye-dag): tweede,
// APARTE instantie voor een LANGZAME MAAR AANHOUDENDE STIJGING die het
// normale systeem al met commitFraction op (bijna) het maximum probeert te
// bedienen, maar toch maar een kleine daadwerkelijke dosis geeft — zoals
// 's nachts na een vet/eiwitrijke maaltijd (23:19-02:19, Bg 9-11,2 mmol
// bleef hangen terwijl commitFraction 0,7-1,0 was). Bewust een TWEEDE
// instantie i.p.v. persistCtrl hierboven hergebruiken: persistCtrl is
// getuned voor het vlak/dalend scenario en VERVANGT finalDose volledig
// (incl. hem op 0 zetten tijdens cooldown) — dat is veilig bij een vlakke
// Bg, maar zou een nog dóórgaande stijging voor cooldownCycles cycli
// blokkeren. Deze instantie wordt daarom NOOIT gebruikt om iets te
// vervangen/nullen (zie sustainedRiseResult.fired-check verderop, vlak
// vóór de downtrend-gate) — alleen om additief bovenop de al berekende
// commandedDose te tellen. maxBolusFraction lager (0,20 i.p.v. 0,30): een
// aanvulling, geen zelfstandige correctie.
private val sustainedRiseCtrl = PersistentCorrectionController(
    cooldownCycles = 3,
    maxBolusFraction = 0.20
)


private data class RescueDetectionContext(
    var state: RescueState = RescueState.IDLE,
    var armedAt: DateTime? = null,
    var armedBg: Double = 0.0,
    var armedPred60: Double = 0.0,
    var armedSlope: Double = 0.0,
    var armedAccel: Double = 0.0,
    var armedIobRatio: Double = 0.0,
    var lastConfirmAt: DateTime? = null,
    var lastReason: String = "",
    var confidence: Double = 0.0
)

private var rescue = RescueDetectionContext()

const val MAX_DELIVERY_HISTORY = 7

val deliveryHistory: ArrayDeque<Triple<DateTime, Double, Boolean>> =
    ArrayDeque()
var lastCycleFclDelivered: Boolean = false

private data class EnergyResult(
    val total: Double,
    val delta: Double,
    val slope: Double,
    val accel: Double
)

private fun calculateEnergy(
    ctx: FCLvNextContext,
    kDelta: Double,
    kSlope: Double,
    kAccel: Double,
    config: FCLvNextConfig
): EnergyResult {

    val delta = ctx.deltaToTarget * kDelta
    val slope = ctx.slope * kSlope
    val accel = ctx.acceleration * kAccel

    val consistency = ctx.consistency
        .coerceAtLeast(config.minConsistency)
        .let { Math.pow(it, config.consistencyExp) }

    val total = (delta + slope + accel) * consistency

    return EnergyResult(total = total, delta = delta, slope = slope, accel = accel)
}

// ── Snelle-afremming demping (27/07/2026) — zie kdoc bij de aanroep
// in FCLvNext.buildAdvice()/de hoofdcyclus voor de volledige aanleiding
// (maaltijd 27/07, cyclus 19:18: ctx.slope liep nog voor op een al
// ingestorte ctx.recentSlope). FAST_LANE_MIN_MUL is een BODEM, geen extra
// hard-stop — de bestaande IOB-/peak-/downtrend-gates blijven ongemoeid
// naast deze factor werken.
private const val FAST_LANE_MIN_SLOPE = 1.5          // mmol/L/h — alleen relevant bij echte druk
private const val FAST_LANE_RATIO_THRESHOLD = 0.35   // recentSlope/slope onder deze grens = "gat"
// 27/07/2026 — bewust GEEN meercyclus-bevestiging (i.t.t. de meeste
// andere confirm-cycles in dit bestand): backtest tegen de 27/07-log liet
// zien dat het "gat" tussen slope en recentSlope hier typisch maar 1 cyclus
// breed is — bij de volgende cyclus is slope zelf al meegezakt (of de trend
// is dan al duidelijk negatief, waar updateDowntrendGate het overneemt), dus
// een 2e bevestigende cyclus komt vrijwel altijd te laat en zou de fix voor
// precies het gerapporteerde geval (19:18) krachteloos maken. De strengheid
// zit in de drie-voorwaardige AND hierboven i.p.v. in herhaling over cycli.
private const val FAST_LANE_CONFIRM_CYCLES = 1
private const val FAST_LANE_MIN_MUL = 0.6            // bodem van de demping (nooit sterker)

private data class FastLaneDampening(
    val mul: Double,
    val confirmCount: Int,
    val locked: Boolean,
    val reason: String
)

private fun computeFastLaneDampening(
    ctx: FCLvNextContext,
    confirmCountIn: Int
): FastLaneDampening {
    val slopeRatio = if (ctx.slope > 0.01) ctx.recentSlope / ctx.slope else 1.0

    val collapsed =
        ctx.slope >= FAST_LANE_MIN_SLOPE &&
            ctx.deltaToTarget > 0.3 &&
            slopeRatio < FAST_LANE_RATIO_THRESHOLD

    val confirmCount = if (collapsed) (confirmCountIn + 1).coerceAtMost(10) else 0
    val locked = confirmCount >= FAST_LANE_CONFIRM_CYCLES

    val mul = if (locked) {
        // Ratio op (of net onder) de drempel → mul ≈ 1.0 (geen sprong).
        // Ratio richting 0 (of negatief, d.w.z. al aan het omslaan) → mul
        // zakt geleidelijk naar de bodem FAST_LANE_MIN_MUL.
        val t = smooth01((FAST_LANE_RATIO_THRESHOLD - slopeRatio.coerceAtLeast(0.0)) / FAST_LANE_RATIO_THRESHOLD)
        lerp(1.0, FAST_LANE_MIN_MUL, t)
    } else 1.0

    val reason = if (locked)
        "SNELLE AFREMMING: recentSlope=${"%.2f".format(ctx.recentSlope)} vs slope=${"%.2f".format(ctx.slope)} " +
            "(ratio ${"%.2f".format(slopeRatio)}) → energie x${"%.2f".format(mul)}"
    else ""

    return FastLaneDampening(mul = mul, confirmCount = confirmCount, locked = locked, reason = reason)
}

private fun calculateStagnationBoost(
    ctx: FCLvNextContext,
    config: FCLvNextConfig
): Double {

    val active =
        ctx.deltaToTarget >= config.stagnationDeltaMin &&
            ctx.slope > config.stagnationSlopeMaxNeg &&
            ctx.slope < config.stagnationSlopeMaxPos &&
            kotlin.math.abs(ctx.acceleration) <= config.stagnationAccelMaxAbs &&
            ctx.consistency >= config.minConsistency

    if (!active) return 0.0

    return config.stagnationEnergyBoost * ctx.deltaToTarget
}


private fun energyToInsulin(
    energy: Double,
    effectiveISF: Double,
    config: FCLvNextConfig
): Double {
    if (energy <= 0.0) return 0.0
    return (energy / effectiveISF) * config.gain
}


private fun decide(ctx: FCLvNextContext): DecisionResult {

    // === LAYER A — HARD STOPS ===
    if (ctx.consistency < 0.2) {
        return DecisionResult(
            allowed = false,
            force = false,
            dampening = 0.0,
            reason = "Hard stop: unreliable data"
        )
    }

    if (ctx.iobRatio > 1.1) {
        return DecisionResult(
            allowed = false,
            force = false,
            dampening = 0.0,
            reason = "Hard stop: IOB saturated"
        )
    }

    // === LAYER C — FORCE ALLOW ===
    if (ctx.slope > 2.0 && ctx.acceleration > 0.5 && ctx.consistency > 0.6) {
        return DecisionResult(
            allowed = true,
            force = true,
            dampening = 1.0,
            reason = "Force: strong rising trend"
        )
    }

    // === LAYER B — SOFT ALLOW ===

    val consistencyFactor =
        if (ctx.slope >= 0.6 && ctx.acceleration >= 0.15)
            1.0
        else
            ctx.consistency.coerceIn(0.3, 1.0)

    return DecisionResult(
        allowed = true,
        force = false,
        dampening = consistencyFactor,
        reason = "Soft allow"
    )
}

// internal (not private) only so that ExecuteDeliveryTest can call it
internal fun executeDelivery(
    dose: Double,
    hybridPercentage: Int,
    cycleMinutes: Int = 5,           // AAPS-cycle (typisch 5 min)
    maxTempBasalRate: Double = 25.0, // pomp/driver limiet (later pref)
    bolusStep: Double = 0.05,        // SMB stap
    basalRateStep: Double = 0.05,    // rate stap in U/h
    minSmb: Double = 0.05,
    smallDoseThreshold: Double = 0.3
): ExecutionResult {

    val cycleH = (cycleMinutes / 60.0).coerceAtLeast(1.0 / 60.0) // nooit 0
    val maxBasalUnitsThisCycle = (maxTempBasalRate.coerceAtLeast(0.0) * cycleH).coerceAtLeast(0.0)

    // helper: zet units -> rate, clamp en round
    fun unitsToRoundedRate(units: Double): Double {
        if (units <= 0.0) return 0.0
        val wantedRate = units / cycleH
        val cappedRate = wantedRate.coerceAtMost(maxTempBasalRate.coerceAtLeast(0.0))
        return roundToStep(cappedRate, basalRateStep).coerceAtLeast(0.0)
    }

    // 0) niets te doen: stuur expliciet 0-rate zodat lopende temp basal niet doorloopt
    if (dose <= 0.0) {
        return ExecutionResult(
            bolus = 0.0,
            basalRate = 0.0,
            deliveredTotal = 0.0
        )
    }

    // 1) Alle doses < smallDoseThreshold → volledig basaal
    if (dose < smallDoseThreshold || hybridPercentage <= 0) {

        val basalUnitsPlanned = dose.coerceAtMost(maxBasalUnitsThisCycle)
        val basalRateRounded = unitsToRoundedRate(basalUnitsPlanned)
        val basalUnitsDelivered = basalRateRounded * cycleH

        // Eventueel restant (door cap/afronding) alsnog via SMB
        val missing = (dose - basalUnitsDelivered).coerceAtLeast(0.0)
        val bolusRounded =
            if (missing >= minSmb)
                roundToStep(missing, bolusStep).coerceAtLeast(minSmb)
            else
                0.0

        return ExecutionResult(
            bolus = bolusRounded,
            basalRate = basalRateRounded,
            deliveredTotal = basalUnitsDelivered + bolusRounded
        )
    }

    // 3) hybride split (units), maar: bolus-deel < minSmb => schuif naar basaal (geen SMB-only!)
    val hp = hybridPercentage.coerceIn(0, 100)
    var basalUnitsWanted = dose * (hp / 100.0)
    var bolusUnitsWanted = (dose - basalUnitsWanted).coerceAtLeast(0.0)

    if (bolusUnitsWanted in 0.0..(minSmb - 1e-9)) {
        basalUnitsWanted = dose
        bolusUnitsWanted = 0.0
    }

    // 4) bolus afronden (kan 0 worden als we alles basaal willen)
    var bolusRounded = if (bolusUnitsWanted >= minSmb) {
        roundToStep(bolusUnitsWanted, bolusStep)
            .coerceAtLeast(minSmb)
            .coerceAtMost(dose)
    } else 0.0

    // 5) resterende units naar basaal, maar cap op wat in deze cycle kan
    val remainingForBasal = (dose - bolusRounded).coerceAtLeast(0.0)
    val basalUnitsPlanned = remainingForBasal.coerceAtMost(maxBasalUnitsThisCycle)

    val basalRateRounded = unitsToRoundedRate(basalUnitsPlanned)
    val basalUnitsDelivered = basalRateRounded * cycleH

    // 6) wat we niet kwijt konden via basaal (cap/rounding) => als extra SMB proberen
    val missing = (remainingForBasal - basalUnitsDelivered).coerceAtLeast(0.0)

    if (missing >= minSmb) {
        val extraBolus = roundToStep(missing, bolusStep).coerceAtLeast(minSmb)
        bolusRounded = (bolusRounded + extraBolus).coerceAtMost(dose)
    }

    val deliveredTotal = bolusRounded + basalUnitsDelivered

    return ExecutionResult(
        bolus = bolusRounded,
        basalRate = basalRateRounded,
        deliveredTotal = deliveredTotal
    )
}


private fun iobDampingFactor(
    iobRatio: Double,
    config: FCLvNextConfig,
    power: Double
): Double {

    val r = iobRatio.coerceIn(0.0, 2.0)

    if (r <= config.iobStart) return 1.0
    if (r >= config.iobMax) return config.iobMinFactor

    val x = ((r - config.iobStart) /
        (config.iobMax - config.iobStart))
        .coerceIn(0.0, 1.0)

    val shaped = 1.0 - Math.pow(x, power)

    return (config.iobMinFactor +
        (1.0 - config.iobMinFactor) * shaped)
        .coerceIn(config.iobMinFactor, 1.0)
}

/**
 * Log only (15/11/2026): the IOB ratio on the scale of the relative IOB cover, the IOB factor that follows from it, and
 * the step decay brake. Does not change any dose. Never throws.
 */
private fun logIobRelative(
    context: android.content.Context,
    iobRatio: Double,
    iob: Double,
    mmolAboveTarget: Double,
    slope: Double,
    recentSlope: Double,
    peakIobBoost: Double,
    config: FCLvNextConfig,
    iobPower: Double,
    stepBrake: Double,
    relaxWeight: Double,
    factorOriginal: Double,
    stepBrakeOriginal: Double
) {
    try {
        val ratioRel = IobRelativeLog.equivalentRatio(
            iob, mmolAboveTarget, slope, recentSlope, InsulinBudget.reference(context)
        )
        if (!IobRelativeLog.worthStoring(iobRatio, ratioRel)) return
        val factorRel = iobDampingFactor((ratioRel / peakIobBoost).coerceAtLeast(0.0), config, iobPower)
        IobRelativeLog.addEvent(
            context,
            IobRelativeLog.Event(System.currentTimeMillis(), ratioRel, factorRel, stepBrake, relaxWeight, factorOriginal, stepBrakeOriginal)
        )
    } catch (_: Exception) {
    }
}

private fun roundToStep(value: Double, step: Double): Double {
    if (step <= 0.0) return value
    return (kotlin.math.round(value / step) * step)
}

// ── Echte-stijging-eis voor het eerste, ongetemperde commit (12/09/2026, de
// gebruiker) ─────────────────────────────────────────────────────────────
// AANLEIDING: 12/9 16:49 -- een verse episode (BG al 65-80 min stabiel hoog
// in de HIGH-zone, zonder dat er insuline werd gegeven) sloeg om 16:49 om
// naar CONFIRMED met slechts 0,06 mmol stijging in 5 minuten, en kreeg
// daardoor de volledig ongetemperde eerste-commit-behandeling: 3,55U in een
// keer, terwijl bg nog geen 2,71 mmol boven target stond. Nodig weer eten om
// de daaropvolgende val te breken.
//
// OORZAAK: de confidence-score in detectMealSignal() hieronder weegt drie
// termen (slope 45%, acceleratie 35%, delta-tot-target 20%). deltaScore
// verzadigt al bij een BG die simpelweg al ~1 mmol boven de drempel staat --
// ONGEACHT of er een echte, verse stijging is. Bij dit incident leverde
// deltaScore in zijn eentje (0,20 * 1,638 speed-mul = 0,33) al meer op dan
// de hele mealConfirmConfidence-drempel (0,45), terwijl de echte
// stijgings/acceleratie-bewijslast (riseEvidence, zie MealSignal.riseEvidence
// hieronder) maar 0,12 was.
//
// BACKTEST (7 dagen, 12/9-CSV, alle 21 "eerste-commit"-momenten met
// commandedDose>0): riseEvidence van dit incident (0,12) lag ruim onder alle
// 20 overige, legitieme eerste commits die week (allemaal >=0,29) -- een
// drempel van 0,20 scheidt de twee groepen schoon, met marge aan beide
// kanten. Zelfde patroon (riseEvidence zelfs 0,0) gevonden bij een tweede,
// kleinere episode (9/9 20:34, 0,76U, via het UNCERTAIN-pad in plaats van
// CONFIRMED) -- ook die wordt door dezelfde vaste drempel geraakt.
//
// TOEPASSING (zie detectMealSignal() en baseCommitFraction hieronder):
// 1) CONFIRMED vereist nu ook riseEvidence >= deze drempel (zakt anders
//    terug naar UNCERTAIN, als de overige voorwaarden dat nog toestaan) --
//    houdt de MealState zelf eerlijker, voor alle plekken die op CONFIRMED
//    vertrouwen (aggressie, peak-onderdrukking, absorptie, etc.).
// 2) Het eerste echte commit van een episode (!episodeAnyRealDeliveryDone)
//    wordt gedempt als riseEvidence onder deze drempel blijft -- dit is de
//    stap die de dosis daadwerkelijk verkleint (zie kdoc bij
//    MEAL_LOW_EVIDENCE_MIN_DAMP hieronder: lateDecayMul zelf greep hier niet
//    aan, want die rem is pas actief vanaf commitNr>1).
private const val MEAL_CONFIRM_MIN_RISE_EVIDENCE = 0.20

// Nooit helemaal naar 0 dempen: bij riseEvidence=0,0 is er nog steeds een
// niet-nul kans dat dit toch een (traag startende) maaltijd is, en
// hypoProtection()/de overige guards blijven de echte achtervang. Deze
// vloer geeft zo'n moment een klein, veilig trickle-doseje i.p.v. helemaal
// niets, terwijl de volle, ongetemperde dosis wordt voorkomen.
private const val MEAL_LOW_EVIDENCE_MIN_DAMP = 0.15

private fun detectMealSignal(ctx: FCLvNextContext, config: FCLvNextConfig): MealSignal {

    // basisvoorwaarden: voldoende data
    if (ctx.consistency < config.minConsistency) {
        return MealSignal(MealState.NONE, 0.0, "Low consistency")
    }

    val thresholdMul = config.mealDetectThresholdMul

    val slopeMin = config.mealSlopeMin * thresholdMul
    val accelMin = config.mealAccelMin * thresholdMul
    val deltaMin = config.mealDeltaMin * thresholdMul


    // confidence: combineer factoren (simpel, maar werkt)
    val slopeEff = maxOf(ctx.slope, ctx.recentSlope * 0.6)
    val rising = slopeEff > slopeMin
    val accelerating = ctx.acceleration > accelMin
    val aboveTarget = ctx.deltaToTarget > deltaMin

    val slopeScore = ((ctx.slope - slopeMin) / config.mealSlopeSpan).coerceIn(0.0, 1.0)
    val accelScore = ((ctx.acceleration - accelMin) / config.mealAccelSpan).coerceIn(0.0, 1.0)
    val deltaScore = ((ctx.deltaToTarget - deltaMin) / config.mealDeltaSpan).coerceIn(0.0, 1.0)

    // 12/09/2026 -- zie kdoc bij MEAL_CONFIRM_MIN_RISE_EVIDENCE hierboven:
    // het deel van confidence dat een ECHTE stijging/acceleratie vereist,
    // los van hoe ver bg toevallig al boven target staat (deltaScore).
    val riseEvidence = 0.45 * slopeScore + 0.35 * accelScore

    val confidence =
        (riseEvidence + 0.20 * deltaScore)
            .let { it * config.mealConfidenceSpeedMul }
            .coerceIn(0.0, 1.0)

    // state
    val baseState = when {
        // 12/09/2026 -- riseEvidence-eis toegevoegd (zie kdoc bij
        // MEAL_CONFIRM_MIN_RISE_EVIDENCE hierboven): zonder deze eis kon
        // een bg die simpelweg al lang hoog staat, met bijna geen verse
        // stijging, toch CONFIRMED worden puur via deltaScore.
        rising && accelerating && aboveTarget && confidence >= config.mealConfirmConfidence &&
            riseEvidence >= MEAL_CONFIRM_MIN_RISE_EVIDENCE ->
            MealState.CONFIRMED

        (rising || accelerating) && aboveTarget && confidence >= config.mealUncertainConfidence ->
            MealState.UNCERTAIN

        else -> MealState.NONE
    }

    // Aanhoudende stijging detector: pakt trage-start koolhydraatrijke maaltijden
    // op die de normale slope/accel detector missen.
    // Criteria (gebaseerd op 30-daagse xDrip data analyse):
    //   - 3 opeenvolgende stijgende BG-punten
    //   - Minstens 2 van die 3 deltas > 0.3 mmol per 5 min
    //   - Totale stijging > 0.6 mmol over 15 min
    //   - BG huidig > 5.5 mmol
    // Filtert snoepjes eruit: typisch max 0.3-0.4 mmol/5min,
    // nooit 3 opeenvolgende stijgingen boven 0.3 mmol.
    val sustainedRiseConfirmed: Boolean = run {
        val hist = ctx.input.bgHistory
        if (hist.size < 4 || ctx.input.bgNow < 5.5) return@run false
        val sorted = hist.sortedByDescending { it.first.millis }.take(4)
        val bg0 = sorted[0].second
        val bg1 = sorted[1].second
        val bg2 = sorted[2].second
        val bg3 = sorted[3].second
        val d1 = bg0 - bg1
        val d2 = bg1 - bg2
        val d3 = bg2 - bg3
        val allRising = d1 > 0.0 && d2 > 0.0 && d3 > 0.0
        val strongCount = listOf(d1, d2, d3).count { it > 0.3 }
        val totalRise = bg0 - bg3
        allRising && strongCount >= 2 && totalRise > 0.6
    }

    val state = when {
        baseState == MealState.CONFIRMED || sustainedRiseConfirmed ->
            MealState.CONFIRMED
        baseState == MealState.UNCERTAIN -> MealState.UNCERTAIN
        else -> MealState.NONE
    }
    val srTag = if (sustainedRiseConfirmed && baseState != MealState.CONFIRMED) " +SR" else ""

    val reason = "MealSignal=$state$srTag conf=${"%.2f".format(confidence)}"
    return MealSignal(state, confidence, reason, riseEvidence)
}


// NIEUW:
private fun canCommitNow(
    now: DateTime,
    ctx: FCLvNextContext,
    config: FCLvNextConfig,
    minutesSinceEpisodeStart: Int = 999   // 999 = geen actieve episode
): Boolean {
    val last = lastCommitAt ?: return true
    val minutes = org.joda.time.Minutes.minutesBetween(last, now).minutes
    val baseCooldown = config.commitCooldownMinutes

    // Dynamische cooldown: sneller bij hoge delta
    val effectiveCooldown = when {
        ctx.deltaToTarget >= 4.0 -> baseCooldown / 2
        ctx.deltaToTarget >= 3.0 -> (baseCooldown * 0.75).toInt()
        else -> baseCooldown
    }

    // ✅ NIEUW: vroege episode override — kortere cooldown bij bewezen maaltijdstijging
    // Alleen actief in eerste 15 minuten van een CONFIRMED episode, en alleen als IOB
    // nog niet zo hoog is dat de peakIobBrake (Patch 1) al zou moeten ingrijpen.
    //
    // Cap verlaagd 5 -> 3 (26/08/2026, gebruiker): "minutes" hierboven komt uit
    // Joda's Minutes.minutesBetween(), dat AFRONDT NAAR BENEDEN (whole minutes,
    // geen seconden). Een cyclus die in werkelijkheid 4 min 55 sec na de vorige
    // commit binnenkomt (heel normaal bij BG-metingen die niet exact om de 5:00
    // binnenkomen) telt dus als "4", niet "5" — en werd bij een cap van 5 dan
    // alsnog geblokkeerd, precies in de eerste, belangrijkste minuten van een
    // maaltijd. Bevestigd in de historische data (v9/v10-csv's): meerdere
    // momenten met minutes_since_commit==4, vroege episode, lage IOB en toch
    // geen commit. Cap van 3 geeft ruim voldoende marge tegen die normale
    // meet-jitter, zonder de facto twee commits binnen één BG-reading toe te
    // staan (die readings komen nooit dichter dan ~3-4 min na elkaar binnen).
    val earlyEpisodeCooldown =
        if (minutesSinceEpisodeStart in 0..config.earlyEpisodeWindowMinutes &&
            ctx.iobRatio < config.earlyEpisodeCooldownIobMax) {
            effectiveCooldown.coerceAtMost(config.earlyEpisodeMinCooldownMinutes)
        } else {
            effectiveCooldown
        }


    return minutes >= earlyEpisodeCooldown
}

private data class CommitTrigger(
    val ok: Boolean,
    val reason: String,
    /** Size factor (0..1) of the commit from the distance to target. See [CommitGate.deltaWeight]. */
    val deltaWeight: Double = 1.0
)

private fun accelFirstCommitTrigger(
    ctx: FCLvNextContext,
    peak: PeakEstimate,
    mealSignal: MealSignal,
    config: FCLvNextConfig,
    prePeakCommitWindow: Boolean,
    trend: TrendDecision
): CommitTrigger {

    // Basiseisen: data ok + boven target
    if (ctx.consistency < config.minConsistency) {
        return CommitTrigger(false, "COMMIT accel-first: low consistency")
    }
    // v152: no hard step at 0.8 mmol/L any more. The commit grows smoothly from 0.5 to 0.8 mmol/L
    // above target (CommitGate.deltaWeight). Below 0.5 there is still no commit.
    val deltaWeight = CommitGate.deltaWeight(ctx.deltaToTarget)
    if (deltaWeight <= 0.0) {
        return CommitTrigger(false, "COMMIT accel-first: delta too low")
    }

    // Fast-lane rise (must). The limits are in CommitGate (also used by the Analyser).
    val fastLane = CommitGate.fastLane(ctx.recentDelta5m, ctx.recentSlope)

    // Accel must be meaningful
    val accelOk = CommitGate.accelOk(ctx.acceleration, ctx.recentDelta5m)

    // Meal “context” (any of these makes it more legit)
    val mealContext =
        mealSignal.state != MealState.NONE ||
            prePeakCommitWindow ||
            trend.state == TrendState.RISING_CONFIRMED ||
            peak.state == PeakPredictionState.WATCHING

    val ok = mealContext && fastLane && accelOk

    return CommitTrigger(
        ok = ok,
        reason = "COMMIT accel-first: mealCtx=$mealContext fast=$fastLane accelOk=$accelOk" +
            (if (deltaWeight < 1.0 - 1e-9) " deltaWeight=${"%.2f".format(deltaWeight)}" else ""),
        deltaWeight = deltaWeight
    )
}

// v120 -- HARDE TRAPFUNCTIE VERVANGEN DOOR VLOEIENDE OVERGANG (17/09/2026, de
// gebruiker) --------------------------------------------------------------
// AANLEIDING: gebruiker vroeg of alle rem-loslaat/rem-aanzet-mechanismen wel
// dynamisch genoeg zijn (deltaTarget/iobRatio/acceleratie), of dat er nog
// keiharde aan/uit-schakelaars zitten. Deze functie was zo'n schakelaar: bij
// het oversteken van een BG-zonegrens sprong de commit-grootte in 1 cyclus
// met tot 33% (0,75->1,00) of 10% (1,00->1,10), ongeacht hoe dicht bij de
// grens BG zat.
// OPLOSSING: lineaire overgang tussen dezelfde ankerwaarden (via
// interpLinear, zie declaratie), verschoven zodat elke oude waarde precies
// bereikt wordt op de bijbehorende oude grens -- de nieuwe functie is
// daardoor op geen enkel punt hoger dan de oude (geverifieerd door
// terugrekenen op 3 weken data/2 gebruikers, 5766 cycli: max verschil 0,00,
// dus uitsluitend gladgestreken, nooit agressiever).
// De absolute hypo-vloer (bgNow<=4.4 -> 0.0) blijft een harde knip: dat is
// een veiligheidsgrens, geen geleidelijkheids-kandidaat.
private fun commitFractionZoneFactor(delta: Double, bgNow: Double, mealActive: Boolean = false): Double {
    if (bgNow <= 4.4) return 0.0
    val inRangeVal = if (mealActive) 0.75 else 0.55
    val xs = doubleArrayOf(-2.0, 0.6, 2.0, 4.5, 7.0)
    val ys = doubleArrayOf(inRangeVal, inRangeVal, 0.75, 1.00, 1.10)
    return interpLinear(delta, xs, ys)
}

private data class PreReserveDecision(
    val active: Boolean,
    val deliverNow: Double,
    val stash: Double,
    val reason: String
)

/**
 * Holds a part of an early dose back while the meal is still uncertain, and puts it in the reserve.
 *
 * [relax] fades this whole split out. At 0.0 nothing changes. At 1.0 the full dose is given now and nothing is held
 * back. In between the share that is given now moves smoothly toward 1.0. TRIED AND REJECTED on 29/12/2026: the
 * strength stays 0 and there is no card on the screen, because the simulator showed it makes the largest dose come
 * LATER, not earlier. The measurement and the reason are with PRE_RESERVE_RELAX in ExperimentStrengths.kt.
 *
 * WHY: measured over seven days of two users, the reserve was filled 52 and 65 times (22.77 U and 15.57 U), but only
 * 24 and 28 of those were ever released (6.73 U and 6.23 U). The rest, 78 percent and 60 percent, was thrown away by
 * handleReserveResetAndTtl, which clears the reserve on the first new commit. So the reserve waits for the meal to be
 * confirmed, and the confirmation itself destroys it. For one tester that holding back happens at meal minute 32
 * (median) while his doses above max SMB land at meal minute 104 (median, 4 of 5 after minute 45): the algorithm
 * rations early and has to catch up late. The rule of this project is that earlier insulin is better than more
 * insulin later, so this card can give that early part back.
 */
private fun computePreReserveSplit(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    commandedDose: Double,
    config: FCLvNextConfig,
    bgZone: BgZone,
    relax: Double
): PreReserveDecision {

    // Alleen bij meal-like maar onzeker
    if (mealSignal.state != MealState.UNCERTAIN) {
        return PreReserveDecision(false, commandedDose, 0.0, "")
    }

    // Geen kleine doses knijpen
    if (commandedDose < 0.5) {
        return PreReserveDecision(false, commandedDose, 0.0, "")
    }

    // Als IOB al hoog is → later mechanisme
    if (ctx.iobRatio >= 0.35) {
        return PreReserveDecision(false, commandedDose, 0.0, "")
    }

    // Als we al duidelijk afremmen → niet hier
    if (ctx.acceleration < 0.0) {
        return PreReserveDecision(false, commandedDose, 0.0, "")
    }

    // 🔹 Speciale versnelling voor echte maaltijdstijging in EXTREME
    val isAggressiveMealRise =
        bgZone == BgZone.EXTREME &&
            ctx.slope >= 0.9 &&
            ctx.acceleration >= 0.30 &&
            ctx.consistency >= config.episodeMinConsistency &&
            ctx.iobRatio < 0.60

    // Split: deliverFrac daalt vloeiend bij hogere doses
    val deliverFrac =
        if (isAggressiveMealRise) {
            0.85   // bijna alles leveren → sneller IOB
        } else {
            when {
                commandedDose <= 0.8 -> 0.65
                commandedDose >= 1.2 -> 0.50

                else                 -> {
                    // lineair van 0.65 → 0.50 tussen 0.8 en 1.2
                    val t = (commandedDose - 0.8) / (1.2 - 0.8)   // 0..1
                    0.65 - t * (0.65 - 0.50)
                }
            }
        }

    // Card 13: move the share that is given now smoothly toward the whole dose. At relax 1.0 nothing is held back.
    val r = if (relax.isFinite()) relax.coerceIn(0.0, 1.0) else 0.0
    val deliverFracRelaxed = deliverFrac + (1.0 - deliverFrac) * r

    val deliverNow = (commandedDose * deliverFracRelaxed)
        .coerceAtMost(commandedDose)
        .coerceAtLeast(0.0)
    val stash = commandedDose - deliverNow

    return PreReserveDecision(
        active = true,
        deliverNow = deliverNow,
        stash = stash,
        reason =
            "PRE-RESERVE SPLIT: UNCERTAIN meal, low IOB (${ctx.iobRatio}), " +
                "dose=${"%.2f".format(commandedDose)}U → " +
                "${"%.2f".format(deliverNow)}U now / ${"%.2f".format(stash)}U reserve"
    )
}


private fun preMealRiseFloorU(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    bgZone: BgZone,
    suppressForPeak: Boolean,
    stagnationActive: Boolean,
    accessLevel: DoseAccessLevel,
    maxBolus: Double,
    config: FCLvNextConfig
): Double {

    // ── 1️⃣ WHEN: context & veiligheid ──

    // Alleen vóór meal confirm
    if (mealSignal.state == MealState.CONFIRMED) return 0.0

    // Geen floor tijdens peak/absorptie of stagnation
    if (suppressForPeak || stagnationActive) return 0.0

    if (ctx.recentDelta5m <= -0.06 || ctx.recentSlope <= -0.20) return 0.0

    // Respecteer harde blokkade
    if (accessLevel == DoseAccessLevel.BLOCKED) return 0.0

    // Duidelijke, consistente stijging boven target
    val rising =
        ctx.consistency >= config.episodeMinConsistency &&
            (
                // normale pre-meal rise
                (ctx.deltaToTarget >= 1.2 && ctx.slope >= 0.30)
                    ||
                    // 🔥 agressieve meal rise in EXTREME
                    (
                        bgZone == BgZone.EXTREME &&
                            ctx.deltaToTarget >= 2.0 &&
                            ctx.slope >= 0.60 &&
                            ctx.acceleration >= 0.20
                        )
                )

    if (!rising) return 0.0


    // ── 2️⃣ HOW MUCH: schaal via maxBolus ──

    val zoneFraction = when (bgZone) {
        BgZone.MID     -> 0.07
        BgZone.HIGH    -> 0.12
        BgZone.EXTREME -> 0.20
        else           -> 0.0
    }

    if (zoneFraction == 0.0) return 0.0

    val rawFloor = maxBolus * zoneFraction

    // Veiligheidsclamps
    return rawFloor
        .coerceAtLeast(0.05)
        .coerceAtMost(0.50)
}



private fun computeCommitFraction(
    signal: MealSignal,
    config: FCLvNextConfig
): Double = when (signal.state) {

    MealState.NONE -> 0.0

    MealState.UNCERTAIN -> {
        val t =
            ((signal.confidence - config.mealUncertainConfidence) /
                (config.mealConfirmConfidence - config.mealUncertainConfidence))
                .coerceIn(0.0, 1.0)

        config.uncertainMinFraction +
            t * (config.uncertainMaxFraction - config.uncertainMinFraction)
    }

    MealState.CONFIRMED -> {
        val t =
            ((signal.confidence - config.mealConfirmConfidence) /
                (1.0 - config.mealConfirmConfidence))
                .coerceIn(0.0, 1.0)

        config.confirmMinFraction +
            t * (config.confirmMaxFraction - config.confirmMinFraction)
    }
}


private fun minutesSince(ts: DateTime?, now: DateTime): Int {
    if (ts == null) return Int.MAX_VALUE
    return org.joda.time.Minutes.minutesBetween(ts, now).minutes
}

private fun isInAbsorptionWindow(now: DateTime, config: FCLvNextConfig): Boolean {
    val m = minutesSince(lastCommitAt, now)
    return m in 0..config.absorptionWindowMinutes
}


private data class HypoProtection(
    val active: Boolean,
    val projectedMin: Double,
    val projectedMinNoInsulin: Double,
    val projectedMinWithPlannedInsulin: Double,
    val reason: String,
    // Grootste dosis die op alle horizons (30/60/90 min) nog boven
    // blockThreshold blijft — 0.0 als zelfs 0U al onveilig projecteert
    // (projectedMinNoInsulin < blockThreshold, dan kan geen dosis helpen),
    // anders plannedDoseU zelf bij een bypass (17/07/2026, de gebruiker: right-sizing
    // i.p.v. alles-of-niets, zie kdoc bij de aanroep in de hoofdlus).
    val maxSafeDoseU: Double = 0.0
)

// ── Geleidelijke maaltijd-compensatie (14/09/2026, de gebruiker) — zie kdoc
// bij de toepassing in hypoProtection() (mealCompensationFactor). Onder
// MEAL_COMPENSATION_SLOPE_MIN: geen compensatie (1,0, ongewijzigd gedrag).
// Van MEAL_COMPENSATION_SLOPE_MIN tot MEAL_COMPENSATION_SLOPE_FULL: lineair
// van MEAL_COMPENSATION_FACTOR_AT_MIN naar MEAL_COMPENSATION_FACTOR_FULL.
// Vanaf MEAL_COMPENSATION_SLOPE_FULL: exact de oude, vaste 0,55 -- bestaand
// gedrag bij een duidelijke stijging blijft onveranderd.
private const val MEAL_COMPENSATION_SLOPE_MIN = 1.0
private const val MEAL_COMPENSATION_SLOPE_FULL = 2.0
private const val MEAL_COMPENSATION_FACTOR_AT_MIN = 0.80
private const val MEAL_COMPENSATION_FACTOR_FULL = 0.55

// ── Verlengde maaltijd-compensatie + lagere bg-poort (03/10/2026, de gebruiker) ──
// AANLEIDING: ontbijt 3/10, 10:33 — bevestigde maaltijd (CONFIRMED), recentSlope
// 3,30 mmol/u (al ruim boven MEAL_COMPENSATION_SLOPE_FULL), bgNow 6,6 mmol. Twee
// aparte problemen vielen hier samen:
// (1) de bg-poort hieronder in hypoProtection() eiste bgNow>=7,0 (of iobRatio<0,10)
//     voordat ENIGE compensatie gold — bij 6,6 kreeg deze cyclus dus compensatie-
//     factor 1,0 (geen compensatie), ondanks de eigen kdoc bij die poort die stelt
//     dat "de eerste, grootste commit van een maaltijd vrijwel altijd bij bgNow
//     6-6,5 valt" — exact het bereik dat de poort op 7,0 zelf mist.
// (2) de bestaande slope-ramp stopt bij SLOPE_FULL (2,0): een nóg sterkere,
//     onmiskenbaardere stijging (hier 3,30) kreeg niet meer vertrouwen dan een
//     net-over-de-drempel stijging van 2,0.
// Samen produceerde dit (teruggerekend met effectiveISF=4,50, commitDoseFinal
// 2,86U) een projectie van -1,93 mmol (gelogd/afgekapt als 0,0) bij een bg die
// op dat moment juist AAN HET STIJGEN was (slope +1,91, recentDelta5m +0,28) —
// hypo_active sloeg aan en wapende de post-hypo-rem, die vervolgens de volgende
// cyclus (10:33) de dosis hard afkapte naar het vaste kleine plafond.
// FIX: bg-poort omlaag van 7,0 naar MEAL_COMPENSATION_BG_GATE (6,0, binnen het
// bereik dat de eigen kdoc van de poort noemt), plus een tweede, voortzettende
// ramp van SLOPE_FULL (2,0) tot MEAL_COMPENSATION_SLOPE_STRONG (4,0): de factor
// zakt daar verder door van FACTOR_FULL (0,55) naar MEAL_COMPENSATION_FACTOR_STRONG
// (0,35) — dezelfde "hoe sterker het bewijs, hoe meer ruimte"-opbouw als elders
// (persist-plateausterkte, downtrend-pauzedrempel, burstcap-reacquire). Boven
// SLOPE_STRONG blijft de factor op 0,35 — geen onbegrensde verruiming.
// BACKTEST (volle week, beide gebruikers): 4 (Ecko, incl. dit ontbijt) resp. 6
// (Rick) cycli waar hypo_active hierdoor van true naar false omslaat — in ALLE
// gevallen betrof het een al CONFIRMED maaltijd met recentSlope>=2,0 (dus
// onmiskenbaar nog stijgend bewijs). Laagste werkelijke bg binnen 90 min na
// zo'n moment: 6,3 mmol (Ecko), 4,9 mmol (Rick) — geen van beide gevallen kwam
// in de buurt van een echte hypo, en geen van Rick's eigen bekende incidenten
// (26/9 23:34-23:50 crash, 28/9 dip naar 3,9) viel onder deze verruiming: daar
// was bgNow/iobRatio/recentSlope op de kritieke momenten zelf niet gelijktijdig
// "CONFIRMED + duidelijk stijgend", dus deze fix raakt die situaties niet.
private const val MEAL_COMPENSATION_BG_GATE = 6.0
private const val MEAL_COMPENSATION_SLOPE_STRONG = 4.0
private const val MEAL_COMPENSATION_FACTOR_STRONG = 0.35

private fun hypoProtection(
    ctx: FCLvNextContext,
    plannedDoseU: Double,
    effectiveISF: Double,
    config: FCLvNextConfig,
    mealSignal: MealSignal? = null,
    // 6/12/2026 (de gebruiker): gewicht 0..1 van een positieve override, zie OverrideGateRelax. 0 = oud gedrag.
    overrideRelax: Double = 0.0,
): HypoProtection {

    fun trendBgAt(min: Int): Double {
        val tHr = min / 60.0

        // Voor hypo-protect wil je “worst-case” daling zien:
        // neem de MEEST dalende indicatie (macro vs fast-lane),
        // maar clamp om CGM spikes niet absurd te maken.
        val vFast = (ctx.recentDelta5m * 12.0).coerceIn(-6.0, 6.0)
        val vMacro = ctx.slope.coerceIn(-6.0, 6.0)

        // Worst-case downtrend - MAAR bij snelle maaltijdstijging (recentSlope>=8.0)
        // is de worst-case NIET de macro-daling: die is een artefact van de vorige
        // episode. Gebruik dan de stijging (vFast) voor een realistische projectie.
        val vEffRaw = if (ctx.recentSlope >= 8.0 && vFast > vMacro)
            maxOf(vMacro, vFast * 0.7)   // stijging, max 70% gewicht
        else
            minOf(vMacro, vFast * 0.9)   // origineel: worst-case daling

        // NIEUW (26/08/2026, v82) — vloer op 0 bij vrijwel lege IOB EN een
        // BG die op dit moment niet daalt. Aanleiding: maaltijd 26/8, 12:43 —
        // BG=6,4 en stijgend (recentSlope=1,05), IOB nagenoeg leeg
        // (iobRatio=0,03), en toch projecteerde het model 4,0 mmol/L puur op
        // basis van de worst-case-daling-aanname hierboven. Die aanname
        // (vEffRaw) is bedoeld om een ECHTE, waargenomen daling niet te
        // negeren — maar bij vrijwel lege IOB kán een toekomstige hypo
        // vrijwel alleen nog door de NU geplande dosis zelf ontstaan (die
        // wordt hieronder al apart verrekend via insulinImpact), niet door
        // reeds actieve insuline. Zelfde onderbouwing als de
        // mealCompensationFactor-uitzondering hierboven (23/07/2026): een
        // backtest over 18 vergelijkbare momenten in de historische data
        // (9-26/8) laat zien dat iobRatio<0,10 + recentDelta5m>=0 (BG op dit
        // moment niet dalend) nooit gevolgd werd door een echte hypo — in
        // alle gevallen waar dat wél gebeurde was recentDelta5m negatief
        // (een daadwerkelijk waargenomen daling), en die blijven met deze
        // vloer gewoon volledig beschermd (vEff blijft dan ongewijzigd
        // negatief). Raakt uitsluitend de vroege-episode/laag-IOB-situatie;
        // bij hogere IOB of een reeds dalende BG verandert er niets.
        //
        // VERBREED (03/10/2026, de gebruiker) — "recentDelta5m>=0.0" ving alleen
        // het geval waarin BG al niet meer daalt. AANLEIDING: ontbijt 3/10,
        // 08:43-09:38 — bg 5,8->5,3 mmol (dus NAAR target toe, niet weg ervan),
        // iobRatio vrijwel 0 (0,00-0,01), recentDelta5m een heel rustige -0,03
        // tot -0,10 mmol/5min. De vloer gold hier niet (recentDelta5m<0,0), dus
        // de volle worst-case-extrapolatie liep door tot 4,2 mmol over 90 min —
        // terwijl de bg in werkelijkheid gewoon afvlakte en vanaf 09:08 stabiel
        // op 5,3-5,4 mmol bleef staan (exact op target). De gebruiker wees er
        // terecht op dat dit geen enkel hypo-risico is: op target uitkomen met
        // vrijwel geen IOB is precies wat een goed algoritme moet doen, geen
        // signaal om voorzichtig te worden.
        // Backtest (volle week, beide gebruikers): verbreden van de drempel naar
        // recentDelta5m>=-0.15 (een rustige, bijna uitgewerkte daling, geen harde
        // val) verwijdert 144 (Ecko) resp. 128 (Rick) van zulke valse
        // hypo_active-momenten per week — en bij GEEN van die momenten stond er
        // een relevante gewenste dosis (desired_dose_pre_guards>0,05U) op het
        // spel: deze verbreding verandert dus in de praktijk nooit een
        // daadwerkelijke doseerbeslissing, alleen de (onterechte) diagnostische
        // hypo_active-vlag en wat daarvan afhangt (zoals het ten onrechte wapenen
        // van de post-hypo-rem bij een verder normale, veilige ochtend).
        // Een echte, waargenomen daling (recentDelta5m<-0,15) blijft volledig
        // onaangeroerd — en de kwadratische versnellingsterm (0,5*a*tHr²)
        // verderop in trendBgAt() blijft ook bij deze vloer intact, dus een
        // daadwerkelijk versnellende daling (bijv. door inspanning) wordt nog
        // steeds gesignaleerd.
        val vEff = if (ctx.iobRatio < 0.10 && ctx.recentDelta5m >= -0.15)
            maxOf(vEffRaw, 0.0)
        else
            vEffRaw


        val a = ctx.acceleration.coerceIn(-1.2, 1.2)

        return ctx.input.bgNow +
            vEff * tHr +
            0.5 * a * tHr * tHr
    }

    // Conservatieve “worst-case” insulin impact fracties
    // (veiligheids-gate: liever te streng dan te los).
    //
    // Bij actieve maaltijdstijging (CONFIRMED + recentSlope>=2.0 + bgNow>=7.0)
    // compenseert glucoseabsorptie ~45% van de insulinewerking in 90 min.
    // Zonder compensatie blokkeert de hypo-guard stage2 bij BG=9.2 stijgend.
    //
    // UITBREIDING (23/07/2026) — bgNow>=7.0 miste stelselmatig de EERSTE,
    // grootste commit van een maaltijd: die valt vrijwel altijd bij bgNow 6-6.5
    // (het moment waarop CONFIRMED net vaststaat), dus zonder compensatie werd
    // precies de belangrijkste dosis het zwaarst geclipt. Nagerekend tegen de
    // hele week (24 vergelijkbare CONFIRMED-momenten met bgNow<7.0): in de
    // gevallen met iobRatio<0.10 (vers, nog nauwelijks bestaande IOB) bleef de
    // BG daarna altijd doorstijgen of vlak (nooit een echte hypo) — de vier
    // keer dat er die week WEL een echte, betekenisvolle daling volgde
    // (tot 3.4-4.6 mmol/L) had iobRatio steeds >=0.15 (al opgebouwde IOB uit
    // een eerdere commit/episode maakt een aanvullende volle dosis wél
    // risicovol). Vandaar: iobRatio<0.10 als tweede, onafhankelijke poort naast
    // bgNow>=7.0 — laat de bestaande bgBlockThreshold-marge (4.70) verder
    // volledig intact, verandert alleen HOEVEEL absorptie-compensatie wordt
    // toegekend, niet de ondergrens zelf.
    // ── Geleidelijke compensatie bij matige stijgsnelheid (14/09/2026, de
    // gebruiker) ────────────────────────────────────────────────────────────
    // AANLEIDING: ontbijt 14/9. Om 06:49 en 07:04 stond recentSlope op 1,48
    // resp. 0,64 mmol/u -- allebei onder de vaste 2,0-drempel die hierboven
    // altijd al gold -- terwijl de maaltijd al CONFIRMED was. Zonder
    // compensatie behandelde de projectie hieronder de volledige geplande
    // vroege-dosis (die cyclus 5,08U) alsof er geen koolhydraten meer werden
    // opgenomen, en de hypo-projectie sloeg ver door (-5,3 mmol) -- de
    // daadwerkelijk gegeven dosis werd teruggeknepen naar 0,15U. Om 07:09
    // (recentSlope 3,36, wel boven de drempel) kwam er wel meteen meer door
    // (0,64U), maar toen was de stijging al verder op weg. De grote, echt
    // remmende doses kwamen daardoor pas om 07:34-07:44, met bg toen al op
    // 10,3-10,9 -- ruim voorbij het punt waarop ze de piek nog hadden kunnen
    // beperken.
    //
    // FIX: vervang de harde aan/uit-knip bij 2,0 door een geleidelijke
    // oplopende compensatie vanaf MEAL_COMPENSATION_SLOPE_MIN. Bij
    // recentSlope >= MEAL_COMPENSATION_SLOPE_FULL (2,0) blijft het resultaat
    // exact hetzelfde als voorheen (0,55) -- dit verandert niets aan reeds
    // bestaand, getest gedrag bij een duidelijke stijging. Onder die drempel
    // loopt de compensatie lineair op van MEAL_COMPENSATION_FACTOR_AT_MIN
    // (bij recentSlope == MEAL_COMPENSATION_SLOPE_MIN) naar 0,55 (bij
    // recentSlope == MEAL_COMPENSATION_SLOPE_FULL) -- dus bij bijvoorbeeld
    // 1,9 komt er meer vrij dan bij 1,2, zoals gevraagd.
    // MEAL_COMPENSATION_FACTOR_AT_MIN staat bewust niet dicht bij 1,0: ook
    // bij een nog bescheiden slope moet een al bevestigde maaltijd een
    // merkbare vrijlating krijgen ("voldoende extra om de BG eerder te
    // remmen", de gebruiker), geen symbolisch klein beetje. Onder
    // MEAL_COMPENSATION_SLOPE_MIN (dus ook het 07:04-moment hierboven, met
    // recentSlope 0,64) blijft de compensatie op 1,0 (ongewijzigd, geen
    // compensatie) -- daar is simpelweg nog te weinig stijgingsbewijs om
    // zelfs een gedeeltelijke vrijlating op te baseren.
    val mealCompensationFactor = if (
        mealSignal?.state == MealState.CONFIRMED &&
        ctx.recentSlope >= MEAL_COMPENSATION_SLOPE_MIN &&
        (ctx.input.bgNow >= MEAL_COMPENSATION_BG_GATE || ctx.iobRatio < 0.10)
    ) {
        val slopeFrac = ((ctx.recentSlope - MEAL_COMPENSATION_SLOPE_MIN) /
            (MEAL_COMPENSATION_SLOPE_FULL - MEAL_COMPENSATION_SLOPE_MIN)).coerceIn(0.0, 1.0)
        val baseFactor = MEAL_COMPENSATION_FACTOR_AT_MIN +
            slopeFrac * (MEAL_COMPENSATION_FACTOR_FULL - MEAL_COMPENSATION_FACTOR_AT_MIN)
        // Zie kdoc bij MEAL_COMPENSATION_BG_GATE/SLOPE_STRONG hierboven: voortzettende
        // ramp voorbij SLOPE_FULL i.p.v. daar te stoppen bij 0,55.
        if (ctx.recentSlope > MEAL_COMPENSATION_SLOPE_FULL) {
            val strongFrac = ((ctx.recentSlope - MEAL_COMPENSATION_SLOPE_FULL) /
                (MEAL_COMPENSATION_SLOPE_STRONG - MEAL_COMPENSATION_SLOPE_FULL)).coerceIn(0.0, 1.0)
            MEAL_COMPENSATION_FACTOR_FULL +
                strongFrac * (MEAL_COMPENSATION_FACTOR_STRONG - MEAL_COMPENSATION_FACTOR_FULL)
        } else {
            baseFactor
        }
    } else 1.0

    // 6/12/2026: bij een positieve override komen er koolhydraten. Dan telt maar een deel van de insulinewerking mee.
    val overrideCompensation = OverrideGateRelax.lerp(1.0, OverrideGateRelax.MEAL_COMPENSATION_FACTOR, overrideRelax)
    val effectiveCompensation = minOf(mealCompensationFactor, overrideCompensation)

    fun insulinActionFrac(min: Int): Double = when {
        min <= 30 -> config.hypoInsulinFrac30 * effectiveCompensation
        min <= 60 -> config.hypoInsulinFrac60 * effectiveCompensation
        else      -> config.hypoInsulinFrac90 * effectiveCompensation
    }

    val horizons = listOf(30, 60, 90)

    var projectedMinNoInsulin = Double.POSITIVE_INFINITY
    var projectedMinWithInsulin = Double.POSITIVE_INFINITY

    for (m in horizons) {
        val bgNoInsulin = trendBgAt(m)
        projectedMinNoInsulin = minOf(projectedMinNoInsulin, bgNoInsulin)

        val insulinImpact =
            if (plannedDoseU > 0.0) plannedDoseU * effectiveISF * insulinActionFrac(m) else 0.0

        val bgWithInsulin = bgNoInsulin - insulinImpact
        projectedMinWithInsulin = minOf(projectedMinWithInsulin, bgWithInsulin)
    }

    val projectedMin = minOf(projectedMinNoInsulin, projectedMinWithInsulin)

    // Safety threshold: iets hoger dan 4.4 om "net-niet" hypos te voorkomen.
    // 6/12/2026: bij een positieve override zakt de drempel glijdend, zie OverrideGateRelax.
    val blockThreshold = OverrideGateRelax.lerp(
        config.hypoBlockThreshold,
        minOf(config.hypoBlockThreshold, OverrideGateRelax.BLOCK_THRESHOLD_MMOL),
        overrideRelax
    )

    // ── Maximaal veilige dosis (17/07/2026) ────────────────────────
    // Vervangt straks bij de aanroep het alles-of-niets-gedrag: i.p.v. de
    // volledige plannedDoseU naar 0 te klappen zodra ÉÉN horizon de drempel
    // overschrijdt, berekenen we hier de grootste dosis die op ALLE
    // horizons (30/60/90 min) nog boven blockThreshold blijft.
    //
    // Incident 17/07 16:47 (snack): early-boost-doel 4,39U werd in zijn
    // geheel geveto'd omdat de volle dosis een horizon onder de drempel
    // zou trekken — ook al was een substantieel KLEINER deel van diezelfde
    // dosis wél veilig geweest. Alles-of-niets betekende dat er dat cyclus
    // 0,00U werd gegeven i.p.v. bijvoorbeeld ~1-2U, en de dosis die er 5 min
    // later wél kwam (1,04U) viel toen alweer vrijwel op de piek.
    //
    // Alleen zinvol als projectedMinNoInsulin zelf al veilig is: staat de BG
    // ZONDER insuline al onder de drempel, dan kan geen enkele dosis dat
    // repareren (méér insuline verlaagt de projectie juist verder) — dan
    // blijft maxSafeDoseU op 0.0, exact het bestaande, correcte gedrag.
    //
    // bgWithInsulin(m) = bgNoInsulin(m) - dose*effectiveISF*insulinActionFrac(m)
    // is lineair dalend in dose, dus per horizon is er een eenduidige
    // maximale dose waarbij bgWithInsulin(m) precies op blockThreshold zit.
    // De bindende (strengste) horizon bepaalt de uiteindelijke grens — vandaar
    // minOf() over de drie horizons. Afgerond naar beneden op 0,05U-stappen
    // zodat er nooit per ongeluk tot net over de veilige grens wordt
    // afgerond.
    fun computeMaxSafeDoseU(plannedU: Double): Double {
        if (plannedU <= 0.0) return 0.0
        if (projectedMinNoInsulin < blockThreshold) return 0.0
        val maxByHorizon = horizons.minOf { m ->
            val bgNoInsulinM = trendBgAt(m)
            val frac = insulinActionFrac(m)
            if (frac <= 0.0 || effectiveISF <= 0.0) {
                Double.POSITIVE_INFINITY
            } else {
                ((bgNoInsulinM - blockThreshold) / (effectiveISF * frac))
                    .coerceAtLeast(0.0)
            }
        }
        val capped = maxByHorizon.coerceIn(0.0, plannedU)
        val step = 0.05
        return (kotlin.math.floor(capped / step) * step).coerceIn(0.0, plannedU)
    }

    // ── Hypo-recovery harde vloer (04/08/2026) ─────────────────────
    // AANLEIDING: 4/8 17:29-17:40 — drie doses (0,09+0,38+0,38=0,85U)
    // gegeven terwijl bgNow nog maar 4,5/4,7/4,8 was, middenin een
    // urenlange, nog niet afgeronde ernstige low (dieptepunt 2,8 om 18:35,
    // het laagste punt van die dag). Geen van de vier bypasses hieronder
    // was van toepassing (mealSignal was NONE; bgNow lag onder alle
    // bypass-drempels — 5.5/7.0/7.5) — het was de kale
    // projectedMin>=blockThreshold-toets verderop die doorliet, puur op
    // basis van een korte, ondiepe rebound-stijging (macro-slope
    // 0,81-1,36 mmol/u) na een urenlange daling. Achteraf een tijdelijke
    // stuiter, geen echt herstel.
    //
    // Onvoorwaardelijk, VOOR alle bypasses: zolang bgNow onder
    // HYPO_CURRENT_BG_HARD_FLOOR zit, wordt niet gedoseerd, ongeacht welke
    // trend-projectie of bypass daarna nog zou volgen. Bewust een aparte,
    // iets hogere constante dan blockThreshold (4,70) — bij bgNow<4,70
    // alleen was 17:29 (4,5) gedekt geweest maar 17:33/17:40 (4,7/4,8) niet.
    //
    // Doorgerekend tegen alle 8 beschikbare dagen (27/7-4/8): in totaal 6
    // cycli met bgNow<5,0 & hypo_active=false & dose>0. Met een vloer van
    // 4,9 worden alle drie de 4/8-doses gedekt, plus 1 eerder, ogenschijnlijk
    // onschuldig geval (30/7 18:23, 0,38U bij bgNow 4,7, bleef die dag
    // stabiel op 4,7-4,9) — bewust geaccepteerd: het kost hooguit een kleine,
    // vermoedelijk toch niet noodzakelijke correctie, tegenover het risico
    // van opnieuw doseren midden in een nog niet afgeronde ernstige low. De
    // twee gevallen op exact bgNow=4,9 (30/7 18:28, 31/7 13:33 — beide bleven
    // stabiel) vallen er met een STRIKTE "<4,9" bewust buiten.
    // 6/12/2026 (de gebruiker): bij een positieve override zakt de vloer glijdend van 4,9 naar 3,8.
    // Het gewicht is 0 bij BG <= 3,8 of een dalende BG, dus daar blijft de vloer volledig.
    val hardFloor = OverrideGateRelax.lerp(HYPO_CURRENT_BG_HARD_FLOOR, OverrideGateRelax.HARD_FLOOR_MMOL, overrideRelax)
    if (ctx.input.bgNow < hardFloor) {
        return HypoProtection(
            active = true,
            projectedMin = projectedMin,
            projectedMinNoInsulin = projectedMinNoInsulin,
            projectedMinWithPlannedInsulin = projectedMinWithInsulin,
            reason = "HYPO PROTECT HARD FLOOR (bgNow=${"%.1f".format(ctx.input.bgNow)} < " +
                "${"%.1f".format(HYPO_CURRENT_BG_HARD_FLOOR)}, geen bypass toegestaan)",
            maxSafeDoseU = 0.0
        )
    }

    // fastLaneRising: bypas bij agressieve maaltijdstijging met lage IOB.
    // Fix2 (projectedMinWithInsulin >= 4.0) is de enige veiligheidscheck die
    // nodig is — die is gebaseerd op de werkelijke BG-projectie en werkt
    // correct ongeacht de aanleiding van de stijging (maaltijd of rebound).
    // fastLaneRising: bypas bij agressieve maaltijdstijging.
    // recentSlope-drempel verlaagd van 5.0 naar 3.0 voor de lage-IOB situatie
    // (iobRatio < 0.15): bij een verse episode met weinig IOB is een stijging
    // van 3+ mmol/uur voldoende bewijs. De hogere drempel van 5.0 blijft gelden
    // als er al meer IOB staat (0.15-0.25), want dan is de hypo-projectie
    // gevaarlijker bij een grote commit.
    val effectiveFastLaneSlope = if (ctx.iobRatio < 0.15) 3.0 else 5.0
    // projectedMinNoInsulin >= 4.8 was onhaalbaar bij hoge IOB (na frontload):
    // iob=3.39*ISF4.7 geeft altijd negatieve no-insulin projectie.
    // Vervangen door: projectedMinWithInsulin >= 2.0 (MET dosis minimaal veilig)
    // EN recentSlope >= 8.0 (alleen bij sterke stijging, niet bij ruis).
    val fastLaneRising =
        mealSignal != null &&
            mealSignal.state == MealState.CONFIRMED &&
            ctx.recentSlope >= effectiveFastLaneSlope &&
            ctx.recentDelta5m >= 0.30 &&
            ctx.iobRatio < 0.25 &&
            ctx.input.bgNow >= 5.5 &&
            projectedMinWithInsulin >= 2.0   // was projectedMinNoInsulin>=4.8

    if (fastLaneRising) {
        return HypoProtection(
            active = false,
            projectedMin = projectedMin,
            projectedMinNoInsulin = projectedMinNoInsulin,
            projectedMinWithPlannedInsulin = projectedMinWithInsulin,
            reason = "HYPO PROTECT BYPASSED (fast-lane meal rise, no recent hypo)",
            maxSafeDoseU = plannedDoseU.coerceAtLeast(0.0)
        )
    }
    // ── einde fast-lane bypass ────────────────────────────────────────────

    // ── MEAL-CONTEXT VRIJSTELLING ──────────────────────────────────────────
    // Blokkeer NIET als alle voorwaarden tegelijk gelden:
    //   1) meal is CONFIRMED (niet UNCERTAIN — extra zekerheid vereist)
    //   2) BG stijgt duidelijk op beide tijdschalen (macro + fast-lane)
    //   3) zelfs zónder de geplande dosis is er geen hypo-risico
    //   4) ook MET de geplande dosis blijft de projectie veilig
    // clearlyRisingMealContext: bypas bij bevestigde stijging.
    // Origineel eiste ctx.slope >= 0.6 (macro-slope). Na een sensorwissel herstelt
    // de macro-slope trager dan de 5-min delta, waardoor een echte stijging van 10+
    // mmol/uur werd geblokkeerd terwijl de macro-slope nog negatief was.
    // Fix: macro-slope >= 0.6 OR (recentSlope >= 3.0 AND recentDelta5m > 0.0).
    // De veiligheidseis projectedMinWithInsulin >= 4.0 blijft intact: die blokkeert
    // de bypass als de geplande dosis zelf een hypo projecteert.
    val risingOnEitherTimescale =
        ctx.slope >= 0.6 ||
            (ctx.recentSlope >= 3.0 && ctx.recentDelta5m > 0.0)
    // projectedMinWithInsulin drempel: normaal 4.0 maar bij zeer steile stijging
    // (recentSlope >= 8.0) is 2.0 voldoende veilig. Zo wordt niet geblokkeerd
    // als een grote IOB (na frontload) de no-insulin projectie negatief maakt
    // terwijl de BG snel stijgt en het hyporisico minimaal is.
    val safeProjectionThreshold = if (ctx.recentSlope >= 8.0) 2.0 else 4.0
    val clearlyRisingMealContext = mealSignal != null &&
        mealSignal.state == MealState.CONFIRMED &&
        risingOnEitherTimescale &&
        ctx.recentDelta5m >= 0.0 &&
        ctx.iobRatio < 0.50 &&
        projectedMinWithInsulin >= safeProjectionThreshold
    // projectedMinNoInsulin verwijderd: onhaalbaar bij hoge IOB na frontload

    if (clearlyRisingMealContext) {
        return HypoProtection(
            active = false,
            projectedMin = projectedMin,
            projectedMinNoInsulin = projectedMinNoInsulin,
            projectedMinWithPlannedInsulin = projectedMinWithInsulin,
            reason = "HYPO PROTECT BYPASSED (confirmed meal, rising, safe no-insulin projection)",
            maxSafeDoseU = plannedDoseU.coerceAtLeast(0.0)
        )
    }

    // strongRisingWithIob bypass: sterke stijging terwijl IOB al hoog is.
    // Na een frontload stijgt BG soms door ondanks hoge IOB.
    // projectedMinWithInsulin is dan negatief door hoge IOB maar dat
    // overschat het risico: de bestaande IOB werkt pas volledig na 60-90 min.
    // Sleutel: projNoInsulin >= 5.0 bewijst dat BG zonder extra dosis
    // niet hypo gaat. Die check is conservatief genoeg als veiligheidsgate.
    val strongRisingWithIob =
        mealSignal != null &&
            mealSignal.state == MealState.CONFIRMED &&
            ctx.recentSlope >= 12.0 &&
            ctx.recentDelta5m >= 0.50 &&
            ctx.iobRatio < 0.50 &&
            ctx.input.bgNow >= 7.0 &&
            projectedMinNoInsulin >= 5.0

    if (strongRisingWithIob) {
        return HypoProtection(
            active = false,
            projectedMin = projectedMin,
            projectedMinNoInsulin = projectedMinNoInsulin,
            projectedMinWithPlannedInsulin = projectedMinWithInsulin,
            reason = "HYPO PROTECT BYPASSED (strong rise with existing IOB, no-insulin safe)",
            maxSafeDoseU = plannedDoseU.coerceAtLeast(0.0)
        )
    }

    // lowIobHighBg bypass: BG ruim boven target, IOB laag, niet hard dalend.
    // Situatie: BG 7.5+ na maaltijdpiek met bijna uitgewerkte IOB (iobRatio < 0.12).
    // FCLvNext was hier geblokkeerd terwijl AAPS kleine correcties gaf.
    // Veiligheid: rawProjection = bg - iob*isf > 2.0 garandeert geen hypo.
    //
    // Uitbreiding: de 5m-slope kan negatief zijn door een overgangsoscillatie
    // (dalende maaltijdstaart + nieuwe stijging). Als de recentSlope (langere
    // termijn) >= 3.0 mmol/h aangeeft dat de BG structureel stijgt, laten we
    // de bypass ook toe bij negatieve 5m-slope.
    val rawNoInsulinProjection = ctx.input.bgNow - ctx.input.currentIOB * ctx.input.effectiveISF
    val slopeOk = ctx.slope >= -0.5 || ctx.recentSlope >= 3.0
    // iobRatio drempel verhoogd van 0.12 naar 0.18:
    // Bij 0.12 was de bypass net te krap (0.14 overschreed de drempel na AAPS-bolus).
    // 0.18 dekt ook de overgangszone waarbij externe bolussen de IOB kort verhogen.
    // Veiligheid blijft gewaarborgd via rawNoInsulinProjection > 2.0.
    val lowIobHighBg =
        ctx.input.bgNow >= 7.5 &&
            ctx.iobRatio < 0.18 &&
            slopeOk &&
            rawNoInsulinProjection > 2.0

    if (lowIobHighBg) {
        return HypoProtection(
            active = false,
            projectedMin = projectedMin,
            projectedMinNoInsulin = projectedMinNoInsulin,
            projectedMinWithPlannedInsulin = projectedMinWithInsulin,
            reason = "HYPO PROTECT BYPASSED (low IOB, high BG, no-insulin projection safe)",
            maxSafeDoseU = plannedDoseU.coerceAtLeast(0.0)
        )
    }
    // ── einde meal-context vrijstelling ───────────────────────────────────

    val (active, reason) = if (projectedMin < blockThreshold) {
        val mode =
            if (projectedMinWithInsulin < projectedMinNoInsulin && plannedDoseU > 0.0)
                "WITH_PLANNED_INSULIN"
            else
                "TREND_ONLY"

        true to
            "HYPO PROTECT ($mode planned=${"%.2f".format(plannedDoseU)}U " +
            "minProj=${"%.2f".format(projectedMin)})"
    } else {
        false to ""
    }

    return HypoProtection(
        active = active,
        projectedMin = projectedMin,
        projectedMinNoInsulin = projectedMinNoInsulin,
        projectedMinWithPlannedInsulin = projectedMinWithInsulin,
        reason = reason,
        maxSafeDoseU = if (active) computeMaxSafeDoseU(plannedDoseU) else plannedDoseU.coerceAtLeast(0.0)
    )
}


private data class RescueSignal(
    val state: RescueState,
    val armed: Boolean,
    val confirmed: Boolean,
    val confidence: Double,
    val reason: String,
    val pred60: Double
)

/**
 * Soft inference: "rescue carbs likely"
 * Fase 1: alleen logging/labeling (geen dosing impact).
 */
private fun updateRescueDetection(
    ctx: FCLvNextContext,
    now: DateTime,
    config: FCLvNextConfig,
    deliveredThisCycle: Double,
    pred60: Double
): RescueSignal {

    // --- Tunable thresholds (start conservatief) ---
    val armPred60 = 4.6          // arm bij voorspelde hypo-risk
    val armBgNow = 5.2           // of al laag-ish
    val armSlope = -0.9          // stevige daling
    val minIobToCare = 0.25      // alleen als er iob aanwezig is (anders kan het "gewoon" dalen door geen carbs)

    val confirmMinMinutes = 8
    val confirmMaxMinutes = 30

    // Rebound kenmerken: van dalend naar duidelijk herstel
    val reboundAccelMin = 0.18
    val reboundSlopeMin = 0.25

    // “Geen insulin verklaart rebound”: totaal sinds armedAt moet heel klein zijn
    val maxDeliveredSinceArmed = 0.10  // U (totaal) — start strikt

    // Cooldown na confirm (zodat je niet elke cycle confirmed blijft loggen)
    val confirmCooldownMin = 45

    // --- helper: total delivered since armedAt ---
    fun deliveredSince(t0: DateTime?): Double {
        if (t0 == null) return 0.0
        var sum = 0.0
        for ((t, u, _) in deliveryHistory) {
            if (t.isAfter(t0) || t.isEqual(t0)) sum += u
        }
        return sum
    }

    // --- Reset rule: na confirm cooldown terug naar IDLE ---
    if (rescue.state == RescueState.CONFIRMED) {
        val since = minutesSince(rescue.lastConfirmAt, now)
        if (since >= confirmCooldownMin) {
            rescue = RescueDetectionContext() // reset alles
        }
    }

    // --- ARM criteria (hypo risk) ---
    val armByPred = pred60 <= armPred60
    val armByDynamics =
        (ctx.input.bgNow <= armBgNow && ctx.slope <= armSlope && ctx.iobRatio >= minIobToCare && ctx.consistency >= config.minConsistency)

    val shouldArm = (armByPred || armByDynamics) && ctx.consistency >= config.minConsistency

    when (rescue.state) {
        RescueState.IDLE -> {
            if (shouldArm) {
                rescue.state = RescueState.ARMED
                rescue.armedAt = now
                rescue.armedBg = ctx.input.bgNow
                rescue.armedPred60 = pred60
                rescue.armedSlope = ctx.slope
                rescue.armedAccel = ctx.acceleration
                rescue.armedIobRatio = ctx.iobRatio
                rescue.lastReason = "ARM: pred60=${"%.2f".format(pred60)} bg=${"%.2f".format(ctx.input.bgNow)} slope=${"%.2f".format(ctx.slope)} iobR=${"%.2f".format(ctx.iobRatio)}"
                rescue.confidence = 0.35
            }
        }

        RescueState.ARMED -> {
            val t0 = rescue.armedAt
            val dt = minutesSince(t0, now)

            // Als risico verdwijnt heel snel (bv sensor ruis) -> terug naar IDLE
            val riskGone = pred60 > 5.2 && ctx.slope > -0.2 && dt >= 10
            if (riskGone) {
                rescue = RescueDetectionContext()
            } else {
                // Confirm window + rebound + no extra insulin
                val inWindow = dt in confirmMinMinutes..confirmMaxMinutes
                val rebound = (ctx.acceleration >= reboundAccelMin && ctx.slope >= reboundSlopeMin)

                val deliveredTotalSince = deliveredSince(t0) + deliveredThisCycle
                val noInsulin = deliveredTotalSince <= maxDeliveredSinceArmed

                if (inWindow && rebound && noInsulin) {
                    rescue.state = RescueState.CONFIRMED
                    rescue.lastConfirmAt = now

                    // confidence bouwen (simpel)
                    val predSeverity = ((4.6 - rescue.armedPred60) / 1.0).coerceIn(0.0, 1.0) // lager pred60 => meer
                    val reboundStrength = ((ctx.acceleration - reboundAccelMin) / 0.25).coerceIn(0.0, 1.0)
                    val insulinClean = (1.0 - (deliveredTotalSince / maxDeliveredSinceArmed)).coerceIn(0.0, 1.0)

                    rescue.confidence = (0.45 * predSeverity + 0.35 * reboundStrength + 0.20 * insulinClean).coerceIn(0.0, 1.0)

                    rescue.lastReason =
                        "CONFIRM: dt=${dt}m pred60@arm=${"%.2f".format(rescue.armedPred60)} " +
                            "→ rebound slope=${"%.2f".format(ctx.slope)} accel=${"%.2f".format(ctx.acceleration)} " +
                            "delivSince=${"%.2f".format(deliveredTotalSince)}U conf=${"%.2f".format(rescue.confidence)}"
                }
            }
        }

        RescueState.CONFIRMED -> {
            // niks: cooldown reset doet het werk
        }
    }

    return RescueSignal(
        state = rescue.state,
        armed = rescue.state == RescueState.ARMED,
        confirmed = rescue.state == RescueState.CONFIRMED,
        confidence = rescue.confidence,
        reason = rescue.lastReason,
        pred60 = pred60
    )
}


private fun predictBg60(ctx: FCLvNextContext): Double {
    val h = 1.0

    // Gebruik short-term info om “achterlopende” macro-slope te corrigeren.
    // recentDelta5m (mmol/5m) -> mmol/h:
    val vFast = (ctx.recentDelta5m * 12.0).coerceIn(-6.0, 12.0)
    val vMacro = ctx.slope.coerceIn(-6.0, 12.0)

    // Neem de “meest stijgende” indicatie (maar niet te extreem)
    val vEff = maxOf(vMacro, vFast * 0.8)

    val a = ctx.acceleration.coerceIn(-1.0, 1.5)

    val pred = ctx.input.bgNow + vEff * h + 0.5 * a * h * h

    // Als fast-lane stijgt, laat pred60 niet onder bgNow zakken
    return if (ctx.recentDelta5m > 0.02 || ctx.recentSlope > 0.2) maxOf(pred, ctx.input.bgNow) else pred
}


private data class MicroRampResult(
    val active: Boolean,
    val microU: Double,
    val tier: String,
    val reason: String
)

private fun isMacroRising(ctx: FCLvNextContext, peak: PeakEstimate, config: FCLvNextConfig): Boolean {
    return (
        peakEstimator.active &&
            peak.riseSinceStart >= 1.0 &&          // ≥ 1 mmol stijging
            ctx.deltaToTarget >= 1.5 &&             // duidelijk boven target
            ctx.consistency >= config.episodeMinConsistency
        )
}


private fun computeMicroRamp(ctx: FCLvNextContext, config: FCLvNextConfig, peak: PeakEstimate): MicroRampResult {
    val mul = config.microRampThresholdMul
    // algemene safety: meteen stoppen als fast lane draait
    val hardAbort =
        ctx.recentDelta5m <= MEAL_ABORT_DELTA5M ||
            ctx.recentSlope <= MEAL_ABORT_SLOPE_HR ||
            ctx.acceleration <= MEAL_ABORT_ACCEL

    if (hardAbort && !isMacroRising(ctx, peak, config)) {
        return MicroRampResult(false, 0.0, "NONE", "MICRO blocked (abort)")
    }

    val safe =
        ctx.consistency >= MICRO_MIN_CONS &&
            ctx.iobRatio <= config.microRampIobMax &&
            ctx.recentDelta5m > 0.0


    if (!safe) {
        return MicroRampResult(false, 0.0, "NONE", "MICRO none (safe=false)")
    }

    // Tier detectie
    val fast =
        ctx.recentDelta5m >= FAST_RISE_DELTA5M * mul ||
            (ctx.recentSlope >= FAST_RISE_SLOPE_HR * mul && ctx.acceleration >= FAST_RISE_ACCEL * mul)

    val meal =
        // alleen zinvol als we echt boven target zitten
        ctx.deltaToTarget >= 0.8 * mul && (
            // eerder triggeren op fast-lane rise
            ctx.recentDelta5m >= 0.06 * mul ||
                ctx.recentSlope >= 0.60 * mul ||
                ( ctx.recentSlope >= MEAL_RISE_SLOPE_HR * mul &&  ctx.acceleration >= MEAL_RISE_ACCEL * mul  ) ||
                ctx.recentDelta5m >= MEAL_RISE_DELTA5M * mul  )


    if (!fast && !meal) {
        return MicroRampResult(false, 0.0, "NONE", "MICRO none")
    }

    // Extra strakke abort alleen voor FAST-tier
    if (fast) {
        val fastAbort =
            ctx.recentDelta5m <= FAST_ABORT_DELTA5M ||
                ctx.recentSlope <= FAST_ABORT_SLOPE_HR ||
                ctx.acceleration <= FAST_ABORT_ACCEL

        if (fastAbort) {
            return MicroRampResult(false, 0.0, "FAST", "FAST-MICRO blocked (fast abort)")
        }
    }

    // Schalen: we schalen op recentDelta5m (stabielste snelle indicator)
    val minU: Double
    val maxU: Double
    val t0: Double
    val t1: Double
    val tierName: String

    if (fast) {
        minU = FAST_MICRO_MIN_U
        maxU = FAST_MICRO_MAX_U
        t0 = FAST_RISE_DELTA5M
        t1 = 0.55
        tierName = "FAST"
    } else {
        minU = MEAL_MICRO_MIN_U
        maxU = MEAL_MICRO_MAX_U
        t0 = MEAL_RISE_DELTA5M
        t1 = 0.35
        tierName = "MEAL"
    }


    val tt = smooth01((ctx.recentDelta5m - t0) / (t1 - t0))
    val micro = ((minU + (maxU - minU) * tt) * config.microDoseMul).coerceIn(minU * 0.5, maxU * 1.5)


    return MicroRampResult(
        active = true,
        microU = micro,
        tier = tierName,
        reason = "MICRO-$tierName: Δ5m=${"%.2f".format(ctx.recentDelta5m)} slope=${"%.2f".format(ctx.recentSlope)} accel=${"%.2f".format(ctx.acceleration)} iobR=${"%.2f".format(ctx.iobRatio)}"
    )
}

private data class TopGuard(
    val active: Boolean,
    val capFactor: Double,   // 0..1 (hoe hard knijpen)
    val reason: String
)

private fun computeTopGuard(
    ctx: FCLvNextContext,
    peak: PeakEstimate,
    mealSignal: MealSignal,
    config: FCLvNextConfig
): TopGuard {

    val reliable = ctx.consistency >= config.minConsistency

    // Fast-lane plateau / topvorming (leidend!)
    val fastPlateau =
        ctx.recentSlope <= 0.30 &&
            kotlin.math.abs(ctx.recentDelta5m) <= 0.04

    // "dicht bij top": predictedPeak ligt niet veel hoger dan huidige BG
    val nearPeak =
        peak.predictedPeak >= 9.5 &&
            (peak.predictedPeak - ctx.input.bgNow) <= 0.8

    // afremmen begint, maar macro trend kan nog "positief" lijken
    val braking =
        ctx.acceleration <= 0.10 || ctx.recentSlope <= 0.15

    // IOB al betekenisvol
    val hasIob = ctx.iobRatio >= config.topGuardMinIobRatio


    val episodeLike =
        mealSignal.state != MealState.NONE || peakEstimator.active || peak.state != PeakPredictionState.IDLE

    val shouldGuard = reliable && episodeLike && hasIob && fastPlateau && (nearPeak || braking) && ctx.deltaToTarget >= 0.8

    if (!shouldGuard) return TopGuard(false, 1.0, "TOPGUARD off")

    // CapFactor: hoe harder als we dichter bij top zijn / meer IOB hebben
    val iobSeverity = smooth01((ctx.iobRatio - 0.30) / 0.40)           // 0..1
    val peakCloseness = 1.0 - smooth01(((peak.predictedPeak - ctx.input.bgNow) - 0.2) / (0.8 - 0.2))
    val severity = (0.55 * iobSeverity + 0.45 * peakCloseness).coerceIn(0.0, 1.0)

    val cap = (1.0 - 0.70 * severity).coerceIn(config.topGuardCapMin, config.topGuardCapMax)

    return TopGuard(true, cap, "TOPGUARD: plateau+nearPeak (cap=${"%.2f".format(cap)})")
}

private data class LateBolusBlock(
    val block: Boolean,
    val stashInstead: Boolean,
    val reason: String
)

private fun computeLateBolusBlock(
    ctx: FCLvNextContext,
    peak: PeakEstimate,
    mealSignal: MealSignal,
    postPeak: PostPeakSummary,
    topPlateauConfirmed: Boolean,

    config: FCLvNextConfig
): LateBolusBlock {




    // Alleen in episode/meal context
    val episodeLike =
        mealSignal.state != MealState.NONE || peakEstimator.active || peak.state != PeakPredictionState.IDLE

    if (!episodeLike) return LateBolusBlock(false, false, "LATEBOLUS off (no episode)")

    // Rond de top: WATCHING/CONFIRMED (of postPeak suppress/lockout al actief)
    val peakContext =
        peak.state == PeakPredictionState.WATCHING ||
            peak.state == PeakPredictionState.CONFIRMED ||
            postPeak.suppress ||
            postPeak.lockout

    if (!peakContext) return LateBolusBlock(false, false, "LATEBOLUS off (not peak context)")

    // Fast-lane is leidend voor “top/afremmen”
    val fastPlateau =
        ctx.recentSlope <= 0.30 && kotlin.math.abs(ctx.recentDelta5m) <= 0.04

    val braking =
        ctx.acceleration <= 0.05 || ctx.recentSlope <= 0.15 || ctx.recentDelta5m <= 0.02

    // “Bijna bij predicted top”
    val nearTop =
        peak.predictedPeak >= 9.5 && (peak.predictedPeak - ctx.input.bgNow) <= 0.8

    // Genoeg IOB aanwezig dat extra bolus juist hypo-risico creëert
    val hasMeaningfulIob =
        ctx.iobRatio >= config.lateBolusBlockIobMin

    val shouldBlock =
        hasMeaningfulIob &&
            (fastPlateau || topPlateauConfirmed) &&
            (braking || nearTop)

    if (!shouldBlock) return LateBolusBlock(false, false, "LATEBOLUS off")

    return LateBolusBlock(
        block = true,
        stashInstead = true, // ✅ behoud insulin intent maar niet nu leveren
        reason =
            "LATE-BOLUS BLOCK: peak=${peak.state} nearTop=$nearTop " +
                "fastPlateau=$fastPlateau braking=$braking iobR=${"%.2f".format(ctx.iobRatio)} " +
                "rSlope=${"%.2f".format(ctx.recentSlope)} rΔ5m=${"%.2f".format(ctx.recentDelta5m)} " +
                "accel=${"%.2f".format(ctx.acceleration)}"
    )
}

private fun deliveredInLastMinutes(now: DateTime, minutes: Int): Double {
    val cutoff = now.minusMinutes(minutes)
    var sum = 0.0
    for ((t, u, _) in deliveryHistory) {
        if (t.isAfter(cutoff) || t.isEqual(cutoff)) sum += u
    }
    return sum
}


/** Raw BG rise (mmol/L between the last two readings) from which the fallback turn veto no longer cuts the dose. */
private const val FALLBACK_VETO_FULL_RISE = 0.15

private fun smooth01(x: Double): Double {
    val t = x.coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)   // smoothstep
}


private fun lerp(a: Double, b: Double, t: Double): Double =
    a + (b - a) * t.coerceIn(0.0, 1.0)

/**
 * Vloeiende overgang (0..1) van [from] naar [to], in plaats van een harde grens.
 * Werkt ook omgekeerd: bij from > to wordt het gewicht groter als x kleiner wordt.
 * 12/10/2026 -- nieuwe regels gebruiken dit i.p.v. aan/uit-schakelaars (zie FRONTLOAD_* en REBOUND_*).
 */
private fun smoothRamp(x: Double, from: Double, to: Double): Double {
    if (from == to) return if (x >= to) 1.0 else 0.0
    return smooth01((x - from) / (to - from))
}

// v120 -- piecewise-lineaire interpolatie-helper (17/09/2026, de gebruiker) --
// Gebruikt om voorheen harde trapfuncties (commitFractionZoneFactor,
// peakIobBoost) om te zetten in vloeiende overgangen tussen dezelfde
// ankerpunten, zonder de bestaande waarden op de grenzen zelf te wijzigen.
// xs moet oplopend gesorteerd zijn. Buiten het bereik van xs wordt de
// dichtstbijzijnde eindwaarde aangehouden (geen extrapolatie).
private fun interpLinear(x: Double, xs: DoubleArray, ys: DoubleArray): Double {
    if (x <= xs.first()) return ys.first()
    if (x >= xs.last()) return ys.last()
    for (i in 0 until xs.size - 1) {
        if (x <= xs[i + 1]) {
            val t = (x - xs[i]) / (xs[i + 1] - xs[i])
            return ys[i] + (ys[i + 1] - ys[i]) * t
        }
    }
    return ys.last()
}

// ── AIGF component B: wakker-aandeel van een terugkijkvenster (28/07/2026,
// de gebruiker) ──────────────────────────────────────────────────────────────────
// Hoeveel van [nowMs - windowMs, nowMs] viel binnen wakkere uren, gegeven
// het door FclWakeDetector.kt vastgestelde "dag begon om"-moment van
// VANDAAG (null = nog niet vastgesteld, bijv. vóór de eerste ~150
// stappen/10 min). Bewust conservatief: onbekend/nog niet wakker → 0.0,
// niet 1.0 — dat is precies het gedrag dat het ontbijt neutraal houdt
// zolang er nog geen stappen zijn gezien.
private fun computeWakeOverlapFrac(daystartTodayMs: Long?, nowMs: Long, windowMs: Long): Double {
    if (daystartTodayMs == null) return 0.0
    val windowStartMs = nowMs - windowMs
    if (daystartTodayMs <= windowStartMs) return 1.0   // hele venster al na het wakker worden
    if (daystartTodayMs >= nowMs) return 0.0            // dag "begint" nog niet eens (randgeval)
    return ((nowMs - daystartTodayMs).toDouble() / windowMs.toDouble()).coerceIn(0.0, 1.0)
}

private data class MealAggression(
    val a: Double,          // 0..1
    val reason: String
)

private fun computeMealAggression(
    ctx: FCLvNextContext,
    peak: PeakEstimate,
    mealSignal: MealSignal,
    config: FCLvNextConfig,
    earlyPeakBiasMmol: Double = 0.0,
    minutesSinceMealStart: Int = 999,
    now: DateTime
): MealAggression {

    // Fast-lane (dominant voor timing)
    val d5 = ctx.recentDelta5m
    val v5 = (d5 * 12.0)                      // mmol/L/h equivalent
    val vFastScore = smooth01((v5 - 0.8) / (4.0 - 0.8))           // 0..1

    // Accel (dominant voor “meal momentum”)
    val accelScore = smooth01((ctx.acceleration - 0.06) / (0.30 - 0.06))

    // Delta boven target (druk)
    val deltaScore = smooth01((ctx.deltaToTarget - 0.6) / (3.5 - 0.6))

    // Betrouwbaarheid
    val consScore = smooth01((ctx.consistency - config.minConsistency) / (0.85 - config.minConsistency))

    // MealSignal geeft extra vertrouwen
    val mealBonus = when (mealSignal.state) {
        MealState.CONFIRMED -> 0.18
        MealState.UNCERTAIN -> 0.10
        MealState.NONE -> 0.0
    }

    // ── Vroege piek-bias-correctie (zelflerend) ──────────────────────────
    // Data-analyse (16-06-2026, 31 episodes) toonde een structurele
    // onderschatting van predictedPeak in de eerste 20 minuten van een
    // maaltijd-episode: gemiddeld -0.80 mmol (std 0.89), bij 17/31 episodes
    // groter dan -0.5 mmol. Die onderschatting correleerde met een lage
    // firstBigCommitFrac (0.31) en een hogere uiteindelijke piek (9.18 mmol)
    // — het algoritme doseerde te terughoudend omdat het de stijging vroeg
    // nog niet "zag aankomen".
    // earlyPeakBiasMmol is een door FrontloadLearner geleerde correctie
    // (zie REF_PEAK_BIAS in DFMapping) die alleen wordt toegepast in het
    // vroege venster (0-20 min na meal-start) — buiten dat venster is de
    // voorspelling al accuraat genoeg (predFout20_40 gemiddeld -0.34) en
    // is een correctie niet onderbouwd.
    val biasEffectief = if (minutesSinceMealStart in 0..20) earlyPeakBiasMmol else 0.0
    val effectivePredictedPeak = peak.predictedPeak + biasEffectief

    // Peak pressure (optioneel, mild) — gebruikt de gecorrigeerde piek
    val peakPressure = smooth01((effectivePredictedPeak - 11.0) / (17.0 - 11.0)) * 0.10

    var a =
        0.30 * vFastScore +
            0.32 * accelScore +
            0.22 * deltaScore +
            0.16 * consScore +
            mealBonus +
            peakPressure

    // Hard clamps
    a = a.coerceIn(0.0, 1.0)

    // ── Aggressie-geheugen voor graasmaaltijden -- zie kdoc bij
    // MEAL_AGGRESSION_GRACE_MINUTES hierboven. Grijpt bewust NIET in tijdens
    // een vlakke/dippende cyclus (mealSignal.state == NONE) -- alleen bij een
    // hernieuwde stijging die kort na een eerdere stevige stijging optreedt.
    var aFloored = a
    val lastHighAt = lastHighMealAggressionAt
    if (mealSignal.state != MealState.NONE && lastHighAt != null) {
        val minutesSinceHigh = minutesSince(lastHighAt, now).toDouble()
        if (minutesSinceHigh in 0.0..MEAL_AGGRESSION_GRACE_MINUTES) {
            val decayFrac = 1.0 - (minutesSinceHigh / MEAL_AGGRESSION_GRACE_MINUTES)
            val floorValue = lastHighMealAggressionA * decayFrac
            aFloored = maxOf(a, floorValue)
        }
    }
    aFloored = aFloored.coerceIn(0.0, 1.0)

    if (aFloored >= MEAL_AGGRESSION_FLOOR_MIN_A) {
        lastHighMealAggressionA = aFloored
        lastHighMealAggressionAt = now
    }

    val floorTag = if (aFloored > a) " floor=${"%.2f".format(aFloored)}(instant=${"%.2f".format(a)})" else ""

    return MealAggression(
        a = aFloored,
        reason = "AGGR a=${"%.2f".format(aFloored)} (v5=${"%.2f".format(v5)} accel=${"%.2f".format(ctx.acceleration)} delta=${"%.2f".format(ctx.deltaToTarget)} cons=${"%.2f".format(ctx.consistency)} peakBias=${"%.2f".format(biasEffectief)})$floorTag"
    )
}

private data class EarlyDoseDecision(
    val active: Boolean,
    val stageToFire: Int,
    val confidence: Double,
    val targetU: Double,
    val reason: String,
    val remainingDebtU: Double = 0.0,
    val boostActive: Boolean = false,
    val effectiveBoostFactor: Double = 1.0,
    val boostCommitNr: Int = 0,
    // EarlyBoostCap (2/11/2026): the target before the cap, the cap itself and the cover weight. NaN / 0 when not used.
    val uncappedTargetU: Double = 0.0,
    val capU: Double = Double.NaN,
    val coverWeight: Double = 0.0,
    // 15/11/2026, log only: the extra insulin in the target that comes from the T1 bonus (see EarlyExperimentLog).
    val t1BonusU: Double = 0.0
)

private fun computeEarlyDoseDecision(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    peak: PeakEstimate,
    trend: TrendDecision,
    bgZone : BgZone,
    now: DateTime,
    config: FCLvNextConfig,
    sustainedHighSlopeMinutes: Double = 0.0,
    // Acceleratie-afname t.o.v. ~18 min geleden — zie kdoc bij
    // FCLvNext.updateAccelHistoryAndGetDecline(). Positief = decelererend.
    accelDeclineSinceUncertain: Double = 0.0,
    // Voor hypo-debt compensatie: projectie zónder insuline uit de meest recente
    // hypo-bescherming check. Geeft zekerheid dat compensatie veilig is.
    hypoProjectedMinNoInsulin: Double = Double.POSITIVE_INFINITY,
    // Opgebouwde hypo-schuld in huidige episode (achtergehouden insuline door hypo-rem).
    // Wordt als parameter meegegeven omdat deze functie buiten de klasse staat.
    episodeHypoDebtU: Double = 0.0,
    // ── Sustain-based T1-versterking (13/07/2026) — EXPERT MODE, default UIT ──
    // Optionele, uitzetbare mechaniek: geeft een bescheiden bonus op de vroege
    // dosis, maar UITSLUITEND als de stijging al meerdere cycli aanhoudt
    // (zie EarlyExperimentWeights.extraDoseBonus) — nooit op stage 1 en nooit op een
    // enkele snelle cyclus. Zie kdoc bij de toepassing verderop in deze functie.
    sustainT1Strength: Double = 0.0
): EarlyDoseDecision {

    // NB: boostCommitNr geeft hier bewust earlyDose.boostCommitCount door (de
    // lopende, persistente teller), niet 0 — anders toont de CSV-log
    // (early_boost_count) een misleidende "reset naar 0" op elke cyclus die
    // hier vroegtijdig terugkeert, terwijl de teller zelf niet is gereset.
    // Zie analyse 10/09/2026 (gebruiker): dit maakte het lastig om in de log
    // te onderscheiden tussen "EarlyBoost echt gereset" en "deze cyclus
    // vuurt toevallig niet, teller blijft gewoon staan".
    if (ctx.consistency < config.episodeMinConsistency) {
        return EarlyDoseDecision(false, 0, 0.0, 0.0, "EARLY: low consistency", remainingDebtU = episodeHypoDebtU, boostCommitNr = earlyDose.boostCommitCount)
    }

    // Fastlane veto: CGM laat al dip zien → geen early push
    if (ctx.recentDelta5m <= -0.06 || ctx.recentSlope <= -0.20) {
        return EarlyDoseDecision(false, 0, 0.0, 0.0, "EARLY blocked: fastlane dip", remainingDebtU = episodeHypoDebtU, boostCommitNr = earlyDose.boostCommitCount)
    }

    if ((bgZone == BgZone.LOW || bgZone == BgZone.IN_RANGE) && ctx.iobRatio >= 0.55) {
        return EarlyDoseDecision(false, 0, 0.0, 0.0, "EARLY blocked: low BG zone", remainingDebtU = episodeHypoDebtU, boostCommitNr = earlyDose.boostCommitCount)
    }


    if (peak.state == PeakPredictionState.CONFIRMED) {
        return EarlyDoseDecision(false, 0, 0.0, 0.0, "EARLY: peak confirmed", remainingDebtU = episodeHypoDebtU, boostCommitNr = earlyDose.boostCommitCount)
    }

    val slopeScore = smooth01((ctx.slope - 0.20) / (1.20 - 0.20))
    val accelScore = smooth01((ctx.acceleration - (-0.02)) / (0.15 - (-0.02)))
    val deltaScore = smooth01((ctx.deltaToTarget - 0.0) / 1.6)
    val consistScore = smooth01((ctx.consistency - 0.45) / 0.35)
    val iobRoom = 1.0 - smooth01((ctx.iobRatio - 0.20) / 0.50)

    // ── Sustained Rise Score ──────────────────────────────────────────────
    // Vult accelScore aan voor TYPE B stijgingen: slope is lang hoog maar
    // versnelt nauwelijks (bijv. brood, rijst). Na config.sustainedRiseMinTarget
    // minuten aanhoudend boven drempel bereikt sustainScore zijn maximum.
    // Gewicht 0.12: bescheiden maar genoeg om de conf-drempel te halen bij
    // gestage stijging zonder versnelling.
    val sustainScore = smooth01(
        sustainedHighSlopeMinutes / config.sustainedRiseMinTarget.toDouble()
    )

    // ── Persistentie-check (decelereert de stijging, of houdt ze aan?) ─────
    // Onderscheidt "stijging topt vanzelf uit" (accelDeclineSinceUncertain duidelijk
    // positief, zoals het ontbijt van 20/06: piek 7,2 — terecht klein
    // gebleven) van "stijging houdt aan" (accelDeclineSinceUncertain ~0, zoals de
    // maaltijd van 21/06 10:15: piek 13,2 — had eerder mogen escaleren).
    // declineTolerance is bewust klein: bij het ontbijt was de afname al na
    // ~10-15 min duidelijk meetbaar; ruis in een enkele cyclus mag de score
    // niet meteen op 0 zetten.
    val declineTolerance = 0.015
    val persistScore = smooth01((declineTolerance - accelDeclineSinceUncertain) / declineTolerance)

    // Gefaseerd: CONFIRMED telt zoals voorheen voluit mee. UNCERTAIN telt nu
    // ÓÓK mee, maar alleen als de persistentie-check de stijging als
    // "aanhoudend" beoordeelt, én met een verlaagd gewicht (0.65) — extra
    // voorzichtigheid omdat de maaltijdherkenning zelf nog niet CONFIRMED is.
    // NONE telt nooit mee. Zie analyse 21/06/2026 in het overdrachtsdocument:
    // dit signaal stond eerder ~25 minuten lang op 0 tijdens precies het
    // venster waarin de maaltijd van 21/06 had moeten escaleren.
    val UNCERTAIN_SUSTAIN_WEIGHT = 0.65
    val effectiveSustainScore = when (mealSignal.state) {
        MealState.CONFIRMED -> sustainScore
        MealState.UNCERTAIN -> sustainScore * persistScore * UNCERTAIN_SUSTAIN_WEIGHT
        MealState.NONE      -> 0.0
    }

    val watchingBonus =
        if (peak.state == PeakPredictionState.WATCHING) 0.10 else 0.0

    val mealBonus = when (mealSignal.state) {
        MealState.CONFIRMED -> 0.18
        MealState.UNCERTAIN -> 0.10
        MealState.NONE -> 0.0
    }

    val fastRiseBonus = when {
        ctx.recentSlope >= 10.0 -> 0.30  // Zeer snelle stijging
        ctx.recentSlope >= 5.0 -> 0.15   // Snelle stijging
        else -> 0.0
    }

    // Gewichten: accel iets omlaag (0.30→0.22), sustain krijgt 0.08,
    // iobRoom iets omlaag (0.10→0.08) zodat totaal gelijk blijft.
    // Type A (snelle stijging): accelScore hoog → conf hoog → vroeg vuren
    // Type B (gestage stijging): sustainScore hoog → conf hoog → ook vroeg vuren
    var conf =
        0.32 * slopeScore +
            0.22 * accelScore +
            0.08 * effectiveSustainScore +
            0.18 * deltaScore +
            0.12 * consistScore +
            0.08 * iobRoom +
            watchingBonus +
            mealBonus +
            fastRiseBonus

    val peakEscalation =
        if (peak.predictedPeak >= 12.5 &&
            ctx.iobRatio <= 0.45 &&
            ctx.consistency >= config.minConsistency
        ) config.earlyPeakEscalationBonus else 0.0

    conf += peakEscalation

    conf = conf.coerceIn(0.0, 1.0)

    val baseStage1Min = 0.28
// Stage2 eerder als de voorspelde piek groot is
    // Avondmaaltijdanalyse 25/05: stage2 vuurde te laat (pred_peak 9-10, BG al 10.2).
    // Verlaging naar 0.45 bij pred_peak >= 9.5 zodat stage2 ~10 min eerder kan vuren.
    val stage2MinByPeak = when {
        peak.predictedPeak >= 16.0 -> 0.45
        peak.predictedPeak >= 12.5 -> 0.47
        peak.predictedPeak >=  9.5 -> 0.50  // nieuw: ook bij piek >= 9.5
        else                       -> 0.55
    }

    // ── Stage2 eerder bij bevestigde directe stijging (kip-ei-fix) ────────────
    // Probleem (30/06/2026): predictedPeak is een ballistische extrapolatie
    // van de HUIDIGE snelheid (bgNow + v×hEff). Aan het begin van een stijging is
    // v per definitie nog laag, ook al gaat de stijging straks doorzetten — de
    // extrapolatie kan de toekomstige versnelling niet kennen. Hierdoor blijft
    // predictedPeak kunstmatig laag (<9.5) net op het moment dat je vroeg wilt
    // toeslaan, en stage2Min blijft op 0.55 hangen tot de piekvoorspelling
    // zichzelf "inhaalt" — maar dan is de vroege fase van de stijging al voorbij.
    //
    // Voorbeeld 30/06 ontbijt: bij BG=4.5 (05:00 UTC) was predictedPeak nog maar
    // 5.3 mmol (stage2Min=0.55, conf=0.48 → gesloten). Vijf minuten later bij
    // BG=6.5 sprong predictedPeak naar 11.2 (stage2Min=0.50) — maar toen was de
    // vroege fase (BG 4.0-6.5) al voorbij. Resultaat: kleine vroege commits
    // (0.53+0.08+0.21+0.30=1.12U), gevolgd door 3 grote late commits (7.54U)
    // tussen BG 6.5-7.3 — laat in de stijging, na de helft van de excursie.
    //
    // Oplossing: stage2Min verlagen op basis van het DIRECTE versnellingssignaal
    // (recentSlope + acceleration), onafhankelijk van de nog-onzekere
    // piekvoorspelling. Dit vertrouwt op "de stijging versnelt aantoonbaar"
    // in plaats van te wachten tot de extrapolatie dat zelf concludeert.
    //
    // Voorwaarden (bewust strenger dan de stage1-trigger, want dit opent de
    // GROTE stage2-commit, niet de kleine stage1):
    //   recentSlope >= 2.5 mmol/h  → duidelijke, actuele stijging
    //   acceleration >= 0.20       → stijging neemt nog toe, geen afvlakking
    //   consistency >= minConsistency → geen ruisartefact, sensordata betrouwbaar
    // Drempel verlaagd 0.20→0.15 (12/07/2026): bij een reële, snelle
    // stijging (recentSlope 3,5-5,4 mmol/u, ruim boven de 2.5-eis hierboven)
    // bungelde accel structureel net onder 0.20 (0,15-0,19) — de "kip-ei"-fix
    // ontgrendelde daardoor niet, en stage2Min bleef vasthangen op de hogere,
    // piek-gebaseerde route totdat predictedPeak zichzelf had ingehaald.
    // Praktijkvoorbeeld 11/07/2026 avond: 20 minuten kleine commits (0,13-
    // 0,36U) bij een BG die intussen al van 4,8 naar 6,5 was doorgestegen.
    val stage2MinByAccel = if (
        ctx.recentSlope >= 2.5 &&
        ctx.acceleration >= 0.15 &&
        ctx.consistency >= config.minConsistency
    ) 0.45 else 1.0  // 1.0 = "doet niet mee" in de minOf() hieronder

    // Laagste van de twee routes wint: predictedPeak-route (zoals voorheen)
    // OF de nieuwe directe-acceleratie-route, welke ook het eerst opengaat.
    val stage2Min = minOf(stage2MinByPeak, stage2MinByAccel)

// jouw bestaande fast-carb versneller (blijft bestaan)
    val fastCarbStage1Mul =
        if (ctx.acceleration >= 0.35 && ctx.iobRatio <= 0.25) 0.75 else 1.0

// profiel beïnvloedt alleen timing (threshold)
    val slopeBasedStage1Min = when {
        ctx.recentSlope >= 8.0 -> 0.15  // Snellere stage1 bij zeer snelle stijging
        ctx.recentSlope >= 5.0 -> 0.22  // Versnelde stage1 bij snelle stijging
        else -> baseStage1Min
    }

    var dynamicStage1Min = (slopeBasedStage1Min * fastCarbStage1Mul * config.earlyStage1ThresholdMul)
        .coerceIn(0.12, 0.45)


    // 🔹 EXTREME-zone: stage-1 iets eerder toestaan
    if (
        bgZone == BgZone.EXTREME &&
        ctx.slope >= 0.8 &&
        ctx.acceleration >= 0.25 &&
        ctx.consistency >= config.episodeMinConsistency &&
        ctx.deltaToTarget >= 2.5
    ) {
        dynamicStage1Min = (dynamicStage1Min / config.mealConfidenceSpeedMul).coerceIn(0.10, 0.50)
    }


    val minutesSinceLastFire =
        minutesSince(earlyDose.lastFireAt, now)

    val allowLarge = (trend.state == TrendState.RISING_CONFIRMED)

// stageToFire:
    // Stage 3: tweede grote boosted commit, 5 min na stage 2.
    // Alleen als BG nog stijgt (slope >= 0.50) en IOB nog niet te hoog.
    // iobRatio drempel: 0.55 normaal, maar 0.65 bij pred_peak >= 11.5
    // want de piek-voorspelling geeft extra zekerheid dat de dosis nodig is.
    // stage3IobMax: verhoogd van 0.55 naar 0.65 (normaal) en 0.73 (hoge piek).
    // Reden: na stage2 schoot iobRatio naar 0.62-0.67, waardoor stage3 36 min
    // werd uitgesteld. Stage3 is de derde pre-bolus commit — die hoort in de
    // stijgingsfase, niet op de piek. Veilig: de absoluteUcap (maxSMB*1.5)
    // en de iobPenalty in de dosis-berekening remmen bij hoge IOB vanzelf af.
    val stage3IobMax = if (peak.predictedPeak >= 11.5) 0.73 else 0.65

    // ── Second Boost Window: versoepel stage3 na een grote stage2 ────────────
    // Probleem: na een grote stage2 commit (bijv. 3.5U) schiet iobRatio direct
    // omhoog naar 0.55-0.70. Stage3 vereist iobRatio < 0.55 en is daarmee
    // structureel geblokkeerd. Het systeem valt terug op 4-5 kleine watching
    // commits die samen evenveel insuline geven maar later gespreid:
    // hogere IOB op de piek, meer staartrisico.
    //
    // Second Boost Window: als alle volgende voorwaarden gelden mag
    // stage3 vuren ondanks verhoogde iobRatio:
    //   1. Stage2 is < 20 min geleden gevuurd (we zitten in frontload-fase)
    //   2. BG stijgt nog actief (slope >= 0.50 EN recentSlope >= 3.0)
    //   3. PredictedPeak >= 9.5 (algoritme verwacht substantiële stijging)
    //   4. iobRatio < 0.75 (ruimere drempel, maar niet onbeperkt)
    //   5. rawNoInsulinProjection > 3.5 mmol (strengere veiligheidsmarge
    //      dan normaal omdat IOB al hoog is)
    //
    // De dosis wordt beperkt door de verhoogde iobPenalty die al actief is
    // (iobRatio 0.56 → penalty ~0.35, factor geschaald naar ~0.65× normaal).
    // Plus: de cap10m burst-rem voorkomt dat te snel na de stage2 een nieuwe
    // grote dosis wordt gegeven — minimaal 10 min tussenruimte.
    val rawNoInsulinProjectionStage3 = ctx.input.bgNow - ctx.input.currentIOB * ctx.input.effectiveISF
    val minutesSinceStage2 = lastEarlyBoostAt?.let {
        org.joda.time.Minutes.minutesBetween(it, now).minutes
    } ?: Int.MAX_VALUE
    val inSecondBoostWindow =
        earlyDose.stage == 2 &&
            minutesSinceStage2 in 5..20 &&
            ctx.slope >= 0.50 &&
            ctx.recentSlope >= 3.0 &&
            peak.predictedPeak >= 9.5 &&
            ctx.iobRatio < 0.75 &&
            rawNoInsulinProjectionStage3 > 3.5

    val effectiveStage3IobMax = if (inSecondBoostWindow) 0.75 else stage3IobMax
    val allowStage3 = allowLarge &&
        ctx.slope >= 0.50 &&
        ctx.iobRatio < effectiveStage3IobMax &&
        ctx.recentSlope >= 3.0
    // ── Commits budget: debt + hoge BG rise ──────────────────────────────────
    // Berekend voor highBgContinuation (die er direct onder staat) en later
    // ook voor boostActive. Afhankelijkheden: alleen ctx, peak, episodeHypoDebtU
    // — allemaal al bekend op dit punt.
    val extraCommitsFromDebt = if (episodeHypoDebtU > 0.01)
        (episodeHypoDebtU / 0.30).toInt().coerceIn(0, 2)
    else 0

    val extraCommitsFromBgRise = if (
        ctx.input.bgNow >= 10.5 &&
        ctx.slope >= 2.0 &&
        ctx.recentSlope >= 3.0 &&
        ctx.input.bgNow > peak.predictedPeak - 1.5
    ) {
        // 10.5 mmol en stijgend: +1 commit
        // 12.5 mmol en stijgend: +2 commits
        // 14.5 mmol en stijgend: +3 commits (max)
        // Achtergrond 28/06/2026: drempel was 12.0 en recentSlope 4.0.
        // Bij de episoden van 27 juni (piek 11.5) en 28 juni ochtend (piek 13.9)
        // was BG al 10-11 mmol met slope 6-8 mmol/h maar kreeg de EarlyBoost
        // geen extra commits omdat de drempel te hoog lag. De IOB-gate (iobRatio
        // > 0.50) stopte de EarlyBoost sowieso al, maar extraMaxCommits geeft
        // alleen ruimte; de eigenlijke IOB-gate in boostActive blijft gelden.
        ((ctx.input.bgNow - 10.5) / 2.0).toInt().coerceIn(0, 3)
    } else 0

    val effectiveMaxCommits = config.earlyBoostMaxCommits + extraCommitsFromDebt + extraCommitsFromBgRise

    // ── High-BG continuation: hervatting van earlyBoost na stage3 ───────────
    // Na stage3 is de earlyBoost normaal klaar (geen stage4+ gedefinieerd).
    // Maar bij extreme maaltijden (BG >= 10.5 mmol en stijgend) is de
    // gebruikelijke 3 commits onvoldoende.
    //
    // Drempel verlaagd van 12.0 naar 10.5 (10/09/2026, analyse gebruiker):
    // extraCommitsFromBgRise hierboven geeft al vanaf bgNow >= 10.5 extra
    // commit-budget vrij, maar highBgContinuation kon dat budget pas
    // gebruiken vanaf 12.0 — een gat van 10.5-12.0 mmol waarin het budget
    // wel bestond maar niets het kon afvuren. Praktijkvoorbeeld: maaltijd
    // 10/09 12:04, bg bleef 10.0-10.2 (net onder 12.0) terwijl slope nog
    // ~6.7 was — earlyBoost stopte na stage3 en het (veel voorzichtigere)
    // commit-pad moest de rest van een nog stevig stijgende bg alleen
    // opvangen. Nu consistent met de 10.5-drempel van extraCommitsFromBgRise.
    //
    // Hervatting toegestaan als:
    //   1. stage3 al gevuurd (earlyDose.stage >= 3)
    //   2. BG >= 10.5 mmol — expliciet hoge glycemie, niet een normale piek
    //   3. slope >= 2.0 — stijging is nog actief en substantieel
    //   4. iobRatio < 0.80 — enige ruimte voor meer insuline
    //      (veilig: bij BG=10.5-12 heeft een extra commit van 2.45U nauwelijks
    //       hypo-risico — maximale BG-daling 2.45×4.7=11.5 mmol over 90 min,
    //       maar de bestaande iobRatio-penalty in de dosisberekening remt dit af)
    //   5. Minimaal 8 min na de laatste commit (cooldown, iets langer dan normaal)
    //   6. boostCommitCount < effectiveMaxCommits (de dynamische grens respecteren)
    val highBgContinuation =
        earlyDose.stage >= 3 &&
            ctx.input.bgNow >= 10.5 &&
            ctx.slope >= 2.0 &&
            ctx.iobRatio < 0.80 &&
            minutesSinceLastFire >= 8 &&
            earlyDose.boostCommitCount < effectiveMaxCommits

    // ── Minimale wachttijd stage 1 → stage 2 ────────────────────────────────
    // Standaard 5 minuten. Bij sterke, bevestigde stijging mag dit korter:
    // de wachttijd dient om te voorkomen dat twee grote doses direct na elkaar
    // gaan, maar als de BG al 1-2 mmol is gestegen in de vorige 5 minuten
    // én de confidence hoog is, is het signaal betrouwbaar genoeg.
    //
    // Minimumgrens: 3 minuten (één CGM-punt). Nooit lager — dan zou stage 2
    // kunnen vuren op basis van hetzelfde CGM-punt als stage 1.
    //
    // Logica:
    //   conf >= 0.90 EN slope >= 3.0 → 3 min (maximale versnelling)
    //   conf >= 0.80 EN slope >= 2.0 → 4 min
    //   anders → 5 min (huidig gedrag)
    //
    // Stage 3 wachttijd ongewijzigd op 5 min: stage 3 volgt na stage 2 die
    // al groot is — hier is haast minder geboden dan bij de stage 1→2 overgang.
    //
    // Achtergrond 28/06/2026: analyse toont dat stage 2 (de grootste
    // commit) typisch op t+20 min zit na begin BG-stijging, terwijl het ideaal
    // t+10 min zou zijn. Stage 1 vuurt op t+10-15, dan wacht het systeem 5 min
    // waardoor stage 2 op t+15-20 valt. Bij snelle stijging (slope >3, conf >0.9)
    // is die extra 2 minuten wachttijd niet nodig — het signaal is al volledig
    // bevestigd door de CGM-reeks.
    val minWachttijdStage2 = when {
        conf >= 0.90 && ctx.slope >= 3.0 -> 3
        conf >= 0.80 && ctx.slope >= 2.0 -> 4
        else -> 5
    }

    val stageToFire = when {
        earlyDose.stage == 0 && conf >= dynamicStage1Min -> 1
        earlyDose.stage == 1 && conf >= stage2Min &&
            minutesSinceLastFire >= minWachttijdStage2 && allowLarge -> 2
        earlyDose.stage == 2 && conf >= stage2Min &&
            minutesSinceLastFire >= 5 && allowStage3 -> 3
        highBgContinuation -> 3  // hergebruik stage3 factor voor vervolg-commits
        else -> 0
    }
    if (earlyDose.stage == 1 && conf >= stage2Min && minutesSinceLastFire >= minWachttijdStage2 && !allowLarge) {
        return EarlyDoseDecision(false, 0, conf, 0.0, "EARLY: stage2 blocked (trend=${trend.state})", remainingDebtU = episodeHypoDebtU, boostCommitNr = earlyDose.boostCommitCount)
    }

    if (stageToFire == 0) {
        return EarlyDoseDecision(false, 0, conf, 0.0, "EARLY: no fire", remainingDebtU = episodeHypoDebtU, boostCommitNr = earlyDose.boostCommitCount)
    }

    val (minF, maxF) = when (stageToFire) {
        1    -> 0.40 to 0.70
        2    -> 0.55 to 0.90
        // stage 3 normaal: groter dan watching maar kleiner dan stage 2
        // stage 3 second boost window: groter dan normaal, proportioneel aan
        // de nog verwachte stijging (predictedPeak - bgNow)
        else -> if (inSecondBoostWindow) 0.60 to 0.85 else 0.45 to 0.65
    }

    var factor = lerp(minF, maxF, conf)

    val iobPenalty = smooth01((ctx.iobRatio - 0.35) / 0.40)
    factor *= (1.0 - 0.35 * iobPenalty)

    val minEarlyFrac =
        if (
            stageToFire == 1 &&
            ctx.deltaToTarget >= 0.8 &&
            ctx.slope >= 0.35 &&
            ctx.consistency >= config.episodeMinConsistency
        ) {
            // EARLY stage-1 floor:
            // slope ~0.35  -> ~0.20 * maxSMB
            // slope >=1.0  -> ~0.30 * maxSMB
            val t = smooth01((ctx.slope - 0.35) / (1.00 - 0.35))
            0.20 + t * 0.10
        } else {
            0.0
        }

    val minEarlyU =
        (config.maxSMB * minEarlyFrac)
            .coerceIn(0.20, config.maxSMB * 0.40)


    // 07/09/2026 (de gebruiker) — zie kdoc bij EARLY_BOOST_UNCERTAIN_MIN_DELTA_MMOL
    // hierboven voor de volledige aanleiding (incident 15:49-16:04) en de
    // backtest die deze twee voorwaarden onderbouwt:
    //  (a) geen boost zonder ENIG maaltijdsignaal (mealSignal.state NONE) —
    //      een "maaltijd"-boost zonder maaltijdsignaal is per definitie
    //      ongegrond, ongeacht hoe de samengestelde conf-score uitpakt.
    //  (b) bij UNCERTAIN (het onzekerste stadium) een eigen, harde minimum-
    //      afstand tot target — CONFIRMED blijft ongemoeid, want dat stadium
    //      vereist al meer bevestiging om er te komen.
    val mealSignalPresent = mealSignal.state != MealState.NONE
    val uncertainDeltaOk = mealSignal.state != MealState.UNCERTAIN ||
        ctx.deltaToTarget >= EARLY_BOOST_UNCERTAIN_MIN_DELTA_MMOL
    val boostActive =
        config.earlyBoostFactor > 1.0 + 1e-9 &&
            conf >= config.earlyBoostMinConfidence &&
            mealSignalPresent &&
            uncertainDeltaOk &&
            earlyDose.boostCommitCount < effectiveMaxCommits &&
            // IOB-rem: als er al substantieel insuline actief is, heeft een
            // versterkte vroege dosis geen zin meer — die werkt pas na de piek
            // en versterkt de daling erna alleen maar.
            // Drempel is bewust iets hoger dan peakIobBrakeSuppressThreshold (+0.08):
            //   - peakIobBrakeSuppressThreshold (0.42): algemene "begin rustig aan"
            //   - EarlyBoost mag nog één cyclus langer doorgaan (tot ~0.50) zodat
            //     er één afnemende vervolgdosis volgt op de grote frontload, in
            //     plaats van de sprong direct naar de kleine, gedecayede normale
            //     commits. Achtergrond 24/06/2026: met exacte suppress-drempel
            //     gaf dit 3,98 → 0,12 → 0,09U (te abrupt); met +0.08 marge wordt
            //     het 3,98 → 1,06 → 0,09U (geleidelijk aflopend zoals gewenst).
            ctx.iobRatio < (config.peakIobBrakeSuppressThreshold + 0.08).coerceAtMost(0.55)

    // EarlyBoostCap part 2 (2/11/2026): when the insulin on board already covers the predicted peak, the boost
    // fades to 1, gradually. See EarlyBoostCap. 0 = no cover (boost as before).
    val coverWeight = EarlyBoostCap.coverWeight(peak.predictedPeak, peak.futureDrop60, ctx.input.targetBG)

    val effectiveBoostFactor = if (!boostActive) {
        1.0
    } else {
        // ── Afnemende boost over opeenvolgende EarlyBoost-commits ──────────
        // Ontwerp 26/06/2026: elke volgende commit wordt bewust kleiner.
        //
        // Redenering: bij commit 1 is de IOB nog minimaal en is alle urgentie
        // aanwezig ("geef nu alles vroeg"). Bij commit 2 is de frontload al
        // geleverd en bouwt de IOB op; de boost is minder kritisch. Bij 3 en 4
        // loopt de IOB al fors — de boost dient dan bijna geen doel meer.
        // Dit spiegelt de lateDecayMul voor normale commits, maar dan intern
        // in het EarlyBoost-pad.
        //
        // Decay op het EXTRA deel boven 1.0 (zodat de factor nooit onder 1.0 zakt):
        //   commit 1: 100% van de geconfigureerde extra
        //   commit 2:  60% → duidelijk minder maar nog substantieel
        //   commit 3:  30% → klein, lateDecayMul op normale commits pakt de rest
        //   commit 4+: 10% → quasi-neutraal, IOB-gate sluit sowieso al eerder
        val boostDecay = when (earlyDose.boostCommitCount) {
            0    -> 1.00
            1    -> 0.60
            2    -> 0.30
            else -> 0.10
        }
        val extraBoost = config.earlyBoostFactor - 1.0  // het deel boven 1.0

        // ── Piekdruk-bonus (vervangt heightEscalationFactor) ───────────────
        // heightEscalationFactor was een losse vermenigvuldiger die reageerde op
        // slope, accel, deltaToTarget, consistency en predictedPeak — exact
        // dezelfde signalen als EarlyBoost zelf. Door ze samen te voegen is er
        // één mechanisme per scenario in plaats van twee ongecoördineerde.
        //
        // Bonus alleen op commit 1 (boostCommitCount == 0): de urgentie van een
        // hoge verwachte piek geldt voor de EERSTE grote dosis, niet voor de
        // kleinere vervolgcommits. Actief als predictedPeak >= 11.0 mmol/L.
        //
        // Maximale bonus: +0.35 op de boost-extra (d.w.z. bij earlyBoostFactor=1.75
        // en piekdruk = max: 0.75 + 0.35 = 1.10 extra boven 1.0 → totaal 2.10).
        // Gekoppeld aan dezelfde IOB-ceiling als heightEscalation had (0.35).
        //
        // ── Curve-fit confidence-boost (04/07/2026) ──────────────────
        // Bij een overtuigend schone, bevestigd VERSNELLENDE curve (hoge
        // curveFitR2 én curveAcceleration > 0) mag de piekdrukbonus eerder
        // aanslaan — dus bij een lagere predictedPeak dan de vaste 11.0 mmol
        // drempel — en iets sterker uitpakken. Dit werkt uitsluitend
        // VERSTERKEND: fitConfidenceBoost is 0.0 zodra de fit zwak is of de
        // curve niet aantoonbaar versnelt, en dan verandert er niets t.o.v.
        // het bestaande gedrag hierboven. Er is geen pad waarlangs dit de
        // bonus kan verzwakken of vertragen — dat is expliciet de eis: nooit
        // remmen tijdens een bevestigde stijging.
        val fitConfident = ctx.curveFitR2 >= CURVE_FIT_MIN_R2 && ctx.curveAcceleration > 0.0
        val fitConfidenceBoost = if (fitConfident)
            smooth01((ctx.curveFitR2 - CURVE_FIT_MIN_R2) / (0.98 - CURVE_FIT_MIN_R2))
        else 0.0
        // Drempel zakt tot max CURVE_FIT_EARLY_TRIGGER_MMOL eerder (1.5 mmol)
        // bij volledig vertrouwen in de fit — nooit hoger dan de basis 11.0.
        val peakPressureThreshold = 11.0 - CURVE_FIT_EARLY_TRIGGER_MMOL * fitConfidenceBoost

        val peakPressureBonus = if (earlyDose.boostCommitCount == 0 &&
            peak.predictedPeak >= peakPressureThreshold &&
            ctx.iobRatio <= config.peakPressureBonusMaxIob
        ) {
            val peakPressure = smooth01((peak.predictedPeak - peakPressureThreshold) / (17.0 - peakPressureThreshold))
            val momentumScore = run {
                val slopeS   = smooth01((ctx.slope        - 0.35) / (1.40 - 0.35))
                val accelS   = smooth01((ctx.acceleration - 0.05) / (0.35 - 0.05))
                val deltaS   = smooth01((ctx.deltaToTarget - 0.8) / (3.50 - 0.80))
                val consSc   = smooth01((ctx.consistency  - 0.45) / (0.80 - 0.45))
                // fitConfidenceBoost telt hier extra mee, bovenop de bestaande
                // vier signalen — het meet iets anders (curve-fit-kwaliteit
                // i.p.v. segment-consistentie) en vervangt dus geen van hen.
                0.30 * slopeS + 0.30 * accelS + 0.13 * deltaS + 0.12 * consSc + 0.15 * fitConfidenceBoost
            }
            // Alleen piekdrukbonus als het momentum ook overtuigend is
            peakPressure * momentumScore * 0.35
        } else 0.0

        val boostBeforeCover = (1.0 + extraBoost * boostDecay + peakPressureBonus)
            .coerceIn(1.0, config.earlyBoostFactor + 0.40)
        EarlyBoostCap.fadedBoostFactor(boostBeforeCover, coverWeight)
    }

    // ── Hypo-debt compensatie ─────────────────────────────────────────────
    // Als er eerder in deze episode insuline is achtergehouden door hypo-bescherming,
    // dan wordt de eerste vrije dosis versterkt om de achterstand deels in te halen.
    //
    // Voorwaarden (alle drie vereist):
    //   1. Er is een opgebouwde schuld (episodeHypoDebtU > 0)
    //   2. De stijging is CONFIRMED — zwak signaal mag niet compenseren
    //   3. Projectie zonder insuline blijft veilig (geen nieuwe hypo)
    //
    // De compensatie is proportioneel aan de schuld: grotere schuld = grotere bonus,
    // maar nooit meer dan +50% van de basiskaart (voorzichtig ophalen, niet inhalen).
    // Na toepassing daalt de schuld met de geleverde compensatie.
    //
    // Voorbeeld: schuld=0.40U, basis=0.80U → bonus = min(0.50*0.80, 0.40) = 0.40U
    //            effectieve dosis = 0.80 + 0.40 = 1.20U (nog steeds ≤ 1.5×maxSMB cap)
    // UITGEZET (24/07/2026): deze bonus probeerde eerder teruggehouden
    // insuline actief "in te halen" zodra er weer een CONFIRMED stijging was —
    // precies de verkeerde kant op als die stijging zelf een reactie is op het
    // hypo-risico dat de terughouding veroorzaakte (correctie-koolhydraten
    // i.p.v. een nieuwe maaltijd). Zie POST_HYPO_BRAKE_CATCHUP_RISE hierboven:
    // die mechaniek beslist nu expliciet, op basis van een aanhoudende
    // BG-stijging, of het toch een echte maaltijd is — in plaats van hier
    // stilzwijgend een bonus te geven. debtCompensationU blijft op 0.0 staan;
    // remainingDebtU (verderop) blijft daardoor gewoon gelijk aan de opgebouwde
    // schuld, wat correct is: er wordt niets "terugbetaald".
    val debtCompensationU = 0.0

    // ── Sustain-based T1-versterking: toepassing ──────────────────────────
    // Achtergrond (13/07/2026): analyse van 905503de + de gebruiker-datasets toont
    // dat episodes die later een lage BG geven, gemiddeld een KLEINER eerste
    // derde deel (T1) en GROTER middelste derde deel (T2) van de insuline-
    // verdeling hebben dan episodes zonder dat gevolg — het middelste deel
    // "vangt" insuline op die eigenlijk eerder had gemogen.
    //
    // Risico expliciet benoemd door de gebruiker: een relatief kleine hoeveelheid zeer
    // snelle koolhydraten kan in de EERSTE cyclus identiek "snel stijgend" ogen
    // als het begin van een echte, substantiële maaltijd — pas na een paar
    // cycli wordt het verschil zichtbaar (een snack-piek vlakt af, een echte
    // maaltijd houdt de stijging vol). Daarom:
    //   - NOOIT op stage 1 (stageToFire >= 2 vereist) — de eerste, meest
    //     onzekere commit blijft ongewijzigd klein.
    //   - NOOIT op basis van een enkele cyclus — vereist een hoge sustain-score,
    //     wat pas oploopt na meerdere cycli aanhoudend hoge slope
    //     (effectiveSustainScore dicht bij zijn maximum).
    //   - NOOIT bij een nog onzekere maaltijdherkenning (mealSignal CONFIRMED
    //     vereist, niet UNCERTAIN).
    //   - Bescheiden bonus (+15%), gebonden aan dezelfde absolute cap
    //     (maxSMB × 1.5) en dezelfde IOB-penalty die al op `factor` zit.
    // Staat standaard UIT (sterkte 0); de sterkte (0-150%) staat op het tabblad Experimenteel
    // (kaart "Extra vroege dosis bij aanhoudende stijging").
    // 8/11/2026: the bonus is now a strength (0 to 150 percent, 100 percent = +15 percent) and the old hard
    // step at sustain score 0.85 fades in from 0.75 to 0.95 (see EarlyExperimentWeights).
    val sustainT1Bonus = EarlyExperimentWeights.extraDoseBonus(
        strength = sustainT1Strength,
        sustainScore = effectiveSustainScore,
        mealConfirmed = mealSignal.state == MealState.CONFIRMED,
        stage = stageToFire
    )
    val sustainT1Active = sustainT1Bonus > 0.0005

    val uncappedTargetU =
        maxOf(
            config.maxSMB * factor * config.doseStrengthMul * effectiveBoostFactor * (1.0 + sustainT1Bonus) + debtCompensationU,
            minEarlyU
        ).coerceAtMost(config.maxSMB * 1.5)   // absolute cap: nooit meer dan 1.5× maxSMB

    // 15/11/2026, log only: the same target without the T1 bonus. The difference is the share of the experiment.
    val uncappedTargetWithoutT1 =
        maxOf(
            config.maxSMB * factor * config.doseStrengthMul * effectiveBoostFactor + debtCompensationU,
            minEarlyU
        ).coerceAtMost(config.maxSMB * 1.5)
    val t1BonusU = if (sustainT1Active) (uncappedTargetU - uncappedTargetWithoutT1).coerceAtLeast(0.0) else 0.0

    // EarlyBoostCap part 1 (2/11/2026): only for a boost dose. The target may not be more than
    // CAP_FACTOR times what the predicted peak needs. Fades out for a predicted peak of 8.5 to 10.5 mmol/L,
    // so a real big meal is not limited. The smallest early dose (minEarlyU) is kept.
    val peakCapU = EarlyBoostCap.capU(peak.predictedPeak, ctx.input.targetBG, ctx.input.effectiveISF)
    val peakCapWeight = EarlyBoostCap.capWeight(peak.predictedPeak)
    val targetU = if (boostActive) {
        EarlyBoostCap.cappedTarget(uncappedTargetU, peakCapU, peakCapWeight, minEarlyU)
    } else {
        uncappedTargetU
    }

    // Bereken resterende schuld na compensatie — de klasse schrijft dit terug
    // naar episodeHypoDebtU na de aanroep (functie kan klasselid niet muteren).
    val remainingDebtU = (episodeHypoDebtU - debtCompensationU).coerceAtLeast(0.0)

    val debtReason = if (debtCompensationU > 0.01)
        " DEBT+${"%.2f".format(debtCompensationU)}U(rest=${"%.2f".format(remainingDebtU)}U)"
    else ""

    val capReason = if (boostActive && (targetU < uncappedTargetU - 0.005 || coverWeight > 0.05))
        " CAP ${"%.2f".format(uncappedTargetU)}→${"%.2f".format(targetU)}U(cap=${"%.2f".format(peakCapU)} cover=${"%.2f".format(coverWeight)})"
    else ""
    val boostReason = if (boostActive)
        " BOOST×${"%.2f".format(effectiveBoostFactor)}(${earlyDose.boostCommitCount+1}/${effectiveMaxCommits}${if (extraCommitsFromDebt > 0) "+${extraCommitsFromDebt}debt" else ""})$capReason"
    else ""

    val sustainReason = if (effectiveSustainScore > 0.05)
        " SUST=${sustainedHighSlopeMinutes.toInt()}m(×${"%.2f".format(effectiveSustainScore)})" else ""

    val sustainT1Reason = if (sustainT1Active) " T1BOOST+${"%.1f".format(sustainT1Bonus * 100.0)}%" else ""

    return EarlyDoseDecision(
        active = true,
        stageToFire = stageToFire,
        confidence = conf,
        targetU = targetU,
        reason = "EARLY: stage=$stageToFire conf=${"%.2f".format(conf)} s2wait=${minWachttijdStage2}m$boostReason$debtReason$sustainReason$sustainT1Reason",
        remainingDebtU = remainingDebtU,
        boostActive = boostActive,
        effectiveBoostFactor = effectiveBoostFactor,
        boostCommitNr = earlyDose.boostCommitCount + 1,
        uncappedTargetU = uncappedTargetU,
        capU = peakCapU,
        coverWeight = coverWeight,
        t1BonusU = t1BonusU
    )
}

private data class PostPeakSummary(
    val suppress: Boolean,
    val lockout: Boolean,
    val commitBlocked: Boolean,
    val commitFactor: Double,
    val noStash: Boolean,
    val sensorBlip: Boolean,
    val reason: String,
    val suppressReason: String,
    val lockoutReason: String,
    val commitBlockReason: String,
    val peakBrake: PeakBrakeResult,
    /** 0..1: how much of the ABSORPTION suppression is released (see AbsorptionSuppressRelease). */
    val absorptionRelease: Double = 0.0
)

// ── Gedeelde piek-naderingsrem (vlak vóór/op de piek geen insuline meer) ──
// Consolidatie (30/06/2026): vervangt drie losse implementaties die
// allemaal dezelfde zwakte hadden — ze vereisten ctx.slope <= 0.50 vóórdat
// ze konden ingrijpen, ook bij al torenhoge IOB. Incident 30/06 14:15 UTC:
// iobRatio=0.57, ctx.slope=3.92 (ver boven 0.50) → geen van de drie remmen
// kon afgaan, terwijl recentSlope al duidelijk aan het knikken was
// (5.67→4.55). Resultaat: 1.45U gecommit vlak op de feitelijke piek.
//
// Eén gedeelde functie i.p.v. drie aparte plekken — makkelijker te tunen.
//
// Twee signalen:
//  1. IOB-afhankelijke slope-ceiling: bij hogere IOB mag de rem ook bij een
//     hogere (nog stijgende) slope al ingrijpen, in plaats van te wachten
//     tot de trage lane zelf bijna vlak is.
//  2. RecentSlope-deceleratie: een duidelijke knik in de snelle lane
//     t.o.v. de vorige cyclus telt ook als piek-nadering, los van het
//     absolute slope-niveau.
//
// Twee niveaus:
//  - softBrake: continue/dynamische taper (severity 0..1), geen harde cliff.
//  - hardBrake: vanaf lockoutThreshold een DIEPE, eveneens continue taper
//    (zie deepBrakeFrac hieronder) — GEEN letterlijke, instante stop meer.
//
// HERZIEN (19/09/2026, de gebruiker — analyse maaltijd 18/9 18:04-20:04):
// hardBrake was tot dan toe een letterlijke aan/uit-schakelaar
// (commandedDose=0 zodra iobRatio>=lockoutThreshold, tenzij de eveneens
// harde stillClearlyAccelerating-vrijwaring gold). Concreet incident: om
// 19:09 sloeg de curve-fit een omslag aan (curveAcceleration net negatief,
// r²=0,997) en klapte de rem potdicht — maar dat bleek een vals signaal,
// de BG steeg de daaropvolgende 45+ minuten nog gewoon door van 13,1 naar
// 15,3 mmol, terwijl er in dat venster (19:09-20:04) 10,45U werd
// tegengehouden (dose_suppressed_u) en er maar 1,87U doorkwam. Zowel de
// drempel zelf (iobRatio>=lockoutThreshold) als de vrijwaring
// (curveAcceleration>0 && recentSlope>2.0) waren keiharde AND-poorten
// zonder tussenweg.
// OPLOSSING: dezelfde aanpak als bij de eerdere 5 dynamische remmen
// (17/09/2026) — de "harde" regio (voorbij lockoutThreshold) krijgt nu een
// eigen, continue reductie-fractie (deepBrakeFrac) die oploopt tot een bijna
// volledige (maar nooit letterlijk 0) taper op fullBrakeIobRatio, en de
// vrijwaring wordt een continue "hoe zeker is dit een échte, aanhoudende
// stijging"-factor (accelConfidence) die deepBrakeFrac afzwakt in plaats van
// hem volledig te annuleren. Bij lage/normale iobRatio (onder
// lockoutThreshold) verandert er niets — softBrakeFactor is daar bit-voor-bit
// gelijk aan de oude formule.
//
// LET OP: maxReduction=0.45 en fullBrakeIobRatio/dropMin zijn een eerste,
// beredeneerde inschatting (geen historische tuning-data voor déze brede
// ceiling) — kan bij een volgende update nog bijgesteld worden, met name
// als blijkt dat langzame/vlakke (vet/eiwitrijke) stijgingen hierdoor
// onderbedeeld raken. DEEP_BRAKE_MAX_REDUCTION (0,97) is een even eerste
// inschatting voor de nieuwe diepe regio — bewust net onder 1.0 (nooit een
// letterlijke, instante 0 meer), evt. bijstellen bij een volgende update.
private const val DEEP_BRAKE_MAX_REDUCTION = 0.97

// ── Plafond op hoeveel accelConfidence de diepe rem mag opheffen (19/09/2026,
// de gebruiker) ─────────────────────────────────────────────────────────────
// AANLEIDING: backtest van de declinedFromPeak/accelConfidenceRaw-fixes
// hierboven tegen 18/9 19:09-20:04 liet zien dat +4,15U alsnog doorstroomt op
// cycli waar iobRatio al 0,60-0,77 was (dus voorbij lockoutThreshold) puur
// omdat curveAcceleration/recentSlope op dat moment nog sterk positief waren
// — legitiem "nog aan het versnellen", maar dat verhoogt de opgebouwde IOB
// vlak vóór de top. De eigen hypo-projectie van het algoritme liet in
// datzelfde incident zien dat de marge ná de top al dun was (geprojecteerd
// tot 1,7 mmol om 20:34) — puur op basis van de IOB die er zonder deze
// verruiming al lag. Meer IOB toevoegen net vóór zo'n al krappe afdaling is
// onverstandig, ook al is het "vraag" op dat moment zelf terecht.
//
// OPLOSSING: accelConfidence mag de diepe rem nooit voor 100% opheffen, hoe
// overtuigend de versnelling ook is — een restrem (minimaal
// (1-PEAK_BRAKE_ACCEL_RELIEF_MAX) van de volledige diepe-rem-schaal) blijft
// altijd staan zodra iobRatio voorbij lockoutThreshold zit.
//
// NAGEREKEND (19/09/2026): in het 19:09-20:04-incident zelf bleek
// accelConfidence op ALLE 8 relevante cycli al 0,000 (curveAcceleration was
// daar al negatief — tweede-orde-afvlakking, ook al bleef BG zelf nog
// stijgen), dus dit plafond alléén verandert daar niets. De echte hefboom
// bleek fullBrakeIobRatio te zijn (zie hieronder in computePeakBrake) — dit
// plafond blijft niettemin behouden als generieke marge voor het geval
// accelConfidence ELDERS wél de dominante factor is. Dit raakt alleen
// de regio waar deepBrakeRaw>0 (iobRatio>=lockoutThreshold) — onder die
// drempel verandert er niets. Blijft dynamisch (geen harde aan/uit-knip):
// bij lage iobRatio (nog ruim onder lockoutThreshold) is deepBrakeRaw toch al
// 0, dus dit plafond heeft daar sowieso geen effect.
// ⚠️ Eerste inschatting (0,7 = maximaal 70% relief) — geen historische
// tuning-data voor déze precieze waarde, evt. bijstellen bij een volgende
// update als blijkt dat een duidelijk doorstijgende curve toch te veel
// onderbedeeld raakt.
private const val PEAK_BRAKE_ACCEL_RELIEF_MAX = 0.7

private data class PeakBrakeResult(
    val softBrakeFactor: Double,   // 1.0 = geen reductie, lager = taper (incl. de diepe regio hieronder)
    val hardBrake: Boolean,        // true = diepe-brake-regio (voor logging/labeling "HARD_BRAKE"); vervangt GEEN dosis meer hard door 0 — zie softBrakeFactor
    val severity: Double,          // 0..1, voor logging/debug
    val slopeCeiling: Double,      // voor logging/debug
    val recentSlopeDrop: Double,   // voor logging/debug
    val reason: String,
    // 01/08/2026 (na analyse incident 31/07 19:00 maaltijd): het RUWE
    // (nog niet 2-cycli-bevestigde) deceleratiesignaal van DEZE cyclus — zie
    // prevRawDecel's kdoc bij computePeakBrake(). De aanroeper bewaart dit
    // voor de volgende cyclus, net als recentSlopeDrop/wasActiveLastCycle.
    val rawDecelSignal: Boolean
)

private fun computePeakBrake(
    ctx: FCLvNextContext,
    peak: PeakEstimate,
    config: FCLvNextConfig,
    prevRecentSlope: Double?,
    wasActiveLastCycle: Boolean = false,
    // 01/08/2026 (na analyse incident 31/07 19:00 maaltijd — zie
    // decelTriggered hieronder): of het RUWE deceleratiesignaal (vóór de
    // 2-cyclus-bevestiging) ook al in de VORIGE cyclus aanwezig was.
    prevRawDecel: Boolean = false,
    // 17/09/2026 (de gebruiker — analyse 16/9 15:59- en 17/9 07:19-maaltijden):
    // recentDelta5m van de vorige cyclus, voor delta5mDecelerating hieronder.
    prevRecentDelta5m: Double? = null,
    // 15/11/2026 (experiment IOB_RELAX, see IobRelax): IOB ratio the brake works with. Null = ctx.iobRatio.
    // Only lower than ctx.iobRatio (looser brake). Other users of iobRatio are not changed.
    iobRatioForBrake: Double? = null
): PeakBrakeResult {

    val brakeIobRatio = iobRatioForBrake ?: ctx.iobRatio
    val suppressThreshold = config.peakIobBrakeSuppressThreshold   // nu actief 0.30
    val lockoutThreshold = config.peakIobBrakeLockoutThreshold     // 0.55
    // HERZIEN (19/09/2026, de gebruiker): was 0,65. Nagerekend tegen het 18/9
    // 19:09-20:04-incident: bij 0,65 bleef deepBrakeRaw bij iobRatio=0,60 nog op
    // maar 0,5 (effectiveMaxReduction=lerp(0,45,0,97,0,5)=0,71), waardoor de
    // headroom-cap op die cyclus (4,41×0,454=2,00U) ruim boven de gevraagde
    // 1,64U bleef en dus HELEMAAL NIET afremde (volledige 1,64U kwam door).
    // Bij 0,60 bereikt deepBrakeRaw bij iobRatio=0,60 al zijn maximum (1,0),
    // effectiveMaxReduction=0,97, cap=1,06U — een echte, meetbare rem op
    // precies de cyclus die er nu ongeremd doorheen kwam. Over het hele
    // 19:09-20:04-venster: 4,15U (bij 0,65) → 3,47U (bij 0,60) doorgelaten.
    // Verdere verkrapping naar 0,58 gaf nog maar 0,02U extra (3,45U) — geen
    // reden om verder te gaan dan 0,60.
    val fullBrakeIobRatio = 0.60   // net boven lockoutThreshold — vanaf hier ceiling=max
    // BUGFIX (19/09/2026, code-review): fullBrakeIobRatio hierboven werd EERST
    // ook hergebruikt voor t/slopeCeiling (de INGANG-poort van deze functie,
    // brakeCondition), niet alleen voor deepBrakeRaw (de DIEPTE hieronder).
    // Gevolg: bij iobRatio ONDER lockoutThreshold (0,40-0,55, dus ver van het
    // beoogde 19:09-20:04-doel) werd slopeCeiling ook hoger, waardoor de rem
    // daar vaker "actief" werd — en peakIobBrake/suppress is een HARDE
    // AND-gate voor microRamp, vroege dosering en LateBolusBlock, los van de
    // daadwerkelijke reductie-sterkte (die daar wel degelijk ongewijzigd
    // bleef op maxReduction=0,45). Dat had precies het averechtse effect
    // kunnen hebben op cycli ver vóór de piek — de dosis die deze hele
    // sessie juist naar voren moet komen. Losgekoppeld: de ingang-poort
    // gebruikt zijn eigen, ONGEWIJZIGDE breedte; alleen deepBrakeRaw (de
    // diepte in de 0,55-0,60-regio) is aangescherpt.
    val slopeCeilingFullIobRatio = 0.65
    val dropMin = 0.8              // mmol/L/u knik t.o.v. vorige cyclus
    val maxSlopeCeiling = 6.0
    val maxReduction = 0.45        // ⚠️ eerste inschatting, evt. bijstellen bij volgende update

    val recentSlopeDrop = (prevRecentSlope ?: ctx.recentSlope) - ctx.recentSlope

    // BUGFIX (10/07/2026): recentSlope is een kort/ruizig signaal — een
    // tijdelijke knik daarin (bijv. één cyclus lager door meetruis) werd tot nu
    // toe zonder tegencontrole als "aan het afvlakken" behandeld, ook als de
    // BG (en het gladdere slope-veld) gewoon stevig bleef doorstijgen. Concreet
    // voorbeeld: BG 11,3→11,5→11,9→12,8→14,2 mmol, slope bleef 8,6-9,9, maar
    // recentSlope zakte één cyclus van 12,71 naar 8,79 — genoeg om de rem 2
    // cycli (10 min) te activeren terwijl curveAcceleration op dat moment nog
    // gewoon +6,93 was (dus nog altijd versnellend). Zelfde patroon en
    // dezelfde oplossing als bij bgStijgtNogFors: alleen als de curve-fit
    // (betrouwbaarder, minder ruizig) de omslag BEVESTIGT, telt de knik mee.
    val curveConfirmtOmslag = ctx.curveFitR2 >= CURVE_FIT_MIN_R2 && ctx.curveAcceleration <= 0.0

    // NIEUW (17/09/2026, de gebruiker — analyse 16/9 15:59- en 17/9 07:19-
    // maaltijden): curveConfirmtOmslag hierboven vereist een VOLLEDIG
    // bevestigde omslag via de (trage, gladde) curve-fit. Bij een SCHERPE
    // piek-en-terugval (16/9-voorbeeld: BG 8,9→9,7→9,8→9,4 mmol) blijkt de
    // ruwe, korte-termijn recentDelta5m al 1 cyclus eerder duidelijk af te
    // vlakken dan curveAcceleration: op de piek zelf (16/9 16:04) zakte
    // recentDelta5m al 40% t.o.v. de vorige cyclus (1,06→0,64), terwijl
    // curveAcceleration toen nog ruim positief was (19,64, pas 2 cycli later
    // negatief). Zelfde gradueel-omslag-aanpak als curveAccelDecelerating
    // verderop in de cyclus (13/07/2026) — nu ook hier, met dezelfde
    // sign-restrictie (nog positief, geen 0/negatief-signalen) en zonder een
    // curve-fit-r²-eis (recentDelta5m is geen curve-fit-signaal).
    //
    // Bewust GEEN losse/zwakkere gate: dit signaal loopt mee in dezelfde
    // recentSlopeDrop/suppressThreshold/iobRatio-context hieronder en blijft,
    // net als curveConfirmtOmslag, onderhevig aan de bestaande
    // 2-cycli-persistentie-eis (decelTriggered) — dus nog steeds geen
    // enkele-cyclus-ruis-trigger.
    //
    // Backtest (17/09/2026, volledige logweek, ~1950 cycli, iobRatio>=0,30,
    // MET de 2-cycli-persistentie-eis): 0,60-drempel geeft 10 triggers, 6
    // daarvan bevestigd terecht (BG steeg binnen 15 min niet/nauwelijks meer
    // door), 4 mogelijk voortijdig (BG steeg toch nog >0,3 mmol door) — de
    // extra recentSlopeDrop-eis hieronder filtert in de praktijk nog meer van
    // die 4 uit, dus dit is een conservatieve (te lage) schatting van de
    // precisie. ⚠️ Eerste inschatting van de 0,60-drempel — expliciet
    // besproken met de gebruiker dat dit een BEPERKTE verbetering is (bij
    // 16/9 zou dit alleen de laatste 1,16E-dosis met max. ~45% dempen, niet de
    // twee doses ervoor; bij een geleidelijk plateau zoals 17/9 helpt geen
    // enkel signaal eerder dan het plateau zelf zichtbaar wordt) — bewust toch
    // doorgevoerd omdat elke bevestigde vermindering van dit patroon de moeite
    // waard is, evt. bijstellen bij een volgende update als er meer logdata is.
    val delta5mDecelerating = prevRecentDelta5m?.let { prev ->
        ctx.recentDelta5m > 0.0 &&
            prev > 0.0 &&
            ctx.recentDelta5m <= prev * 0.60
    } ?: false

    val rawDecelSignal = recentSlopeDrop >= dropMin && brakeIobRatio >= suppressThreshold &&
        (curveConfirmtOmslag || delta5mDecelerating)

    // PERSISTENTIE-EIS (01/08/2026): incident 31/07 19:00 maaltijd —
    // curveConfirmtOmslag hierboven filtert al ÉÉN soort ruis (een enkele
    // rare recentSlope-waarde terwijl de curve-fit nog gewoon versnelt), maar
    // niet het geval waarin de curve-fit ZELF een paar cycli wiebelt binnen
    // een feitelijk nog stevig doorgaande stijging — BG liep door van 11,0
    // naar 14,8 mmol over ruim een uur, maar rawDecelSignal sloeg intussen
    // meerdere keren aan op cycli waarin de fit tijdelijk "curveAcceleration
    // <=0" liet zien binnen een verder duidelijk stijgende reeks. Een
    // 2-cycli-eis (dit signaal moet twee cycli ACHTER ELKAAR aanhouden
    // voordat het als "afvlakking" telt) filtert dat verder — zelfde aanpak
    // als de sensorBlip-guard elders met een streak-limiet. Backtest tegen de
    // volledige logweek (01/08/2026, ~2000 cycli): alle wisselingen in rem-
    // status gaan richting MINDER rem, nooit meer — waaronder 2 van de 3
    // valse triggers binnen dit incident zelf. Bij de handvol cycli waar de
    // rem toevallig al op de eerste cyclus terecht aansloeg, schuift de
    // activering exact 5 minuten op (de 2e cyclus remt alsnog), nooit langer.
    val decelTriggered = rawDecelSignal && prevRawDecel

    // HYSTERESE (17/07/2026): incident 13:12 UTC — iobRatio flipperde
    // cyclus-op-cyclus net rond suppressThreshold (0,45→0,56→0,58→0,49→0,60),
    // deels zelf-veroorzaakt (blokkeren laat IOB wegzakken, vrijgeven laat IOB
    // weer stijgen). Als de rem de vorige cyclus al actief was, moet iobRatio
    // een stuk verder onder de drempel zakken voordat we ECHT loslaten, i.p.v.
    // bij de eerste cyclus die er nét onder duikt meteen een volle, ongedempte
    // dosis vrij te geven. t/slopeCeiling/severity hieronder blijven op de
    // ECHTE suppressThreshold gebaseerd — alleen de loslaat-poort verschuift.
    val releaseMargin = 0.08
    val effectiveSuppressThreshold =
        if (wasActiveLastCycle) suppressThreshold - releaseMargin else suppressThreshold

    if (peak.state == PeakPredictionState.IDLE || brakeIobRatio < effectiveSuppressThreshold) {
        return PeakBrakeResult(1.0, false, 0.0, 0.50, recentSlopeDrop, "NONE", rawDecelSignal)
    }

    // 06/10/2026 (de gebruiker): positieve override + BG hoog + nog duidelijk stijgend → geen rem.
    // De voorspelde piek zit dan telkens vlak boven de BG, terwijl een grote maaltijd nog doorstijgt
    // (6/10: rem gaf 2 cycli 0 E bij BG 14,7-15,3, piek werd 17,3). De IOB-grenzen blijven gewoon gelden.
    if (tempOverrideRelaxesPeakBrake &&
        ctx.input.bgNow >= OVERRIDE_PEAK_BRAKE_RELAX_MIN_BG &&
        ctx.slope >= OVERRIDE_PEAK_BRAKE_RELAX_MIN_SLOPE
    ) {
        return PeakBrakeResult(1.0, false, 0.0, 0.50, recentSlopeDrop, "NONE", rawDecelSignal)
    }

    val t = smooth01((brakeIobRatio - suppressThreshold) / (slopeCeilingFullIobRatio - suppressThreshold))
    val slopeCeiling = 0.50 + t * (maxSlopeCeiling - 0.50)

    val brakeCondition =
        (ctx.slope <= slopeCeiling || decelTriggered) && ctx.deltaToTarget >= 0.8

    if (!brakeCondition) {
        return PeakBrakeResult(1.0, false, 0.0, slopeCeiling, recentSlopeDrop, "NONE", rawDecelSignal)
    }

    // ── Geen HARD_BRAKE tijdens ondubbelzinnig nog versnellende stijging
    // (06/08/2026) ──────────────────────────────────────────────────
    // AANLEIDING: 6/8 19:00-19:05 avondmaaltijd — hardBrake vuurde puur op
    // iobRatio(0,61)>=lockoutThreshold(0,55), terwijl curveAcceleration nog
    // +6,67/+(-0,48) was (nog geen bevestigde omslag) EN recentSlope nog
    // 4,70-5,04 mmol/u (overduidelijk nog stijgend) — géén van beide signalen
    // wees op een naderende top. Gevolg: BG steeg ongeremd door van 8,5 naar
    // 14,1 mmol terwijl de commit-formule twee cycli (10 min) volledig op 0
    // stond. slopeCeiling hierboven schaalt mee omhoog met iobRatio, waardoor
    // bij hoge IOB (die bij een grote maaltijd nu juist legitiem hoog oploopt
    // door eerdere, correcte grote commits) een nog stevig stijgende slope
    // toch als "vlak genoeg" telt.
    //
    // Backtest (3/8, 4/8, 6/8, 105 unieke PEAK_IOB_BRAKE lockout-momenten):
    // de smalle combinatie curveAcceleration>0 (curve zelf nog versnellend,
    // dus strenger dan "geen bevestigde omslag") ÉN recentSlope>2,0 mmol/u
    // (ondubbelzinnig nog stijgend) selecteert 6 van de 105 momenten. Van de
    // 5 met bruikbare vervolgdata bleef BG in 4 gevallen nog 0,9-5,5 mmol
    // dóórstijgen in de eerstvolgende 20-40 min (incl. dit 6/8-moment zelf,
    // en 3 momenten uit de al bekende 3/8-avondmaaltijd — dus mogelijk een
    // derde, deels onafhankelijk meespelend mechanisme in diezelfde episode,
    // naast de al gefixte post-hypo-brake (v53) en omslag-rem (v55)). Slechts
    // 1 daalde alsnog. Laagste gemeten BG binnen 40 min ná zo'n moment, over
    // alle 5: 6,9 mmol — geen enkel geval kwam ook maar in de buurt van hypo.
    //
    // Bewust een SMALLE gate (twee onafhankelijke, strenge voorwaarden) i.p.v.
    // simpelweg "geen bevestigde omslag": een bredere toets (curveConfirmtOmslag
    // alleen) raakte 28 van de 105 momenten, waarvan 81% van de analyseerbare
    // gevallen BG binnen 40 min alsnog daalde — de hardBrake was daar dus
    // vaker terecht vroeg dan te vroeg. Bij een treffer relaxeert dit alleen
    // hardBrake naar softBrake (nog altijd tot -45% reductie via severity
    // hieronder) — geen vrije, ongeremde dosis.
    //
    // HERZIEN (19/09/2026, zie kdoc bij PeakBrakeResult/DEEP_BRAKE_MAX_REDUCTION
    // hierboven): zowel deze vrijwaring als de iobRatio>=lockoutThreshold-drempel
    // hierboven waren keiharde AND/OR-poorten die commandedDose bij een treffer
    // volledig naar 0 zetten. accelConfidence hieronder is de continue versie
    // van stillClearlyAccelerating (0 = geen enkel bewijs van aanhoudende
    // stijging, 1 = net zo sterk bewijs als de oude harde drempel vereiste) —
    // curveAcceleration schaalt over 0..3 mmol/u², recentSlope over 1,0..2,0
    // mmol/u (dus bij precies de oude grenswaarden, curveAcceleration=0/
    // recentSlope=2,0, is confidence nog laag; ruim eroverheen nadert hij 1).
    // deepBrakeFrac is de continue versie van "voorbij lockoutThreshold":
    // loopt van 0 (op lockoutThreshold) naar 1 (op fullBrakeIobRatio), en wordt
    // vervolgens door (1-accelConfidence) afgezwakt i.p.v. volledig
    // geannuleerd — bij twijfelachtig bewijs blijft dus nog een deel van de
    // diepe rem staan, in plaats van alles-of-niets.
    // HERZIEN (19/09/2026, de gebruiker — incident 18/9 20:04): declinedFromPeak
    // (dezelfde grens als tailSuppress elders, TAIL_MIN_DECLINE_FROM_PEAK_MMOL) is
    // een directer, minder ruizig signaal dan curveAcceleration/recentSlope, die
    // vlak rond een echte omslag door elkaar kunnen lopen. Backtest op het
    // 20:04-incident zelf liet zien dat het NIET voldoende is om alleen
    // accelConfidence te blokkeren: iobRatio (0,56) lag toen zelf al maar net
    // boven lockoutThreshold (0,55) — puur omdat de IOB inmiddels van nature was
    // weggezakt — waardoor deepBrakeRaw sowieso al klein was (~0,03) en
    // softBrakeFactor mild bleef (~0,56), ONGEACHT accelConfidence. Een dalende
    // iobRatio betekent hier niet "veiliger om te doseren": de BG daalt zelf al,
    // dus minder IOB is geen reden om de rem te laten meebewegen. Daarom forceert
    // declinedFromPeak nu OOK deepBrakeRaw naar 1,0 (volledige diepe-rem-schaal),
    // los van hoe dicht iobRatio nog bij lockoutThreshold zit.
    //
    // HERZIEN (19/09/2026, de gebruiker — code-review v122): declinedFromPeak alleen
    // kan een ÉCHTE hernieuwde stijging (bijv. een tweede, later voedingscomponent na
    // een korte terugval binnen dezelfde episode) onnodig fors blijven afremmen, omdat
    // peakEstimator.maxBgSeen episode-breed blijft staan en niet bij zo'n hernieuwde
    // stijging reset.
    //
    // EERSTE POGING (verworpen na narekenen): risingAgainTail's grens (recentSlope>=0,35
    // of recentDelta5m>=0,08) hergebruiken, zoals bij het analoge tailSuppress hierboven.
    // Bij het 20:04-incident zelf was recentSlope echter 0,56 — al ruim boven die grens,
    // puur als nasleep-ruis van de net gepasseerde piek, geen echte tweede stijging. Die
    // vrijwaring had Fix 41 dus precies bij het incident dat hem motiveerde ongedaan
    // gemaakt. risingAgainTail werkt bij tailSuppress alleen veilig omdat daar altijd
    // fastPlateau (recentSlope<=0,20) al geëist wordt — een eis die hier ontbreekt.
    //
    // In plaats daarvan: hergebruik accelConfidence zelf (hieronder, ONGEWIJZIGDE
    // formule) — dat is al de bestaande, strengere maatstaf in déze functie voor
    // "ondubbelzinnig nog versnellend" (zie kdoc 06/08/2026 hierboven: curveAcceleration
    // over 0..3 mmol/u² x recentSlope over 1,0..2,0 mmol/u). Bij het 20:04-incident geeft
    // die formule 0 (recentSlope 0,56 ligt al onder de 1,0-ondergrens van die schaal),
    // dus de fix blijft daar intact. Alleen bij sterk, gelijktijdig bewijs van hernieuwde
    // versnelling (accelConfidenceRaw>=0,5 — dezelfde 0,5-drempel als hardBrake verderop)
    // laten we declinedFromPeak's forcering los.
    val accelConfidenceRaw =
        smooth01(ctx.curveAcceleration / 3.0) * smooth01((ctx.recentSlope - 1.0) / 1.0)
    val declinedFromPeak = (peakEstimator.maxBgSeen - ctx.input.bgNow) >= TAIL_MIN_DECLINE_FROM_PEAK_MMOL &&
        accelConfidenceRaw < 0.5
    val accelConfidence = if (declinedFromPeak) 0.0 else accelConfidenceRaw
    val deepBrakeRaw = if (declinedFromPeak) 1.0 else
        smooth01((brakeIobRatio - lockoutThreshold) / (fullBrakeIobRatio - lockoutThreshold))
    // HERZIEN (19/09/2026, zie kdoc bij PEAK_BRAKE_ACCEL_RELIEF_MAX hierboven):
    // accelConfidence mag deepBrakeRaw nooit voor de volle 100% opheffen — een
    // restrem (minimaal 1-PEAK_BRAKE_ACCEL_RELIEF_MAX) blijft altijd staan
    // zodra iobRatio voorbij lockoutThreshold zit, ook bij ondubbelzinnig
    // bewijs van doorzettende versnelling.
    val deepBrakeFrac = deepBrakeRaw * (1.0 - PEAK_BRAKE_ACCEL_RELIEF_MAX * accelConfidence)
    // Alleen voor logging/labeling ("HARD_BRAKE" in de status/CSV) — bepaalt
    // niet meer of commandedDose hard naar 0 gaat, dat gebeurt nergens meer
    // op basis van dit veld (zie lockout in evaluatePostPeak() en
    // peakApproachFactor bij de IOB-taper verderop).
    val hardBrake = deepBrakeFrac >= 0.5

    val severity = smooth01(
        0.5 * ((brakeIobRatio - suppressThreshold) / (lockoutThreshold - suppressThreshold)) +
            0.3 * ((slopeCeiling - ctx.slope) / slopeCeiling).coerceIn(0.0, 1.0) +
            0.2 * (recentSlopeDrop / 2.0).coerceIn(0.0, 1.0)
    )
    // Bij deepBrakeFrac=0 (iobRatio nog onder lockoutThreshold) is dit exact
    // de oude formule (effectiveMaxReduction=maxReduction=0,45) — geen
    // gedragsverandering in het normale/milde bereik. Pas voorbij
    // lockoutThreshold loopt de reductie continu door naar
    // DEEP_BRAKE_MAX_REDUCTION (0,97), i.p.v. de oude instante sprong naar
    // "volledig naar 0".
    val effectiveMaxReduction = lerp(maxReduction, DEEP_BRAKE_MAX_REDUCTION, deepBrakeFrac)
    val softBrakeFactor = 1.0 - severity * effectiveMaxReduction

    val reason = if (hardBrake) "HARD_BRAKE" else "SOFT_BRAKE"
    return PeakBrakeResult(softBrakeFactor, hardBrake, severity, slopeCeiling, recentSlopeDrop, reason, rawDecelSignal)
}

private fun evaluatePostPeak(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    peak: PeakEstimate,
    now: DateTime,
    config: FCLvNextConfig,

    minutesSinceEpisodeStart: Int = 999,
    sensorBlipStreak: Int = 0,          // huidig aantal opeenvolgende blip-cycli
    bgRising3Cycles: Boolean = false,    // waren de laatste 3 BG-delta's alle positief?
    prevRecentSlope: Double? = null,     // voor computePeakBrake() deceleratie-signaal
    prevBrakeActive: Boolean = false,    // voor computePeakBrake() hysterese (17/07/2026)
    prevRawDecel: Boolean = false,       // voor computePeakBrake() persistentie-eis (01/08/2026)
    prevRecentDelta5m: Double? = null,   // voor computePeakBrake() delta5mDecelerating (17/09/2026)
    iobRatioForBrake: Double? = null     // experiment IOB_RELAX (15/11/2026), alleen voor computePeakBrake()
): PostPeakSummary {

    val inAbsorption = isInAbsorptionWindow(now, config)
    val reliable = ctx.consistency >= config.minConsistency

// ✅ NIEUW: veilige nieuwe maaltijdstijging override
    // Laat absorptiewindow-suppress niet triggeren bij bewezen nieuwe maaltijd
    // terwijl de vorige IOB grotendeels weg is.
    //
    // Veiligheidsbasis: bij een vals signaal (geen echte maaltijd) moet de BG
    // hoog genoeg zijn dat de volledige IOB-staart geen hypo veroorzaakt.
    // deltaToTarget >= 3.0 is relatief t.o.v. het ingestelde target en werkt
    // daardoor voor elk target-niveau. De absolute BG-ondergrens is altijd 3.9 mmol.
    //
    // Vier eisen samen voorkomen false positives:
    // 1. meal CONFIRMED (niet op één artefact-cyclus)
    // 2. episode >= 5 min actief (artefact bereikt nooit 5 min CONFIRMED duur)
    // 3. deltaToTarget >= 2.0 + recentSlope >= 3.0 bij lage IOB (was >= 3.0 altijd).
    //    Reden verlaging: bevestigde stijging bij BG 7.8 (delta=2.28, recentSlope=10,
    //    iobRatio=0.04) werd ten onrechte geblokkeerd door ABSORPTION-suppress terwijl
    //    er geen werkelijk hypo-risico was. Extra veiligheidseis: iobRatio < 0.15.
    // 4. recentDelta5m >= 0.30 (meetbare snelle stijging, geen CGM-drift)
    val newMealOverride =
        mealSignal.state == MealState.CONFIRMED &&
            minutesSinceEpisodeStart >= 5 &&
            ctx.recentDelta5m >= 0.30 &&
            (ctx.deltaToTarget >= 3.0 ||
                (ctx.deltaToTarget >= 2.0 && ctx.recentSlope >= 3.0))

    // slowCarbOverride: doorbreekt absorptionWindow bij slow-carb stijging
    // (bier, kaas, dessert) waarbij UNCERTAIN voldoende is maar BG al hoog is.
    // Vereisten: BG >= 8.0 (echt te hoog), aanhoudende stijging >= 30 min,
    // lage IOB (geen hypo-risico), zowel 5m als langere trend positief.
    val slowCarbOverride =
        mealSignal.state in listOf(MealState.CONFIRMED, MealState.UNCERTAIN) &&
            minutesSinceEpisodeStart >= 30 &&
            ctx.input.bgNow >= 8.0 &&
            ctx.recentSlope >= 2.5 &&
            ctx.recentDelta5m >= 0.10 &&
            ctx.iobRatio < 0.20

    // v142: langdurig hoog zonder te dalen laat de absorption-suppress/lockout los (niet de
    // piek-IOB-rem en niet de tail/blip-regels). Alleen bij lage IOB-ratio en geen daling.
    val plateauOverride =
        highPlateauFracThisCycle >= HIGH_PLATEAU_ABSORPTION_RELEASE_FRAC &&
            ctx.iobRatio < HIGH_PLATEAU_MAX_IOB_RATIO &&
            ctx.recentSlope > -0.30

    // episode-like: ook zonder absorption kunnen we een top herkennen
    val episodeLike =
        mealSignal.state != MealState.NONE || peakEstimator.active || peak.state != PeakPredictionState.IDLE

// FAST-lane top/plateau: macro slope kan nog hoog zijn door historie, dus fast-lane is leidend
    val fastPlateau =
        ctx.recentSlope <= 0.20 &&
            kotlin.math.abs(ctx.recentDelta5m) <= 0.03

// "Top forming" pre-commit: voldoende IOB + (bijna) vlak → dan geen extra insulin pushen
    val preCommitTop =
        episodeLike && reliable &&
            ctx.iobRatio >= config.preCommitTopIobThreshold &&
            ctx.deltaToTarget >= 1.0 &&
            ctx.acceleration <= config.preCommitTopAccelMax &&
            fastPlateau


    // ── SensorBlip guard — 3-laags discriminator ─────────────────────────────────
    //
    // Laag 1 — Basisconditie (ongewijzigd):
    //   slowFalling (EWMA ≤ -0.30) EN fastRising (recentSlope ≥ 1.50)
    //   = twee tegenstrijdige signalen tegelijk → mogelijke blip.
    //
    // Laag 2 — Streak-limiet:
    //   Echte sensorblip: 1-2 cycli (5-10 min max).
    //   EWMA-naloop na echte stijging: tientallen cycli.
    //   Na streak > 2 → blipconditie opgeheven, echte stijging aangenomen.
    //   Maximale blokkade per event: 2 cycli = 10 minuten.
    //
    // Laag 3 — Stijgingsconsistentie:
    //   3 opeenvolgend positieve BG-delta's = echte stijging, nooit een blip.
    //   Een sensorblip geeft 1 hoge meting dan direct terugval.
    val slowFalling = ctx.slope <= -0.30
    val fastRising = (ctx.recentSlope >= 1.50) || (ctx.recentDelta5m >= 0.20)

    val blipBaseCondition =

        episodeLike && reliable &&
            ctx.deltaToTarget >= 1.0 &&
            ctx.iobRatio >= 0.25 &&
            slowFalling && fastRising

    // Laag 2: na 2 opeenvolgende blip-cycli beschouwen we het als echte stijging
    val streakExceeded = sensorBlipStreak > 2

    // Laag 3: 3 opeenvolgend stijgende BG-metingen = echte stijging
    val consistentRise = bgRising3Cycles

    val sensorBlip = blipBaseCondition && !streakExceeded && !consistentRise

    val risingAgainTail =
        ctx.recentSlope >= 0.35 ||
            ctx.recentDelta5m >= 0.08

    // 10/09/2026 (analyse gebruiker) — fastPlateau alleen (vlakke korte-
    // termijn-slope) kan niet onderscheiden "bg is echt over de top en zakt"
    // van "bg zit vast op een te hoog niveau zonder te dalen". Eis daarom ook
    // een daadwerkelijke daling t.o.v. het hoogste punt van deze episode
    // (peakEstimator.maxBgSeen) — zie kdoc bij TAIL_MIN_DECLINE_FROM_PEAK_MMOL.
    val declinedFromPeak =
        (peakEstimator.maxBgSeen - ctx.input.bgNow) >= TAIL_MIN_DECLINE_FROM_PEAK_MMOL

    val tailSuppress =
        episodeLike && reliable &&
            peak.riseSinceStart >= 1.0 &&
            ctx.deltaToTarget >= 1.0 &&
            ctx.iobRatio >= config.tailSuppressIobMin &&
            fastPlateau &&
            declinedFromPeak &&
            !risingAgainTail

    // ✅ GECONSOLIDEERD (30/06/2026): predictieve IOB-rem via computePeakBrake().
    // Vervangt de oude losse peakIobBrake-conditie (ctx.slope <= 0.50 vaste grens).
    val peakBrake = computePeakBrake(ctx, peak, config, prevRecentSlope, prevBrakeActive, prevRawDecel, prevRecentDelta5m, iobRatioForBrake)
    val peakIobBrake = peakBrake.reason != "NONE"   // soft of hard → telt als brake-signaal


    // Basale post-peak kenmerken
    val flattening = ctx.acceleration <= 0.05
    val notRising = ctx.slope < 0.60
    val highIob = ctx.iobRatio >= 0.55

    // 07/11/2026 (de gebruiker, 20:57-21:12: BG 15,3, IOB-ratio 0,3, dosis 0): de absorption-suppress
    // wordt gradueel losgelaten bij hoge BG met weinig IOB en een niet-dalende BG. Zie
    // AbsorptionSuppressRelease. Vanaf OPEN_AT gaat ze ook voor de andere onderdelen uit; daaronder
    // schaalt de dosis glijdend (zie de aanroep bij "9a").
    val absorptionRelease = AbsorptionSuppressRelease.calculate(ctx.deltaToTarget, ctx.iobRatio, ctx.recentDelta5m)

    // SUPPRESS: mild, alleen tijdens absorption
    val suppress =
        reliable && (
            // bestaande post-commit suppress — niet bij bewezen nieuwe maaltijdstijging
            (inAbsorption && !newMealOverride && !slowCarbOverride && !plateauOverride &&
                absorptionRelease < AbsorptionSuppressRelease.OPEN_AT &&
                (ctx.slope <= config.peakSlopeThreshold || ctx.acceleration <= config.peakAccelThreshold)
                )
                // bestaande pre-commit top/plateau suppress
                || preCommitTop
                // ✅ NIEUW
                || tailSuppress
                // ✅ NIEUW
                || sensorBlip
                // ✅ NIEUW: predictieve IOB-rem vóór formele piek-detectie
                || peakIobBrake
            )

    // LOCKOUT: hard, ook tijdens absorption
    val dynamicIobThreshold =
        (0.30 + 0.07 * ctx.deltaToTarget).coerceIn(0.30, 0.70)
    val lockout =
        reliable && (
            (inAbsorption && !newMealOverride && !slowCarbOverride && !plateauOverride &&
                ((ctx.slope <= config.peakSlopeThreshold) || (ctx.acceleration <= config.peakAccelThreshold)) &&
                (ctx.iobRatio >= dynamicIobThreshold)
                )
                || (preCommitTop && ctx.iobRatio >= 0.55)
                // ✅ NIEUW: bij sensorBlip liever hard stoppen met pushen
                || sensorBlip
                // HERZIEN (19/09/2026, de gebruiker — expliciete, herhaalde eis):
                // "vlak voor de piek of op de piek moet de insuline nul of
                // nagenoeg nul worden". peakBrake.hardBrake HERSTELD als
                // daadwerkelijke lockout (was tijdelijk verwijderd, zie de nu
                // VERWORPEN kdoc's hierboven bij DEEP_BRAKE_MAX_REDUCTION/
                // declinedFromPeak) — nagerekend tegen het 18/9 19:09-20:04-
                // incident: met fullBrakeIobRatio=0,60 (hierboven al aangescherpt)
                // en PEAK_BRAKE_ACCEL_RELIEF_MAX=0,7 komt dit voor alle 8
                // cycli in dat venster weer exact op 0,00U uit — identiek aan de
                // oorspronkelijke v120c-hardBrake, inclusief het 20:04-moment
                // (declinedFromPeak dwingt daar deepBrakeFrac alsnog naar 1,0).
                // Het "continu i.p.v. hard aan/uit"-principe blijft wél gelden
                // voor de MILDERE regio (onder lockoutThreshold, of bij sterk
                // bewijs van nog onmiskenbaar doorzettende versnelling via
                // accelConfidence — zie kdoc 06/08/2026 bij computePeakBrake()
                // voor de reden dat die vrijwaring bestaat) — daar blijft
                // softBrakeFactor de vloeiende, geleidelijke reductie geven.
                // Vlak voor/op de piek zelf (hoge iobRatio, geen onmiskenbaar
                // bewijs van doorzettende versnelling meer, of BG al gedaald
                // vanaf zijn eigen top) gaat de dosis weer daadwerkelijk naar 0.
                || peakBrake.hardBrake
            )


    // COMMIT BLOCK: voorkomen van “commit na omkeer”
    val commitBlocked =
        reliable && (
            (ctx.acceleration < -0.05 && ctx.iobRatio >= config.commitBlockIobThreshold)
                || (preCommitTop && ctx.iobRatio >= config.commitBlockIobThreshold)
                // ✅ NIEUW
                || sensorBlip
            )


    val commitFactor =
        if (!episodeLike) 1.0
        else if (!(highIob && flattening && notRising && reliable)) 1.0
        else {
            val iobSeverity = smooth01((ctx.iobRatio - 0.55) / 0.35)
            val accelSeverity = smooth01((0.05 - ctx.acceleration) / 0.15)
            val slopeSeverity = smooth01((0.60 - ctx.slope) / 0.80)
            val severity = (0.45 * iobSeverity + 0.35 * accelSeverity + 0.20 * slopeSeverity).coerceIn(0.0, 1.0)
            (1.0 - 0.65 * severity).coerceIn(0.35, 1.0)
        }

    // NO-STASH window: als je al in post-peak afvlak zit, niet nog extra potjes maken
    val noStash =
        highIob && flattening && reliable && fastPlateau

    val reason =
        "POSTPEAK: suppress=$suppress lockout=$lockout commitBlocked=$commitBlocked " +
            "commitFactor=${"%.2f".format(commitFactor)} noStash=$noStash sensorBlip=$sensorBlip " +
            "iobR=${"%.2f".format(ctx.iobRatio)} slope=${"%.2f".format(ctx.slope)} accel=${"%.2f".format(ctx.acceleration)} " +
            "rSlope=${"%.2f".format(ctx.recentSlope)} rΔ5m=${"%.2f".format(ctx.recentDelta5m)}"

    val suppressReason = when {
        !suppress -> "NONE"
        peakIobBrake -> "PEAK_IOB_BRAKE"
        sensorBlip -> "SENSOR_BLIP"
        tailSuppress -> "TAIL"
        preCommitTop -> "PRE_COMMIT_TOP"
        else -> "ABSORPTION"
    }

    val lockoutReason = when {
        !lockout -> "NONE"
        // HERZIEN (19/09/2026, de gebruiker): peakBrake.hardBrake is hersteld
        // als daadwerkelijke lockout-oorzaak (zie hierboven) — daarom hier ook
        // weer expliciet gelabeld, VÓÓR sensorBlip/preCommitTop/ABSORPTION.
        // BUGFIX tegelijk meegenomen (al eerder deze sessie gevonden, nog niet
        // gefixt): de oude versie van dit label eiste ctx.iobRatio>=0.70,
        // terwijl hardBrake zelf al vanaf lockoutThreshold (0,55) kan afgaan —
        // bij iobRatio 0,55-0,70 viel de ECHTE oorzaak (hardBrake) dus altijd
        // door naar de misleidende "ABSORPTION"-catch-all hieronder. Nu direct
        // op peakBrake.hardBrake zelf gecontroleerd, niet op een aparte
        // iobRatio-drempel die niet bij de daadwerkelijke trigger past.
        peakBrake.hardBrake -> "PEAK_IOB_BRAKE_HIGH"
        sensorBlip -> "SENSOR_BLIP"
        preCommitTop && ctx.iobRatio >= 0.55 -> "PRE_COMMIT_TOP"
        else -> "ABSORPTION"
    }

    val commitBlockReason = when {
        !commitBlocked -> "NONE"
        sensorBlip -> "SENSOR_BLIP"
        preCommitTop && ctx.iobRatio >= 0.45 -> "PRE_COMMIT_TOP"
        else -> "DECEL_HIGH_IOB"
    }

    return PostPeakSummary(
        suppress = suppress,
        lockout = lockout,
        commitBlocked = commitBlocked,
        commitFactor = commitFactor,
        noStash = noStash,
        sensorBlip = sensorBlip,
        reason = reason,
        suppressReason = suppressReason,
        lockoutReason = lockoutReason,
        commitBlockReason = commitBlockReason,
        peakBrake = peakBrake,
        absorptionRelease = absorptionRelease
    )

}


private fun trajectoryDampingFactor(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    bgZone: BgZone,
    config: FCLvNextConfig,
    peak: PeakEstimate,
    suppressForPeak: Boolean            // ✅ NIEUW
): Double {



    // Betrouwbaarheid
    if (ctx.consistency < config.minConsistency) return 1.0

    val delta = ctx.deltaToTarget        // mmol boven target
    val iobR  = ctx.iobRatio             // 0.. ~1+
    val slope = ctx.slope                // mmol/L/h
    val accel = ctx.acceleration         // mmol/L/h^2


    // 1) BG/delta: hoe hoger boven target, hoe minder remming
    //    delta=0 -> 0, delta>=6 -> 1
    val deltaScore = smooth01((delta - 0.0) / 6.0)

    // 2) IOB: hoe hoger, hoe meer remming
    //    iob<=0.35 -> ~0 rem, iob>=0.85 -> ~1 rem
    val iobPenalty = smooth01((iobR - 0.35) / (0.85 - 0.35))

    // 3) Slope: dalend/flat geeft remming, stijgend haalt remming weg
    //    slope<=-0.6 -> 1 rem, slope>=+1.0 -> 0 rem
    val slopePenalty = when (bgZone) {
        BgZone.EXTREME, BgZone.HIGH ->
            1.0 - smooth01((slope - (-0.8)) / (1.2 - (-0.8)))

        BgZone.MID ->
            1.0 - smooth01((slope - (-0.6)) / (1.0 - (-0.6)))

        BgZone.IN_RANGE, BgZone.LOW ->
            1.0 - smooth01((slope - (-0.2)) / (0.6 - (-0.2)))
    }

    // 4) Accel: negatief (afremmen/omkeren) geeft remming
    //    accel<=-0.10 -> 1 rem, accel>=+0.15 -> 0 rem
    val accelPenalty = when (bgZone) {
        BgZone.EXTREME, BgZone.HIGH ->
            1.0 - smooth01((accel - (-0.15)) / (0.20 - (-0.15)))

        BgZone.MID ->
            1.0 - smooth01((accel - (-0.10)) / (0.15 - (-0.10)))

        BgZone.IN_RANGE, BgZone.LOW ->
            1.0 - smooth01((accel - (-0.02)) / (0.08 - (-0.02)))
    }

    // 5) Meal: als we in meal staan, minder streng (want stijging kan “legit” zijn)
    val baseMealRelax = when (mealSignal.state) {
        MealState.NONE -> 1.0
        MealState.UNCERTAIN -> 0.75
        MealState.CONFIRMED -> 0.55
    }

// ✅ NIEUW: na (post-)peak/afremmen géén “relax” — juist strenger remmen
    val mealRelax =
        if (suppressForPeak || ctx.slope <= 0.0 || ctx.acceleration < 0.0) 1.0
        else baseMealRelax


    // Combineer:
    // - Penalties versterken elkaar
    // - deltaScore werkt “tegen” penalties in (hoge delta laat meer toe)
    val combinedPenalty =
        (0.20 * iobPenalty + 0.45 * slopePenalty + 0.35 * accelPenalty)
            .coerceIn(0.0, 1.0)

    // Baseline factor: 1 - penalty
    var factor = (1.0 - combinedPenalty).coerceIn(0.0, 1.0)

    // Delta laat factor weer oplopen (bij hoge delta minder rem)
    // deltaScore=0 -> geen uplift, deltaScore=1 -> uplift tot +0.35
    factor = (factor + 0.35 * deltaScore).coerceIn(0.0, 1.0)

    // Meal relax (vermindert penalties) -> factor omhoog
    factor = (factor / mealRelax).coerceAtMost(1.0)

    // Extra bescherming: hoge IOB + geen meal + geen echte stijging → factor sterk omlaag
    if (!isMacroRising(ctx, peak, config) &&
        mealSignal.state == MealState.NONE &&
        ctx.iobRatio >= 0.65 &&
        ctx.slope < 0.8
    ) {
        factor *= 0.25
    }


    // 🔒 LOW-BG HARD CLAMP
    if (bgZone == BgZone.LOW && ctx.slope <= 0.0) {
        return 0.0
    }

    return factor
}

private fun isEarlyProtectionActive(
    earlyStage: Int,
    ctx: FCLvNextContext,
    peak: PeakEstimate
): Boolean {

    if (earlyStage <= 0) return false

    // ❗ ZODRA AFREM MEN BEGINT → early protection UIT
    if (ctx.acceleration < 0.0) return false

    if (peak.state == PeakPredictionState.CONFIRMED) return false

    return true
}

private fun maybeResetEarlyOnDecel(
    ctx: FCLvNextContext,
    peak: PeakEstimate,
    now: DateTime,
    status: StringBuilder
): Boolean {

    // alleen zinvol als early al “aan” stond
    if (earlyDose.stage <= 0) return false

// ─────────────────────────────────────────────
// 🧠 Momentum fade detection (agressiever lerend)
// ─────────────────────────────────────────────

    val classicalDecel =
        (ctx.acceleration <= EARLY_RESET_ACCEL) ||
            (ctx.slope <= EARLY_RESET_SLOPE && ctx.recentSlope <= 0.0)


// Nieuwe, gevoeligere momentum detectie
    val momentumFade =
        ctx.acceleration <= 0.0 &&                  // versnelling weg
            ctx.recentDelta5m <= -0.02 &&                 // 5m delta niet meer positief
            ctx.iobRatio >= (0.30 + 0.05 * smooth01(ctx.deltaToTarget / 4.0)) &&     // al insuline aan boord
            ctx.deltaToTarget >= 0.8 &&                 // nog duidelijk boven target
            peak.state != PeakPredictionState.CONFIRMED // niet al in peak-lock

    val decel = classicalDecel || momentumFade


    if (!decel) return false

    // reset state + voorkom follow-up “impulse” gedrag
    earlyDose = EarlyDoseContext()
    earlyConfirmDone = false
    sensorBlipStreakCount = 0
    explosiveRiseBoostCycles = 0
    recentBgHistory.clear()
    recentCurveFitR2History.clear()
    recentCurveFitR2HistorySkipNext = true
    peakBrakeWasActiveLastCycle = false
    prevRawDecelForBrake = false

    status.append(
        "EARLY RESET (deceleration): " +
            "slope=${"%.2f".format(ctx.slope)} accel=${"%.2f".format(ctx.acceleration)} " +
            "peakState=${peak.state}\n"
    )
    return true
}


private fun updateDowntrendGate(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    peak: PeakEstimate,
    config: FCLvNextConfig
): DowntrendGate {

    // --- Drempels (startwaarden; later eventueel in config) ---
    val minCons = 0.45

    // “echte daling ingezet” → LOCKED na confirm cycles
    val lockSlopeHr = -0.60           // mmol/L/h
    val lockDelta5m = -0.20           // mmol/5m
    val lockConfirmCycles = 2

    // “plateau” → unlock (hysterese)
    val plateauSlopeAbs = 0.15        // |mmol/L/h|
    val plateauDelta5mAbs = 0.05      // |mmol/5m|
    val plateauConfirmCycles = 2

    // 26/09/2026 (de gebruiker — analyse nacht 20/21-9 en 25/26-9 uit CSV-log 607307):
    // fallingHard/plateau kijken alleen of de daling/vlakte-drempel triviaal wordt
    // overschreden, niet hoeveel de Bg nog boven target ligt. Bij een nacht met
    // aanhoudend hoge Bg (bv. 9-11 mmol/L, ver boven target) sloeg de gate daardoor
    // meermaals dicht op een ruis-niveau dip in recentSlope/recentDelta5m, terwijl de
    // Bg zelf nog altijd (ver) boven target stond — dosering werd dan voor niets naar
    // 0 gezet. Backtest (Python-reimplementatie van deze state machine, 7 nachten uit
    // log 607307) bevestigt: onder 1.5 mmol/L overschot verandert er NIETS (4 controle-
    // nachten 19/20, 21/22, 22/23, 24/25-9: exact evenveel genulde cycli als voorheen),
    // en over de hele week (1944 cycli) zijn er 0 cycli waar deze aanpassing MEER nult
    // dan voorheen. Van de 78 cycli die nu niet meer onterecht genuld worden, heeft
    // GEEN ENKELE bg<7.0 mmol/L — het effect blijft dus uitsluitend beperkt tot
    // cycli die al duidelijk te hoog staan. lockConfirmCycles loopt lineair op tot
    // +3 (dus tot 5 i.p.v. 2 bevestigde cycli om te LOCKEN) en plateauConfirmCycles
    // loopt lineair af tot -1 (dus tot 1 i.p.v. 2 bevestigde cycli om te UNLOCKEN),
    // tussen 1.5 en 4.5 mmol/L overschot: bij een duidelijk te hoge Bg moet de gate
    // dus meer bewijs hebben om te sluiten, en minder bewijs om weer open te gaan.
    val downtrendDeltaLow = 1.5
    val downtrendDeltaHigh = 4.5
    val downtrendDeltaFactor =
        ((ctx.deltaToTarget - downtrendDeltaLow) / (downtrendDeltaHigh - downtrendDeltaLow)).coerceIn(0.0, 1.0)
    val effectiveLockConfirmCycles = lockConfirmCycles + (downtrendDeltaFactor * 3).roundToInt()
    val effectivePlateauConfirmCycles =
        (plateauConfirmCycles - (downtrendDeltaFactor * 1).roundToInt()).coerceAtLeast(1)

    // 29/09/2026 (de gebruiker — analyse nacht 27/9 uit CSV-log 607307, ontbijt-
    // voorstel): “dipje” → pauze (1 cycle) gebruikte tot nu toe een VASTE drempel
    // (-0,25 mmol/u / -0,10 mmol/5min), ongeacht hoe ver de Bg al boven target
    // stond. Bij een nacht die al duidelijk te hoog hing (bijv. 9-11 mmol/L) werd
    // een kleine nachtdosis daardoor herhaaldelijk op 0 gezet door pure ruis in
    // recentSlope/recentDelta5m rond een in werkelijkheid stabiel-hoog plateau —
    // dezelfde soort ruis die downtrendDeltaFactor hierboven al (voor de LOCK/
    // UNLOCK-confirm-cycli) verzacht. Zelfde downtrendDeltaFactor hier hergebruikt:
    // bij <=1,5 mmol overschot blijft de pauze-drempel exact zoals voorheen
    // (-0,25/-0,10, dicht bij target dus onveranderd voorzichtig), oplopend tot
    // -0,60/-0,20 (net zo streng als een echte LOCK) bij 4,5+ mmol overschot.
    // Backtest (volledige week 607307): 25 van de 158 nacht-pauzes vervallen,
    // geconcentreerd op de nachten die al duidelijk te hoog stonden (23,24,25,
    // 26,28-9) — op de rustige nachten (22,27-9, overschot steeds <=1,5 mmol)
    // verandert er niets.
    val pauseSlopeHr = -0.25 - downtrendDeltaFactor * 0.35   // mmol/L/h: -0,25 .. -0,60
    val pauseDelta5m = -0.10 - downtrendDeltaFactor * 0.10   // mmol/5m:  -0,10 .. -0,20

    val reliable = ctx.consistency >= minCons

    // We baseren daling op fast lane:
    val fallingHard = reliable &&
        (ctx.recentSlope <= lockSlopeHr || ctx.recentDelta5m <= lockDelta5m) &&
        ctx.deltaToTarget > 0.3 // vermijd lock rond target door mini-ruis

    val macroRising =
        ctx.slope >= 0.6 &&
            ctx.deltaToTarget >= 1.0 &&
            ctx.consistency >= config.episodeMinConsistency

    val fallingSoft =
        reliable &&
            !macroRising &&
            (ctx.recentSlope <= pauseSlopeHr || ctx.recentDelta5m <= pauseDelta5m) &&
            ctx.deltaToTarget > 0.3

    val plateau = reliable &&
        kotlin.math.abs(ctx.recentSlope) <= plateauSlopeAbs &&
        kotlin.math.abs(ctx.recentDelta5m) <= plateauDelta5mAbs

    val risingAgain = reliable && (ctx.recentSlope >= 0.20 || ctx.recentDelta5m >= 0.06)

    // --- state machine ---
    when (downtrendLock) {

        DowntrendLock.OFF -> {
            if (fallingHard) {
                downtrendConfirm++
                if (downtrendConfirm >= effectiveLockConfirmCycles) {
                    downtrendLock = DowntrendLock.LOCKED
                    plateauConfirm = 0
                    return DowntrendGate(
                        pauseThisCycle = false,
                        locked = true,
                        reason = "DOWNTREND LOCKED: recentSlope=${"%.2f".format(ctx.recentSlope)} recentΔ5m=${"%.2f".format(ctx.recentDelta5m)}"
                    )
                }
            } else {
                downtrendConfirm = 0
            }

            // dipje: pauze 1 cycle, maar geen lock
            if (fallingSoft) {
                return DowntrendGate(
                    pauseThisCycle = true,
                    locked = false,
                    reason = "DOWNTREND PAUSE: recentSlope=${"%.2f".format(ctx.recentSlope)} recentΔ5m=${"%.2f".format(ctx.recentDelta5m)}"
                )
            }

            return DowntrendGate(false, false, "DOWNTREND OFF")
        }

        DowntrendLock.LOCKED -> {

            // unlock pas bij plateau OF duidelijke hernieuwde stijging
            if (risingAgain) {
                downtrendLock = DowntrendLock.OFF
                downtrendConfirm = 0
                plateauConfirm = 0
                return DowntrendGate(false, false, "DOWNTREND UNLOCK (rising again)")
            }

            if (plateau) {
                plateauConfirm++
                if (plateauConfirm >= effectivePlateauConfirmCycles) {
                    downtrendLock = DowntrendLock.OFF
                    downtrendConfirm = 0
                    plateauConfirm = 0
                    return DowntrendGate(false, false, "DOWNTREND UNLOCK (plateau)")
                }
            } else {
                plateauConfirm = 0
            }

            return DowntrendGate(
                pauseThisCycle = false,
                locked = true,
                reason = "DOWNTREND LOCKED (holding)"
            )
        }
    }
}




private fun shouldHardBlockTrajectory(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    earlyStage: Int,
    peak: PeakEstimate,
    now: DateTime,
    config: FCLvNextConfig
): Boolean {

    // 07/11/2026: de harde "absorption"-regel (omkeer + IOB >= 0,35 in het absorptievenster -> dosis 0)
    // is vervangen door een glijdend gewicht, zie AbsorptionBlockWeight en de aanroep in getAdvice.
    // early bescherming alleen zolang we nog niet afremmen / piek hebben
    if (isEarlyProtectionActive(earlyStage, ctx, peak)) return false

    // nooit hard block bij meal
    if (mealSignal.state != MealState.NONE) return false

    if (earlyStage > 0) return false

    val highIob = ctx.iobRatio >= config.trajectoryHighIobThreshold
    val notReallyRising = ctx.slope < 0.6
    val decelerating = ctx.acceleration <= -0.05
    val reliable = ctx.consistency >= 0.5

    return highIob && notReallyRising && decelerating && reliable
}

private fun shouldBlockMicroCorrections(
    ctx: FCLvNextContext,
    mealSignal: MealSignal,
    peakCategory: PeakCategory,
    earlyStage: Int,
    peak: PeakEstimate,
    config: FCLvNextConfig
): Boolean {

    if (isEarlyProtectionActive(earlyStage, ctx, peak)) return false


    // Alleen voor "geen-meal" correcties
    if (mealSignal.state != MealState.NONE) return false

    // Als het echt een meal/high episode is, niet blokkeren
    if (peakCategory >= PeakCategory.MEAL) return false

    val fallingOrFlat =
        ctx.slope <= config.correctionHoldSlopeMax &&   // bv <= -0.20
            ctx.acceleration <= config.correctionHoldAccelMax && // bv <= 0.05
            ctx.consistency >= config.minConsistency

    // Als BG nog maar weinig boven target zit -> zeker wachten
    val notFarAboveTarget =
        ctx.deltaToTarget <= config.correctionHoldDeltaMax  // bv <= 1.5

    return fallingOrFlat && notFarAboveTarget
}

/**
 * Re-entry: tweede gang / dessert.
 * Alleen toestaan als:
 * - genoeg tijd sinds commit
 * - én duidelijke nieuwe stijging (slope/accel/delta)
 * - én reentry cooldown gerespecteerd
 */
private fun isReentrySignal(
    ctx: FCLvNextContext,
    now: DateTime,
    config: FCLvNextConfig
): Boolean {
    // 15/08/2026 — zie kdoc bij commitUrgency()/COMMIT_URGENCY_DELTA_LOW
    // hierboven. Hoe verder bgNow al boven target zit, hoe minder streng de
    // eisen hieronder — geleidelijk, geen harde knip, en automatisch
    // target-relatief (deltaToTarget, geen vaste BG-waarde).
    val urgency = commitUrgency(ctx.deltaToTarget)

    val effectiveMinMinutesSinceCommit = lerp(
        config.reentryMinMinutesSinceCommit.toDouble(),
        REENTRY_MIN_MINUTES_SINCE_COMMIT_FLOOR.toDouble(),
        urgency
    )
    val sinceCommit = minutesSince(lastCommitAt, now)
    if (sinceCommit < effectiveMinMinutesSinceCommit) return false

    val sinceReentry = minutesSince(lastReentryCommitAt, now)
    if (sinceReentry < config.reentryCooldownMinutes) return false

    val effectiveSlopeMin = lerp(config.reentrySlopeMin, REENTRY_SLOPE_MIN_FLOOR, urgency)
    val effectiveAccelMin = lerp(config.reentryAccelMin, REENTRY_ACCEL_MIN_FLOOR, urgency)

    val rising = ctx.slope >= effectiveSlopeMin
    val accelerating = ctx.acceleration >= effectiveAccelMin
    val aboveTarget = ctx.deltaToTarget >= config.reentryDeltaMin
    val reliable = ctx.consistency >= config.minConsistency

    return reliable && aboveTarget && rising && accelerating
}






class FCLvNext(
    private val preferences: Preferences,
    private val iobCobCalculator: IobCobCalculator,
    private val profileFunction: ProfileFunction,
    private val context: android.content.Context,
    private val cycleLogRepository: app.aaps.plugins.aps.openAPSFCL.vnext.database.FCLCycleLogRepository
) {

    /**
     * Callback die wordt aangeroepen bij elke nieuwe episodestart.
     * Geregistreerd door DetermineBasalFCL zodat FCLvNext zelf geen
     * dependency op PersistenceLayer nodig heeft.
     * Gebruik: onEpisodeStarted = { params -> FclActivityLogger.logEpisodeStart(...) }
     * (02/07/2026, de gebruiker — activiteitslogger fase 1)
     */
    var onEpisodeStarted: ((episodeId: Long, bgMmol: Double, targetMmol: Double,
                            iobRatio: Double, iobAbsU: Double, isNight: Boolean,
                            externalBolusU: Double) -> Unit)? = null

    // ── Code-versie voor CSV/Room-diagnose (16/07/2026) ───────────────
    // BELANGRIJK — BIJWERKEN BIJ ELKE INHOUDELIJKE WIJZIGING aan dit bestand
    // (of een ander bestand dat dosering beïnvloedt). Aanleiding: herhaalde
    // onzekerheid tijdens analyse welke versie van de code een bepaalde CSV/
    // Room-rij daadwerkelijk heeft geproduceerd (zip-tijdstempels/md5's als
    // enige aanwijzing). Dit is iets ANDERS dan schemaVersion verderop in de
    // Room-laag: schemaVersion volgt de KOLOM-lay-out van CSV/Room, deze
    // constante volgt de DOSIS-LOGICA.
    // 19/07/2026: formaat aangepast op verzoek — voortaan
    // "vNN-jjjj-mm-dd-uumm" (aanmaaktijdstip, geen omschrijving; die van
    // eerdere versies raakten toch achter). Alleen als het écht relevant
    // is een korte omschrijving toevoegen.
    // 21/12/2026: komt uit Versions.appVersion via GeneratedFclVersion. De versie staat nog maar op een
    // plaats: buildSrc/src/main/kotlin/Versions.kt. Een letter achter het nummer (v175a) markeert een private
    // build en komt hier wel in, zodat de CSV laat zien welke build een rij schreef.
    private val FCL_CODE_VERSION = "v" + GeneratedFclVersion.FCL_VERSION + "-v12"

    // ── Restart-detectie (16/07/2026) ─────────────────────────────────
    // true op precies de EERSTE cyclus na het (her)starten van dit class-
    // instance — dus na elke bewuste code-deploy én na elke onvrijwillige
    // OS-herstart. Aanleiding: de 14/07 20:07- en 15/07 19:42-incidenten,
    // waar een herstart de taper-clamp-status (episodeCommitCount/
    // episodePeakCommitU, zie EPISODE_PREFS-analoog verderop) liet resetten
    // en dit pas achteraf uit gaten/tellersprongen in de CSV was af te leiden.
    // Nu direct zichtbaar via appRestartThisCycle in de CSV/Room-rij.
    private var isFirstCycleSinceInit: Boolean = true

    // ── Episode-teller (04/07/2026) ──────────────────────────────────
    // Was: private var mealEpisodeCounter: Long = 0
    // Probleem: elke AAPS-herstart reset de teller → duplicate episode_ids
    // in de ActivityLogger → koppeling aan LearnerLog onmogelijk.
    // Fix: teller wordt persistent opgeslagen in SharedPreferences en
    // opgehaald bij initialisatie. Elke herstart gaat verder waar hij gebleven was.
    private val EPISODE_PREFS = "fcl_episode_counter"
    private val EPISODE_KEY   = "meal_episode_counter"

    // ── Vroege-signalering-drempel voor WATCHING (01/09/2026) ─────────
    // Backtest (510 historische maaltijd-episodes, /tmp/bt3/peak_threshold.py):
    // de overstap IDLE->WATCHING in de peak-estimator (hieronder, bij
    // "PEAK STATE TRANSITIONS") was hardcoded vast op predictedPeak>=9,0 mmol.
    // Dit bleek de grootste enkele bottleneck (~43% van alle WFF-trigger-
    // episodes) voor hoe laat WatchingFrontload uberhaupt in aanmerking kan
    // komen — los van REF_WMD/REF_WFF, die pas ERNA meespelen.
    //
    // Verlagen heeft twee, qua risico verschillende effecten:
    //  - bij episodes die toch al >=9,0 zouden bereiken: puur eerder
    //    WATCHING-eligible (mediaan ~10-15 min eerder bij 8,0/7,5) — zelfde
    //    maaltijden, alleen eerdere timing.
    //  - bij episodes die de 9,0 nooit bereiken: een NIEUWE groep matige
    //    maaltijden (gem. piek ~8,3-8,5 mmol) komt voor het eerst in
    //    aanmerking. Die groep had in de bestaande data al een hogere
    //    hypo-rate (~12%) dan de groep die ook bij een lagere drempel nooit
    //    eligible wordt (~11%) — vergelijkbaar met de groep die nu al bij
    //    9,0 eligible is (~13%). Geen counterfactual-dosisdata beschikbaar
    //    (open-loop virtuele sensor toont alleen mechanisme, niet BG-effect
    //    van eerdere dosering) — vandaar bewust een smalle, door de
    //    gebruiker zelf te bedienen schuif i.p.v. een vaste nieuwe default.
    //
    // MIN/MAX zijn de grenzen van wat daadwerkelijk is teruggerekend; de
    // schuif op het tabblad Experimenteel (VroegeInsulineKaarten.kt) kan niet buiten dit
    // bereik komen. Default = huidige (ongewijzigde) 9,0 — een schone start
    // verandert dus niets totdat de gebruiker bewust verlaagt.
    // 8/11/2026: the setting is now a strength (0 to 150 percent, 0 = 9,0 as before). The threshold drops
    // 1,0 mmol/L per 100 percent, never below 7,5 (see EarlyExperimentWeights).
    private fun getWatchingPeakStartThreshold(consistency: Double): Double =
        EarlyExperimentWeights.peakStartThreshold(earlyAlertStrength(consistency))

    /** 3/12/2026: the fixed strength of EARLY_ALERT moves a little with the trend reliability. See [DynamicStrength]. */
    private fun earlyAlertStrength(consistency: Double): Double =
        DynamicStrength.around(ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.EARLY_ALERT), consistency)

    /**
     * 3/12/2026: the strength of COVER_DECAY moves a little with the trend reliability. See [DynamicStrength].
     * 21/12/2026: as a share of the setting, not as a fixed amount, now that the strength is a slider again.
     */
    private fun coverDecayStrength(consistency: Double): Double =
        DynamicStrength.aroundRelative(ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.COVER_DECAY), consistency)

    // ── AIGF-instellingen (14/07/2026) ────────────────────────────────
    // Bewust EIGEN, niet-expert SharedPreferences-bestand: de AIGF-instellingen horen thuis in de
    // gewone "🚶 Activiteit"-tab in Settings, niet achter de expert-modus
    // (zie FCLSettingsScreen.kt). Raw SharedPreferences i.p.v. een officiële
    // AAPS-Preferences DoubleKey/StringKey — deze plugin heeft geen toegang
    // om nieuwe entries aan de AAPS-core keys-lijst toe te voegen.
    private val AIGF_PREFS = "fcl_activity_sensitivity_settings"
    private val AIGF_ACTIVE_KEY = "aigf_active"
    private val AIGF_MIN_PCT_KEY = "aigf_min_pct"
    private val AIGF_MAX_PCT_KEY = "aigf_max_pct"
    private val AIGF_DEFAULT_MIN_PCT = 95.0f
    private val AIGF_DEFAULT_MAX_PCT = 105.0f

    private fun isAigfActive(): Boolean =
        context.getSharedPreferences(AIGF_PREFS, android.content.Context.MODE_PRIVATE)
            .getBoolean(AIGF_ACTIVE_KEY, false)

    private fun getAigfMinPct(): Double =
        context.getSharedPreferences(AIGF_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(AIGF_MIN_PCT_KEY, AIGF_DEFAULT_MIN_PCT).toDouble()

    private fun getAigfMaxPct(): Double =
        context.getSharedPreferences(AIGF_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(AIGF_MAX_PCT_KEY, AIGF_DEFAULT_MAX_PCT).toDouble()

    // ── AIGF: vloeiende overgang, component A (14/07/2026, de gebruiker — na live-
    // observatie dat een ruwe, direct-berekende AIGF van cyclus op cyclus
    // fors kan springen). lastSmoothedAigfAPct is de daadwerkelijk GEBRUIKTE
    // waarde van component A (vorige dag/naijling — continu, stuurt de
    // afterload-reductie aan); die beweegt maximaal AIGF_MAX_STEP_PER_CYCLE_PCT
    // procentpunt per cyclus richting de nieuw berekende waarde. Bij ~5
    // min/cyclus is dat ongeveer 24 procentpunt/uur.
    // Bewust in-memory (niet gepersisteerd): bij een herstart is 100 (neutraal)
    // een veilig startpunt.
    //
    // 16/08/2026 — HERONTWERP component B: was tot nu toe precies
    // éénmaal per maaltijd-episode berekend en daarna de rest van de episode
    // bevroren (bij het bereiken van AIGF_B_FREEZE_THRESHOLD_FRAC van
    // maxSMB). Doorgerekend tegen de volledige historie (129 episodes,
    // 27/7-15/8): gemiddeld 2-3 commits (mediaan 2), goed voor gemiddeld
    // 37-41% van de totale episode-dosis (mediaan 19-24%), gingen de deur
    // uit VOORDAT er ooit een AIGF-B-waarde bestond — en bij 22-24% van alle
    // episodes werd de drempel nooit gehaald, dus daar had AIGF-B de HELE
    // episode geen effect. Fysiologisch klopt het bevriezen bovendien niet
    // goed: hoe effectief een specifieke eenheid insuline werkt hangt af van
    // de sensitiviteitstoestand OP HET MOMENT van die commit, niet van een
    // momentopname bij de allereerste hap — bij een lange episode (bijv. de
    // pizza-episode, meerdere golven over uren) verdient een latere commit
    // zijn eigen, actuele inschatting.
    //
    // Nieuw: component B krijgt nu DEZELFDE continue gladstrijking als
    // component A (eigen stapgrootte, AIGF_B_MAX_STEP_PER_CYCLE_PCT) en
    // wordt elke cyclus opnieuw berekend — niet meer gebonden aan een
    // maaltijd-episode (episodeAigfBPct/episodeAigfBResult/
    // episodeAigfBWakeOverlapFrac hieronder zijn dus, ondanks de naam, geen
    // "per-episode"-state meer maar gewoon de laatst berekende/gladgestreken
    // waarde — namen bewust ongewijzigd gelaten om de bestaande status-/
    // logging-code hieronder ongemoeid te laten). computeComponentB() zelf
    // (FclActivitySensitivity.kt) en de onderliggende input.activityCal4h
    // waren toch al elke cyclus vers beschikbaar (zie DetermineBasalFCL.kt)
    // — alleen de TOEPASSING in FCLvNext.kt wachtte tot nu toe onnodig op
    // een dosis-drempel.
    //
    // Het wegschrijven naar de 7-daagse baseline-HISTORIE (record()/save(),
    // verderop bij AIGF_B_FREEZE_THRESHOLD_FRAC) blijft WEL gated op die
    // drempel — dat blijft een zinvol, apart doel (voorkomen dat elke
    // kleine correctie als "maaltijd" in de baseline terechtkomt), los van
    // de live TOEPASSING hier.
    private val AIGF_MAX_STEP_PER_CYCLE_PCT = 2.0
    private val AIGF_B_MAX_STEP_PER_CYCLE_PCT = 2.0
    private var lastSmoothedAigfAPct: Double = 100.0
    private var lastSmoothedAigfBPct: Double = 100.0

    // Laatst berekende/gladgestreken component-B-waarde — zie HERONTWERP-kdoc
    // hierboven (16/08/2026). NIET meer gereset op episode-grenzen (verwijderd
    // bij de 4 reset-plekken verderop): component B is nu net als component A
    // een doorlopend signaal, geen per-maaltijd-momentopname meer.
    private var episodeAigfBPct: Double = 100.0
    private var episodeAigfBResult: FclActivitySensitivity.AigfResult? = null
    private var episodeAigfBWakeOverlapFrac: Double = 0.0
    // episodeAigfBFrozen behoudt zijn ORIGINELE doel: gate op het wegschrijven
    // van één historie-sample per episode (zie AIGF_B_FREEZE_THRESHOLD_FRAC
    // verderop) — dat blijft bewust per-episode, alleen de LIVE toepassing
    // hierboven niet meer.
    private var episodeAigfBFrozen: Boolean = false

    private fun loadEpisodeCounter(): Long =
        context.getSharedPreferences(EPISODE_PREFS, android.content.Context.MODE_PRIVATE)
            .getLong(EPISODE_KEY, 0L)

    private fun saveEpisodeCounter(value: Long) =
        context.getSharedPreferences(EPISODE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putLong(EPISODE_KEY, value).apply()

    private var mealEpisodeCounter: Long = loadEpisodeCounter()

    // ── Episode-anker persistent over herstarts heen (27/07/2026) ─────
    // AANLEIDING: maaltijd 27/07 18:44-20:33 — een onvrijwillige herstart om
    // 19:14 (24 min in de maaltijd, IOB al 7,29U) zette activeMealEpisodeId
    // terug naar -1 (was nooit gepersisteerd, in tegenstelling tot
    // episodeCommitCount/episodePeakCommitU hieronder, die dat sinds 15/07
    // WEL zijn). Dat leek onschuldig, maar triggerde het "START nieuwe
    // episode"-blok verderop (episodeTrigger && activeMealEpisodeId == -1L) —
    // en dat blok zet OOK episodeCommitCount/episodePeakCommitU/
    // lastKnownLateDecayMul terug naar hun verse-episode-startwaarden. Met
    // andere woorden: de persistentie van 15/07 laadde bij init keurig de
    // laatst bekende waarde, maar die werd een fractie later in diezelfde
    // cyclus alsnog overschreven omdat het START-blok ten onrechte vuurde.
    // Gevolg: een laat, fors commit (1,09U, IOB al 7,29U) werd behandeld als
    // vroege fase van een verse maaltijd i.p.v. een laat commit ná het
    // buigpunt van een maaltijd die al 24 minuten en 6+U IOB onderweg was.
    //
    // Fix: activeMealEpisodeId/mealEpisodeStartTime/mealEpisodeStartBg alle
    // drie persisteren — zelfde SharedPreferences-patroon als hierboven —
    // zodat het START-blok bij de eerste cyclus na een herstart al ziet dat
    // er nog een episode loopt en dus niet opnieuw begint. Eén veiligheidsgrens
    // bij het laden: een hersteld anker OUDER dan EPISODE_ANCHOR_MAX_AGE_MIN
    // wordt genegeerd (val terug op "geen actieve episode") — anders zou een
    // herstart die pas UREN na een allang afgelopen maaltijd plaatsvindt een
    // vergeten episode weer tot leven kunnen wekken. 240 minuten = dezelfde
    // grens als het bestaande "Exit C: harde timeout"-vangnet verderop
    // (staleEpisode). De drie waarden worden ATOMISCH samen geladen (één
    // Triple, niet drie losse reads) zodat er nooit een inconsistente
    // restore ontstaat (bijv. wel een id, geen starttijd).
    private val EPISODE_ANCHOR_PREFS = "fcl_episode_anchor"
    private val EPISODE_ANCHOR_ID_KEY = "active_meal_episode_id"
    private val EPISODE_ANCHOR_START_MS_KEY = "meal_episode_start_ms"
    private val EPISODE_ANCHOR_START_BG_KEY = "meal_episode_start_bg"
    private val EPISODE_ANCHOR_MAX_AGE_MIN = 240

    private fun loadEpisodeAnchor(): Triple<Long, DateTime?, Double?> {
        val prefs = context.getSharedPreferences(EPISODE_ANCHOR_PREFS, android.content.Context.MODE_PRIVATE)
        val id = prefs.getLong(EPISODE_ANCHOR_ID_KEY, -1L)
        val startMs = prefs.getLong(EPISODE_ANCHOR_START_MS_KEY, -1L)
        if (id == -1L || startMs == -1L) return Triple(-1L, null, null)
        val startTime = DateTime(startMs)
        val ageMin = org.joda.time.Minutes.minutesBetween(startTime, DateTime.now()).minutes
        if (ageMin > EPISODE_ANCHOR_MAX_AGE_MIN) return Triple(-1L, null, null)  // te oud — genegeerd
        val startBgRaw = prefs.getFloat(EPISODE_ANCHOR_START_BG_KEY, -1f)
        val startBg = if (startBgRaw < 0f) null else startBgRaw.toDouble()
        return Triple(id, startTime, startBg)
    }

    private fun saveEpisodeAnchor(id: Long, startTime: DateTime?, startBg: Double?) {
        context.getSharedPreferences(EPISODE_ANCHOR_PREFS, android.content.Context.MODE_PRIVATE)
            .edit()
            .putLong(EPISODE_ANCHOR_ID_KEY, id)
            .putLong(EPISODE_ANCHOR_START_MS_KEY, startTime?.millis ?: -1L)
            .putFloat(EPISODE_ANCHOR_START_BG_KEY, (startBg ?: -1.0).toFloat())
            .apply()
    }

    private val restoredEpisodeAnchor = loadEpisodeAnchor()

    private var activeMealEpisodeId: Long = restoredEpisodeAnchor.first
        set(value) {
            field = value
            saveEpisodeAnchor(value, mealEpisodeStartTime, mealEpisodeStartBg)
        }
    private var mealEpisodeStartTime: DateTime? = restoredEpisodeAnchor.second
        set(value) {
            field = value
            saveEpisodeAnchor(activeMealEpisodeId, value, mealEpisodeStartBg)
        }

    // ── Maaltijd-anticipatie geschiedenis — VERWIJDERD (29/07/2026) ───
    // Het hele FclMealTimeAnticipation-mechanisme (05/07/2026) is verwijderd:
    // in de praktijk (week 22-29/7) bleek het ~10-13x per dag te vuren, dag
    // én nacht, veel vaker dan er daadwerkelijk maaltijden zijn — vermoedelijk
    // doordat ook tussendoortjes en nachtelijke correcties als geleerde
    // "maaltijdmomenten" meetelden. Elke keer dat zo'n geleerd moment
    // overlapte met een al zelfstandig door de reactieve detectie bevestigde
    // maaltijd, stapelde de extra target-verlaging bovenop de toch al lopende
    // eerste volle commit — concreet aangetoond bij de 3,01U-bolus om
    // 29/07 11:03 (WFF-doel 0,33→3,10U) en twee vergelijkbare, kleinere
    // gevallen (24/07 15:54, 28/07 13:48). de gebruikers conclusie: de kans dat dit
    // een te hoge dosis veroorzaakt bij iets dat geen echte maaltijd is (een
    // koekje bij de koffie) woog zwaarder dan de bedoelde marginale
    // voorsprong bij een echte maaltijd. Zie DetermineBasalFCL.kt voor de
    // (eveneens verwijderde) toepassing van de target-verlaging;
    // FclMealTimeAnticipation.kt zelf is niet langer onderdeel van de build.
    // Derde deel van het episode-anker hierboven — zelfde persistentie-reden.
    private var mealEpisodeStartBg: Double? = restoredEpisodeAnchor.third
        set(value) {
            field = value
            saveEpisodeAnchor(activeMealEpisodeId, mealEpisodeStartTime, value)
        }

    // Frontload-shift tracking: bijgehouden per episode
    // ── Taper-clamp-status persistent (15/07/2026) ───────────────────
    // Aanleiding: maaltijd 15/07 19:07-19:42 — een onvrijwillige Android-herstart
    // (OS-update) midden in een lopende episode zette episodeCommitCount/
    // episodePeakCommitU terug naar 0, waardoor het eerstvolgende commit
    // (19:42, 1,79U) werd behandeld als "2e commit van een verse episode"
    // i.p.v. een laat commit ná het buigpunt van een episode met al 6+U iob —
    // precies het scenario waar de 75%-peak-anchor-fix (zie hierboven) tegen
    // moest beschermen. Bij een BEWUSTE code-deploy (zoals 14/07) was dit
    // al bekend en geaccepteerd gedrag; een OS-herstart is echter niet
    // controleerbaar door de gebruiker, dus nu ook over herstarts heen bewaard —
    // zelfde bewezen patroon als EPISODE_PREFS/mealEpisodeCounter hierboven.
    // Elke normale episode-einde-reset (3 plekken verderop) schrijft via
    // dezelfde weg gewoon 0 weg, dus er is geen apart "verval"-mechanisme
    // nodig: de opgeslagen waarde is altijd exact de laatst bekende in-memory
    // waarde, of die nu 0 is (episode echt afgelopen) of >0 (herstart
    // mid-episode). lastSmoothedAigfAPct/episodeAigfBPct hierboven zijn
    // bewust WEL alleen in-memory gebleven — dat raakt de dosering niet zo
    // direct/gevaarlijk als een taper-clamp-reset, dit wel.
    private val TAPER_STATE_PREFS = "fcl_taper_state"
    private val TAPER_STATE_PEAK_COMMIT_U_KEY = "episode_peak_commit_u"
    private val TAPER_STATE_COMMIT_COUNT_KEY = "episode_commit_count"
    // 29/07/2026 — vier nieuwe sleutels, zie kdoc's verderop bij elk
    // veld voor de aanleiding (18:53-incident: app-herstart midden in een
    // episode van 7 commits "vergat" precies de remmen die op dat moment het
    // hardst aan het knijpen waren).
    private val TAPER_STATE_LATE_DECAY_MUL_KEY = "last_known_late_decay_mul"
    private val TAPER_STATE_BOOST_BUDGET_U_KEY = "episode_boost_budget_u"
    private val TAPER_STATE_HYPO_DEBT_U_KEY = "episode_hypo_debt_u"
    private val TAPER_STATE_RECENT_FRONTLOAD_DOSE_U_KEY = "recent_frontload_dose_u"
    private val TAPER_STATE_RECENT_FRONTLOAD_AT_KEY = "recent_frontload_at_ms"
    private val TAPER_STATE_RECENT_EPISODE_COMMITS_KEY = "recent_episode_commits_json"
    // 10/09/2026 (analyse gebruiker, Rick's maaltijd 10-9 11:49) — zie kdoc bij
    // lastKnownCommitDoseFinalU hieronder voor de aanleiding.
    private val TAPER_STATE_LAST_COMMIT_DOSE_FINAL_U_KEY = "last_known_commit_dose_final_u"

    private fun loadEpisodePeakCommitU(): Double =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(TAPER_STATE_PEAK_COMMIT_U_KEY, 0.0f).toDouble()

    private fun saveEpisodePeakCommitU(value: Double) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putFloat(TAPER_STATE_PEAK_COMMIT_U_KEY, value.toFloat()).apply()

    private fun loadLateDecayMul(): Double =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(TAPER_STATE_LATE_DECAY_MUL_KEY, 1.0f).toDouble()

    private fun saveLateDecayMul(value: Double) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putFloat(TAPER_STATE_LATE_DECAY_MUL_KEY, value.toFloat()).apply()

    private fun loadLastKnownCommitDoseFinalU(): Double =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(TAPER_STATE_LAST_COMMIT_DOSE_FINAL_U_KEY, 0.0f).toDouble()

    private fun saveLastKnownCommitDoseFinalU(value: Double) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putFloat(TAPER_STATE_LAST_COMMIT_DOSE_FINAL_U_KEY, value.toFloat()).apply()

    private fun loadEpisodeBoostBudgetU(): Double =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(TAPER_STATE_BOOST_BUDGET_U_KEY, 0.0f).toDouble()

    private fun saveEpisodeBoostBudgetU(value: Double) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putFloat(TAPER_STATE_BOOST_BUDGET_U_KEY, value.toFloat()).apply()

    private fun loadEpisodeHypoDebtU(): Double =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getFloat(TAPER_STATE_HYPO_DEBT_U_KEY, 0.0f).toDouble()

    private fun saveEpisodeHypoDebtU(value: Double) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putFloat(TAPER_STATE_HYPO_DEBT_U_KEY, value.toFloat()).apply()

    private fun loadRecentFrontload(): Pair<Double, DateTime?> {
        val prefs = context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
        val dose = prefs.getFloat(TAPER_STATE_RECENT_FRONTLOAD_DOSE_U_KEY, 0.0f).toDouble()
        val atMs = prefs.getLong(TAPER_STATE_RECENT_FRONTLOAD_AT_KEY, -1L)
        return dose to (if (atMs > 0L) DateTime(atMs) else null)
    }

    private fun saveRecentFrontload(dose: Double, at: DateTime) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit()
            .putFloat(TAPER_STATE_RECENT_FRONTLOAD_DOSE_U_KEY, dose.toFloat())
            .putLong(TAPER_STATE_RECENT_FRONTLOAD_AT_KEY, at.millis)
            .apply()

    // recentEpisodeCommits: simpele JSON-array van {"ts":<ms>,"u":<dose>}-objecten
    // — zelfde lichte stijl als FclActivitySensitivity.History elders. Fouten
    // bij het lezen (corrupte/oude data) geven gewoon een lege lijst terug,
    // nooit een crash.
    private fun loadRecentEpisodeCommits(): MutableList<Pair<DateTime, Double>> {
        val raw = context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getString(TAPER_STATE_RECENT_EPISODE_COMMITS_KEY, "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<Pair<DateTime, Double>>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(DateTime(o.getLong("ts")) to o.getDouble("u"))
            }
            list
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    private fun saveRecentEpisodeCommits(list: List<Pair<DateTime, Double>>) {
        val arr = JSONArray()
        for ((ts, u) in list) {
            arr.put(JSONObject().put("ts", ts.millis).put("u", u))
        }
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putString(TAPER_STATE_RECENT_EPISODE_COMMITS_KEY, arr.toString()).apply()
    }

    private fun loadEpisodeCommitCount(): Int =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .getInt(TAPER_STATE_COMMIT_COUNT_KEY, 0)

    private fun saveEpisodeCommitCount(value: Int) =
        context.getSharedPreferences(TAPER_STATE_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putInt(TAPER_STATE_COMMIT_COUNT_KEY, value).apply()

    // set() hieronder: elke toekenning (ook episodeCommitCount++ en de reset
    // naar 0 op de 3 episode-grens-plekken verderop) persisteert automatisch —
    // geen van die bestaande call-sites hoefde daarvoor aangepast te worden.
    private var episodeCommitCount: Int = loadEpisodeCommitCount()    // volgnummer commit (1=eerste)
        set(value) {
            if (field != value) saveEpisodeCommitCount(value)
            field = value
        }
    // 8/11/2026: som van de gewichten van alle doses in deze episode (zie CommitDecayRelease). Een kleine
    // vroege dosis telt weinig mee, een volle commit telt 1. Alleen in het geheugen; na een herstart begint
    // dit bij 0, dus dan is er minder afbouw (nooit meer).
    private var episodeCommitWeightSum: Double = 0.0

    // LET OP (28/07/2026, de gebruiker — zie hieronder): dit veld wordt UITSLUITEND
    // bijgewerkt binnen het early.active-blok verderop (dus niet bij een
    // WFF- of commit-only cyclus) — dat is bewust, want dit budget stuurt
    // ook budgetDecay/de langlopende late-commit-afbouw over véél commits
    // aan. Voor de kórte-termijn kruischeck tussen WFF en EarlyBoost (twee
    // grote frontload-mechanismen die elkaar niet vlak na elkaar onbeperkt
    // mogen verrassen) is er een APART, kort-lopend signaal:
    // recentFrontloadDoseU/recentFrontloadAt, direct hieronder.
    // 29/07/2026 — nu persistent, zelfde reden en zelfde set()-patroon
    // als episodeCommitCount hierboven. AANLEIDING: incident 29/07 18:53 — een
    // app-herstart om 18:47 (7 commits in, IOB 3,3U) zette episodeBoostBudgetU
    // terug naar 0, waardoor budgetDecay (die hierop leunt) weer op vol vermogen
    // stond en de eerstvolgende commit ongeremd doorkwam terwijl BG al richting
    // 4,8 zakte.
    private var episodeBoostBudgetU: Double = loadEpisodeBoostBudgetU()  // extra U gegeven door earlyBoost
        set(value) {
            if (field != value) saveEpisodeBoostBudgetU(value)
            field = value
        }

    // ── Kort-lopend frontload-signaal (28/07/2026) ────────────────────   next_log_v
    // AANLEIDING: episodeBoostBudgetU (hierboven) een tijdje breder gemaakt
    // (elke dosis, ongeacht mechanisme) om te voorkomen dat WFF en EarlyBoost
    // elkaar kort na elkaar allebei onbeperkt konden verrassen (incident 28/07
    // 07:28→07:33: WFF gaf 3,59U ongeteld, EarlyBoost vuurde 5 min later alsnog
    // vol als was het de eerste dosis). Bijwerking: omdat episodeBoostBudgetU
    // ook budgetDecay aanstuurt (de afbouw over veel commits, geschaald met
    // commitNr), stapelden budget én commitNr bij een lange, legitieme
    // maaltijd (28/07 17:00, 8 commits) elkaar op — late_decay_mul kelderde
    // naar 0,04 terwijl BG nog boven de 10 hing en IOB (ratio 0,44) nog ruim
    // onder de gebruikelijke rem-drempels zat. Twee verschillende problemen
    // met één gedeeld getal, niet goed te tunen voor allebei tegelijk.
    //
    // Oplossing: de kruischeck krijgt een eigen, kort-lopend geheugen — alleen
    // de laatste afgeleverde dosis + tijdstip, en alleen relevant binnen
    // RECENT_FRONTLOAD_WINDOW_MIN minuten. episodeBoostBudgetU/budgetDecay
    // raken hier niet aan en gedragen zich weer zoals vóór 28/07 ochtend.
    //
    // Bewust NIET gereset op de 3 episode-grens-plekken (in tegenstelling tot
    // episodeCommitCount/episodeBoostBudgetU e.d.): het venster is zo kort
    // (10 min) dat het vanzelf vervalt, en een nieuwe episode die binnen dat
    // venster van een vorige start (bijv. een tweede hap vlak na een grote
    // maaltijd) mag de net gegeven frontload nog steeds meewegen.
    // 29/07/2026 — nu tóch gepersisteerd, ondanks de kdoc hierboven die
    // dit bewust in-memory hield. Reden voor de omkeer: het 10-min venster is
    // kort, dus het exposure-venster bij een herstart was al klein — maar
    // de gebruikers expliciete instructie na het 18:53-incident was om ook de kans op
    // een edge-case die hier tóch last van krijgt weg te nemen, ook al is die
    // kans klein. recordRecentFrontload() hieronder is de enige plek die deze
    // twee velden zet (verving de eerdere directe toekenning verderop in de
    // hoofdcyclus) — zie kdoc daar.
    private var recentFrontloadDoseU: Double = loadRecentFrontload().first
    private var recentFrontloadAt: DateTime? = loadRecentFrontload().second
    private val RECENT_FRONTLOAD_WINDOW_MIN = 10

    private fun recordRecentFrontload(now: DateTime, doseU: Double) {
        recentFrontloadDoseU = doseU
        recentFrontloadAt = now
        saveRecentFrontload(doseU, now)
    }

    private fun recentFrontloadBudget(now: DateTime): Double {
        val at = recentFrontloadAt ?: return 0.0
        val ageMin = org.joda.time.Minutes.minutesBetween(at, now).minutes
        return if (ageMin in 0..RECENT_FRONTLOAD_WINDOW_MIN) recentFrontloadDoseU else 0.0
    }

    // ── Budget-nasleep tussen opeenvolgende episodes (29/07/2026) ─────
    // AANLEIDING: 3,01U-bolus 29/07 11:03 (AIGF/anticipatie-onderzoek) leidde
    // tot de vraag of een vroege, grote dosis daarna consequent wordt
    // "teruggepakt", en of dat ooit misgaat bij een 2e, snel-opeenvolgende
    // episode (bijv. hoofdgerecht → toetje). Nagerekend tegen de week 22-29/7:
    // op 23/7 20:43 (2e episode, 80 min na een 1e van 6,7U) was commitIobFactor
    // al 0,65 (IOB=4,10U discounteerde dus wél degelijk) — maar watchingFrontload-
    // TargetU zelf stond nog op 1,58U, berekend alsof dit een verse, op zichzelf
    // staande maaltijd was. 0,65 × [ongedempt vers-maaltijd-doel] leverde alsnog
    // 2,34U (geplafonneerd door guardMaxSmbLimited — de onderliggende wens was
    // nóg groter), gevolgd door een derde episode om 20:43-20:53 en uiteindelijk
    // een dieptepunt van 2,9 mmol om 22:53. de gebruikers conclusie (29/07): de generieke
    // IOB-rem ving dit dus AL gedeeltelijk op, maar niet genoeg — een gerichte,
    // aparte correctie op de WFF/EarlyBoost-DOELGROOTTE zelf (niet nog een
    // algemene IOB-vermenigvuldiger, dat zou dubbelop zijn) is gerechtvaardigd.
    //
    // ONTWERP: in tegenstelling tot recentFrontloadDoseU/At hierboven (bewaart
    // alleen de LAATSTE dosis, voldoende voor een venster van 10 min) moet dit
    // een rollende SOM zijn over een veel langer venster (90 min) — bij het
    // 23/7-incident waren er meerdere commits vóór de 2e episode begon.
    // Bewust NIET gereset op episode-grenzen (zelfde reden als recentFrontload-
    // DoseU): het venster is de bescherming TUSSEN episodes, dus moet juist
    // over een episode-grens heen blijven gelden. Alleen in-memory (niet
    // gepersisteerd via SharedPreferences) — bij een app-herstart binnen het
    // venster van 90 min gaat dit korte-termijn-geheugen verloren, net als bij
    // recentFrontloadDoseU (10 min), maar met een iets groter (geaccepteerd)
    // blootstellingsvenster gezien de langere duur.
    //
    // HERZIEN (29/07/2026, na 18:53-incident): tóch gepersisteerd, om
    // dezelfde reden als recentFrontloadDoseU/At hierboven — de gebruikers expliciete
    // voorkeur om ook kleine, resterende edge-case-kansen weg te nemen.
    // loadRecentEpisodeCommits()/saveRecentEpisodeCommits() staan hierboven bij
    // de overige TAPER_STATE-functies.
    private val recentEpisodeCommits: MutableList<Pair<DateTime, Double>> = loadRecentEpisodeCommits()
    private val RECENT_EPISODE_BUDGET_WINDOW_MIN = 90

    private fun recordRecentEpisodeCommit(now: DateTime, doseU: Double) {
        if (doseU > 0.01) recentEpisodeCommits.add(now to doseU)
        val cutoff = now.minusMinutes(RECENT_EPISODE_BUDGET_WINDOW_MIN)
        recentEpisodeCommits.removeAll { it.first.isBefore(cutoff) }
        saveRecentEpisodeCommits(recentEpisodeCommits)
    }

    private fun recentEpisodeBudget(now: DateTime): Double {
        val cutoff = now.minusMinutes(RECENT_EPISODE_BUDGET_WINDOW_MIN)
        return recentEpisodeCommits.filter { !it.first.isBefore(cutoff) }.sumOf { it.second }
    }
    // 08/07/2026 — hoogst gecommitteerde dosis deze episode, referentiepunt
    // voor de afbouw van finalDose (zie de maxOf(finalDose, commitDose)-fix hieronder).
    // Mag GROEIEN als een latere commit terecht groter is (echte, doorzettende
    // versnelling — bgStijgtNogFors) — de afbouw daarna gaat dan vanaf dát nieuwe,
    // hogere punt verder, niet vanaf de oorspronkelijke eerste commit.
    // BUGFIX (29/07/2026): dit veld had tot nu toe GEEN eigen setter —
    // loadEpisodePeakCommitU() werd wél bij init gelezen, maar elke latere
    // toekenning (episodePeakCommitU = 0.0 op episode-einde,
    // episodePeakCommitU = maxOf(episodePeakCommitU, committedDose) bij een
    // nieuwe piek) bleef puur in-memory. De kdoc hierboven en bij
    // TAPER_STATE_PREFS suggereerde dat dit veld al over herstarts heen
    // bewaard bleef ("net als episodeCommitCount") — dat klopte dus niet
    // helemaal: de EERSTE waarde (bij object-constructie) kwam wel uit
    // SharedPreferences, maar werd nooit teruggeschreven na een update.
    // Ontdekt tijdens onderzoek naar het 18:53-incident. Zelfde set()-patroon
    // als episodeCommitCount, nu toegevoegd.
    private var episodePeakCommitU: Double = loadEpisodePeakCommitU()
        set(value) {
            if (field != value) saveEpisodePeakCommitU(value)
            field = value
        }

    // 12/10/2026 — extra insuline die de vroege-dosis regel (FRONTLOAD_*) deze episode al gaf.
    // Alleen in het geheugen: na een herstart begint de teller weer op 0 (veilig, het plafond is klein).
    // Wordt op 0 gezet zodra er geen maaltijdsignaal meer is (einde van de episode).
    private var episodeFrontloadExtraU: Double = 0.0

    // 12/10/2026 — herstel-buffer (REBOUND_*): de doses van de laatste REBOUND_WINDOW_MIN minuten
    // (tijd in ms, dosis in U). Alleen in het geheugen; na een herstart telt het venster opnieuw op.
    private val reboundDoseLog = ArrayDeque<Pair<Long, Double>>()

    /** 21/12/2026: the insulin really delivered per cycle, for [RecentDeliveryTaper]. Own deque, because the
     *  rebound one above is pruned to its own window. */
    private val recentDoseLog = ArrayDeque<Pair<Long, Double>>()

    // ── Herstart-blokkade, optie 2 (29/07/2026) ───────────────────────
    // AANLEIDING: 18:53-incident — een app-herstart om 18:47 zat middenin een
    // episode van 7 commits (episodeCommitCount=7, episodePeakCommitU>0 op dat
    // moment) en "vergat" precies de remmen (episodeBoostBudgetU/
    // episodeHypoDebtU/lastKnownLateDecayMul) die op dat moment het hardst aan
    // het knijpen waren, ondanks de fixes hierboven bij episodeCommitCount/
    // episodePeakCommitU (die WEL al persisteerden, sinds 15/07). de gebruiker wilde
    // niet alleen "reken met de herstart" (optie 1, hierboven/hieronder al
    // opgelost door alsnog alles te persisteren) maar OOK, als extra, 100%
    // veilige vangrail: de eerste commit-cyclus na een herstart die middenin
    // een lopende episode blijkt te zitten, blokkeren, ongeacht wat de formule
    // verderop berekent. Dit is dus een blunt-maar-zeker vangnet BOVENOP de
    // (nu complete) state-persistentie, niet een vervanging ervoor.
    //
    // Momentopname: precies éénmaal gelezen bij object-constructie (dus vóór
    // enige reset dit object ooit kan uitvoeren), zodat dit exact weerspiegelt
    // wat er ná herstart uit SharedPreferences kwam. episodeCommitCount is
    // hierboven al gedeclareerd/geladen; episodePeakCommitU hierboven ook net.
    private val hadOngoingEpisodeAtRestart: Boolean =
        (episodeCommitCount > 0 || episodePeakCommitU > 1e-9)

    // ── SensorBlip-teller: seed bij opstart (22/07/2026) ──────────────
    // De teller zelf blijft top-level (zie kdoc daar voor waarom), maar het
    // laden van de gepersisteerde waarde kan alleen hier, waar `context`
    // beschikbaar is — vandaar deze init-regel meteen bij object-constructie.
    init {
        sensorBlipStreakCount = loadSensorBlipStreakCount(context)
    }
    // ── Persistente lateDecayMul over cycli heen (22/07/2026) ──────
    // AANLEIDING (maaltijd 22/07 05:07): de taper-clamp verderop
    // ("episodePeakCommitU * lateDecayMul", bedoeld als vangnet precies
    // wanneer commandedDose van het kale energiemodel komt i.p.v. van een
    // commit) bleek tandeloos op het moment dat het commit-pad tijdelijk
    // geblokkeerd was (bijv. door commitCooldownMinutes) — want lateDecayMul
    // wordt UITSLUITEND herberekend binnen het "if (effectiveCommitAllowed)"-
    // blok verderop. Zolang dat blok niet draait, viel lateDecayMul terug op
    // de neutrale cyclus-default 1.0, waardoor de taper-vloer feitelijk gelijk
    // werd aan episodePeakCommitU zelf — geen afbouw meer, exact op het
    // moment dat die het hardst nodig was. Concreet: 04:57-05:02 remde het
    // commit-pad een verlangde 3,25U keurig af tot 0,46-0,55U; om 05:07
    // (commit_allowed=false die ene cyclus) kwam er zonder die afbouw 3,20U
    // ongeremd door, terwijl BG toen al op 7,9 stond (de piek werd 8,8).
    //
    // OPLOSSING: lateDecayMul overleeft nu de cyclus, net als episodePeakCommitU
    // hierboven — zelfde levenscyclus, zelfde reset-momenten. Een cyclus die
    // het commit-pad niet mag draaien, erft zo de LAATST bekende, echte
    // afbouwstand i.p.v. terug te vallen op "geen afbouw".
    //
    // BUGFIX (29/07/2026): "overleeft nu de cyclus" hierboven klopte dus
    // NIET over een app-herstart heen — de init-waarde stond hard op 1.0
    // (nooit geladen uit SharedPreferences) en de setter riep per ongeluk
    // saveEpisodePeakCommitU(value) aan, wat bij elke wijziging van dit veld
    // (zeer frequent) de episode_peak_commit_u-sleutel overschreef met een
    // lateDecayMul-waarde — precies de bug die de kdoc hierboven had moeten
    // voorkomen, maar zelf introduceerde. Ontdekt tijdens onderzoek naar het
    // 18:53-incident. Fix: eigen, dedicated load/save-functies
    // (loadLateDecayMul()/saveLateDecayMul(), zie TAPER_STATE-blok hierboven),
    // niet langer gedeeld met episodePeakCommitU.
    private var lastKnownLateDecayMul: Double = loadLateDecayMul()
        set(value) {
            if (field != value) saveLateDecayMul(value)
            field = value
        }

    // ── Persistente commitDoseFinal-referentie voor de taper-clamp (10/09/2026,
    // analyse gebruiker n.a.v. Rick's maaltijd 10-9 11:49) ───────────────────
    // AANLEIDING: de "Universele taper-clamp" verderop gebruikt bij
    // episodeCommitCount>1 als plafond-referentie `logRow.commitDoseFinal` —
    // maar logRow wordt ELKE cyclus vers aangemaakt, en commitDoseFinal wordt
    // alleen gevuld als de commit-tak die cyclus ook echt draait. Op een
    // cyclus waar het commit-pad stilligt (bv. commitCooldown, net als bij
    // lastKnownLateDecayMul hierboven) staat commitDoseFinal dus op 0,00 —
    // niet omdat er niks nodig was, maar omdat er simpelweg niet naar
    // gekeken is. De clamp las dat als "de getemperde commit was zo goed als
    // niks" en zette het plafond op de bodemwaarde (config.minCommitDose×0,5
    // = 0,15U), ongeacht wat het energiemodel (finalDose) zelf berekende.
    //
    // Concreet, Rick's csv 10/09 12:04-12:59: rijen 678/683/688/689 (elk een
    // cyclus zonder commit) kregen zo commandedDose=0,15U geknepen terwijl
    // finalDose 2,86/2,34/0,72/0,70U was — zonder dat ook maar 1 guard-vlag
    // afging, want dit pad zet er geen. 175 minuten aanhoudende onderdosering
    // tijdens een 6,0→15,2+ mmol-stijging was het gevolg.
    //
    // OPLOSSING: exact hetzelfde patroon als lastKnownLateDecayMul hierboven
    // — een toegewijd, over cycli (en herstarts) heen bewaard veld, alleen
    // bijgewerkt wanneer de commit-tak ook echt draait (zie de toekenning
    // vlak na "logRow.commitDoseFinal = committedDose" verderop). De
    // taper-clamp leest voortaan dit veld i.p.v. het per-cyclus resettende
    // logRow.commitDoseFinal — zo blijft de oorspronkelijke 14/08-bescherming
    // (zie kdoc bij de clamp zelf) intact, maar vuurt hij niet langer per
    // ongeluk op cycli waar er gewoon geen commit was.
    private var lastKnownCommitDoseFinalU: Double = loadLastKnownCommitDoseFinalU()
        set(value) {
            if (field != value) saveLastKnownCommitDoseFinalU(value)
            field = value
        }
    // 11/07/2026 — puur diagnostisch, geen invloed op dosering. Vastgelegd
    // zodat een volgend "laat commit slaat de afbouw over"-incident (zoals
    // 11/07 06:42-07:12) exact te herleiden is uit de CSV, i.p.v. te moeten
    // reconstrueren uit indirecte signalen. Gezet in het cappedFinalDose-blok,
    // gelezen bij het wegschrijven van logRow verderop.
    private var lastBgStijgtNogFors: Boolean = false
    private var lastCommitNrUsed: Int = 0
    // 14/07/2026 — vroege-stijging-bevestiging, zie kdoc bij
    // VROEGE_STIJGING_SUSTAIN_MIN hierboven. vroegeStijgingBevestigdUsedThisEpisode:
    // zorgt dat de afbouw-reset maar ÉÉN keer per episode vuurt (niet elke
    // cyclus opnieuw zolang de stijging aanhoudt). plateauSinceVroegeStijging:
    // wordt pas true zodra de stijging na die vervroegde commit écht afvlakt —
    // vanaf dat moment werkt een latere bgStijgtNogFors weer op volle sterkte
    // (oprecht nieuwe gang), daarvóór wordt hij gedempt (zelfde, doorlopende
    // stijging als de al-vervroegde commit).
    private var vroegeStijgingBevestigdUsedThisEpisode: Boolean = false

    // v120 -- GELEIDELIJKE OPBOUW I.P.V. INSTANTE RESET (17/09/2026, de gebruiker) --
    // AANLEIDING: backtest op 3 weken data/2 gebruikers liet 225 momenten zien
    // waarop lateDecayMul in 1 cyclus met >=0,30 omhoog sprong (gem. sprong
    // 0,71-0,80) terwijl iobRatio al >=0,15 was -- dus niet bij een lege episode,
    // maar MIDDEN in een al lopende, met IOB opgebouwde episode. Concreet
    // voorval 17/9 18:29: lateDecayMul 0,25->1,00 in 1 stap (commitNr=5, dus na
    // 4 eerdere commits), gevolgd door een even harde terugval naar 0,07 de
    // cyclus erna -- precies het "zaagtand"-patroon waar vroegeStijgingBevestigd
    // (hieronder) de oorzaak van is: een 6-voudige AND-poort die bij het
    // vervullen van de LAATSTE voorwaarde in 1 klap volledig opent.
    // OPLOSSING: houdt bij sinds wanneer vroegeStijgingBevestigd ononderbroken
    // waar staat (zelfde patroon als doseRatioElevatedSinceAt hierboven), zodat
    // de reset over VROEGE_STIJGING_RAMP_MIN minuten kan oplopen i.p.v. in 1
    // cyclus. Gereset op dezelfde 4 episode-grensmomenten als
    // vroegeStijgingBevestigdUsedThisEpisode hieronder.
    private var vroegeStijgingBevestigdSinds: DateTime? = null
    // 19/09/2026 — zie kdoc bij VROEGE_STIJGING_RESET_CONFIRM_CYCLES hierboven.
    // Telt opeenvolgende cycli waarin vroegeStijgingBevestigd false was terwijl
    // een opbouw liep (vroegeStijgingBevestigdSinds != null); pas bij het
    // bereiken van VROEGE_STIJGING_RESET_CONFIRM_CYCLES wordt de opbouw echt
    // teruggezet. Gereset op dezelfde 4 episode-grensmomenten als
    // vroegeStijgingBevestigdSinds hierboven, en telkens naar 0 zodra
    // vroegeStijgingBevestigd weer (ononderbroken) waar staat.
    private var vroegeStijgingFalseStreak: Int = 0

    // 18/09/2026 -- diagnostische "ThisCycle"-bridge-vars voor vroege_stijging_log
    // (zie kdoc bij VroegeStijgingLogEntity). Puur diagnostisch, geen invloed op
    // dosering -- alleen kopieën van waarden die verderop toch al berekend worden,
    // nu ook zichtbaar in de CSV. Zelfde patroon als explosiveRiseFracThisCycle/
    // tempOverrideActiveThisCycle elders in dit bestand: gezet op de plek waar de
    // waarde echt berekend wordt (soms diep binnen het effectiveCommitAllowed-blok,
    // dat niet elke cyclus draait), gelezen bij de epiloog-call naar
    // cycleLogRepository.logVroegeStijging(...). De 6 die binnen dat blok
    // liggen worden VOOR het blok naar hun neutrale default teruggezet, zodat een
    // cyclus waarin het blok wordt overgeslagen (commit-cooldown) geen verouderde
    // waarde van een vorige cyclus meestuurt -- dat wordt in de CSV dan zichtbaar
    // als "niet geëvalueerd" (false/0.0), precies zoals bij de andere 3 losse
    // diagnostiek-tabellen (post_hypo_brake_log/explosive_rise_log/temp_override_log).
    private var vroegeStijgingBevestigdThisCycle: Boolean = false
    private var vroegeStijgingUsedThisEpisodeThisCycle: Boolean = false
    private var vroegeStijgingRampFracThisCycle: Double = 0.0
    private var reentryActiveThisCycle: Boolean = false

    // 12/12/2026, experiment NIGHT_PLATEAU, long-hang part (see NightPlateau): the IOB and the insulin given in the last
    // 150 minutes (kept in memory, so after a restart the part is off for 90 minutes), and what the part released in the last hour.
    private class HangIobSample(val tsMs: Long, val iob: Double, val givenU: Double)
    private class HangRelease(val tsMs: Long, val releasedU: Double)
    private val hangIobSamples = ArrayDeque<HangIobSample>()
    private val hangReleases = ArrayDeque<HangRelease>()
    private var lastHangDoseMs: Long = 0L
    private var recentSensorNoiseThisCycle: Boolean = false
    private var accelDecliningFromRisePeakThisCycle: Boolean = false
    private var curveConfirmtOmslagThisCycle: Boolean = false
    // AANLEIDING (maaltijd 14/8 13:00): "de maaltijd begon veel te rustig,
    // precies op de top kwamen de 2 grootste doses van de episode overheen"
    // (de gebruiker). Natrekken van FCLvNext_Log_v9 14-8 16.10.csv liet zien dat het
    // EERSTE ECHTE commit van deze maaltijd (13:23:55, 0.93U) al met
    // late_decay_mul=0.32 werd afgeleverd — terwijl commitNr>1's decay
    // architecturaal bedoeld is voor de TWEEDE en latere commits (zie kdoc
    // bij lateDecayActive: "commitNr > 1"). De reden: de EARLY FLOOR-tak
    // hierboven (regel ~6155) telt zichzelf altijd als "commit 1" zodra
    // finalDose intern stijgt — óók als die interne stijging later door een
    // guard/suppressie alsnog tot 0 afgeleverde eenheden terugvalt (hier:
    // 13:03 en 13:08, finalDose intern 0.38U, commanded_dose beide keren
    // 0.00U). Gevolg: de decay-teller stond al op "commit 2" voordat er ook
    // maar 1 eenheid daadwerkelijk was toegediend deze episode — precies het
    // "rode draad"-patroon (een teller die meetelt op een ongeleverde
    // tussenwaarde, niet op wat echt de deur uitging).
    //
    // OPLOSSING: apart van vroegeStijgingBevestigdUsedThisEpisode (die een
    // aanhoudende stijging over meerdere cycli vereist, VROEGE_STIJGING_
    // SUSTAIN_MIN) grijpt dit al bij de EERSTE cyclus die daadwerkelijk een
    // commit aflevert (committedDose >= effectiveMinCommitDose, exact
    // dezelfde drempel als de bestaande episodeCommitCount-increment) —
    // ongeacht hoe vaak de teller intussen al door ongeleverde
    // early-floor-pogingen is opgehoogd. Wordt op true gezet op precies het
    // punt waar de bestaande code een commit al als "echt" beschouwt (zie
    // didCommitThisCycle hieronder), dus geen nieuwe/afwijkende definitie
    // van "een echte commit" — alleen het ONTBREKENDE gebruik ervan voor de
    // decay-vrijstelling.
    private var episodeAnyRealDeliveryDone: Boolean = false

    // ── Zelfde principe, maar per re-entry-segment (15/08/2026) ────────
    // AANLEIDING (14/8 pizza-episode, golf 2 om 21:28-21:33): isReentrySignal()
    // is een streng, meervoudig gecorroboreerd signaal (reliable, aboveTarget,
    // rising, accelerating) dat een ECHT nieuwe stijging detecteert — en mag
    // (net als bij een gewone re-entry) de suppress/lockout van de vorige golf
    // al opzij zetten. Maar de late-commit-decay (episodeCommitCount-gebaseerd,
    // NIET gereset bij re-entry — bewust, zie kdoc bij de reentry-blok
    // hieronder) bleef gewoon doortellen vanaf de vorige golf: bij de pizza-
    // episode was late_decay_mul bij golf 2's eerste commits nog maar 0,04-
    // 0,13× — een golf die zijn eigen, strenge bevestigingseisen had gehaald,
    // kreeg zo alsnog een bijna volledig afgeknepen dosis, puur omdat de
    // teller nog "heet" stond van golf 1. Dit veld geeft — analoog aan
    // episodeAnyRealDeliveryDone — precies de EERSTE commit van een nieuw
    // re-entry-segment dezelfde vrijstelling, ook weer alleen zonder recente
    // sensor-ruis (recentSensorNoise, zie EARLY_DELIVERY_MIN_RECENT_R2).
    private var episodeAnyRealDeliverySinceReentry: Boolean = true
    private var plateauSinceVroegeStijging: Boolean = false

    // ── Cumulatieve-dosis-vs-waargenomen-stijging (15/08/2026) ────────
    // Zie de uitgebreide kdoc bij DOSE_RATIO_THRESHOLD hierboven (koekje-
    // episode). episodeCumulativeCommandedU/episodeMaxDeltaTargetSoFar volgen
    // dezelfde episode-levenscyclus als episodeAnyRealDeliveryDone hierboven
    // (reset op precies dezelfde 4 episode-grensmomenten). doseRatioElevatedSinceAt
    // is NIET episode-gebonden qua reset-timing — die veert vanzelf terug naar
    // null zodra de verhouding weer onder de drempel zakt (zie bijwerken
    // verderop, net vóór de lateDecayMul-berekening).
    private var episodeCumulativeCommandedU: Double = 0.0
    private var episodeMaxDeltaTargetSoFar: Double = 0.0
    private var doseRatioElevatedSinceAt: DateTime? = null

    // Override-regels bij afvlakkende stijging (16/10/2026), zie OVR_* constanten.
    // Alleen in het geheugen: na een herstart begint de meting opnieuw, dat is veilig
    // (zonder meting doen de regels niets).
    private var ovrEpisodeKey: Long = 0L
    private var ovrPeakDelta5m: Double = 0.0
    /** BG at the start of this meal, for the flag of [BigMealBolus]. */
    private var bigMealStartBg: Double = 0.0
    /** How wide [BigMealBolus] is open for this meal, 0.0 to 1.0. Set in applyTempOverride. */
    private var bigMealFlag: Double = 0.0
    /** What this meal already got from the pool of [BigMealBolus], in U. */
    private var bigMealDeliveredU: Double = 0.0
    /** How deep and how recent a low was, for [BigMealBolus]. Unlike the override this is not conditional. */
    private var bigMealPostHypo: Double = 0.0

    /**
     * Own clock of [BigMealBolus], null while it simply follows the meal episode (30/12/2026, de gebruiker).
     *
     * WHY: a meal episode ends only when the meal signal is NONE AND the peak estimator is off, and a new episode
     * cannot start while an old one runs. On 30/12 the breakfast episode ran unbroken from 09:50 to 13:15 while the
     * meal signal had already been NONE since about 10:45 -- the peak estimator alone kept it open. A biscuit with
     * the coffee at 11:30 therefore landed at meal minute 99, far outside this card's window of 45 minutes, and the
     * card could not look at it at all. Measured over that week: 80 episodes, 22 of them ran more than 45 minutes
     * past the last non-NONE meal state, and 3 held a new rise of 1.2 mmol in 20 minutes from a flat or fallen BG,
     * so a real second meal. Restarting the whole episode would touch the episode id, the commit counters and the
     * boost budgets for all 80 to fix those 3, so only this card gets its own clock. [NewMealReset] already scores
     * the very moment (0.83 on that biscuit), so that weight is the trigger.
     *
     * The clock restarts at the TROUGH, not at the cycle where the new meal was noticed: on 30/12 the low was 7.6
     * at 11:25 and the weight only passed the threshold at 11:45 with the BG at 9.4. Starting at 9.4 would have
     * thrown away the 1.8 mmol that had already been climbed, and the flag would never have opened.
     */
    private var bigMealOwnStartAt: DateTime? = null

    /** Lowest BG of the last [BIG_MEAL_LOW_WINDOW_MIN] minutes, for the restart above. */
    private var bigMealLowBg: Double = 0.0
    private var bigMealLowAt: DateTime? = null
    private var ovrPortionDeliveredU: Double = 0.0
    /** 17/12/2026: extra insulin (U) that the strength gave this cycle, and the dose after it. Charged to the pool at settle. */
    private var ovrMulSurplusThisCycle: Double = 0.0
    private var ovrMulDoseAfterThisCycle: Double = 0.0
    private var ovrCeilArmedAt: DateTime? = null
    private var ovrCeilIobU: Double = 0.0

    // ── Nieuwe-maaltijd trog-detectie (RONDE 33, 03/08/2026, de gebruiker) ────────
    // AANLEIDING: incident 3/8 12:18-15:28 — ontbijt (piek 11:03, BG 10,6)
    // en lunch (12:18-14:13, BG 6,3→10,5) vielen samen tot ÉÉN doorlopende
    // episode omdat BG tussen beide maaltijden nooit dicht genoeg bij target
    // kwam (alleen tot 6,3, delta_target bleef >0,6) om de normale
    // episode-grens (episodeShouldBeActive/Exit A-C, zie updatePeakEstimate())
    // te laten sluiten. Gevolg: vroegeStijgingBevestigdUsedThisEpisode was al
    // "verbruikt" door het ontbijt, dus de lunch kreeg NOOIT een eigen,
    // volwaardige eerste commit — elke lunch-commit liep gewoon door vanaf
    // commitNr 9+, met een allang uitgewerkte lateDecayMul (0,04-0,21) én
    // zonder ooit episodePeakCommitU te verankeren (zie firstUnanchoredCap
    // Factor/PEAK_ANCHOR_THRESHOLD_FRAC), waardoor de hele lunch-stijging
    // bleef steken op ~0,10-0,17U per cyclus terwijl BG drie uur boven de
    // 9 mmol bleef — precies tegen de rode draad in ("zo vroeg mogelijk de
    // volledige benodigde insuline, zonder onveilig te worden").
    //
    // OPLOSSING: een "trog-detector" die, ONAFHANKELIJK van de officiële
    // episode-grens, herkent dat er een ECHTE nieuwe maaltijd bezig is — een
    // aaneengesloten daling (BG zakt écht, geen korte dip) gevolgd door een
    // nieuwe, aantoonbaar STEILE stijging — en in dat geval alsnog een volle
    // "nieuwe maaltijd"-reset geeft (episodeCommitCount, episodePeakCommitU,
    // vroegeStijgingBevestigdUsedThisEpisode, plateauSinceVroegeStijging).
    // Zie NIEUWE_MAALTIJD_*-constanten hieronder en de toepassing vlak vóór
    // "val commitNr = episodeCommitCount + 1".
    //
    // KALIBRATIE (doorgerekend tegen 5 dagen echte data, 30/07-3/08, zelfde
    // codeversie v51): een eerste versie die alleen "sustainedHighSlopeMinutes
    // >=15 + acceleratie>0" als stijgings-bevestiging gebruikte (dezelfde
    // voorwaarde als vroegeStijgingBevestigd) gaf 9 kandidaat-momenten, maar 3
    // daarvan bleken bij het echte vervolgverloop duidelijk RISICOVOL (bijv.
    // 1/8 22:28: BG stond al vlak en begon vlak dáárna vanzelf te zakken naar
    // 5,1 met hypo_active=true, terwijl deze eerste versie daar +3,27U extra
    // had willen geven) — sustainedHighSlopeMinutes is een opgehoopt, dus
    // TRAAG signaal dat nog "waar" kan zijn terwijl de stijging feitelijk al
    // aan het pieken/omslaan is. Vervangen door een eis dat de HUIDIGE
    // steilheid zelf hoog is (nu een vloeiend gewicht, zie NewMealReset) —
    // daarmee vielen alle 3 risicovolle momenten vanzelf af, en bleven 4
    // over die stuk voor stuk kloppen met het echte vervolgverloop (BG bleef
    // in 3 van de 4 gevallen nog fors doorstijgen na het triggermoment).
    // Totaal over die 5 dagen: ~7U eerder gegeven insuline, verdeeld over 4
    // echte maaltijden — geen extreme hoeveelheid, en géén van de eerder
    // geïdentificeerde risicovolle momenten meer aanwezig.
    //
    // Bewuste asymmetrie: de trog-eis + steile-stijging-eis + IOB-plafond
    // maken dit mechanisme selectief (het mist liever een randgeval dan dat
    // het een keer te veel geeft) — bij twijfel blijft het bestaande,
    // voorzichtige gedrag (afgebouwde commits) gewoon van kracht, dat is
    // altijd het veiligere alternatief.
    private var declineStreakMinutes: Double = 0.0
    private var declineStreakPeakBg: Double? = null
    private var declineStreakLastUpdateAt: DateTime? = null
    private var nieuweMaaltijdTrogBevestigd: Boolean = false
    private var lastNieuweMaaltijdResetAt: DateTime? = null

    // FlatTrough (19/12/2026, the user): the second route to a trough. A long flat stretch with the
    // IOB on its way out says the previous rise is over just as well as a fall of 1.0 mmol does. See
    // the kdoc in FlatTrough.kt for the 19/12 breakfast this was built on.
    // flatTroughIobDropBest is KEPT over the stretch on purpose: the first dose of the new meal puts
    // the IOB back up, so a fresh reading would say "no trough" at the one moment it is needed.
    private var flatTroughMinutes: Double = 0.0
    private var flatTroughIobRatioPeak: Double = 0.0
    private var flatTroughIobDropBest: Double = 0.0
    private var flatTroughStartBg: Double = 0.0
    private var flatTroughStretchGate: Double = 1.0
    private var flatTroughWeightThisCycle: Double = 0.0

    // 3/12/2026: true after a partial new-meal reset, so the next cycles can finish it. The counter is lower
    // then, and the "enough commits" gate would stop it. Cleared when the trough flag is cleared.
    private var newMealBlendActive: Boolean = false

    // NewMealPayback (3/12/2026): the advance balance (U) that the gradual reset gave and that later doses of the same
    // rise take back, and when it was last raised. The two "ThisCycle" values are set in the reset block and read
    // where the dose is cut, so they are set to 0 at the start of every cycle.
    private var newMealBalanceU: Double = 0.0
    private var newMealBalanceAt: DateTime? = null
    private var newMealWeightThisCycle: Double = 0.0
    private var newMealAdvanceShareThisCycle: Double = 0.0

    // ── Snelle-afremming guard ───────────────────────────────────────────
    // rapidDecelLocked/rapidDecelConfirm: bijgewerkt door
    // computeFastLaneDampening() (27/07/2026, de gebruiker — zie kdoc daar en bij de
    // aanroep in de hoofdcyclus) — dempt de energy-berekening zodra
    // ctx.recentSlope al ver is weggezakt terwijl het tragere ctx.slope dat
    // nog niet heeft bijgebeend. episodePeakRecentSlope wordt momenteel niet
    // gebruikt door die functie (die vergelijkt recentSlope rechtstreeks met
    // slope, niet met een episode-piek) — gereserveerd voor een eventuele
    // toekomstige per-episode-variant, bewust ongemoeid gelaten.
    private var episodePeakRecentSlope: Double = 0.0
    private var rapidDecelLocked: Boolean = false
    private var rapidDecelConfirm: Int = 0

    // ── Hypo-debt tracking ────────────────────────────────────────────────
    // Bijhoudt hoeveel insuline in de vroege fase van deze episode is
    // achtergehouden door hypo-bescherming. Dit wordt verrekend als een
    // gecompenseerde early boost zodra de maaltijdstijging bevestigd is:
    //   - De eerste vrije dosis na de hypo-rem krijgt een bonus proportioneel
    //     aan de opgebouwde schuld
    //   - Alleen actief als de stijging CONFIRMED is (sterk genoeg signaal)
    //   - Veiligheidsgrens: maximale compensatie = 1× de normale dosis
    //   - Reset bij episode-start en episode-einde
    //
    // 29/07/2026 — nu persistent, zelfde reden/patroon als
    // episodeBoostBudgetU hierboven (18:53-incident: dit veld reset ten
    // onrechte naar 0 bij een herstart mid-episode).
    private var episodeHypoDebtU: Double = loadEpisodeHypoDebtU()  // achtergehouden insuline door hypo-rem
        set(value) {
            if (field != value) saveEpisodeHypoDebtU(value)
            field = value
        }

    // ── Post-hypo-rebound rem (24/07/2026) — zie kdoc bij
    // POST_HYPO_BRAKE_CATCHUP_RISE hierboven en bij de toepassing verderop.
    private var postHypoBrakeActive: Boolean = false
    // postHypoBrakeCatchUpUsed bestaat niet meer (25/07/2026) — vervangen door
    // een ratchet: postHypoBrakeBg schuift bij elke vrijgave mee naar de
    // actuele BG, dus geen apart eenmalig-gebruikt-vlag meer nodig. Zie kdoc
    // bij de toepassing verderop en bij POST_HYPO_BRAKE_ARM_MIN_IOB_RATIO.
    private var postHypoBrakeBg: Double = 0.0
    // Tijdstip van wapenen — apart van postHypoBrakeBg — nodig voor de
    // POST_HYPO_BRAKE_MIN_ARMED_MIN-grace-period van de auto-disarm
    // hieronder. (08/09/2026: postHypoBrakeBg ratchet niet meer mee met
    // elke vrijgave — zie kdoc bij POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW
    // hierboven — blijft nu vast op de BG bij aanslaan.)
    private var postHypoBrakeArmedAt: DateTime? = null

    // Vastgezette "recente-agressie-afremming" voor de volledige duur van
    // deze wapening (08/09/2026, de gebruiker) — zie kdoc bij
    // POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW hierboven. Bewust ÉÉN keer
    // vastgelegd bij het aanslaan (niet elke cyclus herberekend): dit meet
    // hoe agressief de levering was VLAK VOOR de rem aansloeg, niet hoe die
    // daarna verandert — herberekenen zou het eigen effect van de rem
    // (minder leveren) laten meetellen als "minder agressief", en de
    // afremming dus ten onrechte laten wegvallen.
    private var postHypoBrakeRampDamp: Double = 1.0

    // Welk wapen-pad heeft deze wapening geactiveerd (11/09/2026, de gebruiker) — zie
    // kdoc bij POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW hierboven. Bepaalt welke
    // rise-drempel de geleidelijke vrijgave verderop gebruikt: true = recentLowArm
    // (echte recente hypo, hogere drempel), false = alleen hypoDebtArm (lichte
    // right-sizing, normale drempel). Net als postHypoBrakeRampDamp ÉÉN keer
    // vastgelegd bij het aanslaan, niet herberekend.
    private var postHypoBrakeArmedByRecentLow: Boolean = false

    // ── Sustained Rise tracking ───────────────────────────────────────────
    // Telt hoeveel minuten de slope al aanhoudend boven de drempel is.
    // Niet gereset bij episode-grenzen — meet puur de actuele BG-trend.
    // Reset naar 0 zodra slope onder de drempel zakt.
    private var sustainedHighSlopeMinutes: Double = 0.0
    private var sustainedLastUpdateAt: DateTime? = null

    // 15/08/2026 — zie kdoc bij VROEGE_STIJGING_ACCEL_DECLINE_FRACTION
    // hierboven. Houdt, onafhankelijk van sustainedHighSlopeMinutes zelf, de
    // hoogste ctx.acceleration bij die is gezien SINDS de huidige aanhoudende
    // stijging begon (dezelfde levenscyclus/reset-momenten als
    // sustainedHighSlopeMinutes hieronder, zie SUSTAINED RISE TRACKING).
    private var recentAccelPeakInRise: Double = 0.0

    // 04/10/2026 — hoogste ctx.recentSlope sinds de huidige aanhoudende stijging begon, zelfde
    // levenscyclus als recentAccelPeakInRise. Zie VROEGE_STIJGING_SLOPE_KEEP_LOW.
    private var recentSlopePeakInRise: Double = 0.0

    // 05/10/2026 — bevroren-BG-invoer-bewaking, zie kdoc bij FROZEN_BG_MIN_ABS_DELTA5M. bgNow van de
    // vorige cyclus en het aantal opeenvolgende cycli met een identieke waarde terwijl recentDelta5m
    // nog "beweging" meldt.
    private var frozenBgPrevBgNow: Double? = null
    private var frozenBgStreak: Int = 0

    // ── Persistentie van een stijging (deceleratie-detectie) ───────────────
    // sustainedHighSlopeMinutes meet alleen HOELANG slope al hoog is — niet
    // OF de stijging aan het uittoppen is. Twee stijgingen kunnen allebei een
    // verzadigde sustainScore hebben terwijl de ene vanzelf afremt (acceleratie
    // daalt duidelijk) en de andere gewoon doorzet (acceleratie blijft ~gelijk).
    // Bevinding 21/06/2026: ontbijt 20/06 (terecht klein gebleven, piek 7,2)
    // en de maaltijd van 21/06 10:15 (had eerder mogen escaleren, piek 13,2)
    // hadden BEIDE een verzadigde sustainScore tijdens hun MealState.UNCERTAIN-
    // venster — het onderscheidende signaal zat in de accel-trend, niet in
    // de slope-duur.
    //
    // Eerste opzet (vergelijk met accel van een vast aantal minuten terug)
    // bleek de aanloopfase van de stijging zelf te raken: bij een net
    // gestarte stijging valt "X min geleden" vaak nog middenin de eerste,
    // altijd-aanwezige versnellingspiek, wat ten onrechte als "decelererend"
    // werd gelezen. In plaats daarvan wordt nu de acceleratie bevroren op
    // het MOMENT dat de classificatie van CONFIRMED terugvalt naar UNCERTAIN
    // — en alles daarna binnen diezelfde UNCERTAIN-periode vergeleken met
    // dát ankerpunt. Bij het ontbijt was de afname binnen 5-10 minuten na
    // dat omslagpunt al duidelijk meetbaar; bij de maaltijd van 21/06 bleef
    // de acceleratie de hele UNCERTAIN-periode nagenoeg gelijk. Geverifieerd
    // tegen beide episodes vóór implementatie.
    private var accelAtUncertainEntry: Double? = null
    private var lastMealState: MealState? = null

    /**
     * Werkt de UNCERTAIN-ankerwaarde bij en geeft de afname sinds het moment
     * van binnenkomst in UNCERTAIN (positief = afgenomen/decelererend, 0 of
     * negatief = gelijk gebleven of toegenomen). Buiten een UNCERTAIN-periode
     * altijd 0.0 (neutraal).
     */
    private fun updateAccelDeclineSinceUncertain(currentState: MealState, currentAccel: Double): Double {
        val decline = if (currentState == MealState.UNCERTAIN) {
            if (lastMealState != MealState.UNCERTAIN) {
                accelAtUncertainEntry = currentAccel
            }
            (accelAtUncertainEntry ?: currentAccel) - currentAccel
        } else {
            accelAtUncertainEntry = null
            0.0
        }
        lastMealState = currentState
        return decline
    }

    var lastActiveConfig: FCLvNextConfig? = null
        private set



    private fun computeFutureInsulinDrop60m(
        now: DateTime,
        effectiveISF: Double
    ): Double {

        val profile = kotlinx.coroutines.runBlocking {
            profileFunction.getProfile(now.millis)
        } ?: return 0.0

        val nowIob = kotlinx.coroutines.runBlocking {
            iobCobCalculator.calculateFromTreatmentsAndTemps(now.millis, profile)
        }
        val futureTime = now.plusMinutes(60)
        val futureIob = kotlinx.coroutines.runBlocking {
            iobCobCalculator.calculateFromTreatmentsAndTemps(futureTime.millis, profile)
        }

        val deltaIob = (nowIob.iob - futureIob.iob).coerceAtLeast(0.0)

        return deltaIob * effectiveISF
    }

    /**
     * Experiment PEAK_RISE (see [PeakRiseEstimate]): the mmol that the peak floor puts on top of the BG now.
     * At strength 0 this is the old constant 1.2, so the floor behaves exactly as it did before.
     */
    private fun peakFloorExtraMmol(ctx: FCLvNextContext, bgNow: Double): Double =
        PeakRiseEstimate.floorExtra(
            ctx.recentDelta5m,
            bgNow,
            ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.PEAK_RISE)
        )

    /** How much the predicted peak is lifted early in a big meal, in mmol. See [BigMealEarlyPeak]. */
    private fun bigMealPeakLiftMmol(riseSinceStart: Double, episodeAgeMinutes: Int): Double =
        BigMealEarlyPeak.lift(
            riseSinceStart,
            episodeAgeMinutes,
            ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.BIG_MEAL_PEAK)
        )

    private fun updatePeakEstimate(
        config: FCLvNextConfig,
        ctx: FCLvNextContext,
        mealSignal: MealSignal,
        now: DateTime
    ): PeakEstimate {

        // ── episode start condities (flexibel, maar bewust niet te streng) ──
        val episodeShouldBeActive =
            mealSignal.state != MealState.NONE ||
                ( ctx.consistency >= config.episodeMinConsistency &&
                    ( ctx.deltaToTarget >= 0.6 ||
                        (ctx.acceleration >= 0.12 && ctx.slope >= 0.15)
                        )
                    )

        // ── Grace period herstart ───────────────────────────────────────
        // Als de episode recent (< 10 min) is geëxiteerd terwijl BG nog
        // boven target staat en slope positief is, mag de episode direct
        // hervatten zonder de volledige startconditie.
        // Voorkomt dat een korte slope-dip (1 cyclus) de episode reset.
        val minutesSinceLastExit = lastEpisodeExitAt?.let {
            org.joda.time.Minutes.minutesBetween(it, now).minutes
        } ?: Int.MAX_VALUE
        val graceRestart =
            !peakEstimator.active &&
                minutesSinceLastExit <= 10 &&
                ctx.deltaToTarget >= 0.5 &&
                ctx.slope >= 0.0 &&
                ctx.iobRatio < 0.60

        // ── episode init/reset ──
        if (!peakEstimator.active && (episodeShouldBeActive || graceRestart)) {
            peakEstimator.active = true
            peakEstimator.startedAt = now
            peakEstimator.startBg = ctx.input.bgNow
            peakEstimator.maxBgSeen = ctx.input.bgNow
            peakEstimator.maxSlope = ctx.slope.coerceAtLeast(0.0)
            peakEstimator.maxAccel = ctx.acceleration.coerceAtLeast(0.0)
            peakEstimator.posSlopeArea = 0.0
            peakEstimator.momentum = 0.0
            peakEstimator.lastAt = now
            peakEstimator.state = PeakPredictionState.IDLE
            peakEstimator.confirmCounter = 0
            // nieuw segment → nieuwe pre-peak impuls toegestaan
            prePeakImpulseDone = false
            lastSegmentAt = now
            // Bewaar boostCommitCount over de reset heen — commits die voor de
            // peak-estimator-start zijn gegeven (UNCERTAIN fase) tellen mee voor
            // earlyBoostMaxCommits en het budget. Zonder dit wordt de eerste
            // geboostte commit vergeten en telt die niet mee in de decay.
            val savedBoostCount = earlyDose.boostCommitCount
            earlyDose = EarlyDoseContext()
            earlyDose.boostCommitCount = savedBoostCount
            earlyConfirmDone = false
            sensorBlipStreakCount = 0
            explosiveRiseBoostCycles = 0
            recentBgHistory.clear()
            recentCurveFitR2History.clear()
            recentCurveFitR2HistorySkipNext = true
            peakBrakeWasActiveLastCycle = false
            prevRawDecelForBrake = false
        }

        // ── episode exit (niet te snel!) ──
        // Episode leeftijd (voor alle exit-criteria)
        val episodeAgeMinutes = peakEstimator.startedAt?.let {
            org.joda.time.Minutes.minutesBetween(it, now).minutes
        } ?: 0
        val minutesSinceLastCommitForExit = minutesSince(lastCommitAt, now)

        // Exit A: IOB-gebaseerd (ontleend aan analyzer EpisodeDetector)
        // Episode eindigt als IOB laag is EN geen maaltijdsignaal EN geen stijging.
        // Werkt ongeacht BG-niveau: lost het probleem op waarbij deltaToTarget
        // nooit < 0.2 komt bij stabiele nacht-BG van 7+ mmol.
        // False positive rate: 0.3% (1 van 372 CONFIRMED rijen in testdata).
        val iobBasedExit = peakEstimator.active &&
            ctx.iobRatio < 0.10 &&
            mealSignal.state == MealState.NONE &&
            ctx.recentSlope < 2.0 &&
            minutesSinceLastCommitForExit >= 30

        // Exit B: stabiele BG zonder maaltijddynamiek
        // Plateau-situatie: BG stabiel op 7.0 mmol, geen meal, IOB daalt langzaam.
        // episodeAgeMinutes >= 90 voorkomt te vroeg exit na maaltijdstart.
        // False positive rate: 0% in testdata.
        val stableExhaustedExit = peakEstimator.active &&
            ctx.iobRatio < 0.20 &&
            mealSignal.state == MealState.NONE &&
            kotlin.math.abs(ctx.slope) < 0.20 &&
            ctx.recentSlope < 1.0 &&
            episodeAgeMinutes > 90 &&
            minutesSinceLastCommitForExit >= 60

        // Exit C: harde timeout (vangnet)
        val staleEpisode = peakEstimator.active &&
            episodeAgeMinutes > 240 &&
            ctx.recentSlope < 1.0 &&
            ctx.iobRatio < 0.30

        if (iobBasedExit || stableExhaustedExit || staleEpisode) {
            lastEpisodeExitAt = now  // bewaar voor grace-period herstart
            peakEstimator.active = false
            peakEstimator.state = PeakPredictionState.IDLE
            peakEstimator.confirmCounter = 0
            earlyDose = EarlyDoseContext()
            earlyConfirmDone = false
            sensorBlipStreakCount = 0
            explosiveRiseBoostCycles = 0
            recentBgHistory.clear()
            recentCurveFitR2History.clear()
            recentCurveFitR2HistorySkipNext = true
            peakBrakeWasActiveLastCycle = false
            prevRawDecelForBrake = false
            activeMealEpisodeId = -1
            mealEpisodeStartTime = null
            mealEpisodeStartBg = null
            episodeCommitCount = 0
            episodeCommitWeightSum = 0.0
            episodeBoostBudgetU = 0.0
            // 16/08/2026: episodeAigfBPct/Result/WakeOverlapFrac NIET meer
            // hier resetten — component B is nu continu, zie HERONTWERP-kdoc
            // bij lastSmoothedAigfBPct.
            episodeAigfBFrozen = false
            episodePeakCommitU = 0.0
            lastKnownLateDecayMul = 1.0
            lastKnownCommitDoseFinalU = 0.0
            episodeHypoDebtU = 0.0
            postHypoBrakeActive = false
            postHypoBrakeBg = 0.0
            postHypoBrakeArmedAt = null
            postHypoBrakeArmedByRecentLow = false
            episodePeakRecentSlope = 0.0
            rapidDecelLocked = false
            rapidDecelConfirm = 0
            vroegeStijgingBevestigdUsedThisEpisode = false
            vroegeStijgingBevestigdSinds = null
            vroegeStijgingFalseStreak = 0
            episodeAnyRealDeliveryDone = false
            episodeAnyRealDeliverySinceReentry = true
            plateauSinceVroegeStijging = false
            episodeCumulativeCommandedU = 0.0
            episodeMaxDeltaTargetSoFar = 0.0
            doseRatioElevatedSinceAt = null
            // RONDE 33 (03/08/2026) — nieuwe-maaltijd trog-detectie hoort bij
            // dezelfde episode-levenscyclus als de twee velden hierboven.
            declineStreakMinutes = 0.0
            declineStreakPeakBg = null
            nieuweMaaltijdTrogBevestigd = false
            flatTroughMinutes = 0.0
            flatTroughIobRatioPeak = 0.0
            flatTroughIobDropBest = 0.0
            flatTroughStartBg = 0.0
            flatTroughStretchGate = 1.0
            lastNieuweMaaltijdResetAt = null
        }
        if (peakEstimator.active && !episodeShouldBeActive) {
            // Originele exit: duidelijke daling of BG dicht bij target
            val fallingClearly = ctx.slope <= -0.6 && ctx.consistency >= config.episodeMinConsistency
            val lowDelta = ctx.deltaToTarget < 0.2 && ctx.acceleration <= 0.0
            if (fallingClearly || lowDelta) {
                peakEstimator.active = false
                peakEstimator.state = PeakPredictionState.IDLE
                peakEstimator.confirmCounter = 0
                earlyDose = EarlyDoseContext()
                earlyConfirmDone = false
                sensorBlipStreakCount = 0
                explosiveRiseBoostCycles = 0
                recentBgHistory.clear()
                recentCurveFitR2History.clear()
                recentCurveFitR2HistorySkipNext = true
                peakBrakeWasActiveLastCycle = false
                prevRawDecelForBrake = false
            }
        }

        // ── update memory features ──
        val last = peakEstimator.lastAt ?: now
        val dtMin = org.joda.time.Minutes.minutesBetween(last, now).minutes.coerceAtLeast(0)
        val dtH = (dtMin / 60.0).coerceAtMost(0.2) // cap dt om rare jumps te dempen

        peakEstimator.lastAt = now

        // Bijhouden los van dtH — ook bij dtH==0 is de huidige bg-meting
        // geldig; dit hoeft niet gekoppeld te zijn aan de slope/momentum-
        // rate-berekeningen hieronder.
        if (peakEstimator.active) {
            peakEstimator.maxBgSeen = maxOf(peakEstimator.maxBgSeen, ctx.input.bgNow)
        }

        if (peakEstimator.active && dtH > 0.0) {
            peakEstimator.maxSlope = maxOf(peakEstimator.maxSlope, ctx.slope.coerceAtLeast(0.0))
            peakEstimator.maxAccel = maxOf(peakEstimator.maxAccel, ctx.acceleration.coerceAtLeast(0.0))

            val pos = maxOf(0.0, ctx.slope) * dtH             // mmol/L
            peakEstimator.posSlopeArea += pos

            // momentum met half-life (zodat korte plateaus niet meteen alles resetten)
            val halfLifeMin = config.peakMomentumHalfLifeMin
            val decay = Math.pow(0.5, dtMin / halfLifeMin.coerceAtLeast(1.0))
            peakEstimator.momentum = peakEstimator.momentum * decay + pos
        }

        val riseSinceStart =
            if (peakEstimator.active) (ctx.input.bgNow - peakEstimator.startBg).coerceAtLeast(0.0) else 0.0

// ── peak voorspelling (v2): iob-aware ballistic met adaptive horizon ──

// We gebruiken jouw bestaande riseSinceStart (die hierboven al is berekend)
        val bgNow = ctx.input.bgNow

// 0.35..1.0 op basis van hoe “ver” de episode al is (2.0 mmol stijging = volledig)
        val riseFrac = (riseSinceStart / 2.0).coerceIn(0.35, 1.0)

// iob hoog => kortere horizon (insuline gaat de stijging waarschijnlijk afremmen).
        // Coëfficiënt verlaagd van 0.6 naar 0.35: bij hoge IOB tijdens een actieve
        // maaltijd duurt de rise vaak nog 45-60 min. Een te korte horizon
        // onderschat de piek structureel.
        val iobScale = (1.0 - 0.35 * ctx.iobRatio).coerceIn(0.35, 1.0)

// effectieve horizon (uren)
        // Zie kdoc bij AGE_FULL_TRUST_MIN hierboven. episodeAgeMinutes is
        // hierboven al berekend (voor de exit-checks) — hergebruikt, geen dubbele
        // state nodig.
        val ageFrac = (episodeAgeMinutes / AGE_FULL_TRUST_MIN).coerceIn(AGE_FRAC_FLOOR, 1.0)
        val hEff = config.peakPredictionHorizonH * riseFrac * iobScale * ageFrac

// v5: korte-termijn snelheid uit delta5m (mmol/5m -> mmol/uur)
        val v5Raw = ctx.recentDelta5m * 12.0

// Conservatief: geen negatieve stijging gebruiken voor peak,
// maar laat v5 ook niet compleet naar 0 klappen door mini-ruis
        val v5 = v5Raw.coerceIn(0.0, 6.0)
        val vMacro = ctx.slope.coerceIn(-2.0, 6.0)

// Veiligste snelheid blijft: kleinste van macro en short-term
// (maar met een heel kleine vloer zodat predictedPeak niet "stuck" raakt)
        // Detecteer herstel: recent stijgt, macro nog niet mee
        val recoveryMode = v5 > 2.0 && vMacro < v5 * 0.5 && peakEstimator.active

        val v = when {
            recoveryMode -> v5 * 0.85  // Vertrouw meer op recent bij herstel
            ctx.consistency >= config.minConsistency && v5 > vMacro ->
                maxOf(0.10, vMacro * 0.3 + v5 * 0.7)  // 70/30, niet 50/50
            else ->
                maxOf(0.10, minOf(vMacro, v5))
        }

// ✅ Conservatief verbeteren: negatieve accel deels meenemen.
// Bij afremmen (accel < 0) mag predictedPeak sneller omlaag.
// We nemen bijv. 50% van negatieve accel mee, maar clampen hard.
        val aPos = ctx.acceleration.coerceAtLeast(0.0)
        val aNeg = ctx.acceleration.coerceAtMost(0.0)
        val a = (aPos + 0.50 * aNeg).coerceIn(-0.25, 0.60)

// Ballistic projectie
        var predictedPeakBallistic =
            bgNow + v * hEff + 0.5 * a * hEff * hEff

// ─────────────────────────────────────────────
// 🧠 IOB-aware correctie (AAPS future projection)
// ─────────────────────────────────────────────

        val futureDrop60 =
            computeFutureInsulinDrop60m(
                now = now,
                effectiveISF = ctx.input.effectiveISF
            )

// horizon factor (0..1) — als hEff 0.4h is, dan is het raar om 1.0h drop volledig af te trekken
        val horizonFrac = hEff.coerceIn(0.15, 1.0)

// alleen een deel van de 60m-drop aftrekken
        val futureDropScaled = futureDrop60 * horizonFrac

// cap: future drop mag niet vrijwel alle ballistic “rise” cancellen
        val ballisticRise = (predictedPeakBallistic - bgNow).coerceAtLeast(0.0)
        val futureDropCapped = futureDropScaled.coerceAtMost(ballisticRise * 0.85 + 0.4)

        var predictedPeak = predictedPeakBallistic - futureDropCapped

        // A meal that is already running big was measured to be under-predicted by 1.2 mmol in its
        // first twenty minutes, and only there. The card lifts it back; at 0 percent it adds nothing.
        // See [BigMealEarlyPeak].
        predictedPeak += bigMealPeakLiftMmol(riseSinceStart, episodeAgeMinutes)

        // Extra floor zolang macro echt stijgt (voorkomt "pred=bg" bij meal-rise).
        // Schaal de floor omlaag naarmate IOB hoger is: bij hoge IOB is de
        // verwachte extra stijging onzeker — de insuline kan de
        // maaltijdrise al aan het ombuigen zijn. Floor verdwijnt geleidelijk
        // tussen iobRatio=0.50 (vol) en 0.80 (bijna weg).
        var peakFloorActive = false
        var peakFloorValue = 0.0
        if (ctx.slope >= 0.8 && ctx.acceleration >= 0.0 && ctx.deltaToTarget >= 1.0) {
            val floorScale = (1.0 - smooth01((ctx.iobRatio - 0.50) / 0.30))
            val floorExtra = peakFloorExtraMmol(ctx, bgNow) * floorScale
            if (floorExtra > 0.01) {                          // alleen als er een betekenisvolle floor is
                val floorCandidate = bgNow + floorExtra
                if (floorCandidate > predictedPeak) {
                    peakFloorActive = true
                    peakFloorValue = floorExtra
                    predictedPeak = floorCandidate
                }
            }
        }

        // ─────────────────────────────────────────────
// ✅ PEAK STATE TRANSITIONS (NOW ACTUALLY CHANGES state)
// Place: right after predictedPeak is finalized, BEFORE band calculation
// ─────────────────────────────────────────────

// 1) Basic clamps so predictedPeak can't be below bgNow (prevents weird "nearPeak" logic)
        predictedPeak = maxOf(predictedPeak, bgNow)

// 2) Signals
        val strongRise =
            ctx.slope >= 0.6 ||
                ctx.recentSlope >= 0.8 ||
                ctx.recentDelta5m >= 0.10

        val flattening =
            (ctx.acceleration <= 0.05) &&
                (ctx.recentSlope <= 0.25) &&
                (kotlin.math.abs(ctx.recentDelta5m) <= 0.05)

        val nearPredictedTop =
            (predictedPeak - bgNow) <= 0.8

        // 10/09/2026 (analyse gebruiker) — zelfde eis als bij tailSuppress
        // (zie TAIL_MIN_DECLINE_FROM_PEAK_MMOL): "vlak" mag pas als "piek
        // bevestigd" gelden als bg ook echt gedaald is t.o.v. het hoogste
        // punt van de episode, anders bevestigt het model een piek terwijl
        // de bg nog gewoon op een te hoog niveau vastzit.
        val declinedFromPeakForConfirm =
            (peakEstimator.maxBgSeen - bgNow) >= TAIL_MIN_DECLINE_FROM_PEAK_MMOL

// 3) State machine
        when (peakEstimator.state) {

            PeakPredictionState.IDLE -> {
                // Start watching only when episode is active AND predicted peak is meaningfully high
                // 01/09/2026: was hardcoded 9.0 — nu een sterkte-schuif op het tabblad Experimenteel
                // (getWatchingPeakStartThreshold(), 7,5-9,0, sterkte 0 = 9,0 = ongewijzigd
                // gedrag). Zie de kdoc bij getWatchingPeakStartThreshold hierboven voor de
                // backtest-onderbouwing.
                if (
                    peakEstimator.active &&
                    ctx.consistency >= config.minConsistency &&
                    predictedPeak >= getWatchingPeakStartThreshold(ctx.consistency) &&
                    strongRise
                ) {
                    peakEstimator.state = PeakPredictionState.WATCHING
                    peakEstimator.confirmCounter = 0
                    // 15/11/2026, log only: watching started only because of the lower threshold of the experiment.
                    if (EarlyExperimentLog.alertHit(predictedPeak, earlyAlertStrength(ctx.consistency))) {
                        EarlyExperimentLog.addEvent(context, EarlyExperimentLog.Event(System.currentTimeMillis(), 0.0, 1))
                    }
                }
            }

            PeakPredictionState.WATCHING -> {
                // Confirm only when we're near the top AND flattening is real (not one random sample)
                // AND bg daadwerkelijk gedaald is t.o.v. het episode-maximum (declinedFromPeakForConfirm)
                if (peakEstimator.active && nearPredictedTop && flattening && declinedFromPeakForConfirm) {
                    peakEstimator.confirmCounter += 1
                    if (peakEstimator.confirmCounter >= 2) {   // 2 cycles confirm hysteresis
                        peakEstimator.state = PeakPredictionState.CONFIRMED
                    }
                } else {
                    peakEstimator.confirmCounter = 0
                }

                if (!peakEstimator.active) {
                    peakEstimator.state = PeakPredictionState.IDLE
                    peakEstimator.confirmCounter = 0
                }
            }

            PeakPredictionState.CONFIRMED -> {
                if (!peakEstimator.active) {
                    peakEstimator.state = PeakPredictionState.IDLE
                    peakEstimator.confirmCounter = 0
                }
            }
        }



        val band = when {
            predictedPeak >= 20.0 -> 20
            predictedPeak >= 15.0 -> 15
            predictedPeak >= 12.0 -> 12
            predictedPeak >= 9.0  -> 10
            else -> 0
        }

        return PeakEstimate(
            state = peakEstimator.state,
            predictedPeak = predictedPeak,
            peakBand = band,
            maxSlope = peakEstimator.maxSlope,
            momentum = peakEstimator.momentum,
            riseSinceStart = riseSinceStart,
            futureDrop60 = futureDrop60,
            predictedPeakBallistic = predictedPeakBallistic,
            peakFloorActive = peakFloorActive,
            peakFloorValue = peakFloorValue,
            hEff = hEff,
            iobScaleUsed = iobScale,
            vUsed = v
        )
    }

    private val profileParamLogger =
        FCLvNextParameterLogger(
            context = context,
            fileName = "FCLvNext_ProfileParameters.csv"
        ) {
            FCLvNextProfileParameterSnapshot.collect(preferences)
        }


    private fun buildContext(input: FCLvNextInput, config: FCLvNextConfig): FCLvNextContext {
        val filteredHistory = FCLvNextBgFilter.ewma(
            data = input.bgHistory,
            alpha = config.bgSmoothingAlpha
        )
        val sortedHistory = input.bgHistory.sortedBy { it.first.millis }

        val rawPoints = sortedHistory.map { (t, bg) -> FCLvNextTrends.BGPoint(t, bg) }
        val filteredPoints = filteredHistory.sortedBy { it.first.millis }
            .map { (t, bg) -> FCLvNextTrends.BGPoint(t, bg) }


        val trends = FCLvNextTrends.calculateTrends(
            rawData = rawPoints,
            filteredData = filteredPoints
        )


        val iobRatio = if (input.maxIOB > 0.0) {
            (input.currentIOB / input.maxIOB).coerceIn(0.0, 1.5)
        } else 0.0

        // ── IOB-lag compensatie via AAPS persistenceLayer ─────────────────────
        // De Medtrum patch-pomp heeft een vertraging van 3–8 min tussen levering
        // en verwerking in de AAPS IOB-teller. Bij snelle opeenvolgende commits
        // loopt de gerapporteerde IOB daardoor sterk achter op de werkelijk
        // geleverde insuline.
        //
        // pendingBolusU10min: berekend in DetermineBasalFCL via FclRealDoseTracker
        // (AAPS persistenceLayer — identiek aan AAPS IOB-bron, inclusief oref0-SMBs).
        // = bolussen gegeven 8-10 min geleden minus wat al in 0-8 min staat.
        // Dit is nauwkeuriger dan FCLvNext's interne deliveryHistory die alleen
        // FCL-eigen doses bijhoudt (max 7 entries, geen oref0-fallback).
        //
        // Analyse 29/06/2026: bij 17:00 UTC was iobRatio=0.21 terwijl
        // al 5.70U was gegeven. Met pendingBolusU10min=2.62U → effectiveIobRatio=0.46
        // → commit werd sterk geremd. Zie ook Fix 1 (wffHypoBlokkade).
        val pendingIob = input.pendingBolusU10min

        val effectiveIobRatio = if (input.maxIOB > 0.0 && pendingIob > 0.05) {
            val effectiveIob = input.currentIOB + pendingIob
            (effectiveIob / input.maxIOB).coerceIn(iobRatio, 1.5) // nooit lager dan gerapporteerd
        } else iobRatio

        return FCLvNextContext(
            input = input,
            slope = trends.firstDerivative,
            acceleration = trends.secondDerivative,
            consistency = trends.consistency,
            recentSlope = trends.recentSlope,
            recentDelta5m = trends.recentDelta5m,
            curveFitR2 = trends.curveFitR2,
            curveAcceleration = trends.curveAcceleration,
            iobRatio = effectiveIobRatio,   // lag-gecorrigeerde iobRatio
            deltaToTarget = input.bgNow - input.targetBG
        )
    }

    private fun handleReserveResetAndTtl(
        didCommitThisCycle: Boolean,
        now: DateTime,
        status: StringBuilder
    ) {
        if (reservedInsulinU <= 0.0) return

        if (didCommitThisCycle) {
            status.append("RESERVE RESET: new commit this cycle\n")
            reservedInsulinU = 0.0
            reserveAddedAt = null
            reserveCause = null
            return
        }

        val ageMin = minutesSince(reserveAddedAt, now)
        if (ageMin >= RESERVE_TTL_MIN) {
            status.append(
                "RESERVE EXPIRED: age=${ageMin}m >= ${RESERVE_TTL_MIN}m " +
                    "(cause=${reserveCause})\n"
            )
            reservedInsulinU = 0.0
            reserveAddedAt = null
            reserveCause = null
        }
    }


    // Externe bolus schatting (IOB-delta methode)
    // Roep aan vanuit DetermineBasalFCL VOOR getAdvice().
    // Geeft de geschatte externe bolus (U) terug op basis van IOB-stijging
    // boven wat FCLvNext zelf de vorige cyclus heeft gegeven.
    fun estimateExternalBolus(currentIob: Double): Double {
        val result = if (prevIobForExternalDetect >= 0.0) {
            val iobDelta = currentIob - prevIobForExternalDetect
            val external = (iobDelta - prevFclDoseForExternalDetect).coerceAtLeast(0.0)
            external
        } else 0.0
        prevIobForExternalDetect = currentIob
        prevFclDoseForExternalDetect = 0.0
        return result
    }

    // ================================================    Get Advice ++++++++++++++++++++++++++++++++++++++
    /**
     * Experiment "cover decay" (10/11/2026): blends the late-commit decay [oldMul] with the decay from the IOB cover.
     * See [CoverDecay]. Strength 0 (the default), no personal reference, the first commit of a meal and the night
     * give [oldMul] back unchanged.
     *
     * This is a member function on purpose: getAdvice is very large, and more local variables there gave a
     * VerifyError before.
     */
    private fun blendCoverDecay(
        ctx: FCLvNextContext,
        oldMul: Double,
        commitNr: Int,
        nowMs: Long,
        status: StringBuilder
    ): Double {
        coverDecayAppliedThisCycle = true
        val result = CoverDecay.calculate(
            strength = coverDecayStrength(ctx.consistency),
            dayWeight = 1.0 - ctx.input.nightTransitionFraction,
            refUPerMmol = InsulinBudget.reference(context),
            commitNr = commitNr,
            iob = ctx.input.currentIOB,
            mmolAboveTarget = ctx.deltaToTarget,
            slope = ctx.slope,
            recentSlope = ctx.recentSlope,
            oldMul = oldMul
        )
        coverDecayWeightThisCycle = result.weight
        if (result.weight <= 0.0) return oldMul
        coverDecayOldMulThisCycle = oldMul
        coverDecayResultThisCycle = result
        status.append(
            "DEKKINGS-AFBOUW: lateDecayMul ${"%.2f".format(oldMul)}→${"%.2f".format(result.blendedMul)} " +
                "(dekking ${"%.2f".format(result.relativeCover)}, afbouw ${"%.2f".format(result.decayMul)}, " +
                "gewicht ${"%.2f".format(result.weight)})\n"
        )
        return result.blendedMul
    }

    /**
     * Updates the flat-trough counters of this cycle and returns its trough weight (0 to 1).
     * Called once per cycle from the decline-streak block in applyEarlyCorrections, which runs
     * before applyMealCommit, so the weight is fresh where the new-meal reset reads it.
     */
    private fun updateFlatTrough(ctx: FCLvNextContext, elapsedMinutes: Double): Double {
        if (flatTroughMinutes <= 0.0) {
            flatTroughIobRatioPeak = 0.0
            flatTroughIobDropBest = 0.0
            flatTroughStartBg = ctx.input.bgNow
            flatTroughStretchGate = 1.0
        }
        flatTroughIobRatioPeak = maxOf(flatTroughIobRatioPeak, ctx.iobRatio)
        flatTroughIobDropBest = maxOf(
            flatTroughIobDropBest,
            FlatTrough.iobDropWeight(flatTroughIobRatioPeak, ctx.iobRatio)
        )
        flatTroughStretchGate = FlatTrough.nextStretchGate(
            flatTroughStretchGate, ctx.input.bgNow - flatTroughStartBg, ctx.deltaToTarget, ctx.recentSlope
        )
        flatTroughMinutes = FlatTrough.nextMinutes(flatTroughMinutes, ctx.recentSlope, elapsedMinutes)
        flatTroughWeightThisCycle =
            FlatTrough.weight(flatTroughMinutes, flatTroughIobDropBest, flatTroughStretchGate)
        return flatTroughWeightThisCycle
    }

    /**
     * Experiment "rebound brake" (12/11/2026): holds back a part of the dose in the first hour after a low BG.
     * See [ReboundBrake]. [dose] is the dose after the post-hypo brake, [doseBeforePostHypoBrake] the dose before it,
     * so the cut of that brake is not counted twice. [overrideBrakeStrength] is 1.0 without a positive override and the
     * severity of the low with one (see [OverrideBrakeScale]). Strength 0 (the default) gives [dose] back unchanged.
     *
     * This is a member function on purpose: getAdvice is very large, and more local variables there gave a
     * VerifyError before.
     */
    private fun applyReboundBrake(
        ctx: FCLvNextContext,
        dose: Double,
        doseBeforePostHypoBrake: Double,
        overrideBrakeStrength: Double,
        nowMs: Long,
        status: StringBuilder
    ): Double {
        val strength = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.REBOUND_BRAKE)
        if (strength <= 0.0 || dose <= 0.0) return dose
        val history = ctx.input.bgHistory.map { it.first.millis to it.second }
        val low = ReboundBrake.lowestInWindow(history, nowMs) ?: return dose
        val alreadyCut = if (doseBeforePostHypoBrake > 0.0) 1.0 - dose / doseBeforePostHypoBrake else 0.0
        // A positive override means "I eat": the brake is scaled like the post-hypo brake (1.0 without an override).
        val factor = ReboundBrake.withOverride(
            ReboundBrake.factor(
                strength, low.first, low.second, ctx.input.bgNow, alreadyCut,
                mealEpisodeStartBg?.let { ctx.input.bgNow - it }.takeIf { activeMealEpisodeId != -1L }
            ),
            overrideBrakeStrength
        )
        if (factor >= 0.999) return dose
        val reduced = dose * factor
        ReboundBrake.record(context, nowMs, dose - reduced, low.first)
        status.append(
            "HERSTELSTIJGING-REM: ${"%.2f".format(dose)}→${"%.2f".format(reduced)}U " +
                "(laagste BG ${"%.1f".format(low.first)} ${low.second.toInt()} min geleden, ×${"%.2f".format(factor)}" +
                (if (overrideBrakeStrength < 0.999) ", override-schaal ${"%.2f".format(overrideBrakeStrength)}" else "") + ")\n"
        )
        return reduced
    }

    /**
     * Fallback turn veto, made gradual on 8/12/2026. The old rule was a hard step at "raw BG not risen". Now the dose is
     * kept by a smooth ramp over the last raw rise: no rise (or a fall) keeps 0% (same as before), a rise of
     * [FALLBACK_VETO_FULL_RISE] or more keeps 100%. Member function on purpose: getAdvice is so large that it went over
     * the method size limit of the JVM (Jacoco error "Method too large").
     */
    private fun fallbackTurnVeto(ctx: FCLvNextContext, dose: Double, status: StringBuilder): Double {
        if (dose <= 0.0) return dose
        val sortedBg = ctx.input.bgHistory.sortedBy { it.first.millis }
        if (sortedBg.size < 2) return dose
        val bgNowRaw = sortedBg[sortedBg.size - 1].second
        val bgPrevRaw = sortedBg[sortedBg.size - 2].second
        val keepFraction = smooth01((bgNowRaw - bgPrevRaw) / FALLBACK_VETO_FULL_RISE)
        if (keepFraction >= 1.0) return dose
        val reduced = dose * keepFraction
        status.append(
            "FALLBACK-OMSLAG-VETO: ruwe BG ${"%.2f".format(bgPrevRaw)}→${"%.2f".format(bgNowRaw)}, " +
                "houd ${"%.0f".format(keepFraction * 100)}% → " +
                "commandedDose ${"%.2f".format(dose)}→${"%.2f".format(reduced)}U\n"
        )
        doseCutTrace.mark("FALLBACK_TURN_VETO", reduced)
        return reduced
    }

    /**
     * Experiment BIG_RISE_RELAX (8/12/2026): the combined brake [brake] (IOB factor x step decay brake) after a part of its
     * cut is given back on a big rise. Strength 0 (the default) gives [brake] back unchanged. Member function on purpose
     * (getAdvice is very large, more locals there gave a VerifyError before).
     */
    private fun bigRiseRelaxedBrake(ctx: FCLvNextContext, brake: Double, nowMs: Long, status: StringBuilder): Double {
        val strength = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.BIG_RISE_RELAX)
        if (strength <= 0.0) return brake
        val lowest = BigRiseRelax.lowestInWindow(ctx.input.bgHistory.map { it.first.millis to it.second }, nowMs)
        val weight = BigRiseRelax.weight(strength, ctx.input.bgNow, ctx.recentDelta5m, lowest, ctx.iobRatio)
        if (weight <= 0.0) return brake
        val relaxed = BigRiseRelax.relax(brake, weight)
        status.append(
            "GROTE-STIJGING-VERSOEPELING: rem ×${"%.2f".format(brake)}→×${"%.2f".format(relaxed)} (gewicht ${"%.2f".format(weight)})\n"
        )
        return relaxed
    }
    /** Stores the extra insulin of card 2 for the CSV log. Does nothing when the brake was not relaxed. */
    private fun logBigRiseRelax(nowMs: Long, decidedDose: Double, originalBrake: Double, relaxedBrake: Double, doseStrengthMul: Double) {
        if (relaxedBrake <= originalBrake) return
        val u = BigRiseRelaxLog.givenU(decidedDose, originalBrake, relaxedBrake, doseStrengthMul)
        if (u < BigRiseRelaxLog.MIN_STORE_U) return
        try {
            BigRiseRelaxLog.addEvent(context, BigRiseRelaxLog.Event(nowMs, relaxedBrake - originalBrake, u))
        } catch (_: Exception) {
        }
    }

    private class CommitGateResult(
        val finalDose: Double,
        val allowCommitPath: Boolean,
        val commandedDose: Double,
        val commandedDoseIsFromCommit: Boolean,
        val commitAllowed: Boolean,
        val commitFraction: Double,
        val commitIntendedThisCycle: Double,
        val didCommitThisCycle: Boolean,
        val lateDecayMul: Double,
        val mealForCommit: Boolean,
        val reentry: Boolean
    )

    /**
     * Stage 4a of getAdvice: watching frontload and the commit gates (commit allowed, commit fraction, re-entry).
     * Moved without changes from getAdvice (v173 split). The golden test must stay at 0 differences.
     */
    private fun applyWatchingFrontloadAndCommitGates(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        trend: TrendDecision,
        now: DateTime,
        status: StringBuilder,
        logRow: FCLvNextCsvLogRow,
        zoneEnum: BgZone,
        postPeak: PostPeakSummary,
        predictedPeak: Double,
        suppressForPeak: Boolean,
        hypoNoInsulinProjection: Double,
        commitIobFactor: Double,
        finalDoseIn: Double
    ): CommitGateResult {
        var finalDose = finalDoseIn
        // ─────────────────────────────────────────────
        // 🍽️ WATCHING FRONTLOAD (mealHandlingStyle)
        // ─────────────────────────────────────────────


// 1) Splits de voorwaarden in losse booleans (zodat we ze kunnen loggen)
        val watchingSlopeOk = (ctx.slope >= config.watchingMinSlope)
        val watchingDeltaOk = (ctx.deltaToTarget >= config.watchingMinDeltaToTarget)
        val watchingPeakRiseOk = (peak.riseSinceStart >= config.watchingMinPeakRise)
        // watchingMaxIobRatio wordt verlaagd als futureDrop60 hoog is:
        // Als het algoritme al weet dat er een grote IOB-gedreven daling verwacht wordt,
        // moet watching eerder stoppen om te voorkomen dat er te veel insuline
        // gegeven wordt terwijl de daling al gebakken zit in de huidige IOB.
        // futureDrop60 in mmol: bij 0.56 mmol geen effect, bij 1.36 mmol max -0.15 verlaging.
        val fd60ForWatching = peak.futureDrop60  // mmol
        val watchingIobAdjustment = if (fd60ForWatching > 0.56) {
            ((fd60ForWatching - 0.56) / 0.80).coerceIn(0.0, 1.0) * 0.15
        } else 0.0
        val effectiveWatchingMaxIobRatio = config.watchingMaxIobRatio - watchingIobAdjustment
        val watchingIobOk = (ctx.iobRatio <= effectiveWatchingMaxIobRatio)

        // earlyConfirmedRise: WFF mag ook triggeren vóór peak.state==WATCHING
        // als meermaals bevestigde stijging aanwezig is (Fix C, 29/06/2026).
        val earlyConfirmedRise =
            mealSignal.state == MealState.CONFIRMED &&
                ctx.slope >= 2.5 &&
                ctx.recentSlope >= 2.0 &&
                ctx.acceleration >= 0.06 &&
                ctx.iobRatio <= config.watchingMaxIobRatio

        // Vroege hypo-guard voor WFF: als de trend-projectie zónder insuline al
        // richting hypo wijst, mag de WFF niet triggeren.
        // hypoNoInsulinProjection is al berekend vóór dit punt (puur trend-projectie,
        // geen geplande dosis). Bij een actieve hypo-dreiging is elke extra insuline
        // gevaarlijk, ook als de BG tijdelijk stijgt door snoep of maaltijd.
        //
        // Analyse 29/06/2026: WFF vuurde om 17:25 en 17:50 UTC met
        // hypo_active=True en IOB 4.35-5.93U. De HypoProtection zette commitDose=0
        // maar watchingTarget=2.39U won via max() — de WFF bypaste de hypo-rem.
        // Totaal 3.86U extra insuline bij een al hyperinsulinemische situatie →
        // nadir 3.6 mmol om 20:54 UTC.
        //
        // Drempel: hypoNoInsulinProjection < hypoBlockThreshold (standaard 4.8 mmol).
        // Gebruik de no-insulin projectie zodat we reageren op de daadwerkelijke
        // IOB-trend, niet op een momentopname van de BG.
        val wffHypoBlokkade = hypoNoInsulinProjection < config.hypoBlockThreshold

        val watchingContextOk =
            ((peak.state == PeakPredictionState.WATCHING) || earlyConfirmedRise) &&
                !suppressForPeak &&
                !postPeak.lockout &&
                // 19/09/2026, de gebruiker: zelfde reden als bij microRamp hierboven
                // -- peakBrake.hardBrake is weer een daadwerkelijke oorzaak van
                // postPeak.lockout, dus !postPeak.lockout dekt dit al af. Expliciet
                // hier herhaald als extra, redundante vrijwaring voor deze
                // DOSIS-VERHOGENDE WFF-frontload (wffShortfallU).
                !postPeak.peakBrake.hardBrake &&
                !postPeak.sensorBlip &&
                (zoneEnum != BgZone.LOW) &&
                !wffHypoBlokkade   // WFF geblokkeerd bij dreigende hypo

// 2) Bepaal target (ook als het niet triggert -> handig voor analyse)
        // WFF-target schalen op basis van earlyBoost budget:
        // Als earlyBoost substantieel heeft gegeven in de vroege fase, dan
        // geeft WFF minder — insuline is al naar voren gehaald, de late fase
        // hoeft minder bij te dragen. Dit geeft het gewenste afnemende patroon:
        //   zonder budget: WFF = maxSMB × wff_frac (bijv. 1.25 × 0.74 = 0.93U)
        //   budget = 0.5U: schaling = max(0.50, 1.0 - 0.5/2.50) = 0.80 → 0.74U
        //   budget = 1.0U: schaling = max(0.50, 1.0 - 1.0/2.50) = 0.60 → 0.56U
        //   budget = 2.0U: schaling = max(0.50, 1.0 - 2.0/2.50) = 0.50 → 0.47U (minimum 50%)
        // wffBudgetScaling minimum: normaal 0.50 maar bij hoge predicted peak
        // (>=11.0 mmol) wordt het minimum 0.65. Dit voorkomt dat de watching
        // frontload target te klein wordt juist als de piek hoog wordt verwacht.
        // Bij pred_peak>=12.5: minimum 0.75 voor nog meer ruimte.
        val wffScalingMin = when {
            peak.predictedPeak >= 12.5 -> 0.75
            peak.predictedPeak >= 11.0 -> 0.65
            else                       -> 0.50
        }
        // 28/07/2026 (herzien): gebruikt nu recentFrontloadBudget(now)
        // (kort-lopend, elk mechanisme) i.p.v. episodeBoostBudgetU (cumulatief,
        // alleen EarlyBoost) — zie kdoc bij recentFrontloadDoseU hierboven.
        // Was episodeBoostBudgetU: dat liet bij een lange maaltijd met veel
        // commits (28/07 17:00) het WFF-target onnodig ver afkalven, ook toen
        // de "recente frontload" allang niet meer relevant was.
        val recentFrontload = recentFrontloadBudget(now)
        val wffBudgetScaling = if (recentFrontload > 0.1) {
            (1.0 - recentFrontload / (config.maxSMB * 2.0)).coerceIn(wffScalingMin, 1.0)
        } else 1.0

        // ── Budget-nasleep tussen episodes (29/07/2026) ───────────────
        // Zie kdoc bij recentEpisodeCommits/recentEpisodeBudget() hierboven —
        // dempt WFF's DOELGROOTTE zelf naar rato van wat er in de laatste
        // RECENT_EPISODE_BUDGET_WINDOW_MIN (90) minuten al is gegeven, ook als
        // dat uit een net-afgesloten ANDERE episode kwam (23/7-incident:
        // hoofdgerecht → toetje, elk met een eigen, onwetende frontload-doel).
        //
        // Bewust alleen gaat gelden bij de EERSTE commit van een (nieuwe of
        // hervatte) episode (episodePeakCommitU<=1e-9 — zelfde "nog niks
        // gecommitteerd deze episode"-signaal als elders gebruikt, o.a.
        // AIGF-B/peak-anchor): zodra de episode zelf al commits heeft, doen
        // de bestaande, hierop toegesneden mechanismen (episodeBoostBudgetU/
        // late_decay_mul, én recentFrontload hierboven) al precies dit werk.
        // Zonder deze gate zou dit dubbelop tellen met die mechanismen.
        //
        // Bewust GEEN aparte IOB-rem (commitIobFactor verderop dempt al op
        // IOB an sich, zie de wffIobPenalty-verwijdering hierboven) — dit
        // reageert specifiek op RECENT GEGEVEN volume, niet op de resterende
        // IOB-hoeveelheid, wat een ander signaal is: bijv. IOB van 6 uur
        // geleden (grotendeels uitgewerkt qua glucose-effect, wel nog deels
        // IOB) hoort dit budget niet te raken, terwijl een net-afgesloten
        // episode van 15-80 min geleden dat wel moet.
        val recentEpisodeScaling = if (episodePeakCommitU <= 1e-9) {
            val budget = recentEpisodeBudget(now)
            if (budget > 0.1) (1.0 - budget / (config.maxSMB * 2.5)).coerceIn(0.40, 1.0) else 1.0
        } else 1.0
        // ── Watching consolidation: vergroot watching commits na grote frontload ──
        // Probleem: na een stage2 commit van bijv. 3.5U geeft het systeem 4-5
        // kleine watching commits (~0.70U elk) terwijl één geconsolideerde
        // tweede commit van ~1.5U effectiever zou zijn:
        //   - Insuline werkt eerder op de BG-stijging
        //   - Lagere IOB op de piek → minder hypo-staartrisico
        //
        // VEREENVOUDIGING 26/06/2026 (architectuurreview):
        // wffIobPenalty (was: extra IOB-rem specifiek voor watching-frontload)
        // is verwijderd. commitIobFactor verderop in de commit-formule dempt
        // al op basis van IOB — een tweede IOB-penalty hier is overtollig en
        // bleek de oorzaak van ongewenst kleine doses (0.10-0.15U) bij
        // maaltijden met moderate IOB (ratio 0.50-0.70), terwijl BG gewoon
        // doorsteeg naar 8+ mmol. De gecombineerde factor was 0.68× bij
        // iobRatio=0.60 (= 0.795 commitIobFactor × 0.860 wffIobPenalty),
        // nu nog 0.795× — één consistente IOB-rem via één mechanisme.

        // Probleem: na een stage2 commit van bijv. 3.5U geeft het systeem 4-5
        // kleine watching commits (~0.70U elk) terwijl één geconsolideerde
        // tweede commit van ~1.5U effectiever zou zijn:
        //   - Insuline werkt eerder op de BG-stijging
        //   - Lagere IOB op de piek → minder hypo-staartrisico
        //
        // Consolidatiefactor actief als:
        //   1. Grote frontload < 20 min geleden (lastEarlyBoostDoseU >= 1.5U)
        //   2. BG nog stijgend (slope >= 0.40 en recentSlope >= 2.0)
        //   3. iobRatio < 0.80 (voorkomen bij extreem hoge IOB)
        //   4. predictedPeak >= 8.5 (systeem verwacht nog substantiële stijging)
        //
        // Factor: 1.0 (geen effect) tot max 1.6 afhankelijk van hoe vroeg
        // we na de frontload zitten en hoe sterk de stijging is.
        // Na 20 min valt de factor lineair terug naar 1.0.
        val minsNaFrontload = lastEarlyBoostAt?.let {
            org.joda.time.Minutes.minutesBetween(it, now).minutes
        } ?: Int.MAX_VALUE
        // Consolidatievenster: 5-30 min (was 5-20)
        // Langere window zodat de hogere watching commits ook de cycli
        // op t=20-30 min bereiken — die zijn vanochtend nog relevant.
        val inConsolidationWindow = lastEarlyBoostDoseU >= 1.5 &&
            minsNaFrontload in 5..30 &&
            ctx.slope >= 0.40 &&
            ctx.recentSlope >= 2.0 &&
            ctx.iobRatio < 0.85 &&
            peak.predictedPeak >= 8.5
        val watchingConsolidationFactor = if (inConsolidationWindow) {
            // Lineair aflopend: t=5min → factor 1.6, t=30min → factor 1.0
            val t = ((minsNaFrontload - 5).toDouble() / 25.0).coerceIn(0.0, 1.0)
            1.6 - t * 0.6  // 1.6 → 1.0 over 25 minuten
        } else 1.0

        // In het consolidatievenster geldt dezelfde aanpak: geen aparte IOB-penalty,
        // commitIobFactor regelt de IOB-rem consistent voor alle commits.
        val watchingFrontloadTargetU =
            (config.maxSMB * config.watchingFrontloadFrac * wffBudgetScaling
                * recentEpisodeScaling * watchingConsolidationFactor)
                .coerceAtMost(config.maxSMB)

        // ── Delta-to-target ramp (05/07/2026) ──────────────────────
        // WatchingFrontload sprong voorheen in één cyclus van 0 naar de volle
        // watchingFrontloadTargetU zodra deltaToTarget de drempel passeerde —
        // een harde aan/uit-drempel. Vervangen door een kwadratische ease-in-
        // opbouw: vlak na de drempel blijft de dosis laag (WATCHING_DELTA_RAMP_FLOOR),
        // en pas naarmate deltaToTarget verder oploopt (over WATCHING_DELTA_RAMP_WIDTH
        // mmol) bouwt de dosis versneld op naar 100%. Dat geeft bedenktijd vlak over
        // de drempel (kan ruis/een tijdelijke uitschieter zijn) zonder de reactie bij
        // een duidelijke, aanhoudende stijging te vertragen.
        //
        // Alleen de DOSISHOOGTE wordt geraamd. De trigger zelf (watchingDeltaOk,
        // dus WANNEER WFF in aanmerking komt) blijft op dezelfde drempel — de
        // andere WFF-gates (slope/peakRise/iob) zijn hier niet door geraakt.
        val watchingDeltaRampX = ((ctx.deltaToTarget - config.watchingMinDeltaToTarget) / WATCHING_DELTA_RAMP_WIDTH)
            .coerceIn(0.0, 1.0)
        val watchingDeltaRampFrac = WATCHING_DELTA_RAMP_FLOOR +
            (1.0 - WATCHING_DELTA_RAMP_FLOOR) * watchingDeltaRampX * watchingDeltaRampX
        val watchingFrontloadTargetUEffective = watchingFrontloadTargetU * watchingDeltaRampFrac

        // ── Recente-omslag-veto (07/09/2026, de gebruiker) ────────────────
        // AANLEIDING: maaltijd 7/9 17:39 — WATCHING FRONTLOAD vulde om 18:44
        // nog bij richting zijn cumulatieve doel (~3,33U), terwijl de BG al
        // 3 cycli daalde (recentSlope -1,65, recentDelta5m -0,14) en de
        // hoofd-commit-motor daar al op 0,00 stond. watchingSlopeOk/
        // watchingDeltaOk kijken naar de TRAGERE slope/deltaToTarget en
        // zagen die omslag nog niet — MICRO RAMP (regel ~2707) en PRE-MEAL
        // RISE FLOOR (regel ~2083) hadden op exact datzelfde moment al wél
        // afgehaakt, want die gebruiken deze grenzen al langer. Dezelfde,
        // al bestaande MEAL_ABORT_*-grenzen hier hergebruikt i.p.v. nieuwe
        // getallen verzinnen.
        //
        // Backtest op een week productiedata (7 dagen, 2003 cycli): deze
        // regel blokkeert 24 van de 216 WFF-triggers (11%) — bij 15 daarvan
        // (63%) stond de hoofd-motor al op (nagenoeg) nul, dus WFF was daar
        // de enige reden voor een dosis. Vangt BEWUST NIET het randgeval
        // waarbij alleen de RUWE BG al één stap terugzakte maar
        // recentDelta5m/recentSlope deze grens nog niet raken (bijv. 18:39
        // in hetzelfde incident, en 2 vergelijkbare momenten elders die
        // week — samen 3x/week, kleine bedragen 0,08-0,26U) — dat vraagt
        // een ander signaal (afstand tot de eigen episode-piek) en is
        // bewust NIET in deze fix meegenomen, zie taak "18:39-type" voor
        // een eventuele latere, aparte uitwerking.
        val watchingRecentReversal =
            ctx.recentDelta5m <= MEAL_ABORT_DELTA5M ||
                ctx.recentSlope <= MEAL_ABORT_SLOPE_HR ||
                ctx.acceleration <= MEAL_ABORT_ACCEL

// 3) Echte triggerconditie
        val watchingFrontloadTriggered =
            watchingContextOk &&
                watchingSlopeOk &&
                watchingDeltaOk &&
                watchingPeakRiseOk &&
                watchingIobOk &&
                !watchingRecentReversal

        if (watchingRecentReversal && watchingContextOk && watchingSlopeOk &&
            watchingDeltaOk && watchingPeakRiseOk && watchingIobOk
        ) {
            status.append(
                "WATCHING FRONTLOAD geblokkeerd (recente omslag): " +
                    "Δ5m=${"%.2f".format(ctx.recentDelta5m)} " +
                    "recentSlope=${"%.2f".format(ctx.recentSlope)} " +
                    "accel=${"%.2f".format(ctx.acceleration)}\n"
            )
        }

// 4) ✅ LogRow velden gegroepeerd vullen (hier is alle info beschikbaar)
        logRow.watchingSlopeOk = watchingSlopeOk
        logRow.watchingDeltaOk = watchingDeltaOk
        logRow.watchingPeakRiseOk = watchingPeakRiseOk
        logRow.watchingIobOk = watchingIobOk
        // Logt de daadwerkelijk toegepaste (na-ramp) waarde — het ceiling-bedrag
        // vóór de ramp staat in de status-tekst hieronder voor analysedoeleinden.
        logRow.watchingFrontloadTargetU = watchingFrontloadTargetUEffective
        logRow.watchingFrontloadTriggered = watchingFrontloadTriggered

        // Log WFF hypo-blokkade zodat het zichtbaar is in de CSV
        if (wffHypoBlokkade) {
            status.append(
                "WFF-HYPO-BLOKKADE: proj=${
                    "%.1f".format(hypoNoInsulinProjection)
                } < floor=${
                    "%.1f".format(config.hypoBlockThreshold)
                } → WFF niet gevuurd\n"
            )
        }

// 5) Pas dosing toe als triggered
        if (recentEpisodeScaling < 0.99) {
            status.append(
                "BUDGET-NASLEEP: WFF-doel gedempt ×${"%.2f".format(recentEpisodeScaling)} " +
                    "(${"%.2f".format(recentEpisodeBudget(now))}U al gegeven in laatste " +
                    "$RECENT_EPISODE_BUDGET_WINDOW_MIN min, incl. evt. vorige episode)\n"
            )
        }
        if (watchingFrontloadTriggered) {
            // 06/09/2026 (de gebruiker) — shortfall i.p.v. herhaalde volle vloer.
            // AANLEIDING: maaltijd 6/9 18:34, waarbij de Early Confidence Boost om
            // 18:49 al 3,32U had afgeleverd (early_target_u=5,38, commit_dose_final=3,33),
            // en late_decay_mul daarna terecht naar 0,04-0,12 kelderde (18:54-19:04).
            // Toch werd de vloer hieronder om 19:09 ÉN 19:14 allebei nog een keer
            // opgetrokken naar het volle ceiling (3,58U), zonder te kijken naar wat
            // er in de tussentijd al was gegeven — netto 1,60U + 3,21U extra terwijl
            // IOB intussen al van 4,40 naar 5,78 (ratio 0,40→0,53) was gestegen. De
            // vloer was dus een "geef minstens X" i.p.v. een "vul aan tot X", en kon
            // daardoor hetzelfde doel meerdere keren optellen bovenop wat al uit was.
            //
            // FIX: trek af wat er deze episode/segment al daadwerkelijk is gegeven
            // (episodeCumulativeCommandedU — dezelfde teller die elders al als "hoeveel
            // is er al uit"-referentie dient en die al correct reset bij een nieuwe
            // episode/re-entry). De vloer vult dan alleen het resterende gat tot de
            // ceiling, in plaats van de ceiling telkens opnieuw als ondergrens te
            // herhalen. Bij een oprecht grote/aanhoudende maaltijd waar de ceiling
            // zelf blijft meegroeien (predictedPeak loopt verder op) blijft een
            // tweede, aanvullende dosis nog steeds mogelijk — alleen het dubbel-
            // tellen verdwijnt.
            val wffAlreadyDeliveredU = episodeCumulativeCommandedU
            val wffShortfallU = (watchingFrontloadTargetUEffective - wffAlreadyDeliveredU).coerceAtLeast(0.0)

            if (finalDose < wffShortfallU) {
                status.append(
                    "WATCHING FRONTLOAD: " +
                        "${"%.2f".format(finalDose)}→${"%.2f".format(wffShortfallU)}U " +
                        "(ceiling=${"%.2f".format(watchingFrontloadTargetU)}U " +
                        "al_gegeven=${"%.2f".format(wffAlreadyDeliveredU)}U " +
                        "ramp=${"%.0f".format(watchingDeltaRampFrac * 100)}%)\n"
                )
                finalDose = wffShortfallU
            } else if (wffAlreadyDeliveredU > 0.01) {
                status.append(
                    "WATCHING FRONTLOAD: al gedekt (al_gegeven=${"%.2f".format(wffAlreadyDeliveredU)}U " +
                        ">= ceiling=${"%.2f".format(watchingFrontloadTargetUEffective)}U), vloer niet toegepast\n"
                )
            }
        }
        doseCutTrace.mark("WATCHING_FRONTLOAD", finalDose)


// ─────────────────────────────────────────────
// 9️⃣ Meal detectie & commit/observe + peak suppression + re-entry
// ─────────────────────────────────────────────


        val firstCommitBypass =
            lastCommitAt == null && mealSignal.state == MealState.CONFIRMED

        // ── Cooldown-bypass bij bevestigde aanhoudende stijging (22/07/2026) ──
        // AANLEIDING (maaltijd 22/07 05:07): sustainedHighSlopeMinutes haalde de
        // VROEGE_STIJGING_SUSTAIN_MIN-drempel (15m) al om 04:47 (msms=9), maar
        // ctx.consistency bleef tot 05:07 (msms=29) onder episodeMinConsistency
        // (0.45) — pas op dát exacte moment waren alle voorwaarden van
        // vroegeStijgingBevestigd (zie verderop) eindelijk vervuld. Maar precies
        // die cyclus was commitAllowed al FALSE door de gewone cooldown (het
        // vorige commit was 4 minuten eerder) — dus het hele commit-blok
        // (inclusief de vroege-stijging-reset zelf) draaide niet, en de vervroegde,
        // weloverwogen commit die hier hoorde te vallen kwam er domweg niet.
        // In plaats daarvan viel de beslissing terug op het ongetemperde
        // energiemodel-pad (zie de v18-fix bij lastKnownLateDecayMul hierboven,
        // die dat pad inmiddels wel afremt — maar dat is een vangnet, geen
        // vervanging voor de eigenlijke, bewust vervroegde commit).
        //
        // OPLOSSING: dezelfde vier voorwaarden als vroegeStijgingBevestigd
        // hieronder (bewust gedupliceerd — dit is de enige manier om ze vóór de
        // cooldown-poort te laten meewegen) mogen de cooldown net als
        // firstCommitBypass opzij zetten. Vuurt hierdoor precies op het moment
        // dat de aanhoudende stijging statistisch bevestigd is, i.p.v. te
        // wachten tot de cooldown toevallig ook net verstreken is — en gaat via
        // het gewone, beredeneerde commit-pad (dus mét de bestaande
        // lateDecayMul=1.0-reset van vroegeStijgingNuVoorHetEerst), niet via het
        // ongetemperde noodpad.
        val curveConfirmtOmslagVoorBypass =
            ctx.curveFitR2 >= CURVE_FIT_MIN_R2 && ctx.curveAcceleration <= 0.0
        val vroegeStijgingBypass =
            sustainedHighSlopeMinutes >= VROEGE_STIJGING_SUSTAIN_MIN &&
                ctx.consistency >= config.episodeMinConsistency &&
                ctx.acceleration > 0.0 &&
                !curveConfirmtOmslagVoorBypass &&
                !vroegeStijgingBevestigdUsedThisEpisode

        val episodeMinutesForCommit =
            mealEpisodeStartTime?.let {
                org.joda.time.Minutes.minutesBetween(it, now).minutes
            } ?: 999

        val commitAllowed = firstCommitBypass || vroegeStijgingBypass ||
            canCommitNow(now, ctx, config, episodeMinutesForCommit)
        logRow.commitAllowed = commitAllowed
        if (vroegeStijgingBypass) {
            status.append(
                "VROEGE-STIJGING COOLDOWN-BYPASS: sustained=${sustainedHighSlopeMinutes.toInt()}m " +
                    "consistency=${"%.2f".format(ctx.consistency)}\n"
            )
        }
// ─────────────────────────────────────────────
// 🧠 LEARNING: commit fraction (single source)
// ─────────────────────────────────────────────

        val baseCommitFraction =
            if (mealSignal.state != MealState.NONE) {
                val raw = computeCommitFraction(signal = mealSignal, config = config)
                // 12/09/2026 -- zie kdoc bij MEAL_CONFIRM_MIN_RISE_EVIDENCE
                // hierboven (16:49-incident). Dit is de stap die de dosis
                // daadwerkelijk verkleint: lateDecayMul zelf grijpt bij het
                // EERSTE echte commit van een episode niet aan (die rem is
                // pas actief vanaf commitNr>1, zie lateDecayActive verderop),
                // dus de vrijstelling voor een episode zonder eerdere
                // levering moet hier, aan de bron, gedempt worden als er
                // geen echte stijging/acceleratie-bewijslast achter zit --
                // anders blijft zo'n moment gewoon de volle, ongetemperde
                // fractie houden. Alleen van toepassing op het eerste echte
                // commit (!episodeAnyRealDeliveryDone); latere commits in
                // dezelfde episode worden al door lateDecayMul/de overige
                // afbouw-mechanismen afgeremd.
                val riseEvidenceDamp =
                    if (!episodeAnyRealDeliveryDone && mealSignal.riseEvidence < MEAL_CONFIRM_MIN_RISE_EVIDENCE) {
                        val damp = (mealSignal.riseEvidence / MEAL_CONFIRM_MIN_RISE_EVIDENCE)
                            .coerceIn(MEAL_LOW_EVIDENCE_MIN_DAMP, 1.0)
                        status.append(
                            "EERSTE-COMMIT RISE-EVIDENCE DEMPING: riseEvidence=${"%.2f".format(mealSignal.riseEvidence)} " +
                                "< ${"%.2f".format(MEAL_CONFIRM_MIN_RISE_EVIDENCE)} -> fractie x${"%.2f".format(damp)}\n"
                        )
                        damp
                    } else 1.0
                raw * riseEvidenceDamp
            } else 0.0
        logRow.baseCommitFraction = baseCommitFraction

        val aggr = computeMealAggression(
            ctx, peak, mealSignal, config,
            earlyPeakBiasMmol = config.earlyPeakBiasMmol,
            minutesSinceMealStart = episodeMinutesForCommit,
            now = now
        )
        status.append(aggr.reason + "\n")

// aggression → multiplier 0.85 .. 1.25 (mild, safe)
// (als je agressiever wil: max 1.35)
        val aggrMul = lerp(0.85, 1.25, aggr.a)
        logRow.mealAggressionA = aggr.a
        logRow.mealAggressionMul = aggrMul
        // 22/07/2026: reason ook gestructureerd loggen i.p.v. alleen in
        // de vrije status-tekst — makkelijker filteren/analyseren achteraf.
        // ";" vervangen als vangnet tegen CSV-delimiter-breuk (dit format
        // bevat er in de praktijk geen, maar geen aanname hierop laten steunen).
        logRow.mealAggressionReason = aggr.reason.replace(";", ",")

        val commitFraction = (baseCommitFraction * aggrMul).coerceIn(0.0, 1.0)


        var didCommitThisCycle = false
        // v147: de commit-dosis zoals die bedoeld was, vóór de latere remmen (zie teller-correctie na de post-hypo rem).
        var commitIntendedThisCycle = 0.0

        status.append(mealSignal.reason + "\n")
        status.append("CommitAllowed=${if (commitAllowed) "YES" else "NO"}\n")

        var commandedDose = finalDose
        // 13/07/2026 — zie taper-clamp hieronder: onderscheidt een dosis die
        // de taper-aware commit-branch zelf al bewust heeft berekend van de
        // ongetemperde finalDose-fallback, zodat de universele clamp alleen die
        // laatste raakt en legitieme vroege ramp-up-commits niet onderdrukt.
        var commandedDoseIsFromCommit = false

        // 22/07/2026: erft lastKnownLateDecayMul i.p.v. een neutrale
        // 1.0 — zie kdoc bij de declaratie hierboven. Wordt hieronder in het
        // commit-blok overschreven zodra dat blok wél draait; anders blijft
        // de laatst bekende, echte afbouwstand van kracht voor de taper-clamp.
        var lateDecayMul = lastKnownLateDecayMul

        // ── Anti-drip: kleine correcties niet elke cyclus ──
        if (commandedDose > 0.0 &&
            commandedDose <= config.smallCorrectionMaxU &&
            mealSignal.state == MealState.NONE &&
            earlyDose.stage == 0   // ⬅️ EARLY DOSE UITZONDEREN
        ) {
            val minutesSinceSmall = minutesSince(lastSmallCorrectionAt, now)
            if (minutesSinceSmall < config.smallCorrectionCooldownMinutes) {
                status.append("SmallCorrectionCooldown: ${minutesSinceSmall}m < ${config.smallCorrectionCooldownMinutes}m → dose=0\n")
                commandedDose = 0.0
            } else {
                lastSmallCorrectionAt = now
            }
        }
        doseCutTrace.mark("SMALL_CORRECTION_COOLDOWN", commandedDose)


// 9a) Peak/absorption suppression: stop of reduce rond/na piek

        if (suppressForPeak) {
            // 07/11/2026: bij reden ABSORPTION schaalt de factor glijdend van absorptionDoseFactor naar 1,0
            // met de release (hoge BG, weinig IOB, niet dalend). 13/12/2026: ook bij PEAK_IOB_BRAKE
            // (Rick 10/12: BG 12,2 vlak, IOB-ratio 0,3, 3 uur lang dosis ~8%). Andere redenen blijven ongewijzigd.
            val suppressFactor = if (postPeak.suppressReason == "ABSORPTION" ||
                (postPeak.suppressReason == "PEAK_IOB_BRAKE" && !postPeak.sensorBlip))
                AbsorptionSuppressRelease.doseFactor(config.absorptionDoseFactor, postPeak.absorptionRelease)
            else config.absorptionDoseFactor
            val reduced = (finalDose * suppressFactor).coerceAtLeast(0.0)
            commandedDose = reduced
            status.append("ABSORBING/PEAK: suppression → ${"%.2f".format(commandedDose)}U\n")
            logRow.guardPeakLimited = true
            doseCutTrace.mark("PEAK_SUPPRESSION", commandedDose)
        }

// 9b) Re-entry: tweede gang (mag suppression overrulen als het écht weer stijgt)
        val reentry = isReentrySignal(ctx, now, config)
        // 18/09/2026 -- diagnostiek, zie kdoc bij vroegeStijgingBevestigdThisCycle
        // hierboven. Deze loopt elke cyclus (niet binnen effectiveCommitAllowed),
        // dus hier direct gezet, niet vooraf gereset.
        reentryActiveThisCycle = reentry
        if (reentry) {
            // nieuw segment binnen episode
            // Bewaar boostCommitCount — re-entry is een nieuw segment binnen
            // dezelfde maaltijdepisode, eerdere boosts tellen nog steeds mee.
            prePeakImpulseDone = false
            lastSegmentAt = now
            // 15/08/2026: zie kdoc bij de declaratie hierboven. Onschadelijk
            // om dit elke cyclus te herhalen zolang reentry=true blijft — zodra de
            // eerste echte commit van dit segment daadwerkelijk vuurt, wordt dit
            // verderop op true gezet EN triggert dat via lastReentryCommitAt de
            // cooldown in isReentrySignal(), waarna reentry vanzelf weer false
            // wordt (dus geen herhaald "gratis" commit binnen hetzelfde segment).
            episodeAnyRealDeliverySinceReentry = false
            val savedBoostCountReentry = earlyDose.boostCommitCount
            earlyDose = EarlyDoseContext()
            earlyDose.boostCommitCount = savedBoostCountReentry
            earlyConfirmDone = false
            sensorBlipStreakCount = 0
            explosiveRiseBoostCycles = 0
            recentBgHistory.clear()
            recentCurveFitR2History.clear()
            recentCurveFitR2HistorySkipNext = true
            peakBrakeWasActiveLastCycle = false
            prevRawDecelForBrake = false

            status.append("SEGMENT: re-entry → new impulse window\n")
        }
// 🔒 POST-PEAK COMMIT BLOCK: nooit committen na curve-omkeer
        val postPeakCommitBlocked = postPeak.commitBlocked && !reentry
        if (postPeakCommitBlocked) status.append("POST-PEAK: commit blocked\n")

// 9c) Commit logic (alleen als we niet in peak-suppress zitten, OF als re-entry waar is)
        val allowCommitPath =
            ((!suppressForPeak) || reentry) &&
                !postPeakCommitBlocked



        val fastCarbOverride =
            config.enableFastCarbOverride &&
                peak.predictedPeak >= 12.0 &&
                ctx.slope >= 1.5 &&
                ctx.acceleration >= 0.25 &&
                ctx.consistency >= config.minConsistency


        val mealForCommit =
            mealSignal.state != MealState.NONE || fastCarbOverride

        if (fastCarbOverride) {
            status.append("FAST-CARB override: mealForCommit=TRUE\n")
        }

        return CommitGateResult(
            finalDose = finalDose,
            allowCommitPath = allowCommitPath,
            commandedDose = commandedDose,
            commandedDoseIsFromCommit = commandedDoseIsFromCommit,
            commitAllowed = commitAllowed,
            commitFraction = commitFraction,
            commitIntendedThisCycle = commitIntendedThisCycle,
            didCommitThisCycle = didCommitThisCycle,
            lateDecayMul = lateDecayMul,
            mealForCommit = mealForCommit,
            reentry = reentry
        )
    }

    /**
     * Last part of getAdvice: fills the CSV log row and stores it. No dose is changed here.
     * Moved without changes from getAdvice (v173 split). The golden test must stay at 0 differences.
     */
    private fun writeCycleLog(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        now: DateTime,
        status: StringBuilder,
        logRow: FCLvNextCsvLogRow,
        decision: DecisionResult,
        early: EarlyDoseDecision,
        postPeak: PostPeakSummary,
        downGate: DowntrendGate,
        accessLevel: DoseAccessLevel,
        rescueSignal: RescueSignal,
        aigfEnabled: Boolean,
        aigfARawResult: FclActivitySensitivity.AigfResult,
        aigfBRawResult: FclActivitySensitivity.AigfResult,
        aigfSmoothedAPct: Double,
        energy: Double,
        energyTotal: Double,
        rawDose: Double,
        stagnationBoost: Double,
        iobFactor: Double,
        peakIobBoost: Double,
        boostedIobRatio: Double,
        predictedPeak: Double,
        finalDose: Double,
        commandedDose: Double,
        commitFraction: Double,
        lateDecayMul: Double,
        minutesSinceCommit: Int,
        suppressForPeak: Boolean,
        reentry: Boolean,
        earlyResetThisCycle: Boolean,
        effectiveBolus: Double,
        effectiveBasalRate: Double,
        effectiveDeliveredNow: Double,
        shouldDeliver: Boolean
    ) {
        logRow.effectiveISF = input.effectiveISF
        logRow.gain = config.gain
        logRow.energyBase = energy
        logRow.energyTotal = energyTotal



        logRow.stagnationActive = stagnationBoost > 0.0
        logRow.stagnationBoost = stagnationBoost


        logRow.rawDose = rawDose
        logRow.iobFactor = iobFactor
        logRow.normalDose = finalDose

        logRow.earlyStage = earlyDose.stage
        logRow.earlyConfidence = earlyDose.lastConfidence
        logRow.earlyTargetU = early.targetU
        // earlyBoost velden — waren altijd default (1.0/false/0) omdat ze niet werden gezet
        logRow.earlyBoostActive  = early.boostActive
        logRow.earlyBoostFactor  = early.effectiveBoostFactor
        logRow.earlyBoostCount   = early.boostCommitNr

        // Basisvelden die ook ontbraken
        logRow.isNight  = input.isNight
        logRow.bg       = ctx.input.bgNow
        logRow.target   = ctx.input.targetBG

        logRow.mealState = mealSignal.state.name
        logRow.commitFraction = commitFraction

        logRow.minutesSinceCommit = minutesSinceCommit

        logRow.peakState = peak.state.name
        logRow.predictedPeak = predictedPeak
        logRow.peakIobBoost = peakIobBoost
        logRow.effectiveIobRatio = boostedIobRatio

        logRow.peakMaxSlope = peak.maxSlope
        logRow.peakMomentum = peak.momentum
        logRow.peakRiseSinceStart = peak.riseSinceStart
        logRow.peakEpisodeActive = peakEstimator.active

        logRow.lateDecayMul = lateDecayMul
        // BUGFIX (11/07/2026): stond hier als episodeCommitCount (zonder
        // +1), terwijl de beslissing zelf (cappedFinalDose, decayFloor) intern
        // commitNr = episodeCommitCount + 1 gebruikt. Het gelogde getal liep
        // dus structureel 1 achter op wat er echt gebeurde — verwarrend bij
        // het terugkijken in de CSV (bijv. "commit_nr=4" terwijl er intern al
        // met commit 5 werd gerekend). Puur een logging-correctie, geen
        // gedragswijziging: de dosering zelf was hier nooit fout, alleen het
        // getal dat ervan werd getoond.
        logRow.episodeCommitNr = episodeCommitCount + 1
        logRow.bgStijgtNogFors = lastBgStijgtNogFors
        logRow.commitNrUsed = lastCommitNrUsed
        logRow.suppressForPeak = suppressForPeak
        logRow.absorptionActive = isInAbsorptionWindow(now, config)
        logRow.peakIobBrakeActive = postPeak.peakBrake.reason != "NONE"
        logRow.reentrySignal = reentry
        logRow.decisionReason = decision.reason

        // ── V5: suppress/lockout redenen ──
        logRow.suppressReason = postPeak.suppressReason
        logRow.lockoutReason = postPeak.lockoutReason
        logRow.commitBlockReason = postPeak.commitBlockReason

        // ── V5: marges tot drempels ──
        val dynamicIobThresholdForLog = (0.30 + 0.07 * ctx.deltaToTarget).coerceIn(0.30, 0.70)
        logRow.iobMarginToBrake = ctx.iobRatio - 0.62
        logRow.iobMarginToLockout = ctx.iobRatio - dynamicIobThresholdForLog
        logRow.predMarginToWatching = predictedPeak - 9.0
        logRow.predMarginToTarget = predictedPeak - 10.0
        logRow.slopeMarginToBrake = ctx.slope - 0.50

        // ── V5: peak internals ──
        logRow.predictedPeakBallistic = peak.predictedPeakBallistic
        logRow.futureDrop60 = peak.futureDrop60
        logRow.peakFloorActive = peak.peakFloorActive
        logRow.peakFloorValue = peak.peakFloorValue
        logRow.hEff = peak.hEff
        logRow.iobScaleUsed = peak.iobScaleUsed
        logRow.vUsed = peak.vUsed

        // ── V5: doseerruimte ──
        logRow.iobHeadroom = (input.maxIOB - input.currentIOB).coerceAtLeast(0.0)
        logRow.doseSuppressedU = if (suppressForPeak && finalDose > commandedDose)
            finalDose - commandedDose else 0.0
        logRow.peakApproachActive = logRow.peakApproachFactor < 1.0 - 1e-9
        logRow.earlyResetThisCycle = earlyResetThisCycle
        logRow.downtrendLocked = downGate.locked
        logRow.sensorBlipActive = postPeak.sensorBlip

        logRow.doseAccess = accessLevel.name


        logRow.pred60 = rescueSignal.pred60
        logRow.rescueState = rescueSignal.state.name
        logRow.rescueConfidence = rescueSignal.confidence
        logRow.rescueReason = rescueSignal.reason


        logRow.finalDose = finalDose
        logRow.commandedDose = commandedDose
        storeCoverDecayEvent(now.millis, commandedDose)
        DoseCutLog.record(context, now.millis, doseCutTrace)
        // 15/11/2026: one short sentence about why the dose is smaller than it could be. Text only.
        DoseCutExplain.sentence(doseCutTrace.topLayer(), doseCutTrace.topCutU())?.let { status.append("WAAROM MINDER: $it\n") }
        // 12/10/2026 — herstel-buffer (REBOUND_*): onthoud de uiteindelijke dosis van deze cyclus.
        if (commandedDose > 0.0) {
            ctx.input.bgHistory.maxOfOrNull { it.first.millis }?.let { reboundDoseLog.addLast(it to commandedDose) }
            // 21/12/2026: same moment, own deque. This IS what left the pump this cycle; see RecentDeliveryTaper.
            recentDoseLog.addLast(now.millis to commandedDose)
            while (recentDoseLog.isNotEmpty() &&
                now.millis - recentDoseLog.first().first > (RecentDeliveryTaper.WINDOW_MIN * 60_000.0).toLong()
            ) {
                recentDoseLog.removeFirst()
            }
        }
        // 15/08/2026 — zie kdoc bij DOSE_RATIO_THRESHOLD/episodeCumulativeCommandedU
        // hierboven. Bewust hier, ná alle guards (hypo-rechttrekking, topGuard,
        // postpeak lockout, post-hypo-brake) die commandedDose nog konden
        // wijzigen — dit IS de daadwerkelijk afgeleverde hoeveelheid deze cyclus.
        episodeCumulativeCommandedU += commandedDose
        episodeMaxDeltaTargetSoFar = maxOf(episodeMaxDeltaTargetSoFar, ctx.deltaToTarget)
        logRow.deliveredTotal = effectiveDeliveredNow
        logRow.externalBolusU = input.externalBolusU
        // Update prevFclDose voor externe bolus detectie volgende cyclus
        prevFclDoseForExternalDetect = effectiveDeliveredNow
        logRow.bolus = effectiveBolus
        logRow.basalRate = effectiveBasalRate

        logRow.reserveU = reservedInsulinU
        logRow.reserveAction = reserveActionThisCycle
        logRow.reserveDeltaU = reserveDeltaThisCycle
        logRow.reserveAgeMin =
            if (reserveAddedAt != null)
                org.joda.time.Minutes.minutesBetween(reserveAddedAt, now).minutes
            else -1

        logRow.shouldDeliver = shouldDeliver

        // Diagnose-uitbreiding (16/07/2026) — zie FCL_CODE_VERSION/
        // isFirstCycleSinceInit hierboven, en de kdoc bij AIGF/
        // episodePeakCommitU elders in dit bestand. aigfPct is bewust de
        // TOEGEPASTE (gladgestreken) waarde, niet aigfARawResult.aigf — dat is
        // ook wat dosering/status daadwerkelijk gebruiken.
        // 28/07/2026 (herzien): logRow/CSV heeft nog maar één AIGF-kolom
        // (geen DB-migratie voor dit onderzoek) — die toont component A
        // (continu, elke cyclus vers). Component B's bevroren waarde en de
        // wakker-weging staan bij elk commit al volledig uitgeschreven in de
        // status-tekst hierboven (→ decision_reason-kolom), dat was voor de
        // analyse van dit incident al genoeg.
        logRow.aigfPct = aigfSmoothedAPct
        logRow.aigfActive = aigfEnabled
        logRow.aigfReason = if (aigfARawResult.active) "" else aigfARawResult.reasonNl
        // 16/08/2026: component B nu ook apart loggen — zie kdoc bij
        // lastSmoothedAigfBPct/FCLvNextCsvLogRow.aigfBPct.
        logRow.aigfBPct = episodeAigfBPct
        logRow.aigfBActive = aigfEnabled
        logRow.aigfBReason = if (aigfBRawResult.active) "" else aigfBRawResult.reasonNl
        logRow.episodePeakCommitU = episodePeakCommitU

        cycleLogRepository.insert(logRow.toEntity())
    }

    private class BaseDoseResult(
        val decidedDose: Double,
        val decision: DecisionResult,
        val energy: Double,
        val energyTotal: Double,
        val rawDose: Double,
        val stagnationBoost: Double
    )

    /**
     * Stage 1 of getAdvice: energy model, raw dose and the decision layer.
     * Moved without changes from getAdvice (v173 split). The golden test must stay at 0 differences.
     */
    private fun computeBaseDose(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        status: StringBuilder
    ): BaseDoseResult {
        // ─────────────────────────────────────────────
        // 3️⃣ Energie-model (positie + snelheid + versnelling)
        // ─────────────────────────────────────────────
        val energyResult = calculateEnergy(
            ctx = ctx,
            kDelta = config.kDelta,
            kSlope = config.kSlope,
            kAccel = config.kAccel,
            config = config
        )
        var energy = energyResult.total

        // ─────────────────────────────────────────────
        // 🐌 SNELLE-AFREMMING DEMPING (27/07/2026)
        // ─────────────────────────────────────────────
        // AANLEIDING: maaltijd 27/07 18:44-20:33, cyclus 19:18. calculateEnergy()
        // hierboven gebruikt ctx.slope — het gladde/tragere signaal — voor de
        // "snelheid"-component. Bij 19:18 stond ctx.slope nog op 2,65 (nog
        // hoog, door de voorgaande snelle stijging) terwijl ctx.recentSlope
        // in DIEZELFDE cyclus al was ingestort naar 0,44: de stijging vlakte
        // zichtbaar af, maar energy "wist" dat nog niet en bleef een
        // substantiële dosis (0,55U geleverd) aansturen. downGate hieronder
        // (updateDowntrendGate) vangt dit niet — die reageert pas op een
        // NEGATIEVE recentSlope/recentΔ5m (een echte daling), niet op een
        // sterke terugval vanaf een hogere recentSlope terwijl de trend zelf
        // nog (net) positief is.
        //
        // Fix: een kleine, uitsluitend DEMPENDE (nooit versterkende) factor
        // op energy zodra ctx.recentSlope ver onder ctx.slope is weggezakt.
        // Geen meercyclus-bevestiging (zie kdoc bij FAST_LANE_CONFIRM_CYCLES
        // hierboven) — de strengheid zit in de drie-voorwaardige AND in
        // computeFastLaneDampening(). Alleen relevant bij een reeds
        // duidelijke stijging/druk (ctx.slope hoog genoeg, ctx.deltaToTarget
        // > 0.3) — anders is er niets om te overschatten.
        // Hergebruikt rapidDecelConfirm/rapidDecelLocked (al gedeclareerd,
        // al gereset op de 3 episode-grens-plekken, maar tot nu toe nooit
        // daadwerkelijk bijgewerkt — kennelijk eerder als scaffolding
        // aangelegd voor precies dit doel).
        val fastLaneDampening = computeFastLaneDampening(ctx, rapidDecelConfirm)
        rapidDecelConfirm = fastLaneDampening.confirmCount
        rapidDecelLocked = fastLaneDampening.locked
        if (fastLaneDampening.locked) {
            energy *= fastLaneDampening.mul
            status.append(fastLaneDampening.reason + "\n")
        }

        // ─────────────────────────────────────────────
        // 🔒 ENERGY EXHAUSTION GATE (post-rise hard stop)
        // ─────────────────────────────────────────────
        val energyExhausted =
            ctx.deltaToTarget >= 4.5 &&            // duidelijk boven target
                ctx.acceleration in -0.05..0.05 &&             // versnelling vrijwel weg
                ctx.slope >= 0.8 &&                     // slope hoog door historie
                ctx.iobRatio >= 0.55 &&                 // al voldoende insulin aan boord
                ctx.consistency >= config.minConsistency



        if (energyExhausted) {
            status.append("ENERGY EXHAUSTED (log-only)\n")
            // energy blijft onaangetast
        }

        val stagnationBoost =
            calculateStagnationBoost(ctx, config)

        val energyTotal = energy + stagnationBoost

        status.append(
            "StagnationBoost=${"%.2f".format(stagnationBoost)}\n"
        )


        // ─────────────────────────────────────────────
        // 4️⃣ Ruwe dosis uit energie
        // ─────────────────────────────────────────────
        val rawDose = energyToInsulin(
            energy = energyTotal,
            effectiveISF = input.effectiveISF,
            config = config
        )
        status.append("RawDose=${"%.2f".format(rawDose)}U\n")

        // ─────────────────────────────────────────────
        // 5️⃣ Beslissingslaag (hard stop / force / soft allow)
        // ─────────────────────────────────────────────
        val decision = decide(ctx)

        val decidedDose = when {
            !decision.allowed -> 0.0
            decision.force -> rawDose
            else -> rawDose * decision.dampening
        }

        status.append(
            "Decision=${decision.reason} → ${"%.2f".format(decidedDose)}U\n"
        )

        return BaseDoseResult(
            decidedDose = decidedDose,
            decision = decision,
            energy = energy,
            energyTotal = energyTotal,
            rawDose = rawDose,
            stagnationBoost = stagnationBoost
        )
    }

    private class MealCommitResult(
        val commandedDose: Double,
        val commandedDoseIsFromCommit: Boolean,
        val commitIntendedThisCycle: Double,
        val didCommitThisCycle: Boolean,
        val lateDecayMul: Double
    )

    /**
     * Stage 4 of getAdvice: the meal commit engine (commit gates, commit dose, taper, caps).
     * Moved without changes from getAdvice (v173 split). The golden test must stay at 0 differences.
     */
    private fun applyMealCommit(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        trend: TrendDecision,
        now: DateTime,
        status: StringBuilder,
        logRow: FCLvNextCsvLogRow,
        downGate: DowntrendGate,
        accessLevel: DoseAccessLevel,
        aigfEnabled: Boolean,
        allowCommitPath: Boolean,
        mealForCommit: Boolean,
        reentry: Boolean,
        commitAllowed: Boolean,
        commitFraction: Double,
        commitIobFactor: Double,
        earlyFiredThisCycle: Boolean,
        finalDose: Double,
        hypoNoInsulinProjection: Double,
        postPeak: PostPeakSummary,
        prePeakCommitWindow: Boolean,
        predictedPeak: Double,
        recentCurveFitR2Min: Double,
        stepDecelBrake: Double,
        peakCategory: PeakCategory,
        commandedDoseIn: Double,
        commandedDoseIsFromCommitIn: Boolean,
        commitIntendedThisCycleIn: Double,
        didCommitThisCycleIn: Boolean,
        lateDecayMulIn: Double
    ): MealCommitResult {
        var commandedDose = commandedDoseIn
        var commandedDoseIsFromCommit = commandedDoseIsFromCommitIn
        var commitIntendedThisCycle = commitIntendedThisCycleIn
        var didCommitThisCycle = didCommitThisCycleIn
        var lateDecayMul = lateDecayMulIn

        if (downGate.locked) {
            status.append("DOWNTREND: commit skipped (LOCKED)\n")
        } else if (allowCommitPath && mealForCommit) {

            val accelFirst = accelFirstCommitTrigger(
                ctx = ctx,
                peak = peak,
                mealSignal = mealSignal,
                config = config,
                prePeakCommitWindow = prePeakCommitWindow,
                trend = trend
            )
            status.append(accelFirst.reason + "\n")

            val allowCommitBoost = accelFirst.ok


            // v91 — trickle-gate, zie kdoc bij LATE_DECAY_DEEP_THRESHOLD hierboven.
            // Levend (elke cyclus opnieuw bepaald, GEEN permanente vlag): alleen
            // actief als lateDecayMul (stand bij binnenkomst deze cyclus, vóór de
            // eventuele herberekening verderop) al diep is EN delta_target nu geen
            // nieuwe episode-high zet — dus aantoonbaar voorbij een lokaal omslagpunt,
            // niet zomaar "veel commits gehad terwijl de stijging nog doorzet".
            val trickleGateActive =
                lastKnownLateDecayMul <= LATE_DECAY_DEEP_THRESHOLD &&
                    ctx.deltaToTarget <= episodeMaxDeltaTargetSoFar
            val effectiveCommitAllowed =
                if (reentry) true
                else if (trickleGateActive) false
                else commitAllowed
            logRow.effectiveCommitAllowed = effectiveCommitAllowed
            if (trickleGateActive && !reentry && commitAllowed) {
                status.append(
                    "TRICKLE-GATE (v91): commit geblokkeerd - lateDecayMul=${"%.2f".format(lastKnownLateDecayMul)} " +
                        "deltaToTarget=${"%.2f".format(ctx.deltaToTarget)} <= episodeMax=${"%.2f".format(episodeMaxDeltaTargetSoFar)}\n"
                )
            }

            status.append(
                "EffectiveCommitAllowed=${if (effectiveCommitAllowed) "YES" else "NO"}\n"
            )

            if (effectiveCommitAllowed) {

                // 18/09/2026 -- reset naar neutraal VOORDAT dit blok verder rekent,
                // zie kdoc bij vroegeStijgingBevestigdThisCycle hierboven. Zo blijft
                // een cyclus die dit blok wél draait maar (nog) niet tot aan
                // vroegeStijgingBevestigd komt (bijv. vroege return elders) niet met
                // een verouderde waarde van een vorige cyclus in de CSV staan.
                vroegeStijgingBevestigdThisCycle = false
                vroegeStijgingUsedThisEpisodeThisCycle = false
                vroegeStijgingRampFracThisCycle = 0.0
                recentSensorNoiseThisCycle = false
                accelDecliningFromRisePeakThisCycle = false
                curveConfirmtOmslagThisCycle = false

                val zoneFactor = commitFractionZoneFactor(ctx.deltaToTarget, ctx.input.bgNow, mealActive = mealForCommit)
                logRow.commitZoneFactor = zoneFactor
                val fraction =
                    (commitFraction * zoneFactor * config.maxCommitFractionMul)
                        .coerceIn(0.0, 1.0)

                status.append(
                    "CommitFraction: base=${"%.2f".format(commitFraction)} zoneFactor=${"%.2f".format(zoneFactor)} → ${"%.2f".format(fraction)}\n"
                )

                val commitAccessOk = (accessLevel == DoseAccessLevel.NORMAL)
                if (!commitAccessOk) {
                    status.append("COMMIT limited by ACCESS ($accessLevel)\n")
                }

// ✅ blijft bestaan: pre-peak commit window geeft iets minder agressief committen
                //
                // v120 -- VLOEIENDE KORTING I.P.V. VASTE 0,85 (17/09/2026, de gebruiker) --
                // Was: zodra prePeakCommitWindow (een 6-voudige AND-poort, ongewijzigd
                // gelaten als eligibility-vraag -- peak.state is categorisch, geen
                // continuum) waar werd, meteen een vaste 15% korting, ongeacht hoe
                // dicht bij echt gevaar het moment zat. Nu: de korting zelf schaalt
                // continu met dezelfde twee grootheden die elders (commitAggressionMul)
                // ook al de "hoe dichtbij is de piek/hoe hoog is IOB"-vraag beantwoorden
                // -- iobRatio t.o.v. de eigen 0,60-grens van dit venster, en bg/piek.
                // Bij het net openen van het venster (lage iobRatio, BG nog ver van de
                // piek) is de korting nu klein (dichter bij 1,0 dan de oude vaste 0,85);
                // naarmate iobRatio of bg/piek verder oploopt, groeit de korting naar
                // dezelfde 0,85 als voorheen. Kleinste van de 5 aangepaste mechanismen
                // (max 15%) -- nog niet apart teruggerekend op historische data zoals de
                // andere 4, backtest volgt op de eerstvolgende CSV.
                val prePeakMul = if (prePeakCommitWindow) {
                    val iobFrac = smooth01(ctx.iobRatio / 0.60)
                    val proxFrac = if (peak.predictedPeak > 0) smooth01(ctx.input.bgNow / peak.predictedPeak) else 0.0
                    1.0 - 0.15 * maxOf(iobFrac, proxFrac)
                } else 1.0

// Plateau/top penalty om te voorkomen dat commit nog doorduwt als fast-lane al afvlakt
                val nearPeak =
                    peak.predictedPeak >= 9.5 &&
                        (peak.predictedPeak - ctx.input.bgNow) <= 0.8

                val braking =
                    ctx.acceleration <= 0.10 ||
                        ctx.recentSlope <= 0.15

                val rawPlateauPenalty =
                    if ((nearPeak || braking) &&
                        ctx.recentDelta5m <= 0.02 &&
                        ctx.recentSlope <= 0.20 &&
                        ctx.iobRatio >= 0.25
                    ) {
                        val sev = smooth01((ctx.iobRatio - 0.25) / 0.35)
                        (1.0 - 0.75 * sev).coerceIn(0.25, 0.85)
                    } else 1.0
                logRow.commitRawPlateauPenalty = rawPlateauPenalty

                if (rawPlateauPenalty < 1.0) {
                    status.append("COMMIT rawPlateauPenalty=${"%.2f".format(rawPlateauPenalty)}\n")
                }

                // ── Afbouw op de AFNAME-trend van de acceleratie zelf, niet pas op
                // absolute vlakheid (20/09/2026, incident log 607307, 20-9 11:14-11:19)
                // ──────────────────────────────────────────────────────────────────
                // rawPlateauPenalty hierboven vereist ctx.recentSlope<=0.20 EN
                // ctx.recentDelta5m<=0.02 -- pas als de stijging vrijwel volledig is
                // platgevallen. In het aanleidende incident bleef ctx.recentSlope nog
                // 12,17 (11:14) en 5,86 (11:19) -- ver boven die 0,20-drempel -- terwijl
                // ctx.acceleration toen al 38% resp. 56% onder zijn eigen episode-piek
                // (0,88 om 11:04) was gezakt: een onmiskenbare afbuiging, ruim voordat
                // BG zelf piekte (dat gebeurde pas tussen 11:19 en 11:24, zie
                // peakEstimator.maxBgSeen/TAIL_MIN_DECLINE_FROM_PEAK_MMOL-gebaseerde
                // hardBrake elders). rawPlateauPenalty zelf is bewust niet aangepast
                // (elders al zorgvuldig gekalibreerd op "bevestigde vlakte") -- dit is
                // een aparte, bewust mildere rem die uitsluitend op de afname t.o.v. de
                // eigen episode-piek let, en los vermenigvuldigt (zelfde patroon als
                // commitAggressionMul hieronder: een eigen, orthogonale veiligheidspoort).
                // peakEstimator.maxAccel is de al bestaande, per-episode bijgehouden piek
                // van ctx.acceleration (zie SUSTAINED RISE TRACKING-blok, dtH>0.0-tak,
                // hierboven in de cyclus) -- in tegenstelling tot recentAccelPeakInRise
                // (elders, voor vroegeStijgingBevestigd) wordt deze NIET teruggezet zodra
                // iobRatio>=0,40, dus blijft precies in dit venster (iobRatio 0,54-0,55)
                // bruikbaar.
                // 20/09/2026 (de gebruiker, na eerste versie hiervan) -- de eerste
                // uitwerking (max 35% korting, drempel op 25% afname) werd expliciet
                // afgekeurd als te zwak: "deze 10% gaat niks helpen". Concrete eis:
                // in een vergelijkbaar geval (11:14: 37,5% afname -> gewenst 60-70%
                // korting; 11:19: 55,7% afname -> gewenst >=90% korting). Herrekend op
                // de AFNAME-FRACTIE zelf (1 - ctx.acceleration/eigen piek) i.p.v. de
                // afstand tot een vaste drempel-waarde, met DECLINE_START=0,10 (vanaf
                // hier begint de korting -- geeft 11:09's 14,8% afname een kleine,
                // "marginale" korting, precies zoals de gebruiker dat zelf al
                // omschreef) en DECLINE_END=0,55 (hier is de korting maximaal -- 11:19's
                // 55,7% afname zit hier net overheen, dus vol op MAX_REDUCTION).
                // MAX_REDUCTION nu 0,95 (was 0,35) -- bewust niet 1,00: een acceleratie
                // die van zijn piek is gezakt kan nog steeds echt zijn (aanhoudende
                // maaltijd), dus altijd een klein restant laten staan i.p.v. volledig
                // op nul.
                // Backtest op incident 607307:
                //   11:09  afname 14,8% -> korting  3% (marginaal, zoals bedoeld)
                //   11:14  afname 37,5% -> korting 63% (binnen de gevraagde 60-70%)
                //   11:19  afname 55,7% -> korting 95% (ruim boven de gevraagde 90%)
                val accelPeakForDecelTrend = peakEstimator.maxAccel
                val decelTrendDeclineFrac =
                    if (accelPeakForDecelTrend >= 0.30)
                        (1.0 - ctx.acceleration / accelPeakForDecelTrend)
                    else 0.0
                val decelTrendSeverity =
                    smooth01((decelTrendDeclineFrac - 0.10) / (0.55 - 0.10))
                val decelTrendFactor = (1.0 - 0.95 * decelTrendSeverity).coerceIn(0.05, 1.0)
                if (decelTrendFactor < 1.0) {
                    status.append(
                        "COMMIT decelTrendFactor=${"%.2f".format(decelTrendFactor)} " +
                            "(accel=${"%.2f".format(ctx.acceleration)} vs eigen piek=${"%.2f".format(accelPeakForDecelTrend)}, " +
                            "afname=${"%.0f".format(decelTrendDeclineFrac * 100)}%)\n"
                    )
                }

                // commitAggressionMul: schaalt de commit op/neer op basis van de
                // agressiviteitsinstelling. Maximaal 1.20 (meest agressief).
                // BUGFIX 23/06/2026: bij hoge IOB terwijl BG al dicht bij
                // de voorspelde piek zit (bijv. BG=9.1, pred_peak=10.3, iob=7.5)
                // stond commitAggressionMul nog steeds op 1.20 — precies het
                // tegenovergestelde van wat gewenst is. Als er al veel insuline
                // Bevinding 25/06/2026 (de gebruiker diner): de voorspelling onderschatte
                // de piek met ~2 mmol/L bij een sterke stijging (slope ≥ 6 mmol/h).
                // Bij bg/pred_peak=0.85 remde de aggressiviteit al af op ~73% van
                // de werkelijke piek (0.85 × 11.4 = 9.7 mmol, terwijl de echte
                // piek 12.9+ werd). 0.92 geeft meer marge voor de onderschatting:
                // de rem treedt nu pas in als de BG minimaal 92% van de voorspelde
                // piek heeft bereikt, wat bij de typische onderschatting neerkomt
                // op ±80% van de werkelijke piek — een betere veiligheidsmarge.
                // VEREENVOUDIGING 26/06/2026 (architectuurreview):
                // commitAggressionMul was lerp(0.90, 1.20, aggr.a) — maar aggrMul
                // in de fraction-berekening (lerp 0.85-1.25) past aggressiviteit
                // al toe. De combinatie gaf bij sterkte=81% een factor ×1.19 en
                // bij sterkte=100% zelfs ×1.50 — dat is onbedoelde dubbelwerking.
                // commitAggressionMul is nu een pure veiligheidspoort: 0.85 zodra
                // de BG te dicht bij de voorspelde piek is bij hoge IOB, anders 1.0.
                // De 15% korting bij nearPeakWithHighIob vervangt de ×1.0-cap die
                // er eerder zat (capping at 1.0 = cap aggressiviteit; nu ook van
                // 1.0→0.85 als het systeem al te gretig wil doseren nabij de piek).
                //
                // v120 -- VLOEIENDE OVERGANG I.P.V. HARDE KNIP (17/09/2026, de
                // gebruiker) -- was een keiharde 1,00->0,85 knip zodra iobRatio>=0,35
                // EN bg/voorspeldePiek>=0,92 TEGELIJK waar waren -- vlak onder een
                // van beide drempels: geen enkele korting, ook al was de andere
                // voorwaarde al ruim vervuld. Nu: twee smooth01-overgangen (iobRatio
                // 0,25-0,35, bg/piek 0,85-0,92) vermenigvuldigd, zodat beide
                // voorwaarden nog steeds nodig zijn (net als voorheen de AND) maar
                // zonder cliff. Bij iobRatio<0,25 of bg/piek<0,85 blijft het exact
                // 1,00, bij iobRatio>=0,35 EN bg/piek>=0,92 exact 0,85 -- alleen het
                // tussengebied is nu geleidelijk i.p.v. instant.
                val iobDangerFrac = smooth01((ctx.iobRatio - 0.25) / (0.35 - 0.25))
                val proxDangerFrac = if (peak.predictedPeak > 0)
                    smooth01((ctx.input.bgNow / peak.predictedPeak - 0.85) / (0.92 - 0.85))
                else 0.0
                val commitAggressionMul = 1.0 - 0.15 * (iobDangerFrac * proxDangerFrac)
                logRow.commitAggressionMul = commitAggressionMul

                logRow.commitPostPeakFactor = postPeak.commitFactor

                // ── Episode-commit decay met boost-budget compensatie ────────────   export settings
                //
                // Twee componenten schalen de decay samen:
                //   1. lateCommitDecayFactor (basis, configureerbaar)
                //   2. episodeBoostBudgetU   (extra, proportioneel aan earlyBoost)
                //
                // effectiveDecay = lateCommitDecayFactor + budget/(maxSMB×2)
                // → Hoe meer earlyBoost gaf, hoe harder latere commits krimpen
                // → Totaal insuline blijft hierdoor bij benadering gelijk
                //
                // Voorbeeld (earlyBoost=1.25, budget=0.23U, maxSMB=1.25, lcd=0.20):
                //   effectiveDecay = 0.20 + 0.23/2.50 = 0.29
                //   commit 2: ×0.71  commit 3: ×0.42

                // ─────────────────────────────────────────────
                // 🍽️➡️🍽️ NIEUWE-MAALTIJD RESET (RONDE 33, 03/08/2026, de gebruiker)
                // Zie de uitgebreide kdoc bij declineStreakMinutes/
                // nieuweMaaltijdTrogBevestigd (klasse-velden hierboven) voor de
                // volledige aanleiding, kalibratie en de tegen 5 dagen echte
                // data doorgerekende cijfers. MOET vóór "commitNr = episode
                // CommitCount + 1" staan: het punt van deze reset is precies
                // dat de eerstvolgende commit weer als commitNr=1 (volledig
                // ongeplafonneerd, zie cappedFinalDose/firstUnanchoredCapFactor
                // verderop) én met lateDecayMul=1.0 wordt behandeld — exact
                // hetzelfde als een normale, verse episode-start, ook al is de
                // officiële episode-grens (activeMealEpisodeId/episodeTrigger)
                // niet gesloten geweest.
                //
                // Alleen relevant als het gewone eenmalige mechanisme
                // (vroegeStijgingBevestigd) al aantoonbaar verbruikt is —
                // vandaar de commitNr>NIEUWE_MAALTIJD_COMMIT_NR_MIN-eis: bij een
                // lage commitNr doet de bestaande route dit al vanzelf, geen
                // dubbele/overlappende reset nodig.
                val nieuweMaaltijdCooldownOver =
                    lastNieuweMaaltijdResetAt == null ||
                        minutesSince(lastNieuweMaaltijdResetAt, now) >= NIEUWE_MAALTIJD_COOLDOWN_MIN
                // 3/12/2026: the reset is gradual now, see NewMealReset. A weight from 0 to 1 replaces the hard
                // gates on slope, recentSlope and iobRatio. At weight 1 it is the old full reset.
                // 19/12/2026: a long flat stretch with the IOB on its way out is a trough too, see
                // FlatTrough.kt. The old falling trough still counts as a whole trough (weight 1), so
                // nothing changes for a stretch that confirmed the old way; this only adds a route
                // where the BG was held flat by insulin instead of coming down.
                val troughWeight = if (nieuweMaaltijdTrogBevestigd) 1.0 else flatTroughWeightThisCycle
                if (troughWeight <= 0.0) newMealBlendActive = false
                val nieuweMaaltijdWeight =
                    if (troughWeight > 0.0 &&
                        nieuweMaaltijdCooldownOver &&
                        ctx.consistency >= config.episodeMinConsistency &&
                        (episodeCommitCount + 1 > NIEUWE_MAALTIJD_COMMIT_NR_MIN || newMealBlendActive)
                    ) troughWeight * NewMealReset.weight(ctx.slope, ctx.recentSlope, ctx.iobRatio) else 0.0
                if (nieuweMaaltijdWeight > 0.0 && !nieuweMaaltijdTrogBevestigd) {
                    status.append(
                        ("VLAKKE TROG (w=%.2f): %d min vlak, iob-afbouw %.2f, periode-poort %.2f " +
                            "(vanaf BG %.1f), iobR nu %.2f\n").format(
                            troughWeight, flatTroughMinutes.toInt(), flatTroughIobDropBest,
                            flatTroughStretchGate, flatTroughStartBg, ctx.iobRatio
                        )
                    )
                }
                val nieuweMaaltijdHerkend = nieuweMaaltijdWeight >= NEW_MEAL_FULL_WEIGHT
                if (!nieuweMaaltijdHerkend && nieuweMaaltijdWeight > NEW_MEAL_MIN_WEIGHT) {
                    // Partial: give back a share of the old meal's counters. Hypo brakes and debt are NOT touched
                    // here, only the full reset does that.
                    val w = nieuweMaaltijdWeight
                    val oldCount = episodeCommitCount
                    val oldDecay = lastKnownLateDecayMul
                    episodeCommitCount = NewMealReset.scaledCount(episodeCommitCount, w)
                    episodeCommitWeightSum *= (1.0 - w)
                    // The boost budget is kept on purpose: it is what makes later commits smaller (see budgetDecay).
                    episodePeakCommitU *= (1.0 - w)
                    lastKnownLateDecayMul = NewMealReset.blend(lastKnownLateDecayMul, 1.0, w)
                    newMealBlendActive = true
                    newMealWeightThisCycle = w
                    newMealAdvanceShareThisCycle = NewMealPayback.advanceShare(
                        oldDecay, lastKnownLateDecayMul, NewMealReset.oldRuleMet(ctx.slope, ctx.recentSlope, ctx.iobRatio)
                    )
                    status.append(
                        "NIEUWE MAALTIJD GEDEELTELIJK (w=${"%.2f".format(w)}): teller $oldCount→$episodeCommitCount, " +
                            "late_decay ${"%.2f".format(oldDecay)}→${"%.2f".format(lastKnownLateDecayMul)}, " +
                            "slope=${"%.2f".format(ctx.slope)} rSlope=${"%.2f".format(ctx.recentSlope)} " +
                            "iobR=${"%.2f".format(ctx.iobRatio)}\n"
                    )
                }
                if (nieuweMaaltijdHerkend) {
                    newMealBlendActive = false
                    // A full reset is what the old rule did too (nothing moved forward): weight 1, no advance
                    newMealWeightThisCycle = 1.0
                    newMealAdvanceShareThisCycle = 0.0
                    status.append(
                        "NIEUWE MAALTIJD HERKEND (na trog): episodeCommitCount " +
                            "${episodeCommitCount}→0, lateDecayMul→1.0 (was " +
                            "${"%.2f".format(lastKnownLateDecayMul)}), slope=" +
                            "${"%.2f".format(ctx.slope)} rSlope=${"%.2f".format(ctx.recentSlope)} " +
                            "iobR=${"%.2f".format(ctx.iobRatio)}\n"
                    )
                    episodeCommitCount = 0
                    episodeCommitWeightSum = 0.0
                    episodePeakCommitU = 0.0
                    // 07/08/2026: dit reset-punt miste de AIGF-B-resets die
                    // de andere drie episode-grens-resets al wel hadden (zelfde
                    // soort gemiste plek als postHypoBrake vóór de 03/08-fix) —
                    // zonder deze regels kon een bevroren AIGF-B-percentage van
                    // vóór de trog nog even doorwerken in de nieuw herkende
                    // maaltijd totdat (als de nieuwe, lagere drempel dat al niet
                    // meteen deed) een volgend "echt" commit opnieuw bevriest.
                    // 16/08/2026: zie kdoc hierboven — niet meer resetten, B is continu.
                    episodeAigfBFrozen = false
                    lastKnownLateDecayMul = 1.0
                    vroegeStijgingBevestigdUsedThisEpisode = false
                    vroegeStijgingBevestigdSinds = null
                    vroegeStijgingFalseStreak = 0
                    episodeAnyRealDeliveryDone = false
                    episodeAnyRealDeliverySinceReentry = true
                    plateauSinceVroegeStijging = false
                    episodeCumulativeCommandedU = 0.0
                    episodeMaxDeltaTargetSoFar = 0.0
                    doseRatioElevatedSinceAt = null
                    nieuweMaaltijdTrogBevestigd = false
                    flatTroughMinutes = 0.0
                    flatTroughIobRatioPeak = 0.0
                    flatTroughIobDropBest = 0.0
                    flatTroughStartBg = 0.0
                    flatTroughStretchGate = 1.0
                    lastNieuweMaaltijdResetAt = now
                    // 03/08/2026: deze reset was bedoeld voor precies het
                    // scenario "officiële episode-grens sluit niet" — maar liet
                    // episodeHypoDebtU/postHypoBrakeActive/postHypoBrakeArmedAt
                    // ongemoeid, zie kdoc bij POST_HYPO_BRAKE_DISARM_ABOVE_TARGET.
                    // Nu consistent meegenomen.
                    episodeHypoDebtU = 0.0
                    postHypoBrakeActive = false
                    postHypoBrakeBg = 0.0
                    postHypoBrakeArmedAt = null
                    postHypoBrakeArmedByRecentLow = false
                }

                val commitNr = episodeCommitCount + 1
                // Noemer verhoogd van maxSMB*2.0 naar maxSMB*4.0 (07/07/2026):
                // episodeBoostBudgetU telt nu de VOLLEDIGE toegediende dosis (zie
                // hierboven), niet meer alleen het kleine EarlyBoost-extra-deel — een
                // grote maaltijd kan makkelijk 5-10U cumulatief bereiken. Zonder deze
                // aanpassing zou budgetDecay al na 1-2 commits verzadigen op 0.50.
                val budgetDecay = (episodeBoostBudgetU / (config.maxSMB * 4.0))
                    .coerceIn(0.0, 0.50)

                // ── Curve-fit "topping out"-bonus (04/07/2026) ─────────
                // Spiegelbeeld van de fitConfidenceBoost in computeEarlyBoostFactor:
                // waar die de VROEGE dosis eerder/harder maakt bij een bevestigde
                // stijging, maakt dit de AFBOUW eerder/steiler bij een bevestigde,
                // veilige daling. Voorwaarden (alle drie vereist):
                //   1. curveFitR2 overtuigend hoog — geen ruis, één schone curve
                //   2. curveAcceleration <= 0 — de parabool-fit zelf toont al
                //      afvlakking/daling, niet alleen de EWMA-slope
                //   3. predictedPeak blijft ruim (>=1.5 mmol marge) onder de
                //      primaire streefgrens van 10 mmol (doel.txt)
                // Voorwaarde 2 sluit een actieve maaltijdstijging per definitie
                // uit (die heeft per definitie curveAcceleration > 0 zolang hij
                // aan de gang is), dus dit kan de stijging zelf nooit vertragen —
                // het versnelt alleen de afbouw ná een bevestigde piek.
                val toppingOutConfident = ctx.curveFitR2 >= CURVE_FIT_MIN_R2 &&
                    ctx.curveAcceleration <= 0.0 &&
                    peak.predictedPeak <= (TOPPING_OUT_HYPER_REF_MMOL - TOPPING_OUT_MARGIN_MMOL)
                val toppingOutBoost = if (toppingOutConfident) {
                    val fitScore = smooth01((ctx.curveFitR2 - CURVE_FIT_MIN_R2) / (0.98 - CURVE_FIT_MIN_R2))
                    val marginScore = smooth01(
                        ((TOPPING_OUT_HYPER_REF_MMOL - TOPPING_OUT_MARGIN_MMOL) - peak.predictedPeak) / TOPPING_OUT_MARGIN_MMOL
                    )
                    fitScore * marginScore * TOPPING_OUT_MAX_DECAY_BOOST
                } else 0.0

                // Zie kdoc bij TOTAL_NEED_MIN_AGE_MINUTES hierboven. Eigen,
                // lokale leeftijdsberekening (peakEstimator is top-level en dus
                // ook hier beschikbaar) — geen nieuwe state, hergebruikt dezelfde
                // bron als episodeAgeMinutes in updatePeakEstimate().
                val episodeAgeMinutesForDecay = peakEstimator.startedAt?.let {
                    org.joda.time.Minutes.minutesBetween(it, now).minutes
                } ?: 0
                val totalNeedAdjustment = if (episodeAgeMinutesForDecay >= TOTAL_NEED_MIN_AGE_MINUTES) {
                    // grootteSchatting 0 = vroege signalen wijzen op een kleine
                    // episode, 1 = op een grote. Alleen het KLEINE uiteinde geeft
                    // extra afbouw; bij een grote-episode-schatting blijft dit 0
                    // (geen extra REM t.o.v. het bestaande gedrag — uitsluitend
                    // een extra duw richting sneller afbouwen, nooit richting
                    // langzamer, dat blijft aan curveAccelHerstellend/omslagDiepte).
                    val grootteSchatting = smooth01(
                        (ctx.slope - TOTAL_NEED_SLOPE_LOW_REF) / (TOTAL_NEED_SLOPE_HIGH_REF - TOTAL_NEED_SLOPE_LOW_REF)
                    )
                    (1.0 - grootteSchatting) * TOTAL_NEED_MAX_EXTRA_DECAY
                } else 0.0
                val effectiveDecay = (config.lateCommitDecayFactor + budgetDecay + toppingOutBoost + totalNeedAdjustment)
                    .coerceIn(0.0, 0.70)
                if (totalNeedAdjustment > 0.005) {
                    status.append(
                        "TOTAAL-BEHOEFTE BIJSTEL: +${"%.2f".format(totalNeedAdjustment)} decay " +
                            "(slope=${"%.2f".format(ctx.slope)} leeftijd=${episodeAgeMinutesForDecay}m)\n"
                    )
                }
                val lateDecayActive = effectiveDecay > 0.01 && commitNr > 1

                // ── IOB-afhankelijke vloer voor lateDecayMul ──────────────────
                // Bevinding 23/06/2026: bij grote maaltijden botste de
                // vloer van 0.35 al bij commit 3-4 waarna ELKE volgende commit
                // nog 35% van maxSMB leverde, ook als IOB al zeer hoog was en
                // de BG dicht bij de voorspelde piek zat. De vaste vloer van
                // 0.35 is bedoeld om de alleerlaatste commit niet tot nul te
                // laten zakken, maar werkt averechts als er nog 3+ commits
                // volgen — dan is de vloer de bottleneck, niet de decay-factor.
                // Oplossing: de vloer schaalt mee met de IOB — hoe meer insuline
                // al actief is, hoe lager de minimaal nog toegestane factor.
                // coerceAtLeast(0.10): nooit volledig naar nul.
                //
                // Aanvulling 28/06/2026: als BG nog substantieel stijgt
                // (slope >= 1.5) én significant boven target zit (> target + 3),
                // is de commit-teller géén goed criterium om te stoppen met geven.
                // De vloer wordt dan hoger zodat commits bij 0.20-0.45 blijven
                // i.p.v. naar 0.10 te zakken terwijl BG nog naar 13-14 gaat.
                // De IOB-rem (commitIobFactor) en de afterload remmen het totaal
                // al voldoende; de decayFloor mag hier niet de bottleneck zijn.
                //
                // BUGFIX (09/07/2026): ctx.slope is een traag/gemiddeld
                // signaal — bij een omslag (piek net gepasseerd) kan het nog 1-2
                // cycli "nog stijgend" blijven aangeven terwijl de BG zelf al
                // daalt. Concreet voorbeeld: bij een BG-piek gaf slope=4.37 (ruim
                // boven de 1.5-drempel) terwijl curveAcceleration al -1.46 was
                // (met r²=0.96) — de curve-fit had de omslag dus al correct
                // gezien, maar het trage slope-signaal liet het vluchtventiel
                // toch nog een grote, ongeplafonneerde dosis doorlaten. Vandaar
                // nu ook een check op curveAcceleration — dezelfde, elders al
                // vertrouwde curve-fit-drempel (CURVE_FIT_MIN_R2) als bij
                // peakPressureBonus/de topping-out-boost, geen nieuw mechanisme.
                val curveConfirmtOmslag = ctx.curveFitR2 >= CURVE_FIT_MIN_R2 &&
                    ctx.curveAcceleration <= 0.0
                // Graduele omslag-detectie (13/07/2026): curveAcceleration
                // duidelijk aan het afnemen t.o.v. vorige cyclus (>=45% afname,
                // nog altijd positief, r² betrouwbaar) telt als "omslag bijna
                // bevestigd" — voorkomt dat bgStijgtNogFors nog een hele cyclus
                // lang een grote dosis doorlaat terwijl de curve al aantoonbaar knikt.
                val curveAccelDecelerating = prevCurveAccelerationForOmslag?.let { prev ->
                    ctx.curveFitR2 >= CURVE_FIT_MIN_R2 &&
                        ctx.curveAcceleration > 0.0 &&
                        prev > 0.0 &&
                        ctx.curveAcceleration <= prev * 0.55
                } ?: false
                // Zie kdoc bij CURVE_ACCEL_HERSTEL_MARGIN hierboven. Bewust vóór de
                // overschrijving hieronder berekend, zodat "vorige cyclus" nog
                // beschikbaar is — geen sign-restrictie (in tegenstelling tot
                // curveAccelDecelerating hierboven): herstel telt zowel binnen het
                // negatieve gebied (-17.41 -> -13.10) als bij de overgang terug naar
                // positief.
                val curveAccelHerstellend = prevCurveAccelerationForOmslag?.let { prev ->
                    ctx.curveAcceleration - prev >= CURVE_ACCEL_HERSTEL_MARGIN
                } ?: false
                prevCurveAccelerationForOmslag = ctx.curveAcceleration
                val omslagBijnaBevestigd = curveAccelDecelerating && !curveConfirmtOmslag
                // Zie kdoc bij STALE_OMSLAG_RECENT_SLOPE_MIN hierboven. Alleen
                // curveConfirmtOmslag (niet omslagBijnaBevestigd) is hier relevant:
                // dit vangt specifiek het geval waarin de curve-fit een omslag meldt
                // terwijl recentSlope zelf nog stevig positief is -- en dat 2 cycli
                // achter elkaar aanhoudt (geen enkele meting).
                val staleOmslagCandidateNow = curveConfirmtOmslag &&
                    !omslagBijnaBevestigd &&
                    ctx.slope >= 1.5 &&
                    ctx.input.bgNow > ctx.input.targetBG + 3.0 &&
                    ctx.recentSlope >= STALE_OMSLAG_RECENT_SLOPE_MIN
                val staleOmslagConfirmed = staleOmslagCandidateNow &&
                    prevStaleOmslagCandidate &&
                    (prevStaleOmslagCandidateAt?.let { minutesSince(it, now) <= STALE_OMSLAG_CONFIRM_MAX_GAP_MIN } ?: false)
                prevStaleOmslagCandidate = staleOmslagCandidateNow
                prevStaleOmslagCandidateAt = now
                val bgStijgtNogFors = (ctx.slope >= 1.5 &&
                    ctx.input.bgNow > ctx.input.targetBG + 3.0 &&
                    !curveConfirmtOmslag &&
                    !omslagBijnaBevestigd) || staleOmslagConfirmed
                // Zie kdoc bij BGSTIJGT_NOG_FORS_RAMP_WIDTH hierboven. Zelfde
                // signaalkwaliteits-gates als bgStijgtNogFors (slope, geen
                // (bijna-)omslag) — alleen de afstand-tot-de-drempel wordt continu
                // i.p.v. een harde knip. 0.0 zodra bgNow nog target+2.0 of lager
                // is, 1.0 zodra bgNow de bgStijgtNogFors-drempel zelf bereikt.
                val bgStijgtNogForsNaderend = if (ctx.slope >= 1.5 && !curveConfirmtOmslag && !omslagBijnaBevestigd) {
                    smooth01(
                        (ctx.input.bgNow - (ctx.input.targetBG + 3.0 - BGSTIJGT_NOG_FORS_RAMP_WIDTH)) /
                            BGSTIJGT_NOG_FORS_RAMP_WIDTH
                    )
                } else 0.0
                // 11/07/2026 — diagnostisch vastleggen, zie kdoc bij
                // lastBgStijgtNogFors hierboven.
                lastBgStijgtNogFors = bgStijgtNogFors
                lastCommitNrUsed = commitNr

                // ── Vroege-stijging-bevestiging (14/07/2026) ──────────────
                // Los van bgStijgtNogFors (die blijft ongewijzigd, bedoeld voor een
                // hernieuwde stijging NA een afvlakking — bijv. een 2e gang, zie
                // kdoc bij VROEGE_STIJGING_SUSTAIN_MIN hierboven). Dit signaal
                // vraagt om MEERDERE cycli bevestigd bewijs (sustainedHighSlopeMinutes,
                // niet één enkele cyclus — een kleine hoeveelheid zeer snelle
                // koolhydraten zou dat niet volhouden), i.p.v. een absoluut
                // BG-niveau. Vuurt maximaal éénmaal per episode (zie
                // vroegeStijgingBevestigdUsedThisEpisode).
                // 20/07/2026: !curveConfirmtOmslag toegevoegd — zie kdoc bij
                // POST_OMSLAG_DIRECT_CUT_FRACTIE (GAT 1). ctx.acceleration en
                // ctx.curveAcceleration zijn twee verschillende signalen die kunnen
                // uiteenlopen; zonder deze check kon de volledige reset
                // (lateDecayMul=1.0) vuren terwijl de meer vertrouwde curve-fit-
                // basis al een omslag had bevestigd.
                // 15/08/2026 — compression-low-vrijwaring, zie kdoc bij
                // EARLY_DELIVERY_MIN_RECENT_R2 hierboven. Verplaatst naar hier
                // (was pas berekend bij de episodeAnyRealDeliveryDone-vrijstelling
                // verderop) zodat vroegeStijgingBevestigd hieronder dezelfde
                // bescherming krijgt. AANLEIDING (15/8 05:48-06:33): een
                // compression-low-dip/snap-back (fit-R² kelderde tot 0.49) werd om
                // 06:23:58 correct geblokkeerd door de episodeAnyRealDeliveryDone-
                // vrijstelling — maar 5 minuten later, om 06:28:58, gaf
                // vroegeStijgingNuVoorHetEerst (sustainedHighSlopeMinutes had
                // net de 15m-drempel gehaald) alsnog een ongetemperde dosis
                // (2,93U raw, 1,55U afgeleverd) op exact dezelfde vermoedelijk-
                // artefactuele stijging. Twee onafhankelijke mechanismen met
                // hetzelfde effect (lateDecayMul=1.0) hadden hetzelfde vangnet
                // nodig — dit was het ontbrekende stuk.
                val recentSensorNoise = recentCurveFitR2Min < EARLY_DELIVERY_MIN_RECENT_R2

                // 15/08/2026 — zie uitgebreide kdoc bij
                // VROEGE_STIJGING_ACCEL_DECLINE_FRACTION hierboven (incident
                // 20:44, IOB liep op tot 6,5U). recentAccelPeakInRise wordt
                // bijgehouden in de SUSTAINED RISE TRACKING-sectie hierboven.
                val accelDecliningFromRisePeak = recentAccelPeakInRise >= VROEGE_STIJGING_ACCEL_PEAK_MIN &&
                    ctx.acceleration < recentAccelPeakInRise * VROEGE_STIJGING_ACCEL_DECLINE_FRACTION

                val vroegeStijgingBevestigd = sustainedHighSlopeMinutes >= VROEGE_STIJGING_SUSTAIN_MIN &&
                    ctx.consistency >= config.episodeMinConsistency &&
                    ctx.acceleration > 0.0 &&
                    !curveConfirmtOmslag &&
                    !recentSensorNoise &&
                    !accelDecliningFromRisePeak
                val vroegeStijgingNuVoorHetEerst = vroegeStijgingBevestigd && !vroegeStijgingBevestigdUsedThisEpisode

                // v120 -- geleidelijke ramp i.p.v. instante reset (17/09/2026, de
                // gebruiker) -- zie kdoc bij vroegeStijgingBevestigdSinds (declaratie
                // hierboven). Houdt bij sinds wanneer vroegeStijgingNuVoorHetEerst
                // ononderbroken waar staat, en zet dat om in een 0->1-fractie over
                // VROEGE_STIJGING_RAMP_MIN minuten i.p.v. in 1 cyclus. Wordt pas als
                // "gebruikt" gemarkeerd zodra de ramp volledig voltooid is (fractie
                // 1,0) -- dus nog steeds maximaal één keer per episode, alleen nu
                // gespreid over een paar cycli i.p.v. in 1 klap.
                if (vroegeStijgingNuVoorHetEerst) {
                    if (vroegeStijgingBevestigdSinds == null) vroegeStijgingBevestigdSinds = now
                    vroegeStijgingFalseStreak = 0
                } else if (!vroegeStijgingBevestigd) {
                    // 19/09/2026 -- zie kdoc bij VROEGE_STIJGING_RESET_CONFIRM_CYCLES
                    // hierboven: alleen resetten als dit VROEGE_STIJGING_RESET_CONFIRM_CYCLES
                    // cycli ACHTER ELKAAR zo is, niet meer al bij de eerste losse cyclus.
                    // Alleen tellen als er ook echt een opbouw loopt (sinds != null) --
                    // anders blijft de streak zinloos oplopen buiten elke episode om.
                    if (vroegeStijgingBevestigdSinds != null) {
                        vroegeStijgingFalseStreak++
                        if (vroegeStijgingFalseStreak >= VROEGE_STIJGING_RESET_CONFIRM_CYCLES) {
                            vroegeStijgingBevestigdSinds = null
                            vroegeStijgingFalseStreak = 0
                        }
                    }
                } else {
                    // vroegeStijgingBevestigd true maar al vroegeStijgingBevestigdUsedThisEpisode
                    // (dus vroegeStijgingNuVoorHetEerst false) -- bewijs is niet weggevallen,
                    // streak dus niet laten oplopen.
                    vroegeStijgingFalseStreak = 0
                }
                // v120b -- opbouwtijd zelf schaalt met recentSlope (zie kdoc bij
                // VROEGE_STIJGING_RAMP_MIN_SLOW/FAST hierboven): een snelle, onmiskenbare
                // stijging krijgt een korte opbouw, een trage/onzekere stijging blijft de
                // volledige, voorzichtige opbouw houden.
                val vroegeStijgingRampSeverity = smooth01(
                    (ctx.recentSlope - VROEGE_STIJGING_RAMP_SLOPE_LOW) /
                        (VROEGE_STIJGING_RAMP_SLOPE_HIGH - VROEGE_STIJGING_RAMP_SLOPE_LOW)
                )
                val vroegeStijgingRampMin = lerp(
                    VROEGE_STIJGING_RAMP_MIN_SLOW,
                    VROEGE_STIJGING_RAMP_MIN_FAST,
                    vroegeStijgingRampSeverity
                )
                val vroegeStijgingRampFrac = if (vroegeStijgingNuVoorHetEerst) {
                    vroegeStijgingBevestigdSinds?.let {
                        smooth01(minutesSince(it, now).toDouble() / vroegeStijgingRampMin)
                    } ?: 0.0
                } else 0.0

                if (sustainedHighSlopeMinutes >= VROEGE_STIJGING_SUSTAIN_MIN &&
                    ctx.consistency >= config.episodeMinConsistency &&
                    ctx.acceleration > 0.0 &&
                    !curveConfirmtOmslag &&
                    recentSensorNoise &&
                    !vroegeStijgingBevestigdUsedThisEpisode
                ) {
                    status.append(
                        "VROEGE STIJGING GEBLOKKEERD: recente R²-dip " +
                            "(min=${"%.2f".format(recentCurveFitR2Min)} < ${EARLY_DELIVERY_MIN_RECENT_R2}) " +
                            "— mogelijk sensor-artefact, afbouw-reset niet toegekend\n"
                    )
                }
                if (sustainedHighSlopeMinutes >= VROEGE_STIJGING_SUSTAIN_MIN &&
                    ctx.consistency >= config.episodeMinConsistency &&
                    ctx.acceleration > 0.0 &&
                    !curveConfirmtOmslag &&
                    !recentSensorNoise &&
                    accelDecliningFromRisePeak &&
                    !vroegeStijgingBevestigdUsedThisEpisode
                ) {
                    status.append(
                        "VROEGE STIJGING GEBLOKKEERD: acceleratie al gedaald vanaf eigen piek " +
                            "(nu=${"%.2f".format(ctx.acceleration)} piek=${"%.2f".format(recentAccelPeakInRise)}) " +
                            "— stijging topt vermoedelijk al uit, afbouw-reset niet toegekend\n"
                    )
                }
                if (vroegeStijgingNuVoorHetEerst) {
                    // v120: pas "gebruikt" zodra de ramp echt voltooid is (fractie
                    // 1,0) -- daarvoor blijft dit blok elke cyclus opnieuw draaien
                    // zodat vroegeStijgingRampFrac verder kan oplopen.
                    if (vroegeStijgingRampFrac >= 1.0) {
                        vroegeStijgingBevestigdUsedThisEpisode = true
                    }
                    status.append(
                        "VROEGE STIJGING BEVESTIGD: afbouw geleidelijk gereset " +
                            "(${"%.0f".format(vroegeStijgingRampFrac * 100)}%, sustained=${sustainedHighSlopeMinutes.toInt()}m " +
                            "consistency=${"%.2f".format(ctx.consistency)} accel=${"%.2f".format(ctx.acceleration)})\n"
                    )
                }

                // 18/09/2026 -- diagnostiek, zie kdoc bij vroegeStijgingBevestigdThisCycle
                // hierboven. Bewust HIER gezet (na de eventuele
                // vroegeStijgingBevestigdUsedThisEpisode=true-update hierboven), zodat
                // usedThisEpisode de eind-van-cyclus-toestand weerspiegelt.
                vroegeStijgingBevestigdThisCycle = vroegeStijgingBevestigd
                vroegeStijgingUsedThisEpisodeThisCycle = vroegeStijgingBevestigdUsedThisEpisode
                vroegeStijgingRampFracThisCycle = vroegeStijgingRampFrac
                recentSensorNoiseThisCycle = recentSensorNoise
                accelDecliningFromRisePeakThisCycle = accelDecliningFromRisePeak
                curveConfirmtOmslagThisCycle = curveConfirmtOmslag

                // Plateau-detectie: pas relevant ná een vervroegde commit. Zodra de
                // stijging écht afvlakt (ctx.slope onder VROEGE_STIJGING_PLATEAU_SLOPE),
                // werkt een latere bgStijgtNogFors weer op volle sterkte — oprecht
                // nieuwe gang, geen demping meer nodig.
                if (vroegeStijgingBevestigdUsedThisEpisode && !plateauSinceVroegeStijging &&
                    ctx.slope < VROEGE_STIJGING_PLATEAU_SLOPE
                ) {
                    plateauSinceVroegeStijging = true
                    status.append("PLATEAU gedetecteerd na vroege-stijging-commit: bgStijgtNogFors terug op volle sterkte\n")
                }

                // 06/09/2026 (de gebruiker) — forsVloer/normaalVloer nu op één plek
                // berekend, zodat dezelfde formules hergebruikt kunnen worden in de
                // Naderend-blend hieronder (was eerst alleen inline in de if/else
                // uitgeschreven).
                val forsVloer = (0.45 * (1.0 - ctx.iobRatio * 1.0)).coerceIn(0.18, 0.40)
                val normaalVloer = (0.35 * (1.0 - ctx.iobRatio * 1.2)).coerceIn(0.10, 0.35)
                // AANLEIDING (6/9 18:54-19:14): bgNow-target bereikte in deze episode
                // maximaal 2,8 — net onder de bgStijgtNogFors-drempel van 3,0 — terwijl
                // curveAcceleration de hele tijd duidelijk positief en oplopend bleef
                // (geen enkel omslag-signaal). decayFloorBaseRaw viel daardoor terug op
                // de LAGE, normaalVloer-tak (0,10-0,35) — dezelfde harde knip bij 3,0
                // die bgStijgtNogFors zelf ook kent. bgStijgtNogForsNaderend bestaat al
                // precies voor dit "net-onder-de-drempel, nog altijd aantoonbaar
                // stijgend" geval (zie kdoc bij BGSTIJGT_NOG_FORS_RAMP_WIDTH hierboven)
                // en wordt verderop al hergebruikt om het cappedFinalDose-plafond
                // geleidelijk te ontspannen — dezelfde geleidelijke overgang hoort ook
                // hier: zonder deze blend bleef de vloer zelf bij zo'n "net-mis"
                // volledig op de lage, normale stand hangen, ook al gedroeg de stijging
                // zich feitelijk al net zo dwingend als bgStijgtNogFors zelf.
                // Puur additief/geleidelijk (lerp), nooit een verlaging: forsVloer is
                // voor elke iobRatio-waarde hoger dan normaalVloer (0,45× vs. 0,35×,
                // resp. geclampt op [0,18-0,40] vs. [0,10-0,35]), dus deze blend kan de
                // vloer nooit onder de bestaande normaalVloer duwen — alleen geleidelijk
                // ertussenin optillen naarmate de drempel dichterbij komt. Raakt niet de
                // bgStijgtNogFors-tak zelf (die blijft ongewijzigd) en niet de
                // COMMIT_URGENCY-lerp verderop (die reageert op deltaToTarget, dit op
                // dezelfde signaalkwaliteit als bgStijgtNogFors zelf: slope, geen
                // (bijna-)omslag).
                val decayFloorBaseRaw = if (bgStijgtNogFors) {
                    // Stijgende BG ver boven target: hogere vloer
                    // iobRatio=0.55 → 0.225, iobRatio=0.65 → 0.175, nooit onder 0.18
                    forsVloer
                } else if (bgStijgtNogForsNaderend > 0.001) {
                    lerp(normaalVloer, forsVloer, bgStijgtNogForsNaderend)
                } else {
                    // Normaal: IOB-afhankelijke vloer
                    normaalVloer
                }
                // 15/08/2026 — zie kdoc bij commitUrgency() hierboven. Bewust
                // ADDITIEF op de bestaande bgStijgtNogFors-vloer (die blijft
                // ongewijzigd, andere code-pad/cappedFinalDose) — dit is de vloer
                // die specifiek lateDecayMul/commitDose raakt. Geleidelijk richting
                // COMMIT_URGENCY_MAX_DECAY_FLOOR naarmate BG verder boven target
                // uitkomt, i.p.v. de harde bgStijgtNogFors-knip op delta>3.0.
                val commitUrgencyForFloor = commitUrgency(ctx.deltaToTarget)
                val decayFloorBase = lerp(decayFloorBaseRaw, COMMIT_URGENCY_MAX_DECAY_FLOOR, commitUrgencyForFloor)
                if (commitUrgencyForFloor > 0.01) {
                    status.append(
                        "COMMIT-URGENTIE ${"%.0f".format(commitUrgencyForFloor * 100)}%: vloer " +
                            "${"%.2f".format(decayFloorBaseRaw)}->${"%.2f".format(decayFloorBase)}\n"
                    )
                }
                // Vloer blijft meebewegen met het aantal commits (07/07/2026).
                // BEVINDING: de vloer hierboven hangt alleen af van iobRatio, niet van
                // commitNr. Zodra de berekende decay (1 - effectiveDecay*(commitNr-1))
                // onder deze vloer zakt — vaak al bij commit 2-3 — kregen ALLE
                // volgende commits letterlijk dezelfde waarde: geen verder onderscheid
                // tussen commit 3, 4, 5 en 6, ook al liep de episode nog lang door.
                // Kleine, aflopende correctie per extra commit (max 5×0.02=0.10) zorgt
                // dat er ook ná het bereiken van de vloer nog een geleidelijke afbouw
                // blijft plaatsvinden, zonder de vloer als veiligheidsgrens los te laten.
                val decayFloorNaCommits = decayFloorBase - (commitNr - 1).coerceAtMost(5) * 0.02
                // ── Post-omslag verlaging (20/07/2026) ──────────────────
                // Zie kdoc bij OMSLAG_DIEPTE_REF_MMOL hierboven. Alleen actief als
                // curveConfirmtOmslag TRUE is (dus nooit tegelijk met
                // bgStijgtNogFors); schaalt met hoe diep de omslag al is, niet een
                // harde knip. coerceAtLeast(0.10) hierboven is bewust losgelaten
                // vóór deze stap — de nieuwe, lagere POST_OMSLAG_ABSOLUTE_MIN_FLOOR
                // geldt hierna in plaats daarvan.
                // 15/11/2026: scaled down while the BG still needs insulin (experiment "cover decay").
                // 20/12/2026: the turn counts for less while the BG still climbs hard, see SteepRiseRelease.
                // This scales the DEPTH of the turn at its source, so all three cuts it drives follow:
                // the floor under the late-commit decay, the direct cut and the cap.
                val omslagDiepte = coverOmslagScale(ctx) *
                    SteepRiseRelease.keep(ctx.slope, ctx.deltaToTarget) * when {
                    // 20/07/2026: herstel wint altijd — zie kdoc bij
                    // CURVE_ACCEL_HERSTEL_MARGIN hierboven. Voorkomt dat een
                    // tijdelijke vertraging binnen een doorlopende stijging als een
                    // echte piek wordt behandeld.
                    curveAccelHerstellend -> 0.0
                    curveConfirmtOmslag ->
                        smooth01(kotlin.math.abs(ctx.curveAcceleration) / OMSLAG_DIEPTE_REF_MMOL)
                    // Gedeeltelijke, vroegere versie — zie kdoc bij
                    // OMSLAG_BIJNA_PARTIAL_FRACTIE hierboven. omslagBijnaBevestigd
                    // en curveConfirmtOmslag sluiten elkaar per definitie uit (zie
                    // omslagBijnaBevestigd's eigen "&& !curveConfirmtOmslag"), dus
                    // geen overlap met de tak hierboven.
                    omslagBijnaBevestigd -> OMSLAG_BIJNA_PARTIAL_FRACTIE
                    else -> 0.0
                }
                val postOmslagFloorCut = omslagDiepte * POST_OMSLAG_MAX_FLOOR_CUT
                // 20/12/2026: a floor while the meal is young, see EarlyDecayFloor. From the third commit on it is
                // this floor alone that decides the commit size, and on a fast rise the counter gets there in fifteen
                // minutes. Only ever raises the floor, so a commit can get bigger and never smaller.
                val earlyFloor = EarlyDecayFloor.floor(episodeAgeMinutesForDecay.toDouble())
                val decayFloor = (decayFloorNaCommits - postOmslagFloorCut)
                    .coerceAtLeast(POST_OMSLAG_ABSOLUTE_MIN_FLOOR)
                    .coerceAtLeast(earlyFloor)
                if (earlyFloor > 0.0 && earlyFloor > decayFloorNaCommits - postOmslagFloorCut) {
                    status.append(
                        "VROEGE-MAALTIJD VLOER: %.2f->%.2f (maaltijd %dm oud)\n"
                            .format((decayFloorNaCommits - postOmslagFloorCut), earlyFloor, episodeAgeMinutesForDecay)
                    )
                }

                // 14/08/2026 — compression-low-vrijwaring: zie kdoc bij
                // EARLY_DELIVERY_MIN_RECENT_R2 hierboven. Natrekken van de
                // eerste v60-backtest liet zien dat 1 van de 9 gevonden
                // momenten (14/8 04:48) een sensor-artefact-signatuur had
                // (scherpe dip + snap-back terug, fit-R² kelderde tot 0.25-
                // 0.57 in de 25 min ervoor, terwijl IOB nagenoeg 0 was — geen
                // enkele insuline-verklaring voor een echte stijging). Zonder
                // deze check zou de vrijstelling hieronder daar een 3× grotere
                // dosis hebben gegeven op een stijging die zeer waarschijnlijk
                // niet echt was — precies het risico dat de gebruiker aankaartte:
                // "een te grote bolus zonder dat er koolhydraten tegenover
                // staan". Bij alle 8 overige onderzochte momenten (inclusief
                // de 13:00-maaltijd waar dit voorstel oorspronkelijk voor
                // bedoeld is) bleef de laagste R² in dat venster >=0.70 — de
                // vrijstelling blijft voor die gevallen dus onveranderd van
                // kracht.
                if (!episodeAnyRealDeliveryDone && recentSensorNoise) {
                    status.append(
                        "EERSTE-COMMIT-VRIJSTELLING GEBLOKKEERD: recente R²-dip " +
                            "(min=${"%.2f".format(recentCurveFitR2Min)} < ${EARLY_DELIVERY_MIN_RECENT_R2}) " +
                            "— mogelijk sensor-artefact, geen ongetemperde eerste commit\n"
                    )
                }

                // 15/08/2026 — zie uitgebreide kdoc bij DOSE_RATIO_THRESHOLD
                // hierboven (koekje-episode). Gebruikt uitsluitend de dosis/stijging
                // die AL bekend was VOOR deze cyclus (episodeCumulativeCommandedU/
                // episodeMaxDeltaTargetSoFar worden pas NA de hypo-rechttrekking
                // verderop in deze cyclus bijgewerkt) — dus geen invloed van de
                // commit die hieronder nog moet worden bepaald.
                val doseToRiseRatio = episodeCumulativeCommandedU /
                    maxOf(episodeMaxDeltaTargetSoFar, DOSE_RATIO_FLOOR_DELTA)
                if (doseToRiseRatio > DOSE_RATIO_THRESHOLD) {
                    if (doseRatioElevatedSinceAt == null) doseRatioElevatedSinceAt = now
                } else {
                    doseRatioElevatedSinceAt = null
                }
                val doseRatioSustainedMin = doseRatioElevatedSinceAt?.let { minutesSince(it, now).toDouble() } ?: 0.0
                // v120 -- VLOEIENDE OVERGANG I.P.V. HARDE KNIP BIJ DOSE_RATIO_SUSTAIN_MIN
                // (17/09/2026, de gebruiker) -- was: pas bij precies
                // DOSE_RATIO_SUSTAIN_MIN minuten in 1 klap van geen demping naar
                // DOSE_RATIO_DAMPING. Nu: smooth01-ramp over dat hele venster, dus
                // AL vanaf het moment dat de verhouding verhoogd raakt geleidelijk
                // voorzichtiger, en pas exact op hetzelfde moment als voorheen (bij
                // DOSE_RATIO_SUSTAIN_MIN minuten) volledig op DOSE_RATIO_DAMPING --
                // nooit later of minder gedempt dan de oude knip, wel eerder een
                // beetje voorzichtiger.
                val doseRatioDampingFrac = smooth01(doseRatioSustainedMin / DOSE_RATIO_SUSTAIN_MIN)
                if (doseRatioDampingFrac > 0.0) {
                    status.append(
                        "DOSIS/STIJGING-VERHOUDING VERHOOGD (${"%.2f".format(doseToRiseRatio)}, " +
                            "${doseRatioSustainedMin.toInt()}m aanhoudend, ${"%.0f".format(doseRatioDampingFrac * 100)}% gedempt " +
                            "richting ${DOSE_RATIO_DAMPING}x)\n"
                    )
                }
                // v120 -- resetCeiling vervangt de vaste "1.0 of DOSE_RATIO_DAMPING"-
                // keuze door dezelfde vloeiende doseRatioDampingFrac te gebruiken als
                // plafond voor ALLE onderstaande reset-takken (vroege stijging,
                // eerste-aflevering, reentry) -- consistent, en nooit soepeler dan
                // voorheen op het moment dat de oude knip zelf al actief was.
                val resetCeiling = lerp(1.0, DOSE_RATIO_DAMPING, doseRatioDampingFrac)
                val countedDecayValue = if (lateDecayActive) {
                    (1.0 - effectiveDecay * (commitNr - 1).toDouble())
                        .coerceIn(decayFloor, 1.0)
                } else 1.0
                // 8/11/2026: bij een duidelijk sterke, vroege stijging telt elke dosis naar zijn grootte mee
                // (CommitDecayRelease), niet als een hele commit. Zo wordt de derde dosis na twee kleine vroege
                // doses niet meer bijna op de vloer gezet. Geleidelijk (release 0 tot 1) en nooit sterker dan
                // de oude afbouw.
                val commitDecayRelease = if (lateDecayActive) {
                    CommitDecayRelease.release(ctx.acceleration, ctx.deltaToTarget, ctx.iobRatio)
                } else 0.0
                val normalDecayValue = if (commitDecayRelease > 0.001) {
                    val weightedFloor = (decayFloorBase - episodeCommitWeightSum.coerceIn(0.0, 5.0) * 0.02 - postOmslagFloorCut)
                        .coerceAtLeast(POST_OMSLAG_ABSOLUTE_MIN_FLOOR)
                    val weightedDecayValue = (1.0 - effectiveDecay * episodeCommitWeightSum)
                        .coerceIn(weightedFloor, 1.0)
                    val blended = CommitDecayRelease.blend(countedDecayValue, weightedDecayValue, commitDecayRelease)
                    if (blended > countedDecayValue + 0.005) {
                        status.append(
                            "AFBOUW LOSGELATEN (sterke vroege stijging): ${"%.2f".format(countedDecayValue)}->" +
                                "${"%.2f".format(blended)} (release=${"%.2f".format(commitDecayRelease)}, " +
                                "gewogen teller=${"%.2f".format(episodeCommitWeightSum)} i.p.v. ${commitNr - 1})\n"
                        )
                    }
                    blended
                } else countedDecayValue
                lateDecayMul = if (vroegeStijgingRampFrac > 0.0) {
                    // v120 -- GELEIDELIJKE OPBOUW I.P.V. INSTANTE RESET (17/09/2026, de
                    // gebruiker) -- zie uitgebreide kdoc bij vroegeStijgingBevestigdSinds
                    // (declaratie) en vroegeStijgingRampFrac (berekening hierboven).
                    // AANLEIDING: 225 sawtooth-sprongen (>=0,30 in 1 cyclus, iobRatio
                    // al >=0,15) over 3 weken/2 gebruikers, o.a. 17/9 18:29: 0,25->1,00
                    // in 1 stap, MIDDEN in een episode met al 4 eerdere commits en
                    // opgebouwde IOB -- dit was géén "eerste commit" meer, maar de
                    // instante reset deed alsof wel. Nu: blend geleidelijk van de
                    // normale, teller-gebaseerde afbouwwaarde naar het (ook al
                    // vloeiende) resetCeiling, over VROEGE_STIJGING_RAMP_MIN minuten
                    // i.p.v. in 1 cyclus.
                    // 04/10/2026: ramp verzwakt als recentSlope al ver onder zijn eigen piek zit
                    // (stijging remt af) — zie VROEGE_STIJGING_SLOPE_KEEP_LOW. Zonder piek-info: geen demping.
                    val slopeKeep = if (recentSlopePeakInRise > 0.5) {
                        smooth01(
                            (ctx.recentSlope / recentSlopePeakInRise - VROEGE_STIJGING_SLOPE_KEEP_LOW) /
                                (VROEGE_STIJGING_SLOPE_KEEP_HIGH - VROEGE_STIJGING_SLOPE_KEEP_LOW)
                        )
                    } else 1.0
                    if (slopeKeep < 0.999) {
                        status.append(
                            "VROEGE STIJGING RAMP GEDEMPT: recentSlope ${"%.2f".format(ctx.recentSlope)} = " +
                                "${"%.0f".format(100.0 * ctx.recentSlope / recentSlopePeakInRise)}% van piek " +
                                "${"%.2f".format(recentSlopePeakInRise)} → ramp ×${"%.2f".format(slopeKeep)}\n"
                        )
                    }
                    lerp(normalDecayValue, resetCeiling, vroegeStijgingRampFrac * slopeKeep)
                } else if ((!episodeAnyRealDeliveryDone && !recentSensorNoise) ||
                    (reentry && !episodeAnyRealDeliverySinceReentry && !recentSensorNoise &&
                        (lastHypoActiveAt == null ||
                            minutesSince(lastHypoActiveAt, now) >= POST_HYPO_REENTRY_GUARD_MINUTES))
                ) {
                    // Deze twee blijven WEL instant: dit is per definitie de eerste
                    // levering van de episode resp. van een nieuwe, streng
                    // gecorroboreerde golf (isReentrySignal) -- er is op dat moment nog
                    // geen eigen IOB-opbouw uit DEZE golf om tegen te beschermen, dus
                    // geen zaagtand-risico zoals bij vroegeStijgingBevestigd hierboven.
                    // computePeakBrake()/hypoProtection() blijven ongewijzigd — als de
                    // actuele IOB/curve een reële hypo-projectie geeft, knipt
                    // hypoProtection() de dosis alsnog terug, ongeacht deze tak.
                    resetCeiling
                } else {
                    normalDecayValue
                }

                // Zie kdoc bij POST_OMSLAG_DIRECT_CUT_FRACTIE hierboven (GAT 2). Grijpt
                // ALTIJD aan, ongeacht of de vloer hierboven al bindend was — dus ook
                // bij lage commitNr of ná de vroege-stijging-reset (die inmiddels
                // zelf al !curveConfirmtOmslag vereist, maar deze rem is bewust
                // onvoorwaardelijk als extra vangnet, niet afhankelijk van welke tak
                // hierboven lateDecayMul heeft bepaald).
                //
                // AANVULLING (v85, 30/08/2026) — GAT 3: staleOmslagConfirmed vrijwaart nu ook
                // omslagDirectCut en de grendel hieronder, niet langer alleen decayFloorBaseRaw.
                // Achtergrond-analyse van de v84-vrijwaring (STALE_OMSLAG_RECENT_SLOPE_MIN,
                // zie kdoc hierboven) liet zien dat staleOmslagConfirmed weliswaar
                // decayFloorBaseRaw verhoogt (via bgStijgtNogFors), maar dat de twee
                // remmen hieronder — omslagDirectCut (tot 60% extra) en de
                // LATEDECAYMUL-GRENDEL verderop — allebei uitsluitend op
                // curveConfirmtOmslag zelf reageren, dus ook nog vol doorwerken
                // wanneer staleOmslagConfirmed diezelfde omslag al als vermoedelijk vals
                // heeft aangemerkt. Terugrekenen op de historische CSV-data (9121
                // cycli, 27/07-30/08) liet zien dat precies dít de meest kansrijke van
                // drie onderzochte varianten was: op de momenten waar staleOmslagConfirmed
                // al TRUE was, bleek de BG in 8 van de 11 gevallen (73%) nog daadwerkelijk
                // door te stijgen — vergeleken met 62% voor v84 zelf, en 33-58% voor de
                // twee andere onderzochte varianten (wachttijd weglaten, resp. een aparte
                // gezamenlijke vloer over de hele multiplier-stack). Vandaar bewust géén
                // nieuw signaal — alleen hetzelfde, al bewezen staleOmslagConfirmed nu ook
                // hier en bij de grendel toegepast, zodat v84's eigen vrijwaring niet meer
                // via deze twee sluiproutes alsnog wordt overruled.
                val omslagDirectCut = omslagDiepte * POST_OMSLAG_DIRECT_CUT_FRACTIE
                if (omslagDirectCut > 0.001 && !staleOmslagConfirmed) {
                    val voorDirectCut = lateDecayMul
                    lateDecayMul = (lateDecayMul * (1.0 - omslagDirectCut))
                        .coerceAtLeast(POST_OMSLAG_ABSOLUTE_MIN_FLOOR)
                    status.append(
                        "OMSLAG DIRECTE REM: ${"%.2f".format(voorDirectCut)}->${"%.2f".format(lateDecayMul)} " +
                            "(diepte=${"%.2f".format(omslagDiepte)})\n"
                    )
                } else if (omslagDirectCut > 0.001) {
                    status.append(
                        "OMSLAG DIRECTE REM OVERGESLAGEN (stale-omslag-vrijwaring, GAT 3): " +
                            "diepte=${"%.2f".format(omslagDiepte)}\n"
                    )
                }

                // ── Vangnet: lateDecayMul mag niet ongehinderd STIJGEN als de
                // curve-fit al een omslag heeft bevestigd (18/08/2026) ──────────
                // AANLEIDING: 18/8 20:39 — late_decay_mul sprong in één cyclus van
                // 0,16 naar 0,69 (ondanks curveConfirmtOmslag=true op dat moment:
                // curveAcceleration=-7,39, r²=0,991), waardoor episodePeakCommitU
                // (2,40U) × 0,69 de op-1-na-grootste commit van de hele episode
                // afleverde (1,67U) — exact 1 cyclus ná de feitelijke piek (11,5→
                // 11,4 mmol), terwijl BG net was gaan dalen. Kon bij nader onderzoek
                // niet met zekerheid tot ÉÉN specifieke tak hierboven worden herleid
                // (reentry/vroegeStijgingNuVoorHetEerst/eerste-levering/nieuwe-
                // maaltijd-trog bleken elk, op basis van de gelogde waarden, niet
                // van toepassing) — vandaar bewust een vangnet NA alle takken
                // hierboven, i.p.v. één specifieke tak nog strenger te maken: welk
                // pad de stijging ook veroorzaakte, een al curve-fit-bevestigde
                // omslag mag lateDecayMul nooit hoger maken dan het al bereikte
                // afbouwniveau. Hergebruikt bewust hetzelfde, elders al bewezen
                // signaal (curveConfirmtOmslag) als GAT 1 hierboven — geen nieuw
                // mechanisme, alleen hetzelfde vangnet nu ook hier, ongeacht welke
                // van de takken hierboven de stijging veroorzaakte. Raakt uitsluitend
                // een STIJGING t.o.v. vorige cyclus — een legitieme, doorgaande
                // afbouw (lateDecayMul gelijk of lager) wordt hier nooit door geraakt.
                // AANVULLING (v85, 30/08/2026): zie kdoc bij GAT 3 hierboven — ook
                // deze grendel wordt overgeslagen zolang staleOmslagConfirmed TRUE is.
                if (lateDecayMul > lastKnownLateDecayMul && curveConfirmtOmslag && !staleOmslagConfirmed) {
                    val voorGrendel = lateDecayMul
                    lateDecayMul = lastKnownLateDecayMul
                    status.append(
                        "LATEDECAYMUL-GRENDEL (bevestigde omslag): ${"%.2f".format(voorGrendel)}->" +
                            "${"%.2f".format(lateDecayMul)} (curveAccel=${"%.2f".format(ctx.curveAcceleration)} " +
                            "r²=${"%.2f".format(ctx.curveFitR2)})\n"
                    )
                } else if (lateDecayMul > lastKnownLateDecayMul && curveConfirmtOmslag) {
                    status.append(
                        "LATEDECAYMUL-GRENDEL OVERGESLAGEN (stale-omslag-vrijwaring, GAT 3)\n"
                    )
                }

                // v88: smalle, IOB-gated tweede bodem — zie kdoc bij
                // JOINT_FLOOR_MIN_COMMIT_IOB_FACTOR hierboven. Alleen als IOB geen
                // reden tot voorzichtigheid geeft (commitIobFactor dicht bij 1,0) EN
                // BG nog altijd fors boven target staat, mag lateDecayMul niet verder
                // wegzakken dan LATE_DECAY_SECONDARY_FLOOR — i.p.v. de veel lagere
                // POST_OMSLAG_ABSOLUTE_MIN_FLOOR hierboven. Bewust NA de GRENDEL
                // hierboven (kan dus een net door de grendel teruggezette waarde nog
                // optillen tot de tweede bodem, nooit andersom).
                if (allowCommitBoost && commitAccessOk &&
                    commitIobFactor >= JOINT_FLOOR_MIN_COMMIT_IOB_FACTOR &&
                    ctx.input.bgNow > ctx.input.targetBG + LATE_DECAY_SECONDARY_FLOOR_MARGIN_MMOL &&
                    lateDecayMul < LATE_DECAY_SECONDARY_FLOOR
                ) {
                    val voorSecondaryFloor = lateDecayMul
                    lateDecayMul = LATE_DECAY_SECONDARY_FLOOR
                    status.append(
                        "LATEDECAYMUL TWEEDE BODEM (v88, lage IOB + BG fors boven target): " +
                            "${"%.2f".format(voorSecondaryFloor)}->${"%.2f".format(lateDecayMul)} " +
                            "(commitIobFactor=${"%.2f".format(commitIobFactor)} BG=${"%.2f".format(ctx.input.bgNow)} " +
                            "target=${"%.2f".format(ctx.input.targetBG)})\n"
                    )
                }

                // v142: ondergrens die meegroeit met de tijd dat de BG hoog blijft zonder te dalen
                // (zie kdoc bij highPlateauSince). Niet bij hoge IOB-ratio.
                if (allowCommitBoost && commitAccessOk &&
                    highPlateauFracThisCycle > 0.0 &&
                    ctx.iobRatio < HIGH_PLATEAU_MAX_IOB_RATIO
                ) {
                    val plateauFloor = HIGH_PLATEAU_LDM_FLOOR_MAX * highPlateauFracThisCycle +
                        HOLD_LDM_EXTRA * plateauHoldBoostThisCycle
                    if (lateDecayMul < plateauFloor) {
                        val voorPlateauFloor = lateDecayMul
                        lateDecayMul = plateauFloor
                        status.append(
                            "LATEDECAYMUL PLATEAU-BODEM (v142): ${"%.2f".format(voorPlateauFloor)}->${"%.2f".format(lateDecayMul)} " +
                                "(gewicht=${"%.2f".format(highPlateauFracThisCycle)})\n"
                        )
                    }
                }

                // v150: bodem bij een langzame, aanhoudende stijging met lage IOB. Geleidelijk (gewicht 0..1),
                // en met dezelfde rem als de steile bodem (net veel gegeven of hoge IOB-ratio).
                if (allowCommitBoost && commitAccessOk &&
                    !curveConfirmtOmslag &&
                    !postHypoBrakeActive &&
                    slowRiseWeightThisCycle > 0.001 &&
                    lateDecayMul < SLOW_RISE_LDM_FLOOR
                ) {
                    val slowFloorKeep = SteepRiseGuards.floorKeep(
                        deliveredInLastMinutes(now, SteepRiseGuards.FLOOR_WINDOW_MIN),
                        if (episodePeakCommitU > 1e-9) episodePeakCommitU else config.maxSMB * 0.4,
                        ctx.iobRatio
                    )
                    val slowWeight = slowRiseWeightThisCycle * slowFloorKeep
                    if (slowWeight > 0.001) {
                        val voorSlowRise = lateDecayMul
                        lateDecayMul = lerp(lateDecayMul, SLOW_RISE_LDM_FLOOR, slowWeight)
                        status.append(
                            "LATEDECAYMUL LANGZAME-STIJGING-BODEM (v150): ${"%.2f".format(voorSlowRise)}->${"%.2f".format(lateDecayMul)} " +
                                "(gewicht=${"%.2f".format(slowWeight)})\n"
                        )
                    }
                }

                // v147: milde bodem zolang de BG duidelijk blijft stijgen ver boven target. Zie
                // RISING_LDM_FLOOR. Gemeten op 24 dagen: +0,5 U per dag, minuten boven 10 gehalveerd.
                // Bij een steile stijging (slope 4-6 mmol/u en hoger) gaat de bodem geleidelijk naar
                // RISING_LDM_STEEP_FLOOR en telt de drempel boven target al vanaf RISING_LDM_STEEP_MIN_ABOVE_TARGET.
                val risingSteepFrac = smooth01(
                    (ctx.recentSlope - RISING_LDM_STEEP_SLOPE_START) /
                        (RISING_LDM_STEEP_SLOPE_FULL - RISING_LDM_STEEP_SLOPE_START)
                )
                // Dynamisch (23/10/2026, zie SteepRiseGuards): de verhoging verdwijnt weer als er net veel is
                // gegeven of de IOB-ratio al hoog is.
                val floorRef = if (episodePeakCommitU > 1e-9) episodePeakCommitU else config.maxSMB * 0.4
                val risingFloorKeep = SteepRiseGuards.floorKeep(
                    deliveredInLastMinutes(now, SteepRiseGuards.FLOOR_WINDOW_MIN), floorRef, ctx.iobRatio
                )
                val risingSteepKeep = risingSteepFrac * risingFloorKeep
                val risingLdmFloor = lerp(RISING_LDM_FLOOR, RISING_LDM_STEEP_FLOOR, risingSteepKeep)
                val risingMinAbove = lerp(RISING_LDM_MIN_ABOVE_TARGET, RISING_LDM_STEEP_MIN_ABOVE_TARGET, risingSteepKeep)
                // v149: de bodem werkt met een gewicht van 0 tot 1 i.p.v. aan/uit. Afstand boven de drempel,
                // slope en delta5m groeien geleidelijk in. De rem (net veel gegeven, hoge IOB-ratio) geldt nu
                // ook voor de basisbodem.
                val risingAboveFrac = smooth01(
                    (ctx.input.bgNow - (ctx.input.targetBG + risingMinAbove)) / RISING_LDM_RAMP_MMOL
                )
                val risingSlopeFrac = smooth01(
                    (ctx.recentSlope - (RISING_LDM_MIN_SLOPE - 0.5)) / RISING_LDM_SLOPE_RAMP
                )
                val risingDeltaFrac = smooth01(
                    (ctx.recentDelta5m - (RISING_LDM_MIN_DELTA5M - 0.1)) / RISING_LDM_DELTA_RAMP
                )
                val risingWeight = risingAboveFrac * minOf(risingSlopeFrac, risingDeltaFrac) * risingFloorKeep
                if (allowCommitBoost && commitAccessOk &&
                    !curveConfirmtOmslag &&
                    !postHypoBrakeActive &&
                    risingWeight > 0.001 &&
                    lateDecayMul < risingLdmFloor
                ) {
                    val voorRisingFloor = lateDecayMul
                    lateDecayMul = lerp(lateDecayMul, risingLdmFloor, risingWeight)
                    status.append(
                        "LATEDECAYMUL STIJGING-BODEM (v149): ${"%.2f".format(voorRisingFloor)}->${"%.2f".format(lateDecayMul)} " +
                            "(gewicht=${"%.2f".format(risingWeight)} delta5m=${"%.2f".format(ctx.recentDelta5m)} " +
                            "slope=${"%.1f".format(ctx.recentSlope)})\n"
                    )
                }

                // Onthoud de volledig-aangepaste stand van dit cyclus voor als een
                // latere cyclus het commit-blok overslaat (zie kdoc bij
                // lastKnownLateDecayMul hierboven).
                lastKnownLateDecayMul = lateDecayMul

                // Experiment "cover decay" (10/11/2026), see CoverDecay. After the line above on purpose: the stored
                // value stays the old one, so the old rules of the next cycle do not change. Strength 0 = no change.
                lateDecayMul = blendCoverDecay(ctx, lateDecayMul, commitNr, now.millis, status)

                logRow.toppingOutBoost = toppingOutBoost
                if (postOmslagFloorCut > 0.001) {
                    status.append(
                        "POST-OMSLAG VLOER: ${"%.2f".format(decayFloorNaCommits)}->${"%.2f".format(decayFloor)} " +
                            "(diepte=${"%.2f".format(omslagDiepte)} accel=${"%.2f".format(ctx.curveAcceleration)})\n"
                    )
                }
                if (lateDecayActive) {
                    val toppingOutSuffix = if (toppingOutBoost > 0.001)
                        " toppingOut=+${"%.2f".format(toppingOutBoost)}(R²=${"%.2f".format(ctx.curveFitR2)})"
                    else ""
                    status.append(
                        "COMMIT DECAY ×${"%.2f".format(lateDecayMul)} (#$commitNr decay=${"%.2f".format(effectiveDecay)} budget=${"%.2f".format(episodeBoostBudgetU)}U$toppingOutSuffix)\n"
                    )
                }
                logRow.commitPostPeakFactor = postPeak.commitFactor
                // BACKLOG (v85, 30/08/2026) — AFGEHANDELD in v88, maar NIET zoals hier
                // oorspronkelijk voorgesteld. Een herberekening op de volledige CSV-set
                // (zie kdoc bij JOINT_FLOOR_MIN_COMMIT_IOB_FACTOR bovenaan dit bestand)
                // liet zien dat een generieke ondergrens over alle 6 factoren hieronder
                // samen te grof was — de meeste momenten waarop de stack diep wegzakte,
                // deden dat TERECHT vanwege hoge IOB, en een blanco vloer had daar
                // regelmatig alsnog tot een lage BG-waarde geleid. De enige schone,
                // veilige deelverzameling bleek steeds lateDecayMul alléén te zijn, bij
                // lage IOB — vandaar een smalle, specifieke tweede bodem op lateDecayMul
                // zelf (LATE_DECAY_SECONDARY_FLOOR), niet op deze hele vermenigvuldiging.
                // ── EXPLOSIEVE STIJGING — zie kdoc bij EXPLOSIVE_RISE_LOWER ──
                // Vloeiende (kwadratische) boost tussen EXPLOSIVE_RISE_LOWER en
                // EXPLOSIVE_RISE_UPPER mmol/5min, alleen tijdens een bevestigde
                // maaltijd, bij voldoende betrouwbaar signaal, niet te hoge IOB,
                // een ruime hypoNoInsulinProjection (dezelfde poort als de
                // bestaande strongRisingWithIob-bypass), en maximaal
                // EXPLOSIVE_RISE_MAX_CYCLES opeenvolgende cycli per episode.
                val explosiveRiseGuardOk =
                    mealSignal.state == MealState.CONFIRMED &&
                        ctx.consistency >= config.minConsistency &&
                        ctx.iobRatio < EXPLOSIVE_RISE_MAX_IOB_RATIO &&
                        hypoNoInsulinProjection >= EXPLOSIVE_RISE_PROJ_MIN_GATE &&
                        explosiveRiseBoostCycles < EXPLOSIVE_RISE_MAX_CYCLES
                val explosiveRiseFrac =
                    if (explosiveRiseGuardOk) {
                        val raw = ((ctx.recentDelta5m - EXPLOSIVE_RISE_LOWER) /
                            (EXPLOSIVE_RISE_UPPER - EXPLOSIVE_RISE_LOWER)).coerceIn(0.0, 1.0)
                        Math.pow(raw, EXPLOSIVE_RISE_POWER)
                    } else 0.0
                val explosiveRiseMul = 1.0 + explosiveRiseFrac * EXPLOSIVE_RISE_MAX_EXTRA
                if (explosiveRiseFrac > 0.0) {
                    explosiveRiseBoostCycles++
                    status.append(
                        "EXPLOSIEVE STIJGING: delta5m=${"%.2f".format(ctx.recentDelta5m)} " +
                            "frac=${"%.2f".format(explosiveRiseFrac)} mul=${"%.2f".format(explosiveRiseMul)} " +
                            "(cyclus ${explosiveRiseBoostCycles}/${EXPLOSIVE_RISE_MAX_CYCLES})\n"
                    )
                }
                explosiveRiseFracThisCycle = explosiveRiseFrac
                explosiveRiseMulThisCycle = explosiveRiseMul
                explosiveRiseActiveThisCycle = explosiveRiseFrac > 0.0

                // ── AFREMMING-IOB-REM (04/10/2026, de gebruiker) ────────────────────────────
                // Zie kdoc bij DECEL_IOB_BRAKE_MAX_CUT. Extra, vloeiende demping van de commit
                // als (1) de stijging al duidelijk afremt (recentSlope ver onder zijn eigen piek),
                // (2) er al veel insuline werkzaam is (IOB x ISF) en (3) de BG nog dicht bij
                // target zit (daar is een hypo het risico, niet een hoge piek).
                val decelIobBrake = run {
                    if (recentSlopePeakInRise <= 0.5) return@run 1.0
                    val slopeRatio = ctx.recentSlope / recentSlopePeakInRise
                    val decelFrac = smooth01((DECEL_IOB_BRAKE_RATIO_HIGH - slopeRatio) /
                        (DECEL_IOB_BRAKE_RATIO_HIGH - DECEL_IOB_BRAKE_RATIO_LOW))
                    val iobCoverMmol = ctx.input.currentIOB * ctx.input.effectiveISF
                    val coverFrac = smooth01((iobCoverMmol - DECEL_IOB_BRAKE_COVER_LOW_MMOL) /
                        (DECEL_IOB_BRAKE_COVER_HIGH_MMOL - DECEL_IOB_BRAKE_COVER_LOW_MMOL))
                    val nearTargetFrac = 1.0 - smooth01(
                        (ctx.deltaToTarget - DECEL_IOB_BRAKE_NEAR_TARGET_MMOL) / DECEL_IOB_BRAKE_NEAR_TARGET_RAMP_MMOL
                    )
                    val brake = 1.0 - DECEL_IOB_BRAKE_MAX_CUT * decelFrac * coverFrac * nearTargetFrac
                    if (brake < 0.99) {
                        status.append(
                            "AFREMMING-IOB-REM: ×${"%.2f".format(brake)} (slope ${"%.0f".format(slopeRatio * 100)}% van piek, " +
                                "IOB×ISF=${"%.1f".format(iobCoverMmol)} mmol, deltaTarget=${"%.1f".format(ctx.deltaToTarget)})\n"
                        )
                    }
                    brake
                }

                // v152: smooth start of the commit between 0.5 and 0.8 mmol/L above target (1.0 above 0.8).
                val commitDeltaWeight = accelFirst.deltaWeight
                if (allowCommitBoost && commitDeltaWeight < 1.0 - 1e-9) {
                    status.append(
                        "COMMIT deltaWeight=${"%.2f".format(commitDeltaWeight)} " +
                            "(deltaToTarget=${"%.2f".format(ctx.deltaToTarget)}, smooth start 0.5 to 0.8)\n"
                    )
                }
                val commitDose =
                    if (allowCommitBoost && commitAccessOk)
                        (config.maxSMB * fraction * commitIobFactor * prePeakMul * postPeak.commitFactor * rawPlateauPenalty * decelTrendFactor * commitAggressionMul * lateDecayMul * explosiveRiseMul * decelIobBrake * stepDecelBrake * commitDeltaWeight)
                            .coerceAtMost(config.maxSMB)
                    else 0.0
                logRow.commitDoseRaw = commitDose

                // ── Voorkom dat finalDose de late-commit-afbouw omzeilt (08/07/2026) ──
                // PROBLEEM: committedDose = maxOf(finalDose, commitDose) liet finalDose
                // (het basis-energiemodel — weet niets van commit-nummer of afbouw)
                // altijd winnen zodra de BG genoeg was gestegen, wat bij een echte
                // maaltijd al snel gebeurt. lateDecayMul daalde intussen keurig
                // (zichtbaar in de logs), maar had in de praktijk geen effect omdat
                // finalDose het gewoon overnam — de afbouw was daardoor decoratief.
                //
                // OPLOSSING, met de gebruikers kanttekening verwerkt: alleen als de stijging
                // daadwerkelijk nog doorzet (bgStijgtNogFors — dezelfde voorwaarde die
                // decayFloor hierboven al verhoogt) mag finalDose een NIEUW, hoger
                // piekpunt zetten. Commit 2 mag dus best groter zijn dan commit 1 als
                // de versnelling dat rechtvaardigt — maar zonder die doorzettende
                // stijging wordt finalDose begrensd op het hoogste punt dat deze
                // episode al is bereikt (episodePeakCommitU) keer lateDecayMul, zodat
                // de afbouw daadwerkelijk bindend wordt. Na een eventuele nieuwe piek
                // (bij een echte versnelling) gaat de afbouw van latere commits weer
                // verder vanaf dát nieuwe, hogere punt — niet vanaf de oorspronkelijke
                // eerste commit. De eerste commit zelf (commitNr <= 1) wordt nooit
                // begrensd door deze regel.
                // ── bgStijgtNogFors-demping ná een vervroegde commit (14/07/2026) ──
                // Zie kdoc bij VROEGE_STIJGING_BGSTIJGT_DEMPING. Zonder deze demping
                // kon bgStijgtNogFors kort ná een net-al-vervroegde grote commit
                // (zelfde, doorlopende stijging) opnieuw een volledig ongeplafonneerde
                // finalDose doorlaten — een TWEEDE grote uitschieter bovenop de
                // eerste, in plaats van een verschuiving in de tijd. Alleen actief
                // zolang er nog geen plateau is geweest sinds die vervroegde commit;
                // ná een plateau (oprecht nieuwe gang, bijv. 2e gang van de maaltijd)
                // werkt bgStijgtNogFors weer volledig ongewijzigd (bypassStrength=1.0).
                // 07/11/2026 (de gebruiker, 20:02-20:17): de demping 0,30 hield de commit vast op
                // 0,86U terwijl de algoritme zelf 3,5U wilde. De vlag "plateau" was nog niet gezet
                // terwijl er een duidelijke nieuwe stijging was. Gradueel gemaakt: de demping
                // vervaagt van 0,30 naar 1,0 met NewRiseWeight (lerp, geen stap).
                val newRiseWeightBypass = NewRiseWeight.calculate(
                    ctx.input.bgNow,
                    ctx.input.bgHistory
                        .filter { it.first.millis >= now.millis - NewRiseWeight.WINDOW_MIN * 60_000L }
                        .map { it.second },
                    ctx.recentSlope
                )
                val bgStijgtNogForsBypassStrength = when {
                    !bgStijgtNogFors -> 0.0
                    !vroegeStijgingBevestigdUsedThisEpisode -> 1.0
                    plateauSinceVroegeStijging -> 1.0
                    else -> VROEGE_STIJGING_BGSTIJGT_DEMPING +
                        newRiseWeightBypass * (1.0 - VROEGE_STIJGING_BGSTIJGT_DEMPING)
                }
                // ── Piek nog niet verankerd (15/07/2026) ──────────────────
                // Zie kdoc bij PEAK_ANCHOR_THRESHOLD_FRAC hierboven. Zolang geen
                // enkele commit deze episode ≥75% van maxSMB heeft gehaald, is
                // episodePeakCommitU nog 0 — dan NOOIT plafonneren op basis daarvan
                // (dat zou alles tot 0 knijpen), gewoon hetzelfde gedrag als de
                // allereerste commit van de episode.
                val episodePeakAnchored = episodePeakCommitU > 1e-9

                // ── Piek-nabijheid voor het EERSTE, nog niet verankerde anker
                // (18/07/2026) ─────────────────────────────────────────
                // Incident 18/07 08:27: episodePeakCommitU stond nog op 0 (geen enkele
                // commit had ooit >=75% van maxSMB gehaald), dus gold de bypass
                // hieronder (commitNr<=1 || !episodePeakAnchored) onbeperkt — finalDose
                // (het losse energiemodel, "weet niets van commit-nummer of afbouw")
                // won ongeplafonneerd met 2,90U over de normale commit-formule (0,50U),
                // geleverd terwijl BG (6,6) al zo goed als op de voorspelde piek (7,8,
                // werkelijk bereikt: 6,7) zat. De bestaande bescherming vangt alleen een
                // TWEEDE ongeplafonneerde uitschieter op — niet de allereerste, en die
                // eerste viel hier toevallig laat in de stijging.
                //
                // commitNr<=1 blijft bewust volledig vrij (eerste commit van de episode
                // — dat is precies het front-load-moment). Voor commitNr>1 zónder anker
                // schalen we finalDose nu naar hoeveel stijging er volgens de
                // piekvoorspelling nog te gaan is: vroeg in de stijging (nog ver van
                // predictedPeak) nauwelijks beperkt, dicht bij/op de voorspelde piek
                // sterk beperkt (nooit volledig naar 0 — de piekvoorspelling zelf kan
                // nog bijstellen).
                val firstUnanchoredPeakRoom =
                    (peak.predictedPeak - ctx.input.targetBG).coerceAtLeast(0.5)
                val firstUnanchoredProgress =
                    (ctx.deltaToTarget / firstUnanchoredPeakRoom).coerceIn(0.0, 1.0)

                // ── Vroeg-in-episode uitzondering (21/07/2026) ─────────────
                // AANLEIDING (maaltijd 21/07 18:32-19:32): predictedPeak wordt drie
                // regels hierboven altijd minimaal op bgNow gevloerd. Vroeg in een
                // episode heeft het ballistische model (momentum/posSlopeArea) nog
                // geen basis om verder dan bgNow te voorspellen — predictedPeak staat
                // dan simpelweg op die vloer, NIET omdat de piek al bereikt is. Met
                // predictedPeak==bgNow wordt firstUnanchoredProgress hierboven altijd
                // 1.0 (peakRoom en deltaToTarget zijn dan gelijk), dus kneep dit de
                // eerste, nog niet verankerde commits altijd terug tot de bodem van
                // firstUnanchoredCapFactor — ook als BG overduidelijk nog steeg.
                // Concreet: 18:32:07 (commit 2, slope=1,85) en 18:42:16 (commit 3,
                // slope=1,29) werden zo teruggeknepen tot resp. 1,02U en 0,83U
                // terwijl early_target_u daar 5,14U toestond — gevolgd door een
                // stilte van 25 minuten terwijl BG doorkroop van 9,6 naar 10,0.
                //
                // ONDERSCHEID MET het oorspronkelijke incident waarvoor deze cap
                // gebouwd is (18/07 08:27, zie kdoc hieronder): daar had predictedPeak
                // al wél een ballistische voorsprong op bgNow (7,8 vs. 6,6 — 1,2
                // mmol), dus predictedPeakOpVloer hieronder is daar FALSE en blijft
                // de bestaande, al gevalideerde cap onveranderd van kracht.
                //
                // Getoetst op de volledige week 14-21/07: met alle drie de
                // voorwaarden hieronder (aantoonbare stijging ÉN predictedPeak nog op
                // de vloer ÉN duidelijk boven target) raakt de uitzondering vrijwel
                // uitsluitend de 21/07-episode zelf (8 van de 10 momenten in de hele
                // week) — een losse OR-toets op alleen slope bleek 98 momenten te
                // raken, inclusief gevallen met een dalende recentSlope (topping-out,
                // hoort níet vrijgesteld) en momenten dicht bij target (hoort ook niet
                // vrijgesteld) — vandaar de drie afzonderlijke, elk noodzakelijke,
                // voorwaarden.
                //
                // Bewust GEDEMPT (max -30% i.p.v. de normale -65%) in plaats van
                // volledig vrijgesteld: dit verdubbelt ruwweg de ruimte voor deze
                // twee soort commits in plaats van te vervier-/verdrievoudigen, in
                // lijn met "de eerste nog wát sterker" i.p.v. een volledig loslaten —
                // de bestaande afbouw-/budgetmechanismen verderop in de episode
                // moeten dit bovendien nog corrigeren op het totaal, dat is nog niet
                // end-to-end doorgerekend voor déze specifieke episode.
                val strongRiseNow = ctx.slope >= 0.6 && ctx.recentSlope >= 0.3
                val predictedPeakOpVloer = (peak.predictedPeak - ctx.input.bgNow) < 0.05
                val duidelijkBovenTarget = ctx.deltaToTarget > 2.0
                val firstUnanchoredCapFactor = if (strongRiseNow && predictedPeakOpVloer && duidelijkBovenTarget) {
                    (1.0 - 0.30 * smooth01(firstUnanchoredProgress)).also {
                        status.append(
                            "VROEG-EPISODE CAP VERZACHT: predictedPeak nog op bgNow-vloer, " +
                                "slope=${"%.2f".format(ctx.slope)} rSlope=${"%.2f".format(ctx.recentSlope)} " +
                                "deltaTarget=${"%.2f".format(ctx.deltaToTarget)}\n"
                        )
                    }
                } else {
                    1.0 - 0.65 * smooth01(firstUnanchoredProgress)
                }

                // Rem op de bypass (23/10/2026, zie SteepRiseGuards): na een grote eerste commit mag
                // bgStijgtNogFors finalDose niet opnieuw ongeplafonneerd doorlaten als er in de laatste
                // 15 minuten al ongeveer het piekcommit-bedrag is gegeven. De grens loopt op naarmate de BG
                // verder boven target komt, zodat een echt grote maaltijd zijn ruimte houdt.
                // Incident 23/10 22:11-22:21: 3 commits van 3,4-3,5 U achter elkaar (10,5 U in 15 minuten).
                val bypassGivenRecentU = deliveredInLastMinutes(now, SteepRiseGuards.BYPASS_WINDOW_MIN)
                val bypassLimitU = SteepRiseGuards.bypassLimitU(episodePeakCommitU, ctx.deltaToTarget)
                val bypassLimited = bgStijgtNogFors && commitNr > 1 && episodePeakAnchored &&
                    bypassGivenRecentU >= bypassLimitU
                if (bypassLimited) {
                    status.append(
                        "BYPASS-REM: ${"%.2f".format(bypassGivenRecentU)}U in ${SteepRiseGuards.BYPASS_WINDOW_MIN}m " +
                            ">= grens ${"%.2f".format(bypassLimitU)}U (piekcommit ${"%.2f".format(episodePeakCommitU)}U) " +
                            "-> geen ongeplafonneerde finalDose\n"
                    )
                }
                val bgStijgtNogForsBypassOk = bgStijgtNogFors && !bypassLimited
                val bgStijgtNogForsNaderendEff = if (bypassLimited) 0.0 else bgStijgtNogForsNaderend
                val cappedFinalDose = if (commitNr <= 1) {
                    finalDose
                } else if (!episodePeakAnchored) {
                    val baseCap = config.maxSMB * firstUnanchoredCapFactor
                    // ── Omslag-rem ook zonder anker (04/08/2026) ────────
                    // AANLEIDING: 4/8 13:26 — bij een gemiddelde maaltijd (piek
                    // 8,5, nooit >=75% van maxSMB in één commit) verankert
                    // episodePeakCommitU nooit, dus loopt de HELE episode via
                    // deze tak. Die kende curveConfirmtOmslag/omslagDiepte
                    // (hierboven, ~regel 6972-6980/7080) tot nu toe niet — de
                    // curve-fit had de omslag om 13:26 al bevestigd (r²=0,99,
                    // curveAcceleration=-2,10) maar deze cap reageerde daar
                    // niet op: nog 1,08U terwijl BG niet meer steeg.
                    // Teruggerekend tegen alle 8 beschikbare dagen: 45 cycli
                    // met een unanchored episode + bevestigde omslag +
                    // commit_dose_final>0,3U — o.a. ook een deel van de 3/8-
                    // avondmaaltijd (18:38-18:58) waar dit meespeelde naast de
                    // in v53 al gefixte post-hypo-brake. Hergebruikt bewust
                    // dezelfde, al elders beproefde omslagDiepte/
                    // POST_OMSLAG_DIRECT_CUT_FRACTIE (0,60) als de anchored-
                    // path's decayFloor hierboven — geen nieuw, ongetest
                    // mechanisme, alleen hetzelfde signaal nu ook hier
                    // toegepast. commitNr<=1 blijft bewust ongemoeid (idem
                    // hierboven).
                    val omslagCapCut = omslagDiepte * POST_OMSLAG_DIRECT_CUT_FRACTIE
                    // ── Koppel de unanchored-cap ook aan lateDecayMul (06/08/2026) ──
                    // AANLEIDING: 6/8 06:24 — ontbijt (piek 8,2, nooit verankerd). De
                    // commit-tak zelf was al volledig afgebouwd (commitDoseRaw=0,00,
                    // lateDecayMul=0,04 — 96% afbouw) ná een bevestigde omslag
                    // (curveAcceleration=-6,18, r²=0,96), maar committedDose =
                    // maxOf(cappedFinalDose, commitDose) liet de finalDose-tak alsnog
                    // winnen: 0,79U, want déze cap kende alleen omslagCapCut (max -60%)
                    // en negeerde lateDecayMul volledig — in tegenstelling tot de
                    // ANCHORED tak hieronder, die finalDose al langer plafonneert op
                    // 'episodePeakCommitU * lateDecayMul'. Dezelfde koppeling nu ook
                    // hier, zodat een al bevestigd sterk-afgebouwd commit-signaal niet
                    // meer via de andere tak wordt overruled. minCommitDose*0.5 blijft
                    // de ondergrens (nooit volledig naar 0, zoals bij de eerdere
                    // omslag-rem-fix).
                    //
                    // 20/09/2026 (de gebruiker, maaltijd 14:14) — ook decelTrendFactor
                    // hier meegenomen. Zonder deze koppeling won cappedFinalDose het via
                    // maxOf(cappedFinalDose, commitDose) van een allang teruggeschroefde
                    // commitDose zodra een maaltijd nooit één commit >=75% van maxSMB
                    // haalt (episodePeakAnchored blijft dan false, dus DEZE tak loopt de
                    // hele episode) — decelTrendFactor zelf zit alleen in de commitDose-
                    // formule, dus werd volledig genegeerd. Incident 20/09 14:04-14:14:
                    // accel daalde 36% t.o.v. eigen piek (0,42->0,27), commitDoseRaw zakte
                    // terecht van 1,45U naar 0,17U, maar cappedFinalDose bleef op 0,44U
                    // staan (curve_confirmt_omslag was nog False, dus omslagCapCut=0) en
                    // won de maxOf — decelTrendFactor had daardoor geen enkel effect op
                    // de uiteindelijke dosis. Nu ook hier vermenigvuldigd, op dezelfde
                    // plek als lateDecayMul, met dezelfde ondergrens.
                    val cap = (baseCap * (1.0 - omslagCapCut) * lateDecayMul * decelTrendFactor)
                        .coerceAtLeast(config.minCommitDose * 0.5)
                    if (omslagCapCut > 0.001 && cap < baseCap - 1e-9) {
                        status.append(
                            "FIRST-ANCHOR CAP OMSLAG-REM: ${"%.2f".format(baseCap)}→${"%.2f".format(cap)}U " +
                                "(diepte=${"%.2f".format(omslagDiepte)})\n"
                        )
                    }
                    if (finalDose > cap) {
                        status.append(
                            "FIRST-ANCHOR CAP: predictedPeak=${"%.1f".format(peak.predictedPeak)} " +
                                "progress=${"%.2f".format(firstUnanchoredProgress)} " +
                                "finalDose ${"%.2f".format(finalDose)}→${"%.2f".format(cap)}U\n"
                        )
                    }
                    finalDose.coerceAtMost(cap)
                } else if (bgStijgtNogForsBypassOk && bgStijgtNogForsBypassStrength >= 1.0) {
                    finalDose
                } else if (bgStijgtNogForsBypassOk) {
                    finalDose.coerceAtMost(episodePeakCommitU * bgStijgtNogForsBypassStrength)
                } else {
                    // 20/09/2026 (de gebruiker) -- decelTrendFactor ook hier meegenomen,
                    // zelfde reden als bij de unanchored cap hierboven: dit plafond kende
                    // decelTrendFactor tot nu toe niet, dus kon cappedFinalDose ook in de
                    // ANCHORED episode de maxOf winnen van een allang afgebouwde commitDose.
                    val normaalGeplafonneerd = finalDose.coerceAtMost(episodePeakCommitU * lateDecayMul * decelTrendFactor)
                    if (bgStijgtNogForsNaderendEff > 0.001) {
                        val geblend = normaalGeplafonneerd +
                            bgStijgtNogForsNaderendEff * (finalDose - normaalGeplafonneerd)
                        status.append(
                            "BGSTIJGT-NOG-FORS NADEREND ×${"%.2f".format(bgStijgtNogForsNaderendEff)}: " +
                                "${"%.2f".format(normaalGeplafonneerd)}->${"%.2f".format(geblend)}U\n"
                        )
                        geblend
                    } else normaalGeplafonneerd
                }

                // Vóór de AIGF-boost: dit is de dosis die telt voor "is dit de
                // eerste écht bevestigde commit van deze episode" (zie hieronder)
                // — de AIGF-B-berekening zelf mag niet meebepalen of ze getriggerd
                // wordt (kip-ei), dus de anchor-toets gebruikt bewust de
                // ONGEBOOSTE waarde.
                val preAigfCommittedDose =
                    if (peakCategory >= PeakCategory.HIGH)
                        maxOf(cappedFinalDose, commitDose * 1.15)
                    else
                        maxOf(cappedFinalDose, commitDose)

                // ── AIGF: historie-sample wegschrijven bij het eerste écht
                // bevestigde commit van deze episode (28/07/2026, de gebruiker; drempel
                // losgekoppeld van het dosis-anker 07/08/2026, de gebruiker; HERONTWERP
                // 16/08/2026 — de LIVE berekening/toepassing van component B
                // gebeurt nu vroeg in de cyclus, zie kdoc bij lastSmoothedAigfBPct;
                // dit blok doet alleen nog het wegschrijven naar de 7-daagse
                // baseline-historie, met dezelfde dosis-drempel als voorheen om
                // te voorkomen dat elke kleine correctie als "maaltijd" in de
                // baseline terechtkomt) ──────────────────────────────────────
                // Zie kdoc bij FclActivitySensitivity.kt en bij
                // AIGF_B_FREEZE_THRESHOLD_FRAC hierboven. Gebruikt bewust de
                // ONGEBOOSTE waarde (preAigfCommittedDose) — voorkomt dat AIGF-B
                // zelf meebepaalt of dit als "echte maaltijd" telt (kip-ei).
                // episodeAigfBWakeOverlapFrac is hier de LIVE waarde van eerder
                // deze cyclus (zie hierboven) — geen aparte herberekening meer nodig.
                if (aigfEnabled &&
                    !episodeAigfBFrozen &&
                    preAigfCommittedDose >= config.maxSMB * AIGF_B_FREEZE_THRESHOLD_FRAC
                ) {
                    episodeAigfBFrozen = true
                    status.append(
                        "AIGF-B HISTORIE-SAMPLE (echte maaltijd bevestigd, live waarde nu ${"%.1f".format(episodeAigfBPct)}%)\n"
                    )
                    // Historie bijschrijven — component A altijd (continu, geen
                    // wakker-eis), component B alleen als dit venster overtuigend
                    // wakker was (zie WAKE_OVERLAP_MIN_FOR_HISTORY: anders raakt de
                    // "typisch wakker"-baseline zelf weer vervuild met slaapuren).
                    if (input.activityCal24h >= 0.0) {
                        val ha = FclActivitySensitivity.record(
                            FclActivitySensitivity.loadHistoryA(context), now.millis, input.activityCal24h
                        )
                        FclActivitySensitivity.saveHistoryA(context, ha)
                    }
                    if (episodeAigfBWakeOverlapFrac >= FclActivitySensitivity.WAKE_OVERLAP_MIN_FOR_HISTORY && input.activityCal4h >= 0.0) {
                        val hb = FclActivitySensitivity.record(
                            FclActivitySensitivity.loadHistoryB(context), now.millis, input.activityCal4h
                        )
                        FclActivitySensitivity.saveHistoryB(context, hb)
                    }
                }

                // ── AIGF-verhoging op de grote commit(s) (14/07/2026, 
                // herzien 28/07/2026, HERONTWERP 16/08/2026) ─────────────────
                // Toegepast op het commit-resultaat zelf (niet op finalDose of
                // andere doses elders) — dit IS "de grote commit(s)" waar de
                // gebruiker het over had. Gebruikt component B, sinds 16/08/2026
                // een LIVE, elke cyclus gladgestreken waarde (zie kdoc bij
                // lastSmoothedAigfBPct) i.p.v. een per-episode bevroren
                // momentopname — elke commit krijgt zo zijn eigen, actuele
                // inschatting i.p.v. de inschatting van de eerste commit van de
                // episode. Alleen actief als AIGF-B<100 (minder gevoelig, meer
                // insuline nodig); AIGF-A>100 werkt uitsluitend via de
                // afterload-reductie hieronder (zie aigfAfterloadScale).
                val aigfCommitBoost = if (aigfEnabled && episodeAigfBPct < 100.0 - 1e-9)
                    (100.0 / episodeAigfBPct)
                else 1.0
                val committedDoseBeforePeakCap = preAigfCommittedDose * aigfCommitBoost
                doseCutTrace.mark("COMMIT_DECAY_ANCHOR_CAPS", committedDoseBeforePeakCap)
                // 8/11/2026 (23:12: 3,38U bij een voorspelde piek van 6,7): de commit mag niet meer zijn dan
                // CAP_FACTOR keer wat de voorspelde piek nodig heeft. Zelfde regel als de vroege dosis
                // (EarlyBoostCap): vloeiend uit tussen een voorspelde piek van 8,5 en 10,5, dus een echte
                // grote maaltijd blijft onbeperkt. Nooit onder de kleinste commit.
                val commitPeakCapU = EarlyBoostCap.capU(peak.predictedPeak, ctx.input.targetBG, ctx.input.effectiveISF)
                val commitPeakCapWeight = EarlyBoostCap.capWeight(peak.predictedPeak)
                val committedDoseAfterPeakCap = EarlyBoostCap.cappedTarget(
                    committedDoseBeforePeakCap, commitPeakCapU, commitPeakCapWeight, config.minCommitDose
                )
                doseCutTrace.mark("COMMIT_PEAK_CAP", committedDoseAfterPeakCap)
                // 17/12/2026: at night a rise with a low consistency is probably a sensor error. Smooth cut.
                val nightSpikeFactor = NightSpikeGuard.factor(ctx.consistency, ctx.input.nightTransitionFraction)
                val committedDoseBeforeCoverBrake = committedDoseAfterPeakCap * nightSpikeFactor
                doseCutTrace.mark("COMMIT_NIGHT_NOISE", committedDoseBeforeCoverBrake)
                if (nightSpikeFactor < 0.99 && committedDoseAfterPeakCap > 0.0) {
                    status.append(
                        "COMMIT-NACHTRUIS: ×${"%.2f".format(nightSpikeFactor)} " +
                            "(consistentie ${"%.2f".format(ctx.consistency)}) " +
                            "${"%.2f".format(committedDoseAfterPeakCap)}→${"%.2f".format(committedDoseBeforeCoverBrake)}U\n"
                    )
                }
                if (committedDoseAfterPeakCap < committedDoseBeforePeakCap - 0.005) {
                    status.append(
                        "COMMIT-PIEKPLAFOND: ${"%.2f".format(committedDoseBeforePeakCap)}→" +
                            "${"%.2f".format(committedDoseAfterPeakCap)}U " +
                            "(voorspelde piek ${"%.1f".format(peak.predictedPeak)}, plafond ${"%.2f".format(commitPeakCapU)}U, " +
                            "gewicht ${"%.2f".format(commitPeakCapWeight)})\n"
                    )
                }
                if (aigfCommitBoost > 1.0 + 1e-9) {
                    status.append("AIGF-B COMMIT BOOST ×${"%.2f".format(aigfCommitBoost)} (aigf-b=${"%.1f".format(episodeAigfBPct)})\n")
                }
                // Commit-dekkingsrem: zie kdoc boven CoverIsf.commitBrake. Werkt op de uiteindelijke
                // commit, dus ook als die uit finalDose komt i.p.v. uit de commit-formule.
                val commitCoverBrake = run {
                    if (committedDoseBeforeCoverBrake <= 0.0 ||
                        ctx.input.currentIOB <= 0.0 ||
                        ctx.input.effectiveISF <= 0.0
                    ) return@run 1.0
                    val coverRatio = CoverIsf.commitCoverRatio(
                        ctx.input.currentIOB, ctx.input.effectiveISF,
                        CoverIsf.factor(ctx.input.bgNow, ctx.input.targetBG),
                        ctx.input.bgNow - ctx.input.targetBG
                    )
                    // The experiment "cover decay" uses the same IOB cover. This brake fades out as it fades in.
                    val brake = CoverDecay.fadeOtherBrake(CoverIsf.commitBrake(coverRatio), coverDecayWeightThisCycle)
                    if (brake < 0.99) {
                        status.append(
                            "COMMIT-DEKKINGSREM: ×${"%.2f".format(brake)} " +
                                "(IOB ${"%.2f".format(ctx.input.currentIOB)} dekt de BG ${"%.1f".format(coverRatio)}x) " +
                                "${"%.2f".format(committedDoseBeforeCoverBrake)}→${"%.2f".format(committedDoseBeforeCoverBrake * brake)}U\n"
                        )
                    }
                    brake
                }
                val committedDose = committedDoseBeforeCoverBrake * commitCoverBrake
                doseCutTrace.mark("COMMIT_COVER_BRAKE", committedDose)
                logRow.commitDoseFinal = committedDose
                // 10/09/2026 — zie kdoc bij lastKnownCommitDoseFinalU-declaratie:
                // alleen HIER bijwerken (dus alleen als deze tak echt draait), zodat
                // de taper-clamp verderop op een cyclus zonder commit de laatst
                // bekende, echte waarde erft i.p.v. een per-cyclus-default van 0,00.
                lastKnownCommitDoseFinalU = committedDose
                // ── Piek-anker alleen bij een "echte" commit (15/07/2026) ──
                // Zie kdoc bij PEAK_ANCHOR_THRESHOLD_FRAC hierboven — een kleine
                // correctie (bijv. 20% van maxSMB) mag het referentiepunt voor de
                // taper-clamp niet meer vastzetten. Zolang de drempel niet gehaald
                // is, blijft episodePeakCommitU op 0 (→ cappedFinalDose hierboven
                // blijft ongeplafonneerd tot een écht grote commit gebeurt).
                // Het anker gebruikt de dosis VOOR de dekkingsrem: de rem is geen oordeel over de
                // maaltijdgrootte, en later in de episode mogen de plafonds niet meezakken.
                if (committedDoseBeforeCoverBrake >= config.maxSMB * PEAK_ANCHOR_THRESHOLD_FRAC) {
                    episodePeakCommitU = maxOf(episodePeakCommitU, committedDoseBeforeCoverBrake)
                }


                val effectiveMinCommitDose = when {
                    // al bestaande
                    ctx.deltaToTarget >= 3.0 && ctx.iobRatio < 0.3 ->
                        config.minCommitDose * 0.7

                    // ✅ nieuw: duidelijke meal-trend, nog voldoende iob-ruimte
                    (mealSignal.state != MealState.NONE) &&
                        ctx.slope >= 0.8 &&
                        ctx.acceleration >= 0.15 &&
                        ctx.iobRatio < 0.35 ->
                        config.minCommitDose * 0.6   // 0.18U als minCommitDose=0.30

                    else ->
                        config.minCommitDose
                }

                if (committedDose >= effectiveMinCommitDose) {

                    commandedDose = committedDose
                    commandedDoseIsFromCommit = true
                    coverDecayCommitDoseThisCycle = committedDose

                    // Verlengt absorptionWindow alleen bij substantiele commits (>= 0.40U).
                    // Kleine correctie-commits (0.20-0.35U) mogen de suppress-window
                    // niet eindeloos verlengen: dat blokkeerde de borrel-stijging.
                    if (committedDose >= 0.40) {
                        lastCommitAt = now
                        postCommitRefU = committedDose
                        postCommitRefAt = now
                    }
                    lastCommitDose = committedDose
                    lastCommitReason = "${mealSignal.state} frac=${"%.2f".format(fraction)}"
                    if (committedDose >= 1.5) {
                        lastBigCommitAt = now
                        lastBigCommitDose = committedDose
                    }

                    didCommitThisCycle = true
                    commitIntendedThisCycle = committedDose
                    // Alleen tellen als early floor deze cyclus niet al telde
                    if (!earlyFiredThisCycle) {
                        episodeCommitCount++
                        episodeCommitWeightSum += CommitDecayRelease.commitWeight(committedDose, config.maxSMB)
                    }
                    // 14/08/2026: zie kdoc bij episodeAnyRealDeliveryDone
                    // hierboven — dit IS het punt waarop de bestaande code een
                    // commit al als "echt" beschouwt (committedDose heeft
                    // effectiveMinCommitDose gehaald), dus hier op true zetten
                    // sluit exact aan bij die al bestaande definitie.
                    episodeAnyRealDeliveryDone = true
                    episodeAnyRealDeliverySinceReentry = true

                    if (reentry) {
                        lastReentryCommitAt = now
                        status.append("RE-ENTRY COMMIT set\n")
                    }

                    status.append(
                        "COMMIT ${"%.2f".format(committedDose)}U " +
                            "(${mealSignal.state}, conf=${"%.2f".format(mealSignal.confidence)})\n"
                    )

                } else {
                    status.append("COMMIT skipped (below minCommitDose)\n")
                    doseCutTrace.forget("COMMIT_", commandedDose)
                }

            } else {
                status.append("OBSERVE (commit cooldown)\n")
            }
        }

        return MealCommitResult(
            commandedDose = commandedDose,
            commandedDoseIsFromCommit = commandedDoseIsFromCommit,
            commitIntendedThisCycle = commitIntendedThisCycle,
            didCommitThisCycle = didCommitThisCycle,
            lateDecayMul = lateDecayMul
        )
    }

    private class EarlyCorrectionsResult(
        val accessLevel: DoseAccessLevel,
        val boostBudgetAddedThisCycle: Double,
        val early: EarlyDoseDecision,
        val earlyFiredThisCycle: Boolean,
        val earlyResetThisCycle: Boolean,
        val finalDose: Double,
        val hypoNoInsulinProjection: Double,
        val overrideGateWeight: Double,
        val postPeak: PostPeakSummary,
        val recentCurveFitR2Min: Double,
        val recentFrontloadSnapshot: Double,
        val suppressForPeak: Boolean
    )

    /**
     * Stage 2 of getAdvice: the early-dose and correction layers (brakes, hypo check, early floor).
     * Moved without changes from getAdvice (v173 split). The golden test must stay at 0 differences.
     */
    private fun applyEarlyCorrections(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        trend: TrendDecision,
        zoneEnum: BgZone,
        now: DateTime,
        status: StringBuilder,
        logRow: FCLvNextCsvLogRow,
        bgHistory: List<Pair<DateTime, Double>>,
        decidedDose: Double,
        iobFactor: Double,
        iobPower: Double,
        stepDecelBrake: Double,
        stagnationBoost: Double,
        peakIobBoost: Double,
        peakCategory: PeakCategory,
        prePeakCommitWindow: Boolean
    ): EarlyCorrectionsResult {
        doseCutTrace.mark("START", decidedDose)
        // 8/12/2026, experiment BIG_RISE_RELAX: gives back a part of the cut of the two brakes on a big rise. See BigRiseRelax.
        val bigRiseBrake = bigRiseRelaxedBrake(ctx, iobFactor * stepDecelBrake, now.millis, status)
        logBigRiseRelax(now.millis, decidedDose, iobFactor * stepDecelBrake, bigRiseBrake, config.doseStrengthMul)
        var finalDose =
            (decidedDose * bigRiseBrake * config.doseStrengthMul)
                .coerceAtLeast(0.0)
        doseCutTrace.mark("IOB_STEP_BRAKE", finalDose)
        // 15/11/2026, log only: what the IOB brake would be with the relative IOB cover (see IobRelativeLog).
        logIobRelative(
            context, ctx.iobRatio, ctx.input.currentIOB, ctx.deltaToTarget, ctx.slope, ctx.recentSlope,
            peakIobBoost, config, iobPower, stepDecelBrake, iobRelaxWeightThisCycle, iobFactorOriginalThisCycle,
            stepBrakeOriginalThisCycle
        )

        if (mealSignal.state == MealState.NONE && ctx.acceleration > 0.2 && ctx.iobRatio >= 0.75) {
            status.append("RISING IOB CAP → finalDose limited\n")
            finalDose = minOf(finalDose, 0.6 * config.maxSMB)
            doseCutTrace.mark("RISING_IOB_CAP", finalDose)
        }


        // 6/12/2026 (de gebruiker): wie een positieve override start, eet. Dan vallen de lage-BG blokkades glijdend weg
        // zodra de BG weer omhoog komt, zie OverrideGateRelax. Zonder positieve override is het gewicht 0.
        val gateOverrideStatus = FclTempOverrideSettings.status(context, now.millis)
        val overrideGateWeight = OverrideGateRelax.weight(
            positiveOverride = gateOverrideStatus.active &&
                (gateOverrideStatus.targetPct > 100 || FclTempOverrideSettings.isActiveExtraPositive(context)),
            bgNow = ctx.input.bgNow,
            recentDelta5m = ctx.recentDelta5m
        )

        var accessLevel = computeDoseAccessLevel(ctx, zoneEnum)
        val mealAccessOverride =
            mealSignal.state != MealState.NONE || prePeakCommitWindow
        if (mealAccessOverride && accessLevel == DoseAccessLevel.BLOCKED && zoneEnum != BgZone.LOW) {
            status.append("ACCESS OVERRIDE: meal-like in-range → MICRO_ONLY\n")
            accessLevel = DoseAccessLevel.MICRO_ONLY
        }

        // v140 (09/10/2026): geen micro-dosis onder target kort na een lage waarde.
        // 9/10 08:33 en 08:58: korte sensor-schommeling (4,5 -> 4,9 -> 5,3 -> 4,9) leek
        // op het begin van een stijging en gaf 2x 0,15 U terwijl BG net laag was.
        if (accessLevel == DoseAccessLevel.MICRO_ONLY &&
            mealSignal.state != MealState.CONFIRMED &&
            ctx.deltaToTarget < 0.0 &&
            ctx.input.bgHistory.sortedBy { it.first.millis }.takeLast(MICRO_RECENT_LOW_READINGS)
                .any { it.second <= MICRO_RECENT_LOW_MMOL }
        ) {
            status.append("MICRO GEBLOKKEERD: onder target en BG was de laatste 30 min <= ${MICRO_RECENT_LOW_MMOL}\n")
            accessLevel = DoseAccessLevel.BLOCKED
        }

        // 6/12/2026: positieve override. De dosis-cap groeit glijdend mee met het gewicht (zie hieronder). Het niveau zelf
        // is een categorie: de commit-route eist NORMAL. Vanaf NORMAL_ACCESS_FROM telt het als NORMAL.
        if (overrideGateWeight >= OverrideGateRelax.NORMAL_ACCESS_FROM && accessLevel != DoseAccessLevel.NORMAL) {
            status.append("ACCESS OVERRIDE: positieve override, BG komt omhoog ($accessLevel → NORMAL, gewicht ${"%.2f".format(overrideGateWeight)})\n")
            accessLevel = DoseAccessLevel.NORMAL
        }

        status.append("DoseAccess=$accessLevel\n")


// Universele caps als fractie van maxSMB
        val microCap = OverrideGateRelax.accessCap(
            maxOf(0.05, config.microCapFracOfMaxSmb * config.maxSMB), config.maxSMB, overrideGateWeight
        )
        val smallCap = OverrideGateRelax.accessCap(
            maxOf(0.10, config.smallCapFracOfMaxSmb * config.maxSMB), config.maxSMB, overrideGateWeight
        )
        val blockedCap = OverrideGateRelax.accessCap(0.0, config.maxSMB, overrideGateWeight)

        val accessCap = when (accessLevel) {
            DoseAccessLevel.BLOCKED -> blockedCap
            DoseAccessLevel.MICRO_ONLY -> microCap
            DoseAccessLevel.SMALL -> smallCap
            DoseAccessLevel.NORMAL -> Double.POSITIVE_INFINITY


        }

        when (accessLevel) {

            DoseAccessLevel.BLOCKED -> {
                if (blockedCap <= 0.0) {
                    status.append("ACCESS BLOCKED → finalDose=0\n")
                    finalDose = 0.0
                    logRow.guardZoneLimited = true
                } else if (finalDose > blockedCap) {
                    status.append("ACCESS BLOCKED, positieve override: cap ${"%.2f".format(blockedCap)}\n")
                    finalDose = blockedCap
                    logRow.guardZoneLimited = true
                }
            }

            DoseAccessLevel.MICRO_ONLY -> {
                if (finalDose > microCap) {
                    status.append("ACCESS MICRO cap ${"%.2f".format(microCap)}\n")
                    finalDose = microCap
                    logRow.guardZoneLimited = true
                }
            }

            DoseAccessLevel.SMALL -> {
                if (finalDose > smallCap) {
                    status.append("ACCESS SMALL cap ${"%.2f".format(smallCap)}\n")
                    finalDose = smallCap
                    logRow.guardZoneLimited = true
                }
            }

            DoseAccessLevel.NORMAL -> {
                // geen beperking
            }
        }
        doseCutTrace.mark("ACCESS_LEVEL", finalDose)


// ─────────────────────────────────────────────
// 📈 SUSTAINED RISE TRACKING
// Bijhouden hoe lang slope al boven de drempel is.
// Wordt doorgegeven aan computeEarlyDoseDecision als sustainScore-input.
// ─────────────────────────────────────────────

        val sustainSlopeMin = config.sustainedRiseSlopeMin  // drempel (bijv. 0.35)
        val minutesSinceSustainUpdate = minutesSince(sustainedLastUpdateAt, now)
            .coerceIn(0, 15).toDouble()  // max 15 min per stap (beschermt tegen lange pauzes)

        if (ctx.slope >= sustainSlopeMin && ctx.slope > 0.0) {
            // Slope boven drempel: tel op hoeveel tijd is verstreken
            sustainedHighSlopeMinutes += minutesSinceSustainUpdate
            // 15/08/2026 — zie kdoc bij VROEGE_STIJGING_ACCEL_DECLINE_FRACTION.
            // Dezelfde levenscyclus als sustainedHighSlopeMinutes hierboven.
            recentAccelPeakInRise = maxOf(recentAccelPeakInRise, ctx.acceleration)
            recentSlopePeakInRise = maxOf(recentSlopePeakInRise, ctx.recentSlope)
        } else {
            // Slope gedaald onder drempel: reset teller
            sustainedHighSlopeMinutes = 0.0
            recentAccelPeakInRise = 0.0
            recentSlopePeakInRise = 0.0
        }
        sustainedLastUpdateAt = now

        // Veiligheidsreset: als IOB al hoog is, is de stijging vermoedelijk
        // al gecompenseerd → sustained trigger niet meer zinvol
        if (ctx.iobRatio >= 0.40) {
            sustainedHighSlopeMinutes = 0.0
            recentAccelPeakInRise = 0.0
            recentSlopePeakInRise = 0.0
        }

// ─────────────────────────────────────────────
// 🍽️➡️🍽️ NIEUWE-MAALTIJD TROG-DETECTIE (RONDE 33, 03/08/2026)
// Zie de uitgebreide kdoc bij declineStreakMinutes hierboven voor de
// volledige aanleiding en kalibratie. Houdt bij hoelang BG al aaneengesloten
// daalt sinds de laatste "nieuwe maaltijd"-reset — dit is de trog-helft van
// de twee-fasen-check (trog ÉN daarna een aantoonbaar steile nieuwe
// stijging) die verderop, vlak vóór "val commitNr = episodeCommitCount + 1",
// een volle reset mag afdwingen ook als de officiële episode-grens niet is
// gehaald.
        val minutesSinceDeclineUpdate = minutesSince(declineStreakLastUpdateAt, now)
            .coerceIn(0, 15).toDouble()
        val decliningNow =
            ctx.recentSlope <= NIEUWE_MAALTIJD_DECLINE_SLOPE_MAX ||
                ctx.recentDelta5m <= NIEUWE_MAALTIJD_DECLINE_DELTA5M_MAX
        if (decliningNow) {
            declineStreakPeakBg = maxOf(declineStreakPeakBg ?: ctx.input.bgNow, ctx.input.bgNow)
            declineStreakMinutes += minutesSinceDeclineUpdate
            if (declineStreakMinutes >= NIEUWE_MAALTIJD_DECLINE_MIN_MINUTES &&
                (declineStreakPeakBg ?: 0.0) - ctx.input.bgNow >= NIEUWE_MAALTIJD_DECLINE_MIN_DROP
            ) {
                if (!nieuweMaaltijdTrogBevestigd) {
                    status.append(
                        "NIEUWE-MAALTIJD TROG BEVESTIGD: ${declineStreakMinutes.toInt()}m dalend, " +
                            "${"%.2f".format((declineStreakPeakBg ?: 0.0) - ctx.input.bgNow)} mmol vanaf lokaal hoogtepunt\n"
                    )
                }
                nieuweMaaltijdTrogBevestigd = true
            }
        } else if (ctx.recentSlope > 0.3) {
            // Duidelijk weer stijgend: streak-tellers resetten (ruis-tolerantie —
            // een enkel vlak/licht-stijgend punt breekt de streak NIET, dat zou
            // een normale, wat grillige daling te snel laten resetten).
            declineStreakMinutes = 0.0
            declineStreakPeakBg = null
        }
        updateFlatTrough(ctx, minutesSinceDeclineUpdate)
        declineStreakLastUpdateAt = now

// ─────────────────────────────────────────────
// 📉 ACCELERATIE-TREND (decelereert de stijging, of houdt ze aan?)
// Zie kdoc bij accelAtUncertainEntry/updateAccelDeclineSinceUncertain hierboven.
// ─────────────────────────────────────────────

        val accelDeclineSinceUncertain = updateAccelDeclineSinceUncertain(mealSignal.state, ctx.acceleration)
        logRow.accelDeclineSinceUncertain = accelDeclineSinceUncertain

        logRow.sustainedHighSlopeMinutes = sustainedHighSlopeMinutes

// ─────────────────────────────────────────────
// 🚀 EARLY DOSE CONTROLLER (move earlier in pipeline)
// ─────────────────────────────────────────────

        // Bereken alvast de no-insulin projectie voor de hypo-debt compensatie.
        // De volledige hypoProtection check volgt later — dit is alleen de
        // projectie zónder insuline, puur voor de veiligheidscheck in earlyBoost.
        val hypoNoInsulinProjection = hypoProtection(
            ctx = ctx,
            plannedDoseU = 0.0,   // geen geplande dosis → pure trend-projectie
            effectiveISF = input.effectiveISF,
            config = config,
            mealSignal = mealSignal,
            overrideRelax = overrideGateWeight
        ).projectedMinNoInsulin
        // Elke cyclus loggen (los van de EXPLOSIVE_RISE-boost hieronder, die
        // dit hergebruikt als veiligheidspoort) — puur diagnostisch, zie
        // kdoc bij explosiveRiseFracThisCycle hierboven.
        projectedMinNoInsulinThisCycle = hypoNoInsulinProjection

        val early = computeEarlyDoseDecision(
            ctx = ctx,
            mealSignal = mealSignal,
            peak = peak,
            trend = trend,
            bgZone = zoneEnum,
            now = now,
            config = config,
            sustainedHighSlopeMinutes = sustainedHighSlopeMinutes,
            accelDeclineSinceUncertain = accelDeclineSinceUncertain,
            hypoProjectedMinNoInsulin = hypoNoInsulinProjection,
            episodeHypoDebtU = episodeHypoDebtU,
            sustainT1Strength = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.T1_BOOST)
        )
        // EarlyBoostCap (2/11/2026): store the cycles in which the cap or the cover fade acted, for the CSV.
        if (early.boostActive && (early.targetU < early.uncappedTargetU - 0.005 || early.coverWeight > 0.05)) {
            EarlyBoostCap.addEvent(context, EarlyBoostCap.Event(now.millis, early.uncappedTargetU, early.capU, early.coverWeight))
        }
        // 15/11/2026, log only: the share of the T1 bonus in the early dose (see EarlyExperimentLog).
        if (early.t1BonusU > 0.005) {
            EarlyExperimentLog.addEvent(context, EarlyExperimentLog.Event(now.millis, early.t1BonusU, 0))
        }
        // Schrijf resterende schuld terug — de functie mag klasselid niet muteren
        episodeHypoDebtU = early.remainingDebtU
        status.append(early.reason + "\n")

        // Forceer early stage bij zeer snelle stijging
        if (ctx.recentSlope >= 8.0 && earlyDose.stage == 0) {
            earlyDose.stage = 1  // Forceer naar stage1
            status.append("EARLY FORCED to stage1 (recentSlope=${"%.1f".format(ctx.recentSlope)})\n")
        }

// candidate stage (zodat micro-hold early niet per ongeluk blokkeert)
        val earlyStageCandidate = maxOf(earlyDose.stage, early.stageToFire)

// ── Micro-correction hold: niet drip-feeden als BG al daalt/vlak is ──
        if (shouldBlockMicroCorrections(
                ctx,
                mealSignal,
                peakCategory,
                earlyStageCandidate,
                peak,
                config
            )
        ) {
            status.append(
                "HoldCorrections: slope=${"%.2f".format(ctx.slope)} accel=${"%.2f".format(ctx.acceleration)} " +
                    "delta=${"%.2f".format(ctx.deltaToTarget)} → finalDose=0\n"
            )
            finalDose = 0.0
            doseCutTrace.mark("HOLD_CORRECTIONS", finalDose)
        }


        val episodeMinutesForPostPeak =
            mealEpisodeStartTime?.let {
                org.joda.time.Minutes.minutesBetween(it, now).minutes
            } ?: 999

        // ── SensorBlip: BG-history bijhouden en streak tellen ────────────
        // Ringebuffer: bewaar laatste 3 ruwe BG-waarden
        if (recentBgHistory.size >= 3) recentBgHistory.removeFirst()
        recentBgHistory.addLast(ctx.input.bgNow)

        // Zie kdoc bij recentCurveFitR2History (declaratie hierboven).
        // recentCurveFitR2HistorySkipNext (08/09/2026, de gebruiker): de
        // allereerste meting ná een clear() telt bewust niet mee — die is per
        // definitie nog gebaseerd op te weinig punten om iets over sensor-ruis
        // te zeggen, en zou anders de vroege-stijging-reset onnodig 1-2 cycli
        // vertragen. Zie kdoc bij de declaratie hierboven.
        if (recentCurveFitR2HistorySkipNext) {
            recentCurveFitR2HistorySkipNext = false
        } else {
            if (recentCurveFitR2History.size >= 5) recentCurveFitR2History.removeFirst()
            recentCurveFitR2History.addLast(ctx.curveFitR2)
        }
        val recentCurveFitR2Min = recentCurveFitR2History.minOrNull() ?: ctx.curveFitR2

        // bgRising3Cycles: alle 3 recentste delta's positief (elke meting hoger dan vorige)
        // Fallback: als de deque nog niet vol is (bijv. na sensor-gap of episode-reset),
        // gebruik dan recentSlope als proxy — een zeer snelle stijging is nooit een blip.
        val bgRising3Cycles = when {
            recentBgHistory.size >= 3 ->
                recentBgHistory[1] > recentBgHistory[0] &&
                    recentBgHistory[2] > recentBgHistory[1]
            recentBgHistory.size == 2 ->
                // Deque net opgebouwd na gap: twee stijgende metingen én snelle stijging
                recentBgHistory[1] > recentBgHistory[0] && ctx.recentSlope >= 3.0
            else ->
                // Slechts één meting: vertrouw op recentSlope (>= 5 = zeker geen blip)
                ctx.recentSlope >= 5.0
        }

        // Extra blip-guard: bij een zeer snelle stijging (> 0.8 mmol in 5 min) is het
        // biologisch onmogelijk dat dit een sensorblip is — schepijs/snelle koolhydraten
        // geven wel degelijk deze stijgsnelheid. Blip-detectie uitschakelen.
        val explosiveRise = ctx.recentDelta5m >= 0.80

        // blipBaseCondition voorberekening (zelfde logica als in evaluatePostPeak)
        val blipBaseNow = ctx.slope <= -0.30 &&
            ((ctx.recentSlope >= 1.50) || (ctx.recentDelta5m >= 0.20))
        if (blipBaseNow && !bgRising3Cycles && !explosiveRise) sensorBlipStreakCount++
        else sensorBlipStreakCount = 0
        saveSensorBlipStreakCount(context, sensorBlipStreakCount)

        // v142: "hoog zonder te dalen" -- zie kdoc bij highPlateauSince.
        run {
            val bgNowPlateau = ctx.input.bgNow
            val refReading = ctx.input.bgHistory.sortedBy { it.first.millis }.lastOrNull {
                now.millis - it.first.millis >= HIGH_PLATEAU_LOOKBACK_MIN * 60_000L - 150_000L
            }
            val notFalling = refReading == null || bgNowPlateau >= refReading.second - HIGH_PLATEAU_FALL_TOLERANCE_MMOL
            if (ctx.deltaToTarget >= HIGH_PLATEAU_MIN_DELTA_MMOL && notFalling) {
                if (highPlateauSince == null) highPlateauSince = now
            } else {
                highPlateauSince = null
            }
            val plateauMin = highPlateauSince?.let { minutesSince(it, now) } ?: 0
            val timeFrac = smooth01((plateauMin - HIGH_PLATEAU_TIME_START_MIN) / HIGH_PLATEAU_TIME_RAMP_MIN)
            val heightFrac = smooth01((ctx.deltaToTarget - HIGH_PLATEAU_MIN_DELTA_MMOL) / HIGH_PLATEAU_HEIGHT_RAMP_MMOL)
            highPlateauFracThisCycle = timeFrac * heightFrac

            // v150: langzame stijging bij lage IOB, zie kdoc bij slowRiseWeightThisCycle.
            val slowRiseRef = ctx.input.bgHistory.sortedBy { it.first.millis }.lastOrNull {
                now.millis - it.first.millis >= SLOW_RISE_WINDOW_MIN * 60_000L - 150_000L
            }
            slowRiseWeightThisCycle = if (slowRiseRef == null) 0.0 else {
                val riseOverWindow = bgNowPlateau - slowRiseRef.second
                val riseFrac = smooth01((riseOverWindow - SLOW_RISE_START_MMOL) / SLOW_RISE_RAMP_MMOL)
                val heightFracSlow = smooth01((ctx.deltaToTarget - SLOW_RISE_HEIGHT_START) / SLOW_RISE_HEIGHT_RAMP)
                val lowIobFrac = 1.0 - smooth01((ctx.iobRatio - SLOW_RISE_IOB_START) / SLOW_RISE_IOB_RAMP)
                // Niet meer stijgend (laatste 5 min): gewicht loopt geleidelijk naar 0.
                val stillRisingFrac = smooth01((ctx.recentDelta5m + 0.05) / 0.10)
                riseFrac * heightFracSlow * lowIobFrac * stillRisingFrac
            }
            if (slowRiseWeightThisCycle > 0.05) {
                status.append("LANGZAME STIJGING: gewicht=${"%.2f".format(slowRiseWeightThisCycle)}\n")
            }
            if (highPlateauFracThisCycle > 0.05) {
                status.append(
                    "HOOG PLATEAU: ${plateauMin} min boven target+${"%.0f".format(HIGH_PLATEAU_MIN_DELTA_MMOL)} zonder dalen, " +
                        "gewicht=${"%.2f".format(highPlateauFracThisCycle)}\n"
                )
            }

            // Plateau-houden: hoogste IOB van de laatste HOLD_PEAK_WINDOW_MIN minuten bijhouden en
            // het gewicht berekenen. Zie kdoc bij plateauHoldBoostThisCycle.
            val holdIobNow = ctx.input.currentIOB
            if (plateauHoldPeakAt == null ||
                minutesSince(plateauHoldPeakAt, now) > HOLD_PEAK_WINDOW_MIN ||
                holdIobNow >= plateauHoldPeakIob
            ) {
                plateauHoldPeakIob = holdIobNow
                plateauHoldPeakAt = now
            }
            val holdNeedMmol = ctx.deltaToTarget
            val holdCover = if (holdNeedMmol > 0.3 && ctx.input.effectiveISF > 0.0)
                holdIobNow * ctx.input.effectiveISF * CoverIsf.factor(ctx.input.bgNow, ctx.input.targetBG) / holdNeedMmol
            else Double.MAX_VALUE
            val holdNeedFactor = smooth01((holdNeedMmol - HOLD_NEED_START_MMOL) / HOLD_NEED_RAMP_MMOL)
            val holdCoverFactor = 1.0 - smooth01((holdCover - HOLD_COVER_START) / HOLD_COVER_RAMP)
            val holdRiseFactor = smooth01((ctx.recentDelta5m - HOLD_RISE_START_DELTA5M) / HOLD_RISE_RAMP_DELTA5M)
            plateauHoldBoostThisCycle = if (ctx.recentDelta5m <= -0.05) 0.0
            else highPlateauFracThisCycle * holdNeedFactor * holdCoverFactor * (0.5 + 0.5 * holdRiseFactor)
            if (plateauHoldBoostThisCycle > 0.05) {
                status.append(
                    "PLATEAU-HOUDEN: gewicht=${"%.2f".format(plateauHoldBoostThisCycle)} " +
                        "(plateau=${"%.2f".format(highPlateauFracThisCycle)} need=${"%.1f".format(holdNeedFactor)} " +
                        "dekking=${"%.1f".format(holdCover)}x piek-IOB=${"%.2f".format(plateauHoldPeakIob)})\n"
                )
            }
        }

        tempOverrideRelaxesPeakBrake = FclTempOverrideSettings.status(context, now.millis).let { st ->
            st.active && (st.targetPct > 100 || FclTempOverrideSettings.isActiveExtraPositive(context))
        }
        val postPeak = evaluatePostPeak(
            ctx, mealSignal, peak, now, config,
            episodeMinutesForPostPeak,
            sensorBlipStreak = sensorBlipStreakCount,
            bgRising3Cycles  = bgRising3Cycles || explosiveRise,
            prevRecentSlope  = prevRecentSlopeForBrake,
            prevBrakeActive  = peakBrakeWasActiveLastCycle,
            prevRawDecel     = prevRawDecelForBrake,
            prevRecentDelta5m = prevRecentDelta5mForBrake,
            iobRatioForBrake  = peakBrakeIobRatio(ctx)
        )
        status.append(postPeak.reason + "\n")
        // bijwerken voor de volgende cyclus (computePeakBrake deceleratie-signaal +
        // hysterese-status, 17/07/2026 + persistentie-status, 01/08/2026 +
        // delta5mDecelerating, 17/09/2026)
        prevRecentSlopeForBrake = ctx.recentSlope
        peakBrakeWasActiveLastCycle = postPeak.peakBrake.reason != "NONE"
        prevRawDecelForBrake = postPeak.peakBrake.rawDecelSignal
        prevRecentDelta5mForBrake = ctx.recentDelta5m

        // ✅ NIEUW: early reset zodra afremmen/omkeer start
        val earlyResetThisCycle = maybeResetEarlyOnDecel(ctx, peak, now, status)

        val suppressForPeak = postPeak.suppress

        // Sensor-blip guard (3-laags discriminator)
        if (postPeak.sensorBlip) {
            status.append(
                "SENSOR-BLIP GUARD: slope=${"%.2f".format(ctx.slope)} " +
                    "recentSlope=${"%.2f".format(ctx.recentSlope)} " +
                    "streak=$sensorBlipStreakCount/2 → finalDose=0\n"
            )
            finalDose = 0.0
            doseCutTrace.mark("SENSOR_BLIP", finalDose)
        } else if (blipBaseNow) {
            // Blip-conditie aanwezig maar opgeheven door discriminator
            status.append(
                "SENSOR-BLIP LIFTED: streak=$sensorBlipStreakCount " +
                    "bgRising3=$bgRising3Cycles → dosering toegestaan\n"
            )
        }


// ─────────────────────────────────────────────
// 🍽️ MICRO RAMP (earlier IOB, no commit)
// ─────────────────────────────────────────────
        val microRamp = computeMicroRamp(ctx, config, peak)
        status.append(microRamp.reason + "\n")

        if (
            microRamp.active &&
            !suppressForPeak &&
            !postPeak.lockout &&
            // 19/09/2026, de gebruiker: peakBrake.hardBrake is (opnieuw) een
            // daadwerkelijke oorzaak van postPeak.lockout (zie evaluatePostPeak()),
            // dus !postPeak.lockout dekt dit inmiddels al af. Expliciet hier
            // herhaald als extra, redundante vrijwaring: deze DOSIS-VERHOGENDE
            // micro-ramp mag NOOIT aanslaan in de hardBrake-regio, ook niet als
            // een toekomstige wijziging aan lockout dat verband ooit weer losmaakt.
            !postPeak.peakBrake.hardBrake
        ) {
            // Respecteer ACCESS-cap (MICRO_ONLY/SMALL/NORMAL)
            val microCapped = minOf(microRamp.microU, accessCap)

            if (microCapped > 0.0 && finalDose < microCapped) {
                status.append(
                    "MICRO APPLY (${microRamp.tier}): ${"%.2f".format(finalDose)}→${"%.2f".format(microCapped)}U\n"
                )
                finalDose = microCapped
            }
        }
        doseCutTrace.mark("MICRO_RAMP", finalDose)


        // ─────────────────────────────────────────────
        // 🟡 PRE-MEAL RISE MICRO-FLOOR (laatste vangnet)
        // ─────────────────────────────────────────────
        val preMealFloor = preMealRiseFloorU(
            ctx = ctx,
            mealSignal = mealSignal,
            bgZone = zoneEnum,
            suppressForPeak = suppressForPeak,
            stagnationActive = (stagnationBoost > 0.0),
            accessLevel = accessLevel,
            maxBolus = config.maxSMB,
            config = config
        )

        if (preMealFloor > 0.0 && finalDose < preMealFloor) {
            status.append(
                "PRE-MEAL FLOOR: ${"%.2f".format(finalDose)}→${"%.2f".format(preMealFloor)}U\n"
            )
            finalDose = preMealFloor
        }
        doseCutTrace.mark("PRE_MEAL_FLOOR", finalDose)

// ── Trajectory damping: continu remmen o.b.v. BG / IOB / slope / accel ──
        // 07/11/2026 (de gebruiker, 20:27: BG 16,3, slope 5, dosis 0): de oude harde absorption-regel
        // is gradueel gemaakt. Gewicht 0..1, dosis x (1 - gewicht). Een steile stijging ver boven
        // target laat de blokkade geleidelijk los.
        val absorptionBlockW = AbsorptionBlockWeight.calculate(
            inAbsorptionWindow = isInAbsorptionWindow(now, config),
            acceleration = ctx.acceleration,
            iobRatio = ctx.iobRatio,
            consistency = ctx.consistency,
            slope = ctx.slope,
            deltaToTarget = ctx.deltaToTarget
        )
        if (shouldHardBlockTrajectory(
                ctx,
                mealSignal,
                earlyStageCandidate,
                peak,
                now,
                config
            )
        ) {
            status.append("Trajectory HARD BLOCK → finalDose=0\n")
            finalDose = 0.0
            doseCutTrace.mark("TRAJECTORY_HARD_BLOCK", finalDose)
            logRow.trajectoryHardBlock = true
        } else {
            val fastLaneDip = (ctx.recentDelta5m <= -0.06 || ctx.recentSlope <= -0.20)
            val trajFactor =
                if (earlyStageCandidate > 0 && !fastLaneDip && !suppressForPeak && !postPeak.sensorBlip) {
                    status.append("Trajectory BYPASS (earlyStage=$earlyStageCandidate)\n")
                    1.0
                } else {
                    trajectoryDampingFactor(ctx, mealSignal, zoneEnum, config, peak, suppressForPeak)
                }


            val before = finalDose
            finalDose *= trajFactor * (1.0 - absorptionBlockW)
            logRow.trajectoryFactor = trajFactor * (1.0 - absorptionBlockW)
            logRow.trajectoryHardBlock = absorptionBlockW >= 0.999
            if (absorptionBlockW > 0.001) {
                status.append("ABSORPTIE-BLOK gewicht=${"%.2f".format(absorptionBlockW)}\n")
            }
            status.append(
                "TrajectoryFactor=${"%.2f".format(trajFactor)} " +
                    "${"%.2f".format(before)}→${"%.2f".format(finalDose)}U\n"
            )
        }
        doseCutTrace.mark("TRAJECTORY_DAMPING", finalDose)


        if (early.active && early.targetU > accessCap) {
            status.append("EARLY capped by ACCESS (${accessLevel})\n")
        }
        // ===============================================================================


        var earlyFiredThisCycle = false  // wordt true als early floor deze cyclus vuurt
        var boostBudgetAddedThisCycle = 0.0  // v141: wat deze cyclus aan episodeBoostBudgetU is toegevoegd
// Apply early floor AFTER dampers (maar vóór cap/commit)
// ✅ NIET toepassen als we al aan het afremmen zijn (accel < 0)
        // Snapshot vóór deze cyclus' eigen frontload-update: de geboost
        // maxSMB-cap hieronder moet reageren op wat er AL was gegeven door
        // eerdere fires (elk mechanisme, laatste RECENT_FRONTLOAD_WINDOW_MIN
        // minuten), niet op de fire die nu net wordt berekend (kip-ei).
        // 28/07/2026 (herzien): was episodeBoostBudgetU (alleen
        // EarlyBoost-fires) — nu recentFrontloadBudget() (elk mechanisme,
        // kort-lopend), zie kdoc bij recentFrontloadDoseU hierboven.
        val recentFrontloadSnapshot = recentFrontloadBudget(now)
        if (
            early.active &&
            early.targetU > 0.0 &&
            ctx.acceleration >= 0.0 &&
            !suppressForPeak &&
            !postPeak.sensorBlip &&
            !earlyResetThisCycle
        ) {

            val accessCappedEarly = minOf(early.targetU, accessCap)
            var cappedEarly = accessCappedEarly

            // Late re-entry: vloer afbouwen als de stijging al afvlakt (zie LATE_REENTRY_*).
            val lateReentryMinutes = mealEpisodeStartTime?.let {
                org.joda.time.Minutes.minutesBetween(it, now).minutes
            } ?: 0
            if ((reentryActiveThisCycle || isReentrySignal(ctx, now, config)) &&
                lateReentryMinutes >= LATE_REENTRY_MIN_MEAL_MIN
            ) {
                val lateWeight = smoothRamp(
                    ctx.recentDelta5m, LATE_REENTRY_DELTA5M_FROM, LATE_REENTRY_DELTA5M_TO
                )
                if (lateWeight < 0.99) {
                    val beforeLate = cappedEarly
                    cappedEarly *= lateWeight
                    status.append(
                        "LATE RE-ENTRY: vloer ${"%.2f".format(beforeLate)}→${"%.2f".format(cappedEarly)}U " +
                            "(Δ5m=${"%.2f".format(ctx.recentDelta5m)} gewicht=${"%.0f".format(lateWeight * 100)}%)\n"
                    )
                }
            }

            if (accessCappedEarly < early.targetU) {
                status.append(
                    "EARLY capped by ACCESS ($accessLevel): " +
                        "${"%.2f".format(early.targetU)}→${"%.2f".format(accessCappedEarly)}U\n"
                )
            }

            val before = finalDose
            finalDose = maxOf(finalDose, cappedEarly)
            doseCutTrace.mark("EARLY_FLOOR", finalDose)

            earlyDose.stage = maxOf(earlyDose.stage, early.stageToFire)
            earlyDose.lastFireAt = now
            earlyDose.lastConfidence = early.confidence
            // Tel boosted commits mee zodat earlyBoostMaxCommits gerespecteerd wordt
            if (config.earlyBoostFactor > 1.0 + 1e-9 &&
                early.confidence >= config.earlyBoostMinConfidence) {
                earlyDose.boostCommitCount++
            }
            // Budget bijhouden voor de late-commit-decay (07/07/2026, de gebruiker — herzien).
            //
            // WAS: alleen het EarlyBoost-toeschrijfbare deel (boostExtraU) telde mee.
            // Zodra EarlyBoost zelf stopte met bijdragen (bijv. earlyBoostMaxCommits
            // bereikt), stopte deze teller met groeien — óók als er via de
            // basis-energieformule of highBgContinuation gewoon insuline bleef
            // toegediend. Gevolg, teruggevonden in de praktijkdata: bij episodes met
            // 5-6 commits na elkaar bleef effectiveDecay/lateDecayMul steken op
            // ongeveer hetzelfde niveau — vrijwel geen afname tussen de eerste en
            // de laatste commit, ook al bleef er in totaal veel insuline bijkomen.
            //
            // NU: telt de VOLLEDIGE, daadwerkelijk toegediende dosis deze cyclus
            // (finalDose), ongeacht welk mechanisme 'm veroorzaakte — zodat de
            // afbouw altijd een compleet beeld heeft van "hoeveel is er al gegeven".
            if (finalDose > 0.01) {
                episodeBoostBudgetU += finalDose
                boostBudgetAddedThisCycle = finalDose
                status.append(
                    "BOOST BUDGET +${"%.2f".format(finalDose)}U " +
                        "→ totaal=${"%.2f".format(episodeBoostBudgetU)}U\n"
                )
            }

            // Early floor telt als 'commit 1' voor de decay-teller:
            // latere commit-path bolussen zijn dan commitNr ≥ 2 → decay actief
            if (finalDose > before) {
                episodeCommitCount++
                episodeCommitWeightSum += CommitDecayRelease.commitWeight(finalDose, config.maxSMB)
                earlyFiredThisCycle = true
                // Onthoud tijdstip en grootte voor post-boost TBR-continuatie
                lastEarlyBoostAt = now
                lastEarlyBoostDoseU = finalDose
            }

            status.append(
                "EARLY FLOOR: ${"%.2f".format(before)}→${"%.2f".format(finalDose)}U\n"
            )
        } else if (early.active && early.targetU > 0.0 && earlyResetThisCycle) {
            status.append("EARLY FLOOR skipped (early reset this cycle)\n")
        } else if (early.active && early.targetU > 0.0 && (suppressForPeak || postPeak.sensorBlip)) {
            status.append("EARLY FLOOR skipped (postPeak suppress/sensorBlip)\n")
        }


        return EarlyCorrectionsResult(
            accessLevel = accessLevel,
            boostBudgetAddedThisCycle = boostBudgetAddedThisCycle,
            early = early,
            earlyFiredThisCycle = earlyFiredThisCycle,
            earlyResetThisCycle = earlyResetThisCycle,
            finalDose = finalDose,
            hypoNoInsulinProjection = hypoNoInsulinProjection,
            overrideGateWeight = overrideGateWeight,
            postPeak = postPeak,
            recentCurveFitR2Min = recentCurveFitR2Min,
            recentFrontloadSnapshot = recentFrontloadSnapshot,
            suppressForPeak = suppressForPeak
        )
    }


    /**
     * Experiment FIRST_COMMIT_EXTRA (13/12/2026): the first commit of a meal episode gets an extra dose (a share of the max SMB,
     * never more than the lower of the learned and the profile max SMB, and never over the IOB limit). Half of the extra dose is
     * taken off the doses of the next 3 cycles, after one cycle of nothing. Off at strength 0. See [FirstCommitExtra].
     */
    private fun applyFirstCommitExtra(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        now: DateTime,
        status: StringBuilder,
        commandedDose: Double
    ): Double {
        val strength = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.FIRST_COMMIT_EXTRA)
        val state = FirstCommitExtra.loadState(context)
        if (strength <= 0.0 && (state == null || state.partsLeft <= 0)) return commandedDose
        val result = FirstCommitExtra.step(
            state = state,
            episodeId = activeMealEpisodeId,
            nowMs = now.millis,
            strength = strength,
            maxSmbU = {
                val profileMax = if (ctx.input.isNight) preferences.get(DoubleKey.max_bolus_night) else preferences.get(DoubleKey.max_bolus_day)
                minOf(config.maxSMB, profileMax)
            },
            iobRoomU = { dose -> (ctx.input.maxIOB - ctx.input.currentIOB - dose).coerceAtLeast(0.0) },
            doseU = commandedDose,
            iobU = ctx.input.currentIOB,
            riseMmol = mealEpisodeStartBg?.let { ctx.input.bgNow - it } ?: 0.0,
            deltaTargetMmol = ctx.deltaToTarget,
            paybackShare = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.FIRST_COMMIT_PAYBACK)
        )
        if (result.state != state) FirstCommitExtra.saveState(context, result.state)
        if (result.extraU > FirstCommitExtra.MIN_STORE_U || result.paybackU > FirstCommitExtra.MIN_STORE_U) {
            FirstCommitExtra.addEvent(context, FirstCommitExtra.Event(now.millis, result.extraU, result.paybackU))
            status.append(
                "FIRST COMMIT EXTRA: ${"%.2f".format(commandedDose)}→${"%.2f".format(result.doseU)}U " +
                    "(extra +${"%.2f".format(result.extraU)}U, payback -${"%.2f".format(result.paybackU)}U)\n"
            )
        }
        return result.doseU
    }

    /**
     * Stage 3 (persist and early confirm): the persistent correction loop, the early confirm impulse and the absolute max SMB cap.
     * Moved out of `getAdvice` without any change in behavior (the golden test must show 0 differences).
     */
    private fun applyPersistAndMaxSmbCap(
        ctx: FCLvNextContext,
        now: DateTime,
        config: FCLvNextConfig,
        early: EarlyDoseDecision,
        peak: PeakEstimate,
        trend: TrendDecision,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        finalDoseIn: Double,
        earlyFiredThisCycle: Boolean,
        recentFrontloadSnapshot: Double
    ): PersistStageResult {
        var finalDose = finalDoseIn
        // ─────────────────────────────────────────────
        // 🟦 PERSISTENT CORRECTION LOOP (dag + nacht)
        // ─────────────────────────────────────────────
        // 17/07/2026: lineair gemengd i.p.v. harde dag/nacht-knip —
        // zie kdoc bij FCLvNextInput.nightTransitionFraction. Dag=1.7, nacht=1.5.
        val baseMinDelta =
            1.7 + ctx.input.nightTransitionFraction * (1.5 - 1.7)

        val baseConfirmCycles = 2
        val pMul = config.persistentAggressionMul
        val effectiveMinDelta = (baseMinDelta / pMul).coerceIn(0.8, baseMinDelta)
        val effectiveConfirmCycles = (baseConfirmCycles / pMul).roundToInt().coerceAtLeast(1)

        val persistResult = persistCtrl.tickAndMaybeFire(
            tsMillis = now.millis,
            bgMmol = ctx.input.bgNow,
            targetMmol = ctx.input.targetBG,
            deltaToTarget = ctx.deltaToTarget,
            slope = ctx.slope,
            accel = ctx.acceleration,
            consistency = ctx.consistency,
            iob = ctx.input.currentIOB,
            iobRatio = ctx.iobRatio,

            maxBolusU = config.maxSMB,

            // 29/09/2026 (de gebruiker) — voor de plateau-na-piek-poort in
            // PersistentCorrectionController, zie kdoc daar bij plateauConfirm.
            recentSlope = ctx.recentSlope,
            recentDelta5m = ctx.recentDelta5m,

            minDeltaToTarget = effectiveMinDelta,
            stableSlopeAbs = config.persistentSlopeAbs,
            stableAccelAbs = config.persistentAccelAbs,
            minConsistency = 0.45,
            confirmCycles = effectiveConfirmCycles,

            minDoseU = 0.05,
            iobRatioHardStop = 0.45,

            // v142: grotere dosis en kortere cooldown naarmate de BG langer hoog blijft zonder te dalen.
            plateauBoost = highPlateauFracThisCycle
        )

        // ── V-learner input + CSV-diagnostiek: log ELKE cyclus (21/09/2026,
        // de gebruiker) ────────────────────────────────────────────────────
        // WAS: alleen als active==true. Aanleiding: een 2+ uur durend
        // Bg-plateau (7:54-10:04) bleef vrijwel onbehandeld, en vanuit de
        // hoofd-CSV was niet te zien of/hoe vaak de persistent controller
        // daar bevestigde — de "building (x/y)"-cycli (nog niet lang genoeg
        // aaneengesloten) werden helemaal niet gelogd, dus het opbouwen en
        // terugzakken van persistentCounter was onzichtbaar. Nu altijd
        // loggen (ook active=false) zodat een volgend vergelijkbaar plateau
        // direct te herleiden is via de nieuwe persist_* kolommen in de
        // hoofd-CSV (zie kdoc bij FCLPersistEventEntity en csvHeader() in
        // FCLCycleLogRepository.kt). De V-learner zelf blijft ongewijzigd:
        // die groepeert op active==true en negeert de rest vanzelf.
        cycleLogRepository.logPersistEvent(
            app.aaps.plugins.aps.openAPSFCL.vnext.persist.FCLPersistEventEntity(
                timestampMs       = now.millis,
                bgMmol            = ctx.input.bgNow,
                targetMmol        = ctx.input.targetBG,
                deltaToTarget     = ctx.deltaToTarget,
                slope             = ctx.slope,
                iobRatio          = ctx.iobRatio,
                accel             = ctx.acceleration,
                consistency       = ctx.consistency,
                fired             = persistResult.fired,
                doseU             = persistResult.doseU,
                cooldownLeft      = persistResult.cooldownLeft,
                persistentCounter = persistResult.persistentCounter,
                escalationFactor  = persistResult.escalationFactor,
                active            = persistResult.active,
                reason            = persistResult.reason,
                effectiveMinDelta = effectiveMinDelta,
                stableSlopeAbs    = config.persistentSlopeAbs,
                vExtraAtFire      = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DFLearner
                    .getVExtra(context)
            )
        )


        if (persistResult.active ) {
            status.append("PERSIST: ${persistResult.reason}\n")

            if (persistResult.fired) {
                finalDose = persistResult.doseU
                status.append(
                    "PERSIST APPLY: finalDose=${"%.2f".format(finalDose)}U\n"
                )
            } else {
                finalDose = 0.0
                status.append("PERSIST HOLD: finalDose=0\n")
            }
            doseCutTrace.mark("PERSIST", finalDose)
        }


        // 🔒 markeer dat persistent de leiding heeft
        val persistentOverrideActive = persistResult.active

        if (persistentOverrideActive) {
            status.append(
                "PERSIST MODE: HARD (cooldown=${persistResult.cooldownLeft})\n"
            )
        }




        // ─────────────────────────────────────────────
        // ⚡ EARLY CONFIRM IMPULSE (bridges early → commit)
        // ─────────────────────────────────────────────
        val earlyConfirm =
            !earlyConfirmDone &&
                earlyDose.stage >= 2 &&                 // we hadden al een early boost
                (trend.state == TrendState.RISING_CONFIRMED) &&     // <-- nieuw: harde gate
                ctx.slope >= 1.0 &&                     // duidelijke stijging
                ctx.acceleration >= 0.20 &&             // versnelling bevestigd
                ctx.deltaToTarget >= 2.0 &&             // echt boven target
                ctx.iobRatio <= 0.45 &&                 // nog ruimte
                ctx.consistency >= config.minConsistency &&
                peak.state != PeakPredictionState.CONFIRMED

        if (earlyConfirm) {
            val impulse =
                (0.6 * config.maxSMB)
                    .coerceAtLeast(0.3)
                    .coerceAtMost(config.maxSMB)

            val before = finalDose
            finalDose = maxOf(finalDose, impulse)
            doseCutTrace.mark("EARLY_CONFIRM", finalDose)

            earlyConfirmDone = true

            status.append(
                "EARLY-CONFIRM IMPULSE: slope=${"%.2f".format(ctx.slope)} " +
                    "accel=${"%.2f".format(ctx.acceleration)} → " +
                    "${"%.2f".format(before)}→${"%.2f".format(finalDose)}U\n"
            )
        }


        // ─────────────────────────────────────────────
        // 8️⃣ Absolute max SMB cap
        // ─────────────────────────────────────────────
        // EarlyBoost cap: als earlyBoost actief was en gevuurd heeft in deze cyclus,
        // mag finalDose oplopen tot maxSMB × earlyBoostFactor.
        // Zonder deze uitzondering heeft earlyBoostFactor nul effect — de ongebooste
        // target zit al dicht bij maxSMB en de cap pakt de verhoging er direct af.
        // Veiligheidsgrens: nooit meer dan maxSMB × 1.8, en alleen als iobRatio < 0.35.
        //
        // Budget-afbouw (17/06-incident): zonder correctie kreeg een TWEEDE
        // fire binnen dezelfde episode (13:50 en 14:15, 25 min uit elkaar)
        // opnieuw de volle 1.8× ruimte, ook al was de eerste fire net
        // gegeven. Bij een korte, niet-aanhoudende stijging (snoep/drop)
        // stapelde dit tot een te grote totale dosis. De eerste fire in een
        // episode behoudt de volle 1.8× (recentFrontloadSnapshot=0);
        // naarmate er de laatste RECENT_FRONTLOAD_WINDOW_MIN minuten al een
        // grote dosis is gegeven (via eerdere fires, elk mechanisme), boogt
        // de extra ruimte geleidelijk af richting de normale maxSMB. Bij
        // budget >= 0.5×maxSMB is de escape dicht.
        //
        // LET OP — bewuste afweging, geen garantie: vergelijkbare episodes
        // met meerdere grote, legitieme boost-fires komen wel degelijk voor
        // (bv. 11/06 14:00, vrijwel identieke curve/uitkomst als het 17/06-
        // incident, zonder gemeld probleem). Deze taper raakt zulke
        // episodes ook — dat is een geaccepteerd risico, geen blinde vlek.
        // Divisor 0.5× (i.p.v. een agressievere 0.3×) is bewust gekozen om
        // de impact op de eerste 1-2 vervolgfires te beperken; de eerste
        // fire in elke episode blijft altijd volledig ongewijzigd.
        // 28/07/2026 (herzien): gebruikt nu recentFrontloadSnapshot
        // (kort-lopend, elk mechanisme) i.p.v. episodeBoostBudgetUSnapshot
        // (cumulatief, alleen EarlyBoost) — zie kdoc bij recentFrontloadDoseU.
        val boostBudgetTaper =
            (1.0 - recentFrontloadSnapshot / (config.maxSMB.coerceAtLeast(0.01) * 0.5)).coerceIn(0.0, 1.0)
        val effectiveMaxSmb = if (
            early.boostActive &&
            earlyFiredThisCycle &&
            config.earlyBoostFactor > 1.01 &&
            ctx.iobRatio < 0.35
        ) {
            val boostedCap = minOf(config.maxSMB * config.earlyBoostFactor, config.maxSMB * 1.8)
            // Lerp tussen normale cap (taper=0) en volle boosted cap (taper=1)
            config.maxSMB + (boostedCap - config.maxSMB) * boostBudgetTaper
        } else {
            config.maxSMB
        }

        if (finalDose > effectiveMaxSmb) {
            val boosted = effectiveMaxSmb > config.maxSMB
            status.append(
                "Cap maxSMB ${"%.2f".format(finalDose)} → ${"%.2f".format(effectiveMaxSmb)}U" +
                    (if (boosted) " (earlyBoost verhoogd, budgetTaper=${"%.2f".format(boostBudgetTaper)})" else "") + "\n"
            )
            finalDose = effectiveMaxSmb
            logRow.guardMaxSmbLimited = !boosted  // alleen markeren als normale cap
            doseCutTrace.mark("MAX_SMB_CAP", finalDose)
        }

        return PersistStageResult(finalDose, persistResult, persistentOverrideActive)
    }

    /** The long-hang factor of the night plateau card (0 to 1) and the shortfall (mmol/L) behind it. */
    private class NightHang(val factor: Double, val shortfallMmol: Double)

    /**
     * Keeps the IOB and the given insulin of this cycle, and calculates the long-hang factor of the night plateau card:
     * has the BG stayed high for longer than the IOB and the ISF say it should? See NightPlateau. The factor is 0 until the memory
     * holds the IOB of 90 minutes ago.
     */
    private fun nightHang(input: FCLvNextInput, nowMs: Long): NightHang {
        // The memory is filled once per cycle: a second call in the same cycle (day plateau card) gets the same answer.
        val memo = nightHangMemo
        if (memo != null && nightHangMemoAtMs == nowMs) return memo
        val result = nightHangCalc(input, nowMs)
        nightHangMemo = result
        nightHangMemoAtMs = nowMs
        return result
    }

    /** Card 9: the meal being followed (in memory; after a restart the card waits for the next meal). See [LatePot]. */
    private var latePotMeal: LatePot.Meal? = null

    /** Card 9: the usual meal, read again once per hour from the stored meals. */
    private var latePotUsual: LatePot.Usual? = null
    private var latePotUsualHourKey = -1L

    /**
     * Card 9 LATE_POT (see LatePot): follows the meal every cycle, and when the slider is above 0 makes the dose smaller late in the
     * meal when the meal already had about as much insulin as a usual meal. Only makes the dose smaller. Returns the new dose.
     */
    private fun applyLatePot(
        ctx: FCLvNextContext,
        input: FCLvNextInput,
        now: DateTime,
        status: StringBuilder,
        doseIn: Double
    ): Double {
        val cycleHours = 5.0 / 60.0
        val basalShareU = input.profileBasalUH * cycleHours
        val givenLastCycleU = input.realDeliveredBolusU + (input.realDeliveredBasalU - basalShareU).coerceAtLeast(0.0)
        val history = input.bgHistory.map { it.first.millis to it.second }
        val lowBefore = InsulinBudget.riseBase(
            history.filter { it.first >= now.millis - LatePot.LOOK_BACK_MIN * 60_000L }, now.millis, ctx.input.bgNow
        )?.first ?: ctx.input.bgNow
        val meal = LatePot.follow(latePotMeal, activeMealEpisodeId, now.millis, ctx.input.bgNow, lowBefore, givenLastCycleU)
        latePotMeal = meal
        val percent = ExperimentStrengths.percent(context, ExperimentStrengths.Experiment.LATE_POT)
        if (percent <= 0 || meal == null || doseIn <= 0.0) return doseIn
        val minutes = (now.millis - meal.startMs) / 60_000.0
        val timeW = LatePot.timeWeight(minutes)
        if (timeW <= 0.0) return doseIn
        val hourKey = now.millis / 3_600_000L
        if (hourKey != latePotUsualHourKey) {
            latePotUsualHourKey = hourKey
            latePotUsual = try {
                LatePot.usualFrom(MealTimingStore.load(context), now.millis)
            } catch (_: Exception) {
                null
            }
        }
        val usual = latePotUsual ?: return doseIn
        val potU = LatePot.potU(usual, LatePot.potShare(percent), ctx.input.bgNow - meal.lowBg)
        val hangW = LatePot.hangWeight(ctx.recentSlope, ctx.input.bgNow, ctx.input.targetBG)
        val newDose = LatePot.cutDose(doseIn, basalShareU, potU, meal.givenU, timeW, hangW)
        val cutU = doseIn - newDose
        val roomU = potU - meal.givenU
        try {
            LatePot.addEvent(context, LatePot.Event(now.millis, potU, roomU, cutU))
        } catch (_: Exception) {
        }
        if (cutU < LatePot.MIN_STORE_U) return doseIn
        status.append(
            "LAAT-POTJE: -%.2fU (%.2f->%.2fU, potje %.2fU, over %.2fU, %d min na start, tijd %.2f, hang %.2f)\n"
                .format(cutU, doseIn, newDose, potU, roomU, minutes.toInt(), timeW, hangW)
        )
        doseCutTrace.mark("LATE_POT", newDose)
        return newDose
    }

    private val dayPlateauReleases = ArrayDeque<HangRelease>()

    /** Card 8: when the card last gave an extra dose (20/12/2026). */
    private var lastDayPlateauDoseMs: Long = 0L

    // Card 8 trackers (20/12/2026, the user). They run over cycles, so they are fields: the hang counter in minutes, the
    // moment of the last active cycle, the previous cycle time to measure the step, and a cycle counter for EVERY_N_CYCLES.
    /** Minutes of a rise that got no insulin, and the bookkeeping of that card. See [RiseWithoutDose]. */
    private var riseWithoutDoseMinutes: Double = 0.0
    private var riseWithoutDoseLastSeenMs: Long = 0L
    private val riseWithoutDoseReleases: ArrayDeque<HangRelease> = ArrayDeque()

    private var dayPlateauHangMinutes: Double = 0.0
    private var dayPlateauLastActiveMs: Long = 0L
    private var dayPlateauLastSeenMs: Long = 0L
    private var dayPlateauCycleCount: Long = 0L

    /**
     * Experiment DAY_PLATEAU (see DayPlateau): returns the dose with the extra part added. The extra part is (the dose that the
     * brakes let through + the cut of the plateau brakes) x score x slider (18/12/2026). Never in a commit cycle, never when a
     * safety layer cut or the hypo check is active, never above the hourly budget of the night plateau card and never above the
     * max SMB. The layers after this point still act.
     */
    /**
     * Day plateau, card 8. Rebuilt 20/12/2026 (the user): every cycle a part of a ceiling that is a share of max SMB, see
     * the kdoc of [DayPlateau]. The hang counter and the activity hold are kept in member fields because they run over
     * cycles. Member function on purpose: getAdvice is very large and more local variables there gave a VerifyError.
     */
    private fun applyDayPlateau(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        input: FCLvNextInput,
        now: DateTime,
        status: StringBuilder,
        doseIn: Double,
        isFromCommit: Boolean,
        hypoActive: Boolean
    ): Double {
        updateDayPlateauTrackers(ctx, input, now)
        val slider = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.DAY_PLATEAU)
        if (slider <= 0.0 || doseIn < 0.0 || isFromCommit) return doseIn
        // Never in a cycle where a safety layer cut or the hypo check is on.
        val safetyCutU = doseCutTrace.cutBy(DayPlateau.SAFETY_LAYERS) + (if (hypoActive) 1.0 else 0.0)
        if (safetyCutU > 0.005) return doseIn
        // Give once every DayPlateau.EVERY_N_CYCLES cycles.
        if (dayPlateauCycleCount % DayPlateau.EVERY_N_CYCLES != 0L) return doseIn
        while (dayPlateauReleases.isNotEmpty() && now.millis - dayPlateauReleases.first().tsMs > NightPlateau.BUDGET_WINDOW_MIN * 60_000L) {
            dayPlateauReleases.removeFirst()
        }
        val budgetLeftU = (DayPlateau.budgetU(config.maxSMB) - dayPlateauReleases.sumOf { it.releasedU }).coerceAtLeast(0.0)
        val roomU = (config.maxSMB - doseIn).coerceAtLeast(0.0)
        val minutesSinceActive = dayPlateauMinutesSinceActive(now)
        val weight = DayPlateau.weight(
            ctx.input.bgNow, ctx.input.targetBG, ctx.iobRatio, ctx.recentSlope, dayPlateauHangMinutes, minutesSinceActive
        )
        val extraU = DayPlateau.doseU(
            slider, config.maxSMB, ctx.input.bgNow, ctx.input.targetBG, ctx.iobRatio, ctx.recentSlope,
            dayPlateauHangMinutes, minutesSinceActive
        ).coerceAtMost(budgetLeftU).coerceAtMost(roomU)
        if (extraU < DayPlateau.MIN_STORE_U) return doseIn
        dayPlateauReleases.addLast(HangRelease(now.millis, extraU))
        lastDayPlateauDoseMs = now.millis
        val newDose = doseIn + extraU
        status.append(
            ("DAG-PLATEAU: +%.2fU (%.2f->%.2fU, weging %.2f, hang %dm, delta %.1f, iobR %.2f, " +
                "helling %.1f, activiteit %dm geleden, budget over %.2fU)\n")
                .format(
                    extraU, doseIn, newDose, weight, dayPlateauHangMinutes.toInt(),
                    ctx.input.bgNow - ctx.input.targetBG, ctx.iobRatio, ctx.recentSlope,
                    minutesSinceActive.coerceAtMost(999.0).toInt(), budgetLeftU
                )
        )
        doseCutTrace.mark("DAY_PLATEAU", newDose)
        try {
            DayPlateau.addEvent(context, DayPlateau.Event(now.millis, weight, extraU, dayPlateauHangMinutes))
        } catch (_: Exception) {
        }
        return newDose
    }

    /**
     * Keeps the hang counter and the moment of the last activity. Called once per cycle at the top of [applyDayPlateau],
     * before any gate, so both keep running in the cycles where the card gives nothing.
     */
    private fun updateDayPlateauTrackers(ctx: FCLvNextContext, input: FCLvNextInput, now: DateTime) {
        val elapsed = if (dayPlateauLastSeenMs <= 0L) 5.0 else (now.millis - dayPlateauLastSeenMs) / 60_000.0
        dayPlateauLastSeenMs = now.millis
        dayPlateauCycleCount += 1
        dayPlateauHangMinutes = DayPlateau.nextHangMinutes(
            dayPlateauHangMinutes, ctx.input.bgNow, ctx.input.targetBG, elapsed
        )
        if (input.activityActive) dayPlateauLastActiveMs = now.millis
    }

    /** Minutes since the last active cycle. A very large number when there was none yet. */
    private fun dayPlateauMinutesSinceActive(now: DateTime): Double =
        if (dayPlateauLastActiveMs <= 0L) 1e6 else (now.millis - dayPlateauLastActiveMs) / 60_000.0

    private var nightHangMemo: NightHang? = null
    private var nightHangMemoAtMs: Long = 0L

    private fun nightHangCalc(input: FCLvNextInput, nowMs: Long): NightHang {
        val cycleHours = 5.0 / 60.0
        val given = input.realDeliveredBolusU +
            (input.realDeliveredBasalU - input.profileBasalUH * cycleHours).coerceAtLeast(0.0)
        hangIobSamples.addLast(HangIobSample(nowMs, input.currentIOB, given))
        while (hangIobSamples.isNotEmpty() && nowMs - hangIobSamples.first().tsMs > 150L * 60_000L) hangIobSamples.removeFirst()

        val thenMs = nowMs - NightPlateau.SHORTFALL_WINDOW_MIN * 60_000L
        val tolerance = 8L * 60_000L
        val iobThen = hangIobSamples.minByOrNull { abs(it.tsMs - thenMs) }?.takeIf { abs(it.tsMs - thenMs) <= tolerance }
            ?: return NightHang(0.0, 0.0)
        val bgThen = input.bgHistory.minByOrNull { abs(it.first.millis - thenMs) }
            ?.takeIf { abs(it.first.millis - thenMs) <= tolerance }?.second ?: return NightHang(0.0, 0.0)
        val givenSince = hangIobSamples.filter { it.tsMs > iobThen.tsMs }.sumOf { it.givenU }
        val shortfall = NightPlateau.shortfall(bgThen, input.bgNow, iobThen.iob, input.currentIOB, givenSince, input.effectiveISF)

        val levelFrom = nowMs - NightPlateau.LEVEL_WINDOW_MIN * 60_000L
        val lastHour = input.bgHistory.filter { it.first.millis >= levelFrom }.map { it.second } + input.bgNow
        val lowestDev = lastHour.min() - input.targetBG
        val riseMs = nowMs - NightPlateau.RISE_WINDOW_MIN * 60_000L
        val bgRiseStart = input.bgHistory.minByOrNull { abs(it.first.millis - riseMs) }
            ?.takeIf { abs(it.first.millis - riseMs) <= tolerance }?.second ?: return NightHang(0.0, shortfall)
        val rise45 = input.bgNow - bgRiseStart
        val factor = NightPlateau.hangFactor(shortfall, lowestDev, rise45)
        return NightHang(factor, shortfall)
    }

    /**
     * Meal episode tracking: starts and ends an episode, resets the episode state and the decay memory.
     * Moved out of `getAdvice` without any change in behavior (the golden test must show 0 differences).
     */
    private fun trackMealEpisode(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        mealSignal: MealSignal,
        now: DateTime,
        status: StringBuilder
    ) {
        val episodeTrigger =
            mealSignal.state != MealState.NONE ||
                peakEstimator.active

// START nieuwe episode
        if (episodeTrigger && activeMealEpisodeId == -1L) {

            mealEpisodeCounter += 1
            activeMealEpisodeId = mealEpisodeCounter
            saveEpisodeCounter(mealEpisodeCounter)   // persistent — overleeft herstart
            mealEpisodeStartTime = now
            mealEpisodeStartBg = ctx.input.bgNow
            episodeCommitCount = 0
            episodeCommitWeightSum = 0.0
            episodeBoostBudgetU = 0.0
            // 16/08/2026: episodeAigfBPct/Result/WakeOverlapFrac NIET meer
            // hier resetten — component B is nu continu, zie HERONTWERP-kdoc
            // bij lastSmoothedAigfBPct.
            episodeAigfBFrozen = false
            episodePeakCommitU = 0.0
            lastKnownLateDecayMul = 1.0
            lastKnownCommitDoseFinalU = 0.0
            episodeHypoDebtU = 0.0
            postHypoBrakeActive = false
            postHypoBrakeBg = 0.0
            postHypoBrakeArmedAt = null
            postHypoBrakeArmedByRecentLow = false
            episodePeakRecentSlope = 0.0
            rapidDecelLocked = false
            rapidDecelConfirm = 0
            vroegeStijgingBevestigdUsedThisEpisode = false
            vroegeStijgingBevestigdSinds = null
            vroegeStijgingFalseStreak = 0
            episodeAnyRealDeliveryDone = false
            episodeAnyRealDeliverySinceReentry = true
            plateauSinceVroegeStijging = false
            episodeCumulativeCommandedU = 0.0
            episodeMaxDeltaTargetSoFar = 0.0
            doseRatioElevatedSinceAt = null
            // RONDE 33 (03/08/2026) — nieuwe-maaltijd trog-detectie hoort bij
            // dezelfde episode-levenscyclus als de twee velden hierboven.
            declineStreakMinutes = 0.0
            declineStreakPeakBg = null
            nieuweMaaltijdTrogBevestigd = false
            flatTroughMinutes = 0.0
            flatTroughIobRatioPeak = 0.0
            flatTroughIobDropBest = 0.0
            flatTroughStartBg = 0.0
            flatTroughStretchGate = 1.0
            lastNieuweMaaltijdResetAt = null


            status.append("MEAL EPISODE START id=$activeMealEpisodeId\n")

            // Activity-logger callback (fire-and-forget, mag nooit dosering blokkeren)
            try {
                onEpisodeStarted?.invoke(
                    activeMealEpisodeId,
                    ctx.input.bgNow,
                    input.targetBG,
                    ctx.iobRatio,
                    input.currentIOB,
                    input.isNight,
                    input.externalBolusU
                )
            } catch (_: Exception) { /* stil falen */ }
        }

// EINDE episode
        if (!episodeTrigger && activeMealEpisodeId != -1L) {

            status.append("MEAL EPISODE END id=$activeMealEpisodeId\n")

            activeMealEpisodeId = -1
            mealEpisodeStartTime = null
            mealEpisodeStartBg = null
            // Aggressie-geheugen (zie kdoc bij MEAL_AGGRESSION_GRACE_MINUTES)
            // hoort niet te overleven na een ECHT einde van de episode --
            // in de praktijk is dit meestal toch al verlopen (de grace-window
            // is korter dan de meeste episode-einde-gaten), maar expliciet
            // opruimen hier maakt het makkelijker te auditen.
            lastHighMealAggressionA = 0.0
            lastHighMealAggressionAt = null
            episodeCommitCount = 0
            episodeCommitWeightSum = 0.0
            episodeBoostBudgetU = 0.0
            // 16/08/2026: episodeAigfBPct/Result/WakeOverlapFrac NIET meer
            // hier resetten — component B is nu continu, zie HERONTWERP-kdoc
            // bij lastSmoothedAigfBPct.
            episodeAigfBFrozen = false
            episodePeakCommitU = 0.0
            lastKnownLateDecayMul = 1.0
            lastKnownCommitDoseFinalU = 0.0
            episodeHypoDebtU = 0.0
            postHypoBrakeActive = false
            postHypoBrakeBg = 0.0
            postHypoBrakeArmedAt = null
            postHypoBrakeArmedByRecentLow = false
            episodePeakRecentSlope = 0.0
            rapidDecelLocked = false
            rapidDecelConfirm = 0
            vroegeStijgingBevestigdUsedThisEpisode = false
            vroegeStijgingBevestigdSinds = null
            vroegeStijgingFalseStreak = 0
            episodeAnyRealDeliveryDone = false
            episodeAnyRealDeliverySinceReentry = true
            plateauSinceVroegeStijging = false
            episodeCumulativeCommandedU = 0.0
            episodeMaxDeltaTargetSoFar = 0.0
            doseRatioElevatedSinceAt = null
            // RONDE 33 (03/08/2026) — nieuwe-maaltijd trog-detectie hoort bij
            // dezelfde episode-levenscyclus als de twee velden hierboven.
            declineStreakMinutes = 0.0
            declineStreakPeakBg = null
            nieuweMaaltijdTrogBevestigd = false
            flatTroughMinutes = 0.0
            flatTroughIobRatioPeak = 0.0
            flatTroughIobDropBest = 0.0
            flatTroughStartBg = 0.0
            flatTroughStretchGate = 1.0
            lastNieuweMaaltijdResetAt = null
        }

        // v142: afbouw resetten na 15 min zonder maaltijd en met weinig IOB, ook als de
        // episode zelf nog open staat (bijvoorbeeld door peakEstimator.active). Zie kdoc bij noMealSince.
        if (mealSignal.state == MealState.NONE) {
            if (noMealSince == null) noMealSince = now
        } else {
            noMealSince = null
        }
        val noMealMinutes = noMealSince?.let { minutesSince(it, now) } ?: 0
        if (noMealMinutes >= AFBOUW_RESET_NONE_MIN &&
            ctx.input.currentIOB < AFBOUW_RESET_MAX_IOB_U &&
            (episodeCommitCount > 0 || lastKnownLateDecayMul < 0.999 || episodeBoostBudgetU > 0.0 || episodePeakCommitU > 0.0)
        ) {
            status.append(
                "AFBOUW RESET: ${noMealMinutes} min geen maaltijd, IOB ${"%.2f".format(ctx.input.currentIOB)} U " +
                    "(teller=$episodeCommitCount, late_decay=${"%.2f".format(lastKnownLateDecayMul)})\n"
            )
            episodeCommitCount = 0
            episodeCommitWeightSum = 0.0
            episodeBoostBudgetU = 0.0
            episodePeakCommitU = 0.0
            lastKnownLateDecayMul = 1.0
            lastKnownCommitDoseFinalU = 0.0
        }

        // ── Maaltijdtype update (elke cyclus tijdens episode) ─────────────
        if (activeMealEpisodeId != -1L && mealEpisodeStartTime != null) {
            val minSinceStart = org.joda.time.Minutes.minutesBetween(mealEpisodeStartTime, now).minutes
        }
    }

    /**
     * Afterload guard: scales the dose down late in a meal (future IOB drop, high IOB late wave, late second wave,
     * big commit just before, AIGF). Returns the new dose. Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyAfterloadGuard(
        ctx: FCLvNextContext,
        peak: PeakEstimate,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double,
        lastBigCommitAtSnapshot: DateTime?,
        lastBigCommitDoseSnapshot: Double,
        aigfEnabled: Boolean,
        aigfSmoothedAPct: Double
    ): Double {
        var commandedDose = doseIn
        if (commandedDose > 0.0) {

            // Laag 1: futureDrop60 guard
            // futureDrop60 is in mmol/L (deltaIob * effectiveISF).
            // Drempel: 0.56 mmol (= 10 mg/dL equivalent).
            // Bereik: 0.80 mmol span (0.56-1.36 mmol) met max 80% reductie.
            // Steile curve: bij fd60=0.99 mmol (typische piek) al 57% reductie.
            // Vloer 20%: nooit meer dan 80% reductie zodat er altijd een kleine
            // correctiedosis mogelijk blijft bij echte tweede gang.
            // Normale frontload heeft fd60 < 0.10 mmol → guard volledig inactief.
            val futureDrop60Mmol = peak.futureDrop60   // in mmol/L
            // iob_ratio bepaalt hoe sterk de fd60 guard actief is:
            //   iob_r < 0.50: frontload nog volop nodig → guard inactief
            //   iob_r 0.50-0.65: overgang → guard gradueel actief
            //   iob_r > 0.65: genoeg insuline aan boord → guard volledig actief
            // Dit onderscheidt correctie: bij episode 1 (iob_r 0.62-0.83)
            // remt de guard terecht, bij episode 2 met lage iob_r (0.47-0.56)
            // laat de guard de frontload vrij.
            val fd60IobFactor: Double = when {
                ctx.iobRatio < 0.50 -> 0.0
                ctx.iobRatio <= 0.65 -> (ctx.iobRatio - 0.50) / 0.15
                else -> 1.0
            }
            // Slope-demper: als BG nog fors stijgt is de futureDrop60 voorspelling
            // wel correct (IOB gáát de BG doen dalen), maar die daling komt PAS
            // nadat de BG zijn piek heeft bereikt. Ondertussen moet het systeem nog
            // kunnen doseren. De guard wordt daarom deels opgeschort bij actieve stijging:
            //   slope >= 3.0 mmol/h → guard op 30% (BG stijgt harder dan insuline werkt)
            //   slope >= 2.0 mmol/h → guard op 55%
            //   slope >= 1.0 mmol/h → guard op 80%
            //   slope < 1.0         → guard volledig actief (BG stabiel/dalend)
            // Achtergrond 28/06/2026: bij de maaltijden van 25–28 juni remde
            // de guard al op 0.43–0.65 terwijl BG met 5–8 mmol/h steeg naar 12–14 mmol.
            // De guard combineert dan met late_decay_mul=0.10 en commitIobFactor=0.22 tot
            // een effectieve dosis van <0.05U op het commit-pad — de EarlyBoost is dan
            // de enige route, maar die stopt bij commit 4 (iobRatio > 0.50).
            val slopeAfterloadDemper = when {
                ctx.slope >= 3.0 -> 0.30
                ctx.slope >= 2.0 -> 0.55
                ctx.slope >= 1.0 -> 0.80
                else             -> 1.0
            }
            val effectiveFd60IobFactor = fd60IobFactor * slopeAfterloadDemper

            val futureDrop60Scale: Double = if (futureDrop60Mmol <= 8.0 || effectiveFd60IobFactor == 0.0) {
                1.0
            } else {
                val baseReductie = when {
                    futureDrop60Mmol <= 12.0 -> ((futureDrop60Mmol - 8.0) / 4.0) * 0.40
                    else -> (0.40 + ((futureDrop60Mmol - 12.0) / 8.0) * 0.40).coerceAtMost(0.80)
                }
                (1.0 - baseReductie * effectiveFd60IobFactor).coerceAtLeast(0.20)
            }

            // Laag 1b: tijdelijke verzwaring direct na een grote commit
            //
            // Achtergrond (17/06-incident): een korte, scherpe stijging
            // (snoep/drop) gaf in twee opeenvolgende cycli 4.69U + 2.60U.
            // Op het moment van de tweede dosis was futureDrop60 nog maar
            // net over de 8.0-drempel gekomen (de IOB-sprong van de eerste
            // dosis was nog vers), waardoor laag 1 maar 11% afremde — te
            // weinig om de stapeling te voorkomen. Analyse van 51 historische
            // episodes toonde geen betrouwbaar vroeg kinematisch signaal om
            // zo'n korte, "lege" stijging te onderscheiden van een echte
            // maaltijd op het moment zelf — daarom grijpt deze laag niet in
            // op basis van curve-vorm, maar puur op recente dosis-grootte:
            // vlak na een forse commit is voorzichtigheid altijd verstandig,
            // ongeacht de oorzaak van de stijging.
            //
            // Werking: binnen ~10 min (2 cycli) na een commit >= 1.5U wordt
            // dezelfde fd60-curve als laag 1 toegepast, maar met een lagere
            // bodem (max 90% reductie i.p.v. 80%) — kortdurend en zelf-
            // beperkend, want zodra het venster verstrijkt of futureDrop60
            // weer onder 8.0 zakt is deze laag net als laag 1 inactief.
            // Normale, doorlopende maaltijden met geleidelijk oplopende IOB
            // raken deze laag niet: die houden futureDrop60 doorgaans onder
            // de 8.0-drempel totdat het venster al verstreken is.
            val minutesSinceLastBigCommit = lastBigCommitAtSnapshot?.let {
                org.joda.time.Minutes.minutesBetween(it, now).minutes
            } ?: 999
            val postBigCommitActive =
                lastBigCommitDoseSnapshot >= 1.5 && minutesSinceLastBigCommit in 0..10
            val postBigCommitScale: Double = if (postBigCommitActive && futureDrop60Mmol > 8.0 && fd60IobFactor > 0.0) {
                val baseReductie = when {
                    futureDrop60Mmol <= 12.0 -> ((futureDrop60Mmol - 8.0) / 4.0) * 0.40
                    else -> (0.40 + ((futureDrop60Mmol - 12.0) / 8.0) * 0.40).coerceAtMost(0.80)
                }
                (1.0 - baseReductie * fd60IobFactor * 1.5).coerceAtLeast(0.10)
            } else 1.0
            if (postBigCommitActive && postBigCommitScale < 0.999) {
                status.append(
                    "POST-COMMIT REM ×${"%.2f".format(postBigCommitScale)} " +
                        "(${minutesSinceLastBigCommit}min na ${"%.2f".format(lastBigCommitDoseSnapshot)}U, fd60=${"%.1f".format(futureDrop60Mmol)})\n"
                )
            }

            // Laag 2: hoge IOB + late fase guard
            val minutesSinceEpisode = mealEpisodeStartTime?.let {
                org.joda.time.Minutes.minutesBetween(it, now).minutes
            } ?: 0
            // Tijdsgrens 40 min: remmen zodra maaltijdcurve begint af te vlakken
            val isLatePhase = minutesSinceEpisode > 40
            // Drempel 0.70: ook bij iob_ratio 0.70-0.79 al licht remmen
            val highIobLateWaveScale: Double = if (isLatePhase && ctx.iobRatio > 0.70) {
                val excess = (ctx.iobRatio - 0.70) / 0.30   // 0..1 over bereik 0.70-1.00
                1.0 - (excess * 0.60).coerceIn(0.0, 0.60)   // max 60% reductie
            } else 1.0

            // Laag 2b: late tweede golf — onafhankelijk van actuele iobRatio
            //
            // Achtergrond (12/06-episode): na een eerste piek+daling kan de
            // IOB tussentijds uitwerken (iob_ratio terug naar ~0.10) terwijl
            // de BG vervolgens een TWEEDE keer stijgt door dezelfde
            // (vetrijke) maaltijd. Laag 2 grijpt dan niet in omdat
            // iobRatio > 0.70 niet gehaald wordt — het systeem "ziet" een
            // frisse episode en geeft een volle frontload-dosis, die samen
            // met de net-uitgewerkte IOB-rest overshoot en een late hypo
            // veroorzaakt.
            //
            // Laag 2b kijkt daarom alleen naar minutesSinceEpisode, los van
            // iobRatio: hoe langer de episode al loopt, hoe meer een nieuwe
            // forse dosis wordt teruggeschaald. Tussen 90-180 min loopt de
            // reductie lineair op tot max 60%; binnen 90 min (normale
            // episodes) is deze laag volledig inactief.
            //
            // GAT (2/9-incident, v92): de piek-episode (peakEstimator/
            // activeMealEpisodeId) sluit pas als er ÉÉN cyclus is met zowel
            // mealSignal.state==NONE als een écht vlak plateau (exit-
            // voorwaarde B bij peakEstimator vereist |slope|<0.20). Een
            // normale na-maaltijd-daling is per definitie hellend, niet
            // vlak — bij een maaltijdritme van 1,5-2u loopt de daling van de
            // ene maaltijd in de praktijk vaak door tot de volgende alweer
            // een nieuwe stijging inzet, zonder dat de episode ooit sluit.
            // Gevolg: twee (of meer) volledig losse, gewone maaltijden delen
            // dan ongewild dezelfde, steeds ouder wordende episode, en de
            // tweede/derde maaltijd wordt door laag 2b afgeremd alsof het
            // een late golf van de EERSTE maaltijd is, terwijl het gewoon
            // een verse, aparte maaltijd is. Concreet voorval: maaltijd
            // 18:44 (2/9) zat al 194 min in een episode die in werkelijk-
            // heid van een eerdere, allang afgeronde maaltijd om 15:54
            // stamde; een 1,09U-commit werd hierdoor tot 0,44U afgeknepen.
            //
            // FIX: vereis, naast de duur, ook `episodePeakCommitU > 0.0` —
            // dat veld wordt uitsluitend verankerd door een commit die zelf
            // al ≥PEAK_ANCHOR_THRESHOLD_FRAC (75%) van maxSMB was (zie kdoc
            // daar), dus al bevestigd bewijs dat dít een substantiële
            // maaltijd betreft, niet alleen "het duurt al lang". Bij het
            // 2/9-incident stond episodePeakCommitU nog op 0,00 — er was
            // nog nooit een grote commit in die episode geweest. Steekproef
            // over de volledige week 26/8-2/9 (alle clusters met episode
            // >100 min): bij gevallen met een reeds verankerde grote commit
            // (bijv. 26/8 22:34, 3,91U; 29/8 17:04, 3,52U) blijft laag 2b nu
            // gewoon actief — precies het 12/06-scenario waar hij voor
            // gebouwd is. Bij gevallen zonder verankerde commit (bijv. 1/9
            // 03:19 nachtepisode, en de 2/9-episode van dit incident) stond
            // episodePeakCommitU op 0,00 en wordt laag 2b nu terecht over-
            // geslagen. Overige episode-state (episodeCommitCount, hypo-
            // schuld, taper-anker, trickle-gate uit v91) blijft ongewijzigd
            // — alleen deze ene afterload-laag krijgt de extra voorwaarde.
            //
            // 07/11/2026 (de gebruiker, 19:12-20:17): de leeftijd van de OUDE episode gaf ook een
            // NIEUWE stijging in die episode een korting tot 40%. Nu gradueel gemaakt: de korting
            // vervaagt met NewRiseWeight (stijging vanaf het dal van het laatste uur x huidige helling).
            // Een echte staart (geen nieuwe stijging) houdt dezelfde korting als voorheen.
            val newRiseWeightLate = NewRiseWeight.calculate(
                ctx.input.bgNow,
                ctx.input.bgHistory
                    .filter { it.first.millis >= now.millis - NewRiseWeight.WINDOW_MIN * 60_000L }
                    .map { it.second },
                ctx.recentSlope
            )
            val lateSecondWaveScale: Double = if (minutesSinceEpisode > 90 && episodePeakCommitU > 0.0) {
                val frac = ((minutesSinceEpisode - 90).toDouble() / 90.0).coerceAtMost(1.0)
                1.0 - frac * 0.60 * (1.0 - newRiseWeightLate)
            } else 1.0

            // ── AIGF-reductie als extra afterload-laag (14/07/2026) ──────
            // Alleen actief als AIGF>100 (gevoeliger, minder insuline nodig).
            // Bewust in DEZE laag (i.p.v. rechtstreeks op committedDose): de
            // afterload-groep is per definitie de "afbouw ná de grote commit"-
            // fase (futureDrop60/highIobLateWave/lateSecondWave/postBigCommit
            // werken hier allemaal al zo) — precies zoals de gebruiker vroeg:
            // "getallen boven de 100 als extra afbouw nadat de eerste echt
            // grotere commit is geweest". AIGF-B<100 heeft hier bewust GEEN
            // effect (dat loopt uitsluitend via aigfCommitBoost hierboven).
            // 28/07/2026 (herzien): gebruikt nu component A (continu,
            // vorige-dag-naijling) i.p.v. de oude, ongesplitste waarde — dit is
            // precies het "gehele volgende 24 uur"-effect dat A moet dekken.
            val aigfAfterloadScale = if (aigfEnabled && aigfSmoothedAPct > 100.0 + 1e-9)
                (100.0 / aigfSmoothedAPct)
            else 1.0
            val afterloadScale = futureDrop60Scale * highIobLateWaveScale * lateSecondWaveScale * postBigCommitScale * aigfAfterloadScale
            logRow.afterloadFutureDrop60Scale = futureDrop60Scale
            logRow.afterloadHighIobLateScale  = highIobLateWaveScale
            // lateSecondWaveScale en postBigCommitScale zijn bewust niet
            // toegevoegd aan LogRow/Entity: dat zou een Room schema-bump
            // vereisen die (met de huidige fallbackToDestructiveMigration)
            // de 7-dagen cyclus-log wist. Beide waarden zijn zichtbaar via
            // de status-regels (hieronder resp. hierboven).

            if (afterloadScale < 1.0 - 1e-9) {
                val beforeAfterload = commandedDose
                commandedDose *= afterloadScale
                doseCutTrace.mark("AFTERLOAD_GUARD", commandedDose)
                status.append(
                    "AFTERLOAD GUARD: fd60=${"%.2f".format(futureDrop60Mmol)}mmol " +
                        "fdScale=${"%.2f".format(futureDrop60Scale)} " +
                        "iobR=${"%.2f".format(ctx.iobRatio)} " +
                        "late=${isLatePhase}(${minutesSinceEpisode}min) " +
                        "hiScale=${"%.2f".format(highIobLateWaveScale)} " +
                        "lateWaveScale=${"%.2f".format(lateSecondWaveScale)} " +
                        "→ dose ${"%.2f".format(beforeAfterload)}→${"%.2f".format(commandedDose)}U\n"
                )
            }
        }
        return commandedDose
    }

    /**
     * Sustained-rise top-up, plateau-hold top-up and shortfall minimum: three rules that add insulin to a weak dose.
     * They run late, so the extra dose still meets all guards after it. Returns the new dose.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applySustainedRiseAndShortfall(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        postPeak: PostPeakSummary,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double,
        commitFraction: Double,
        suppressForPeak: Boolean,
        energyTotal: Double
    ): Double {
        var commandedDose = doseIn
        val sustainedRiseCandidate =
            ctx.deltaToTarget >= 3.0 &&
                ctx.slope > config.persistentSlopeAbs && ctx.slope <= 1.3 &&
                kotlin.math.abs(ctx.acceleration) <= 0.25 &&
                ctx.consistency >= 0.45 &&
                commitFraction >= 0.95 &&
                commandedDose <= 0.60

        val sustainedRiseResult = sustainedRiseCtrl.tickAndMaybeFire(
            tsMillis = now.millis,
            bgMmol = ctx.input.bgNow,
            targetMmol = ctx.input.targetBG,
            deltaToTarget = ctx.deltaToTarget,
            slope = ctx.slope,
            accel = ctx.acceleration,
            consistency = ctx.consistency,
            iob = ctx.input.currentIOB,
            iobRatio = ctx.iobRatio,
            maxBolusU = config.maxSMB,

            // 29/09/2026 (de gebruiker) — recentSlope/recentDelta5m MOETEN hier
            // expliciet meegegeven worden: zonder waarde vallen ze terug op de
            // defaults (0.0/0.0), en 0.0/0.0 voldoet toevallig altijd aan de nieuwe
            // plateau-poort in PersistentCorrectionController (recentSlope<=
            // plateauSlopeAbs EN |recentDelta5m|<=plateauDelta5mAbs zijn dan allebei
            // triviaal waar). plateauSlopeAbs hieronder blijft daarom net als
            // stableSlopeAbs op -999 gezet: deze instantie mag bewust ALLEEN via
            // overrideCandidate vuren (zie kdoc daar), de nieuwe plateau-poort is
            // niet voor deze (stijgend-BG-)instantie bedoeld.
            recentSlope = ctx.recentSlope,
            recentDelta5m = ctx.recentDelta5m,
            plateauSlopeAbs = -999.0,

            minDeltaToTarget = 3.0,
            stableSlopeAbs = -999.0,   // schakelt het ingebouwde vlak/dalend-pad uit; alleen overrideCandidate telt
            stableAccelAbs = 0.25,
            minConsistency = 0.45,
            confirmCycles = 2,

            minDoseU = 0.05,
            iobRatioHardStop = 0.45,
            overrideCandidate = sustainedRiseCandidate
        )

        // Puur additief — NOOIT commandedDose vervangen of op 0 zetten (dat
        // is precies wat persistCtrl hierboven wél doet, en wat hier een
        // nog doorgaande stijging juist zou blokkeren tijdens de cooldown).
        if (sustainedRiseResult.fired) {
            val before = commandedDose
            commandedDose += sustainedRiseResult.doseU
            status.append(
                "SUSTAINED-RISE TOP-UP: +${"%.2f".format(sustainedRiseResult.doseU)}U " +
                    "(${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U) " +
                    "delta=${"%.2f".format(ctx.deltaToTarget)} slope=${"%.2f".format(ctx.slope)} " +
                    "commitFraction=${"%.2f".format(commitFraction)}\n"
            )
        }

        // ── Plateau-houden top-up (18/10/2026) — zie kdoc bij plateauHoldBoostThisCycle ──
        // Zelfde plek als de SUSTAINED-RISE TOP-UP: erft de downtrend-gate en de absolute cap hieronder.
        // De gewone dosis telt mee in de ruimte, dus dit is geen dubbele dosis.
        if (!sustainedRiseResult.fired &&
            plateauHoldBoostThisCycle > 0.05 &&
            ctx.iobRatio < HIGH_PLATEAU_MAX_IOB_RATIO
        ) {
            val holdRiseFrac = smooth01((ctx.recentDelta5m - 0.10) / 0.30)
            val holdTargetIob = plateauHoldPeakIob *
                (HOLD_TARGET_BASE_FRAC + HOLD_TARGET_RISE_EXTRA_FRAC * holdRiseFrac)
            val holdRoom = holdTargetIob - ctx.input.currentIOB - commandedDose
            if (holdRoom > 0.0) {
                val holdDose = plateauHoldBoostThisCycle * minOf(holdRoom, HOLD_MAX_STEP_U)
                if (holdDose >= 0.05) {
                    val voorHold = commandedDose
                    commandedDose += holdDose
                    status.append(
                        "PLATEAU-HOUDEN TOP-UP: +${"%.2f".format(holdDose)}U " +
                            "(${"%.2f".format(voorHold)}→${"%.2f".format(commandedDose)}U) " +
                            "IOB ${"%.2f".format(ctx.input.currentIOB)} doel ${"%.2f".format(holdTargetIob)} " +
                            "gewicht=${"%.2f".format(plateauHoldBoostThisCycle)}\n"
                    )
                }
            }
        }

        // ── Tekort-minimum (v147, 19/10/2026) ──
        // Als de BG ver boven target nog stijgt en het model nog duidelijk meer insuline wil dan er
        // actief is (energyTotal - IOB), dan is de minimale dosis niet 0,15 U maar een deel van dat tekort.
        // Alleen een ondergrens: een grotere gewone dosis blijft zoals hij is. Niet bij een rem, hypo,
        // lockout of piek-onderdrukking. Erft de downtrend-gate en de absolute cap hieronder.
        // 24 dagen log: +0,5 U per dag, piek 10,8 -> 10,0, minuten boven 10 van 45 naar 27.
        if (mealSignal.state == MealState.CONFIRMED &&
            !postHypoBrakeActive && !logRow.hypoActive && !postPeak.lockout &&
            !suppressForPeak && postPeak.peakBrake.reason == "NONE" &&
            ctx.input.bgNow >= ctx.input.targetBG + SHORTFALL_MIN_ABOVE_TARGET &&
            ctx.input.bgNow <= SHORTFALL_MAX_BG &&
            ctx.recentDelta5m >= SHORTFALL_MIN_DELTA5M &&
            ctx.iobRatio <= SHORTFALL_MAX_IOB_RATIO
        ) {
            val shortfallU = (energyTotal - ctx.input.currentIOB).coerceAtLeast(0.0)
            val shortfallDose = (SHORTFALL_DOSE_FRAC * shortfallU)
                .coerceIn(SHORTFALL_DOSE_MIN_U, SHORTFALL_DOSE_MAX_U)
            if (commandedDose < shortfallDose) {
                val voorTekort = commandedDose
                commandedDose = shortfallDose
                status.append(
                    "TEKORT-MINIMUM (v147): ${"%.2f".format(voorTekort)}→${"%.2f".format(commandedDose)}U " +
                        "(energie ${"%.2f".format(energyTotal)} - IOB ${"%.2f".format(ctx.input.currentIOB)} = " +
                        "${"%.2f".format(shortfallU)}U tekort)\n"
                )
            }
        }
        return commandedDose
    }

    /**
     * Settles the preset portion of this cycle: how much of the requested extra insulin was really left in the
     * dose, and writes the override log lines. Reads the dose, does not change it.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun settleTempOverridePortion(
        now: DateTime,
        status: StringBuilder,
        commandedDose: Double,
        overridePositive: Boolean,
        overrideBrakeSeverity: Double,
        overrideGateWeight: Double,
        portionRequestBeforeDose: Double,
        portionRequestAmount: Double,
        portionRequestId: Int?,
        ovrBrakePortionCutU: Double
    ) {
        if (overridePositive && (overrideBrakeSeverity > 0.01 || overrideGateWeight > 0.01)) {
            OverrideBrakeScale.addEvent(
                context,
                OverrideBrakeScale.Event(now.millis, overrideBrakeSeverity, ovrBrakePortionCutU, overrideGateWeight)
            )
        }
        var portionDeliveredThisCycle = 0.0
        val settlePortionId = portionRequestId
        if (settlePortionId != null) {
            val rawDelta = commandedDose - portionRequestBeforeDose
            portionDeliveredThisCycle = if (portionRequestAmount >= 0.0)
                rawDelta.coerceIn(0.0, portionRequestAmount)
            else
                rawDelta.coerceIn(portionRequestAmount, 0.0)
            FclTempOverrideSettings.applyPortionDelivery(context, settlePortionId, portionDeliveredThisCycle, now.millis)
            // Telt mee voor de factor-afbouw (terugbetaling): alleen positieve porties.
            if (portionDeliveredThisCycle > 0.0) ovrPortionDeliveredU += portionDeliveredThisCycle
            if (kotlin.math.abs(portionDeliveredThisCycle - portionRequestAmount) > 0.001) {
                status.append(
                    "PRESET PORTIE AFREKENING: ${"%.2f".format(portionDeliveredThisCycle)}U geleverd van " +
                        "${"%+.2f".format(portionRequestAmount)}U aangevraagd — restant blijft openstaan\n"
                )
            }
        }

        // 17/12/2026: charge the extra insulin of the strength to the pool. Only the part that is still in the dose
        // after the safety steps counts.
        if (ovrMulSurplusThisCycle > 0.0 && ovrMulDoseAfterThisCycle > 0.0) {
            val keptPart = (commandedDose / ovrMulDoseAfterThisCycle).coerceIn(0.0, 1.0)
            FclTempOverrideSettings.chargePool(context, ovrMulSurplusThisCycle * keptPart)
        }

        // Diagnostiek (11/09/2026, +portion/+pending/+preset 24/09/2026, herzien
        // ronde 3): pas hier — ná de afrekening hierboven — is bekend hoeveel
        // er DIT cyclus écht is afgeleverd, dus de logTempOverride()-aanroep
        // staat bewust hier en niet bij de andere 4 *ThisCycle-velden
        // verderop in deze functie — zie kdoc bij die velden.
        tempOverridePortionAmountThisCycle = portionDeliveredThisCycle
        tempOverridePendingExtraThisCycle = FclTempOverrideSettings.activePortionsSnapshot(context)
            .sumOf { it.remainingU }
        tempOverridePresetNameThisCycle = FclTempOverrideSettings.activePresetName(context)
        cycleLogRepository.logTempOverride(
            active = tempOverrideActiveThisCycle,
            targetPct = tempOverrideTargetPctThisCycle,
            effectiveMul = tempOverrideEffectiveMulThisCycle,
            remainingMinutes = tempOverrideRemainingMinThisCycle,
            timestampMs = now.millis,
            portionAmountU = tempOverridePortionAmountThisCycle,
            pendingExtraU = tempOverridePendingExtraThisCycle,
            presetName = tempOverridePresetNameThisCycle
        )
    }

    /**
     * Final safety gates, the last line of defence before delivery: down-trend gate, absolute safety cap,
     * frozen BG guard and restart block.
     * Returns the new dose. Fills [portion] when a portion is added here.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyFinalSafetyGates(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        downGate: DowntrendGate,
        downtrendPassStrength: Double,
        softHoldPass: Double,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double,
        portion: PortionState
    ): Double {
        var commandedDose = doseIn
        if (downGate.locked && mealSignal.state == MealState.NONE) {
            // 9/11/2026: no longer a hard 0. A part of the dose passes when the BG is still well above target, the
            // fall is mild and the IOB is low (see DowntrendPass). Close to target or with a steep fall it is still 0.
            val downtrendPass = DowntrendPass.weight(ctx.deltaToTarget, ctx.recentSlope, ctx.iobRatio, downtrendPassStrength)
            if (downtrendPass > 0.001 && commandedDose > 0.0) {
                val beforeDowntrend = commandedDose
                commandedDose *= downtrendPass
                doseCutTrace.mark("DOWNTREND_GATE", commandedDose)
                DowntrendPassLog.addEvent(context, DowntrendPassLog.Event(now.millis, commandedDose))
                status.append(
                    "DOWNTREND LOCKED (no-meal): ${"%.2f".format(beforeDowntrend)}→${"%.2f".format(commandedDose)}U " +
                        "(doorlaat ${"%.0f".format(downtrendPass * 100)}%)\n"
                )
            } else {
                status.append("DOWNTREND LOCKED (no-meal): commandedDose forced to 0\n")
                commandedDose = 0.0
                doseCutTrace.mark("DOWNTREND_GATE", commandedDose)
                earlyConfirmDone = false
            }
        } else if (softHoldPass < 1.0 && commandedDose > 0.0) {
            // SHORT-TERM DIP or LONG-SLOPE BLOCK that no longer stops the cycle (see softHoldPass above).
            val beforeHold = commandedDose
            commandedDose *= softHoldPass
            doseCutTrace.mark("DOWNTREND_SOFT_HOLD", commandedDose)
            DowntrendPassLog.addEvent(context, DowntrendPassLog.Event(now.millis, commandedDose))
            status.append(
                "DAAL-STOP GEDEMPT: ${"%.2f".format(beforeHold)}→${"%.2f".format(commandedDose)}U " +
                    "(doorlaat ${"%.0f".format(softHoldPass * 100)}%)\n"
            )
        }

        doseCutTrace.mark("DOWNTREND_PASS_END", commandedDose)
        // ─────────────────────────────────────────────



        // ── Absolute veiligheidsvangrail (22/07/2026) ──────────────────
        // Pure laatste-linie-check, vlak vóór executeDelivery — geen van de
        // vele mechanismen hierboven zou dit ooit mogen laten gebeuren (er zit
        // al een aparte, eerdere absoluteUcap=maxSMB*1.5 op een specifiek
        // deelpad), maar mocht een combinatie van mechanismen toch een te hoge
        // waarde laten doorglippen, is dit de allerlaatste stop vóórdat er
        // daadwerkelijk insuline wordt afgegeven. Loggen bij ingrijpen — als dit
        // ooit afgaat, is dat zelf het signaal dat er elders een bug zit.
        // 06/10/2026 (de gebruiker): de override-portie komt BOVENOP de gewone dosis en mag niet door deze
        // grens worden geknepen; de grens geldt dus voor de basisdosis alleen.
        // 29/12/2026 (de gebruiker): van 1,5 naar 1,25. AANLEIDING: een tester kreeg op 26/12 om 20:25 in een keer
        // 6,87 U, op maaltijdminuut 104. Nagerekend over zeven dagen van beide gebruikers bleek deze grens de ENIGE
        // die de omvang van een losse dosis begrenst -- de 10-minuten-burstcap grijpt alleen in als het budget al
        // helemaal op is, niet op de grootte van een dosis, en die stond daar nog bijna vol (0,20 U van 5,10 gebruikt).
        // GEMETEN op hun eigen logs, met de portie per cyclus erbij: op 1,25 wordt die dosis ongeveer 5,5 U en kost de
        // grens de tester 1,63 U in een week over 3 cycli; op 1,0 zou het 4,35 U over 4 cycli zijn, wat te veel is voor
        // een laatste linie. Bij de ontwikkelaar verandert er niets, op geen enkele stand tot 0,75 aan toe: zijn
        // grootste dosis in die week was 4,37 U.
        val absoluteVeiligheidsCap = config.maxSMB * 1.25 +
            (if (portion.id != null && portion.amount > 0.0) portion.amount else 0.0)
        if (commandedDose > absoluteVeiligheidsCap) {
            status.append(
                "⚠️ VEILIGHEIDSVANGRAIL: commandedDose ${"%.2f".format(commandedDose)}U " +
                    "overschreed maxSMB×1,5 (${"%.2f".format(absoluteVeiligheidsCap)}U) — " +
                    "afgekapt. Dit zou nooit mogen gebeuren; graag dit incident melden.\n"
            )
            commandedDose = absoluteVeiligheidsCap
            doseCutTrace.mark("ABSOLUTE_SAFETY_CAP", commandedDose)
        }

        // ── Bevroren-BG-invoer-bewaking (05/10/2026) — zie kdoc bij FROZEN_BG_MIN_ABS_DELTA5M ──
        run {
            val prevBg = frozenBgPrevBgNow
            val sameAsPrev = prevBg != null && kotlin.math.abs(ctx.input.bgNow - prevBg) <= FROZEN_BG_SAME_EPS
            frozenBgStreak =
                if (sameAsPrev && kotlin.math.abs(ctx.recentDelta5m) >= FROZEN_BG_MIN_ABS_DELTA5M) frozenBgStreak + 1 else 0
            frozenBgPrevBgNow = ctx.input.bgNow
            if (frozenBgStreak >= FROZEN_BG_MIN_STREAK && commandedDose > 0.0) {
                status.append(
                    "🧊 BEVROREN BG-INVOER: bg ${"%.1f".format(ctx.input.bgNow)} al ${frozenBgStreak + 1} cycli identiek terwijl " +
                        "recentDelta5m=${"%.2f".format(ctx.recentDelta5m)} beweging meldt — commandedDose " +
                        "(${"%.2f".format(commandedDose)}U) geblokkeerd tot de BG weer verandert\n"
                )
                commandedDose = 0.0
                doseCutTrace.mark("FROZEN_BG", commandedDose)
            }
        }

        // ── Herstart-blokkade, optie 2 (29/07/2026) ────────────────────
        // Zie de uitgebreide kdoc bij hadOngoingEpisodeAtRestart (bij de
        // episodePeakCommitU-declaratie hierboven) voor de volledige aanleiding
        // (18:53-incident) en de afweging tussen optie 1 (reken met de
        // herstart — nu opgelost door alsnog ALLE taper-/geheugen-state te
        // persisteren, zie de fixes bij episodeBoostBudgetU/episodeHypoDebtU/
        // lastKnownLateDecayMul/recentFrontloadDoseU/recentEpisodeCommits
        // hierboven) en optie 2 (blunt, 100% veilig tegen hypo's: blokkeer de
        // eerste commit na een herstart per definitie). de gebruikers instructie:
        // "Bouw maar 1 en 2 samen" — dus dit blok is een EXTRA, onvoorwaardelijke
        // vangrail bovenop de nu-complete persistentie, niet een vervanging
        // ervoor. Bewust helemaal aan het eind, na de generieke
        // absoluteVeiligheidsCap-check hierboven en vlak vóór executeDelivery:
        // niets muteert commandedDose meer tussen dit punt en de daadwerkelijke
        // afgifte.
        //
        // Vuurt UITSLUITEND op de allereerste cyclus na een (her)start van dit
        // object (isFirstCycleSinceInit) ÉN alleen als die herstart middenin
        // een al lopende episode bleek te zitten (hadOngoingEpisodeAtRestart,
        // momentopname bij constructie — dus vóór dit object ooit iets kon
        // resetten). Een herstart tussen twee maaltijden door (geen lopende
        // episode) wordt dus NIET geraakt — daar is een blokkade niet nodig en
        // zou hij alleen een terechte eerste dosis van een nieuwe maaltijd
        // vertragen.
        if (isFirstCycleSinceInit && hadOngoingEpisodeAtRestart && commandedDose > 0.0) {
            status.append(
                "🛑 HERSTART-BLOKKADE: eerste cyclus na app-herstart, midden in een " +
                    "lopende episode (episodeCommitCount=$episodeCommitCount, " +
                    "episodePeakCommitU=${"%.2f".format(episodePeakCommitU)}U) — " +
                    "commandedDose (${"%.2f".format(commandedDose)}U) geblokkeerd deze " +
                    "cyclus, ongeacht de formule hierboven. Vanaf de volgende cyclus " +
                    "gelden de (nu herstelde) taper-remmen weer normaal.\n"
            )
            commandedDose = 0.0
            doseCutTrace.mark("RESTART_BLOCK", commandedDose)
        }
        return commandedDose
    }

    /**
     * Early dose at a confirmed rise (adds insulin earlier, not more over the meal) and the recovery buffer after a
     * near-hypo (only lowers). Returns the new dose.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyEarlyFrontloadAndReboundBuffer(
        ctx: FCLvNextContext,
        input: FCLvNextInput,
        mealSignal: MealSignal,
        postPeak: PostPeakSummary,
        accessLevel: DoseAccessLevel,
        finalDose: Double,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        doseIn: Double
    ): Double {
        var commandedDose = doseIn
        if (mealSignal.state == MealState.NONE) episodeFrontloadExtraU = 0.0
        if (commandedDose > 0.0 &&
            mealSignal.state == MealState.CONFIRMED &&
            vroegeStijgingBevestigdThisCycle &&
            episodePeakCommitU == 0.0 &&                       // nog vóór de eerste echte (grote) commit
            accessLevel == DoseAccessLevel.NORMAL &&
            postPeak.suppressReason == "NONE" &&
            !postHypoBrakeActive && !logRow.hypoActive
        ) {
            // Dynamische grenzen: het zwakste van vijf gewichten (0..1) bepaalt hoeveel meegaat.
            val frontloadWeight = minOf(
                smoothRamp(ctx.recentDelta5m, FRONTLOAD_DELTA5M_FROM, FRONTLOAD_DELTA5M_TO),
                smoothRamp(ctx.iobRatio, FRONTLOAD_IOB_RATIO_FROM, FRONTLOAD_IOB_RATIO_TO),
                smoothRamp(projectedMinNoInsulinThisCycle, FRONTLOAD_PROJ_MIN_FROM, FRONTLOAD_PROJ_MIN_TO),
                smoothRamp(ctx.input.bgNow, FRONTLOAD_BG_FROM, FRONTLOAD_BG_TO),
                smoothRamp(ctx.deltaToTarget, FRONTLOAD_ABOVE_TARGET_FROM, FRONTLOAD_ABOVE_TARGET_TO)
            )
            if (frontloadWeight >= FRONTLOAD_MIN_WEIGHT) {
                val wanted = minOf(finalDose * FRONTLOAD_FRACTION * frontloadWeight, FRONTLOAD_MAX_PER_CYCLE_U)
                val room = (FRONTLOAD_MAX_EXTRA_PER_EPISODE_U - episodeFrontloadExtraU).coerceAtLeast(0.0)
                val extra = minOf(wanted - commandedDose, room)
                if (extra > 0.05) {
                    val beforeFrontload = commandedDose
                    commandedDose += extra
                    episodeFrontloadExtraU += extra
                    status.append(
                        "VROEGE DOSIS: ${"%.2f".format(beforeFrontload)}→${"%.2f".format(commandedDose)}U " +
                            "(gewicht=${"%.2f".format(frontloadWeight)}, finalDose=${"%.2f".format(finalDose)}, " +
                            "rΔ5m=${"%.2f".format(ctx.recentDelta5m)}, iobR=${"%.2f".format(ctx.iobRatio)}, " +
                            "extra deze episode=${"%.2f".format(episodeFrontloadExtraU)}/" +
                            "${"%.1f".format(FRONTLOAD_MAX_EXTRA_PER_EPISODE_U)}U)\n"
                    )
                }
            }
        }
        doseCutTrace.mark("EARLY_FRONTLOAD", commandedDose)

        // ─────────────────────────────────────────────
        // 🛟 HERSTEL-BUFFER NA BIJNA-HYPO (12/10/2026)
        // ─────────────────────────────────────────────
        // Zie kdoc bij REBOUND_*. Staat na de vroege-dosis regel, zodat de buffer ook die
        // extra eenheden begrenst, en vóór de IOB hard cap (die blijft van kracht).
        // Alleen de dosis wordt kleiner, nooit groter. Het ingehouden deel komt later alsnog
        // als de stijging doorzet, want de loop rekent elke cyclus opnieuw.
        run {
            val refMs = ctx.input.bgHistory.maxOfOrNull { it.first.millis } ?: return@run
            while (reboundDoseLog.isNotEmpty() && refMs - reboundDoseLog.first().first > REBOUND_WINDOW_MIN * 60_000L) {
                reboundDoseLog.removeFirst()
            }
            if (commandedDose <= 0.0) return@run
            val lowestPoint = ctx.input.bgHistory
                .filter { refMs - it.first.millis <= REBOUND_LOOKBACK_MIN * 60_000L }
                .minByOrNull { it.second } ?: return@run
            val lowestBg = lowestPoint.second
            val lowestAgeMin = (refMs - lowestPoint.first.millis) / 60_000.0
            val severity = smoothRamp(lowestBg, REBOUND_SEVERITY_BG_FROM, REBOUND_SEVERITY_BG_TO) *
                smoothRamp(lowestAgeMin, REBOUND_AGE_FADE_FROM_MIN, REBOUND_AGE_FADE_TO_MIN)
            if (severity < REBOUND_MIN_SEVERITY || input.effectiveISF <= 0.0) return@run
            val riseFrac = smooth01((ctx.input.bgNow - lowestBg) / REBOUND_RISE_FULL_MMOL)
            val bufferMmol = lerp(REBOUND_BUFFER_MMOL_NONE, REBOUND_BUFFER_MMOL_DEEP, severity)
            val bufferU = bufferMmol / input.effectiveISF * (1.0 + REBOUND_RISE_GROWTH * riseFrac)
            val alreadyGivenU = reboundDoseLog.sumOf { it.second }
            val remainingU = (bufferU - alreadyGivenU).coerceAtLeast(0.0)
            if (commandedDose > remainingU) {
                val beforeBuffer = commandedDose
                commandedDose = remainingU
                status.append(
                    "HERSTEL-BUFFER: ${"%.2f".format(beforeBuffer)}→${"%.2f".format(commandedDose)}U " +
                        "(laagste BG ${REBOUND_LOOKBACK_MIN}m=${"%.1f".format(lowestBg)}, ernst=${"%.2f".format(severity)}, " +
                        "stijging=${"%.2f".format(riseFrac)}, buffer=${"%.1f".format(bufferU)}U, " +
                        "al gegeven=${"%.1f".format(alreadyGivenU)}U)\n"
                )
                doseCutTrace.mark("REBOUND_BUFFER", commandedDose)
            }
        }
        return commandedDose
    }

    /**
     * A rise that gets no insulin. See [RiseWithoutDose] for the why and for the whole safety story.
     *
     * Called from [getAdvice] AFTER every brake and BEFORE [applyIobHardCap], so the IOB hard cap, the peak approach
     * taper and the afterload guard still run over whatever this adds.
     */
    private fun applyRiseWithoutDose(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        now: DateTime,
        status: StringBuilder,
        doseIn: Double,
        hypoActive: Boolean
    ): Double {
        val elapsed = if (riseWithoutDoseLastSeenMs <= 0L) 5.0 else (now.millis - riseWithoutDoseLastSeenMs) / 60_000.0
        riseWithoutDoseLastSeenMs = now.millis
        val d5 = rawBgRise(ctx, 5)
        val d10 = rawBgRise(ctx, 10)
        val d15 = rawBgRise(ctx, 15)
        val riseW = RiseWithoutDose.riseWeight(d5, d10, d15)
        val shortfallW = RiseWithoutDose.shortfallWeight(doseIn, d5, config.maxSMB)
        // The counter keeps running in every cycle, also in the ones where the card gives nothing.
        riseWithoutDoseMinutes = RiseWithoutDose.nextMinutes(riseWithoutDoseMinutes, riseW, shortfallW, elapsed)
        val slider = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.RISE_WITHOUT_DOSE)
        if (slider <= 0.0 || doseIn < 0.0) return doseIn
        // Never in a cycle where a safety layer cut or the hypo check is on.
        val safetyCutU = doseCutTrace.cutBy(RiseWithoutDose.SAFETY_LAYERS) + (if (hypoActive) 1.0 else 0.0)
        if (safetyCutU > 0.005) return doseIn
        while (riseWithoutDoseReleases.isNotEmpty() &&
            now.millis - riseWithoutDoseReleases.first().tsMs > NightPlateau.BUDGET_WINDOW_MIN * 60_000L
        ) {
            riseWithoutDoseReleases.removeFirst()
        }
        val budgetLeftU =
            (RiseWithoutDose.budgetU(config.maxSMB) - riseWithoutDoseReleases.sumOf { it.releasedU }).coerceAtLeast(0.0)
        // Max SMB is capped earlier in the cycle, so this card has to respect it itself.
        val roomU = (config.maxSMB - doseIn).coerceAtLeast(0.0)
        val weight = RiseWithoutDose.weight(riseWithoutDoseMinutes, riseW, shortfallW)
        val extraU = RiseWithoutDose.doseU(slider, config.maxSMB, riseWithoutDoseMinutes, riseW, shortfallW)
            .coerceAtMost(budgetLeftU)
            .coerceAtMost(roomU)
        if (extraU < RiseWithoutDose.MIN_STORE_U) return doseIn
        riseWithoutDoseReleases.addLast(HangRelease(now.millis, extraU))
        val newDose = doseIn + extraU
        status.append(
            ("STIJGING ZONDER DOSERING: +%.2fU (%.2f->%.2fU, weging %.2f, %dm stijgend zonder insuline, " +
                "delta5 %.2f, delta10 %.2f, delta15 %.2f, budget over %.2fU)\n")
                .format(
                    extraU, doseIn, newDose, weight, riseWithoutDoseMinutes.toInt(),
                    d5, d10, d15, budgetLeftU
                )
        )
        doseCutTrace.mark("RISE_WITHOUT_DOSE", newDose)
        try {
            RiseWithoutDose.addEvent(
                context, RiseWithoutDose.Event(now.millis, weight, extraU, riseWithoutDoseMinutes)
            )
        } catch (_: Exception) {
        }
        return newDose
    }

    /**
     * The raw rise over the last [minutes] minutes in mmol, straight from the BG history. Not a fit, so it lags
     * nothing; see the KDoc of [RiseWithoutDose]. Returns 0 when there is no reading that far back.
     */
    private fun rawBgRise(ctx: FCLvNextContext, minutes: Int): Double {
        val history = ctx.input.bgHistory
        if (history.isEmpty()) return 0.0
        val newest = history.maxByOrNull { it.first.millis } ?: return 0.0
        val wantedMs = newest.first.millis - minutes * 60_000L
        val older = history
            .filter { it.first.millis <= wantedMs + 150_000L && it.first.millis >= wantedMs - 150_000L }
            .minByOrNull { abs(it.first.millis - wantedMs) } ?: return 0.0
        return newest.second - older.second
    }

    /**
     * Taper on the insulin really delivered in the last minutes. See [RecentDeliveryTaper] for the why.
     *
     * Called from [getAdvice] after every other brake and before [applyIobHardCap]. Only lowers the dose.
     */
    private fun applyRecentDeliveryTaper(
        config: FCLvNextConfig,
        now: DateTime,
        status: StringBuilder,
        doseIn: Double
    ): Double {
        if (doseIn <= 0.0) return doseIn
        val windowMs = (RecentDeliveryTaper.WINDOW_MIN * 60_000.0).toLong()
        while (recentDoseLog.isNotEmpty() && now.millis - recentDoseLog.first().first > windowMs) {
            recentDoseLog.removeFirst()
        }
        val recentU = recentDoseLog.sumOf { it.second }
        val factor = RecentDeliveryTaper.factor(recentU, config.maxSMB)
        if (factor >= 0.999) return doseIn
        val newDose = doseIn * factor
        status.append(
            "RECENTE-AFLEVERING REM: x%.2f (%.2f->%.2fU, laatste %dm %.2fU = %.2f x maxSMB)\n"
                .format(factor, doseIn, newDose, RecentDeliveryTaper.WINDOW_MIN.toInt(), recentU,
                        RecentDeliveryTaper.ratio(recentU, config.maxSMB))
        )
        doseCutTrace.mark("RECENT_DELIVERY_TAPER", newDose)
        return newDose
    }

    /**
     * IOB hard cap with a dynamic overshoot, then the peak approach taper. Only lowers the dose. Returns the new dose.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyIobHardCap(
        ctx: FCLvNextContext,
        input: FCLvNextInput,
        postPeak: PostPeakSummary,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        doseIn: Double
    ): Double {
        var commandedDose = doseIn
        if (commandedDose > 0.0) {

            // Dynamische overshoot: 0..10% op basis van smoothed trend
            val iobOvershootFactor =
                computeIobOvershootFactor(
                    smoothedSlope = ctx.slope,
                    deltaToTarget = ctx.deltaToTarget,
                    maxOvershootPct = 0.10      // later eventueel preference
                )
            logRow.iobOvershootFactor = iobOvershootFactor

            val before = commandedDose

            commandedDose =
                clampDoseByIob(
                    commandedDose = commandedDose,
                    currentIob = input.currentIOB,
                    maxIob = input.maxIOB,
                    overshootFactor = iobOvershootFactor
                )
            doseCutTrace.mark("IOB_HARD_CAP", commandedDose)

// ✅ GECONSOLIDEERD (30/06/2026): piek-nadering taper via postPeak.peakBrake
            // i.p.v. eigen losse conditie (was: ctx.slope in -0.10..0.50, te laat
            // bij hoge IOB — zie computePeakBrake() voor de volledige toelichting).
            // HERZIEN (19/09/2026, de gebruiker): hardBrake is hersteld als
            // daadwerkelijke lockout (zie evaluatePostPeak()) — bij hardBrake=true
            // is commandedDose op dit punt dus al 0 en doet deze softBrakeFactor-
            // toepassing niets meer (0×factor=0). Deze taper is nu alleen nog
            // relevant voor de MILDERE regio waar hardBrake niet aansloeg.
            if (commandedDose > 0.0) {
                val peakApproachFactor: Double = postPeak.peakBrake.softBrakeFactor

                logRow.peakApproachFactor = peakApproachFactor
                if (peakApproachFactor < 1.0 - 1e-9) {
                    val headroom = (input.maxIOB - input.currentIOB).coerceAtLeast(0.0)
                    val reducedHeadroom = headroom * peakApproachFactor
                    val beforeTaper = commandedDose
                    commandedDose = minOf(commandedDose, reducedHeadroom)
                    doseCutTrace.mark("PEAK_APPROACH_TAPER", commandedDose)
                    if (commandedDose < beforeTaper - 1e-9) {
                        status.append(
                            "PEAK-APPROACH TAPER: iobR=${"%.2f".format(ctx.iobRatio)} " +
                                "severity=${"%.2f".format(postPeak.peakBrake.severity)} " +
                                "factor=${"%.2f".format(peakApproachFactor)} " +
                                "→ dose ${"%.2f".format(beforeTaper)}→${"%.2f".format(commandedDose)}U\n"
                        )
                    }
                }
            }

            if (commandedDose < before - 1e-9) {
                logRow.guardIobLimited = true
                status.append(
                    "IOB CLAMP: dose ${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U " +
                        "(iob=${"%.2f".format(input.currentIOB)} " +
                        "max=${"%.2f".format(input.maxIOB)} " +
                        "×${"%.2f".format(iobOvershootFactor)})\n"
                )
            }
        }
        return commandedDose
    }

    /**
     * Late and peak guards: late bolus block, burst cap, universal taper clamp, night plateau and post-commit ceiling.
     * Only lowers the dose. Returns the new dose and the (maybe blended) late decay multiplier.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyLateAndPeakGuards(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        postPeak: PostPeakSummary,
        zoneEnum: BgZone,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double,
        commandedDoseIsFromCommit: Boolean,
        lateDecayMulIn: Double,
        topPlateauConfirmed: Boolean
    ): LateGuardsResult {
        var commandedDose = doseIn
        var lateDecayMul = lateDecayMulIn
        val lateBolus = computeLateBolusBlock(
            ctx = ctx,
            peak = peak,
            mealSignal = mealSignal,
            postPeak = postPeak,
            topPlateauConfirmed = topPlateauConfirmed,

            config = config
        )

        if (lateBolus.block && commandedDose > 0.0) {

            status.append(lateBolus.reason + " → stash & commandedDose=0\n")

            // stash i.p.v. deliver (zelfde reserve-mechanisme dat je al hebt)
            if (lateBolus.stashInstead) {
                reservedInsulinU += commandedDose
                reserveAddedAt = reserveAddedAt ?: now
                reserveCause = ReserveCause.POST_PEAK_TOP
                reserveActionThisCycle = "STASH"
                reserveDeltaThisCycle += commandedDose

                status.append(
                    "RESERVE STASH (POST_PEAK_TOP): " +
                        "${"%.2f".format(commandedDose)}U → reserved=${"%.2f".format(reservedInsulinU)}U\n"
                )
            }

            commandedDose = 0.0
            doseCutTrace.mark("LATE_BOLUS_BLOCK", commandedDose)
            earlyConfirmDone = false
            logRow.guardPeakLimited = true
        }

        // 10-min burst cap
        if (commandedDose > 0.0) {

            val delivered10m = deliveredInLastMinutes(now, 10)
            logRow.burstDelivered10m = delivered10m

            // basis cap: max ~1.1×maxSMB per 10m
            // maar iets ruimer als BG echt hoog is (zone HIGH/EXTREME) én we nog niet plateau zijn
            val fastPlateau =
                ctx.recentSlope <= 0.30 && kotlin.math.abs(ctx.recentDelta5m) <= 0.04

            val highRoom = if ((zoneEnum == BgZone.HIGH || zoneEnum == BgZone.EXTREME) && !fastPlateau) 1.45 else 1.10
            var cap10m = highRoom * config.maxSMB

            // Als FCLvNext zelf kort geleden een grote earlyBoost heeft gegeven
            // (stage2/3), dan is die dosis al 'ingepland' en telt hij mee in
            // burst_delivered_10m. Stage3 en de eerste watching commit krijgen
            // daardoor onterecht een reacquire-cap van 0.35U.
            // Fix: verhoog de cap tijdelijk met de earlyBoost-dosis zodat
            // geplande stage-doses gewoon doorgang vinden.
            //
            // GECORRIGEERD 29/12/2026 (de gebruiker) -- de cap werd opgehoogd met de GEPLANDE boost, ook als die
            // insuline nooit is afgegeven. Bij een tester stond op 26/12 om 20:25 de cap daardoor op 10,38 U
            // (basis 1,45 x 3,52 = 5,10 plus 5,28 aan boost) terwijl er in die tien minuten feitelijk 0,20 U was
            // gegeven. De burstbewaking was op dat moment dus precies verdubbeld, en de absolute vangrail
            // (maxSMB x 1,5 plus de override-portie) was de enige die nog ingreep -- die ging ook werkelijk af,
            // en volgens zijn eigen toelichting is dat het signaal dat er hogerop iets mis is.
            // De reden om op te hogen is dat de boost het budget al opeet via delivered10m. Dan kan er ook nooit
            // meer compensatie nodig zijn dan wat er werkelijk van dat budget af is. Vandaar de minimumkeuze:
            // deze regel kan de cap alleen maar verlagen of gelijk houden, nooit verhogen.
            //
            // De twee harde drempels hieronder (10 minuten, 1,0 U) blijven zoals ze zijn. Ze vloeiend maken zou
            // de cap in beide gevallen juist hoger maken, en een beveiliging wordt hier niet verzwakt.
            val minsSinceBoost = lastEarlyBoostAt?.let {
                org.joda.time.Minutes.minutesBetween(it, now).minutes
            } ?: 999
            if (minsSinceBoost <= 10 && lastEarlyBoostDoseU >= 1.0) {
                cap10m += kotlin.math.min(lastEarlyBoostDoseU, delivered10m)
            }

            logRow.burstCap10m = cap10m

            val remaining = (cap10m - delivered10m).coerceAtLeast(0.0)
            logRow.burstRemaining10m = remaining

            // Detecteer hernieuwde duidelijke stijging
            val risingAgain =
                ctx.recentDelta5m >= 0.08 || ctx.recentSlope >= 0.30

            if (remaining <= 0.02) {
                val midOrHigher = (zoneEnum == BgZone.MID || zoneEnum == BgZone.HIGH || zoneEnum == BgZone.EXTREME)
                if (risingAgain && midOrHigher && ctx.deltaToTarget >= 1.0) {

                    // ── DYNAMISCHE REACQUIRE-CAP (03/10/2026, de gebruiker) ──────────
                    // AANLEIDING: Ecko's maaltijd 2/10 20:33 (avondeten mosterdsoep +
                    // broodje ham-kaas) — tussen 19:09-19:18 wilde de commit-engine
                    // zelf 2,04/2,30/0,63U geven (iobRatio nog maar 0,32-0,41, BG
                    // 8,4-9,4, dus geen enkele reden tot terughoudendheid), maar deze
                    // reacquire hield de dosis vast op een hard plafond van 0,35U, los
                    // van hoe sterk de stijging was of hoe ver BG al van target zat.
                    // Dat paste niet bij de rode draad "hoe verder van target, hoe
                    // groter de correctie" die elders (persist-plateau-sterkte,
                    // downtrend-pauzedrempel) al wordt toegepast.
                    // FIX: het plafond loopt nu op van 0,35U (bij een twijfelachtige
                    // stijging) tot 0,80U (bij een duidelijke, aanhoudende stijging
                    // ver boven target) — ALLEEN in de vroege fase van een maaltijd,
                    // vóór de piekrem actief is (!postPeak.suppress) en zolang IOB nog
                    // ruim onder de brandgrens zit (iobRatio<0,55). Dat is precies het
                    // gat dat Ecko's maaltijd blootlegde: de rem had op die momenten
                    // nog niet ingegrepen, dus verruimen hier raakt NIET de latere,
                    // bewust voorzichtige fase (waar de rem al wel aanstaat).
                    // VEILIGHEIDSVANGNET: niet verruimen als de bloedsuiker deze
                    // cyclus zelf al aan het afvlakken/dalen is (ctx.acceleration<=0),
                    // ook als de officiële hypo-vlag nog niet aanslaat — backtest
                    // (Rick, 28/9 08:49) liet zien dat de bestaande hypo-voorspelling
                    // (hypo_projected_bg stond toen op 10,2) een latere crash naar
                    // 3,9 mmol 45 minuten later niet had voorzien.
                    // BACKTEST (volle week, beide gebruikers, CSV's 30/9 en 3/10):
                    // Ecko +6,2U/week verdeeld over 40 momenten (laagste BG binnen
                    // 90min nadien over alle momenten: 5,2 mmol, geen hypo-risico).
                    // Rick +7,1U/week over 33 momenten (laagste BG binnen 90min: 3,9
                    // mmol bij het vangnet-geval hierboven — vandaar het vangnet).
                    // Rick's eigen 26/9 23:34-23:50-crash viel volledig BUITEN deze
                    // verruiming: op die momenten was iobRatio al >=0,55 en/of de rem
                    // al actief, dus dit raakt niet het mechanisme dat zijn jojo
                    // veroorzaakte.
                    val prebrakeLowIob = ctx.iobRatio < 0.55 && !postPeak.suppress
                    val notAlreadyTurning = ctx.acceleration > 0.0
                    val reacquireCeiling = if (prebrakeLowIob && notAlreadyTurning) {
                        val riseStrength = smooth01((ctx.recentSlope - 0.30) / (3.0 - 0.30))
                        val deltaStrength = smooth01((ctx.deltaToTarget - 1.0) / (5.0 - 1.0))
                        0.35 + 0.45 * riseStrength * deltaStrength
                    } else {
                        0.35
                    }

                    // Sta beperkte her-acquire toe ondanks burstcap
                    val reacquire =
                        (0.25 * config.maxSMB)
                            .coerceAtLeast(0.10)
                            .coerceAtMost(reacquireCeiling)

                    val before = commandedDose
                    commandedDose = minOf(commandedDose, reacquire)

                    status.append(
                        "BURSTCAP REACQUIRE: risingAgain → " +
                            "${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U " +
                            "(plafond=${"%.2f".format(reacquireCeiling)})\n"
                    )
                    doseCutTrace.mark("BURST_CAP", commandedDose)

                } else {

                    status.append(
                        "BURSTCAP: delivered10m=${"%.2f".format(delivered10m)}U " +
                            ">= cap10m=${"%.2f".format(cap10m)}U → commandedDose=0\n"
                    )

                    commandedDose = 0.0
                    doseCutTrace.mark("BURST_CAP", commandedDose)
                    earlyConfirmDone = false
                }
            }

        }



        // ── Universele taper-clamp (13/07/2026, de gebruiker; uitgebreid naar unanchored
        // 14/08/2026, de gebruiker) ──────────────────────────────────────────────────
        // Vangt het scenario "grote, late commit vlak op de piek" af, ongeacht
        // via welk pad commandedDose daar terechtkomt (finalDose-fallback of een
        // ongetemperd commit-pad). Werkt op episodePeakCommitU × lateDecayMul —
        // dezelfde afbouwlogica die de commit-branch al gebruikt — zodat de
        // clamp geen nieuw gedrag introduceert, alleen een bestaande grens
        // universeel afdwingt.
        // !commandedDoseIsFromCommit: raakt NOOIT een dosis die de taper-aware
        // commit-branch zelf al bewust heeft vastgesteld (die branch tempert al).
        // !lastBgStijgtNogFors: het escape-ventiel voor een echt nog-doorzettende
        // stijging blijft ongemoeid.
        //
        // AANLEIDING UITBREIDING (14/8 13:53-13:58): deze clamp vereiste tot nu
        // toe episodePeakCommitU>0.0 (verankerd) — precies de zeldzame situatie
        // (zie v55/v56/v57-kdocs elders) die de meeste gewone maaltijden nooit
        // bereiken. Bij een NIET-verankerde episode kwam een grote, late commit
        // op de piek dus alsnog ongeremd door: committedDose was die cyclus al
        // correct afgebouwd naar 0,15U (curveConfirmtOmslag bevestigde de
        // omslag), maar omdat 0,15U onder effectiveMinCommitDose viel werd de
        // commit "skipped" — en commandedDose bleef op de ONGETEMPERDE finalDose-
        // fallback (1,53U) staan, want die skip-tak zet commandedDoseIsFromCommit
        // nooit op true. Twee grote, ongeremde doses vlak op de piek was het
        // gevolg. logRow.commitDoseFinal is deze cyclus al berekend (ongeacht of
        // de drempel werd gehaald) en is exact de taper-aware referentie die hier
        // ontbrak — bevat zelf al alle relevante afbouw (lateDecayMul, omslag-
        // rem, AIGF), dus GEEN nogmaals × lateDecayMul hier (dat zou dubbelop
        // afbouwen). episodeCommitCount>1: de allereerste commit van een episode
        // blijft bewust vrij, zelfde uitzondering als elders (cappedFinalDose's
        // commitNr<=1) — voorkomt dat een vroege, legitieme front-load-impuls
        // hierdoor alsnog wordt afgeknepen voordat de commit-tak zelf goed op
        // gang is.
        // Backtest (27/7-14/8, 4959 unieke cycli): 121 momenten waar dit exact
        // speelde (episode_commit_nr>1, verschil commandedDose-commitDoseFinal
        // >=0,30U), gemiddeld 0,75U te veel per moment, tot 3,24U op één moment,
        // 91,0U bij elkaar over de hele periode. Eerlijkheidshalve: het is geen
        // eenduidig "kleiner is altijd beter" — bij de 12 grootste momenten steeg
        // BG in 6 van de 12 gevallen daarna nog altijd door (tot +4,6 mmol/40min),
        // en daalde in 5 van de 12. Laagste BG binnen 40 min ná zo'n moment over
        // alle 12: 5,3 mmol — geen hypo-risico in geen van de gevallen. Dit is dus
        // met zekerheid een architecturale inconsistentie (bevestigd door de
        // eigen kdoc van de bestaande clamp en het feit dat hij precies voor dit
        // scenario gebouwd is) — geen garantie dat de getemperde waarde altijd de
        // optimale dosis is. Zie "als dit ongewenst gedrag geeft" in de
        // leveringsbeschrijving.
        //
        // BUGFIX (10/09/2026, analyse gebruiker n.a.v. Rick's maaltijd 10-9
        // 11:49): de episodeCommitCount>1-tak hierboven gebruikte tot nu toe
        // logRow.commitDoseFinal — maar logRow wordt ELKE cyclus vers
        // aangemaakt, dus commitDoseFinal staat op 0,00 op elke cyclus waar
        // de commit-tak niet draait (bv. commitCooldown), niet alleen op
        // cycli waar een echte commit naar 0 werd afgebouwd. Gevolg: elke
        // niet-commit-cyclus na de eerste commit kreeg een plafond van
        // exact config.minCommitDose×0,5 = 0,15U, ongeacht wat finalDose
        // zelf berekende. Rick's csv (10/09 12:04-12:59, rijen 678/683/
        // 688/689): commandedDose steeds naar 0,15U geknepen terwijl
        // finalDose 2,86/2,34/0,72/0,70U was — 175 minuten aanhoudende
        // onderdosering tijdens een 6,0→15,2+ mmol-stijging, zonder dat één
        // guard-vlag afging (dit pad zet er geen). Fix: gebruik
        // lastKnownCommitDoseFinalU (zie kdoc bij de declaratie) — hetzelfde
        // "overleeft de cyclus"-patroon als lastKnownLateDecayMul hierboven
        // al had, nu ook hier.
        // Experiment "cover decay": in a cycle without the commit block, lateDecayMul is still the stored old value.
        if (!coverDecayAppliedThisCycle) {
            lateDecayMul = blendCoverDecay(ctx, lateDecayMul, episodeCommitCount + 1, now.millis, status)
        }
        // 18/12/2026, card 9 LATE_POT: less insulin late in a meal. Before the night plateau, the day plateau (card 8) and the
        // Temp Override extra, so those are never cut. The safety layers after this point still act.
        commandedDose = applyLatePot(ctx, input, now, status, commandedDose)
        // Experiment "night plateau" (4/12/2026, see NightPlateau): state per cycle (samples, lock, quality). Not a dose layer
        // by itself. It only lets the ceiling below go up a little, at night, when the BG hangs above target.
        val nightPlateauStrength = NightPlateau.effectiveStrength(
            ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.NIGHT_PLATEAU)
        )
        val nightPlateau = NightPlateau.onCycle(
            context, now.millis, ctx.input.bgNow, ctx.input.targetBG, input.isNight, input.nightTransitionFraction,
            ctx.recentSlope, nightPlateauStrength
        )
        var nightPlateauReleasedU = 0.0
        if (commandedDose > 0.0 && !lastBgStijgtNogFors && !commandedDoseIsFromCommit) {
            val taperCeiling = when {
                episodePeakCommitU > 0.0 ->
                    (episodePeakCommitU * lateDecayMul).coerceAtLeast(config.minCommitDose * 0.5)
                episodeCommitCount > 1 ->
                    lastKnownCommitDoseFinalU.coerceAtLeast(config.minCommitDose * 0.5)
                else -> null
            }
            if (taperCeiling != null && commandedDose > taperCeiling) {
                val before = commandedDose
                commandedDose = NightPlateau.releasedCeiling(
                    taperCeiling, before, nightPlateauStrength, nightPlateau.quality, nightPlateau.weight
                )
                nightPlateauReleasedU = commandedDose - taperCeiling
                status.append(
                    "TAPER CLAMP: ${"%.2f".format(before)}->${"%.2f".format(commandedDose)}U " +
                        "(episodePeakCommitU=${"%.2f".format(episodePeakCommitU)} " +
                        "commitDoseFinal=${"%.2f".format(logRow.commitDoseFinal)} " +
                        "lastKnownCommitDoseFinalU=${"%.2f".format(lastKnownCommitDoseFinalU)} " +
                        "xlateDecayMul=${"%.2f".format(lateDecayMul)})\n"
                )
                if (nightPlateauReleasedU > 0.005) {
                    status.append(
                        "NACHT-PLATEAU: plafond ${"%.2f".format(taperCeiling)}->${"%.2f".format(commandedDose)}U " +
                            "(gewicht ${"%.2f".format(nightPlateau.weight)}, kwaliteit ${"%.2f".format(nightPlateau.quality)})\n"
                    )
                    NightPlateau.recordRelease(context, now.millis)
                }
            }
        }
        doseCutTrace.mark("TAPER_CLAMP", commandedDose)
        // 7/12/2026: the same release for the layers that held the BG at night (persistence hold, peak suppression, trajectory
        // damping). A part of what they cut comes back, never when a safety layer cut in this cycle or the hypo check is active.
        if (nightPlateauStrength > 0.0) {
            // 12/12/2026: every brake has its own weight. The release is never more than the night maximum (maxSMB) in total.
            val plateauCutU = NightPlateau.weightedCut(
                doseCutTrace.cutsSnapshot(), NightPlateau.layerWeights(context), commandedDoseIsFromCommit
            )
            val safetyCutU = doseCutTrace.cutBy(NightPlateau.SAFETY_LAYERS) + (if (logRow.hypoActive) 1.0 else 0.0)
            // Long hang (12/12/2026): the BG stays high for longer than the IOB and the ISF say it should, so more of the cut comes back.
            val hang = nightHang(input, now.millis)
            val hangShare = NightPlateau.hangShare(
                ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.NIGHT_PLATEAU),
                nightPlateau.quality, nightPlateau.weight, hang.factor
            )
            while (hangReleases.isNotEmpty() && now.millis - hangReleases.first().tsMs > NightPlateau.BUDGET_WINDOW_MIN * 60_000L) {
                hangReleases.removeFirst()
            }
            val budgetLeftU = NightPlateau.hangBudgetU(ctx.input.bgNow, ctx.input.targetBG, ctx.input.effectiveISF) -
                hangReleases.sumOf { it.releasedU }
            val release = NightPlateau.extraReleaseWithHang(
                plateauCutU, safetyCutU, nightPlateauStrength, nightPlateau.quality, nightPlateau.weight, hangShare, budgetLeftU
            )
            val room = (config.maxSMB - commandedDose).coerceAtLeast(0.0)
            val extraU = release.totalU.coerceAtMost(room)
            var hangPartThisCycleU = 0.0
            if (extraU > 0.005) {
                val beforeExtra = commandedDose
                commandedDose += extraU
                nightPlateauReleasedU += extraU
                // Of the part that was added, the share of the long hang (the room limit takes from it first).
                val hangPartU = (extraU - release.baseU).coerceIn(0.0, release.hangU)
                hangPartThisCycleU = hangPartU
                if (hangPartU > 0.005) hangReleases.addLast(HangRelease(now.millis, hangPartU))
                status.append(
                    "NACHT-PLATEAU: afgekapt door plateau-lagen ${"%.2f".format(plateauCutU)}U, " +
                        "${"%.2f".format(beforeExtra)}->${"%.2f".format(commandedDose)}U " +
                        "(gewicht ${"%.2f".format(nightPlateau.weight)}, kwaliteit ${"%.2f".format(nightPlateau.quality)})\n"
                )
                if (hangPartU > 0.005) {
                    status.append(
                        "NACHT-HANG: +${"%.2f".format(hangPartU)}U (BG daalt ${"%.1f".format(hang.shortfallMmol)} mmol minder dan " +
                            "IOB en ISF verwachten, factor ${"%.2f".format(hang.factor)}, budget over ${"%.2f".format(budgetLeftU)}U)\n"
                    )
                }
                NightPlateau.recordRelease(context, now.millis)
                doseCutTrace.mark("NIGHT_PLATEAU", commandedDose)
            }
            // Own dose on a long hang (12/12/2026): not a part of a cut but a small part of what the excess BG needs, at most once
            // per NightPlateau.HANG_DOSE_MIN_GAP_MIN minutes. What the release above already gave in this cycle counts as part of it.
            // Never when a safety layer cut in this cycle or the hypo check is active, and always inside the hourly budget
            // and the night maximum. The layers after this point (IOB cap, hypo protection, hard stops) still act on the result.
            val hangDoseWantedU = NightPlateau.hangDose(
                NightPlateau.hangDoseFraction, ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.NIGHT_PLATEAU),
                hang.factor, nightPlateau.weight, ctx.input.bgNow, ctx.input.targetBG, ctx.input.effectiveISF
            )
            if (hangDoseWantedU > 0.005 && safetyCutU <= 0.005 &&
                now.millis - lastHangDoseMs >= NightPlateau.HANG_DOSE_MIN_GAP_MIN * 60_000L
            ) {
                val budgetNowU = budgetLeftU - hangPartThisCycleU
                val roomNowU = (config.maxSMB - commandedDose).coerceAtLeast(0.0)
                val addU = (hangDoseWantedU - hangPartThisCycleU).coerceAtLeast(0.0).coerceAtMost(budgetNowU.coerceAtLeast(0.0))
                    .coerceAtMost(roomNowU)
                if (addU > 0.005) {
                    val beforeDose = commandedDose
                    commandedDose += addU
                    nightPlateauReleasedU += addU
                    hangReleases.addLast(HangRelease(now.millis, addU))
                    lastHangDoseMs = now.millis
                    status.append(
                        "NACHT-HANGDOSIS: +${"%.2f".format(addU)}U (${"%.2f".format(beforeDose)}->${"%.2f".format(commandedDose)}U, " +
                            "wens ${"%.2f".format(hangDoseWantedU)}U, factor ${"%.2f".format(hang.factor)}, " +
                            "budget over ${"%.2f".format(budgetNowU)}U)\n"
                    )
                    NightPlateau.recordRelease(context, now.millis)
                    doseCutTrace.mark("NIGHT_PLATEAU", commandedDose)
                }
            }
        }
        // 17/12/2026, experiment DAY_PLATEAU: by day, a hanging BG gets a part of the dose that the brakes let through once more.
        commandedDose = applyDayPlateau(ctx, config, input, now, status, commandedDose, commandedDoseIsFromCommit, logRow.hypoActive)
        // The CSV columns come from these events (merged at export), so the log row is not touched.
        if (nightPlateauStrength > 0.0 && (nightPlateau.weight > 0.001 || nightPlateau.locked || nightPlateauReleasedU > 0.005)) {
            NightPlateau.addEvent(
                context,
                NightPlateau.Event(now.millis, nightPlateau.weight, nightPlateau.quality, nightPlateauReleasedU, nightPlateau.locked)
            )
        }

        // v151: ceiling for a normal dose right after a commit (see POST_COMMIT_*).
        // The commit cooldown does not stop this path, so a second big dose could follow 4 min later.
        if (commandedDose > 0.0 && !commandedDoseIsFromCommit && postCommitRefU > 0.0) {
            val minsSinceRef = minutesSince(postCommitRefAt, now).toDouble()
            if (minsSinceRef in 0.0..POST_COMMIT_WINDOW_MIN) {
                val ceiling = postCommitRefU * POST_COMMIT_CEIL_FRAC *
                    smooth01(minsSinceRef / POST_COMMIT_WINDOW_MIN)
                val excess = (commandedDose - ceiling).coerceAtLeast(0.0)
                val weight = smoothRamp(commandedDose, POST_COMMIT_DOSE_FROM, POST_COMMIT_DOSE_TO)
                val cut = excess * weight
                if (cut > 0.0) {
                    val before = commandedDose
                    commandedDose -= cut
                    status.append(
                        "POST-COMMIT CEILING: ${"%.2f".format(before)}->${"%.2f".format(commandedDose)}U " +
                            "(ref=${"%.2f".format(postCommitRefU)}U ${minsSinceRef.toInt()}min ago, " +
                            "ceiling=${"%.2f".format(ceiling)}U, weight=${"%.2f".format(weight)})\n"
                    )
                }
            }
        }
        doseCutTrace.mark("POST_COMMIT_CEILING", commandedDose)
        return LateGuardsResult(commandedDose, lateDecayMul)
    }

    /**
     * Final hypo check, post-peak lockout and top guard. Only lowers the dose. Returns the new dose.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyHypoLockoutAndTopGuard(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        postPeak: PostPeakSummary,
        overrideGateWeight: Double,
        topPlateauConfirmed: Boolean,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double
    ): Double {
        var commandedDose = doseIn
        logRow.desiredDosePreGuards = commandedDose

// ─────────────────────────────────────────────
// HARD SAFETY BLOCKS (final gate before delivery)
// ─────────────────────────────────────────────
// Tweede hypo-check alleen nodig als commandedDose na reserve-logica
        // nog groter is dan nul én de eerste check niet al heeft geblokkeerd.
        if (commandedDose > 0.0 && !logRow.hypoActive) {
            val hypoFinal = hypoProtection(
                ctx = ctx,
                plannedDoseU = commandedDose,
                effectiveISF = input.effectiveISF,
                config = config,
                mealSignal = mealSignal,
                overrideRelax = overrideGateWeight
            )
            logRow.hypoActive = hypoFinal.active
            if (hypoFinal.active) {
                // RIGHT-SIZING (17/07/2026) — zelfde aanpak als bij de eerste
                // hypo-check hierboven: alleen het onveilige deel weerhouden i.p.v.
                // alles-of-niets. Geen aparte hypo-debt-boeking hier (dat gebeurt
                // al bij de eerste check verderop in de cyclus).
                val doseBefore = commandedDose
                commandedDose = hypoFinal.maxSafeDoseU.coerceIn(0.0, doseBefore)
                status.append(
                    hypoFinal.reason + " → commandedDose " +
                        "${"%.2f".format(doseBefore)}→${"%.2f".format(commandedDose)}U (right-sized)\n"
                )
                doseCutTrace.mark("HYPO_PROTECTION", commandedDose)
            }
        }

        // 15/08/2026: zie kdoc bij lastHypoActiveAt (declaratie) — beide
        // hypo-checks hierboven hebben nu hun kans gehad, logRow.hypoActive
        // geeft dus de definitieve stand van deze cyclus.
        if (logRow.hypoActive) {
            lastHypoActiveAt = now
        }

        if (postPeak.lockout) {
            status.append("POSTPEAK LOCKOUT → commandedDose=0\n")
            commandedDose = 0.0
            doseCutTrace.mark("POSTPEAK_LOCKOUT", commandedDose)
            earlyConfirmDone = false
            logRow.guardPeakLimited = true
        }

        val topGuard =
            if (topPlateauConfirmed) computeTopGuard(ctx, peak, mealSignal, config)
            else TopGuard(false, 1.0, "TOPGUARD off (not confirmed)")
        logRow.topGuardActive = topGuard.active
        logRow.topGuardCapFactor = topGuard.capFactor
        logRow.topPlateauConfirmed = topPlateauConfirmed
        if (topGuard.active && commandedDose > 0.0) {
            val before = commandedDose
            commandedDose = minOf(commandedDose, config.maxSMB * topGuard.capFactor)
            status.append("${topGuard.reason}: ${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U\n")
            doseCutTrace.mark("TOP_GUARD", commandedDose)
            logRow.guardPeakLimited = true
        }
        return commandedDose
    }

    /**
     * Payback of the new-meal advance (lowers) and the flat-high extra dose (adds). Returns the new dose.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyPaybackAndFlatHighExtra(
        ctx: FCLvNextContext,
        postPeak: PostPeakSummary,
        accessLevel: DoseAccessLevel,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double
    ): Double {
        var commandedDose = doseIn
        run {
            val nowMs = now.millis
            val last = newMealBalanceAt
            if (newMealBalanceU > 0.0 &&
                ((last != null && nowMs - last.millis > NewMealPayback.EXPIRE_MINUTES * 60_000L) || activeMealEpisodeId == -1L)
            ) {
                newMealBalanceU = 0.0
                newMealBalanceAt = null
            }
            var advanceU = 0.0
            var paybackU = 0.0
            if (newMealAdvanceShareThisCycle > NewMealPayback.ADVANCE_SHARE_MIN && commandedDose > 0.0) {
                advanceU = commandedDose * newMealAdvanceShareThisCycle
                newMealBalanceU += advanceU
                newMealBalanceAt = now
            } else if (newMealWeightThisCycle <= NEW_MEAL_MIN_WEIGHT && newMealBalanceU > 0.0 && commandedDose > 0.0) {
                val extra = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.NEWMEAL_PAYBACK)
                val before = commandedDose
                // 30/12/2026 (de gebruiker): hold the payback back while the BG still rises, see NewMealPayback.riseHold.
                // While it is held the balance keeps its clock, so a long rise does not let the advance expire unpaid --
                // this moves WHEN the advance is settled, it does not make the total higher.
                val hold = NewMealPayback.riseHold(ctx.recentDelta5m)
                if (hold > 0.0) newMealBalanceAt = now
                val back = NewMealPayback.payback(before, newMealBalanceU, extra, hold)
                if (back.cutU > 1e-9) {
                    paybackU = back.cutU
                    commandedDose = before - back.cutU
                    newMealBalanceU = back.balanceAfterU
                    status.append(
                        "VOORSCHOT TERUGNEMEN: ${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U " +
                            "(saldo ${"%.2f".format(newMealBalanceU)}U, extra ${"%.0f".format(extra * 100)}%)\n"
                    )
                    doseCutTrace.mark("NEWMEAL_PAYBACK", commandedDose)
                }
            }
            // The CSV columns come from these events (merged at export), so the log row is not touched.
            // 19/12/2026: also log a cycle where only the flat trough is armed. That is how a stretch
            // that armed but never fired becomes visible in the CSV, which is what the minute limits of
            // FlatTrough are tuned on. The weight is only above 0 from FlatTrough.MINUTES_FROM, so this
            // adds tens of rows a day, not one per cycle.
            if (newMealWeightThisCycle > NEW_MEAL_MIN_WEIGHT || advanceU > 0.0 || paybackU > 0.0 ||
                flatTroughWeightThisCycle > 0.0
            ) {
                NewMealPayback.addEvent(
                    context,
                    NewMealPayback.Event(
                        nowMs, newMealWeightThisCycle, advanceU, paybackU, newMealBalanceU,
                        flatTroughWeightThisCycle
                    )
                )
            }
        }

        // ── Vlakke-hoog correctie (4/11/2026) ───────────────────────────────────────────
        // Zie kdoc bij FlatHighCorrection. Kleine extra dosis als de BG vlak ruim boven target blijft
        // en de IOB laag is. Alle gewichten zijn glijdend. Bewust vóór de post-hypo-rem, zodat die
        // de extra dosis ook meeneemt, en niet bij hypo-activiteit of een dicht gaande rem.
        run {
            val flatBlocked = logRow.hypoActive || postPeak.lockout || postPeak.suppress ||
                postPeak.peakBrake.reason != "NONE" || postHypoBrakeActive ||
                accessLevel == DoseAccessLevel.BLOCKED
            val flat = FlatHighCorrection.calculate(
                bg = ctx.input.bgNow,
                target = ctx.input.targetBG,
                slope = ctx.slope,
                iob = ctx.input.currentIOB,
                isf = ctx.input.effectiveISF,
                hypoDebtU = episodeHypoDebtU,
                hypoProjectedMin = logRow.hypoProjectedBg,
                iobRatio = ctx.iobRatio,
                blocked = flatBlocked,
                coverFactor = CoverIsf.factor(ctx.input.bgNow, ctx.input.targetBG)
            )
            if (flat.doseU > 0.005) {
                commandedDose += flat.doseU
                status.append(
                    "VLAKKE-HOOG +${"%.3f".format(flat.doseU)}U (BG ${"%.1f".format(ctx.input.bgNow)} vs target " +
                        "${"%.1f".format(ctx.input.targetBG)}, gewicht ${"%.2f".format(flat.weight)})\n"
                )
                FlatHighCorrection.addEvent(
                    context,
                    FlatHighCorrection.Event(now.millis, flat.doseU, ctx.input.bgNow - ctx.input.targetBG, flat.weight)
                )
            }

            // ── Steady help during a slow rise (experiment, off by default). See kdoc of SlowRiseSupport. ──
            val slowStrength = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.SLOW_RISE)
            if (slowStrength > 0.0) {
                val slow = SlowRiseSupport.calculate(
                    strength = slowStrength,
                    bg = ctx.input.bgNow,
                    target = ctx.input.targetBG,
                    slope = ctx.recentSlope,
                    acceleration = ctx.acceleration,
                    iob = ctx.input.currentIOB,
                    isf = ctx.input.effectiveISF,
                    givenLast90U = recentEpisodeCommits.sumOf { it.second },
                    hypoDebtU = episodeHypoDebtU,
                    hypoProjectedMin = logRow.hypoProjectedBg,
                    iobRatio = ctx.iobRatio,
                    blocked = flatBlocked
                )
                if (slow.doseU > 0.005) {
                    commandedDose += slow.doseU
                    status.append(
                        "TRAGE-STIJGING +${"%.3f".format(slow.doseU)}U (BG ${"%.1f".format(ctx.input.bgNow)}, " +
                            "gewicht ${"%.2f".format(slow.weight)})\n"
                    )
                    SlowRiseSupport.addEvent(context, SlowRiseSupport.Event(now.millis, slow.doseU, slow.weight))
                }
            }
        }
        doseCutTrace.mark("FLAT_SLOW_EXTRA", commandedDose)
        return commandedDose
    }

    /**
     * Post-hypo rebound brake: arms and disarms it, applies it, then the rebound brake. Only lowers the dose.
     * Also works out whether a positive temp override is active and how strong the low-BG brake still is, because the
     * later preset steps need both. Returns the new dose and those two values.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyPostHypoRebound(
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        tempOverrideStatus: FclTempOverrideSettings.Status,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double,
        didCommitThisCycle: Boolean,
        earlyFiredThisCycle: Boolean,
        boostBudgetAddedThisCycle: Double,
        commitIntendedThisCycle: Double
    ): PostHypoResult {
        var commandedDose = doseIn
        val bgSorted = ctx.input.bgHistory.sortedBy { it.first.millis }
        val recentlyLow = bgSorted.takeLast(9).any { it.second <= POST_HYPO_RECENT_LOW_MMOL }
        // v147: laagste BG van het laatste uur, voor de re-arm-stop en het eerder loslaten hieronder.
        val lowestBgLastHour = bgSorted.takeLast(POST_HYPO_LOW_WINDOW_POINTS).minOfOrNull { it.second }
            ?: ctx.input.bgNow
        val riseFromLowestLastHour = (ctx.input.bgNow - lowestBgLastHour).coerceAtLeast(0.0)
        val hypoDebtArm =
            episodeHypoDebtU > 0.01 && ctx.iobRatio >= POST_HYPO_BRAKE_ARM_MIN_IOB_RATIO
        // v147: geen nieuwe aanslag door een lage BG als de BG daar al ver vandaan is gestegen.
        val recentLowArm = recentlyLow && riseFromLowestLastHour < POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW

        // 06/10/2026 (de gebruiker): de rem mag niet meer aanslaan als de BG al ruim boven target zit
        // (zelfde grens als het loslaten, POST_HYPO_BRAKE_DISARM_ABOVE_TARGET). Zonder deze grens liet hij
        // op 19:08 los (BG 10,3) en sloeg hij op 19:13 weer aan (BG 11,2) door de lage BG van 30 min eerder.
        val bgFarAboveTarget =
            ctx.input.bgNow >= ctx.input.targetBG + POST_HYPO_BRAKE_DISARM_ABOVE_TARGET
        // 06/10/2026 (de gebruiker): bij een POSITIEVE override (hogere sterkte of extra porties) weet
        // de gebruiker dat het een grote maaltijd is. Dan slaat de rem niet aan en een lopende rem
        // gaat vroeg los (zie auto-disarm hieronder). hypo-projectie (hypoActive) blijft altijd gelden.
        val overridePositive =
            tempOverrideStatus.active &&
                (tempOverrideStatus.targetPct > 100 || FclTempOverrideSettings.isActiveExtraPositive(context))
        // 5/11/2026 (de gebruiker): de override zet de rem niet meer helemaal uit. Na een diepe, recente lage BG
        // blijft de rem deels gelden: sterkte = ernst van de lage BG (diepte x hoe lang geleden), glijdend.
        // Zonder recente lage BG is de ernst 0 en geldt het oude gedrag (override = geen rem). Zie OverrideBrakeScale.
        val lowestPointInHour = bgSorted.takeLast(POST_HYPO_LOW_WINDOW_POINTS).minWithOrNull(
            compareBy<Pair<DateTime, Double>>({ it.second }, { -it.first.millis })
        )
        val minutesSinceLowest = lowestPointInHour?.let { (now.millis - it.first.millis) / 60_000.0 } ?: Double.MAX_VALUE
        val overrideBrakeSeverity =
            if (overridePositive) OverrideBrakeScale.severity(lowestBgLastHour, minutesSinceLowest, ctx.input.bgNow, ctx.recentDelta5m) else 0.0
        // The card of [BigMealBolus] has no override behind it, so it needs this severity whether or not one is
        // running. The line above keeps its own meaning; this one only feeds the card.
        bigMealPostHypo = OverrideBrakeScale.severity(lowestBgLastHour, minutesSinceLowest, ctx.input.bgNow, ctx.recentDelta5m)
        val overrideBrakeStrength = OverrideBrakeScale.brakeStrength(overridePositive, overrideBrakeSeverity)
        // Volledig losgelaten (oud gedrag) alleen als de override de rem helemaal uit heeft staan.
        val overrideRelaxesBrake = overridePositive && overrideBrakeStrength < 0.001
        if (mealSignal.state == MealState.CONFIRMED && (hypoDebtArm || recentLowArm) &&
            !postHypoBrakeActive && !bgFarAboveTarget && !overrideRelaxesBrake
        ) {
            postHypoBrakeActive = true
            postHypoBrakeBg = ctx.input.bgNow
            postHypoBrakeArmedAt = now
            // 11/09/2026 — zie kdoc bij POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW
            // hierboven: bepaalt welke rise-drempel de vrijgave verderop gebruikt.
            postHypoBrakeArmedByRecentLow = recentLowArm
            // 08/09/2026 — zie kdoc bij POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW
            // hierboven. deliveredInLastMinutes() leest alleen VORIGE cycli
            // (deliveryHistory wordt pas ver verderop in deze cyclus bijgewerkt),
            // dus dit meet zuiver de levering VLAK VOOR het aanslaan.
            val recentAggressionScore = deliveredInLastMinutes(now, 10) + episodeHypoDebtU
            postHypoBrakeRampDamp = 1.0 - smooth01(
                (recentAggressionScore - POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW) /
                    (POST_HYPO_BRAKE_RECENT_AGGRESSION_HIGH - POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW)
            ) * POST_HYPO_BRAKE_RECENT_AGGRESSION_MAX_DAMP
            status.append(
                "POST-HYPO BRAKE AAN (${if (recentLowArm) "recent-LOW" else "hypo-debt"}): " +
                    "episodeHypoDebtU=${"%.2f".format(episodeHypoDebtU)}U, " +
                    "iobRatio=${"%.2f".format(ctx.iobRatio)} bij CONFIRMED stijging " +
                    "(bgNow=${"%.1f".format(ctx.input.bgNow)}) — mogelijk correctie-koolhydraten " +
                    "i.p.v. nieuwe maaltijd (recente-agressie-score=${"%.2f".format(recentAggressionScore)}U, " +
                    "rampDamp=${"%.2f".format(postHypoBrakeRampDamp)})\n"
            )
        }

        // ── Auto-disarm (zie kdoc bij POST_HYPO_BRAKE_DISARM_ABOVE_TARGET/
        // POST_HYPO_BRAKE_MIN_ARMED_MIN/POST_HYPO_BRAKE_FLAT_DISARM_MIN_BG
        // hierboven) ─────────────────────────────────────────────────────
        // Bewust VOOR de RATCHET hieronder: als hier disarmed wordt, telt
        // dit cyclus meteen als normaal (geen clamping meer dit cyclus),
        // i.p.v. pas de volgende cyclus.
        //
        // Twee onafhankelijke ontgrendel-paden (06/09/2026, de gebruiker —
        // zie kdoc bij POST_HYPO_BRAKE_FLAT_DISARM_MIN_BG voor de aanleiding
        // en backtest): het oorspronkelijke pad (ruim boven target) blijft
        // ongewijzigd; het nieuwe pad vangt de vlakke/stijgende gevallen die
        // de target+3-eis anders nooit haalt.
        val disarmAboveTarget =
            ctx.input.bgNow >= ctx.input.targetBG + POST_HYPO_BRAKE_DISARM_ABOVE_TARGET
        val disarmFlatOrRising =
            ctx.input.bgNow >= POST_HYPO_BRAKE_FLAT_DISARM_MIN_BG &&
                ctx.input.bgNow >= postHypoBrakeBg - POST_HYPO_BRAKE_FLAT_DISARM_TOLERANCE
        if (postHypoBrakeActive && !logRow.hypoActive &&
            (overrideRelaxesBrake || minutesSince(postHypoBrakeArmedAt, now) >= POST_HYPO_BRAKE_MIN_ARMED_MIN) &&
            (disarmAboveTarget || disarmFlatOrRising || overrideRelaxesBrake)
        ) {
            val disarmReason =
                if (overrideRelaxesBrake && !disarmAboveTarget && !disarmFlatOrRising)
                    "positieve override actief (bgNow=${"%.1f".format(ctx.input.bgNow)})"
                else if (disarmAboveTarget)
                    "bgNow=${"%.1f".format(ctx.input.bgNow)} (target+" +
                        "${"%.1f".format(POST_HYPO_BRAKE_DISARM_ABOVE_TARGET)} of hoger)"
                else
                    "bgNow=${"%.1f".format(ctx.input.bgNow)} vlak/stijgend t.o.v. " +
                        "aanslag-BG=${"%.1f".format(postHypoBrakeBg)} " +
                        "(>=${"%.1f".format(POST_HYPO_BRAKE_FLAT_DISARM_MIN_BG)}, niet gedaald)"
            status.append(
                "POST-HYPO BRAKE AUTO-DISARM: $disarmReason, " +
                    "${minutesSince(postHypoBrakeArmedAt, now)}m gewapend, geen actieve hypo-projectie " +
                    "dit cyclus → rem los, episodeHypoDebtU gewist\n"
            )
            postHypoBrakeActive = false
            episodeHypoDebtU = 0.0
            postHypoBrakeArmedAt = null
            postHypoBrakeArmedByRecentLow = false
        }

        // GELEIDELIJKE VRIJGAVE (08/09/2026, de gebruiker — vervangt de oude
        // alles-of-niets-ratchet van 25/07/2026, zie kdoc bij
        // POST_HYPO_BRAKE_RECENT_AGGRESSION_LOW hierboven voor de volledige
        // aanleiding en backtest). De oude ratchet gaf ofwel de volle,
        // ofwel slechts smallCorrectionMaxU — met als gevolg dat een
        // aanhoudende stijging soms meerdere cycli achtereen op de bodem
        // bleef hangen en dan in één keer de volledige dosis kreeg, vlak op
        // of na de piek (8/9 12:29-incident). Nu groeit het toegestane
        // aandeel van de berekende dosis vloeiend mee met riseSinceBrake
        // (kwadratisch, verzadigt bij POST_HYPO_BRAKE_CATCHUP_RISE mmol),
        // afgeremd door postHypoBrakeRampDamp (vastgelegd bij het aanslaan,
        // zie hierboven). postHypoBrakeBg ratchet niet meer mee — de curve
        // verzadigt vanzelf naar volledige vrijgave en blijft daar, geen
        // aparte "opnieuw dicht"-stap per vrijgave meer nodig. Zakt de
        // stijging weg (recentSlope onder de drempel) of onder de
        // BG-ondergrens, dan klemt de harde vloer (smallCorrectionMaxU) nog
        // steeds vast, net als voorheen.
        val doseBeforePostHypoBrake = commandedDose
        if (postHypoBrakeActive && commandedDose > 0.0) {
            val riseSinceBrake = (ctx.input.bgNow - postHypoBrakeBg).coerceAtLeast(0.0)
            // 19/09/2026 (de gebruiker) -- zie kdoc bij POST_HYPO_BRAKE_CATCHUP_MIN_BG_CONFIDENT
            // hierboven: de vaste 7,0-vloer zakt continu mee naar
            // POST_HYPO_BRAKE_CATCHUP_MIN_BG_CONFIDENT naarmate sustainedHighSlopeMinutes
            // (hetzelfde, elders al beproefde signaal als bij vroegeStijgingBevestigd)
            // oploopt van VROEGE_STIJGING_SUSTAIN_MIN (15) naar
            // POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MAX (30) minuten aanhoudend bewijs.
            // Bij een kortstondige/onzekere stijging (<15 min) blijft de volledige,
            // voorzichtige 7,0-grens gelden -- ongewijzigd gedrag.
            //
            // HERZIEN (19/09/2026, de gebruiker — code-review v122): sustainedHighSlopeMinutes
            // telt door vanaf het moment dat de slope hoog werd, dus ook tijdens de
            // hypo-rebound zelf, VOORDAT de post-hypo-rem al aansloeg. Bij het brontincident
            // (18/9 18:04) stond de teller bij het wapenen (18:04) al op 22 minuten — grotendeels
            // rebound-momentum van de hypo, geen bevestigd nieuw koolhydraatbewijs. Om te
            // voorkomen dat de vloer zakt op grond van rebound-minuten die vóór het wapenen al
            // meetelden, begrenzen we het "maaltijd-vertrouwen" tot het deel van de teller dat
            // ten hoogste sinds het wapenen zelf kan zijn opgebouwd (minutesSinceArmed is daarop
            // een harde bovengrens: als de slope al die tijd onafgebroken hoog is gebleven, is
            // het NIET ouder dan de armed-duur zelf).
            val minutesSinceArmed = minutesSince(postHypoBrakeArmedAt, now).toDouble()
            val sustainedSinceArmed = minOf(sustainedHighSlopeMinutes, minutesSinceArmed)
            // HERZIEN (19/09/2026, de gebruiker — zie kdoc bij
            // POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MIN_AFTER_LOW hierboven): ook met
            // bovenstaande begrenzing bleef 18:04-18:24 vrijwel op slot, omdat de 15-30
            // min-opbouw hier te traag was t.o.v. hoe snel de slope zelf afvlakt. Bij
            // recentLowArm (de route met de extra voorzichtige 7,0-vloer EN 3,5 mmol-
            // catchup hieronder) bouwt het vertrouwen daarom sneller op -- de extra
            // voorzichtigheid zit al in die hogere start-drempels. Bij hypoDebtArm blijft
            // de bestaande, langzamere opbouw gelden.
            val confSustainMin = if (postHypoBrakeArmedByRecentLow)
                POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MIN_AFTER_LOW else VROEGE_STIJGING_SUSTAIN_MIN
            val confSustainMax = if (postHypoBrakeArmedByRecentLow)
                POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MAX_AFTER_LOW else POST_HYPO_BRAKE_MEAL_CONFIDENCE_SUSTAIN_MAX
            val genuineMealConfidence = smooth01(
                (sustainedSinceArmed - confSustainMin) / (confSustainMax - confSustainMin)
            )
            val effectiveCatchupMinBg = lerp(
                POST_HYPO_BRAKE_CATCHUP_MIN_BG,
                POST_HYPO_BRAKE_CATCHUP_MIN_BG_CONFIDENT,
                genuineMealConfidence
            )
            val bgFloorOk = ctx.input.bgNow >= effectiveCatchupMinBg
            // HERZIEN (19/09/2026, de gebruiker): hetzelfde vertrouwen laat nu ook de
            // slope-eis meebewegen -- bij recentLowArm zakt POST_HYPO_BRAKE_CATCHUP_SLOPE
            // (2,0) naar POST_HYPO_BRAKE_CATCHUP_SLOPE_CONFIDENT (1,0) naarmate de stijging
            // langer aanhoudt, zodat een natuurlijke, tijdelijke afvlakking van de curve
            // (zoals 18:19→18:24, recentSlope 2,28→1,81) de poort niet meer dichtslaat
            // terwijl het bewijs voor een echte, doorlopende maaltijd juist toeneemt.
            val effectiveCatchupSlope = if (postHypoBrakeArmedByRecentLow)
                lerp(POST_HYPO_BRAKE_CATCHUP_SLOPE, POST_HYPO_BRAKE_CATCHUP_SLOPE_CONFIDENT, genuineMealConfidence)
            else POST_HYPO_BRAKE_CATCHUP_SLOPE
            val slopeOk = ctx.recentSlope >= effectiveCatchupSlope
            if (genuineMealConfidence > 0.01) {
                status.append(
                    "POST-HYPO BRAKE: maaltijd-vertrouwen=${"%.2f".format(genuineMealConfidence)} " +
                        "(sustained=${sustainedHighSlopeMinutes.toInt()}m, sinds-wapenen=${sustainedSinceArmed.toInt()}m) → BG-vloer " +
                        "${"%.1f".format(POST_HYPO_BRAKE_CATCHUP_MIN_BG)}→${"%.1f".format(effectiveCatchupMinBg)} mmol, slope-eis " +
                        "${"%.2f".format(POST_HYPO_BRAKE_CATCHUP_SLOPE)}→${"%.2f".format(effectiveCatchupSlope)}\n"
                )
            }
            val before = commandedDose
            // 11/09/2026 — zie kdoc bij POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW
            // hierboven: na een écht recente hypo is meer rise nodig voordat de
            // ratchet volledig loslaat dan na een lichte hypoDebtArm-right-sizing.
            //
            // HERZIEN (19/09/2026, de gebruiker): bij recentLowArm zakt deze 3,5 mmol
            // met hetzelfde vertrouwen mee naar POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW_CONFIDENT
            // (2,0) -- NIET naar de normale 1,0 (zie kdoc: dat was precies de drempel die
            // het 11/09-incident/tweede-hypo veroorzaakte), dus altijd een expliciete marge
            // daarboven, ook bij vol (meerdere cycli aanhoudend) vertrouwen.
            val catchupRise =
                if (postHypoBrakeArmedByRecentLow)
                    lerp(POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW, POST_HYPO_BRAKE_CATCHUP_RISE_AFTER_LOW_CONFIDENT, genuineMealConfidence)
                else POST_HYPO_BRAKE_CATCHUP_RISE
            // v147: bewijs van een grote maaltijd. Snelle stijging EN ruim boven de laagste BG van het
            // laatste uur. Beide moeten kloppen. In de log van 24 dagen (36 maaltijden met rem) greep dit
            // bij 8 grote maaltijden in en bij 0 grote maaltijden met een lage BG erna. De rem blijft staan
            // bij een kleine stijging, ook als de BG snel stijgt (bv. glucosetabletten).
            val releaseEvidence = smooth01(
                (ctx.recentSlope - POST_HYPO_RELEASE_SLOPE_START) /
                    (POST_HYPO_RELEASE_SLOPE_FULL - POST_HYPO_RELEASE_SLOPE_START)
            ) * smooth01(
                (riseFromLowestLastHour - POST_HYPO_RELEASE_RISE_START) /
                    (POST_HYPO_RELEASE_RISE_FULL - POST_HYPO_RELEASE_RISE_START)
            ) * postHypoBrakeRampDamp
            if (releaseEvidence > 0.01) {
                status.append(
                    "POST-HYPO BRAKE: maaltijd-bewijs=${"%.2f".format(releaseEvidence)} " +
                        "(slope=${"%.1f".format(ctx.recentSlope)}, ${"%.1f".format(riseFromLowestLastHour)} mmol boven laagste van het uur)\n"
                )
            }
            val smallU = config.smallCorrectionMaxU
            val aboveSmallU = (commandedDose - smallU).coerceAtLeast(0.0)
            if (slopeOk && bgFloorOk && riseSinceBrake > 0.001) {
                val rampX = (riseSinceBrake / catchupRise).coerceIn(0.0, 1.0)
                // v141: lineair i.p.v. kwadratisch (was rampX * rampX). 9/10: de rem liet pas los
                // op de top (0,32 / 1,08 / 2,00 U van 3,5-4,4 U gewenst). Bewust NIET gemeten vanaf de
                // laagste waarde: bij een rebound van 3,8 zou de rem dan al bij het aanslaan bijna vrij zijn.
                // v147: wel een tweede weg, via releaseEvidence hierboven (alleen bij snelle stijging).
                val baseRampFrac = maxOf(rampX * postHypoBrakeRampDamp, releaseEvidence)
                val rampFrac = baseRampFrac
                val cap = smallU + aboveSmallU * rampFrac
                commandedDose = commandedDose.coerceAtMost(cap)
                if (before > commandedDose) {
                    status.append(
                        "POST-HYPO BRAKE GELEIDELIJK: ${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U " +
                            "(sinds rem ${"%.2f".format(riseSinceBrake)}/${"%.1f".format(catchupRise)} mmol" +
                            "${if (postHypoBrakeArmedByRecentLow) " [recent-LOW]" else ""}, " +
                            "rampFrac=${"%.2f".format(rampFrac)}, rampDamp=${"%.2f".format(postHypoBrakeRampDamp)})\n"
                    )
                    logRow.guardPeakLimited = true
                } else if (rampFrac >= 0.999) {
                    status.append(
                        "POST-HYPO BRAKE GELEIDELIJK VOLLEDIG VRIJ: sinds rem " +
                            "${"%.2f".format(riseSinceBrake)} mmol gestegen (>=${"%.1f".format(catchupRise)}), " +
                            "geen extra rem meer dit cyclus\n"
                    )
                }
            } else {
                // v147: ook als de gewone vrijgave dicht is, geeft maaltijd-bewijs een deel vrij.
                val closedCap = smallU + aboveSmallU * releaseEvidence
                commandedDose = commandedDose.coerceAtMost(closedCap)
                if (before > commandedDose) {
                    status.append(
                        "POST-HYPO BRAKE: ${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U " +
                            "(episodeHypoDebtU=${"%.2f".format(episodeHypoDebtU)}U, sinds rem " +
                            "${"%.2f".format(riseSinceBrake)} mmol gestegen, slopeOk=$slopeOk bgFloorOk=$bgFloorOk)\n"
                    )
                    logRow.guardPeakLimited = true
                }
            }
            // 5/11/2026: bij een positieve override telt de rem maar voor een deel (sterkte = ernst van de lage BG).
            // Zonder override is de sterkte 1 en verandert er niets.
            if (overrideBrakeStrength < 0.999 && commandedDose < before) {
                val blended = OverrideBrakeScale.blend(before, commandedDose, overrideBrakeStrength)
                status.append(
                    "OVERRIDE-REM: rem-sterkte ${"%.2f".format(overrideBrakeStrength)} " +
                        "(laagste uur ${"%.1f".format(lowestBgLastHour)} mmol, ${"%.0f".format(minutesSinceLowest)} min geleden) " +
                        "→ ${"%.2f".format(commandedDose)}→${"%.2f".format(blended)}U\n"
                )
                commandedDose = blended
            }
        }

        // v141 (09/10/2026): een commit die de post-hypo-rem grotendeels wegknipt telt niet mee
        // voor de afbouw. Eerder liep de teller (commit 2 -> 6 in 20 min) en het boost-budget
        // door terwijl er bijna niets was geleverd; toen de rem losliet was de afbouw al
        // voorbij (lateDecayMul 0,15 -> 0,45 U per cyclus).
        doseCutTrace.mark("POST_HYPO_BRAKE", commandedDose)
        // 12/11/2026: experiment, off by default. Gradual extra brake after a low BG, see ReboundBrake.
        commandedDose = applyReboundBrake(ctx, commandedDose, doseBeforePostHypoBrake, overrideBrakeStrength, now.millis, status)
        doseCutTrace.mark("REBOUND_BRAKE", commandedDose)
        val brakeCut = doseBeforePostHypoBrake - commandedDose
        if (postHypoBrakeActive && doseBeforePostHypoBrake > 0.0 &&
            commandedDose < 0.5 * doseBeforePostHypoBrake &&
            (didCommitThisCycle || earlyFiredThisCycle)
        ) {
            if (episodeCommitCount > 1) episodeCommitCount--
            val budgetBack = minOf(brakeCut, boostBudgetAddedThisCycle).coerceAtLeast(0.0)
            episodeBoostBudgetU = (episodeBoostBudgetU - budgetBack).coerceAtLeast(0.0)
            status.append(
                "POST-HYPO BRAKE: commit telt niet mee voor afbouw (geleverd ${"%.2f".format(commandedDose)} " +
                    "van ${"%.2f".format(doseBeforePostHypoBrake)} U), teller=$episodeCommitCount, " +
                    "budget -${"%.2f".format(budgetBack)} U\n"
            )
        } else if (didCommitThisCycle && !earlyFiredThisCycle && commitIntendedThisCycle > 0.0 &&
            commandedDose < COMMIT_COUNT_MIN_DELIVERED_FRAC * commitIntendedThisCycle &&
            episodeCommitCount > 1
        ) {
            // v147: dezelfde regel voor ALLE remmen, niet alleen de post-hypo rem. Een commit waarvan
            // minder dan de helft echt wordt afgegeven telt niet mee voor de afbouw (lateDecayMul).
            // De dosis hier is na alle remmen die vóór dit punt komen; remmen die later komen zijn
            // niet meegeteld.
            episodeCommitCount--
            status.append(
                "COMMIT telt niet mee voor afbouw (geleverd ${"%.2f".format(commandedDose)} " +
                    "van ${"%.2f".format(commitIntendedThisCycle)} U), teller=$episodeCommitCount\n"
            )
        }
        return PostHypoResult(commandedDose, overridePositive, overrideBrakeSeverity)
    }

    /**
     * Temp override (the one place where the user's temporary scale up or down is applied), the override rules for a
     * flattening rise, and the temp target dose. Returns the new dose and the override status, which later steps need.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyTempOverride(
        ctx: FCLvNextContext,
        mealSignal: MealSignal,
        persistentOverrideActive: Boolean,
        commandedDoseIsFromCommit: Boolean,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double
    ): TempOverrideResult {
        var commandedDose = doseIn
        val tempOverrideStatus = FclTempOverrideSettings.status(context, now.millis)
        ovrMulSurplusThisCycle = 0.0
        ovrMulDoseAfterThisCycle = 0.0

        // ── Override-regels bij afvlakkende stijging (16/10/2026) — zie OVR_* constanten ──
        // Meting per maaltijd: hoogste recentDelta5m, afgeleverde portie, en het moment waarop de
        // stijging begon af te vlakken (dan wordt de IOB onthouden voor het plafond verderop).
        val ovrEpisodeKeyNow = mealEpisodeStartTime?.millis ?: 0L
        if (ovrEpisodeKeyNow != ovrEpisodeKey) {
            // De portie wordt meestal al afgeleverd VOOR de maaltijd-episode begint (key 0 -> nieuw):
            // die telling moet dan blijven staan. Pas bij een ander episode (of tussen maaltijden
            // zonder override, zie hieronder) begint hij opnieuw.
            if (ovrEpisodeKey != 0L) ovrPortionDeliveredU = 0.0
            ovrEpisodeKey = ovrEpisodeKeyNow
            ovrPeakDelta5m = 0.0
            bigMealStartBg = ctx.input.bgNow
            bigMealDeliveredU = 0.0
            bigMealOwnStartAt = null
            ovrCeilArmedAt = null
            ovrCeilIobU = 0.0
        }
        if (ovrEpisodeKeyNow == 0L && !tempOverrideStatus.active) ovrPortionDeliveredU = 0.0
        ovrPeakDelta5m = maxOf(ovrPeakDelta5m, ctx.recentDelta5m)
        val ovrMealMinutes = mealEpisodeStartTime
            ?.let { org.joda.time.Minutes.minutesBetween(it, now).minutes } ?: 0
        // ── Own clock of card 12 (30/12/2026, de gebruiker) — see the kdoc at bigMealOwnStartAt ──
        // The trough of the last half hour, so a restart can begin there and not where it was noticed.
        val bigMealLowOld = bigMealLowAt
        if (bigMealLowOld == null || ctx.input.bgNow <= bigMealLowBg ||
            org.joda.time.Minutes.minutesBetween(bigMealLowOld, now).minutes >= BIG_MEAL_LOW_WINDOW_MIN
        ) {
            bigMealLowBg = ctx.input.bgNow
            bigMealLowAt = now
        }
        var bigMealMinutes = bigMealOwnStartAt
            ?.let { org.joda.time.Minutes.minutesBetween(it, now).minutes } ?: ovrMealMinutes
        if (newMealWeightThisCycle >= BIG_MEAL_RESET_WEIGHT && bigMealMinutes > BigMealBolus.GONE_AFTER_MIN) {
            val vanaf = bigMealLowAt ?: now
            bigMealOwnStartAt = vanaf
            bigMealStartBg = bigMealLowBg
            bigMealDeliveredU = 0.0
            bigMealMinutes = org.joda.time.Minutes.minutesBetween(vanaf, now).minutes
            status.append(
                "GROTE MAALTIJD: eigen klok herstart op het dal van ${"%.1f".format(bigMealLowBg)} mmol " +
                    "(${bigMealMinutes}m geleden, nieuwe-maaltijd-gewicht ${"%.2f".format(newMealWeightThisCycle)})\n"
            )
        }

        // The card stands down completely while the user runs an override: that pool is already doing this
        // work, and two pools at once could never be settled apart. See [BigMealBolus].
        bigMealFlag = if (tempOverrideStatus.active) 0.0
        else BigMealBolus.flag(ctx.input.bgNow - bigMealStartBg, bigMealMinutes)
        val ovrLateMeasurable = ovrEpisodeKeyNow != 0L &&
            ovrMealMinutes >= OVR_LATE_MIN_MEAL_MIN &&
            ovrPeakDelta5m >= OVR_LATE_MIN_PEAK_DELTA
        val ovrRiseRatio = if (ovrLateMeasurable) ctx.recentDelta5m / ovrPeakDelta5m else 1.0
        if (ovrLateMeasurable) {
            if (ovrCeilArmedAt == null && ovrRiseRatio < OVR_CEIL_ARM_RATIO) {
                ovrCeilArmedAt = now
                ovrCeilIobU = ctx.input.currentIOB
                status.append(
                    "OVERRIDE PLAFOND GEZET: stijging ${"%.0f".format(ovrRiseRatio * 100)}% van de hoogste, " +
                        "IOB ${"%.2f".format(ovrCeilIobU)}U → plafond " +
                        "${"%.2f".format(ovrCeilIobU + maxOf(ovrCeilIobU * OVR_CEIL_ALLOWANCE_FRAC, OVR_CEIL_MIN_ALLOWANCE_U))}U\n"
                )
            } else if (ovrCeilArmedAt != null && ovrRiseRatio >= OVR_CEIL_DISARM_RATIO) {
                ovrCeilArmedAt = null
                status.append("OVERRIDE PLAFOND VERVALLEN: stijging weer ${"%.0f".format(ovrRiseRatio * 100)}% van de hoogste\n")
            }
        }

        if (tempOverrideStatus.active && commandedDose > 0.0) {
            val beforeTempOverride = commandedDose
            // Factor boven 100% loopt af naar 100% (of naar 70% als er al een portie is gegeven) zodra
            // de stijging afvlakt. Factor van 100% of lager blijft precies zoals ingesteld.
            var ovrMul = tempOverrideStatus.effectiveMul
            if (ovrMul > 1.0 && ovrLateMeasurable) {
                val keep = smoothRamp(ovrRiseRatio, OVR_FADE_RATIO_FROM, OVR_FADE_RATIO_TO)
                val low = if (ovrPortionDeliveredU >= OVR_FADE_MIN_PORTION_U) OVR_FADE_FLOOR_AFTER_PORTION else 1.0
                if (keep < 0.999) {
                    ovrMul = lerp(low, ovrMul, keep)
                    status.append(
                        "OVERRIDE FACTOR AFBOUW: stijging ${"%.0f".format(ovrRiseRatio * 100)}% van de hoogste → " +
                            "${"%.0f".format(tempOverrideStatus.effectiveMul * 100)}%→${"%.0f".format(ovrMul * 100)}%\n"
                    )
                }
            }
            // 17/12/2026: the extra insulin of the strength comes out of the same pool as the extra dose.
            // When the pool is nearly empty the strength fades to 100%.
            val poolMaxU = FclTempOverrideSettings.poolMaxU(context)
            if (poolMaxU > 0.0) {
                val mulBeforePool = ovrMul
                ovrMul = OverridePool.multiplierKeep(ovrMul, FclTempOverrideSettings.poolRemainingU(context), poolMaxU)
                if (ovrMul < mulBeforePool - 0.005) {
                    status.append(
                        "OVERRIDE POTJE: factor ${"%.0f".format(mulBeforePool * 100)}%→${"%.0f".format(ovrMul * 100)}% " +
                            "(potje nog ${"%.2f".format(FclTempOverrideSettings.poolRemainingU(context))} van ${"%.2f".format(poolMaxU)}U)\n"
                    )
                }
            }
            ovrMulSurplusThisCycle = OverridePool.multiplierExtraU(commandedDose, ovrMul)
            commandedDose *= ovrMul
            ovrMulDoseAfterThisCycle = commandedDose
            doseCutTrace.mark("TEMP_OVERRIDE", commandedDose)
            status.append(
                "TEMP OVERRIDE: ${"%.2f".format(beforeTempOverride)}→${"%.2f".format(commandedDose)}U " +
                    "(doel ${tempOverrideStatus.targetPct}%, effectief ${"%.0f".format(ovrMul * 100)}%, " +
                    "nog ${tempOverrideStatus.remainingMinutes} min)\n"
            )
        }
        // ── TEMP TARGET → DOSIS (07/10/2026, de gebruiker) ──────────────────────
        // Hoog temp target = kleinere dosis, laag temp target = grotere dosis (alleen als de
        // schakelaar "Dosering & gedrag" aan staat). Zie FclTempTargetDoseSettings. Dezelfde plek als
        // de override-multiplier: vóór alle veiligheidsstappen, en NIET op de override-porties
        // (die worden pas verderop opgeteld).
        if (commandedDose > 0.0 && FclTempTargetDoseSettings.isEnabled(context)) {
            val ttFactor = FclTempTargetDoseSettings.factor(
                FclTempTargetDoseSettings.currentProfileTargetMmol(),
                FclTempTargetDoseSettings.currentTempTargetMmol()
            )
            if (kotlin.math.abs(ttFactor - 1.0) > 0.005) {
                val beforeTt = commandedDose
                commandedDose *= ttFactor
                doseCutTrace.mark("TEMP_TARGET_DOSE", commandedDose)
                status.append(
                    "TEMP TARGET DOSIS: ${"%.2f".format(beforeTt)}→${"%.2f".format(commandedDose)}U " +
                        "(profiel ${"%.1f".format(FclTempTargetDoseSettings.currentProfileTargetMmol())}, " +
                        "temp target ${"%.1f".format(FclTempTargetDoseSettings.currentTempTargetMmol() ?: 0.0)}, " +
                        "factor ${"%.2f".format(ttFactor)})\n"
                )
            }
        }
        return TempOverrideResult(commandedDose, tempOverrideStatus)
    }

    /**
     * Hypo protection (first check), the reserve pool (reset, release, stash) and the pre-commit reserve split.
     * Only lowers the dose now (released reserve is added through the reserve logic). Returns the new dose.
     * Moved out of `getAdvice` without any change in behavior.
     */
    private fun applyHypoAndReserve(
        input: FCLvNextInput,
        ctx: FCLvNextContext,
        config: FCLvNextConfig,
        mealSignal: MealSignal,
        peak: PeakEstimate,
        postPeak: PostPeakSummary,
        predictedPeak: Double,
        prePeakCommitWindow: Boolean,
        zoneEnum: BgZone,
        overrideGateWeight: Double,
        commandedDoseIsFromCommit: Boolean,
        didCommitThisCycle: Boolean,
        logRow: FCLvNextCsvLogRow,
        status: StringBuilder,
        now: DateTime,
        doseIn: Double
    ): Double {
        var commandedDose = doseIn
        handleReserveResetAndTtl(
            didCommitThisCycle = didCommitThisCycle,
            now = now,
            status = status
        )



        val hypoProj = hypoProtection(
            ctx = ctx,
            plannedDoseU = commandedDose,
            effectiveISF = input.effectiveISF,
            config = config,
            mealSignal = mealSignal,
            overrideRelax = overrideGateWeight
        )
        logRow.hypoActive = hypoProj.active
        logRow.hypoProjectedBg = hypoProj.projectedMin
        logRow.hypoDebtU = episodeHypoDebtU  // schuld na eventuele opbouw deze cyclus

        val reserveReleaseBlocked = hypoProj.active

        if (hypoProj.active) {
            // RIGHT-SIZING (17/07/2026): i.p.v. commandedDose altijd naar 0
            // te klappen zodra één horizon de drempel raakt, alleen het stuk
            // weerhouden dat echt onveilig is (zie maxSafeDoseU bij hypoProtection()).
            // Incident 16:47 (snack): een 4,39U-doel werd volledig geveto'd terwijl
            // een substantieel kleiner deel al veilig was geweest.
            val doseBefore = commandedDose
            val safeDose = hypoProj.maxSafeDoseU.coerceIn(0.0, doseBefore)

            // Bouw hypo-debt op over het WEERHOUDEN deel (was: de volle
            // commandedDose — nu alleen wat na right-sizing nog ontbreekt).
            // Alleen tellen tijdens een actieve episode (startBg bekend) zodat
            // nacht-hypo's of correctie-blokkades niet worden meegeteld.
            if (activeMealEpisodeId != -1L && doseBefore > safeDose) {
                val debtIncrement = (doseBefore - safeDose).coerceIn(0.0, config.maxSMB)
                episodeHypoDebtU = (episodeHypoDebtU + debtIncrement)
                    .coerceAtMost(config.maxSMB * 2.0)  // absolute cap: nooit > 2× maxSMB
                status.append(
                    "HYPO DEBT: +${"%.2f".format(debtIncrement)}U " +
                        "totaal=${"%.2f".format(episodeHypoDebtU)}U\n"
                )
            }

            commandedDose = safeDose
            status.append(
                "${hypoProj.reason} → commandedDose " +
                    "${"%.2f".format(doseBefore)}→${"%.2f".format(commandedDose)}U (right-sized)\n"
            )
            doseCutTrace.mark("HYPO_PROTECTION", commandedDose)
        }


// 1) Release rule: als reserve bestaat en trend draait weer omhoog → geef gecontroleerd vrij
        if (reservedInsulinU > 0.0) {

            val risingAgain =
                ctx.recentDelta5m >= 0.06 || ctx.recentSlope >= 0.20

            val safeToRelease =
                !reserveReleaseBlocked &&
                    ctx.acceleration >= 0.0 &&
                    ctx.input.bgNow >= 4.8 &&
                    ctx.consistency >= config.minConsistency


            if (risingAgain && safeToRelease) {

                // per cycle: max "extra" reserve die we willen toestaan
                val perCycleCap = (config.maxSMB * RESERVE_RELEASE_CAP_FRAC).coerceAtLeast(0.05)

                // ✅ NIET stapelen bovenop een nieuwe commandedDose:
                // release alleen als er headroom is t.o.v. perCycleCap
                val headroom = (perCycleCap - commandedDose).coerceAtLeast(0.0)

                val releaseU = minOf(reservedInsulinU, headroom)

                if (releaseU > 0.0) {
                    val before = commandedDose
                    commandedDose += releaseU

                    reservedInsulinU -= releaseU
                    reserveActionThisCycle = "RELEASE"
                    reserveDeltaThisCycle -= releaseU

                    if (reservedInsulinU <= 1e-9) {
                        reservedInsulinU = 0.0
                        reserveAddedAt = null
                        reserveCause = null
                    }

                    status.append(
                        "RESERVE RELEASE: +${"%.2f".format(releaseU)}U " +
                            "cmd ${"%.2f".format(before)}→${"%.2f".format(commandedDose)}U " +
                            "remain=${"%.2f".format(reservedInsulinU)}U " +
                            "cause=${reserveCause}\n"
                    )
                } else {
                    status.append(
                        "RESERVE RELEASE SKIP: no headroom " +
                            "(cmd=${"%.2f".format(commandedDose)} cap=${"%.2f".format(perCycleCap)} " +
                            "remain=${"%.2f".format(reservedInsulinU)}U cause=${reserveCause})\n"
                    )
                }

            } else {
                status.append(
                    "RESERVE HOLD: remain=${"%.2f".format(reservedInsulinU)}U " +
                        "(recentΔ5m=${"%.2f".format(ctx.recentDelta5m)} " +
                        "recentSlope=${"%.2f".format(ctx.recentSlope)} " +
                        "accel=${"%.2f".format(ctx.acceleration)} " +
                        "cause=${reserveCause})\n"
                )
            }

        }


// 2) Capture rule: als we nu willen doseren, maar top/dip-condities → stash in reserve
        if (commandedDose > 0.0) {

            // Alleen relevant in “meal-like” situaties (waar jij dit vooral wil)
            val mealLikeForReserve =
                mealSignal.state != MealState.NONE ||
                    prePeakCommitWindow ||
                    earlyDose.stage > 0

            // Niet stashen als we in harde stijging zitten
            val strongRisingNow =
                ctx.recentDelta5m >= 0.10 || ctx.recentSlope >= 0.45

            // A) klassieke false-dip / korte terugval
            val shortTermDip =
                (ctx.recentDelta5m <= -0.06 || ctx.recentSlope <= -0.20) &&
                    ctx.acceleration <= 0.0 &&
                    ctx.consistency >= config.minConsistency

            // 🟠 NIEUW: topvorming zonder dip (zoals 09:42 / 09:48)
            val peakTopForming =
                peak.state == PeakPredictionState.WATCHING &&
                    ctx.acceleration <= -0.02 &&                 // afremmen begint
                    ctx.iobRatio >= 0.35 &&                       // al insuline aan boord
                    predictedPeak >= ctx.input.bgNow + 0.6 &&    // piek ligt nog boven ons
                    ctx.consistency >= config.minConsistency


            // B) ✅ TOPVORMING / "net over de top" situatie (jouw issue rond 09:42 / 09:48):
            // - relatief hoge IOB
            // - accel zwakt af (maar je bent nog niet per se dalend)
            // - nog boven target
            val topForming =
                ctx.iobRatio >= 0.60 &&
                    ctx.acceleration <= 0.10 &&
                    ctx.deltaToTarget >= 1.2 &&
                    ctx.consistency >= config.minConsistency &&
                    ctx.recentSlope <= 0.35          // ✅ short-term stijging moet al “weg” zijn


            val postPeakNoStash = postPeak.noStash
            if (postPeakNoStash) {
                status.append("POSTPEAK → NO-STASH window\n")
            }

            // C) ✅ NIEUW (10/09/2026, analyse gebruiker n.a.v. 19:39-incident): ruwe
            // bg al niet meer gestegen, ondanks een commit. AANLEIDING: de bestaande
            // FALLBACK-OMSLAG-VETO hierboven (ruwe-bg-check) geldt bewust alleen voor
            // NIET-commit-doses (!commandedDoseIsFromCommit) — een commit is een
            // grotere, "bevestigde" beslissing, dus die veto raakt hem expres niet.
            // Maar geen van de bestaande postpeak/reserve-remmen (commitFactor,
            // tailSuppress, preCommitTop, sensorBlip, peakIobBrake, shortTermDip,
            // peakTopForming, topForming hierboven) is gebouwd voor een BESCHEIDEN
            // stijging met lage iobRatio en een nog-niet-WATCHING piekschatter — ze
            // vereisen allemaal ofwel hoge iobRatio, ofwel een al bevestigde piek,
            // ofwel een al-negatieve gladgestreken trend.
            //
            // Concreet, 19:39 (eigen csv, v112): committedDose=3,44U, door
            // hypoProtection() teruggebracht naar 1,04U (iobRatio=0,19, peak_state=
            // IDLE, recentSlope/recentDelta5m nog zwak positief) — maar de RUWE bg
            // was al gedaald (6,4→6,2). Geen van bovenstaande condities (A/B) ving
            // dit. Gevolg: bg zakte ~40 min later naar 3,8 mmol met nog 1,48U IOB.
            //
            // OPLOSSING: i.p.v. een harde veto (zoals bij de niet-commit-variant)
            // wordt het bedrag hier — net als bij A/B hierboven — in de reserve
            // pool gestashed. Mocht dit toch sensorruis blijken en de bg alsnog
            // fors doorstijgen, dan geeft de bestaande RELEASE-regel (risingAgain-
            // check, verderop) dit bedrag vanzelf over de eerstvolgende cycli weer
            // vrij — niets extra's nodig voor dat scenario.
            //
            // Bewust beperkt tot commandedDoseIsFromCommit: voor het niet-commit-pad
            // bestaat de hardere FALLBACK-OMSLAG-VETO al hierboven, dus die gevallen
            // zijn hier altijd al 0,00 en deze check is daar een no-op.
            val rawBgAlreadyTurnedOnCommit =
                if (commandedDoseIsFromCommit) {
                    val sortedBg = ctx.input.bgHistory.sortedBy { it.first.millis }
                    if (sortedBg.size >= 2) {
                        val bgNowRaw = sortedBg[sortedBg.size - 1].second
                        val bgPrevRaw = sortedBg[sortedBg.size - 2].second
                        bgNowRaw <= bgPrevRaw + 0.001
                    } else false
                } else false

            // stash-conditie: dip OF topvorming, maar niet tijdens sterke hernieuwde
            // stijging — OF ruwe-omslag-op-commit, die bewust WEL door strongRisingNow
            // heen mag. Reden: strongRisingNow leunt zelf op recentSlope/recentDelta5m
            // — exact de gladgestreken signalen die bij het 19:39-incident nog
            // (zwak) positief waren terwijl de ruwe bg al gedaald was. Zou
            // rawBgAlreadyTurnedOnCommit ook aan !strongRisingNow gekoppeld worden,
            // dan ving de nieuwe check precies dit incident alsnog niet — de ruwe
            // meting is hier het meer directe, autoritaire signaal (zelfde aanname
            // als bij de bestaande FALLBACK-OMSLAG-VETO hierboven, die om dezelfde
            // reden ook geen smoothed-trend-vrijwaring heeft).
            val shouldStash =
                !postPeakNoStash &&
                    mealLikeForReserve &&
                    (
                        (shortTermDip || peakTopForming || topForming) && !strongRisingNow ||
                            rawBgAlreadyTurnedOnCommit
                        )


            if (shouldStash) {

                reservedInsulinU += commandedDose
                reserveAddedAt = reserveAddedAt ?: now
                reserveActionThisCycle = "STASH"
                reserveDeltaThisCycle += commandedDose

                reserveCause =
                    when {
                        rawBgAlreadyTurnedOnCommit -> ReserveCause.RAW_BG_TURNED_ON_COMMIT
                        topForming || peakTopForming -> ReserveCause.POST_PEAK_TOP
                        else -> ReserveCause.SHORT_TERM_DIP
                    }

                status.append(
                    "RESERVE STASH (${reserveCause}): " +
                        "${"%.2f".format(commandedDose)}U → " +
                        "reserved=${"%.2f".format(reservedInsulinU)}U\n"
                )

                commandedDose = 0.0
                doseCutTrace.mark("RESERVE_STASH", commandedDose)
            }

        }

// ─────────────────────────────────────────────
// 🟠 PRE-COMMIT RESERVE SPLIT (early overshoot protection)
// ─────────────────────────────────────────────
        run {
            val preReserve = computePreReserveSplit(
                ctx = ctx,
                mealSignal = mealSignal,
                commandedDose = commandedDose,
                config = config,
                bgZone = zoneEnum,
                relax = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.PRE_RESERVE_RELAX)
            )

            if (preReserve.active && preReserve.stash > 0.0) {

                status.append(preReserve.reason + "\n")

                // stash deel
                reservedInsulinU += preReserve.stash
                reserveAddedAt = reserveAddedAt ?: now
                reserveCause = ReserveCause.PRE_UNCERTAIN_MEAL
                reserveActionThisCycle = "PRE-STASH"
                reserveDeltaThisCycle += preReserve.stash

                // reduceer wat we NU gaan leveren
                commandedDose = preReserve.deliverNow
                doseCutTrace.mark("PRE_RESERVE_SPLIT", commandedDose)
            }
        }
        return commandedDose
    }

    /**
     * Writes the end state of the post-hypo brake, the explosive rise boost and the early rise ramp to their own log tables.
     * Log only. Moved out of `getAdvice` without any change in behavior.
     */
    private fun logCycleDiagnostics(now: DateTime) {
        // Diagnostiek (26/08/2026, v83): eindstand van de post-hypo-rem deze
        // cyclus, na arm/disarm/ratchet hierboven, weggeschreven naar de eigen
        // post_hypo_brake_log-tabel i.p.v. als kolom op fcl_cycle_log (v82
        // deed dat wel en veroorzaakte een reproduceerbare VerifyError-crash
        // bij opstarten -- zie kdoc bij PostHypoBrakeLogEntity).
        cycleLogRepository.logPostHypoBrake(
            active = postHypoBrakeActive,
            armedMinutes = if (postHypoBrakeActive) minutesSince(postHypoBrakeArmedAt, now) else -1,
            timestampMs = now.millis
        )

        // Diagnostiek (3-4/9/2026): eindstand van de EXPLOSIVE_RISE-boost deze
        // cyclus, zelfde eigen-tabel-patroon als post_hypo_brake_log hierboven
        // (zie kdoc bij ExplosiveRiseLogEntity) — projectedMinNoInsulinThisCycle
        // wordt altijd gelogd, ook als de boost zelf niet actief was.
        cycleLogRepository.logExplosiveRise(
            frac = explosiveRiseFracThisCycle,
            mul = explosiveRiseMulThisCycle,
            active = explosiveRiseActiveThisCycle,
            projectedMinNoInsulin = projectedMinNoInsulinThisCycle,
            timestampMs = now.millis
        )

        // Diagnostiek (11/09/2026): eindstand van de Temp Override deze
        // cyclus, zelfde eigen-tabel-patroon als post_hypo_brake_log/
        // explosive_rise_log hierboven (zie kdoc bij TempOverrideLogEntity).
        // 24/09/2026 (ronde 3): de daadwerkelijke logTempOverride()-aanroep
        // staat NIET meer hier — verplaatst naar het PRESET EXTRA-INSULINE
        // PORTIES-blok verderop in deze cyclus, want pas daar is bekend of
        // er deze cyclus een portie is afgeleverd (portionAmountU) en hoeveel
        // er nog klaarstaat (pendingExtraU). De 4 bestaande *ThisCycle-velden
        // hierboven blijven ongewijzigd tot die latere aanroep bewaard.

        // Diagnostiek (18/09/2026): eindstand van vroegeStijgingBevestigd/de
        // v120-ramp deze cyclus, zelfde eigen-tabel-patroon als post_hypo_brake_log/
        // explosive_rise_log/temp_override_log hierboven (zie kdoc bij
        // VroegeStijgingLogEntity). reentryActiveThisCycle wordt elke cyclus gezet
        // (buiten effectiveCommitAllowed om); de andere 6 alleen als het
        // commit-blok daadwerkelijk draaide, anders staan ze op hun neutrale
        // default (zie reset bovenaan het effectiveCommitAllowed-blok).
        cycleLogRepository.logVroegeStijging(
            bevestigd = vroegeStijgingBevestigdThisCycle,
            usedThisEpisode = vroegeStijgingUsedThisEpisodeThisCycle,
            rampFrac = vroegeStijgingRampFracThisCycle,
            reentryActive = reentryActiveThisCycle,
            recentSensorNoise = recentSensorNoiseThisCycle,
            accelDecliningFromRisePeak = accelDecliningFromRisePeakThisCycle,
            curveConfirmtOmslag = curveConfirmtOmslagThisCycle,
            timestampMs = now.millis
        )
    }

    /**
     * Experiment IOB_RELAX (15/11/2026): weight (0..1) of the relative IOB cover in the IOB brakes. See [IobRelax.weight].
     * 0 when the strength is 0, when there is no personal reference, or at night.
     */
    private fun iobRelaxWeight(ctx: FCLvNextContext): Double =
        IobRelax.weight(
            ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.IOB_RELAX),
            InsulinBudget.referenceEpisodes(context),
            1.0 - ctx.input.nightTransitionFraction,
            !InsulinBudget.reference(context).isNaN()
        )

    /** The relative cover on `iobRatio` scale, or NaN without a personal reference. */
    private fun iobRelaxRatioRel(ctx: FCLvNextContext): Double =
        IobRelativeLog.equivalentRatio(
            ctx.input.currentIOB, ctx.deltaToTarget, ctx.slope, ctx.recentSlope, InsulinBudget.reference(context)
        )

    /**
     * Experiment IOB_RELAX: the IOB factor for the dose step brake. [original] is the normal factor. The result is never
     * lower than [original]. Stores the weight and the original factor for the CSV. Member function on purpose
     * (getAdvice is very large, more locals there gave a VerifyError before).
     */
    private fun iobRelaxFactor(
        ctx: FCLvNextContext,
        peakIobBoost: Double,
        config: FCLvNextConfig,
        iobPower: Double,
        original: Double
    ): Double {
        iobFactorOriginalThisCycle = original
        iobRelaxWeightThisCycle = iobRelaxWeight(ctx)
        if (iobRelaxWeightThisCycle <= 0.0) return original
        val ratioRel = iobRelaxRatioRel(ctx)
        if (ratioRel.isNaN()) return original
        val factorRel = iobDampingFactor((ratioRel / peakIobBoost).coerceAtLeast(0.0), config, iobPower)
        return IobRelax.blendFactor(original, factorRel, iobRelaxWeightThisCycle)
    }

    /**
     * The IOB ratio the peak IOB brake works with (19/12/2026). The brake itself only knows IOB / max IOB and never looks at the
     * BG, while the rest of the code already lowers the cover at a high BG ([CoverIsf.factor]). Part of that curve is applied
     * here too, so the brake does not believe in more cover than the other brakes do. See [CoverIsf.brakeIobScale].
     * Never higher than the real IOB ratio, so this can only make the brake looser, never tighter.
     */
    private fun peakBrakeIobRatio(ctx: FCLvNextContext): Double? {
        val relaxed = iobRelaxBrakeRatio(ctx)
        val scale = CoverIsf.brakeIobScale(ctx.input.bgNow, ctx.input.targetBG)
        if (scale >= 1.0) return relaxed
        return ((relaxed ?: ctx.iobRatio) * scale).coerceIn(0.0, ctx.iobRatio)
    }

    /** Experiment IOB_RELAX: IOB ratio for the peak brake only. Null = no change (the normal ratio is used). */
    private fun iobRelaxBrakeRatio(ctx: FCLvNextContext): Double? {
        val w = iobRelaxWeight(ctx)
        if (w <= 0.0) return null
        val ratioRel = iobRelaxRatioRel(ctx)
        if (ratioRel.isNaN()) return null
        return IobRelax.blendRatio(ctx.iobRatio, ratioRel, w)
    }

    /**
     * Experiment "cover decay" (16/11/2026): the step decay brake [original] fades out while the BG still needs insulin
     * (far above target, still rising, low relative cover). Only weaker, never stronger. Strength 0, no personal
     * reference, or night gives [original]. Stores the original brake for the CSV. Member function on purpose
     * (getAdvice is very large, more locals there gave a VerifyError before).
     */
    private fun coverStepBrake(ctx: FCLvNextContext, original: Double): Double {
        stepBrakeOriginalThisCycle = original
        val strength = coverDecayStrength(ctx.consistency)
        if (strength <= 0.0 || original >= 0.999) return original
        val ref = InsulinBudget.reference(context)
        if (ref.isNaN() || ref <= 0.0) return original
        val cover = CoverDecay.iobPerNeed(ctx.input.currentIOB, ctx.deltaToTarget, ctx.slope, ctx.recentSlope) / ref
        val needs = CoverDecay.needsWeight(
            ctx.deltaToTarget, ctx.slope, ctx.recentSlope, cover, 1.0 - ctx.input.nightTransitionFraction
        )
        return CoverDecay.stepBrakeRelease(original, strength, needs)
    }

    /**
     * Sets the override values for the log at the start of a cycle from the real state of the override (17/12/2026).
     * A cycle that stops early (HARD_STOP layers) never reaches the override step, and the log then said "not active"
     * while the override was running. A member function on purpose: getAdvice must not get more local variables.
     */
    private fun resetTempOverrideLogState(nowMs: Long) {
        val st = FclTempOverrideSettings.status(context, nowMs)
        tempOverrideActiveThisCycle = st.active
        tempOverrideTargetPctThisCycle = st.targetPct
        tempOverrideEffectiveMulThisCycle = st.effectiveMul
        tempOverrideRemainingMinThisCycle = st.remainingMinutes
    }

    /**
     * Experiment "cover decay" (15/11/2026): scale (0 to 1) for the depth of the "turn" (omslag). 1 = no change.
     * When the BG is far above target, still rises and the IOB cover is low, a rise that only slows down is not
     * treated as a turn. See [CoverDecay.omslagScale]. Strength 0 (the default) and no personal reference give 1.0.
     *
     * This is a member function on purpose: getAdvice is very large, and more local variables there gave a
     * VerifyError before.
     */
    private fun coverOmslagScale(ctx: FCLvNextContext): Double {
        val strength = coverDecayStrength(ctx.consistency)
        if (strength <= 0.0) return 1.0
        val ref = InsulinBudget.reference(context)
        if (ref.isNaN() || ref <= 0.0) return 1.0
        val cover = CoverDecay.iobPerNeed(ctx.input.currentIOB, ctx.deltaToTarget, ctx.slope, ctx.recentSlope) / ref
        val needs = CoverDecay.needsWeight(
            ctx.deltaToTarget, ctx.slope, ctx.recentSlope, cover, 1.0 - ctx.input.nightTransitionFraction
        )
        coverNeedsWeightThisCycle = needs
        coverOmslagScaleThisCycle = CoverDecay.omslagScale(strength, needs)
        return coverOmslagScaleThisCycle
    }

    /**
     * Stores the event of the experiment "cover decay" at the end of the cycle, with an estimate of the insulin it
     * added or held back. [commandedDose] is the final dose of this cycle. See [CoverDecay.commitDeltaU].
     */
    private fun storeCoverDecayEvent(nowMs: Long, commandedDose: Double) {
        val result = coverDecayResultThisCycle
        if (result == null) {
            // Only the post-peak cut may have been scaled down in this cycle.
            CoverDecay.recordOmslag(context, nowMs, coverNeedsWeightThisCycle, coverOmslagScaleThisCycle)
            return
        }
        val deltaU = CoverDecay.commitDeltaU(
            coverDecayCommitDoseThisCycle, coverDecayOldMulThisCycle, result.blendedMul, commandedDose
        )
        CoverDecay.record(context, nowMs, coverDecayOldMulThisCycle, result, deltaU, coverOmslagScaleThisCycle)
    }

    @SuppressLint("SuspiciousIndentation") fun getAdvice(input: FCLvNextInput): FCLvNextAdvice {
        // reset reserve logging per cycle
        reserveActionThisCycle = "NONE"
        reserveDeltaThisCycle = 0.0
        coverDecayAppliedThisCycle = false
        coverDecayWeightThisCycle = 0.0
        coverDecayOldMulThisCycle = 0.0
        coverDecayResultThisCycle = null
        coverNeedsWeightThisCycle = 0.0
        coverOmslagScaleThisCycle = 1.0
        coverDecayCommitDoseThisCycle = 0.0
        doseCutTrace.reset()
        explosiveRiseFracThisCycle = 0.0
        explosiveRiseMulThisCycle = 1.0
        explosiveRiseActiveThisCycle = false
        projectedMinNoInsulinThisCycle = -1.0
        flatTroughWeightThisCycle = 0.0
        newMealWeightThisCycle = 0.0
        newMealAdvanceShareThisCycle = 0.0
        // 17/12/2026: log the real state of the override from the start (see the helper).
        resetTempOverrideLogState(System.currentTimeMillis())
        tempOverridePortionAmountThisCycle = 0.0
        tempOverridePendingExtraThisCycle = 0.0
        tempOverridePresetNameThisCycle = null

        // Snapshot vóór deze cyclus' eigen commit-beslissing: de post-big-
        // commit afterload-laag (zie hieronder) moet reageren op de VORIGE
        // grote commit, niet op een commit die deze cyclus zelf zojuist
        // heeft gezet — anders zou elke grote eerste bolus zichzelf
        // onmiddellijk afremmen.
        val lastBigCommitAtSnapshot = lastBigCommitAt
        val lastBigCommitDoseSnapshot = lastBigCommitDose

        val now = DateTime.now()
        val logRow = FCLvNextCsvLogRow(
            ts = now,
            isNight = input.isNight,
            bg = input.bgNow,
            target = input.targetBG,
            realDeliveredBasalU = input.realDeliveredBasalU,
            realDeliveredBolusU = input.realDeliveredBolusU,
            profileBasalUH = input.profileBasalUH,
            activityActive = input.activityActive,
            activityInsulinPct = input.activityInsulinPct,
            activityTargetAdjust = input.activityTargetAdjust,
            aapsMultiplier = input.aapsMultiplier
        )
        // codeVersion/appRestartThisCycle zijn BEWUST GEEN constructor-
        // parameters van FCLvNextCsvLogRow (zie kdoc daar — DEX-registerlimiet-
        // crash) en worden daarom hier, net als vrijwel alle andere velden,
        // via een gewone toekenning gezet i.p.v. in de constructor-aanroep.
        logRow.codeVersion = FCL_CODE_VERSION
        logRow.appRestartThisCycle = isFirstCycleSinceInit
        isFirstCycleSinceInit = false
        val status = StringBuilder()


        // ─────────────────────────────────────────────
        // 1️⃣ Config & context (trends, IOB, delta)
        var config = loadFCLvNextConfig(preferences, input.isNight, input.nightTransitionFraction, input.effectiveISF, input.realMaxBasalUh)
        lastActiveConfig = config

        // ─────────────────────────────────────────────
        // 🍽️⏰ Maaltijd-tijd-anticipatie — VERWIJDERD (29/07/2026)
        // Zie de kdoc bij mealEpisodeStartBg hierboven voor de reden. Zowel
        // deze `isWeekendNow`-berekening (die alleen voor de nu-verwijderde
        // opname-hook bestond) als de hook zelf verderop zijn weg.
        // ─────────────────────────────────────────────

        val ctx = buildContext(input, config)
        var pred60 = predictBg60(ctx)

        val zoneEnum = computeBgZone(ctx)

        // ── AIGF component A: vorige dag/naijling (14/07/2026, 
        // herontworpen 28/07/2026 — zie kdoc bij FclActivitySensitivity.kt) ──
        // Eén berekening per cyclus, hier al vroeg zodat de afterload-reductie
        // (verderop, bij afterloadScale) 'm kan gebruiken. Continu venster
        // (24u vs. 24u-eigen-baseline) — reageert niet op één specifieke
        // maaltijd maar op "hoe actief was de afgelopen dag" in het algemeen.
        // Standaard UIT (aigfEnabled=false in Settings) → geen enkel effect op
        // de dosering.
        val aigfEnabled = isAigfActive()
        val aigfARawResult = if (aigfEnabled) {
            FclActivitySensitivity.computeComponentA(
                history = FclActivitySensitivity.loadHistoryA(context),
                currentCal24h = input.activityCal24h,
                minPct = getAigfMinPct(),
                maxPct = getAigfMaxPct(),
                nowMs = now.millis
            )
        } else {
            FclActivitySensitivity.AigfResult(
                active = false, aigf = 100.0, rawRatio = 1.0, baselineMedian = 0.0, sampleCount = 0,
                reasonNl = "AIGF staat uit in Settings"
            )
        }
        // ── Vloeiende overgang, component A (14/07/2026) ─────────────
        // lastSmoothedAigfAPct is de waarde die ECHT gebruikt wordt (afterload +
        // status), nooit de ruwe aigfARawResult.aigf rechtstreeks. Bij geen
        // geldige berekening deze cyclus blijft de vorige gladde waarde staan.
        if (aigfARawResult.active) {
            val delta = (aigfARawResult.aigf - lastSmoothedAigfAPct)
                .coerceIn(-AIGF_MAX_STEP_PER_CYCLE_PCT, AIGF_MAX_STEP_PER_CYCLE_PCT)
            lastSmoothedAigfAPct += delta
        }
        val aigfSmoothedAPct = lastSmoothedAigfAPct

        // ── AIGF component B: recente uren, LIVE (16/08/2026, de gebruiker —
        // HERONTWERP, zie uitgebreide kdoc bij lastSmoothedAigfBPct
        // hierboven). Elke cyclus opnieuw berekend en gladgestreken, net als
        // component A hierboven — niet langer gebonden aan het bereiken van
        // AIGF_B_FREEZE_THRESHOLD_FRAC. computeWakeOverlapFrac() hier al
        // live opgevraagd (was voorheen alleen berekend bij het bevriezen
        // verderop) zodat de eerste commit van een episode al een actuele
        // waarde ziet in plaats van de neutrale 100 die tot nu toe gold
        // totdat de dosis-drempel werd gehaald.
        val aigfBWakeOverlapLive = computeWakeOverlapFrac(
            input.daystartTodayMs, now.millis, 4L * 60L * 60L * 1000L
        )
        val aigfBRawResult = if (aigfEnabled) {
            FclActivitySensitivity.computeComponentB(
                history = FclActivitySensitivity.loadHistoryB(context),
                currentCal4h = input.activityCal4h,
                wakeOverlapFrac = aigfBWakeOverlapLive,
                minPct = getAigfMinPct(),
                maxPct = getAigfMaxPct(),
                nowMs = now.millis
            )
        } else {
            FclActivitySensitivity.AigfResult(
                active = false, aigf = 100.0, rawRatio = 1.0, baselineMedian = 0.0, sampleCount = 0,
                reasonNl = "AIGF staat uit in Settings"
            )
        }
        if (aigfBRawResult.active) {
            val delta = (aigfBRawResult.aigf - lastSmoothedAigfBPct)
                .coerceIn(-AIGF_B_MAX_STEP_PER_CYCLE_PCT, AIGF_B_MAX_STEP_PER_CYCLE_PCT)
            lastSmoothedAigfBPct += delta
        }
        episodeAigfBPct = lastSmoothedAigfBPct
        episodeAigfBResult = aigfBRawResult
        episodeAigfBWakeOverlapFrac = aigfBWakeOverlapLive

        if (aigfEnabled) {
            if (aigfARawResult.active) {
                status.append(
                    "AIGF-A (vorige dag)=${"%.1f".format(aigfSmoothedAPct)} (ruw=${"%.1f".format(aigfARawResult.aigf)} " +
                        "ratio=${"%.2f".format(aigfARawResult.rawRatio)} " +
                        "baseline=${"%.0f".format(aigfARawResult.baselineMedian)}kcal/24u " +
                        "n=${aigfARawResult.sampleCount} " +
                        "historie=${"%.1f".format(aigfARawResult.daysOfHistory)}/${"%.0f".format(5.0)}d)\n"
                )
            } else {
                status.append("AIGF-A AAN maar geen verse berekening: ${aigfARawResult.reasonNl} (huidig=${"%.1f".format(aigfSmoothedAPct)})\n")
            }
            if (aigfBRawResult.active) {
                status.append(
                    "AIGF-B (recente uren, live)=${"%.1f".format(episodeAigfBPct)} (ruw=${"%.1f".format(aigfBRawResult.aigf)} " +
                        "ratio=${"%.2f".format(aigfBRawResult.rawRatio)} " +
                        "baseline=${"%.0f".format(aigfBRawResult.baselineMedian)}kcal/4u " +
                        "wakker-aandeel=${"%.0f".format(aigfBWakeOverlapLive * 100.0)}%)\n"
                )
            } else {
                status.append("AIGF-B AAN maar geen verse berekening: ${aigfBRawResult.reasonNl} (huidig=${"%.1f".format(episodeAigfBPct)})\n")
            }
        }

        logRow.guardIobLimited = false
        logRow.guardPeakLimited = false
        logRow.guardMaxSmbLimited = false
        logRow.guardMinDeliverClipped = false
        logRow.guardZoneLimited = false


        // S/T/V/N percentages — actieve waarden uit prefs
        logRow.sterktePct        = preferences.get(IntKey.fcl_vnext_sterkte)
        logRow.timingPct         = preferences.get(IntKey.fcl_vnext_timing)
        logRow.volhoudendheidPct = preferences.get(IntKey.fcl_vnext_volhoudendheid)
        logRow.nachtFactorPct    = DFLearner.getNfLevel(context).toInt()  // nfLevel als proxy (legacy kolom, lage precisie — zie nf_level_geleerd/effectief hieronder)
        logRow.doseDistributionStyle = config.doseDistributionStyle
        logRow.nightResponseStyle    = "NF${config.nfLevel.toInt()}"  // nfLevel als label

        // NF: geleerd vs effectief (incl. handmatige Nacht-Agressiviteit-
        // offset) apart loggen, met volle precisie — i.t.t. nachtFactorPct
        // hierboven (Int, en alleen de geleerde waarde). Pas toegevoegd
        // 19/06/2026 bij het loskoppelen van schuif en geleerde waarde; dat
        // onderscheid was tot nu toe nergens zichtbaar in de log.
        logRow.nfLevelGeleerd    = DFLearner.getNfLevel(context)
        logRow.nfLevelEffectief  = config.nfLevel
        logRow.nachtAggressiviteit = DFLearner.getNachtAggressiviteit(context)

        // De 6 sub-parameters die NF 's nachts daadwerkelijk afleidt
        // (applyNightResponseStyle in FCLvNextConfig.kt) — overdag staan ze
        // op hun ongemoeide basiswaarde (geen NF-effect), 's nachts tonen ze
        // het NF-gemoduleerde resultaat. Tot nu toe alleen impliciet
        // herleidbaar via de formule, nooit rechtstreeks gelogd.
        logRow.nightStagnationDeltaMin        = config.stagnationDeltaMin
        logRow.nightStagnationEnergyBoost     = config.stagnationEnergyBoost
        logRow.nightPersistentAggressionMul   = config.persistentAggressionMul
        logRow.nightCooldownMinutes           = config.smallCorrectionCooldownMinutes
        logRow.nightCorrectionHoldDeltaMax    = config.correctionHoldDeltaMax
        logRow.nightAbsorptionDoseFactor      = config.absorptionDoseFactor

        logRow.bgZone = zoneEnum.name
        logRow.iob = input.currentIOB
        logRow.iobRatio = ctx.iobRatio   // lag-gecorrigeerd via effectiveIobRatio

        // Log IOB-lag compensatie als die actief is (zichtbaar in decision_reason)
        val pendingIobLog = input.pendingBolusU10min
        if (pendingIobLog > 0.05) {
            val rawIobRatio = if (input.maxIOB > 0.0) input.currentIOB / input.maxIOB else 0.0
            status.append(
                "IOB-lag: gerapporteerd=${"%.2f".format(input.currentIOB)}U " +
                    "pending=${"%.2f".format(pendingIobLog)}U " +
                    "effectief=${"%.2f".format(input.currentIOB + pendingIobLog)}U " +
                    "(ratio ${"%.2f".format(rawIobRatio)}→${"%.2f".format(ctx.iobRatio)})\n"
            )
        }

        logRow.slope = ctx.slope
        logRow.accel = ctx.acceleration
        logRow.recentSlope = ctx.recentSlope
        logRow.recentDelta5m = ctx.recentDelta5m
        logRow.consistency = ctx.consistency
        logRow.curveFitR2 = ctx.curveFitR2
        logRow.curveAcceleration = ctx.curveAcceleration

        logRow.watchingFrontloadTriggered = false
        logRow.watchingFrontloadTargetU = 0.0
        logRow.watchingSlopeOk = false
        logRow.watchingDeltaOk = false
        logRow.watchingPeakRiseOk = false
        logRow.watchingIobOk = false


        status.append("S=${preferences.get(IntKey.fcl_vnext_sterkte)} T=${preferences.get(IntKey.fcl_vnext_timing)} V=${preferences.get(IntKey.fcl_vnext_volhoudendheid)} NF=${DFLearner.getNfLevel(context).toInt()}\n")
        status.append("DIST=${config.doseDistributionStyle} NF=${config.nfLevel.toInt()}\n")


        val baseDose = computeBaseDose(input, ctx, config, status)
        val decidedDose = baseDose.decidedDose
        val decision = baseDose.decision
        val energy = baseDose.energy
        val energyTotal = baseDose.energyTotal
        val rawDose = baseDose.rawDose
        val stagnationBoost = baseDose.stagnationBoost

        // ─────────────────────────────────────────────
        // 6️⃣ IOB-remming (centraal, altijd toepassen)
        // ─────────────────────────────────────────────
        // ─────────────────────────────────────────────
        // 6a️⃣ Peak prediction (voor IOB-remming)
        // ─────────────────────────────────────────────


        val mealSignal = detectMealSignal(ctx, config)
        // Peak-estimator mag ook actief worden zonder mealSignal,
        // maar niet bij lage betrouwbaarheid
        if (ctx.consistency < config.minConsistency) {
            peakEstimator.active = false
        }
        val peak = updatePeakEstimate(config, ctx, mealSignal, now)

        // ── IOB-gecorrigeerde pred60 ──────────────────────────────────────
        // Corrigeer de trend-only pred60 met het bekende IOB-effect.
        // Bij een actieve maaltijd werkt carb-absorptie tégen de IOB-drop in,
        // daarom schalen we de correctie af op basis van meal state:
        //   CONFIRMED → 25% (carbs domineren, IOB-drop grotendeels geneutraliseerd)
        //   UNCERTAIN → 50% (onzeker: halve correctie)
        //   NONE      → 100% (geen carbs: volledige IOB-drop verwacht)
        // Dit maakt pred60 realistischer voor rescue-detectie en statusweergave.
        val iobCorrectionFrac = when (mealSignal.state) {
            MealState.CONFIRMED -> 0.25
            MealState.UNCERTAIN -> 0.50
            MealState.NONE      -> 1.00
        }
        pred60 -= peak.futureDrop60 * iobCorrectionFrac
        // Floor: pred60 mag niet onder bgNow zakken bij stijgende trend
        if (ctx.recentDelta5m > 0.02 || ctx.recentSlope > 0.2) {
            pred60 = maxOf(pred60, ctx.input.bgNow)
        }

        val predictedPeak = peak.predictedPeak
        val peakCategory = classifyPeak(predictedPeak)

        // 🍽️ MEAL EPISODE TRACKING (for CSV analysis)
        trackMealEpisode(input, ctx, mealSignal, now, status)

        // ─────────────────────────────────────────────
        // 🧯 DOWN-TREND GATE (short-term trend lockout)
        // ─────────────────────────────────────────────
        val downGate = updateDowntrendGate(ctx, mealSignal, peak, config)
        status.append(downGate.reason + "\n")

        val trend = classifyTrendState(ctx, config, sustainedHighSlopeMinutes, peak.predictedPeak)
        // ↑ sustainedHighSlopeMinutes hier is nog de waarde van een cyclus terug
        // (de update verderop in deze cyclus, bij SUSTAINED RISE TRACKING, is nog
        // niet gebeurd) — zelfde, al gangbare patroon als prevRecentSlopeForBrake.
        status.append(trend.reason + "\n")

        // ─────────────────────────────────────────────
        // 🔴 LONG-SLOPE SAFETY BLOCK (anti-hypo)
        // Blokkeer dosing bij sterke structurele daling,
        // ook als short-term ruis het maskeert.
        //
        // KERING-DETECTIE: het blok wordt opgeheven als BG aantoonbaar keert.
        // Vereist TWEE opeenvolgende stijgende metingen (niet één — sensorspike
        // geeft maar één verhoogde meting, een echte kering geeft twee of meer).
        // ─────────────────────────────────────────────

        val watchingOrConfirmed =
            (peak.state == PeakPredictionState.WATCHING || peak.state == PeakPredictionState.CONFIRMED)

        val allowDespiteLongSlope =
            zoneEnum == BgZone.EXTREME && watchingOrConfirmed && ctx.recentSlope > 0.0

        // Kering-detectie: minimaal 2 opeenvolgende stijgende BG-metingen
        // vereist om het blok op te heffen. Dit filtert sensorspikes eruit
        // (één afwijkende meting) maar herkent een echte BG-kering tijdig.
        val bgHistory = ctx.input.bgHistory
        val bgRisingCount = if (bgHistory.size >= 3) {
            // Tel hoeveel van de laatste metingen aaneengesloten stijgend zijn
            var count = 0
            for (i in bgHistory.indices.reversed().drop(1)) {
                if (i + 1 < bgHistory.size && bgHistory[i].second > bgHistory[i + 1].second) {
                    count++
                } else break
            }
            count
        } else 0
        val confirmedReversal = bgRisingCount >= 2

        val hardNoDelivery =
            downGate.pauseThisCycle ||
                (
                    !allowDespiteLongSlope &&
                        !confirmedReversal &&          // blok opgeheven bij bevestigde kering
                        ctx.slope <= -1.0 &&
                        ctx.recentSlope <= 0.0 &&
                        ctx.recentDelta5m <= 0.0 &&
                        ctx.deltaToTarget <= 3.0 &&
                        ctx.consistency >= 0.55
                    )

        // 9/11/2026: these two stops (SHORT-TERM DIP and LONG-SLOPE BLOCK) were a hard 0 for the whole cycle.
        // Backtest: in 256 cycles of one week, 114 had a BG of 7.5 or higher, and with an IOB ratio below 0.30 the BG
        // stayed at 7.3 to 8.6 for the next hour and never went below 5.7. Now a part of the dose passes when the BG
        // is well above target, the fall is mild and the IOB is low (DowntrendPass, the same weight as the
        // down-trend gate). The cycle goes on and the dose is multiplied by this weight near the end of the cycle.
        // At a weight of 0.02 or lower it is still the old stop.
        // The strength of the experiment "Doorlaat bij lichte daling" (0 = off = the old hard stop, the default).
        val downtrendPassStrength = ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.DOWNTREND_PASS)
        val softHoldPass =
            if (hardNoDelivery) {
                DowntrendPass.weight(ctx.deltaToTarget, ctx.recentSlope, ctx.iobRatio, downtrendPassStrength)
            } else 1.0

        if (hardNoDelivery && softHoldPass <= 0.02) {

            val reason =
                if (downGate.pauseThisCycle && !isMacroRising(ctx, peak, config)) {
                    "SHORT-TERM DIP: recentSlope=${"%.2f".format(ctx.recentSlope)} " +
                        "recentΔ5m=${"%.2f".format(ctx.recentDelta5m)}"
                } else {
                    "LONG-SLOPE BLOCK: slope=${"%.2f".format(ctx.slope)} " +
                        "delta=${"%.2f".format(ctx.deltaToTarget)} rising=${bgRisingCount}"
                }

            status.append("$reason → handoff to AAPS\n")
            // 11/11/2026: log only. No dose was worked out in this cycle, so the stop itself is the top layer.
            doseCutTrace.markHardStop(
                if (reason.startsWith("SHORT-TERM DIP")) "HARD_STOP_SHORT_TERM_DIP" else "HARD_STOP_LONG_SLOPE"
            )
            DoseCutLog.record(context, now.millis, doseCutTrace)

            // ⬇️ LOGROW VULLEN
            logRow.decisionReason = reason
            logRow.finalDose = 0.0
            logRow.commandedDose = 0.0
            logRow.deliveredTotal = 0.0
            logRow.bolus = 0.0
            logRow.basalRate = 0.0
            logRow.shouldDeliver = false

            // ⬇️ LOGGEN

            cycleLogRepository.insert(logRow.toEntity())
            // ⬇️ ÉÉN return

            return FCLvNextAdvice(
                bolusAmount = 0.0,
                basalRate = 0.0,
                shouldDeliver = false,
                effectiveISF = input.effectiveISF,
                targetAdjustment = 0.0,

                predictedPeak = predictedPeak,
                peakBand = peak.peakBand,
                peakState = peak.state.name,
                secondDerivative = ctx.acceleration,

                statusText = status.toString()
            )
        }


// downGate.locked: NIET returnen, maar later dose=0 afdwingen (zie last line)



        status.append(
            "PeakEstimate=${peak.state} " +
                "pred=${"%.2f".format(peak.predictedPeak)} " +
                "cat=$peakCategory " +
                "band=${peak.peakBand} " +
                "maxSlope=${"%.2f".format(peak.maxSlope)} " +
                "mom=${"%.2f".format(peak.momentum)}\n"
        )

        // ✅ Pre-peak commit window: helpt IOB eerder opbouwen vóór de top
        // Sta vroege commits toe bij duidelijke herstel-signalen, ook zonder active episode
        val prePeakCommitWindow =
            (peak.state == PeakPredictionState.WATCHING ||
                (peak.state == PeakPredictionState.IDLE &&
                    ctx.recentSlope >= 1.5 &&
                    ctx.deltaToTarget >= 1.5)) &&
                peak.predictedPeak >= 9.5 &&  // ← Lager, 13.0 is te conservatief
                ctx.consistency >= 0.50 &&      // ← Iets lager
                ctx.iobRatio <= 0.60 &&          // ← Hoger, 0.50 is te strikt bij herstel
                ctx.acceleration >= -0.05         // ← Iets negatief toestaan bij herstel

        status.append("PrePeakCommitWindow=${if (prePeakCommitWindow) "YES" else "NO"}\n")

        // v120 -- VLOEIENDE OVERGANG I.P.V. CATEGORIE-STAFFEL (17/09/2026, de
        // gebruiker) -- was een trapfunctie op basis van peakCategory (NONE/MILD/
        // MEAL/HIGH/EXTREME), met een instant sprong bij elke categorie-grens
        // (9,8/11,8/14,5/17,5 mmol), ongeacht hoe dicht bij de grens de
        // voorspelde piek zat. peakCategory zelf blijft bestaan (elders nog
        // gebruikt voor andere, categorische beslissingen) -- alleen deze
        // boost-waarde wordt nu direct continu op predictedPeak berekend.
        // De ankers zijn een categorie verschoven: de oude waarde van een
        // categorie wordt nu pas bereikt op de grens van de VOLGENDE categorie
        // (bv. de oude MILD-waarde 1,10 wordt nu pas bij 11,8 bereikt, niet meer
        // al bij 9,8) -- daardoor ligt de nieuwe functie op geen enkel punt
        // hoger dan de oude (geverifieerd door terugrekenen op 3 weken data/2
        // gebruikers: max verschil 0,00, min -0,15 -- dus uitsluitend
        // voorzichtiger tijdens de overgang, nooit agressiever).
        val peakIobBoost = interpLinear(
            predictedPeak,
            doubleArrayOf(8.8, 9.8, 11.8, 14.5, 17.5, 18.5),
            doubleArrayOf(1.00, 1.00, 1.10, 1.25, 1.40, 1.55)
        )

        val boostedIobRatio =
            (ctx.iobRatio / peakIobBoost).coerceAtLeast(0.0)

        // 17/07/2026: lineair gemengd i.p.v. harde dag/nacht-knip —
        // zie kdoc bij FCLvNextInput.nightTransitionFraction.
        val iobPower = config.iobPowerDay + input.nightTransitionFraction * (config.iobPowerNight - config.iobPowerDay)
        // 15/11/2026, experiment IOB_RELAX: only looser, weight 0 (default) gives the old factor. See IobRelax.
        val iobFactor = iobRelaxFactor(
            ctx, peakIobBoost, config, iobPower,
            iobDampingFactor(
                iobRatio = boostedIobRatio,
                config = config,
                power = iobPower
            )
        )

        val commitIobFactorRaw = iobDampingFactor(
            iobRatio = ctx.iobRatio,
            config = config,
            power = config.commitIobPower   // NIEUW, milder
        )

        // ── IOB-rem versoepeling bij langdurig hoge BG -- zie kdoc bij
        // SUSTAINED_HIGH_RELIEF_START_MIN hierboven.
        val isSustainedHighDespiteIob =
            (zoneEnum == BgZone.HIGH || zoneEnum == BgZone.EXTREME) &&
                ctx.deltaToTarget >= SUSTAINED_HIGH_MIN_DELTA_TO_TARGET &&
                ctx.iobRatio >= SUSTAINED_HIGH_MIN_IOB_RATIO &&
                ctx.recentDelta5m > -0.05   // niet gebruiken terwijl bg al duidelijk daalt

        if (isSustainedHighDespiteIob) {
            if (sustainedHighDespiteIobSinceAt == null) sustainedHighDespiteIobSinceAt = now
        } else {
            sustainedHighDespiteIobSinceAt = null
        }
        val sustainedHighMinutes = minutesSince(sustainedHighDespiteIobSinceAt, now)
            .let { if (it == Int.MAX_VALUE) 0.0 else it.toDouble() }

        val sustainedHighReliefFrac = SUSTAINED_HIGH_RELIEF_MAX_FRAC * smooth01(
            (sustainedHighMinutes - SUSTAINED_HIGH_RELIEF_START_MIN) /
                (SUSTAINED_HIGH_RELIEF_FULL_MIN - SUSTAINED_HIGH_RELIEF_START_MIN)
        )
        val commitIobFactor =
            (commitIobFactorRaw + (1.0 - commitIobFactorRaw) * sustainedHighReliefFrac)
                .coerceIn(config.iobMinFactor, 1.0)

        if (sustainedHighReliefFrac > 0.0) {
            status.append(
                "IOB-REM VERSOEPELD: sustainedHighMin=${"%.0f".format(sustainedHighMinutes)} " +
                    "relief=${"%.2f".format(sustainedHighReliefFrac)} " +
                    "commitIobFactor ${"%.2f".format(commitIobFactorRaw)} -> ${"%.2f".format(commitIobFactor)}\n"
            )
        }

        logRow.commitIobFactor = commitIobFactor


        // v140/v141: rem op de laatste echte 5-minuten-stap t.o.v. de grootste stap in deze stijging.
        // v141: geldt nu ook voor finalDose (basis-energiepad), niet alleen voor de commit-dosis
        // (9/10 19:28: 0,85 U op de top via dit pad).
        // 16/11/2026, experiment COVER_DECAY: the brake fades out while the BG still needs insulin. See CoverDecay.stepBrakeRelease.
        val stepDecelBrake = coverStepBrake(ctx, run {
            val pts = ctx.input.bgHistory.sortedBy { it.first.millis }.takeLast(STEP_DECEL_WINDOW_READINGS)
            if (pts.size < 3) return@run 1.0
            val steps = pts.zipWithNext().mapNotNull { (a, b) ->
                val dtMin = (b.first.millis - a.first.millis) / 60000.0
                if (dtMin < 2.0 || dtMin > 8.0) null else (b.second - a.second) * 5.0 / dtMin
            }
            if (steps.size < 2) return@run 1.0
            val lastStep = steps.last()
            val maxStep = steps.max()
            if (maxStep < STEP_DECEL_MIN_MAX_STEP) return@run 1.0
            val ratio = (lastStep / maxStep).coerceAtLeast(0.0)
            val frac = smooth01((STEP_DECEL_RATIO_HIGH - ratio) / (STEP_DECEL_RATIO_HIGH - STEP_DECEL_RATIO_LOW))
            val brake = 1.0 - STEP_DECEL_MAX_CUT * frac
            if (brake < 0.99) {
                status.append(
                    "STAP-AFBOUW: ×${"%.2f".format(brake)} (laatste stap ${"%.2f".format(lastStep)} = " +
                        "${"%.0f".format(ratio * 100)}% van max ${"%.2f".format(maxStep)} mmol/5min)\n"
                )
            }
            brake
        })

        val earlyStage = applyEarlyCorrections(
            input, ctx, config, mealSignal, peak, trend, zoneEnum, now, status, logRow, bgHistory,
            decidedDose, iobFactor, iobPower, stepDecelBrake, stagnationBoost, peakIobBoost,
            peakCategory, prePeakCommitWindow
        )
        var accessLevel = earlyStage.accessLevel
        val boostBudgetAddedThisCycle = earlyStage.boostBudgetAddedThisCycle
        val early = earlyStage.early
        val earlyFiredThisCycle = earlyStage.earlyFiredThisCycle
        val earlyResetThisCycle = earlyStage.earlyResetThisCycle
        var finalDose = earlyStage.finalDose
        val hypoNoInsulinProjection = earlyStage.hypoNoInsulinProjection
        val overrideGateWeight = earlyStage.overrideGateWeight
        val postPeak = earlyStage.postPeak
        val recentCurveFitR2Min = earlyStage.recentCurveFitR2Min
        val recentFrontloadSnapshot = earlyStage.recentFrontloadSnapshot
        val suppressForPeak = earlyStage.suppressForPeak
        // ─────────────────────────────────────────────
        // 🟥 HEIGHT ESCALATION (single, smooth factor)
        // ─────────────────────────────────────────────
        // heightEscalationFactor is verwijderd (26/06/2026): de piekdruk-
        // en momentum-logica is geabsorbeerd in effectiveBoostFactor binnen
        // computeEarlyDoseDecision() — zie commentaar aldaar. Eén mechanisme
        // per scenario is beter te onderhouden dan twee ongecoördineerde.


        val persistStage = applyPersistAndMaxSmbCap(
            ctx, now, config, early, peak, trend, logRow, status, finalDose, earlyFiredThisCycle, recentFrontloadSnapshot
        )
        finalDose = persistStage.dose
        val persistResult = persistStage.persistResult
        val persistentOverrideActive = persistStage.persistentOverrideActive

        val gateStage = applyWatchingFrontloadAndCommitGates(
            ctx, config, mealSignal, peak, trend, now, status, logRow, zoneEnum, postPeak,
            predictedPeak, suppressForPeak, hypoNoInsulinProjection, commitIobFactor, finalDose
        )
        finalDose = gateStage.finalDose
        val allowCommitPath = gateStage.allowCommitPath
        var commandedDose = gateStage.commandedDose
        var commandedDoseIsFromCommit = gateStage.commandedDoseIsFromCommit
        val commitAllowed = gateStage.commitAllowed
        val commitFraction = gateStage.commitFraction
        var commitIntendedThisCycle = gateStage.commitIntendedThisCycle
        var didCommitThisCycle = gateStage.didCommitThisCycle
        var lateDecayMul = gateStage.lateDecayMul
        val mealForCommit = gateStage.mealForCommit
        val reentry = gateStage.reentry

        val commitStage = applyMealCommit(
            input, ctx, config, mealSignal, peak, trend, now, status, logRow, downGate, accessLevel,
            aigfEnabled, allowCommitPath, mealForCommit, reentry, commitAllowed, commitFraction,
            commitIobFactor, earlyFiredThisCycle, finalDose, hypoNoInsulinProjection, postPeak,
            prePeakCommitWindow, predictedPeak, recentCurveFitR2Min, stepDecelBrake, peakCategory,
            commandedDose, commandedDoseIsFromCommit, commitIntendedThisCycle, didCommitThisCycle, lateDecayMul
        )
        commandedDose = commitStage.commandedDose
        commandedDoseIsFromCommit = commitStage.commandedDoseIsFromCommit
        commitIntendedThisCycle = commitStage.commitIntendedThisCycle
        didCommitThisCycle = commitStage.didCommitThisCycle
        lateDecayMul = commitStage.lateDecayMul

        // ── Snelle-omslag-veto op het fallback-pad (08/09/2026, de gebruiker) ──
        // AANLEIDING: 7-8/9 22:19-22:29 en 00:59-01:04 — kleine doses (0,13-0,16U)
        // bleven doorlopen terwijl de ruwe BG al niet meer gestegen was, omdat dit
        // NIET via de commit-motor liep (committedDose haalde effectiveMinCommitDose
        // niet) en NIET via de persistente-correctie-functie (persistentOverrideActive).
        // In dat "restpad" viel commandedDose terug op de ongefilterde finalDose uit
        // het energiemodel, die geen enkele omslag-check kent — zelfs niet de
        // langzamere recentSlope/recentDelta5m-check die elders al bestaat (die
        // loopt met vertraging achter de ruwe meting aan, zie ook de WFF-fix
        // hierboven bij watchingRecentReversal).
        //
        // Backtest over 1-8/9 (1999 cycli, alle code-versies): dit pad kwam 22 keer
        // voor waarbij de laatste ruwe BG-meting niet gestegen was terwijl de
        // bestaande, langzamere omslag-check nog niet aansloeg. In alle 22 gevallen
        // bleek de BG er na ook daadwerkelijk gedaald/vlak te blijven (0 gevallen
        // waarin de stijging achteraf alsnog doorzette) — dus 1 niet-gestegen meting
        // is in dit smalle restpad al een betrouwbaar signaal (i.t.t. elders in de
        // code, waar dat te gevoelig voor ruis zou zijn: hier heeft de commit-motor
        // zelf al besloten dat het geen "echte" dosis meer is).
        //
        // Bewust GEEN afhankelijkheid van delta-target of IOB toegevoegd: de
        // bedragen zijn hoe dan ook klein (0,13-0,44U per voorval in de backtest)
        // en de data liet geen betrouwbaar verband zien tussen delta-target op het
        // moment zelf en het risico op een hypo later in dezelfde episode (2 van de
        // 3 hypo-gevallen in de backtest hadden juist een hoge, geen lage
        // delta-target — vermoedelijk domineert de opgebouwde IOB van de hele
        // episode, niet dit laatste restje).
        //
        // persistentOverrideActive expliciet uitgezonderd: die functie is bedoeld
        // om juist door te gaan bij een vlakke, te hoge BG — dat mag deze veto niet
        // raken.
        if (!commandedDoseIsFromCommit &&
            !persistentOverrideActive &&
            mealSignal.state != MealState.NONE
        ) {
            commandedDose = fallbackTurnVeto(ctx, commandedDose, status)
        }

        // ─────────────────────────────────────────────
        // 🎚️ TEMP OVERRIDE (11/09/2026) — zie kdoc bij FclTempOverrideSettings.kt
        // Vaste, ENIGE plek waar de gebruikers-ingestelde tijdelijke op-/
        // afschaling wordt toegepast: precies HIER, na het fallback-omslag-
        // veto-blok en vóór alle veiligheidscontroles hieronder (reserve-pool,
        // hypoProtection x2, topGuard, post-hypo-brake, IOB-plafond,
        // piek-benadering-taper) — die blijven dus onverkort op de
        // al-geschaalde waarde werken. Eén multiplicatie op commandedDose ->
        // gegarandeerd proportioneel (bv. 50% geeft ~50% van wat anders
        // gegeven zou zijn), geen los knopje her en der in de pijplijn.
        // status() zet zelf de opgeslagen active-vlag terug op false zodra de
        // volledige duur verstreken is (auto-expire) -- geen aparte
        // "vergeten uit te zetten"-toestand mogelijk.
        val tempOverrideResult = applyTempOverride(
            ctx, mealSignal, persistentOverrideActive, commandedDoseIsFromCommit, status, now, commandedDose
        )
        commandedDose = tempOverrideResult.dose
        val tempOverrideStatus = tempOverrideResult.status
        tempOverrideActiveThisCycle = tempOverrideStatus.active
        tempOverrideTargetPctThisCycle = tempOverrideStatus.targetPct
        tempOverrideEffectiveMulThisCycle = tempOverrideStatus.effectiveMul
        tempOverrideRemainingMinThisCycle = tempOverrideStatus.remainingMinutes

// ─────────────────────────────────────────────
// 🟧 RESERVE POOL LOGIC
// 1) Reset / TTL
// 2) Controlled release
// 3) Capture (stash)
// ─────────────────────────────────────────────
// 0) TTL + commit reset (houdbaarheid)
        commandedDose = applyHypoAndReserve(
            input, ctx, config, mealSignal, peak, postPeak, predictedPeak, prePeakCommitWindow,
            zoneEnum, overrideGateWeight, commandedDoseIsFromCommit, didCommitThisCycle, logRow, status, now, commandedDose
        )

// ── TOP PLATEAU CONFIRM (hysterese) ──
        val plateauNow =
            ctx.recentSlope <= 0.30 && kotlin.math.abs(ctx.recentDelta5m) <= 0.04

        val risingAgainNow =
            ctx.recentDelta5m >= 0.06 || ctx.recentSlope >= 0.20

        if (risingAgainNow) {
            // zodra fast lane weer stijgt: meteen reset → voorkomt “te laat weer gas”
            topPlateauConfirm = 0
            topPlateauHold = 0
        } else if (plateauNow) {
            topPlateauConfirm = (topPlateauConfirm + 1).coerceAtMost(5)
            topPlateauHold = 2  // houd 2 cycles vast als we eenmaal plateau zagen
        } else {
            // geen plateau, maar hold kan nog even doorlopen
            if (topPlateauHold > 0) topPlateauHold--
            if (topPlateauHold == 0) topPlateauConfirm = 0
        }
        val topPlateauConfirmed = topPlateauConfirm >= 2 || topPlateauHold > 0

        // ── Intent vóór final guards ──
        commandedDose = applyHypoLockoutAndTopGuard(
            input, ctx, config, mealSignal, peak, postPeak, overrideGateWeight, topPlateauConfirmed,
            logRow, status, now, commandedDose
        )

        // ── Voorschot terugnemen (3/12/2026) ────────────────────────────────────────────
        // Zie NewMealPayback. De geleidelijke nieuwe-maaltijd-reset geeft eerder insuline dan de oude regel. Dat deel is
        // een voorschot. Latere doses van dezelfde stijging worden met dat voorschot (plus de extra van de gebruiker)
        // verlaagd. Alleen omlaag, nooit onder 10% van de dosis.
        commandedDose = applyPaybackAndFlatHighExtra(ctx, postPeak, accessLevel, logRow, status, now, commandedDose)

        // ── Post-hypo-rebound rem: activeren + toepassen (24/07/2026, de gebruiker;
        // aangescherpt + ratchet 25/07/2026, de gebruiker) ──────────────────────────
        // Zie kdoc bij POST_HYPO_BRAKE_CATCHUP_RISE en
        // POST_HYPO_BRAKE_ARM_MIN_IOB_RATIO hierboven. Bewust hier, ná beide
        // hypo-checks en topGuard, als allerlaatste stap vóór de resterende
        // bezorg-guards: episodeHypoDebtU kan deze cyclus zelf al opgebouwd
        // zijn (door de eerste hypo-check hierboven), en die opbouw moet dan
        // óók meteen deze cyclus al gelden — niet pas de volgende.
        //
        // AANSCHERPING: naast episodeHypoDebtU>0 nu ook iobRatio>=drempel
        // vereist — zie kdoc bij POST_HYPO_BRAKE_ARM_MIN_IOB_RATIO voor het
        // bewijs dat "elke right-sizing telt mee" te breed was.
        //
        // TWEEDE WAPEN-PAD (10/09/2026, analyse gebruiker — 20:59-incident):
        // episodeHypoDebtU wordt UITSLUITEND opgebouwd als hypoProtection()
        // een gewenste dosis terugschaalt — maar bij een echte, diepe hypo
        // (BgZone.LOW) staat dose_access al hard op BLOCKED, dus er is nooit
        // een voorgestelde dosis om terug te schalen en episodeHypoDebtU
        // blijft op 0. Gevolg: hoe heftiger de hypo, hoe kleiner de kans dat
        // deze rem daarna aanslaat — precies andersom dan bedoeld.
        // Concreet, 20:24 bg=3,4 (BLOCKED, dus episodeHypoDebtU=0), koolhydraten,
        // 20:59 bg=6,7 meal_state=CONFIRMED: een commit van 3,25U kwam ongeremd
        // door, want episodeHypoDebtU=0,00 EN iobRatio=0,22 < 0,25.
        //
        // recentlyLow (zelfde patroon als de bestaande recente-hypo-vrijstelling
        // bij CURVE_FIT_MIN_R2 hierboven, IN_RANGE-tak van computeDoseAccessLevel):
        // was bg in de laatste 9 cycli (~45 min) nog <=4.4? Zo ja, wapen ook
        // zonder episodeHypoDebtU en ZONDER de iobRatio-eis: iobRatio (IOB/
        // maxIOB) is bij dit profiel geen betrouwbare maat voor "genoeg IOB om
        // voorzichtig te zijn" (2,40U IOB gaf hier bijvoorbeeld maar 0,22) —
        // en de vaste bodem (smallCorrectionMaxU) is sowieso klein genoeg om
        // nooit schadelijk te zijn, ook als er weinig IOB is.
        //
        // Bewust GEEN wijziging aan de toepassing/vrijgave hieronder: de
        // geleidelijke-vrijgave-ramp (08/09/2026) reageert al op de ECHTE
        // bg-stijging sinds het aanslaan, dus een doorzettende, echte maaltijd
        // (bv. na een middagdip net onder de 4, gevolgd door eten i.p.v.
        // corrigeren) krijgt hierdoor nog steeds tijdig weer volledige toegang
        // — dit wapen-pad maakt de rem alleen sneller/vaker AAN, nooit langer
        // dicht dan de bestaande vrijgave-logica al toestaat.
        val postHypo = applyPostHypoRebound(
            ctx, config, mealSignal, tempOverrideStatus, logRow, status, now,
            commandedDose, didCommitThisCycle, earlyFiredThisCycle, boostBudgetAddedThisCycle, commitIntendedThisCycle
        )
        commandedDose = postHypo.dose
        val overridePositive = postHypo.overridePositive
        val overrideBrakeSeverity = postHypo.overrideBrakeSeverity

        logCycleDiagnostics(now)

        // ─────────────────────────────────────────────
        // 🧨 LATE-BOLUS HARD BLOCK (avoid hypo after/at peak)
        // If triggered: do NOT deliver now; stash into reserve instead.
        // ─────────────────────────────────────────────
        val lateGuards = applyLateAndPeakGuards(
            input, ctx, config, mealSignal, peak, postPeak, zoneEnum, logRow, status, now,
            commandedDose, commandedDoseIsFromCommit, lateDecayMul, topPlateauConfirmed
        )
        commandedDose = lateGuards.dose
        lateDecayMul = lateGuards.lateDecayMul

        // ─────────────────────────────────────────────
        // ⏩ VROEGE DOSIS BIJ BEVESTIGDE STIJGING (12/10/2026)
        // ─────────────────────────────────────────────
        // Zie kdoc bij FRONTLOAD_*. Staat BEWUST vóór de IOB hard cap en de
        // peak-approach taper hieronder: die blijven dus volledig van kracht.
        // De extra eenheden zijn geen extra insuline over de hele maaltijd: ze komen
        // eerder, en tellen mee in de IOB, zodat de latere afbouw kleiner uitvalt.
        commandedDose = applyEarlyFrontloadAndReboundBuffer(
            ctx, input, mealSignal, postPeak, accessLevel, finalDose, logRow, status, commandedDose
        )

        // ─────────────────────────────────────────────
        // 🛡️ IOB HARD CAP + DYNAMIC OVERSHOOT
        // ─────────────────────────────────────────────



        // Staat BEWUST hier: achter alle remmen, vlak voor de IOB-controles. Zie RiseWithoutDose.
        commandedDose = applyRiseWithoutDose(ctx, config, now, status, commandedDose, logRow.hypoActive)

        // 21/12/2026: achter alle remmen, vlak voor de IOB-controles. Zie RecentDeliveryTaper.
        commandedDose = applyRecentDeliveryTaper(config, now, status, commandedDose)


        commandedDose = applyIobHardCap(ctx, input, postPeak, logRow, status, commandedDose)

        // ─────────────────────────────────────────────
        // 🛡️ AFTERLOAD GUARD: begrens late/nafase dosering
        //
        // Twee lagen die onafhankelijk de dosis schalen:
        //
        // Laag 1 — futureDrop60Scale:
        //   futureDrop60 in mmol (= deltaIob × effectiveISF). Drempel 0.56 mmol.
        //   Bereik 0.56-1.36 mmol, max 80% reductie. Normale frontload heeft
        //   fd60 < 0.10 mmol → guard volledig inactief.
        //
        // Laag 2 — highIobLateWaveScale:
        //   Actief als iob_ratio > 0.70 ÉN > 40 min na maaltijdstart.
        //   Bereik 0.70-1.00, max 60% reductie.
        //
        // Laag 3 — watchingMaxIobRatio verlaging:
        //   Watching stopt eerder als fd60 hoog is — blokkeert grote doses
        //   voordat de afterload guard ze hoeft te schalen.
        // ─────────────────────────────────────────────
        commandedDose = applyAfterloadGuard(
            ctx, peak, logRow, status, now, commandedDose,
            lastBigCommitAtSnapshot, lastBigCommitDoseSnapshot, aigfEnabled, aigfSmoothedAPct
        )


        // ─────────────────────────────────────────────
        // 🔺 SUSTAINED-RISE TOP-UP (24/09/2026, de gebruiker)
        // ─────────────────────────────────────────────
        // Bewust HIER (na alle commit-/peak-/afterload-logica hierboven, vóór
        // de downtrend-gate en de absolute veiligheidscap hieronder) — zo
        // erven een eventuele extra dosis ALLE resterende vangrails, en telt
        // hij niet mee tegen een downtrend-lock (die hoort een echte daling
        // altijd te mogen winnen). commitFraction is pas hier bekend (zie
        // hierboven), dus dit kon niet bij persistCtrl/sustainedRiseCtrl
        // samen met de gewone maaltijd-detectie vroeg in de cyclus.
        //
        // Backtest (24/09/2026, volledige logweek + Rick's log,
        // FCL-V9-Werkversie): met de eis commandedDose<=0,60U deze cyclus
        // (dus het normale systeem zelf al zwak, ondanks commitFraction op
        // het maximum) vuurt dit 2x tijdens de onderbediende nacht van 23/9
        // (~0,6U totaal, Bg bleef daarna nog 20-40 min gewoon licht
        // doorstijgen — geen teken van een dosis vlak vóór een omslag) en 0x
        // in Rick's volledige week (geen enkel vals-positief signaal). Een
        // ruimere versie zonder de commandedDose-eis vuurde wél een paar
        // keer verkeerd: exact op een piek-omslag, of bovenop een toch al
        // grote dosis van het normale systeem — die momenten filtert deze
        // eis er expliciet uit.
        commandedDose = applySustainedRiseAndShortfall(
            ctx, config, mealSignal, postPeak, logRow, status, now,
            commandedDose, commitFraction, suppressForPeak, energyTotal
        )

        // 13/12/2026, experiment FIRST_COMMIT_EXTRA: a fixed extra dose on the first commit of a meal, half of it paid back
        // from the next cycles. Here, so the down-trend gate, the absolute safety cap and the restart block still apply.
        commandedDose = applyFirstCommitExtra(ctx, config, now, status, commandedDose)

        // ─────────────────────────────────────────────
        // 🎯 PRESET EXTRA-INSULINE PORTIES (24/09/2026, de gebruiker; HERZIEN
        // 24/09/2026 ronde 3 — retry + erosie i.p.v. one-shot)
        // ─────────────────────────────────────────────
        // Zie kdoc bij FclTempOverrideSettings.kt (PRESETS-blok) voor de volledige
        // aanleiding en afbouwregels. Bewust op dezelfde late plek als de
        // SUSTAINED-RISE TOP-UP hierboven — "boven op de standaard gedoseerde
        // waarde, dus na alle correcties", letterlijk de eis van de gebruiker.
        // Werkt zowel positief (extra dosis) als negatief (dosis-aftrek, bijv.
        // vóór het sporten): coerceAtLeast(0.0) voorkomt alleen een negatieve
        // TOTALE dosis, de verlaging zelf wordt nooit tegengehouden.
        //
        // RONDE 3: dit is nu alleen de AANVRAAG, niet meer de afrekening. De
        // oude one-shot-versie telde de portie precies 1x op en markeerde 'm
        // meteen als afgeleverd — een negatieve portie zonder iets om van af
        // te trekken (coerceAtLeast(0.0) hieronder) of een positieve portie
        // die de DOWN-TREND GATE/absolute cap/Herstart-blokkade verderop nog
        // (deels) terugzette, verdween zo onherroepelijk. Nu wordt pas vlak
        // vóór "🔟 Execution" — ná al die latere veiligheidsstappen — via een
        // diff van commandedDose afgerekend hoeveel er dit cyclus ECHT is
        // blijven staan (portionRequestBeforeDose/-Amount/-Id hieronder, zie
        // de afrekening verderop in deze functie); het restant blijft
        // gewoon open en wordt een volgende cyclus opnieuw (en, richting het
        // einde van de override, getaperd via erodeOutstandingPortions())
        // aangevraagd.
        // ── IOB-plafond bij afvlakkende stijging (16-17/10/2026) — zie OVR_* constanten ──
        // Gewone dosis (incl. vloer en top-ups) mag de IOB niet verder boven het plafond brengen zolang
        // de stijging afvlakt maar de BG nog stijgt, max OVR_CEIL_WINDOW_MIN min na het zetten, en alleen
        // als de IOB de BG al ruim dekt (OVR_CEIL_MIN_COVER). Geldt voor elke maaltijd. De
        // override-portie komt hieronder daarna en valt er bewust niet onder. Alleen verlagen.
        val ovrArmedAt = ovrCeilArmedAt
        val ovrIobCover = ctx.input.currentIOB * ctx.input.effectiveISF *
            CoverIsf.factor(ctx.input.bgNow, ctx.input.targetBG) /
            maxOf(1.0, ctx.input.bgNow - ctx.input.targetBG)
        if (ovrArmedAt != null && commandedDose > 0.0 &&
            ctx.recentDelta5m > OVR_CEIL_MIN_DELTA5M &&
            ovrIobCover >= OVR_CEIL_MIN_COVER &&
            org.joda.time.Minutes.minutesBetween(ovrArmedAt, now).minutes <= OVR_CEIL_WINDOW_MIN
        ) {
            val ceilingIob = ovrCeilIobU + maxOf(ovrCeilIobU * OVR_CEIL_ALLOWANCE_FRAC, OVR_CEIL_MIN_ALLOWANCE_U)
            val room = (ceilingIob - ctx.input.currentIOB).coerceAtLeast(0.0)
            if (commandedDose > room) {
                status.append(
                    "OVERRIDE PLAFOND: ${"%.2f".format(commandedDose)}→${"%.2f".format(room)}U " +
                        "(IOB ${"%.2f".format(ctx.input.currentIOB)} van plafond ${"%.2f".format(ceilingIob)})\n"
                )
                commandedDose = room
            }
        }

        // 17/12/2026: the request is a part of the pool, chosen from the BG course (see OverridePool).
        val poolRequest = FclTempOverrideSettings.nextDuePortionRequest(context, now.millis)
        val portionRequest = poolRequest?.let { req ->
            val poolMaxU = FclTempOverrideSettings.poolMaxU(context)
            val partU = if (req.requestU > 0.0) {
                OverridePool.requestU(req.requestU, ctx.recentDelta5m, ovrPeakDelta5m, ovrIobCover)
            } else {
                OverridePool.negativeRequestU(req.requestU, poolMaxU)
            }
            if (partU == 0.0) null else req.copy(requestU = partU)
        }
        val portion = PortionState()
        // 5/11/2026 (de gebruiker): na een diepe, recente lage BG gaat een deel van de override-portie niet door.
        // Het restant blijft openstaan en komt in een volgende cyclus opnieuw, als de lage BG ouder is.
        // Alleen een positieve portie; zie OverrideBrakeScale.
        val portionScale = OverrideBrakeScale.portionScale(overridePositive, overrideBrakeSeverity)
        fun scaledPortion(requestU: Double): Double = if (requestU > 0.0) requestU * portionScale else requestU
        if (portionRequest != null) {
            portion.beforeDose = commandedDose
            portion.amount = scaledPortion(portionRequest.requestU)
            portion.brakeCutU = portionRequest.requestU - portion.amount
            portion.id = portionRequest.portionId
            commandedDose = (commandedDose + portion.amount).coerceAtLeast(0.0)
            status.append(
                "PRESET PORTIE AANVRAAG: ${"%+.2f".format(portion.amount)}U " +
                    "(${"%.2f".format(portion.beforeDose)}→${"%.2f".format(commandedDose)}U, " +
                    "portionId=${portion.id})\n"
            )
        }

        // A meal that is already running big gets extra insulin from a small pool of its own, with the release
        // rule of the override. The guards after this point decide what comes through; what does not stays in
        // the pool for the next cycle. Stands down while a manual override is running. See [BigMealBolus].
        var bigMealBeforeDose = 0.0
        var bigMealAskedU = 0.0
        if (portionRequest == null && bigMealFlag > 0.0) {
            val bigMealPoolU = BigMealBolus.poolU(
                config.maxSMB,
                ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.BIG_MEAL_POOL)
            )
            val bigMealRemainingU = (bigMealPoolU - bigMealDeliveredU).coerceAtLeast(0.0)
            val askU = BigMealBolus.releaseU(
                bigMealRemainingU, ctx.recentDelta5m, ovrIobCover, bigMealFlag,
                ExperimentStrengths.factor(context, ExperimentStrengths.Experiment.BIG_MEAL_RELEASE),
                ctx.input.bgNow, bigMealPostHypo
            )
            if (askU > 0.0) {
                bigMealBeforeDose = commandedDose
                bigMealAskedU = askU
                commandedDose = (commandedDose + askU).coerceAtLeast(0.0)
                status.append(
                    "GROTE MAALTIJD AANVRAAG: ${"%+.2f".format(askU)}U " +
                        "(${"%.2f".format(bigMealBeforeDose)}\u2192${"%.2f".format(commandedDose)}U, " +
                        "pot nog ${"%.2f".format(bigMealRemainingU - askU)}U)\n"
                )
            }
        }

        // 17/12/2026: the old rule "cancel the portions after 20 minutes of a low commit fraction" is gone. The pool is
        // released from the BG course by OverridePool, so with no rise nothing is given. A late rise of a long meal
        // can still use the rest of the pool. The pool also fades out in time (erodeOutstandingPortions).

        // Diagnostiek + logTempOverride(): RONDE 3 — de daadwerkelijke
        // afrekening (dus ook de portionAmountU die gelogd wordt) kan pas na
        // de DOWN-TREND GATE/absolute cap/Herstart-blokkade hieronder bekend
        // zijn (zie kdoc bij de portie-aanvraag hierboven), dus dit blok
        // staat nu vlak vóór "🔟 Execution", NA die stappen — zie daar.

        // ─────────────────────────────────────────────
        // 🧯 DOWN-TREND FINAL DOSE GATE (last line of defense)
        commandedDose = applyFinalSafetyGates(
            ctx, config, mealSignal, downGate, downtrendPassStrength, softHoldPass, status, now,
            commandedDose, portion
        )

        // ─────────────────────────────────────────────
        // 🎯 PRESET PORTIE-AFREKENING (24/09/2026, ronde 3 — retry + erosie)
        // ─────────────────────────────────────────────
        // Vlak vóór Execution, ná ALLE resterende mutaties op commandedDose
        // (DOWN-TREND GATE, absolute veiligheidscap, Herstart-blokkade
        // hierboven) is pas bekend hoeveel van de aangevraagde portie DIT
        // cyclus daadwerkelijk is blijven staan. Niets tussen de aanvraag
        // hierboven en dit punt verhoogt commandedDose ooit — alleen deze 3
        // stappen kunnen 'm verlagen/nulzetten — dus het verschil
        // (commandedDose - portionRequestBeforeDose) is exact het effect van
        // de portie, begrensd tot [0, aangevraagd] (positief) resp.
        // [aangevraagd, 0] (negatief) zodat een onafhankelijke reden voor een
        // lagere/hogere commandedDose nooit een groter (of kleiner, verkeerd
        // teken) effect aan de portie toegeschreven krijgt dan hij zelf heeft
        // aangevraagd. Het restant (aangevraagd - geleverd) blijft gewoon in
        // remainingU staan en wordt een volgende cyclus opnieuw (en, richting
        // het einde van de override, getaperd) aangevraagd — zie kdoc bij
        // FclTempOverrideSettings.nextDuePortionRequest()/erodeOutstandingPortions().
        // 5/11/2026: de override-rem (ernst, achtergehouden portie) voor de CSV. Alleen bij een positieve override
        // met een recente lage BG.
        // 6/12/2026: ook als de lage-BG blokkades zijn losgelaten (overrideGateWeight), kolom ovr_gate_weight.
        settleTempOverridePortion(
            now, status, commandedDose, overridePositive, overrideBrakeSeverity, overrideGateWeight,
            portion.beforeDose, portion.amount, portion.id, portion.brakeCutU
        )

        // Only what is still in the dose after the gates above counts against the pool. See [BigMealBolus].
        if (bigMealAskedU > 0.0) {
            val bigMealGivenU = (commandedDose - bigMealBeforeDose).coerceIn(0.0, bigMealAskedU)
            bigMealDeliveredU += bigMealGivenU
            BigMealBolus.addEvent(
                context,
                BigMealBolus.Event(now.millis, bigMealFlag, bigMealAskedU, bigMealGivenU)
            )
            if (kotlin.math.abs(bigMealGivenU - bigMealAskedU) > 0.001) {
                status.append(
                    "GROTE MAALTIJD AFREKENING: ${"%.2f".format(bigMealGivenU)}U geleverd van " +
                        "${"%.2f".format(bigMealAskedU)}U aangevraagd \u2014 restant blijft in de pot\n"
                )
            }
        }

        // ─────────────────────────────────────────────
        // 🔟 Execution: SMB / hybride bolus + basaal
        // ─────────────────────────────────────────────
        val execution = executeDelivery(
            dose = commandedDose,
            hybridPercentage = config.hybridPercentage,
            cycleMinutes = config.deliveryCycleMinutes,
            maxTempBasalRate = config.maxTempBasalRate,
            smallDoseThreshold = config.smallDoseThresholdU
        )
        val deliveredNow = execution.deliveredTotal
        val minDeliveryU = config.minDeliverDose

        // ✅ NEW: als het onder de zichtbare/werkelijke delivery drempel is, behandel als 0
        val effectiveDeliveredNow =
            if (deliveredNow >= minDeliveryU) deliveredNow else 0.0

        // ── RECENT FRONTLOAD TRACKING (28/07/2026, herzien) ────────────
        // Zie kdoc bij recentFrontloadDoseU/recentFrontloadAt hierboven. Los van
        // episodeBoostBudgetU (dat de langlopende afbouw aanstuurt en dus alleen
        // via het early.active-blok bijwerkt, ongewijzigd) — dit is puur het
        // korte-termijn geheugen voor de WFF/EarlyBoost-kruischeck, en vervalt
        // vanzelf na RECENT_FRONTLOAD_WINDOW_MIN minuten.
        if (effectiveDeliveredNow > 0.01) {
            recordRecentFrontload(now, effectiveDeliveredNow)
        }
        // Budget-nasleep (29/07/2026) — zie kdoc bij recentEpisodeCommits
        // hierboven. Zelfde onvoorwaardelijke update-voorwaarde als hierboven
        // (elke daadwerkelijk afgeleverde dosis, ongeacht mechanisme), maar dan
        // in de rollende 90-minuten-som i.p.v. alleen de laatste dosis.
        recordRecentEpisodeCommit(now, effectiveDeliveredNow)

        if (commandedDose > 0.0 && deliveredNow > 0.0 && effectiveDeliveredNow == 0.0) {
            logRow.guardMinDeliverClipped = true
        }


        val effectiveBolus =
            if (deliveredNow >= minDeliveryU) execution.bolus else 0.0

        val effectiveBasalRate =
            if (deliveredNow >= minDeliveryU) execution.basalRate else 0.0

        // ✅ Alleen echte, zichtbare afleveringen loggen
        if (effectiveDeliveredNow >= minDeliveryU) {
            deliveryHistory.addFirst(Triple(now, effectiveDeliveredNow, true))
            while (deliveryHistory.size > MAX_DELIVERY_HISTORY) {
                deliveryHistory.removeLast()
            }
        }




        status.append(
            "DELIVERY: dose=${"%.2f".format(commandedDose)}U " +
                "basal=${"%.2f".format(effectiveBasalRate)}U/h " +
                "bolus=${"%.2f".format(effectiveBolus)}U " +
                "(${config.deliveryCycleMinutes}m)\n"
        )


        // v148: the persist cooldown only blocks the persist dose itself. A commit or an override portion
        // that passed its own guards must be delivered. Before, `should_deliver` was false during a persist
        // cooldown, so the dose was counted as given but never reached the pump (24/10/2026: 8.7 U).
        val shouldDeliver = effectiveDeliveredNow >= minDeliveryU

        // A persist fire that ended with no insulin (a later guard made it zero) must not start a cooldown.
        if (persistResult.fired && !shouldDeliver) {
            persistCtrl.cancelCooldown()
            status.append("PERSIST: fire gave 0 U, cooldown cancelled\n")
        }

        val rescueSignal = updateRescueDetection(
            ctx = ctx,
            now = now,
            config = config,
            deliveredThisCycle = effectiveDeliveredNow,
            pred60 = pred60
        )


        status.append("RESCUE: state=${rescueSignal.state} conf=${"%.2f".format(rescueSignal.confidence)} pred60=${"%.2f".format(rescueSignal.pred60)}\n")
        if (rescueSignal.armed || rescueSignal.confirmed) {
            status.append("RESCUE: ${rescueSignal.reason}\n")
        }



        val minutesSinceCommit =
            if (lastCommitAt != null)
                org.joda.time.Minutes.minutesBetween(lastCommitAt, now).minutes
            else
                -1


        // ─────────────────────────────────────────────
        // Parameter snapshot logging (laagfrequent)
        // ─────────────────────────────────────────────

        profileParamLogger.maybeLog()


        // ─────────────────────────────────────────────
        // CSV logging (analyse / tuning)
        // ─────────────────────────────────────────────

        // ─────────────────────────────────────────────
        // Meal episode CSV fields
        // ─────────────────────────────────────────────

        if (activeMealEpisodeId != -1L && mealEpisodeStartTime != null && mealEpisodeStartBg != null) {

            val minutesSinceStart =
                org.joda.time.Minutes.minutesBetween(mealEpisodeStartTime, now).minutes

            val riseSinceStart =
                ctx.input.bgNow - mealEpisodeStartBg!!

            logRow.mealEpisodeId = activeMealEpisodeId
            logRow.minutesSinceMealStart = minutesSinceStart
            logRow.riseSinceMealStart = riseSinceStart

        } else {

            logRow.mealEpisodeId = -1
            logRow.minutesSinceMealStart = -1
            logRow.riseSinceMealStart = 0.0
        }

        writeCycleLog(
            input, ctx, config, mealSignal, peak, now,
            status, logRow, decision, early, postPeak, downGate,
            accessLevel, rescueSignal, aigfEnabled, aigfARawResult, aigfBRawResult, aigfSmoothedAPct,
            energy, energyTotal, rawDose, stagnationBoost, iobFactor, peakIobBoost,
            boostedIobRatio, predictedPeak, finalDose, commandedDose, commitFraction, lateDecayMul,
            minutesSinceCommit, suppressForPeak, reentry, earlyResetThisCycle, effectiveBolus, effectiveBasalRate,
            effectiveDeliveredNow, shouldDeliver
        )


        // ─────────────────────────────────────────────
        // RETURN
        // ─────────────────────────────────────────────
        return FCLvNextAdvice(
            bolusAmount = effectiveBolus,
            basalRate = effectiveBasalRate,
            shouldDeliver = shouldDeliver,
            effectiveISF = input.effectiveISF,
            targetAdjustment = 0.0,

            predictedPeak = predictedPeak,
            peakBand = peak.peakBand,
            peakState = peak.state.name,
            secondDerivative = ctx.acceleration,

            statusText = status.toString(),

            aigfActive = aigfEnabled,
            aigfAPct = aigfSmoothedAPct,
            aigfAReasonNl = if (aigfARawResult.active) "" else aigfARawResult.reasonNl,
            aigfACurrentCal24h = input.activityCal24h,
            aigfABaselineCal24h = aigfARawResult.baselineMedian,
            aigfADaysOfHistory = aigfARawResult.daysOfHistory,
            aigfBPct = episodeAigfBPct,
            // 16/08/2026: episodeAigfBResult is nu elke cyclus vers gezet
            // (zie kdoc bij lastSmoothedAigfBPct) — de oude "nog geen commit deze
            // episode"-fallback was voor de vorige, per-episode-bevroren opzet.
            aigfBReasonNl = episodeAigfBResult?.let { if (it.active) "" else it.reasonNl } ?: "",
            aigfBCurrentCal4h = input.activityCal4h,
            aigfBBaselineCal4h = episodeAigfBResult?.baselineMedian ?: 0.0,
            aigfBDaysOfHistory = episodeAigfBResult?.daysOfHistory ?: 0.0,
            aigfBWakeOverlapFrac = episodeAigfBWakeOverlapFrac,
            aigfDaystartTodayMs = input.daystartTodayMs
        )
    }
}