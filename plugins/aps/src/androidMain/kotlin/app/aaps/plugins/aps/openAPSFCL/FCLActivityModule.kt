package app.aaps.plugins.aps.openAPSFCL

import android.content.Context
import android.content.SharedPreferences
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.keys.StringKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.plugins.aps.openAPSFCL.vnext.logging.FclActivityTypeCache
import org.joda.time.DateTime

/**
 * FCL Activity Module
 *
 * Verantwoordelijkheden:
 * - uitlezen stappen uit persistenceLayer
 * - retentiebeheer
 * - berekening ISF-percentage en target-aanpassing
 *
 * Instelling: AAN of UIT (StringKey.fcl_vnext_activity_behavior = "ON" / "OFF").
 * De vroegere vier standen (OFF / LIGHT / NORMAL / STRONG) zijn samengevoegd
 * tot één AAN-stand met vaste parameters (29/06/2026):
 *
 *   maxRetention   = 5    (voorheen NORMAL)
 *   insulinPercent = 60%  (voorheen NORMAL)
 *   targetAdjust   = 2.0  (voorheen NORMAL)
 *
 * Reden: de intensiteitsdetectie ([3] hieronder) regelt het effect al
 * automatisch op basis van het werkelijke aantal stappen — een aparte
 * LIGHT/STRONG instelling voegde geen betekenisvolle extra sturing toe.
 * Een rustige wandeling bereikt maxRetention toch niet volledig en krijgt
 * daardoor automatisch een proportioneel kleiner ISF- en target-effect.
 *
 * Wijzigingen 28/06/2026:
 *
 * [1] GELEIDELIJKE ISF-AFBOUW NA WANDELING
 *     Na een wandeling werkt insuline tijdelijk sterker dan normaal door
 *     verhoogde doorbloeding en glycogeenverbruik. De ISF-aanpassing
 *     (insulinPercentage) bouwt nu geleidelijk af via de retentieteller:
 *
 *       retention=5/5 → 60%   retention=3/5 → 72%
 *       retention=1/5 → 88%   retention=0/5 → 100%
 *
 *     Het target valt direct terug naar 0.0 zodra retention=0.
 *
 * [2] IOB-AFHANKELIJK TARGET BIJ AFBOUW
 *     Direct na uitdoven retentie: +0.5 mmol target als iobRatio > 0.25
 *     en de retentie < POST_ACTIVITY_BUFFER_MIN geleden is gestopt.
 *     Voorkomt dat het systeem agressief bijgeeft terwijl insuline nog
 *     extra werkt door verhoogde post-wandeling gevoeligheid.
 *
 * [3] TWEE STAP-INTENSITEITEN: RUSTIG vs ACTIEF
 *     Rustige wandeling (125–300 stap/5min): trager opbouwen, sneller afbouwen.
 *     Actieve wandeling (>300 stap/5min): sneller opbouwen, normaal afbouwen.
 */
class FCLActivityModule(
    private val preferences: Preferences,
    private val persistenceLayer: PersistenceLayer,
    context: Context
) {

    // ─────────────────────────────────────────
    // VASTE PARAMETERS (voorheen NORMAL preset)
    // ─────────────────────────────────────────

    private val MAX_RETENTION    = 5
    private val INSULIN_PERCENT  = 60.0   // % bij volledig actieve retentie
    private val TARGET_ADJUST    = 2.0    // mmol/L bij volledig actieve retentie

    // 09/07/2026 — onderscheid korte wandelingen (hond uitlaten, 2-4x/dag,
    // ~15-20 min) van lange wandelingen (1x/1-2 weken, doel van deze functie: een
    // koek/banaan tijdens het lopen mag niet als een echte maaltijd worden
    // gecorrigeerd, wat later een hypo zou geven). De ISF-afbouw (insulinPerc)
    // blijft bij ELKE herkende activiteit direct actief — alleen de TARGET-
    // verhoging wacht tot de wandeling dit lang heeft aangehouden. Bewust een
    // vaste vuistwaarde, geen aparte instelling — kan later alsnog een eigen
    // preference worden als dit in de praktijk bijstelling nodig blijkt.
    //
    // 31/12/2026 (de gebruiker): van 30 naar 15 minuten, en dat geldt voor
    // fietsen en hardlopen net zo goed als voor wandelen. AANLEIDING: op
    // 31/12 werd om 10:04 ON_BICYCLE herkend op 100% en begon de ISF-afbouw
    // meteen (100% naar 60% in vijf stappen), maar het target ging pas om
    // 10:35 van 5,4 naar 7,4. In die dertig minuten ertussen is 1,05 E
    // gegeven bij een afstand tot target van 3,0 en 3,3 mmol; met het
    // verhoogde target was die afstand 1,0 en 1,3 geweest.
    // WAAROM NIET METEEN: de gebruiker fietst ook korte stukken, de stad in
    // en terug, en dat duurt ongeveer een kwartier. Daar hoeft het target
    // niet direct omhoog. Vijftien minuten dekt dus zowel het hondenrondje
    // als het ritje naar de stad, en laat een echte tocht wel op tijd mee-
    // schuiven. De reden om bij een kort rondje te wachten blijft dus staan,
    // alleen de grens ligt lager.
    private val LONG_WALK_MIN_DURATION_MIN = 15L

    // ─────────────────────────────────────────
    // RESULT
    // ─────────────────────────────────────────

    data class ActivityResult(
        val insulinPercentage: Double,  // bijv 80 = 80% (lager = meer ISF)
        val targetAdjust: Double,       // mmol/L extra op target
        val isActive: Boolean,
        val log: String
    )

    // ─────────────────────────────────────────
    // STATE
    // ─────────────────────────────────────────

    private var consecutiveStepTriggers = 0
    private var consecutiveLowTriggers  = 0

    private val prefs: SharedPreferences =
        context.getSharedPreferences("FCL_Activity_State", Context.MODE_PRIVATE)

    /** Vastgehouden voor de typedetectie hieronder. Bewust de application context, die lekt niet. */
    private val appContext: Context = context.applicationContext

    private val STEP_DATA_TIMEOUT_MIN    = 15L
    private val POST_ACTIVITY_BUFFER_MIN = 30L

    // Stap-drempels [3]
    private val THRESHOLD_LIGHT  = 125   // onder deze waarde: inactief
    private val THRESHOLD_ACTIVE = 300   // boven deze waarde: actieve wandeling

    // ── Inspannende activiteit uit de typedetectie (29/12/2026, de gebruiker) ──
    // Fietsen levert nauwelijks stappen, dus de stappenteller hierboven ziet een
    // fietstocht niet. De telefoon herkent het type wel, en dat signaal lag tot nu
    // toe ongebruikt: ON_BICYCLE kwam in de hele plugin alleen voor als emoji in de
    // statusregel en als MET-waarde in de calorieberekening, die daarna in de trage
    // AIGF-vensters verdwijnt (24 uur en 4 uur tegen een 7-daagse mediaan). Dat
    // ontwerp is bedoeld voor naijling van een actieve vorige dag, niet voor "ik zit
    // nu op de fiets".
    //
    // AANLEIDING. 29/12/2026: fietstocht vanaf 10:06, herkend met 100% zekerheid.
    // Om 11:35 kreeg de gebruiker 2,21 U op een stijging, terwijl het fietsen al
    // twaalf minuten herkend was; daarna zakte de BG naar 2,6 en bleef hij 90
    // minuten onder de 3,0. Met deze trigger staat de activiteit op dat moment aan,
    // dus werkt de ISF-afbouw en de targetverhoging hierboven dan gewoon.
    //
    // Het venster is op de eigen transitielog gekozen: detecties komen elke 15 tot 30
    // minuten, dus 35 minuten terugkijken overbrugt ook een stil gat tussen twee
    // detecties - bijvoorbeeld wanneer de gebruiker van de fiets stapt, een stuk loopt
    // en weer opstapt. Op de rit van 29/12/2026 dekt het 10:10 tot 12:25, en sinds
    // 1 november zou de vlag 0,31% van alle cycli aanstaan (0,27% bij 25 minuten).
    private val HARD_ACTIVITY_TYPES = setOf("ON_BICYCLE", "RUNNING")
    private val ACTIVITY_TYPE_WINDOW_MIN = 35L
    private val ACTIVITY_TYPE_MIN_CONFIDENCE = 50

    /** Eigen, los instellingenbestand - zelfde keuze als bij AIGF: de plugin kan geen AAPS-core keys toevoegen. */
    private val HARD_ACTIVITY_PREFS = "fcl_activity_type_trigger"
    private val HARD_ACTIVITY_KEY = "hard_activity_active"

    // ─────────────────────────────────────────
    // PUBLIC API
    // ─────────────────────────────────────────

    /**
     * @param iobRatio  huidige IOB / maxIOB, meegegeven door DetermineBasalFCL.
     *                  Geef 0.0 mee als niet beschikbaar (veilige fallback).
     */
    /**
     * Getters voor FclActivityLogger — geven de huidige interne toestand terug
     * zonder een volledige evaluate()-cyclus te triggeren.
     * (02/07/2026, de gebruiker — activiteitslogger fase 1)
     */
    fun isCurrentlyActive(): Boolean = loadRetention() > 0
    fun getCurrentRetention(): Int   = loadRetention()
    fun getCurrentInsulinPct(): Double {
        val retention = loadRetention()
        if (retention == 0) return 100.0
        return INSULIN_PERCENT + (100.0 - INSULIN_PERCENT) * (1.0 - retention.toDouble() / MAX_RETENTION)
    }

    fun evaluate(iobRatio: Double = 0.0): ActivityResult {

        val enabled = preferences.get(StringKey.fcl_vnext_activity_behavior) != "OFF"
        if (!enabled) {
            reset()
            return ActivityResult(
                insulinPercentage = 100.0,
                targetAdjust      = 0.0,
                isActive          = false,
                log               = "Activity UIT"
            )
        }

        return try {
            val now   = System.currentTimeMillis()
            val since = now - 60 * 60 * 1000

            val stepData = kotlinx.coroutines.runBlocking {
                persistenceLayer.getStepsCountFromTime(since)
            }

            if (stepData.isEmpty()) {
                return safeFallback("Geen stapdata beschikbaar")
            }

            val latest = stepData.last()

            calculateActivity(
                steps5min      = latest.steps5min,
                lastUpdateTime = latest.timestamp,
                iobRatio       = iobRatio
            )

        } catch (e: Exception) {
            safeFallback("Activity fout: ${e.message}")
        }
    }

    // ─────────────────────────────────────────
    // CORE LOGICA
    // ─────────────────────────────────────────

    private fun calculateActivity(
        steps5min:      Int,
        lastUpdateTime: Long,
        iobRatio:       Double
    ): ActivityResult {
        val log       = StringBuilder()
        var retention = loadRetention()

        val minutesOld = (DateTime.now().millis - lastUpdateTime) / (1000 * 60)
        // Fietsen levert nauwelijks stappen, dus de stapdata kan oud zijn terwijl de gebruiker wel bezig is.
        val hardActivity = recentHardActivity()
        if (minutesOld > STEP_DATA_TIMEOUT_MIN && !hardActivity) {
            log.append("⚠️ Stapdata te oud ($minutesOld min)\n")
            return fallbackFromRetention(retention, iobRatio, log.toString())
        }

        // ── [3] Intensiteitsdetectie ─────────────────────────────────────
        val isActiveWalk = steps5min > THRESHOLD_ACTIVE
        val isLightWalk  = steps5min in (THRESHOLD_LIGHT + 1)..THRESHOLD_ACTIVE

        log.append("Stappen 5min=$steps5min " +
                       "(rustig=$isLightWalk actief=$isActiveWalk)\n")
        log.append("Retentie=$retention/$MAX_RETENTION\n")

        if (hardActivity) log.append("Type-detectie: inspannende activiteit herkend\n")

        if (steps5min > THRESHOLD_LIGHT || hardActivity) {
            consecutiveStepTriggers++
            consecutiveLowTriggers = 0

            val needed = when {
                // Een herkende fiets- of looptocht komt maar elke 15 tot 30 minuten binnen; wachten op
                // meer bevestigingen zou de retentie nooit laten opbouwen.
                hardActivity                   -> 1
                retention == 0 && isActiveWalk -> 2   // actief: 2 bevestigingen bij start
                retention == 0 && isLightWalk  -> 3   // rustig: 3 bevestigingen bij start
                isLightWalk                    -> 2   // rustig vervolg: 2 per stap
                else                           -> 1   // actief vervolg: 1 per stap
            }

            if (consecutiveStepTriggers >= needed && retention < MAX_RETENTION) {
                if (retention == 0) {
                    // 09/07/2026 — nieuwe, aaneengesloten activiteit begint hier.
                    saveActivityStartTime(DateTime.now().millis)
                }
                retention++
                consecutiveStepTriggers = 0
                saveRetention(retention)
                log.append("↗ Retentie verhoogd naar $retention (needed=$needed)\n")
            }
        } else {
            consecutiveStepTriggers = 0
            consecutiveLowTriggers++

            // Rustige wandeling stopt: sneller afbouwen (1 cyclus zonder stappen)
            // Actieve wandeling stopt: normaal afbouwen (2 cycli zonder stappen)
            val lowNeeded = if (isLightWalk) 1 else 2
            if (retention > 0 && consecutiveLowTriggers >= lowNeeded) {
                retention--
                saveRetention(retention)
                if (retention == 0) {
                    saveRetentionEndTime(DateTime.now().millis)
                    saveActivityStartTime(0L)
                }
                log.append("↘ Retentie verlaagd naar $retention (lowNeeded=$lowNeeded)\n")
            }
        }

        val isActive = retention > 0

        // ── [1] Geleidelijke ISF-afbouw ──────────────────────────────────
        // insulinPerc = INSULIN_PERCENT + (100 - INSULIN_PERCENT) * (1 - ret/max)
        // retention=5/5→60%  retention=3/5→72%  retention=1/5→88%  retention=0→100%
        val insulinPerc = if (retention > 0) {
            val fraction = retention.toDouble() / MAX_RETENTION.toDouble()
            INSULIN_PERCENT + (100.0 - INSULIN_PERCENT) * (1.0 - fraction)
        } else {
            100.0
        }

        // ── [2] IOB-afhankelijke target-buffer na wandeling ───────────────
        val retentionEndTime     = loadRetentionEndTime()
        val minSinceRetentionEnd = if (retentionEndTime > 0L)
            (DateTime.now().millis - retentionEndTime) / (1000 * 60)
        else
            Long.MAX_VALUE

        val postActivityBuffer = !isActive &&
            iobRatio > 0.25 &&
            minSinceRetentionEnd < POST_ACTIVITY_BUFFER_MIN

        // 09/07/2026 — de target-verhoging is bedoeld om bij een LANGE
        // wandeling een koek/banaan voor een iets te hoge IOB niet als een
        // echte maaltijd te laten corrigeren (wat later een hypo zou geven).
        // Bij een korte wandeling (bijv. de hond uitlaten, 2-4x/dag) is die
        // bescherming niet nodig en verhindert 'm juist een terechte reactie
        // op een echte maaltijd die toevallig tijdens/vlak na zo'n korte
        // wandeling begint. Vandaar: pas van kracht zodra de HUIDIGE,
        // aaneengesloten activiteit al minstens LONG_WALK_MIN_DURATION_MIN
        // aanhoudt. De ISF-afbouw (insulinPerc) hierboven is hier bewust NIET
        // aan gekoppeld — die blijft bij elke herkende activiteit direct gelden.
        val activityStartTime = loadActivityStartTime()
        val minutesSinceActivityStart = if (isActive && activityStartTime > 0L)
            (DateTime.now().millis - activityStartTime) / (1000 * 60)
        else
            0L
        val isLongWalk = isActive && minutesSinceActivityStart >= LONG_WALK_MIN_DURATION_MIN

        val targetAdj = when {
            isLongWalk         -> TARGET_ADJUST
            postActivityBuffer -> 0.5
            else               -> 0.0
        }

        log.append(
            "ISF-afbouw: ret=$retention/$MAX_RETENTION → " +
                "${"%.1f".format(insulinPerc)}%\n"
        )
        log.append(
            "Target: +${"%.1f".format(targetAdj)} mmol/L" +
                (if (isActive && !isLongWalk)
                    " (wandeling ${minutesSinceActivityStart}min bezig, nog geen ${LONG_WALK_MIN_DURATION_MIN}min → geen target-verhoging)"
                 else if (postActivityBuffer)
                    " (post-buffer iobRatio=${"%.2f".format(iobRatio)} ${minSinceRetentionEnd}min geleden)"
                else "") + "\n"
        )
        log.append(
            if (isActive)
                "Activiteit AAN → ISF ${"%.1f".format(insulinPerc)}% Target +${"%.1f".format(targetAdj)} mmol/L\n"
            else
                "Activiteit UIT${if (postActivityBuffer) " (post-buffer actief)" else ""}\n"
        )

        return ActivityResult(
            insulinPercentage = insulinPerc,
            targetAdjust      = targetAdj,
            isActive          = isActive || postActivityBuffer,
            log               = log.toString()
        )
    }

    // ─────────────────────────────────────────
    // FALLBACKS & STATE
    // ─────────────────────────────────────────

    private fun safeFallback(reason: String): ActivityResult =
        ActivityResult(
            insulinPercentage = 100.0,
            targetAdjust      = 0.0,
            isActive          = false,
            log               = reason
        )

    private fun fallbackFromRetention(
        retention: Int,
        iobRatio:  Double,
        prefix:    String
    ): ActivityResult {
        val active      = retention > 0
        val insulinPerc = if (active) {
            val fraction = retention.toDouble() / MAX_RETENTION.toDouble()
            INSULIN_PERCENT + (100.0 - INSULIN_PERCENT) * (1.0 - fraction)
        } else 100.0

        val retentionEndTime     = loadRetentionEndTime()
        val minSinceRetentionEnd = if (retentionEndTime > 0L)
            (DateTime.now().millis - retentionEndTime) / (1000 * 60)
        else Long.MAX_VALUE
        val postBuffer = !active && iobRatio > 0.25 &&
            minSinceRetentionEnd < POST_ACTIVITY_BUFFER_MIN

        return ActivityResult(
            insulinPercentage = insulinPerc,
            targetAdjust      = if (active) TARGET_ADJUST else if (postBuffer) 0.5 else 0.0,
            isActive          = active || postBuffer,
            log               = prefix
        )
    }

    /** Of de gebruiker de typedetectie heeft aangezet (Instellingen, Activiteit). Standaard uit. */
    private fun isHardActivityEnabled(): Boolean =
        appContext.getSharedPreferences(HARD_ACTIVITY_PREFS, Context.MODE_PRIVATE)
            .getBoolean(HARD_ACTIVITY_KEY, false)

    /**
     * Of de telefoon in het terugkijkvenster een inspannende activiteit als dominant type zag, met genoeg
     * zekerheid. Faalt stil naar false: zonder detectie gedraagt alles zich als voorheen.
     */
    private fun recentHardActivity(): Boolean {
        if (!isHardActivityEnabled()) return false
        return try {
            val nowMs = DateTime.now().millis
            val entry = FclActivityTypeCache.dominantInWindow(
                appContext, nowMs - ACTIVITY_TYPE_WINDOW_MIN * 60L * 1000L, nowMs + 1L
            )
            entry != null &&
                entry.activityType in HARD_ACTIVITY_TYPES &&
                entry.confidencePct >= ACTIVITY_TYPE_MIN_CONFIDENCE
        } catch (e: Exception) {
            false
        }
    }

    private fun loadRetention(): Int              = prefs.getInt("retention", 0)
    private fun saveRetention(value: Int)         { prefs.edit().putInt("retention", value).apply() }
    private fun loadRetentionEndTime(): Long       = prefs.getLong("retention_end_time", 0L)
    private fun saveRetentionEndTime(ts: Long)    { prefs.edit().putLong("retention_end_time", ts).apply() }
    // 09/07/2026 — wanneer de HUIDIGE, aaneengesloten activiteit begon
    // (retentie 0→1). Nodig om lange wandelingen van korte te onderscheiden,
    // zie LONG_WALK_MIN_DURATION_MIN hierboven. 0L = geen actieve wandeling.
    private fun loadActivityStartTime(): Long      = prefs.getLong("activity_start_time", 0L)
    private fun saveActivityStartTime(ts: Long)   { prefs.edit().putLong("activity_start_time", ts).apply() }

    private fun reset() {
        saveRetention(0)
        saveActivityStartTime(0L)
        consecutiveStepTriggers = 0
        consecutiveLowTriggers  = 0
    }
}