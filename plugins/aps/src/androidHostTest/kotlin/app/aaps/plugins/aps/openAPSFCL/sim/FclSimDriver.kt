package app.aaps.plugins.aps.openAPSFCL.sim

import android.content.Context
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.keys.interfaces.BooleanComposedNonPreferenceKey
import app.aaps.core.keys.interfaces.BooleanNonPreferenceKey
import app.aaps.core.keys.interfaces.DoubleComposedNonPreferenceKey
import app.aaps.core.keys.interfaces.DoubleNonPreferenceKey
import app.aaps.core.keys.interfaces.IntComposedNonPreferenceKey
import app.aaps.core.keys.interfaces.IntNonPreferenceKey
import app.aaps.core.keys.interfaces.LongComposedNonPreferenceKey
import app.aaps.core.keys.interfaces.LongNonPreferenceKey
import app.aaps.core.keys.interfaces.NonPreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.StringComposedNonPreferenceKey
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.core.keys.interfaces.UnitDoublePreferenceKey
import app.aaps.plugins.aps.openAPSFCL.vnext.BackstopRelax
import app.aaps.plugins.aps.openAPSFCL.vnext.CommitRatioTaper
import app.aaps.plugins.aps.openAPSFCL.vnext.CoverDecay
import app.aaps.plugins.aps.openAPSFCL.vnext.CoverIsf
import app.aaps.plugins.aps.openAPSFCL.vnext.DayPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.DoseCutTrace
import app.aaps.plugins.aps.openAPSFCL.vnext.EarlyDecayFloor
import app.aaps.plugins.aps.openAPSFCL.vnext.FCLvNext
import app.aaps.plugins.aps.openAPSFCL.vnext.FCLvNextInput
import app.aaps.plugins.aps.openAPSFCL.vnext.FallbackVetoRise
import app.aaps.plugins.aps.openAPSFCL.vnext.FlatTrough
import app.aaps.plugins.aps.openAPSFCL.vnext.MealNotOverYet
import app.aaps.plugins.aps.openAPSFCL.vnext.NightPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.OmslagBrake
import app.aaps.plugins.aps.openAPSFCL.vnext.RecentDeliveryTaper
import app.aaps.plugins.aps.openAPSFCL.vnext.SteepRiseRelease
import app.aaps.plugins.aps.openAPSFCL.vnext.database.FCLCycleLogRepository
import android.content.SharedPreferences
import org.joda.time.DateTime
import org.joda.time.DateTimeUtils
import org.json.JSONObject
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import java.io.File
import java.time.Instant
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Runs the real FCL algorithm outside the phone, one 5 minute cycle at a time.
 *
 * This class must be loaded through [IsolatedLoader]: it is called with plain types (String, Int) so the
 * caller never touches the isolated FCL classes directly.
 *
 * Step 1 is [replay]: feed the algorithm the BG, IOB and settings of a logged day and compare its dose
 * with the dose the phone gave. If those match, the harness is trustworthy and a simulation can be built on it.
 */
object FclSimDriver {

    /** One logged cycle. Only the columns the replay needs. */
    internal class LogRow(
        val tsMs: Long,
        val deliveredTotal: Double,
        val bg: Double,
        val target: Double,
        val iob: Double,
        val maxIob: Double,
        val isf: Double,
        val isNight: Boolean,
        val realBasalU: Double,
        val realBolusU: Double,
        val profileBasalUh: Double,
        val externalBolusU: Double,
        val aapsMultiplier: Double,
        val loggedCommanded: Double,
        val loggedFinal: Double
    )

    /**
     * Replays [rowCount] rows of the log in [csvPath], starting at row [firstRow] (0 = first data row).
     * [settingsPath] is the settings JSON that is written next to every log (empty = all settings at their default).
     * Writes one line per cycle to [outPath] and a short summary to `[outPath].summary.txt`. Returns the summary.
     */
    @JvmStatic
    fun replay(csvPath: String, settingsPath: String, outPath: String, firstRow: Int, rowCount: Int): String {
        val rows = readLog(File(csvPath))
        val last = (firstRow + rowCount).coerceAtMost(rows.size)
        val selected = rows.subList(firstRow.coerceAtLeast(0), last)

        val settings = settingsPath.takeIf { it.isNotBlank() && File(it).exists() }?.let { JSONObject(File(it).readText()) }
        // Optional FCL_SIM_OVERRIDE: one change as in the sensitivity test, e.g. "store:fcl_experiment_strengths:early_need_follow=100"
        val override = System.getenv("FCL_SIM_OVERRIDE")?.takeIf { it.contains('=') }
            ?.let { mapOf(it.substringBeforeLast('=') to it.substringAfterLast('=')) } ?: emptyMap()
        val fcl = buildAlgorithm(settings, override)
        val trace = readTrace()
        val layerAudit = LayerAudit()
        val history = ArrayDeque<Pair<DateTime, Double>>()
        val out = StringBuilder("ts_utc;bg;iob;logged_commanded;logged_final;sim_dose;sim_status\n")
        val simDoses = ArrayList<Double>()
        val loggedDoses = ArrayList<Double>()
        var failures = 0
        var firstFailure = ""

        try {
            for (row in selected) {
                DateTimeUtils.setCurrentMillisFixed(row.tsMs)
                history.addLast(DateTime(row.tsMs) to row.bg)
                while (history.size > HISTORY_POINTS) history.removeFirst()

                val input = FCLvNextInput(
                    bgNow = row.bg,
                    bgHistory = history.toList(),
                    currentIOB = row.iob,
                    maxIOB = row.maxIob,
                    effectiveISF = row.isf,
                    targetBG = row.target,
                    isNight = row.isNight,
                    externalBolusU = row.externalBolusU,
                    realDeliveredBasalU = row.realBasalU,
                    realDeliveredBolusU = row.realBolusU,
                    profileBasalUH = row.profileBasalUh,
                    aapsMultiplier = row.aapsMultiplier
                )
                val dose: Double
                val status: String
                try {
                    val advice = fcl.getAdvice(input)
                    layerAudit.record(row.tsMs, trace)
                    dose = if (advice.shouldDeliver) advice.bolusAmount + advice.basalRate * CYCLE_HOURS else 0.0
                    status = advice.statusText.replace(';', ',').replace('\n', ' ')
                } catch (e: Throwable) {
                    failures++
                    if (firstFailure.isEmpty()) firstFailure = e.stackTraceToString().lines().take(14).joinToString("\n")
                    out.append("${Instant.ofEpochMilli(row.tsMs)};${row.bg};${row.iob};${row.loggedCommanded};${row.loggedFinal};NaN;ERROR ${e.javaClass.simpleName}\n")
                    continue
                }
                layerAudit.finalDose(dose)
                simDoses.add(dose)
                loggedDoses.add(row.loggedCommanded)
                out.append("${Instant.ofEpochMilli(row.tsMs)};${row.bg};${row.iob};${row.loggedCommanded};${row.loggedFinal};${"%.3f".format(dose)};$status\n")
            }
        } finally {
            DateTimeUtils.setCurrentMillisSystem()
        }

        File(outPath).apply { parentFile?.mkdirs() }.writeText(out.toString())
        val summary = summarize(simDoses, loggedDoses, selected.size, failures, firstFailure)
        File("$outPath.summary.txt").writeText(summary)
        File("$outPath.layers.csv").writeText(layerAudit.cycleCsv())
        File("$outPath.layers.txt").writeText(layerAudit.report())
        return summary
    }

    /** The trace of the algorithm lives in a private top level value of FCLvNext.kt. Read only access, for the layer audit. */
    private fun readTrace(): DoseCutTrace {
        val field = Class.forName("app.aaps.plugins.aps.openAPSFCL.vnext.FCLvNextKt").getDeclaredField("doseCutTrace")
        field.isAccessible = true
        return field.get(null) as DoseCutTrace
    }

    /**
     * Collects, per cycle, the cut of EVERY layer (the CSV of the phone only keeps the top layer).
     * Report: how often each layer cut, how many U in total, and which layers cut in the same cycles
     * (layers that nearly always cut together are candidates to be merged).
     */
    private class LayerAudit {
        private class Cycle(val ts: Long, val hardStop: String, val cuts: Map<String, Double>, val after: Map<String, Double>) {
            /** The dose the algorithm finally gave in this cycle. NaN until [finalDose] is called. */
            var finalDose = Double.NaN
        }

        private val cycles = ArrayList<Cycle>()

        fun record(ts: Long, trace: DoseCutTrace) {
            cycles.add(Cycle(ts, trace.hardStopLayer, trace.cutsSnapshot(), trace.doseAfterSnapshot()))
        }

        /** Sets the final dose of the cycle that was recorded last. */
        fun finalDose(dose: Double) {
            cycles.lastOrNull()?.finalDose = dose
        }

        private fun active(c: Cycle) = c.cuts.filterValues { it >= MIN_ACTIVE_U }.keys

        fun cycleCsv(): String {
            val sb = StringBuilder("ts_utc;hard_stop;total_cut_u;layers(name=u)\n")
            for (c in cycles) {
                val list = c.cuts.filterValues { it >= MIN_ACTIVE_U }.entries.sortedByDescending { it.value }
                    .joinToString("|") { "${it.key}=${"%.3f".format(it.value)}" }
                sb.append("${Instant.ofEpochMilli(c.ts)};${c.hardStop};${"%.3f".format(c.cuts.values.sum())};$list\n")
            }
            return sb.toString()
        }

        fun report(): String {
            val n = cycles.size
            val count = HashMap<String, Int>()
            val sumU = HashMap<String, Double>()
            val together = HashMap<Pair<String, String>, Int>()
            val hardStops = HashMap<String, Int>()
            for (c in cycles) {
                if (c.hardStop.isNotEmpty()) hardStops.merge(c.hardStop, 1, Int::plus)
                val act = active(c).sorted()
                for (l in act) {
                    count.merge(l, 1, Int::plus)
                    sumU.merge(l, c.cuts.getValue(l), Double::plus)
                }
                for (i in act.indices) for (j in i + 1 until act.size) together.merge(act[i] to act[j], 1, Int::plus)
            }
            val sb = StringBuilder("layer audit over $n cycles (a layer counts when it cuts at least $MIN_ACTIVE_U U)\n\n")
            sb.append("LAYERS by total cut (cycles, share of cycles, total U, mean U when active)\n")
            for ((l, k) in count.entries.sortedByDescending { sumU.getValue(it.key) }) {
                sb.append("  %-34s %5d  %5.1f%%  %8.1f U  %5.2f U\n".format(l, k, 100.0 * k / n, sumU.getValue(l), sumU.getValue(l) / k))
            }
            // A cut is "not decisive" when the layer left a dose above 0 and the final dose was 0 anyway: a later layer
            // (or a hard stop) did the job. A layer that brought the dose to 0 itself is decisive. A layer that is almost
            // never decisive may have been made unnecessary by a newer layer.
            sb.append("\nDECISIVE? cuts of a layer that mattered. Not decisive = the layer left a dose above 0 and a later layer made the final dose 0 anyway.\n")
            val decisive = HashMap<String, Double>()
            val zeroU = HashMap<String, Double>()
            for (c in cycles) {
                if (c.finalDose.isNaN()) continue
                for ((l, u) in c.cuts) {
                    if (u < MIN_ACTIVE_U) continue
                    val leftDose = (c.after[l] ?: 0.0) > 1e-9
                    if (c.finalDose > 1e-9 || !leftDose) decisive.merge(l, u, Double::plus) else zeroU.merge(l, u, Double::plus)
                }
            }
            for (l in sumU.keys.sortedBy { decisiveShare(decisive[it], zeroU[it]) }) {
                val d = decisive[l] ?: 0.0
                val z = zeroU[l] ?: 0.0
                sb.append("  %-34s decisive %5.1f U  not decisive %5.1f U  decisive share %3.0f%%\n".format(l, d, z, 100.0 * decisiveShare(d, z)))
            }
            // For layers that are often not decisive: which other layers brought the dose to 0 in those cycles.
            sb.append("\nWHO ZEROED IT? for layers with a decisive share below 70%: the layers that brought the dose to 0 after them (cycles)\n")
            for (l in sumU.keys.sortedBy { decisiveShare(decisive[it], zeroU[it]) }) {
                if (decisiveShare(decisive[l], zeroU[l]) >= 0.70) continue
                val by = HashMap<String, Int>()
                var cyclesNotDecisive = 0
                for (c in cycles) {
                    if (c.finalDose.isNaN() || c.finalDose > 1e-9) continue
                    val u = c.cuts[l] ?: continue
                    if (u < MIN_ACTIVE_U || (c.after[l] ?: 0.0) <= 1e-9) continue
                    cyclesNotDecisive++
                    val zeroers = c.after.filter { it.key != l && it.value <= 1e-9 }.keys
                    if (zeroers.isEmpty()) by.merge("(no layer marked: rounding, minimum dose or delivery)", 1, Int::plus)
                    for (z in zeroers) by.merge(z, 1, Int::plus)
                }
                sb.append("  $l ($cyclesNotDecisive cycles)\n")
                for ((z, k) in by.entries.sortedByDescending { it.value }.take(6)) sb.append("      %-60s %5d\n".format(z, k))
            }
            sb.append("\nHARD STOPS (no dose worked out)\n")
            for ((l, k) in hardStops.entries.sortedByDescending { it.value }) sb.append("  %-34s %5d  %5.1f%%\n".format(l, k, 100.0 * k / n))
            sb.append("\nLAYERS THAT CUT IN THE SAME CYCLES (both cut, share of the smaller layer). Merge candidates when the share is near 100%.\n")
            val pairs = together.entries.filter { it.value >= MIN_PAIR_CYCLES }.map { (p, both) ->
                val share = both.toDouble() / minOf(count.getValue(p.first), count.getValue(p.second))
                Triple(p, both, share)
            }.sortedByDescending { it.third }.take(MAX_PAIRS)
            for ((p, both, share) in pairs) {
                sb.append("  %-34s + %-34s both %4d  (%3.0f%% of the smaller)\n".format(p.first, p.second, both, 100.0 * share))
            }
            return sb.toString()
        }

        private fun decisiveShare(decisive: Double?, notDecisive: Double?): Double {
            val d = decisive ?: 0.0
            val z = notDecisive ?: 0.0
            return if (d + z <= 0.0) 1.0 else d / (d + z)
        }

        companion object {
            const val MIN_ACTIVE_U = 0.02
            const val MIN_PAIR_CYCLES = 20
            const val MAX_PAIRS = 60
        }
    }

    private fun summarize(sim: List<Double>, logged: List<Double>, rows: Int, failures: Int, firstFailure: String): String {
        val sb = StringBuilder()
        sb.append("rows replayed: $rows, failed cycles: $failures\n")
        if (firstFailure.isNotEmpty()) sb.append("first failure:\n$firstFailure\n")
        if (sim.size >= 2) {
            val n = sim.size
            val ms = sim.average()
            val ml = logged.average()
            var cov = 0.0; var vs = 0.0; var vl = 0.0; var absDiff = 0.0; var close = 0
            for (i in 0 until n) {
                val a = sim[i] - ms
                val b = logged[i] - ml
                cov += a * b; vs += a * a; vl += b * b
                absDiff += abs(sim[i] - logged[i])
                if (abs(sim[i] - logged[i]) <= 0.05) close++
            }
            val corr = if (vs > 0 && vl > 0) cov / sqrt(vs * vl) else Double.NaN
            sb.append("total dose sim=%.1f U, logged=%.1f U\n".format(sim.sum(), logged.sum()))
            sb.append("correlation per cycle = %.3f\n".format(corr))
            sb.append("mean abs difference = %.3f U per cycle\n".format(absDiff / n))
            sb.append("cycles within 0.05 U of the log = %d of %d\n".format(close, n))
        }
        return sb.toString()
    }

    /** The settings JSON that a log export writes next to the CSV: settings of the user plus the state of the learners. */
    internal fun buildAlgorithm(
        settings: JSONObject?,
        overrides: Map<String, String> = emptyMap(),
        freezeLearners: Boolean = false
    ): FCLvNext {
        val stores = HashMap<String, LooseSharedPreferences>()
        val context = mock<Context> {
            on { getSharedPreferences(any(), any()) } doAnswer { inv ->
                stores.getOrPut(inv.getArgument<String>(0)) { LooseSharedPreferences() }
            }
        }
        // Many places ask the context for the application context and use that to open preferences.
        whenever(context.applicationContext).doReturn(context)

        val prefValues = HashMap<String, Any>()
        if (settings != null) {
            loadSettings(settings, prefValues)
            // The learners and the experiment cards keep their state in their own preference files.
            settings.optJSONObject("stores")?.let { all ->
                for (name in all.keys()) {
                    val store = stores.getOrPut(name) { LooseSharedPreferences() }
                    val content = all.optJSONObject(name) ?: continue
                    for (k in content.keys()) {
                        val v = content.get(k)
                        if (v != JSONObject.NULL) store.map[k] = if (v is JSONObject) v.toString() else v
                    }
                }
            }
            // The meal history is exported as CSV rows at the top level, not as a store, so it is turned into the
            // lines that MealTimingStore reads here. Without this LatePot can never fire in a simulation: it gives
            // the dose back unchanged as soon as MealTimingStore.load comes back empty (found 25/12/2026).
            settings.optJSONObject("meal_timing")?.optJSONArray("rows")?.let { rows ->
                val lines = ArrayList<String>(rows.length())
                for (i in 0 until rows.length()) mealTimingLine(rows.optString(i))?.let { lines.add(it) }
                if (lines.isNotEmpty()) {
                    stores.getOrPut("fcl_meal_timing") { LooseSharedPreferences() }
                        .map["meals_v1"] = lines.joinToString("\n")
                }
            }
        }
        // The learners move settings by themselves. For a test of one setting they are switched off, or they would move it back.
        if (freezeLearners) {
            val learner = stores.getOrPut("df_learner_prefs") { LooseSharedPreferences() }
            learner.map["fcl_learner_mode"] = "OFF"
            learner.map["fcl_learner_mode_night"] = "OFF"
        }
        // Changes for one run. "key=value" is a preference by its key. "store:file:key=value" is a value in a preference file.
        // "sim:cover_scale=0.6" scales the cover curve (see CoverIsf.scale). Always reset, so no run leaks into the next.
        CoverIsf.scale = overrides["sim:cover_scale"]?.toDoubleOrNull() ?: 1.0
        // "sim:hang_scale=0" switches the long-hang part of the night plateau card off (see NightPlateau.hangScale).
        NightPlateau.hangScale = overrides["sim:hang_scale"]?.toDoubleOrNull() ?: 1.0
        // "sim:hang_dose=0.2" sets the own dose of the long hang (share of the need per 15 minutes, see NightPlateau.hangDoseFraction).
        NightPlateau.hangDoseFraction = overrides["sim:hang_dose"]?.toDoubleOrNull() ?: NightPlateau.HANG_DOSE_DEFAULT
        // "sim:brake_blend=0" or "=1": how much of the cover curve the peak IOB brake uses (see CoverIsf.brakeBlend).
        CoverIsf.brakeBlend = overrides["sim:brake_blend"]?.toDoubleOrNull() ?: CoverIsf.DEFAULT_BRAKE_BLEND
        // "sim:day_budget=0.8" sets the hourly budget of card 8 as a share of max SMB (see DayPlateau.budgetFactor).
        DayPlateau.budgetFactor = overrides["sim:day_budget"]?.toDoubleOrNull() ?: DayPlateau.DEFAULT_BUDGET_FACTOR
        // "sim:flat_trough=0" switches the flat trough off (only the old falling trough is left), "=1" is on.
        FlatTrough.strength = overrides["sim:flat_trough"]?.toDoubleOrNull() ?: FlatTrough.DEFAULT_STRENGTH
        // "sim:steep_release=0" keeps the full turn depth on a steep rise (as before 20/12), "=1" releases it.
        SteepRiseRelease.strength = overrides["sim:steep_release"]?.toDoubleOrNull() ?: SteepRiseRelease.DEFAULT_STRENGTH
        // "sim:early_floor=0" switches off the floor under the decay in a young meal, "=0.5" is the default.
        EarlyDecayFloor.floorLevel = overrides["sim:early_floor"]?.toDoubleOrNull() ?: EarlyDecayFloor.DEFAULT_FLOOR
        // "sim:floor_after_turn=1" puts the early-meal floor back after the turn cut; 0 is off (as before 23/12).
        EarlyDecayFloor.afterTurnStrength = overrides["sim:floor_after_turn"]?.toDoubleOrNull() ?: EarlyDecayFloor.DEFAULT_AFTER_TURN
        // "sim:veto_steps=3" measures the rise of the fallback turn veto over three readings; 1 is as before 23/12.
        FallbackVetoRise.steps = overrides["sim:veto_steps"]?.toIntOrNull() ?: FallbackVetoRise.DEFAULT_STEPS
        // "sim:meal_open=1" keeps the meal clock running while the BG still stands over its start; 0 is off.
        MealNotOverYet.strength = overrides["sim:meal_open"]?.toDoubleOrNull() ?: MealNotOverYet.DEFAULT_STRENGTH
        // "sim:hang_from=30|sim:hang_to=75" moves the ramp of card 8; the defaults are 45 and 105.
        DayPlateau.hangFrom = overrides["sim:hang_from"]?.toDoubleOrNull() ?: DayPlateau.HANG_FROM
        DayPlateau.hangTo = overrides["sim:hang_to"]?.toDoubleOrNull() ?: DayPlateau.HANG_TO
        // "store:fcl_experiment_strengths:rise_without_dose=25" turns the new card on in a simulation.
        // "sim:cover_blend=0.35" sets the blend weight of CoverDecay directly; 0 keeps the normal calculation.
        CoverDecay.blendWeightOverride = overrides["sim:cover_blend"]?.toDoubleOrNull() ?: 0.0
        // "sim:recent_taper=0" switches off the taper on the insulin delivered in the last minutes; 1 is normal.
        RecentDeliveryTaper.strength = overrides["sim:recent_taper"]?.toDoubleOrNull() ?: RecentDeliveryTaper.DEFAULT_STRENGTH
        // "sim:commit_ratio=1" switches on the falling ceiling over a burst of doses; 0 is off.
        CommitRatioTaper.strength = overrides["sim:commit_ratio"]?.toDoubleOrNull() ?: CommitRatioTaper.DEFAULT_STRENGTH
        // "sim:omslag_cut=0.30" weakens BOTH turn brakes; 0.60 is the normal strength and 0.0 removes them.
        // Measurement only, see OmslagBrake. The app never reads this.
        OmslagBrake.directCutFraction = overrides["sim:omslag_cut"]?.toDoubleOrNull() ?: OmslagBrake.DEFAULT_DIRECT_CUT_FRACTION
        // "sim:backstop_relax=1" undoes the cuts of the six backstop layers; 0 leaves them all in full.
        // Measurement only, see BackstopRelax. The hypo layers are not in the set. The app never reads this.
        BackstopRelax.setAll(overrides["sim:backstop_relax"]?.toDoubleOrNull() ?: BackstopRelax.DEFAULT_STRENGTH)
        // One layer at a time, to split the gain from the lows. Set after setAll so a single layer wins.
        BackstopRelax.fallbackTurnVeto = overrides["sim:relax_fallback"]?.toDoubleOrNull() ?: BackstopRelax.fallbackTurnVeto
        BackstopRelax.smallCorrectionCooldown = overrides["sim:relax_cooldown"]?.toDoubleOrNull() ?: BackstopRelax.smallCorrectionCooldown
        BackstopRelax.persist = overrides["sim:relax_persist"]?.toDoubleOrNull() ?: BackstopRelax.persist
        BackstopRelax.holdCorrections = overrides["sim:relax_hold"]?.toDoubleOrNull() ?: BackstopRelax.holdCorrections
        BackstopRelax.postpeakLockout = overrides["sim:relax_lockout"]?.toDoubleOrNull() ?: BackstopRelax.postpeakLockout
        BackstopRelax.trajectoryDamping = overrides["sim:relax_trajectory"]?.toDoubleOrNull() ?: BackstopRelax.trajectoryDamping
        // "sim:relax_pair=0.5" relaxes only the two layers that carried the gain on 25/12/2026:
        // FALLBACK_TURN_VETO (TITR +3.75) and PERSIST (TITR +2.43). Set last so it wins over the single ones.
        overrides["sim:relax_pair"]?.toDoubleOrNull()?.let {
            BackstopRelax.fallbackTurnVeto = it
            BackstopRelax.persist = it
        }
        for ((k, v) in overrides) {
            if (k.startsWith("sim:")) continue
            val value: Any = v.toIntOrNull() ?: v.toDoubleOrNull() ?: v.toBooleanStrictOrNull() ?: v
            if (k.startsWith("store:")) {
                val parts = k.split(':', limit = 3)
                stores.getOrPut(parts[1]) { LooseSharedPreferences() }.map[parts[2]] = value
            } else {
                prefValues[k] = value
            }
        }
        return FCLvNext(
            preferences = fakePreferences(prefValues),
            iobCobCalculator = mock<IobCobCalculator>(),
            profileFunction = mock<ProfileFunction>(),
            context = context,
            cycleLogRepository = mock<FCLCycleLogRepository>()
        )
    }

    /**
     * A [Preferences] that answers every read with the default of the key, unless a value was put before.
     * Later a settings export of the user can be loaded into [store].
     */
    @Suppress("UNCHECKED_CAST")
    internal fun fakePreferences(store: MutableMap<String, Any> = HashMap()): Preferences {
        // The answer may return null (a put, or a key without a value), so it is typed as nullable and cast once.
        val answer = Answer<Any?> { inv ->
            val key = inv.arguments.getOrNull(0)
            when (inv.method.name) {
                "get" -> readDefault(key, store)
                "getIfExists" -> (key as? NonPreferenceKey)?.let { store[it.key] }
                "put" -> {
                    if (key is NonPreferenceKey) store[key.key] = inv.arguments.last() as Any
                    null
                }
                else -> Mockito.RETURNS_DEFAULTS.answer(inv)
            }
        }
        return mock<Preferences>(defaultAnswer = answer as Answer<Any>)
    }

    /**
     * One exported meal row (see MealTimingStore.CSV_HEADER) as the line that MealTimingStore.parseLine reads.
     * The export holds 14 fields with the times as ISO text; the store keeps 12 fields with the times in
     * milliseconds, and leaves out rise and share30, which it works out itself.
     */
    private fun mealTimingLine(csv: String): String? {
        val p = csv.split(";")
        if (p.size < 14) return null
        return try {
            listOf(
                Instant.parse(p[0]).toEpochMilli(), Instant.parse(p[1]).toEpochMilli(),
                p[2], p[3], p[5], p[6], p[7], p[8], p[9], p[10], p[12], p[13]
            ).joinToString("|")
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Copies the user settings from the settings JSON into the fake preferences, by the key of each preference.
     * The "tuning" block already uses the real key names. The "settings" block uses short names, mapped here.
     */
    private fun loadSettings(json: JSONObject, into: MutableMap<String, Any>) {
        json.optJSONObject("tuning")?.let { tuning ->
            for (k in tuning.keys()) if (k.startsWith("fcl_vnext_")) into[k] = tuning.get(k)
        }
        json.optJSONObject("settings")?.let { s ->
            fun copy(from: String, to: String) { if (s.has(from)) into[to] = s.get(from) }
            copy("sterkte_pct", "fcl_vnext_sterkte")
            copy("timing_pct", "fcl_vnext_timing")
            copy("volhoudendheid_pct", "fcl_vnext_volhoudendheid")
            copy("nf_level", "fcl_vnext_nf_level")
            copy("max_bolus_dag", "max_bolus_day")
            copy("max_bolus_nacht", "max_bolus_night")
            copy("dose_distribution", "fcl_vnext_dose_distribution_style")
            copy("ochtend_start", "fcl_ochtend_start")
            copy("ochtend_start_weekend", "fcl_ochtend_start_weekend")
            copy("nacht_start", "fcl_nacht_start")
            copy("weekend_dagen", "fcl_weekend_dagen")
        }
        json.optJSONObject("tuning")?.optString("night_response_style")?.takeIf { it.isNotEmpty() }
            ?.let { into["fcl_vnext_night_response_style"] = it }
    }

    private fun readDefault(key: Any?, store: Map<String, Any>): Any? = when (key) {
        is DoubleNonPreferenceKey -> (store[key.key] as? Number)?.toDouble() ?: key.defaultValue
        is IntNonPreferenceKey -> (store[key.key] as? Number)?.toInt() ?: key.defaultValue
        is BooleanNonPreferenceKey -> store[key.key] as? Boolean ?: key.defaultValue
        is StringNonPreferenceKey -> store[key.key] as? String ?: key.defaultValue
        is LongNonPreferenceKey -> (store[key.key] as? Number)?.toLong() ?: key.defaultValue
        is UnitDoublePreferenceKey -> (store[key.key] as? Number)?.toDouble() ?: key.defaultValue
        is DoubleComposedNonPreferenceKey -> key.defaultValue
        is IntComposedNonPreferenceKey -> key.defaultValue
        is BooleanComposedNonPreferenceKey -> key.defaultValue
        is StringComposedNonPreferenceKey -> key.defaultValue
        is LongComposedNonPreferenceKey -> key.defaultValue
        else -> null
    }

    internal fun readLog(file: File): List<LogRow> {
        val lines = file.readLines().filter { it.isNotBlank() }
        val header = lines.first().split(';').withIndex().associate { it.value to it.index }
        fun col(name: String) = header[name] ?: error("Column '$name' not in the log file")
        val iTs = col("ts_utc"); val iBg = col("bg_mmol"); val iTarget = col("target_mmol")
        val iIob = col("iob"); val iHead = col("iob_headroom"); val iIsf = col("effective_isf")
        val iNight = col("is_night"); val iRealB = col("real_delivered_basal_u"); val iRealBol = col("real_delivered_bolus_u")
        val iProf = col("profile_basal_u_h"); val iExt = col("external_bolus_u"); val iMult = col("aaps_multiplier")
        val iCmd = col("commanded_dose"); val iFinal = col("final_dose"); val iDel = col("delivered_total")
        return lines.drop(1).mapNotNull { line ->
            val f = line.split(';')
            if (f.size <= iFinal) return@mapNotNull null
            fun d(i: Int) = f[i].replace(',', '.').toDoubleOrNull() ?: 0.0
            val iob = d(iIob)
            LogRow(
                tsMs = Instant.parse(f[iTs]).toEpochMilli(),
                deliveredTotal = d(iDel),
                bg = d(iBg), target = d(iTarget), iob = iob, maxIob = iob + d(iHead), isf = d(iIsf),
                isNight = f[iNight].equals("true", ignoreCase = true),
                realBasalU = d(iRealB), realBolusU = d(iRealBol), profileBasalUh = d(iProf),
                externalBolusU = d(iExt), aapsMultiplier = d(iMult).let { if (it <= 0.0) 1.0 else it },
                loggedCommanded = d(iCmd), loggedFinal = d(iFinal)
            )
        }
    }

    /**
     * In-memory SharedPreferences that reads numbers loosely: a value loaded from JSON as 1 can be read with
     * getFloat, getInt or getLong. The settings JSON does not say which type each value had on the phone.
     */
    private class LooseSharedPreferences : SharedPreferences {

        val map = HashMap<String, Any?>()

        private val editor = object : SharedPreferences.Editor {
            override fun putString(k: String, v: String?) = apply { map[k] = v }
            override fun putStringSet(k: String, v: MutableSet<String>?) = apply { map[k] = v }
            override fun putInt(k: String, v: Int) = apply { map[k] = v }
            override fun putLong(k: String, v: Long) = apply { map[k] = v }
            override fun putFloat(k: String, v: Float) = apply { map[k] = v }
            override fun putBoolean(k: String, v: Boolean) = apply { map[k] = v }
            override fun remove(k: String) = apply { map.remove(k) }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }

        override fun getAll(): MutableMap<String, *> = map
        override fun getString(k: String, d: String?): String? = if (map.containsKey(k)) map[k]?.toString() else d

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(k: String, d: MutableSet<String>?): MutableSet<String>? =
            if (map.containsKey(k)) map[k] as? MutableSet<String> else d

        override fun getInt(k: String, d: Int): Int = (map[k] as? Number)?.toInt() ?: d
        override fun getLong(k: String, d: Long): Long = (map[k] as? Number)?.toLong() ?: d
        override fun getFloat(k: String, d: Float): Float = (map[k] as? Number)?.toFloat() ?: d
        override fun getBoolean(k: String, d: Boolean): Boolean = map[k] as? Boolean ?: d
        override fun contains(k: String): Boolean = map.containsKey(k)
        override fun edit(): SharedPreferences.Editor = editor
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    /** About 3 hours of 5 minute points, like the BG history the phone hands to the algorithm. */
    private const val HISTORY_POINTS = 36
    private const val CYCLE_HOURS = 5.0 / 60.0
}
