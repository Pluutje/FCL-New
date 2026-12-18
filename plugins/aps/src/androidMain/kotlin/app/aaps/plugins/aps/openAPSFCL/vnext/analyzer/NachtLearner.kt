package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import android.content.Context
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.StringKey
import app.aaps.plugins.aps.openAPSFCL.vnext.NightSpikeGuard
import app.aaps.plugins.aps.openAPSFCL.vnext.database.FCLCycleLogRepository
import kotlinx.coroutines.runBlocking
import org.joda.time.DateTime
import kotlin.math.abs
import kotlin.math.min

/**
 * NachtLearner — leert de NF-schaalwaarde (1-9) op basis van nachtelijk gedrag.
 *
 * DOEL: BG keert na de laatste maaltijd/episode geleidelijk terug naar target
 *       en blijft daar tot ontbijt.
 *
 * EVALUATIE-MOMENT: eenmaal per nacht, in de ochtend wanneer de nachtperiode
 *       achter ons ligt.
 *
 * EVALUATIEVENSTER (sinds 12/12/2026): de hele nacht, vanaf het NachtStart-tijdstip (uit Settings).
 *   De nacht wordt als geheel beoordeeld: aandeel cycli boven target+1 en de laagste BG, zie [nightStep].
 *   Omhoog bij een lange hoge nacht zonder lage BG (stap tot 1.0, grens NF 7), omlaag bij een lage BG.
 *
 * "DOORBROKEN"-CRITERIUM (afgeleid uit CSV-analyse 7 nachten, 18/06/2026):
 *   BG ≤ target + deltaVereist(IOB)
 *   deltaVereist = min(0.7 + 0.5 × IOB, 3.0)  [mmol]
 *
 * PROXY VOOR "PERSISTENT HOOG" (zonder persistentFired in entity):
 *   Telt het aantal aaneengesloten cycli in het evaluatievenster waarbij
 *   BG > target + 1.0 mmol. ≥ 6 aaneengesloten cycli (~30 min) = probleem.
 *
 * LEERSTAP: tot 1.0 NF-punt per nacht (veelvoud van 0.25), cooldown 1 nacht.
 */
object NachtLearner {

    private const val PREFS_NAME         = "nacht_learner_prefs"
    private const val KEY_LAST_EVAL_DATE = "last_eval_date"  // yyyy-MM-dd
    private const val KEY_HISTORY        = "nf_history"

    /** Historie wordt op tijd beperkt (zelfde patroon als VLearner), niet op aantal. */
    private const val HISTORY_MAX_DAYS = 14

    /** Eén punt in de NF-geschiedenis, voor de 14-dagen lijngrafiek op de Nacht-tab. */
    data class NfHistoryPoint(
        val tsUtc: String,
        val nfLevel: Double,
        val reden: String   // "OMHOOG" | "OMLAAG" — voor toelichtingstekst in de UI
    )

    /** Geschiedenis van NF-waarden voor de 14-dagen lijngrafiek (zie AsKaart/Sparkline). */
    fun getHistory(context: Context): List<NfHistoryPoint> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split("|")
            if (p.size < 3) return@mapNotNull null
            try {
                NfHistoryPoint(tsUtc = p[0], nfLevel = p[1].toDouble(), reden = p[2])
            } catch (_: Exception) { null }
        }
    }

    private fun appendHistory(context: Context, point: NfHistoryPoint) {
        val cutoff = java.time.Instant.now().minus(
            HISTORY_MAX_DAYS.toLong(), java.time.temporal.ChronoUnit.DAYS
        )
        val existing = getHistory(context).filter { p ->
            try { java.time.Instant.parse(p.tsUtc).isAfter(cutoff) }
            catch (_: Exception) { false }
        }
        val all = (existing + point)
            .joinToString("\n") { "${it.tsUtc}|${it.nfLevel}|${it.reden}" }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_HISTORY, all).apply()
    }

    // Doorbroken-formule (afgeleid uit CSV-analyse 18/06/2026)
    const val DELTA_BASE = 0.7   // mmol — minimum bij IOB≈0
    const val DELTA_K    = 0.5   // mmol/U — extra per eenheid IOB
    const val DELTA_CAP  = 3.0   // mmol — bovengrens

    // Leer-parameters
    const val NF_STAP       = 1.0   // largest step per night (was 0.5, 12/12/2026)
    const val NF_MIN        = 1.0
    const val NF_MAX        = 9.0   // the user can set up to 9 by hand
    /** The learner itself does not go higher than this. The night simulator showed more lows at 9 (12/12/2026). */
    const val NF_MAX_LEARNED = 7.0
    const val HOOG_DREMPEL  = 1.0   // mmol boven target = "te hoog"
    const val HOOG_MIN_CYCLI = 6    // ≥6 aaneengesloten cycli = persistent probleem (~30 min)

    // 12/12/2026: judge the WHOLE night, not only the last reading. In 31 real nights 19 were high for at least half
    // of the night, but 60 percent of the nights ended near target, so the old rule almost never raised NF.
    /** Share of the night cycles above target + [HOOG_DREMPEL]: no step at [SHARE_NONE] or less, full step at [SHARE_FULL] or more. */
    const val SHARE_NONE = 0.35
    const val SHARE_FULL = 0.65
    /** Lowest BG of the night: no raise at [MIN_BG_NONE] or less, full raise at [MIN_BG_FULL] or more (gradual). */
    const val MIN_BG_NONE = 3.7
    const val MIN_BG_FULL = 4.2
    /** A night with a lowest BG below [LOW_BG_START] lowers NF; the full step is at [LOW_BG_FULL] or lower. */
    const val LOW_BG_START = 3.9
    const val LOW_BG_FULL = 3.4

    // 13/12/2026: a low BG only counts against NF when the night itself gave the insulin that caused it.
    // A low early in the night often comes from insulin given BEFORE the night (BG and IOB still falling).
    /** Only insulin given before the lowest BG can cause it. Insulin after the low is not counted. */
    const val LOW_INSULIN_WINDOW_MIN = 180
    /** Night insulin before the low: no weight at [LOW_INSULIN_NONE_U] or less, full weight at [LOW_INSULIN_FULL_U] or more (gradual). */
    const val LOW_INSULIN_NONE_U = 0.5
    const val LOW_INSULIN_FULL_U = 2.0
    /** The IOB is compared with the IOB this many minutes before the lowest BG. */
    const val LOW_IOB_LOOKBACK_MIN = 60

    // 17/12/2026: insulin that came from an unreliable BG line (low consistency) counts less for a low BG.
    // On 17/12 two short sensor spikes gave about 4.7 U, and the low BG that followed lowered NF by a full step.
    // The weight is the same smooth range as the night spike guard: 0 at the low limit, 1 at the full limit.

    /** Weight (0..1) of the insulin of one night cycle: 1 for a smooth BG line, 0 for a very unreliable one. */
    fun reliability(consistency: Double): Double =
        smooth01((consistency - NightSpikeGuard.CONSISTENCY_LOW) / (NightSpikeGuard.CONSISTENCY_FULL - NightSpikeGuard.CONSISTENCY_LOW))

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private fun roundToQuarter(x: Double): Double = Math.round(x * 4.0) / 4.0

    /**
     * Weight (0..1) of a low BG for the NF step down.
     * The weight is 1 when the IOB was not falling at the low (or is not known): the low counts fully, as before.
     * When the IOB was falling, the weight grows with the insulin that the night gave in the 3 hours BEFORE the low.
     */
    fun lowWeight(nightInsulinBeforeLowU: Double, iobFallingAtLow: Boolean): Double {
        if (!iobFallingAtLow) return 1.0
        return smooth01((nightInsulinBeforeLowU - LOW_INSULIN_NONE_U) / (LOW_INSULIN_FULL_U - LOW_INSULIN_NONE_U))
    }

    /**
     * NF step for one night, from the whole night: share of cycles above target+1 and the lowest BG.
     * Positive = more active at night. The result is a multiple of 0.25, 0 when the effect is too small.
     * [lowWeight] (0..1) scales the step down: see [lowWeight].
     */
    fun nightStep(shareAbove: Double, minBg: Double, lowWeight: Double = 1.0): Double {
        val low = NF_STAP * smooth01((LOW_BG_START - minBg) / (LOW_BG_START - LOW_BG_FULL)) * lowWeight.coerceIn(0.0, 1.0)
        // Near the low limit: no raise, and no step down yet (0.0 and not -0.0)
        if (low > 0.0) return roundToQuarter(low).let { if (it == 0.0) 0.0 else -it }
        val up = NF_STAP *
            smooth01((shareAbove - SHARE_NONE) / (SHARE_FULL - SHARE_NONE)) *
            smooth01((minBg - MIN_BG_NONE) / (MIN_BG_FULL - MIN_BG_NONE))
        return roundToQuarter(up)
    }

    /**
     * Vereiste delta-naar-target voor het "doorbroken"-criterium op basis van IOB.
     */
    fun deltaVereist(iobU: Double): Double =
        min(DELTA_BASE + DELTA_K * iobU.coerceAtLeast(0.0), DELTA_CAP)

    /**
     * Evalueert de afgelopen nacht en past NF aan indien nodig.
     * Aanroep: vanuit FCLCycleLogRepository.runLearners(), alleen wanneer de
     * laatste gelogde cyclus niet meer 's nachts is (dus: overdag, ná een
     * afgeronde nacht). De dagelijkse cooldown hieronder zorgt dat dit ook
     * bij elke uurlijkse runLearners()-aanroep maar 1x per dag echt iets doet.
     *
     *
     * Target wordt NIET als los profiel-getal meegegeven, maar per cyclus
     * gelezen uit FCLCycleLogEntity.target — dat is exact de target die
     * FCLvNext zelf die cyclus gebruikte (inclusief eventuele tijdelijke
     * targets), nauwkeuriger dan een los opgevraagde profielwaarde.
     */
    fun maybeLearnNacht(
        context: Context,
        preferences: Preferences,
        repository: FCLCycleLogRepository
    ) {
        val today = DateTime.now().toString("yyyy-MM-dd")
        val sp    = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // 26/07/2026 — dag/nacht-splitsing: NachtLearner is inherent
        // nacht-specifiek en gebruikt daarom voortaan zijn EIGEN NACHT-as
        // (isNight=true) i.p.v. de dag-as die hij voorheen deelde met de
        // Dag-Learner (zie de oude kdoc bij de isAutoEnabled-check hieronder,
        // nu vervangen). OFF: helemaal niets — geen berekening, geen log,
        // geen enkel effect, zelfde principe als DFLearner.isEvaluationEnabled
        // voor de Dag-as.
        if (!DFLearner.isEvaluationEnabled(context, isNight = true)) return

        // Eén evaluatie per dag (cooldown)
        if (sp.getString(KEY_LAST_EVAL_DATE, "") == today) return

        // Evaluation window: the whole night, from the night start. (Before 12/12/2026 it started after the last
        // episode, so a late rise could leave fewer than 6 cycles and no evaluation at all.)
        val vensterStartMs = nachtStartGisteravondMs(preferences)

        // Haal nacht-cycli op binnen het venster. FCLCycleLogEntity.isNight is
        // de daadwerkelijk op dát moment geldende dag/nacht-classificatie
        // (zelfde FCLvNextDayNightHelper-logica, per cyclus vastgelegd) —
        // nauwkeuriger dan opnieuw uitrekenen met de HUIDIGE instellingen,
        // want die kunnen ondertussen gewijzigd zijn.
        val rows = runBlocking { repository.getRowsInRange(vensterStartMs, System.currentTimeMillis()) }
            .filter { it.context.isNight }

        if (rows.size < 6) return  // te weinig data

        // Laatste BG/IOB/target voor doorbroken-check (target per cyclus, zie kdoc)
        val laasteBg     = rows.last().glucoseIob.bg
        val laasteIob    = rows.last().glucoseIob.iob
        val laasteTarget = rows.last().glucoseIob.target
        val delta        = laasteBg - laasteTarget
        val vereist      = deltaVereist(laasteIob)
        val doorbroken   = delta <= vereist

        // Proxy voor "persistent hoog": langste aaneengesloten reeks boven target+1.0
        // (elke rij vergeleken met zijn EIGEN target, niet de laatste — een
        // tijdelijke target-wijziging in de nacht mag het venster niet vertekenen)
        var maxReeks = 0
        var lopend   = 0
        for (r in rows) {
            if (r.glucoseIob.bg > r.glucoseIob.target + HOOG_DREMPEL) {
                lopend++
                if (lopend > maxReeks) maxReeks = lopend
            } else {
                lopend = 0
            }
        }
        val persistentHoog = maxReeks >= HOOG_MIN_CYCLI

        // Whole-night measures (12/12/2026)
        val shareAbove = rows.count { it.glucoseIob.bg > it.glucoseIob.target + HOOG_DREMPEL }.toDouble() / rows.size
        val lowRow = rows.minByOrNull { it.glucoseIob.bg }!!
        val minBg = lowRow.glucoseIob.bg

        // 13/12/2026: count only the night insulin given BEFORE the lowest BG (insulin after it cannot cause it).
        val lowTs = lowRow.timestampMs
        val rowsBeforeLow = rows.filter { it.timestampMs < lowTs && it.timestampMs >= lowTs - LOW_INSULIN_WINDOW_MIN * 60_000L }
        val insulinBeforeLowRaw = rowsBeforeLow.sumOf { it.delivery.deliveredTotal }
        // 17/12/2026: weighted by how reliable the BG line was in the cycle that gave the insulin.
        val insulinBeforeLow = rowsBeforeLow.sumOf { it.delivery.deliveredTotal * reliability(it.trends.consistency) }
        // IOB falling at the low? Compare with the IOB about 60 minutes earlier (also before the night start).
        // When that value is not known, the low counts fully (the old behaviour).
        val lookbackTs = lowTs - LOW_IOB_LOOKBACK_MIN * 60_000L
        val earlierIob = runBlocking { repository.getRowsInRange(lookbackTs - 10 * 60_000L, lookbackTs + 10 * 60_000L) }
            .minByOrNull { abs(it.timestampMs - lookbackTs) }
            ?.glucoseIob?.iob
        val iobFalling = earlierIob != null && lowRow.glucoseIob.iob < earlierIob
        val lowW = lowWeight(insulinBeforeLow, iobFalling)
        val step = nightStep(shareAbove, minBg, lowW)

        // Aanpassing
        val huidigeNf = DFLearner.getNfLevel(context)
        val nieuweNf = when {
            step < 0.0 ->
                // A low BG in the night: NF down (less active at night)
                (huidigeNf + step).coerceAtLeast(NF_MIN)
            step > 0.0 ->
                // The night was high for a long time and no low: NF up, but not above NF_MAX_LEARNED
                // (when the user set a higher value by hand, it stays as it is)
                maxOf(huidigeNf, (huidigeNf + step).coerceAtMost(NF_MAX_LEARNED))
            doorbroken && !persistentHoog && delta < 0.3 ->
                // BG bereikte target snel en bleef er stabiel: NF iets omlaag
                (huidigeNf - NF_STAP / 2).coerceAtLeast(NF_MIN)
            else ->
                huidigeNf  // onzeker → geen aanpassing
        }

        // Cooldown geldt sowieso (1x per dag geëvalueerd), ongeacht of er
        // een aanpassing was — anders blijft dezelfde nacht steeds opnieuw
        // geëvalueerd worden bij elke uurlijkse runLearners()-aanroep.
        sp.edit().putString(KEY_LAST_EVAL_DATE, today).apply()

        if (abs(nieuweNf - huidigeNf) <= 0.01) return  // geen wijziging

        // Geschiedenis loggen ZODRA er een wijziging is berekend — los van of
        // "Automaat leert" aan staat, zodat de grafiek op de Nacht-tab ook
        // toont wat de learner zou doen terwijl auto-toepassen uit staat
        // (zelfde patroon als DFLearner.evaluate() voor de Dag-tab).
        appendHistory(
            context,
            NfHistoryPoint(
                tsUtc   = java.time.Instant.now().toString(),
                nfLevel = nieuweNf,
                reden   = if (nieuweNf > huidigeNf) "OMHOOG" else "OMLAAG"
            )
        )

        // ── Daadwerkelijk toepassen ────────────────────────────────────────
        // NF wordt intern altijd bijgewerkt (UI-weergave/geschiedenis),
        // ongeacht modus — zelfde principe als DFLearner.evaluate() dat nu
        // ook voor de Dag-as doet (zie BUGFIX 26/07/2026 aldaar).
        DFLearner.setNfLevel(context, nieuweNf)

        // 26/07/2026 — AUTO past direct toe (ongewijzigd gedrag),
        // MANUAL slaat een voorstel op + meldt het (zelfde Fase-2-patroon
        // als de Dag-Learner, nu ook voor de NACHT-as). OFF is hierboven al
        // afgevangen (isEvaluationEnabled), dus hier alleen nog AUTO/MANUAL.
        val effectieveNf = DFLearner.effectiveNfLevel(context)
        val reason = "above=${"%.0f".format(shareAbove * 100)}% minBg=${"%.1f".format(minBg)} " +
            "insulinBeforeLow=${"%.1f".format(insulinBeforeLow)}U (all ${"%.1f".format(insulinBeforeLowRaw)}U) iobFalling=$iobFalling lowWeight=${"%.2f".format(lowW)} " +
            "step=${"%.2f".format(step)} " +
            "delta=${"%.2f".format(delta)} " +
            "vereist=${"%.2f".format(vereist)} persistentHoog=$persistentHoog " +
            "NF(geleerd) ${"%.1f".format(huidigeNf)}→${"%.1f".format(nieuweNf)} " +
            "NF(effectief)=${"%.1f".format(effectieveNf)}"

        if (DFLearner.getMode(context, isNight = true) == app.aaps.plugins.aps.openAPSFCL.vnext.FclSystemMode.AUTO) {
            val active = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ConfigOverrideWriter.readActiveParams()
            val currentState = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.advisor.StvState(
                sterkte        = active.sterkte,
                timing         = active.timing,
                volhoudendheid = active.volhoudendheid
            )
            val ok = app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.ConfigOverrideWriter.writeWithNfLevel(
                currentState = currentState,
                newNfLevel   = effectieveNf,
                reason       = "auto-nachtlearner: $reason",
                episodeCount = rows.size
            )
            if (ok) DFLearner.setLastAppliedNfLevel(context, nieuweNf)
        } else {
            // MANUAL
            NachtLearnerPendingProposal.save(
                context,
                NachtLearnerPendingProposal.Proposal(
                    tsMs = System.currentTimeMillis(),
                    huidigeNf = huidigeNf,
                    nieuweNf = nieuweNf,
                    effectieveNf = effectieveNf,
                    reason = reason,
                    episodeCount = rows.size
                )
            )
            FclLearnerNotificationHelper.showPendingProposal(context)
        }
    }

    private fun nachtStartGisteravondMs(preferences: Preferences): Long {
        val str   = preferences.get(StringKey.NachtStart)  // "HH:MM"
        val parts = str.split(":")
        val uur   = parts.getOrNull(0)?.toIntOrNull() ?: 22
        val min   = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return DateTime.now()
            .withTimeAtStartOfDay()
            .minusDays(1)
            .withHourOfDay(uur)
            .withMinuteOfHour(min)
            .millis
    }
}
