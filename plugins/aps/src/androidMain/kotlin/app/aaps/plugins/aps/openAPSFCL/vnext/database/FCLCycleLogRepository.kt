package app.aaps.plugins.aps.openAPSFCL.vnext.database

import android.content.Context
import app.aaps.plugins.aps.openAPSFCL.vnext.CoverDecay
import app.aaps.plugins.aps.openAPSFCL.vnext.CoverIsf
import app.aaps.plugins.aps.openAPSFCL.vnext.DoseCutLog
import app.aaps.plugins.aps.openAPSFCL.vnext.InsulinBudget
import app.aaps.plugins.aps.openAPSFCL.vnext.FclActiveConfigBridge
import app.aaps.plugins.aps.openAPSFCL.vnext.EarlyBoostCap
import app.aaps.plugins.aps.openAPSFCL.vnext.EarlyExperimentLog
import app.aaps.plugins.aps.openAPSFCL.vnext.BigRiseRelaxLog
import app.aaps.plugins.aps.openAPSFCL.vnext.DayPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.LatePot
import app.aaps.plugins.aps.openAPSFCL.vnext.FirstCommitExtra
import app.aaps.plugins.aps.openAPSFCL.vnext.IobRelativeLog
import app.aaps.plugins.aps.openAPSFCL.vnext.NewMealPayback
import app.aaps.plugins.aps.openAPSFCL.vnext.RiseStats
import app.aaps.plugins.aps.openAPSFCL.vnext.RiseWithoutDose
import app.aaps.plugins.aps.openAPSFCL.vnext.InsulinActivityLog
import app.aaps.plugins.aps.openAPSFCL.vnext.NightPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.TempBasalWatchdog
import app.aaps.plugins.aps.openAPSFCL.vnext.BigMealBolus
import app.aaps.plugins.aps.openAPSFCL.vnext.FlatHighCorrection
import app.aaps.plugins.aps.openAPSFCL.vnext.OverrideBrakeScale
import app.aaps.plugins.aps.openAPSFCL.vnext.SlowRiseSupport
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DFLearner
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.EpisodeDetector
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.EpisodeMetricsBuilder
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FrontloadLearner
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerBackup
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclSettingsExport
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.toLogRow
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.database.PostHypoBrakeLogEntity
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.database.ExplosiveRiseLogEntity
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.database.TempOverrideLogEntity
import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.database.VroegeStijgingLogEntity
import app.aaps.plugins.aps.openAPSFCL.vnext.persist.VLearner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

// @ApplicationContext (Hilt) is weg: Metro's graaf levert Context al rechtstreeks (zie ook
// AndroidLoopNotifier.kt, dat "private val context: Context" ook zonder qualifier gebruikt) - er
// is hier maar één Context-binding in de graaf, dus geen qualifier nodig om te disambigueren.
@SingleIn(AppScope::class)
class FCLCycleLogRepository @Inject constructor(
    private val context: Context,
    private val preferences: app.aaps.core.keys.interfaces.Preferences
) {
    private val db by lazy { FCLAnalyzerDatabase.getInstance(context) }
    private val dao by lazy { db.cycleLogDao() }
    private val episodeDao by lazy { db.episodeDao() }
    private val postHypoBrakeDao by lazy { db.postHypoBrakeLogDao() }
    private val explosiveRiseDao by lazy { db.explosiveRiseLogDao() }
    private val tempOverrideDao by lazy { db.tempOverrideLogDao() }
    private val vroegeStijgingDao by lazy { db.vroegeStijgingLogDao() }
    private val scope = CoroutineScope(Dispatchers.IO)

    private val persistDb by lazy {
        app.aaps.plugins.aps.openAPSFCL.vnext.persist.FCLPersistDatabase.getInstance(context)
    }
    private val persistDao by lazy { persistDb.persistEventDao() }

    private var lastCsvExportHour: Int = -1
    private var lastBackupCheckHour: Int = -1
    private var lastLearnerRunHour: Int = -1
    private var lastCgpCalcHour: Int = -1   // berekening elke 2 uur

    /** Slim rows in [fromMs, toMs) for the daily dose summary. */
    suspend fun doseRows(fromMs: Long, toMs: Long): List<CycleDoseRow> =
        dao.getDoseRows(fromMs, toMs)

    fun insert(entity: FCLCycleLogEntity) {
        scope.launch {
            dao.insert(entity)
            pruneOldData()
            maybeExportCsv()
            maybeWriteBackup()
            FclSettingsExport.recordChanges(context, preferences)
            maybeRunLearners()
            maybeCgpCalc()
        }
    }

    /**
     * Log één cyclus van PersistentCorrectionController waarin active==true.
     * Aangeroepen direct vanuit FCLvNext.kt, los van de hoofd-CSV-insert,
     * zodat dit een eigen, klein leerbestand blijft (zie FCLPersistDatabase).
     */
    fun logPersistEvent(entity: app.aaps.plugins.aps.openAPSFCL.vnext.persist.FCLPersistEventEntity) {
        scope.launch {
            persistDao.insert(entity)
            persistDao.deleteOlderThan(
                app.aaps.plugins.aps.openAPSFCL.vnext.persist.FCLPersistDatabase.cutoffMs()
            )
        }
    }

    /**
     * Log de eindstand van de post-hypo-brake per cyclus (26/08/2026) in een
     * eigen, kleine tabel -- zie kdoc bij PostHypoBrakeLogEntity voor de
     * aanleiding. Los van de hoofd-CSV-insert, zelfde fire-and-forget
     * patroon als logPersistEvent() hierboven.
     */
    fun logPostHypoBrake(active: Boolean, armedMinutes: Int, timestampMs: Long) {
        scope.launch {
            postHypoBrakeDao.insert(
                PostHypoBrakeLogEntity(
                    timestampMs = timestampMs,
                    active = active,
                    armedMinutes = armedMinutes
                )
            )
            postHypoBrakeDao.deleteOlderThan(FCLAnalyzerDatabase.cutoffMs())
        }
    }

    /**
     * Log de eindstand van de EXPLOSIVE_RISE-boost per cyclus (3-4/9/2026) in
     * een eigen, kleine tabel -- zie kdoc bij ExplosiveRiseLogEntity voor de
     * aanleiding. Zelfde fire-and-forget patroon als logPostHypoBrake() hierboven.
     */
    fun logExplosiveRise(frac: Double, mul: Double, active: Boolean, projectedMinNoInsulin: Double, timestampMs: Long) {
        scope.launch {
            explosiveRiseDao.insert(
                ExplosiveRiseLogEntity(
                    timestampMs = timestampMs,
                    frac = frac,
                    mul = mul,
                    active = active,
                    projectedMinNoInsulin = projectedMinNoInsulin
                )
            )
            explosiveRiseDao.deleteOlderThan(FCLAnalyzerDatabase.cutoffMs())
        }
    }

    /**
     * Log de eindstand van de Temp Override per cyclus (11/09/2026) in een
     * eigen, kleine tabel -- zie kdoc bij TempOverrideLogEntity voor de
     * aanleiding. Zelfde fire-and-forget patroon als logPostHypoBrake()/
     * logExplosiveRise() hierboven.
     *
     * 24/09/2026 (ronde 3) — +portionAmountU/+pendingExtraU/+presetName: zie
     * kdoc bij TempOverrideLogEntity voor wat elk veld betekent.
     */
    fun logTempOverride(
        active: Boolean,
        targetPct: Int,
        effectiveMul: Double,
        remainingMinutes: Int,
        timestampMs: Long,
        portionAmountU: Double = 0.0,
        pendingExtraU: Double = 0.0,
        presetName: String? = null
    ) {
        scope.launch {
            tempOverrideDao.insert(
                TempOverrideLogEntity(
                    timestampMs = timestampMs,
                    active = active,
                    targetPct = targetPct,
                    effectiveMul = effectiveMul,
                    remainingMinutes = remainingMinutes,
                    portionAmountU = portionAmountU,
                    pendingExtraU = pendingExtraU,
                    presetName = presetName
                )
            )
            tempOverrideDao.deleteOlderThan(FCLAnalyzerDatabase.cutoffMs())
        }
    }

    /**
     * Log de 6 losse voorwaarden van vroegeStijgingBevestigd plus 2 gerelateerde
     * signalen per cyclus (18/09/2026) in een eigen, kleine tabel — zie kdoc bij
     * VroegeStijgingLogEntity voor de aanleiding. Zelfde fire-and-forget patroon
     * als logPostHypoBrake()/logExplosiveRise()/logTempOverride() hierboven.
     */
    fun logVroegeStijging(
        bevestigd: Boolean,
        usedThisEpisode: Boolean,
        rampFrac: Double,
        reentryActive: Boolean,
        recentSensorNoise: Boolean,
        accelDecliningFromRisePeak: Boolean,
        curveConfirmtOmslag: Boolean,
        timestampMs: Long
    ) {
        scope.launch {
            vroegeStijgingDao.insert(
                VroegeStijgingLogEntity(
                    timestampMs = timestampMs,
                    bevestigd = bevestigd,
                    usedThisEpisode = usedThisEpisode,
                    rampFrac = rampFrac,
                    reentryActive = reentryActive,
                    recentSensorNoise = recentSensorNoise,
                    accelDecliningFromRisePeak = accelDecliningFromRisePeak,
                    curveConfirmtOmslag = curveConfirmtOmslag
                )
            )
            vroegeStijgingDao.deleteOlderThan(FCLAnalyzerDatabase.cutoffMs())
        }
    }

    private suspend fun pruneOldData() {
        dao.deleteOlderThan(FCLAnalyzerDatabase.cutoffMs())
    }

    private suspend fun maybeExportCsv() {
        val currentHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (currentHour == lastCsvExportHour) return
        lastCsvExportHour = currentHour
        exportCsvLast7Days()
    }

    /**
     * Dagelijkse backup van de geleerde D/F/V-staat en verwante
     * plugin-interne instellingen (zie FclLearnerBackup.kt, 26/08/2026 —
     * n.a.v. het verlies van deze staat bij de overstap naar de nieuwe
     * telefoon op 20/08/2026). Zelfde uur-gate als maybeExportCsv(); de
     * daadwerkelijke "vandaag al gedaan?"-check zit in
     * FclLearnerBackup.maybeWriteDailyBackup() zelf, dus dit hier is
     * puur om niet elke cyclus een bestand-exists-check te doen.
     */
    private suspend fun maybeWriteBackup() {
        val currentHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (currentHour == lastBackupCheckHour) return
        lastBackupCheckHour = currentHour
        FclLearnerBackup.maybeWriteDailyBackup(context)
    }

    /**
     * Autonoom leerproces — draait eens per uur na de CSV-export.
     *
     * Volgt exact hetzelfde patroon als maybeExportCsv():
     * geen UI, geen user-interactie vereist, werkt volledig op de Room-database.
     *
     * Pipeline:
     *   1. Lees alle LogRows uit de DB (zelfde bron als de Analyzer-screen)
     *   2. EpisodeDetector.detect() — zelfde logica als in de UI
     *   3. EpisodeMetricsBuilder.build() — zelfde logica als in de UI
     *   4. DFLearner.evaluate() — D/F aanpassen + loggen naar FclLearnerLogger
     *   5. FrontloadLearner.evaluate() — REF_WMD aanpassen + loggen
     *      (earlyBoost wordt aangeroepen vanuit DFLearner.evaluate())
     *
     * De learner-cooldowns (minHours, 48u) en weekgrens zorgen ervoor dat
     * de aanpassingen niet te frequent zijn, ook al draait dit elk uur.
     *
     * Bewuste vereenvoudigingen t.o.v. de UI-pipeline:
     * - Geen enrichMetricsWithAdviceState: advice-status is niet relevant voor leren
     * - Geen rescue-classificatie override: rescueConfirmed blijft false
     *   (gebruiker kan rescue-vinkjes zetten via UI; dit beïnvloedt de volgende run)
     * - Geen episode-upsert naar EpisodeDao: dat doet de UI al bij openen
     * - Filter: alleen afgesloten episodes (isComplete=true via EpisodeDetector)
     */
    private suspend fun maybeRunLearners() {
        val currentHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (currentHour == lastLearnerRunHour) return
        lastLearnerRunHour = currentHour

        // Kleine vertraging zodat de learner nooit synchroon met een insert() loopt.
        // Dit voorkomt dat de zware getAll-query de Room-threadpool blokkeert
        // terwijl AAPS zijn 5-minuten berekeningscyclus start.
        kotlinx.coroutines.delay(5_000L)

        runLearners()
    }

    private suspend fun runLearners() {
        // ── Stap 1: lees alleen de laatste 7 dagen (niet getAll) ──────────
        // getSince() is dezelfde query als exportCsvLast7Days gebruikt —
        // beperkt tot ~2000 rows ipv potentieel veel meer bij getAll().
        val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000L
        val entities = dao.getSince(sevenDaysAgo)
        if (entities.size < 10) return

        val allRows = entities.map { it.toLogRow() }

        // ── Stap 2: episode-detectie ──────────────────────────────────────
        val detected = EpisodeDetector.detect(allRows)

        // Verwijder de eerste (mogelijk onvolledige) episode en filter
        // episodes die geen significante dosis bevatten — identiek aan de UI.
        val manualMaxSmb = FclActiveConfigBridge.get()?.manualMaxBolus ?: 1.25
        // 12/07/2026 — zie kdoc bij Fclactiveconfigbridge.Snapshot.manualMaxIob.
        val manualMaxIob = FclActiveConfigBridge.get()?.manualMaxIob ?: 10.0
        // 12/07/2026 — zie kdoc bij Fclactiveconfigbridge.Snapshot.effectiveIsfMmol.
        val effectiveIsfMmol = FclActiveConfigBridge.get()?.effectiveIsfMmol ?: 4.0
        val significantDoseThreshold = manualMaxSmb * 0.80

        val allCleaned = if (detected.size > 1) detected.drop(1) else emptyList()
        if (allCleaned.isEmpty()) return

        // Alleen afgesloten episodes voor het leerproces
        val completedEpisodes = allCleaned.filter { it.isComplete }
        if (completedEpisodes.isEmpty()) return

        // ── Stap 3: metrics bouwen ────────────────────────────────────────
        var episodeMetrics = EpisodeMetricsBuilder.build(completedEpisodes, manualMaxSmb)

        // BUGFIX (20/06/2026): EpisodeMetricsBuilder zet rescueConfirmed
        // altijd op false ("wordt later overschreven vanuit DB") — die
        // overschrijving gebeurde tot nu toe ALLEEN in Fclanalyzerscreen.kt
        // (UI-getriggerd, "Stap 4"), nooit in deze automatische
        // achtergrond-pijplijn. Gevolg: een bevestiging op "Daadwerkelijk
        // genomen: Ja" in de Episode Viewer kwam nooit bij de automatische
        // DFLearner.evaluate()/evaluateEarlyBoost()-aanroep hieronder terecht
        // — de RESCUE_OVERPOWERED-tak (D/F) en de nieuwe nearMissViaRescue-tak
        // (earlyBoostFactor/watchingFrontloadFrac) vuurden hierdoor in de
        // praktijk nooit automatisch af, ook niet na een bevestigd
        // afgewend incident. Hier dezelfde matching als in Fclanalyzerscreen.kt
        // (op Episode.start.toString() == EpisodeEntity.startTs).
        val rescueYesTs = episodeDao.getRescueConfirmedEpisodes().map { it.startTs }.toSet()
        if (rescueYesTs.isNotEmpty()) {
            episodeMetrics = episodeMetrics.mapIndexed { i, m ->
                val ep = completedEpisodes.getOrNull(i)
                if (ep != null && ep.start.toString() in rescueYesTs) m.copy(rescueConfirmed = true) else m
            }
        }

        // ── Stap 4: DFLearner ─────────────────────────────────────────────
        // evaluate() logt altijd (ook bij AUTO_DISABLED/COOLDOWN/etc) via
        // FclLearnerLogger, en past D/F alleen toe als isAutoEnabled=true.
        val latestMetrics = episodeMetrics.lastOrNull()
        // 10/07/2026 — OFF-modus: evaluate() zelf overslaan, niet alleen
        // het toepassen. Voorheen rekende/logde evaluate() altijd, ook bij
        // isAutoEnabled=false — dat voldeed niet meer aan "doet dan echt niks
        // meer" zodra er een expliciete OFF-stand bijkomt naast AUTO/MANUAL.
        //
        // HERZIEN (10/07/2026) — de return-waarde (LearningStep?) werd
        // hier altijd genegeerd. Die bevat de diagnose-code en oude D/F-
        // waarden, nodig voor een leesbare uitleg bij het MANUAL-voorstel
        // (zie FclLearnerUitleg.kt) — vastgelegd in learningStep hieronder.
        // 26/07/2026 — dag/nacht-splitsing: welke as geldt hangt af van
        // de episode zelf (latestMetrics.isNight), niet van "is het nu nacht".
        var learningStep: DFLearner.LearningStep? = null
        if (latestMetrics != null && DFLearner.isEvaluationEnabled(context, latestMetrics.isNight)) {
            learningStep = DFLearner.evaluate(context, latestMetrics, manualMaxSmb = manualMaxSmb, manualMaxIob = manualMaxIob, effectiveIsfMmol = effectiveIsfMmol)
            // Losse leeras voor refLcd (laatste-commit-demping) — zie kdoc
            // bij DFMapping.REF_LCD_DEFAULT en DFLearner.evaluateLateCommitDecay.
            // Bewust een eigen aanroep, niet ondergebracht in evaluate()
            // zelf: dit reageert specifiek op het "te late/te grote laatste
            // commit"-patroon, los van de algehele D/F-balans.
            DFLearner.evaluateLateCommitDecay(context, latestMetrics, manualMaxSmb = manualMaxSmb)
        }

        // ── Stap 5: FrontloadLearner ───────────────────────────────────────
        // Onafhankelijk van DFLearner.isAutoEnabled — logt altijd via
        // FclLearnerLogger (ook bij GOED).
        FrontloadLearner.evaluate(context, episodeMetrics)

        // ── Stap 6: VLearner (Volhoudendheid) ──────────────────────────────
        // Volledig onafhankelijk van episodes — werkt op PERSIST-clusters
        // uit de aparte FCLPersistDatabase. Dekt zowel postprandiale
        // plateaus als nachtelijke persistente hoge BG bij lage IOB.
        val persistEvents = persistDao.getSince(sevenDaysAgo)
        VLearner.evaluate(context, persistEvents, episodeMetrics)

        // ── Stap 7: Automatisch toepassen van alle geleerde waarden ────────
        // D/F/refWmd/refWff/refEb worden na elke leerronde direct via
        // ConfigOverrideWriter actief gemaakt — zonder dat de gebruiker
        // op "Toepassen in AAPS" hoeft te drukken voor de leer-assen.
        // Dit dicht het architecturele gat waarbij evaluateEarlyBoost()
        // refEb bijwerkt maar die waarde nooit in loadFCLvNextConfig()
        // terechtkwam. De "Toepassen in AAPS"-knop blijft alleen voor
        // de agressiviteits-override.
        //
        // HERZIEN (10/07/2026, de gebruiker — Fase 2, Learner MANUAL-modus): de
        // getters hieronder lopen nu buiten de mode-check, want ze zijn
        // hoe dan ook nodig (ook om een voorstel te bouwen bij MANUAL).
        // Alleen het TOEPASSEN (AUTO) vs. VOORSTELLEN (MANUAL) vertakt.
        // OFF: evaluate() zelf draaide al niet (zie isEvaluationEnabled
        // hierboven), dus hier is dan simpelweg niets te doen.
        // 26/07/2026 — zelfde as als Stap 4 hierboven: welke episode
        // net beoordeeld is (latestMetrics?.isNight) bepaalt welke modus
        // hier geldt. Geen latestMetrics (geen episodes deze cyclus) → val
        // terug op de DAG-as, puur zodat er iets zinnigs gebeurt; er is dan
        // toch niets nieuws om toe te passen/voor te stellen.
        val learnerModeIsNight = latestMetrics?.isNight ?: false
        val learnerMode = DFLearner.getMode(context, learnerModeIsNight)
        if (learnerMode != app.aaps.plugins.aps.openAPSFCL.vnext.FclSystemMode.OFF) {
            val d      = DFLearner.getD(context)
            val f      = DFLearner.getF(context)
            val vExtra = DFLearner.getVExtra(context)
            val refWmd = DFLearner.getRefWmd(context)
            val refWff = DFLearner.getRefWff(context)
            val refEb  = DFLearner.getRefEb(context)
            val refPeakBias = DFLearner.getRefPeakBias(context)
            val refLcd = DFLearner.getRefLcd(context)
            val agg    = DFLearner.getAggLevels(context)
            val reason = "D=${"%.3f".format(d)} " +
                "F=${"%.3f".format(f)} " +
                "wmd=${"%.2f".format(refWmd)} " +
                "wff=${"%.2f".format(refWff)} " +
                "eb=${"%.2f".format(refEb)} " +
                "peakBias=${"%.2f".format(refPeakBias)} " +
                "lcd=${"%.2f".format(refLcd)}"

            if (learnerMode == app.aaps.plugins.aps.openAPSFCL.vnext.FclSystemMode.AUTO) {
                // 15/11/2026: a small learner step is held back (dead zone, gradual). The percentages and all
                // parameters are worked out from the same held-back D, F and vExtra, so they stay in line.
                val lastApplied = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal
                    .loadLastApplied(context)
                val eff = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DfDeadZone.effective(
                    last = lastApplied?.let {
                        app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DfDeadZone.Df(it.d, it.f, it.vExtra)
                    },
                    new = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DfDeadZone.Df(d, f, vExtra),
                    agg = agg
                )
                val po = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DFMapping
                    .toParamOverrides(
                        d = eff.d, f = eff.f,
                        refWmd = refWmd, refWff = refWff, refEb = refEb,
                        refPeakBias = refPeakBias, refLcd = refLcd,
                        vExtra = eff.vExtra, agg = agg
                    )
                val stvMap = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.DFMapping
                    .toStvMap(eff.d, eff.f, 85.0, eff.vExtra, agg = agg)

                app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ConfigOverrideWriter
                    .writeWithStvAndParams(
                        stvMap         = stvMap,
                        paramOverrides = po,
                        reason         = "auto-learner: $reason",
                        context        = context,
                        episodeCount   = episodeMetrics.size
                    )

                // 27/07/2026 — ook hier de "laatst toegepast"-snapshot
                // bijwerken (zie FclLearnerPendingProposal.isMeaningfullyDifferent()
                // / Stap 7's MANUAL-tak hieronder): schakel je later van
                // Automatisch naar Handmatig, dan wordt het eerstvolgende
                // MANUAL-voorstel vergeleken tegen wat AUTO hier het laatst
                // heeft geschreven — niet tegen een oude, mogelijk allang
                // ingehaalde handmatige goedkeuring van weken terug.
                app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal.saveLastApplied(
                    context,
                    app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal.Proposal(
                        tsMs = System.currentTimeMillis(),
                        d = eff.d, f = eff.f, vExtra = eff.vExtra,
                        refWmd = refWmd, refWff = refWff, refEb = refEb,
                        refPeakBias = refPeakBias, refLcd = refLcd,
                        agg = agg.strength, aggTiming = agg.timing, aggPersistence = agg.persistence,
                        episodeCount = episodeMetrics.size, reason = reason
                    )
                )

                // 10/07/2026 — zachte convergentie voor de 7 AI-aanpasbare
                // parameters zonder eigen dedicated evaluator (zie kdoc bij
                // DFLearner.convergeTrackedParams). Hergebruikt de po die hierboven
                // toch al vers is berekend — geen dubbele DFMapping-aanroep nodig.
                DFLearner.convergeTrackedParams(
                    context,
                    mapOf(
                        "watchingMinDeltaToTarget" to (po.watchingMinDeltaToTarget ?: 0.0),
                        "commitCooldownMinutes"    to (po.commitCooldownMinutes?.toDouble() ?: 0.0),
                        "earlyBoostMinConfidence"  to (po.earlyBoostMinConfidence ?: 0.0),
                        "earlyBoostMaxCommits"     to (po.earlyBoostMaxCommits?.toDouble() ?: 0.0),
                        "sustainedRiseSlopeMin"    to (po.sustainedRiseSlopeMin ?: 0.0)
                    ),
                    isNight = learnerModeIsNight
                )
            } else {
                // MANUAL (10/07/2026, de gebruiker — Fase 2): voorstel opslaan i.p.v.
                // direct toepassen, en de gebruiker via dezelfde native-
                // notificatie-methode als de AI-adviseur op de hoogte stellen.
                //
                // BUGFIX (27/07/2026): dit draaide voorheen ONVOORWAARDELIJK
                // bij elke episode — ook vlak na een Goedkeuring, wanneer d/f/etc.
                // nog nauwelijks van de zojuist toegepaste waarde waren afgeweken.
                // Gevolg: "die bleef een paar keer komen met hetzelfde advies ook
                // nadat ik het had geaccepteerd" — een technisch NIEUW voorstel
                // met bijna dezelfde getallen, dat de kaart/notificatie opnieuw
                // deed verschijnen. isMeaningfullyDifferent() vergelijkt tegen de
                // laatst toegepaste snapshot (Goedkeuren, of de laatste
                // AUTO-toepassing hierboven) en slaat een niet-wezenlijk-ander
                // voorstel gewoon over — geen save(), geen notificatie. Zodra
                // evaluate() écht iets nieuws heeft geleerd (buiten de kleine
                // marges), komt het voorstel gewoon weer terug.
                if (!app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal.isSnoozed(context) &&
                    app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal.isMeaningfullyDifferent(
                        context, d, f, vExtra, refWmd, refWff, refEb, refPeakBias, refLcd
                    )) {
                    app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal.save(
                        context,
                        app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerPendingProposal.Proposal(
                            tsMs = System.currentTimeMillis(),
                            d = d, f = f, vExtra = vExtra,
                            refWmd = refWmd, refWff = refWff, refEb = refEb,
                            refPeakBias = refPeakBias, refLcd = refLcd,
                            agg = agg.strength, aggTiming = agg.timing, aggPersistence = agg.persistence,
                            episodeCount = episodeMetrics.size,
                            reason = reason,
                            // 10/07/2026 — voor de leesbare uitleg in de kaart
                            // (FclLearnerUitleg). learningStep is null als evaluate()
                            // deze cyclus geblokkeerd werd (cooldown/manual-correction/
                            // te weinig episodes) — dan vallen oldD/oldF terug op de
                            // huidige d/f (geen zichtbare verandering te tonen).
                            diagnose = learningStep?.diagnose ?: "",
                            oldD = learningStep?.oldD ?: d,
                            oldF = learningStep?.oldF ?: f
                        )
                    )
                    app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.FclLearnerNotificationHelper
                        .showPendingProposal(context)
                }
            }
        }

        // ── Stap 8: NachtLearner (NF-schaal, 1-9) ───────────────────────────
        // Evalueert alleen wanneer het NU overdag is (dus ná een afgeronde
        // nacht) — de eigen dagelijkse cooldown in NachtLearner zorgt dat dit
        // ondanks de uurlijkse aanroepfrequentie maar 1x per dag daadwerkelijk
        // een aanpassing doet. Toepassing op AAPS gebeurt binnen NachtLearner
        // zelf, sinds 26/07/2026 gegated door de eigen NACHT-as
        // (DFLearner.isAutoEnabled(context, isNight=true)) i.p.v. de dag-as —
        // zie kdoc in NachtLearner.kt.
        val isNightNow = app.aaps.plugins.aps.openAPSFCL.vnext.FCLvNextDayNightHelper(preferences).isNightNow()
        if (!isNightNow) {
            app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.NachtLearner.maybeLearnNacht(
                context             = context,
                preferences         = preferences,
                repository          = this
            )
        }
    }

    /**
     * Bereken de CGP/PGR-score elke 2 uur over een 14-daags schuifvenster.
     * Het dagpunt van vandaag wordt telkens ververst (upsert).
     * Consistent met de backfill: alle punten zijn 14-daagse vensters.
     */
    /**
     * Bereken elke 2 uur twee reeksen:
     * - 14d-reeks: PGR over 14-daags schuifvenster → lijn + bovenste blok
     * - 24h-reeks: PGR over alleen de afgelopen 24 uur → stippen in grafiek
     */
    private suspend fun maybeCgpCalc() {
        val currentHour = java.util.Calendar.getInstance()
            .get(java.util.Calendar.HOUR_OF_DAY)
        if (currentHour == lastCgpCalcHour) return

        val today = java.time.LocalDate.now().toString()
        val existing14d = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpHistory
            .get14dScores(context)
        val heeftVandaag14d = existing14d.any { s ->
            try {
                java.time.Instant.parse(s.tsUtc)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalDate().toString() == today
            } catch (_: Exception) { false }
        }

        val isEvenHour = currentHour % 2 == 0
        if (!isEvenHour && heeftVandaag14d) return
        lastCgpCalcHour = currentHour

        // Backfill als er nog weinig punten zijn
        if (existing14d.size < 3) backfillCgpHistory()

        val now = System.currentTimeMillis()
        val tsNow = java.time.Instant.now().toString()

        // ── 14-daags schuifvenster ────────────────────────────────────────
        val rows14d = dao.getSince(now - 14L * 24 * 60 * 60 * 1000L)
        val bg14d = rows14d.map { it.glucoseIob.bg }.filter { it > 0.0 }
        if (bg14d.size >= 48) {
            val score14d = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpScoreCalculator
                .calculateFromBg(bg14d, tsNow)
            if (score14d != null) {
                app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpHistory
                    .upsert14dScore(context, score14d)
            }
        }

        // ── 24-uurs dagpunt ───────────────────────────────────────────────
        val rows24h = dao.getSince(now - 24L * 60 * 60 * 1000L)
        val bg24h = rows24h.map { it.glucoseIob.bg }.filter { it > 0.0 }
        if (bg24h.size >= 24) {
            val score24h = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpScoreCalculator
                .calculateFromBg(bg24h, tsNow)
            if (score24h != null) {
                app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpHistory
                    .upsert24hScore(context, score24h)
            }
        }
    }

    /**
     * Backfill: per kalenderdag zowel het 14d-venster als het 24u-dagpunt.
     */
    private suspend fun backfillCgpHistory() {
        val allRows = dao.getAll()
        if (allRows.isEmpty()) return

        val msPerDay = 24L * 60 * 60 * 1000L
        val windowMs14d = 14L * msPerDay

        val days = allRows
            .map { row ->
                java.time.Instant.ofEpochMilli(row.timestampMs)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalDate()
            }
            .distinct().sorted()

        days.forEach { date ->
            val dayEndMs = date.plusDays(1)
                .atStartOfDay(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli()
            val dayStartMs = dayEndMs - msPerDay
            val ts = date.atTime(23, 59, 59)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant().toString()

            // 14d-venster
            val bg14d = allRows
                .filter { it.timestampMs in (dayEndMs - windowMs14d) until dayEndMs }
                .map { it.glucoseIob.bg }.filter { it > 0.0 }
            if (bg14d.size >= 48) {
                val s14d = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpScoreCalculator
                    .calculateFromBg(bg14d, ts)
                if (s14d != null)
                    app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpHistory
                        .upsert14dScore(context, s14d)
            }

            // 24u-dagpunt
            val bg24h = allRows
                .filter { it.timestampMs in dayStartMs until dayEndMs }
                .map { it.glucoseIob.bg }.filter { it > 0.0 }
            if (bg24h.size >= 24) {
                val s24h = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpScoreCalculator
                    .calculateFromBg(bg24h, ts)
                if (s24h != null)
                    app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.CgpHistory
                        .upsert24hScore(context, s24h)
            }
        }
    }



    fun triggerLearnersNow() {
        scope.launch { runLearners() }
    }

    // ── Schrijflocatie + crash-hardening (20/08/2026) ────────────
    // AANLEIDING: overzet naar nieuwe telefoon — de app crashte op ELKE
    // BG-update (FATAL EXCEPTION, hele proces gekilld) met
    // FileNotFoundException: EACCES (Permission denied) op
    // Environment.getExternalStorageDirectory()/Documents/AAPS/ANALYSE.
    // Uit de AndroidManifest.xml bleek de app READ/WRITE_EXTERNAL_STORAGE
    // bewust te verwijderen ("App uses scoped storage / SAF (minSdk 31)") en
    // MANAGE_EXTERNAL_STORAGE nergens aan te vragen.
    // HERZIEN (20/08/2026, uitdrukkelijk verzoek): de gedeelde Documents-map
    // blijft bewust de schrijflocatie — dat is precies waarom dit bestand
    // met een gewone bestandsverkenner te vinden is, voor deze en elke
    // toekomstige gebruiker van de app. De juiste, structurele oplossing zit
    // dus niet hier, maar in de AndroidManifest.xml (buiten deze plugin-map,
    // dus niet in deze levering): MANAGE_EXTERNAL_STORAGE moet daar alsnog
    // worden aangevraagd. Zie de leveringsnotitie voor de exacte
    // manifest-snippet en de resterende stap (permissie via Instellingen of
    // adb toekennen na de rebuild) — zonder die manifest-wijziging zal dit
    // pad op een verse installatie (zoals nu) nog steeds EACCES geven.
    //
    // Daarnaast: de HELE functie blijft in try/catch. Dit bestand is
    // puur diagnostisch (voor de losse CSV-analyse) — nooit dosis-bepalend —
    // dus een schrijffout (schijf vol, onverwachte permissiewijziging, etc.)
    // mag nooit meer de hele closed loop meesleuren in een crash zoals nu
    // gebeurde. Bij een fout wordt alleen deze ene export overgeslagen, met
    // een regel in logcat; de rest van de cyclus (inclusief dosering) gaat
    // gewoon door.
    // Niet meer 'private' (10/09/2026, de gebruiker): de "Upload CSV"-knop in
    // FCLSettingsScreen.kt roept dit nu ook rechtstreeks aan, vóór de upload,
    // zodat er altijd een verse export t/m de laatst beschikbare cyclus wordt
    // verstuurd — voorheen kon de knop tot een uur oude data versturen omdat
    // export en upload losgekoppeld waren (export liep alleen 1x/uur mee in
    // de normale cyclusverwerking, zie maybeExportCsv() hierboven).
    suspend fun exportCsvLast7Days() {
        try {
            exportCsvLast7DaysInternal()
        } catch (e: Exception) {
            android.util.Log.e(
                "FCLCycleLogRepository",
                "exportCsvLast7Days mislukt — export overgeslagen, rest van de cyclus gaat door",
                e
            )
        }
    }

    private suspend fun exportCsvLast7DaysInternal() {
        val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000L
        val rows = dao.getSince(sevenDaysAgo)
        if (rows.isEmpty()) return

        // 26/08/2026 -- post-hypo-brake-diagnostiek staat in een eigen tabel
        // (zie kdoc bij PostHypoBrakeLogEntity); hier op timestampMs samen-
        // voegen tot dezelfde CSV-regel als voorheen, zodat er voor de
        // gebruiker maar een bestand blijft. Elke cyclus die niet vroegtijdig
        // terugkeert (zie FCLvNext.kt) schrijft exact dezelfde now.millis naar
        // beide tabellen, dus een directe match op timestampMs volstaat.
        // Ontbreekt een match (vroegtijdige return, of de rij is ouder dan
        // deze feature) dan is de rem per definitie niet geevalueerd -> false/-1.
        val brakeByTs = postHypoBrakeDao.getSince(sevenDaysAgo).associateBy { it.timestampMs }
        // 3-4/9/2026 -- zelfde patroon, voor de EXPLOSIVE_RISE-boost-diagnostiek
        // (zie kdoc bij ExplosiveRiseLogEntity).
        val explosiveByTs = explosiveRiseDao.getSince(sevenDaysAgo).associateBy { it.timestampMs }
        // 11/09/2026 -- zelfde patroon, voor de Temp Override-diagnostiek
        // (zie kdoc bij TempOverrideLogEntity).
        val tempOverrideByTs = tempOverrideDao.getSince(sevenDaysAgo).associateBy { it.timestampMs }
        // 18/09/2026 -- zelfde patroon, voor de vroegeStijgingBevestigd-
        // diagnostiek (zie kdoc bij VroegeStijgingLogEntity). Deze tabel wordt
        // NIET elke cyclus gevuld (alleen als het commit-blok draait, zie
        // vroegeStijgingBevestigdThisCycle in FCLvNext.kt) -- ontbrekende
        // matches vallen terug op de neutrale defaults hieronder, wat correct
        // is: op zo'n cyclus is dit mechanisme simpelweg niet geëvalueerd.
        val vroegeStijgingByTs = vroegeStijgingDao.getSince(sevenDaysAgo).associateBy { it.timestampMs }
        // 21/09/2026 -- zelfde patroon, voor de PersistentCorrectionController-
        // diagnostiek (zie kdoc bij FCLPersistEventEntity). Deze tabel zit in
        // een eigen database (FCLPersistDatabase, niet FCLAnalyzerDatabase)
        // maar wordt hier op dezelfde manier op timestampMs samengevoegd.
        // Sinds 21/09/2026 wordt hij ELKE cyclus gevuld (niet meer alleen
        // active==true), dus een ontbrekende match betekent hier alleen dat
        // deze rij ouder is dan de feature zelf.
        val persistByTs = persistDao.getSince(sevenDaysAgo).associateBy { it.timestampMs }

        val dir = File(
            android.os.Environment.getExternalStorageDirectory(),
            "Documents/AAPS/ANALYSE"
        )
        dir.mkdirs()
        // 11/07/2026: +2 kolommen (bg_stijgt_nog_fors, commit_nr_used).
        // HERZIEN (12/07/2026): eerder hier hernoemd naar v9, zoals de
        // vaste discipline bij een schema-wijziging voorschrijft (zie
        // FCLvNext_ActivityLog_v1→v2). Op de gebruikers toestel bleek de daadwerkelijk
        // geïnstalleerde app echter gewoon op v8 te zijn blijven schrijven —
        // waarschijnlijk doordat niet elke gewijzigde bestand uit die levering
        // is toegepast, of een eerdere build actief bleef. Op uitdrukkelijk
        // verzoek TERUGGEZET naar v8: nu alsnog naar v9 hernoemen zou de net
        // ontstane nieuwe v8-geschiedenis (vannacht/vanochtend) opnieuw
        // versnipperen over een derde bestand. De twee nieuwe kolommen hierboven
        // blijven wel gewoon actief in de v8-header — alleen de bestandsnaam zelf
        // is niet meegegaan.
        // v9->v10 (16/08/2026) — 3 nieuwe kolommen (aigf_b_pct/
        // aigf_b_active/aigf_b_reason, zie csvHeader() hieronder) bij het
        // HERONTWERP van AIGF component B (dosis-drempel-freeze -> live).
        // LET OP (zie kdoc iets hierboven, 12/07/2026-incident): bij een
        // eerdere v8->v9-hernoeming bleek de daadwerkelijk geinstalleerde
        // app soms toch op de oude bestandsnaam te blijven schrijven — hou
        // hier rekening mee bij het verifieren dat deze build ook echt actief is.
        // v10->v11 (26/08/2026) -- +2 kolommen (post_hypo_brake_active/
        // post_hypo_brake_armed_min, zie csvHeader() hieronder), afkomstig
        // uit de nieuwe, aparte post_hypo_brake_log-tabel (samengevoegd op
        // timestampMs, zie exportCsvLast7DaysInternal() hierboven). LET OP
        // (zelfde punt als bij v9->v10 hierboven): verifieer dat de nieuwe
        // build ook echt actief is, anders blijft het toestel op v10 schrijven.
        // v11->v12 (3-4/9/2026) -- +4 kolommen (explosive_rise_frac/mul/
        // boost_active/projected_min_no_insulin, zie csvHeader() hieronder),
        // afkomstig uit de nieuwe, aparte explosive_rise_log-tabel (zelfde
        // samenvoeg-patroon als post_hypo_brake_log hierboven).
        // v12->v13 (11/09/2026) -- +4 kolommen (temp_override_active/
        // temp_override_target_pct/temp_override_effective_mul/
        // temp_override_remaining_min, zie csvHeader() hieronder), afkomstig
        // uit de nieuwe, aparte temp_override_log-tabel (zelfde samenvoeg-
        // patroon als post_hypo_brake_log/explosive_rise_log hierboven).
        // v13->v14 (18/09/2026) -- +7 kolommen (vroege_stijging_bevestigd/
        // vroege_stijging_used_this_episode/vroege_stijging_ramp_frac/
        // reentry_active/recent_sensor_noise/accel_declining_from_rise_peak/
        // curve_confirmt_omslag, zie csvHeader() hieronder), afkomstig uit de
        // nieuwe, aparte vroege_stijging_log-tabel (zelfde samenvoeg-patroon
        // als post_hypo_brake_log/explosive_rise_log/temp_override_log
        // hierboven). LET OP (12/07/2026-incident, zie hierboven): bewust
        // WEL hernoemd naar v14, want de laatste 3 schema-uitbreidingen
        // (v10->v11, v11->v12, v12->v13) zijn zonder problemen doorgevoerd —
        // controleer na deze levering alsnog dat het toestel echt op v14
        // schrijft en niet op v13 is blijven hangen.
        // v14->v15 (21/09/2026) -- +6 kolommen (persist_active/persist_fired/
        // persist_counter/persist_dose_u/persist_escalation/persist_reason,
        // zie csvHeader() hieronder), afkomstig uit de nieuwe accel/
        // consistency/active/reason-velden op fcl_persist_event (zelfde
        // samenvoeg-patroon als de andere aparte log-tabellen hierboven).
        // LET OP (12/07/2026-incident, zie hierboven): controleer na deze
        // levering alsnog dat het toestel echt op v15 schrijft.
        // v15->v16 (24/09/2026) -- +3 kolommen (temp_override_portion_u/
        // temp_override_pending_extra_u/temp_override_preset_name, zie
        // csvHeader() hieronder), afkomstig uit de nieuwe portionAmountU/
        // pendingExtraU/presetName-velden op temp_override_log (zelfde
        // samenvoeg-patroon als de andere aparte log-tabellen hierboven) —
        // toont de preset-extra-insuline naast het al aanwezige percentage.
        // LET OP (12/07/2026-incident, zie hierboven): controleer na deze
        // levering alsnog dat het toestel echt op v16 schrijft.
        val file = File(dir, "FCLvNext_Log_v16.csv")

        val sep = ";"
        // 23/07/2026 — ts_utc blijft de bron van waarheid (ondubbelzinnig,
        // geen zomer/wintertijd-verwarring in de data zelf); ts_local is puur een
        // extra, leesbare kolom ernaast. Europe/Amsterdam schakelt automatisch
        // CET/CEST — geen handmatige +1/+2-aanpassing nodig.
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
        val fmtLocal = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(java.time.ZoneId.of("Europe/Amsterdam"))

        val capEvents = try { EarlyBoostCap.loadEvents(context) } catch (_: Exception) { emptyList() }
        val flatEvents = try { FlatHighCorrection.loadEvents(context) } catch (_: Exception) { emptyList() }
        val ovrBrakeEvents = try { OverrideBrakeScale.loadEvents(context) } catch (_: Exception) { emptyList() }
        val slowRiseEvents = try { SlowRiseSupport.loadEvents(context) } catch (_: Exception) { emptyList() }
        val coverDecayEvents = try { CoverDecay.loadEvents(context) } catch (_: Exception) { emptyList() }
        val doseCutEvents = try { DoseCutLog.loadEvents(context) } catch (_: Exception) { emptyList() }
        val earlyExperimentEvents = try { EarlyExperimentLog.loadEvents(context) } catch (_: Exception) { emptyList() }
        val iobRelativeEvents = try { IobRelativeLog.loadEvents(context) } catch (_: Exception) { emptyList() }
        val newMealEvents = try { NewMealPayback.loadEvents(context) } catch (_: Exception) { emptyList() }
        val watchdogEvents = try { TempBasalWatchdog.loadEvents(context) } catch (_: Exception) { emptyList() }
        val activityEvents = try { InsulinActivityLog.loadEvents(context) } catch (_: Exception) { emptyList() }
        val nightPlateauEvents = try { NightPlateau.loadEvents(context) } catch (_: Exception) { emptyList() }
        val firstCommitEvents = try { FirstCommitExtra.loadEvents(context) } catch (_: Exception) { emptyList() }
        val bigRiseEvents = try { BigRiseRelaxLog.loadEvents(context) } catch (_: Exception) { emptyList() }
        val dayPlateauEvents = try { DayPlateau.loadEvents(context) } catch (_: Exception) { emptyList() }
        val riseWithoutDoseEvents = try { RiseWithoutDose.loadEvents(context) } catch (_: Exception) { emptyList() }
        val latePotEvents = try { LatePot.loadEvents(context) } catch (_: Exception) { emptyList() }
        val bigMealEvents = try { BigMealBolus.loadEvents(context) } catch (_: Exception) { emptyList() }
        // The personal reference as it is now (it changes slowly), for the relative cover column.
        val coverReference = try { InsulinBudget.reference(context) } catch (_: Exception) { Double.NaN }

        file.bufferedWriter().use { writer ->
            writer.write(csvHeader(sep))
            writer.newLine()
            rows.forEach { row ->
                val brake = brakeByTs[row.timestampMs]
                val explosive = explosiveByTs[row.timestampMs]
                val tempOverride = tempOverrideByTs[row.timestampMs]
                val vroegeStijging = vroegeStijgingByTs[row.timestampMs]
                val persist = persistByTs[row.timestampMs]
                writer.write(
                    row.toCsvLine(
                        sep, fmt, fmtLocal,
                        brake?.active ?: false, brake?.armedMinutes ?: -1,
                        explosive?.frac ?: 0.0, explosive?.mul ?: 1.0,
                        explosive?.active ?: false, explosive?.projectedMinNoInsulin ?: -1.0,
                        tempOverride?.active ?: false, tempOverride?.targetPct ?: 100,
                        tempOverride?.effectiveMul ?: 1.0, tempOverride?.remainingMinutes ?: -1,
                        tempOverride?.portionAmountU ?: 0.0, tempOverride?.pendingExtraU ?: 0.0,
                        (tempOverride?.presetName ?: "").replace(";", ","),
                        vroegeStijging?.bevestigd ?: false, vroegeStijging?.usedThisEpisode ?: false,
                        vroegeStijging?.rampFrac ?: 0.0, vroegeStijging?.reentryActive ?: false,
                        vroegeStijging?.recentSensorNoise ?: false,
                        vroegeStijging?.accelDecliningFromRisePeak ?: false,
                        vroegeStijging?.curveConfirmtOmslag ?: false,
                        persist?.active ?: false, persist?.fired ?: false,
                        persist?.persistentCounter ?: 0, persist?.doseU ?: 0.0,
                        persist?.escalationFactor ?: 1.0, persist?.reason ?: "",
                        capEvents, flatEvents, ovrBrakeEvents,
                        slowRiseEvents, coverDecayEvents, doseCutEvents, coverReference, earlyExperimentEvents, iobRelativeEvents,
                        newMealEvents, watchdogEvents, activityEvents, nightPlateauEvents, firstCommitEvents, bigRiseEvents,
                        dayPlateauEvents, riseWithoutDoseEvents, latePotEvents, bigMealEvents
                    )
                )
                writer.newLine()
            }
        }

        // Statistics per rise (3/12/2026): second file, made from the same rows. See RiseStats.
        try {
            val samples = rows.map {
                RiseStats.Sample(it.timestampMs, it.glucoseIob.bg, it.glucoseIob.iob, it.delivery.finalDose, it.trends.recentSlope)
            }
            File(dir, "FCLvNext_Stijgingen.csv").bufferedWriter().use { w ->
                w.write(RiseStats.header(sep))
                w.newLine()
                RiseStats.find(samples).forEach { r ->
                    w.write(RiseStats.line(sep, r, fmt.format(java.time.Instant.ofEpochMilli(r.startMs)), newMealEvents))
                    w.newLine()
                }
            }
        } catch (e: Exception) {
            // The rise statistics are extra: never break the main export
        }
    }

    suspend fun getRecent(limit: Int) = dao.getRecent(limit)
    suspend fun getSince(fromMs: Long) = dao.getSince(fromMs)
    suspend fun getRowsInRange(fromMs: Long, toMs: Long) = dao.getInRange(fromMs, toMs)
    suspend fun count() = dao.count()
    suspend fun getAll() = dao.getAll()

    /** Zie kdoc bij [FCLCycleLogDao.getLastDelivery]. */
    suspend fun getLastDelivery() = dao.getLastDelivery()

    /** Zie kdoc bij [FCLCycleLogDao.getRecentDeliveries]. */
    suspend fun getRecentDeliveries(limit: Int) = dao.getRecentDeliveries(limit)
}

// ── CSV header — exact gelijk aan FCLvNextCsvLogger ────────────────────── FCL
// 05/07/2026: FCLCycleLogEntity is herstructureerd in @Embedded-
// groepen (zie doc-comment bij FCLCycleLogEntity.kt) — de kolomnamen in de
// CSV blijven ONGEWIJZIGD (Room "plat" de groepen terug uit tot dezelfde
// kolommen), alleen de Kotlin-veldtoegang hieronder gaat nu via de
// group-objecten, bijv. `row.slope` is nu `row.trends.slope`.

private fun csvHeader(sep: String): String = listOf(
    // ── META / TIJD ──
    "schema_version", "ts_utc", "ts_local", "code_version", "app_restart_this_cycle",
    // ── GLUCOSE / CONTEXT ──
    "bg_mmol", "target_mmol", "delta_target", "iob", "iob_ratio", "bg_zone", "is_night",
    "dose_access",
    // ── DOSIS-OVERZICHT (vooraan voor snel screenen) — pre-guards t/m reserve ──
    "desired_dose_pre_guards", "final_dose", "commanded_dose", "delivered_total", "bolus",
    "basal_u_h", "real_delivered_basal_u", "real_delivered_bolus_u", "profile_basal_u_h",
    "should_deliver", "external_bolus_u", "reserve_u", "reserve_action", "reserve_delta_u",
    "reserve_age_min",
    // ── TRENDS ──
    "slope", "accel", "recent_slope", "recent_delta5m", "consistency", "curve_fit_r2",
    "curve_acceleration", "topping_out_boost",
    // ── MAALTIJD-EPISODE IDENTITEIT ──
    "meal_episode_id", "minutes_since_meal_start", "rise_since_meal_start", "meal_state",
    "commit_fraction", "minutes_since_commit", "decision_reason",
    // ── PIEK-SCHATTER ──
    "peak_state", "predicted_peak", "peak_iob_boost", "effective_iob_ratio", "peak_max_slope",
    "peak_momentum", "peak_rise_since_start", "peak_episode_active", "suppress_for_peak",
    "absorption_active", "reentry_signal", "predicted_peak_ballistic", "future_drop_60",
    "peak_floor_active", "peak_floor_value", "h_eff", "iob_scale_used", "v_used",
    // ── WATCHING FRONTLOAD ──
    "watching_frontload_triggered", "watching_frontload_target_u", "watching_slope_ok",
    "watching_delta_ok", "watching_peak_rise_ok", "watching_iob_ok", "pred_margin_to_watching",
    // ── EARLY BOOST ──
    "early_stage", "early_confidence", "early_target_u", "sustained_high_slope_min",
    "early_boost_active", "early_boost_count", "early_boost_factor", "early_reset_this_cycle",
    // ── DOSERINGSBESLISSING (kern) — energiemodel t/m commit-uitkomst ──
    "normal_dose", "raw_dose", "iob_factor", "energy_base", "energy_total", "effective_isf",
    "gain", "commit_allowed", "effective_commit_allowed", "base_commit_fraction",
    "commit_zone_factor", "commit_iob_factor", "commit_postpeak_factor",
    "commit_raw_plateau_penalty", "commit_aggression_mul", "commit_dose_raw", "commit_dose_final",
    "late_decay_mul", "episode_commit_nr", "commit_nr_used", "episode_peak_commit_u",
    "bg_stijgt_nog_fors",
    // ── GUARDS & AFTERLOAD-REMMEN — alles wat de dosis ná de commit-beslissing nog kan afremmen ──
    "guard_iob_limited", "guard_peak_limited", "guard_maxsmb_limited", "guard_mindeliver_clipped",
    "guard_zone_limited", "afterload_fd60_scale", "afterload_high_iob_scale",
    "iob_overshoot_factor", "peak_approach_factor", "peak_approach_active",
    "explosive_rise_frac", "explosive_rise_mul", "explosive_rise_boost_active", "projected_min_no_insulin",
    "peak_iob_brake_active", "topguard_active", "topguard_cap_factor", "top_plateau_confirmed",
    "burst_delivered_10m", "burst_cap_10m", "burst_remaining_10m", "iob_margin_to_brake",
    "iob_margin_to_lockout", "pred_margin_to_target", "slope_margin_to_brake", "suppress_reason",
    "lockout_reason", "commit_block_reason", "dose_suppressed_u", "downtrend_locked",
    "sensor_blip_active", "stagnation_active", "stagnation_boost",
    // ── HYPO / VEILIGHEID ──
    "hypo_active", "hypo_projected_bg", "hypo_debt_u", "post_hypo_brake_active",
    "post_hypo_brake_armed_min",
    // ── TRAJECTORY ──
    "trajectory_factor", "trajectory_hard_block",
    // ── RESCUE ──
    "pred60", "rescue_state", "rescue_confidence", "rescue_reason",
    // ── AGRESSIE-TUNING / STIJL ──
    "meal_aggression_a", "meal_aggression_mul", "meal_aggression_reason", "sterkte_pct",
    "timing_pct", "volhoudendheid_pct", "nacht_factor_pct", "doseDistributionStyle",
    "nightResponseStyle",
    // ── NACHT-SPECIFIEK ──
    "nf_level_geleerd", "nf_level_effectief", "nacht_aggressiviteit", "night_stagnation_delta_min",
    "night_stagnation_energy_boost", "night_persistent_aggression_mul", "night_cooldown_min",
    "night_correction_hold_delta_max", "night_absorption_dose_factor",
    "accel_decline_since_uncertain",
    // ── AIGF ──
    "aigf_pct", "aigf_active", "aigf_reason", "aigf_b_pct", "aigf_b_active", "aigf_b_reason",
    "aaps_multiplier",
    // ── ACTIVITEIT (stappen) ──
    "activity_active", "activity_insulin_pct", "activity_target_adjust",
    // ── DOSEERRUIMTE ──
    "iob_headroom",
    // ── TEMP OVERRIDE (11/09/2026, +portion/+pending/+preset 24/09/2026) ──
    "temp_override_active", "temp_override_target_pct", "temp_override_effective_mul",
    "temp_override_remaining_min", "temp_override_portion_u", "temp_override_pending_extra_u",
    "temp_override_preset_name",
    // ── VROEGE STIJGING DIAGNOSTIEK (18/09/2026) ──
    "vroege_stijging_bevestigd", "vroege_stijging_used_this_episode", "vroege_stijging_ramp_frac",
    "reentry_active", "recent_sensor_noise", "accel_declining_from_rise_peak", "curve_confirmt_omslag",
    // ── PERSISTENT CORRECTION DIAGNOSTIEK (21/09/2026) ──
    "persist_active", "persist_fired", "persist_counter", "persist_dose_u", "persist_escalation",
    "persist_reason",
    // ── IOB-DEKKING (19/10/2026) — afgeleid uit bg/target/iob/effective_isf, zie CoverIsf ──
    "cover_isf_factor", "iob_cover_static", "iob_cover_dyn", "iob_cover_mmol",
    // ── PLAFOND VROEGE BOOST (2/11/2026) — alleen gevuld in cycli waarin het plafond of de dekking-demping ingreep ──
    "early_uncapped_u", "early_cap_u", "early_cover_weight",
    "flat_high_u", "flat_high_excess", "flat_high_weight",
    "ovr_brake_severity", "ovr_brake_portion_cut_u", "ovr_gate_weight",
    "slow_rise_u", "slow_rise_weight",
    // ── COVER DECAY (10/11/2026) — see CoverDecay. iob_per_need is worked out from bg/target/iob/slope/recent_slope
    // for every cycle. The other three are 0,00 in cycles where the experiment did not change the decay. ──
    "cover_decay_iob_per_need", "cover_decay_old_mul", "cover_decay_new_mul", "cover_decay_rel_cover",
    "cover_decay_delta_u",
    // ── DOSE CUT TRACE (11/11/2026) — see DoseCutTrace. Log only. Empty / 0,00 when no layer cut the dose by 0,02 U or more.
    // rel_cover is worked out for every cycle: iob_per_need / the personal reference (as it is at export). 0,00 without a reference.
    "top_cut_layer", "top_cut_u", "total_cut_u", "rel_cover",
    // ── EARLY EXPERIMENTS (15/11/2026) — see EarlyExperimentLog. Log only. 0 when the experiment did nothing in this cycle.
    "exp_t1_bonus_u", "exp_early_alert_hit",
    // ── IOB RELATIVE (15/11/2026) — see IobRelativeLog. Log only. 0,00 when there is no personal reference or almost no IOB.
    "iob_ratio_rel", "iob_factor_rel", "step_decel_brake",
    // ── COVER DECAY, still needs insulin (15/11/2026) — see CoverDecay.needsWeight. 0,00 / 0,00 / 1,00 when the experiment
    // did not use it in this cycle. cover_floor_mul = floor under the late-commit decay, cover_omslag_scale < 1 = the
    // post-peak cut was scaled down.
    "cover_needs_weight", "cover_floor_mul", "cover_omslag_scale",
    // ── IOB RELAX experiment (15/11/2026) — see IobRelax. iob_relax_weight = weight of the relative cover in this cycle
    // (0,00 = off), iob_factor_original = the IOB factor before the experiment (the iob_factor column is the factor used).
    "iob_relax_weight", "iob_factor_original",
    // step_decel_brake_original = the step brake before the cover decay experiment let it fade (16/11/2026). The
    // step_decel_brake column is the value used. 0,00 when unknown.
    "step_decel_brake_original",
    // New meal payback (3/12/2026): weight of the gradual reset, advance given, dose taken back, balance after the cycle (U).
    "newmeal_w", "newmeal_advance_u", "newmeal_payback_u", "newmeal_saldo_u",
    // Temp basal watchdog (3/12/2026): 1 when the timer cancelled the temp basal that this cycle set (no new cycle came in
    // time), and the rate (U/h) that was running then. See TempBasalWatchdog.
    "watchdog_cancel", "watchdog_rate_uh",
    // Log only (4/12/2026): AAPS insulin activity (U/min, same model as the yellow graph line) and the IOB that acts in the
    // next 60 minutes. See InsulinActivityLog.
    "insulin_activity", "iob_next60",
    // Night plateau experiment (4/12/2026): the weight of the card in this cycle (0 to 1, 0 = nothing), the quality that the
    // card learned (0.3 to 1.0), the dose (U) that the release of the TAPER CLAMP added, and 1 when the card was locked
    // after a low BG. See NightPlateau.
    "night_plateau_w", "night_plateau_q", "night_plateau_released_u", "night_plateau_locked",
    // Extra first commit experiment (13/12/2026): the extra dose given in this cycle (U) and the part taken back (U). See FirstCommitExtra.
    "first_commit_extra_u", "first_commit_payback_u",
    // Big rise relax experiment (15/12/2026): how much the brake factor went up (0 to 1) and the extra dose (U) of this cycle.
    // See BigRiseRelaxLog.
    "big_rise_relax_brake", "big_rise_relax_u",
    // Day plateau experiment (17/12/2026): the weight (0 to 1) and the extra dose (U) of this cycle. See DayPlateau.
    // day_plateau_hang_min (20/12/2026): how many minutes the BG had been hanging in that cycle. Was day_plateau_cut_u.
    "day_plateau_score", "day_plateau_u", "day_plateau_hang_min",
    // Late pot, card 9 (18/12/2026): the pot (U), the room left in it (U) and the cut of this cycle (U). See LatePot.
    "late_pot_u", "late_pot_room_u", "late_pot_cut_u",
    // Flat trough (19/12/2026): the trough weight of the flat route, 0 to 1. 0 means the trough came the old way
    // (a fall of 1.0 mmol), or there was no trough at all. See FlatTrough.
    "flat_trough_w",
    // rise_nodose_* (20/12/2026): the card for a rise that gets no insulin. See RiseWithoutDose.
    "rise_nodose_u", "rise_nodose_min",
    // Big meal bolus, card 14 (25/12/2026): how wide the card stood open (0 to 1), what it asked for (U) and what
    // was left of that after all the guards (U). All 0,00 in cycles where the card did nothing. See BigMealBolus.
    "big_meal_flag", "big_meal_asked_u", "big_meal_given_u"
).joinToString(sep)

// ── CSV regel — delta_target afgeleid als bg - target ────────────────────

private fun FCLCycleLogEntity.toCsvLine(
    sep: String,
    fmt: DateTimeFormatter,
    fmtLocal: DateTimeFormatter,
    postHypoBrakeActive: Boolean,
    postHypoBrakeArmedMinutes: Int,
    explosiveRiseFrac: Double,
    explosiveRiseMul: Double,
    explosiveRiseBoostActive: Boolean,
    projectedMinNoInsulin: Double,
    tempOverrideActive: Boolean,
    tempOverrideTargetPct: Int,
    tempOverrideEffectiveMul: Double,
    tempOverrideRemainingMinutes: Int,
    tempOverridePortionAmountU: Double,
    tempOverridePendingExtraU: Double,
    tempOverridePresetName: String,
    vroegeStijgingBevestigd: Boolean,
    vroegeStijgingUsedThisEpisode: Boolean,
    vroegeStijgingRampFrac: Double,
    reentryActive: Boolean,
    recentSensorNoise: Boolean,
    accelDecliningFromRisePeak: Boolean,
    curveConfirmtOmslag: Boolean,
    persistActive: Boolean,
    persistFired: Boolean,
    persistCounter: Int,
    persistDoseU: Double,
    persistEscalation: Double,
    persistReason: String,
    capEvents: List<EarlyBoostCap.Event>,
    flatEvents: List<FlatHighCorrection.Event>,
    ovrBrakeEvents: List<OverrideBrakeScale.Event>,
    slowRiseEvents: List<SlowRiseSupport.Event>,
    coverDecayEvents: List<CoverDecay.Event>,
    doseCutEvents: List<DoseCutLog.Event>,
    coverReference: Double,
    earlyExperimentEvents: List<EarlyExperimentLog.Event> = emptyList(),
    iobRelativeEvents: List<IobRelativeLog.Event> = emptyList(),
    newMealEvents: List<NewMealPayback.Event> = emptyList(),
    watchdogEvents: List<TempBasalWatchdog.Event> = emptyList(),
    activityEvents: List<InsulinActivityLog.Event> = emptyList(),
    nightPlateauEvents: List<NightPlateau.Event> = emptyList(),
    firstCommitEvents: List<FirstCommitExtra.Event> = emptyList(),
    bigRiseEvents: List<BigRiseRelaxLog.Event> = emptyList(),
    dayPlateauEvents: List<DayPlateau.Event> = emptyList(),
    riseWithoutDoseEvents: List<RiseWithoutDose.Event> = emptyList(),
    latePotEvents: List<LatePot.Event> = emptyList(),
    bigMealEvents: List<BigMealBolus.Event> = emptyList()
): String {
    val latePotEvent = LatePot.nearest(latePotEvents, timestampMs, LatePot.CSV_TOLERANCE_MS)
    val bigMealEvent = BigMealBolus.nearest(bigMealEvents, timestampMs, BigMealBolus.CSV_TOLERANCE_MS)
    val dayPlateauEvent = DayPlateau.nearest(dayPlateauEvents, timestampMs, DayPlateau.CSV_TOLERANCE_MS)
    val riseWithoutDoseEvent =
        RiseWithoutDose.nearest(riseWithoutDoseEvents, timestampMs, RiseWithoutDose.CSV_TOLERANCE_MS)
    val bigRiseEvent = BigRiseRelaxLog.nearest(bigRiseEvents, timestampMs, BigRiseRelaxLog.CSV_TOLERANCE_MS)
    val firstCommitEvent = FirstCommitExtra.nearest(firstCommitEvents, timestampMs, FirstCommitExtra.CSV_TOLERANCE_MS)
    val activityEvent = InsulinActivityLog.nearest(activityEvents, timestampMs, InsulinActivityLog.CSV_TOLERANCE_MS)
    val nightPlateauEvent = NightPlateau.nearest(nightPlateauEvents, timestampMs, NightPlateau.CSV_TOLERANCE_MS)
    val watchdogEvent = TempBasalWatchdog.nearest(watchdogEvents, timestampMs, TempBasalWatchdog.CSV_TOLERANCE_MS)
    val newMealEvent = NewMealPayback.nearest(newMealEvents, timestampMs, NewMealPayback.CSV_TOLERANCE_MS)
    val iobRelativeEvent = IobRelativeLog.nearest(iobRelativeEvents, timestampMs, IobRelativeLog.CSV_TOLERANCE_MS)
    val earlyExperimentEvent = EarlyExperimentLog.nearest(earlyExperimentEvents, timestampMs, EarlyExperimentLog.CSV_TOLERANCE_MS)
    val doseCutEvent = DoseCutLog.nearest(doseCutEvents, timestampMs, DoseCutLog.CSV_TOLERANCE_MS)
    val coverDecayEvent = CoverDecay.nearest(coverDecayEvents, timestampMs, CoverDecay.CSV_TOLERANCE_MS)
    val slowRiseEvent = SlowRiseSupport.nearest(slowRiseEvents, timestampMs, SlowRiseSupport.CSV_TOLERANCE_MS)
    val ovrBrakeEvent = OverrideBrakeScale.nearest(ovrBrakeEvents, timestampMs, OverrideBrakeScale.CSV_TOLERANCE_MS)
    val capEvent = EarlyBoostCap.nearest(capEvents, timestampMs, EarlyBoostCap.CSV_TOLERANCE_MS)
    val flatEvent = FlatHighCorrection.nearest(flatEvents, timestampMs, FlatHighCorrection.CSV_TOLERANCE_MS)
    val ts = fmt.format(Instant.ofEpochMilli(timestampMs))
    val tsLocal = fmtLocal.format(Instant.ofEpochMilli(timestampMs))
    val deltaTarget = glucoseIob.bg - glucoseIob.target
    val coverFactor = CoverIsf.factor(glucoseIob.bg, glucoseIob.target)
    val coverStatic = glucoseIob.iob * model.effectiveISF / (glucoseIob.bg - glucoseIob.target).coerceAtLeast(0.5)

    fun d2(v: Double) = "%.2f".format(v)
    fun d3(v: Double) = "%.3f".format(v)
    fun bg1(v: Double) = "%.1f".format(v)
    fun bool(v: Boolean) = v.toString()

    return listOf(
        // ── META / TIJD ──
        schemaVersion, ts, tsLocal, context.codeVersion, bool(context.appRestartThisCycle),
        // ── GLUCOSE / CONTEXT ──
        bg1(glucoseIob.bg), bg1(glucoseIob.target), d2(deltaTarget), d2(glucoseIob.iob),
        d2(glucoseIob.iobRatio), glucoseIob.bgZone, bool(context.isNight), glucoseIob.doseAccess,
        // ── DOSIS-OVERZICHT (vooraan voor snel screenen) — pre-guards t/m reserve ──
        d2(model.desiredDosePreGuards), d2(delivery.finalDose), d2(delivery.commandedDose),
        d2(delivery.deliveredTotal), d2(delivery.bolus), d2(delivery.basalRate),
        d2(delivery.realDeliveredBasalU), d2(delivery.realDeliveredBolusU), d2(delivery.profileBasalUH),
        bool(delivery.shouldDeliver), d2(delivery.externalBolusU), d2(reserve.reserveU),
        reserve.reserveAction, d2(reserve.reserveDeltaU), reserve.reserveAgeMin,
        // ── TRENDS ──
        d2(trends.slope), d2(trends.accel), d2(trends.recentSlope), d2(trends.recentDelta5m),
        d2(trends.consistency), d3(trends.curveFitR2), d2(trends.curveAcceleration),
        d3(trends.toppingOutBoost),
        // ── MAALTIJD-EPISODE IDENTITEIT ──
        "fcl_intern", mealEpisode.minutesSinceMealStart, d2(mealEpisode.riseSinceMealStart),
        mealEpisode.mealState, d2(mealEpisode.commitFraction), mealEpisode.minutesSinceCommit,
        peak.decisionReason,
        // ── PIEK-SCHATTER ──
        peak.peakState, bg1(peak.predictedPeak), d2(peak.peakIobBoost), d2(peak.effectiveIobRatio),
        d2(peak.peakMaxSlope), d2(peak.peakMomentum), d2(peak.peakRiseSinceStart),
        bool(peak.peakEpisodeActive), bool(peak.suppressForPeak), bool(peak.absorptionActive),
        bool(peak.reentrySignal), bg1(peakInternals.predictedPeakBallistic), bg1(peakInternals.futureDrop60),
        bool(peakInternals.peakFloorActive), bg1(peakInternals.peakFloorValue), d2(peakInternals.hEff),
        d2(peakInternals.iobScaleUsed), d2(peakInternals.vUsed),
        // ── WATCHING FRONTLOAD ──
        bool(watching.watchingFrontloadTriggered), d2(watching.watchingFrontloadTargetU),
        bool(watching.watchingSlopeOk), bool(watching.watchingDeltaOk), bool(watching.watchingPeakRiseOk),
        bool(watching.watchingIobOk), d2(marges.predMarginToWatching),
        // ── EARLY BOOST ──
        mealEpisode.earlyStage, d2(mealEpisode.earlyConfidence), d2(mealEpisode.earlyTargetU),
        d2(mealEpisode.sustainedHighSlopeMinutes), bool(mealEpisode.earlyBoostActive),
        mealEpisode.earlyBoostCount, d2(mealEpisode.earlyBoostFactor),
        bool(doseerruimte.earlyResetThisCycle),
        // ── DOSERINGSBESLISSING (kern) — energiemodel t/m commit-uitkomst ──
        d2(model.normalDose), d2(model.rawDose), d2(model.iobFactor), d2(model.energyBase),
        d2(model.energyTotal), d2(model.effectiveISF), d2(model.gain), bool(forensic.commitAllowed),
        bool(forensic.effectiveCommitAllowed), d2(forensic.baseCommitFraction),
        d2(forensic.commitZoneFactor), d2(forensic.commitIobFactor), d2(forensic.commitPostPeakFactor),
        d2(forensic.commitRawPlateauPenalty), d2(forensic.commitAggressionMul), d2(forensic.commitDoseRaw),
        d2(forensic.commitDoseFinal), d2(forensic.lateDecayMul), forensic.episodeCommitNr,
        forensic.commitNrUsed, d2(forensic.episodePeakCommitU), bool(forensic.bgStijgtNogFors),
        // ── GUARDS & AFTERLOAD-REMMEN — alles wat de dosis ná de commit-beslissing nog kan afremmen ──
        bool(guards.guardIobLimited), bool(guards.guardPeakLimited), bool(guards.guardMaxSmbLimited),
        bool(guards.guardMinDeliverClipped), bool(guards.guardZoneLimited),
        d2(peakBenadering.afterloadFutureDrop60Scale), d2(peakBenadering.afterloadHighIobLateScale),
        d2(forensic.iobOvershootFactor), d2(peakBenadering.peakApproachFactor),
        bool(doseerruimte.peakApproachActive),
        d2(explosiveRiseFrac), d2(explosiveRiseMul), bool(explosiveRiseBoostActive), d2(projectedMinNoInsulin),
        bool(peakBenadering.peakIobBrakeActive),
        bool(topGuard.topGuardActive), d2(topGuard.topGuardCapFactor), bool(topGuard.topPlateauConfirmed),
        d2(burst.burstDelivered10m), d2(burst.burstCap10m), d2(burst.burstRemaining10m),
        d2(marges.iobMarginToBrake), d2(marges.iobMarginToLockout), d2(marges.predMarginToTarget),
        d2(marges.slopeMarginToBrake), suppress.suppressReason, suppress.lockoutReason,
        suppress.commitBlockReason, d2(doseerruimte.doseSuppressedU), bool(doseerruimte.downtrendLocked),
        bool(doseerruimte.sensorBlipActive), bool(stagnation.stagnationActive),
        d2(stagnation.stagnationBoost),
        // ── HYPO / VEILIGHEID ──
        bool(hypo.hypoActive), bg1(hypo.hypoProjectedBg), d2(hypo.hypoDebtU), bool(postHypoBrakeActive),
        postHypoBrakeArmedMinutes,
        // ── TRAJECTORY ──
        d2(forensic.trajectoryFactor), bool(forensic.trajectoryHardBlock),
        // ── RESCUE ──
        d2(rescue.pred60), rescue.rescueState, d2(rescue.rescueConfidence), rescue.rescueReason,
        // ── AGRESSIE-TUNING / STIJL ──
        d2(aggression.mealAggressionA), d2(aggression.mealAggressionMul),
        aggression.mealAggressionReason.replace(";", ","), context.sterktePct, context.timingPct,
        context.volhoudendheidPct, context.nachtFactorPct, context.doseDistributionStyle,
        context.nightResponseStyle,
        // ── NACHT-SPECIFIEK ──
        d2(delivery.nfLevelGeleerd), d2(delivery.nfLevelEffectief), delivery.nachtAggressiviteit,
        d3(delivery.nightStagnationDeltaMin), d3(delivery.nightStagnationEnergyBoost),
        d3(delivery.nightPersistentAggressionMul), delivery.nightCooldownMinutes,
        d2(delivery.nightCorrectionHoldDeltaMax), d3(delivery.nightAbsorptionDoseFactor),
        d3(delivery.accelDeclineSinceUncertain),
        // ── AIGF ──
        d2(delivery.aigfPct), bool(delivery.aigfActive), delivery.aigfReason, d2(delivery.aigfBPct),
        bool(delivery.aigfBActive), delivery.aigfBReason, d2(delivery.aapsMultiplier),
        // ── ACTIVITEIT (stappen) ──
        bool(delivery.activityActive), d2(delivery.activityInsulinPct), d2(delivery.activityTargetAdjust),
        // ── DOSEERRUIMTE ──
        d2(doseerruimte.iobHeadroom),
        // ── TEMP OVERRIDE (11/09/2026, +portion/+pending/+preset 24/09/2026) ──
        bool(tempOverrideActive), tempOverrideTargetPct, d2(tempOverrideEffectiveMul),
        tempOverrideRemainingMinutes, d2(tempOverridePortionAmountU), d2(tempOverridePendingExtraU),
        tempOverridePresetName,
        // ── VROEGE STIJGING DIAGNOSTIEK (18/09/2026) ──
        bool(vroegeStijgingBevestigd), bool(vroegeStijgingUsedThisEpisode), d2(vroegeStijgingRampFrac),
        bool(reentryActive), bool(recentSensorNoise), bool(accelDecliningFromRisePeak),
        bool(curveConfirmtOmslag),
        // ── PERSISTENT CORRECTION DIAGNOSTIEK (21/09/2026) ──
        bool(persistActive), bool(persistFired), persistCounter, d2(persistDoseU),
        d2(persistEscalation), persistReason.replace(";", ","),
        // ── IOB-DEKKING (19/10/2026) ──
        // Afgeleid bij het exporteren, dus geen extra kolommen in de database. De factor komt uit de curve
        // van de versie die de CSV maakt; de ruwe bg/target/iob/effective_isf staan er ook in.
        d3(coverFactor), d2(coverStatic), d2(coverStatic * coverFactor), d2(glucoseIob.iob * model.effectiveISF * coverFactor),
        // ── PLAFOND VROEGE BOOST (2/11/2026) ── 0,00 / 0,00 / 0,00 als het plafond deze cyclus niets deed. Zie EarlyBoostCap.
        d2(capEvent?.uncappedU ?: 0.0), d2(capEvent?.capU ?: 0.0), d2(capEvent?.coverWeight ?: 0.0),
        // ── VLAKKE-HOOG CORRECTIE (4/11/2026) ── 0,00 als er deze cyclus niets extra is gegeven. Zie FlatHighCorrection.
        d3(flatEvent?.doseU ?: 0.0), d2(flatEvent?.excess ?: 0.0), d2(flatEvent?.weight ?: 0.0),
        // ── OVERRIDE-REM (5/11/2026) ── 0,00 / 0,00 zonder positieve override of zonder recente lage BG. Zie OverrideBrakeScale.
        d2(ovrBrakeEvent?.severity ?: 0.0), d2(ovrBrakeEvent?.portionCutU ?: 0.0), d2(ovrBrakeEvent?.gateWeight ?: 0.0),
        // ── EXPERIMENT TRAGE MAALTIJD (6/11/2026) ── 0,00 als er deze cyclus niets is gedaan. Zie SlowRiseSupport.
        d3(slowRiseEvent?.doseU ?: 0.0), d2(slowRiseEvent?.weight ?: 0.0),
        // ── COVER DECAY (10/11/2026) ── The first is worked out at export, so no extra column in the database. See CoverDecay.
        d3(CoverDecay.iobPerNeed(glucoseIob.iob, glucoseIob.bg - glucoseIob.target, trends.slope, trends.recentSlope)),
        d2(coverDecayEvent?.oldMul ?: 0.0), d2(coverDecayEvent?.newMul ?: 0.0), d2(coverDecayEvent?.relativeCover ?: 0.0),
        d3(coverDecayEvent?.deltaU ?: 0.0),
        // ── DOSE CUT TRACE (11/11/2026) ── see DoseCutTrace. rel_cover = iob_per_need / personal reference.
        doseCutEvent?.layer ?: "", d3(doseCutEvent?.topCutU ?: 0.0), d3(doseCutEvent?.totalCutU ?: 0.0),
        d3(
            if (coverReference.isNaN() || coverReference <= 0.0) 0.0
            else CoverDecay.iobPerNeed(glucoseIob.iob, glucoseIob.bg - glucoseIob.target, trends.slope, trends.recentSlope) / coverReference
        ),
        // ── EARLY EXPERIMENTS (15/11/2026) ── see EarlyExperimentLog.
        d3(earlyExperimentEvent?.t1BonusU ?: 0.0), (earlyExperimentEvent?.alertHit ?: 0).toString(),
        // ── IOB RELATIVE (15/11/2026) ── see IobRelativeLog.
        d3(iobRelativeEvent?.ratioRel ?: 0.0), d3(iobRelativeEvent?.factorRel ?: 0.0), d3(iobRelativeEvent?.stepBrake ?: 0.0),
        // ── COVER DECAY, still needs insulin (15/11/2026) ── see CoverDecay.
        d3(coverDecayEvent?.needsWeight ?: 0.0), d3(coverDecayEvent?.floorMul ?: 0.0), d3(coverDecayEvent?.omslagScale ?: 1.0),
        // ── IOB RELAX experiment (15/11/2026) ── see IobRelax.
        d3(iobRelativeEvent?.relaxWeight ?: 0.0), d3(iobRelativeEvent?.factorOriginal?.takeUnless { it.isNaN() } ?: 0.0),
        d3(iobRelativeEvent?.stepBrakeOriginal?.takeUnless { it.isNaN() } ?: 0.0),
        // ── NEW MEAL PAYBACK (3/12/2026) ── see NewMealPayback.
        d3(newMealEvent?.weight ?: 0.0), d3(newMealEvent?.advanceU ?: 0.0),
        d3(newMealEvent?.paybackU ?: 0.0), d3(newMealEvent?.balanceU ?: 0.0),
        // ── TEMP BASAL WATCHDOG (3/12/2026) ── see TempBasalWatchdog.
        if (watchdogEvent != null) "1" else "0", d2(watchdogEvent?.rateUh ?: 0.0),
        // ── INSULIN ACTIVITY (4/12/2026) ── see InsulinActivityLog.
        "%.4f".format(activityEvent?.activity ?: 0.0), d3(activityEvent?.iobNext60 ?: 0.0),
        // ── NIGHT PLATEAU (4/12/2026) ── see NightPlateau.
        d3(nightPlateauEvent?.weight ?: 0.0), d3(nightPlateauEvent?.quality ?: 0.0),
        d3(nightPlateauEvent?.releasedU ?: 0.0), if (nightPlateauEvent?.locked == true) "1" else "0",
        // ── EXTRA FIRST COMMIT (13/12/2026) ── see FirstCommitExtra.
        d3(firstCommitEvent?.extraU ?: 0.0), d3(firstCommitEvent?.paybackU ?: 0.0),
        // ── BIG RISE RELAX (15/12/2026) ── see BigRiseRelaxLog.
        d3(bigRiseEvent?.brakeGiven ?: 0.0), d3(bigRiseEvent?.givenU ?: 0.0),
        // ── DAY PLATEAU (17/12/2026) ── see DayPlateau.
        d3(dayPlateauEvent?.score ?: 0.0), d3(dayPlateauEvent?.extraU ?: 0.0), d3(dayPlateauEvent?.hangMin ?: 0.0),
        // ── LATE POT, CARD 9 (18/12/2026) ── see LatePot.
        d3(latePotEvent?.potU ?: 0.0), d3(latePotEvent?.roomU ?: 0.0), d3(latePotEvent?.cutU ?: 0.0),
        // -- FLAT TROUGH (19/12/2026) -- see FlatTrough. Rides along on the new-meal event.
        d3(newMealEvent?.flatTroughW ?: 0.0),
        // -- RISE WITHOUT DOSE, CARD 10 (20/12/2026) -- see RiseWithoutDose.
        d3(riseWithoutDoseEvent?.extraU ?: 0.0), d3(riseWithoutDoseEvent?.minutes ?: 0.0),
        // -- BIG MEAL BOLUS, CARD 14 (25/12/2026) -- see BigMealBolus.
        d2(bigMealEvent?.flag ?: 0.0), d3(bigMealEvent?.askedU ?: 0.0), d3(bigMealEvent?.givenU ?: 0.0)
    ).joinToString(sep)
}