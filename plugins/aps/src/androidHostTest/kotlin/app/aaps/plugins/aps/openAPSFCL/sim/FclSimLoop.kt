package app.aaps.plugins.aps.openAPSFCL.sim

import app.aaps.plugins.aps.openAPSFCL.vnext.DayPlateau
import app.aaps.plugins.aps.openAPSFCL.vnext.FCLvNextInput
import app.aaps.plugins.aps.openAPSFCL.vnext.LatePot
import org.joda.time.DateTime
import org.joda.time.DateTimeUtils
import org.json.JSONObject
import java.io.File
import java.time.Instant
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Closed loop: the algorithm gives a dose, a simple body model turns that dose into a new BG, and the
 * algorithm sees that BG in the next cycle. Load it through [IsolatedLoader] like [FclSimDriver].
 *
 * The body model is
 *   BG(t+1) = BG(t) + disturbance(t) - ISF * insulinEffect(t)
 * The disturbance is what the BG did that the insulin does not explain (meals, liver, stress, sensor noise).
 * It is taken from the log of a real day. With the doses of that day the model gives back exactly the real BG.
 * With other doses, the BG goes another way, and that is the whole point of the simulation.
 *
 * The insulin curve (peak 43 min, duration 327 min) was fitted on the IOB of the logs of the user.
 */
object FclSimLoop {

    private const val SLOT_MS = 5 * 60 * 1000L
    private const val PEAK_MIN = 42.6
    private const val DIA_MIN = 326.9
    private const val HISTORY_POINTS = 36
    private const val BG_MIN = 2.0
    private const val BG_MAX = 25.0

    /** One meal window. Times in ms. [gateHi] = [gateLo] = 0 means no gate, [payback] 0 means no payback. */
    private class MealWindow(
        val from: Long, val to: Long, val scale: Double,
        val gateLo: Double, val gateHi: Double, val payback: Double, val expiryMs: Double,
        val minDoseU: Double, val delayMs: Double,
        val extraFrac: Double, val payFrac: Double, val parts: Int, val skip: Int, val commitMinU: Double, val timeMode: Boolean,
        val debtMode: Boolean = false, val fullMs: Double = 0.0, val endMs: Double = 0.0,
        val lowFrom: Double = 4.0, val lowTo: Double = 5.0,
        val potRiseMmol: Double = 0.0, val potUPerMmol: Double = 0.0, val potMul: Double = 0.0, val potGrow: Double = 1.2,
        val potFromMs: Double = 0.0,
        val potHang: Boolean = false,
        val card9Percent: Int = 0
    )

    /** 0 at x = 0 and below, 1 at x = 1 and above, smooth in between. */
    private fun smoothRamp(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    /** Least squares slope (mmol/L/h) of the BG points of the last [minutes] minutes; NaN with fewer than 2 points. */
    private fun slopeOf(history: ArrayDeque<Pair<DateTime, Double>>, minutes: Int): Double {
        val last = history.lastOrNull() ?: return Double.NaN
        val from = last.first.millis - minutes * 60_000L
        val pts = history.filter { it.first.millis >= from }
        if (pts.size < 2) return Double.NaN
        val xs = pts.map { (it.first.millis - from) / 3_600_000.0 }
        val ys = pts.map { it.second }
        val mx = xs.average()
        val my = ys.average()
        val sxx = xs.sumOf { (it - mx) * (it - mx) }
        if (sxx <= 0.0) return Double.NaN
        return xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / sxx
    }

    /** Minutes over which the late pot fades in (see potFromMin). */
    private const val POT_FADE_MIN = 30.0

    /** A dose of at least this size (bolus plus basal of one cycle) counts as the first commit of a meal window. */
    private const val FIRST_COMMIT_MIN_U = 1.0

    /** The phantom dose of the insulin that was already on board at the start of the log, given an hour before it. */
    private const val PHANTOM_LAG_SLOTS = 12

    /** Rescue carbs: eaten when the BG is below 3.6, until it is back at 4.5. About 15 g gives 0.6 mmol/L per 5 minutes. */
    private const val RESCUE_BELOW = 3.6
    private const val RESCUE_UNTIL = 4.5
    private const val RESCUE_RISE_PER_SLOT = 0.6
    private const val RESCUE_MIN_GAP_SLOTS = 12

    /**
     * @param isfScale 1.0 = the body responds as the ISF in the log says. 0.7 = insulin works 30 percent weaker.
     * @param mealScale scales the disturbance, 1.0 = as in the real day. Only positive disturbance is scaled.
     * @param useAlgorithm false = give the model the doses of the log (a check that the model rebuilds the real BG).
     */
    @JvmStatic
    fun closedLoop(
        csvPath: String,
        settingsPath: String,
        outPath: String,
        isfScale: Double,
        mealScale: Double,
        useAlgorithm: Boolean,
        overrides: String = "",
        freezeLearners: Boolean = false,
        windowSpec: String = ""
    ): String {
        val rows = FclSimDriver.readLog(File(csvPath))
        require(rows.size > 40) { "Log is too short" }
        val settings = settingsPath.takeIf { it.isNotBlank() && File(it).exists() }?.let { JSONObject(File(it).readText()) }

        // Put the rows on a regular 5 minute grid. A slot without a row is a gap in the log.
        val firstSlot = slotOf(rows.first().tsMs)
        val lastSlot = slotOf(rows.last().tsMs)
        val n = (lastSlot - firstSlot + 1).toInt()
        val row = arrayOfNulls<FclSimDriver.LogRow>(n)
        for (r in rows) row[(slotOf(r.tsMs) - firstSlot).toInt()] = r

        val k = (DIA_MIN / 5).toInt() + 2
        val iobW = DoubleArray(k) { iobCurve(it * 5.0) }
        val actW = DoubleArray(k) { actCurve(it * 5.0) }

        // Net dose of the real day (above the scheduled basal), and the effect it had.
        val loggedDose = DoubleArray(n) { row[it]?.let { r -> r.deliveredTotal + r.externalBolusU } ?: 0.0 }
        val loggedNet = DoubleArray(n) { i -> row[i]?.let { loggedDose[i] - it.profileBasalUh / 12.0 } ?: 0.0 }
        // The log starts with insulin on board from before the log. It is put in as one dose an hour before the start,
        // sized so that the IOB at the start matches the IOB of the log.
        val phantomDose = max(0.0, row[0]!!.iob) / iobW[PHANTOM_LAG_SLOTS]
        val phantomIob = DoubleArray(n) { i -> phantomDose * iobW.getOrElse(PHANTOM_LAG_SLOTS + i) { 0.0 } }
        val phantomAct = DoubleArray(n) { i -> phantomDose * actW.getOrElse(PHANTOM_LAG_SLOTS + i) { 0.0 } }
        val loggedAct = convolve(loggedNet, actW).let { c -> DoubleArray(n) { c[it] + phantomAct[it] } }
        // (the effect of the real doses is the same in every world, only the strength of the body changes)

        // Disturbance: what the BG did next, plus what the insulin took away. The true ISF of the body is not known
        // (the closed loop data cannot tell it), so every isfScale is a world of its own. The disturbance is derived
        // with the same scale, so each world explains the real day exactly: with the doses of that day it gives the real BG.
        val disturbance = DoubleArray(n) { i ->
            val a = row[i]; val b = row.getOrNull(i + 1)
            if (a == null || b == null) Double.NaN else (b.bg - a.bg) + a.isf * isfScale * loggedAct[i]
        }

        val changes = overrides.split('|').filter { it.contains('=') }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val fcl = FclSimDriver.buildAlgorithm(settings, changes, freezeLearners)
        val history = ArrayDeque<Pair<DateTime, Double>>()
        val simDose = DoubleArray(n)
        val simNet = DoubleArray(n)
        val simBg = DoubleArray(n) { Double.NaN }
        val simIob = DoubleArray(n) { Double.NaN }
        var bg = row[0]!!.bg
        var prevBasalU = 0.0
        var prevBolusU = 0.0
        var failures = 0
        var firstFailure = ""
        var rescueActive = false
        var rescues = 0
        var lastRescueSlot = -1000
        val out = StringBuilder("ts_utc;bg_logged;bg_sim;dose_logged;dose_sim;iob_sim\n")
        // FCL_SIM_NIGHT_ONLY=1 (10/12/2026): a fair test for a setting that works at night only. The algorithm runs the whole
        // time (so its own state is kept), but by day the doses of the real log are applied, and every night starts with the
        // real BG and the real BG history. So every run has the same start of the night, and a difference in the night is
        // the effect of the setting. Without this, a small change at night moves the meals of the next day and the nights
        // can no longer be compared one by one.
        val nightOnly = useAlgorithm && System.getenv("FCL_SIM_NIGHT_ONLY") == "1"

        // Meal windows (12/2026): windowSpec = "fromMs:toMs:scale|fromMs:toMs:scale". The algorithm runs the whole time,
        // but outside a window the doses of the real log are applied. Every window starts with the real BG and the real
        // BG history. Inside a window the algorithm is free, except that the FIRST dose of 0.3 U or more is multiplied
        // by the scale of that window. Empty = off.
        // Optional fields after the scale: gateLo:gateHi:payback:expiryMin
        //  gate: the extra part of the scale is faded in with the BG at the commit (0 at gateLo, full at gateHi)
        //  payback: this share of the extra dose is taken off the doses that follow (never below zero per cycle)
        //  expiryMin: the debt is dropped this many minutes after the commit
        //  minDoseU: only doses of this size or more (before payback) are used to pay back (0 = every dose)
        //  delayMin: paying back starts this many minutes after the commit
        //  extraFrac: fixed extra dose = this share of the max SMB (replaces the scale), the total is kept at the max SMB
        //  payFrac, parts, skip: payback of extraFrac mode: payFrac of the extra dose, in [parts] equal parts, taken off
        //   the commits after the first one, after [skip] commits have been skipped
        //  commitMin: size of a dose that counts as a commit
        //  timeMode (1): the payback does not wait for commits. [skip] cycles after the commit nothing is taken off, then
        //   [parts] cycles in a row each have one equal part taken off their dose, big or small (a part larger than that
        //   dose is cut to the dose, the rest is not paid)
        //  timeMode 2 (debt mode): debt = payFrac x extra. After [skip] cycles, each cycle takes at most 1/3 of the debt off the
        //   dose (never more than the dose) until the debt is paid. The step is full until fullMin (field 15), fades to 0 at
        //   endMin (field 16), then the debt is dropped. Low BG: the step fades out between lowFrom and lowTo (fields 17, 18) and
        //   the debt is dropped below lowFrom. Set parts to 0 in this mode.
        //  Meal pot (fields 19 to 22, 18/12/2026, 0 = off): potRise = usual total rise of a meal (mmol/L), potUPerMmol = usual
        //   insulin per mmol/L of rise, above the profile basal share (as u240 in meal_timing), potMul = size of the pot, potGrow (default 1.2). The pot (U) is
        //   potMul x potUPerMmol x expected total rise, with expected total rise = max(potRise, potGrow x rise so far). The rise
        //   so far is from the lowest simulated BG since 90 minutes before the window start. Every dose in the window is
        //   multiplied by smooth(room / dose), room = pot - insulin given in the window so far above the profile basal share.
        //   The algorithm gives one total dose per cycle (as temp basal, bolus or both, see the dose distribution style); the pot
        //   cuts that total, bolus and basal part in the same proportion. Only a share as big as the profile basal is never cut. So a steep start
        //   still gets its dose at once, but the total of a meal no longer grows with the slope, only with the rise itself.
        //  potFromMin (field 23, default 0): "late pot". The pot only cuts from this many minutes after the window start; it fades
        //   in smoothly over [POT_FADE_MIN] minutes, no step. The insulin of the early minutes still counts for the pot.
        //  potHang (field 24, 1 = on): the pot does not brake while the BG hangs high (slow carbs still there). Hang weight =
        //   DayPlateau.flatFactor(slope 20 min) x DayPlateau.heightFactor(BG, target), the same measure as card 8.
        //  card9Percent (field 25): card 9 exactly as in the app, with this slider (0 to 100): the functions of LatePot for the pot
        //   share, the time weight (meal start = window start + 30 minutes), the hang weight and the cut. Uses potRise and potUPerMmol.
        val windows = windowSpec.split('|').filter { it.count { c -> c == ':' } >= 2 }.map {
            val p = it.split(':')
            MealWindow(
                p[0].toLong(), p[1].toLong(), p[2].toDouble(),
                p.getOrNull(3)?.toDouble() ?: 0.0, p.getOrNull(4)?.toDouble() ?: 0.0,
                p.getOrNull(5)?.toDouble() ?: 0.0, (p.getOrNull(6)?.toDouble() ?: 0.0) * 60_000.0,
                p.getOrNull(7)?.toDouble() ?: 0.0, (p.getOrNull(8)?.toDouble() ?: 0.0) * 60_000.0,
                p.getOrNull(9)?.toDouble() ?: 0.0, p.getOrNull(10)?.toDouble() ?: 0.0, p.getOrNull(11)?.toInt() ?: 0,
                p.getOrNull(12)?.toInt() ?: 0, p.getOrNull(13)?.toDouble() ?: FIRST_COMMIT_MIN_U,
                p.getOrNull(14) == "1",
                p.getOrNull(14) == "2", (p.getOrNull(15)?.toDouble() ?: 30.0) * 60_000.0, (p.getOrNull(16)?.toDouble() ?: 75.0) * 60_000.0,
                p.getOrNull(17)?.toDouble() ?: 4.0, p.getOrNull(18)?.toDouble() ?: 5.0,
                p.getOrNull(19)?.toDouble() ?: 0.0, p.getOrNull(20)?.toDouble() ?: 0.0, p.getOrNull(21)?.toDouble() ?: 0.0,
                p.getOrNull(22)?.toDouble() ?: 1.2,
                (p.getOrNull(23)?.toDouble() ?: 0.0) * 60_000.0,
                p.getOrNull(24) == "1",
                p.getOrNull(25)?.toIntOrNull() ?: 0
            )
        }
        val windowMode = useAlgorithm && windows.isNotEmpty()
        var activeWindow: MealWindow? = null
        var firstCommitDone = false
        var debtU = 0.0
        var debtUntilMs = 0L
        var debtFromMs = 0L
        var skipLeft = 0
        var commitSlot = 0
        var partsLeft = 0
        var partU = 0.0
        var debtLeft = 0.0
        var debtStep = 0.0
        var grantMs = 0L
        var potGivenU = 0.0
        var potLowBg = Double.NaN
        // Max SMB for the extra dose: the lowest of the profile limit and the learned value
        val effectiveJson = settings?.optJSONObject("effective")
        val profileJson = settings?.optJSONObject("settings")
        val maxSmbDay = min(effectiveJson?.optDouble("max_smb_day", 3.5) ?: 3.5, profileJson?.optDouble("max_bolus_dag", 99.0) ?: 99.0)
        val maxSmbNight = min(effectiveJson?.optDouble("max_smb_night", 2.0) ?: 2.0, profileJson?.optDouble("max_bolus_nacht", 99.0) ?: 99.0)
        // Per window: every dose of 1.0 U or more the algorithm wanted (before scaling and payback), for the analysis
        val commitLog = StringBuilder()
        // 18/12/2026: the status lines of the day plateau card, so the effect of card 8 can be counted in a run.
        val cardLog = StringBuilder()
        // 19/12/2026: the new-meal reset and the flat trough, so a run can be checked per firing.
        val troughLog = StringBuilder()

        try {
            for (i in 0 until n) {
                val r = row[i]
                if (r == null) { // gap in the log: no cycle, the BG model has no disturbance to follow
                    continue
                }
                val prev = row.getOrNull(i - 1)
                if (prev == null || i == 0) bg = r.bg // after a gap, start again from the real BG
                if (nightOnly && r.isNight && prev?.isNight != true) {
                    // Start of a night: the real BG and the real BG history, the same for every run
                    bg = r.bg
                    history.clear()
                    for (j in max(0, i - HISTORY_POINTS + 1) until i) row[j]?.let { history.addLast(DateTime(it.tsMs) to it.bg) }
                }
                val window = if (windowMode) windows.firstOrNull { r.tsMs >= it.from && r.tsMs < it.to } else null
                if (window != null && window != activeWindow) {
                    // Start of a window: the real BG and the real BG history, the same for every run
                    bg = r.bg
                    history.clear()
                    for (j in max(0, i - HISTORY_POINTS + 1) until i) row[j]?.let { history.addLast(DateTime(it.tsMs) to it.bg) }
                    firstCommitDone = false
                    debtU = 0.0
                    partsLeft = 0
                    skipLeft = 0
                    debtLeft = 0.0
                    potGivenU = 0.0
                    potLowBg = history.filter { it.first.millis >= r.tsMs - 90 * 60_000L }.minOfOrNull { it.second } ?: bg
                }
                activeWindow = window
                simBg[i] = bg
                val ts = r.tsMs
                DateTimeUtils.setCurrentMillisFixed(ts)
                history.addLast(DateTime(ts) to bg)
                while (history.size > HISTORY_POINTS) history.removeFirst()

                // IOB the algorithm sees: the doses of earlier cycles only
                val iob = pastEffect(simNet, iobW, i) + phantomIob[i]
                simIob[i] = iob

                var dose: Double
                if (useAlgorithm) {
                    val input = FCLvNextInput(
                        bgNow = bg,
                        bgHistory = history.toList(),
                        currentIOB = iob,
                        maxIOB = r.maxIob,
                        effectiveISF = r.isf,
                        targetBG = r.target,
                        isNight = r.isNight,
                        realDeliveredBasalU = prevBasalU,
                        realDeliveredBolusU = prevBolusU,
                        profileBasalUH = r.profileBasalUh,
                        aapsMultiplier = r.aapsMultiplier
                    )
                    try {
                        val advice = fcl.getAdvice(input)
                        advice.statusText.lineSequence().filter { it.startsWith("DAG-PLATEAU") }.forEach {
                            cardLog.append("${r.tsMs};%.2f;".format(bg)).append(it.trim()).append('\n')
                        }
                        advice.statusText.lineSequence()
                            .filter { it.startsWith("VLAKKE TROG") || it.startsWith("NIEUWE") }
                            .forEach {
                                troughLog.append("${r.tsMs};%.2f;".format(bg)).append(it.trim()).append('\n')
                            }
                        var bolusPart = if (advice.shouldDeliver) advice.bolusAmount else 0.0
                        var basalPart = if (advice.shouldDeliver) advice.basalRate / 12.0 else 0.0
                        if (window != null) {
                            val raw = bolusPart + basalPart
                            if (raw >= window.commitMinU) {
                                commitLog.append("RAW;${window.from};${(r.tsMs - window.from) / 60000};%.3f;${if (firstCommitDone) "LATER" else "FIRST"};%.2f\n".format(raw, bg))
                            }
                            if (!firstCommitDone && raw >= window.commitMinU) {
                                // The whole dose is scaled (bolus and basal part): early doses are often basal only
                                firstCommitDone = true
                                val gate = if (window.gateHi > window.gateLo) smoothRamp((bg - window.gateLo) / (window.gateHi - window.gateLo)) else 1.0
                                val applied = if (window.scale > 1.0) 1.0 + (window.scale - 1.0) * gate else window.scale
                                bolusPart *= applied
                                basalPart *= applied
                                var extra = raw * (applied - 1.0)
                                if (window.extraFrac > 0) {
                                    // Fixed extra dose: a share of the max SMB, the total dose stays at the max SMB
                                    val maxSmb = if (r.isNight) maxSmbNight else maxSmbDay
                                    bolusPart = advice.bolusAmount.takeIf { advice.shouldDeliver } ?: 0.0
                                    basalPart = advice.basalRate / 12.0
                                    extra = min(window.extraFrac * maxSmb, max(0.0, maxSmb - raw))
                                    bolusPart += extra
                                    if (window.debtMode && window.payFrac > 0) {
                                        debtLeft = extra * window.payFrac
                                        debtStep = debtLeft / 3.0
                                        commitSlot = i
                                        grantMs = r.tsMs
                                    } else if (window.payFrac > 0 && window.parts > 0) {
                                        partU = extra * window.payFrac / window.parts
                                        partsLeft = window.parts
                                        skipLeft = window.skip
                                        commitSlot = i
                                        debtUntilMs = r.tsMs + window.expiryMs.toLong()
                                    }
                                }
                                if (window.extraFrac <= 0 && extra > 0 && window.payback > 0) {
                                    debtU = extra * window.payback
                                    debtUntilMs = r.tsMs + window.expiryMs.toLong()
                                    debtFromMs = r.tsMs + window.delayMs.toLong()
                                }
                                commitLog.append("DOSE;${window.from};%.3f;%.3f;%.2f;%.2f\n".format(raw, applied, extra, debtU))
                            } else if (window.debtMode && debtLeft > 1e-9 && i - commitSlot > window.skip) {
                                // Debt mode: at most 1/3 of the debt per cycle, until it is paid, it expires or the BG is low
                                val age = r.tsMs - grantMs
                                if (age >= window.endMs || bg < window.lowFrom) {
                                    debtLeft = 0.0
                                } else {
                                    val fade = 1.0 - smoothRamp((age - window.fullMs) / (window.endMs - window.fullMs))
                                    val lowF = smoothRamp((bg - window.lowFrom) / (window.lowTo - window.lowFrom))
                                    val step = min(debtStep * fade * lowF, debtLeft)
                                    val cutBolus = min(step, bolusPart)
                                    bolusPart -= cutBolus
                                    val cutBasal = min(step - cutBolus, basalPart)
                                    basalPart -= cutBasal
                                    debtLeft -= cutBolus + cutBasal
                                    if (cutBolus + cutBasal > 0) commitLog.append("PAID;${window.from};${(r.tsMs - window.from) / 60000};%.3f;%.2f\n".format(cutBolus + cutBasal, debtLeft))
                                }
                            } else if (window.timeMode && partsLeft > 0 && i - commitSlot > window.skip) {
                                // Payback by time: an equal part off each of the next cycles, whatever their size
                                val cutBolus = min(partU, bolusPart)
                                bolusPart -= cutBolus
                                val cutBasal = min(partU - cutBolus, basalPart)
                                basalPart -= cutBasal
                                partsLeft--
                                commitLog.append("PAID;${window.from};${(r.tsMs - window.from) / 60000};%.3f;%.2f\n".format(cutBolus + cutBasal, 0.0))
                            } else if (!window.timeMode && window.extraFrac > 0 && partsLeft > 0 && r.tsMs <= debtUntilMs && raw >= window.commitMinU) {
                                // Planned payback: skip the first commits, then take an equal part off each of the next ones
                                if (skipLeft > 0) {
                                    skipLeft--
                                } else {
                                    val cutBolus = min(partU, bolusPart)
                                    bolusPart -= cutBolus
                                    val cutBasal = min(partU - cutBolus, basalPart)
                                    basalPart -= cutBasal
                                    partsLeft--
                                    commitLog.append("PAID;${window.from};${(r.tsMs - window.from) / 60000};%.3f;%.2f\n".format(cutBolus + cutBasal, 0.0))
                                }
                            } else if (window.extraFrac <= 0 && debtU > 0 && r.tsMs >= debtFromMs && r.tsMs <= debtUntilMs && raw >= window.minDoseU) {
                                // Payback: take the debt off this dose, the bolus part first
                                val cutBolus = min(debtU, bolusPart)
                                bolusPart -= cutBolus
                                val cutBasal = min(debtU - cutBolus, basalPart)
                                basalPart -= cutBasal
                                debtU -= cutBolus + cutBasal
                                if (cutBolus + cutBasal > 0) commitLog.append("PAID;${window.from};${(r.tsMs - window.from) / 60000};%.3f;%.2f\n".format(cutBolus + cutBasal, debtU))
                            }
                        }
                        if (window != null && window.card9Percent > 0 && window.potUPerMmol > 0.0) {
                            // Card 9 as in the app (LatePot)
                            potLowBg = if (potLowBg.isNaN()) bg else min(potLowBg, bg)
                            val usual = LatePot.Usual(window.potRiseMmol, window.potUPerMmol, LatePot.MIN_MEALS)
                            val pot = LatePot.potU(usual, LatePot.potShare(window.card9Percent), bg - potLowBg)
                            val minutes = (r.tsMs - window.from) / 60_000.0 - 30.0
                            val slope = slopeOf(history, 20)
                            val hang = if (slope.isNaN()) 0.0 else LatePot.hangWeight(slope, bg, r.target)
                            val wanted = bolusPart + basalPart
                            val newDose = LatePot.cutDose(wanted, r.profileBasalUh / 12.0, pot, potGivenU, LatePot.timeWeight(minutes), hang)
                            if (wanted > 0.0 && newDose < wanted) {
                                val g = newDose / wanted
                                bolusPart *= g
                                basalPart *= g
                                if (wanted - newDose > 0.001) commitLog.append("POT;${window.from};${(r.tsMs - window.from) / 60000};%.3f;%.3f;%.2f\n".format(wanted, newDose, pot - potGivenU))
                            }
                        } else if (window != null && window.potMul > 0.0 && window.potUPerMmol > 0.0) {
                            // Meal pot: the total (above the profile basal share) follows the expected total rise, not the slope
                            potLowBg = if (potLowBg.isNaN()) bg else min(potLowBg, bg)
                            val riseSoFar = (bg - potLowBg).coerceAtLeast(0.0)
                            val expected = max(window.potRiseMmol, window.potGrow * riseSoFar)
                            val pot = window.potMul * window.potUPerMmol * expected
                            val basalSlot = r.profileBasalUh / 12.0
                            val wanted = bolusPart + basalPart
                            val above = (wanted - basalSlot).coerceAtLeast(0.0)
                            if (above > 0.0) {
                                // Only the part above the profile basal share is cut; bolus and basal part keep their proportion
                                val late = if (window.potFromMs > 0.0) {
                                    smoothRamp((r.tsMs - window.from - window.potFromMs) / (POT_FADE_MIN * 60_000.0))
                                } else {
                                    1.0
                                }
                                val hang = if (window.potHang) {
                                    val slope = slopeOf(history, 20)
                                    if (slope.isNaN()) 0.0 else DayPlateau.flatFactor(slope) * DayPlateau.heightFactor(bg, r.target)
                                } else {
                                    0.0
                                }
                                val f = 1.0 - (1.0 - smoothRamp((pot - potGivenU) / above)) * late * (1.0 - hang)
                                val g = (wanted - above * (1.0 - f)) / wanted
                                bolusPart *= g
                                basalPart *= g
                                if (f < 0.999) commitLog.append("POT;${window.from};${(r.tsMs - window.from) / 60000};%.3f;%.3f;%.2f\n".format(wanted, bolusPart + basalPart, pot - potGivenU))
                            }
                        }
                        if (window != null) potGivenU += (bolusPart + basalPart - r.profileBasalUh / 12.0).coerceAtLeast(0.0)
                        dose = bolusPart + basalPart
                        prevBolusU = bolusPart
                        prevBasalU = basalPart
                    } catch (e: Throwable) {
                        failures++
                        if (firstFailure.isEmpty()) firstFailure = e.stackTraceToString().lines().take(14).joinToString("\n")
                        dose = 0.0
                    }
                } else {
                    dose = loggedDose[i]
                }
                if (nightOnly && !r.isNight) {
                    // By day: the dose of the real log, so the day is the same in every run
                    dose = loggedDose[i]
                    prevBolusU = r.realBolusU
                    prevBasalU = r.realBasalU
                }
                if (windowMode && window == null) {
                    // Outside a window: the dose of the real log
                    dose = loggedDose[i]
                    prevBolusU = r.realBolusU
                    prevBasalU = r.realBasalU
                }
                simDose[i] = dose
                simNet[i] = dose - r.profileBasalUh / 12.0

                // Body model: next BG
                val effect = pastEffectIncluding(simNet, actW, i) + phantomAct[i]
                val d = disturbance[i]
                if (!d.isNaN()) {
                    val dScaled = if (d > 0) d * mealScale else d
                    bg = (bg + dScaled - r.isf * isfScale * effect).coerceIn(BG_MIN, BG_MAX)
                    // A real person eats fast carbs when the BG gets low. That is counted: it is how often the
                    // algorithm brought the user in trouble. The log has no such carbs at these moments, because
                    // the real BG did not get this low, so the rescue is added on top of the disturbance.
                    // In meal window mode there are no rescue carbs: the real log already has the real ones, and
                    // adding more would count them twice. A low is then seen in the lowest BG of the window.
                    if (!windowMode && bg < RESCUE_BELOW && !rescueActive && i - lastRescueSlot > RESCUE_MIN_GAP_SLOTS) {
                        rescueActive = true
                        rescues++
                        lastRescueSlot = i
                    }
                    if (rescueActive) {
                        bg = (bg + RESCUE_RISE_PER_SLOT).coerceIn(BG_MIN, BG_MAX)
                        if (bg >= RESCUE_UNTIL) rescueActive = false
                    }
                }
                out.append("${Instant.ofEpochMilli(ts)};${r.bg};${"%.2f".format(simBg[i]).replace(',', '.')};")
                out.append("${"%.3f".format(loggedDose[i]).replace(',', '.')};${"%.3f".format(dose).replace(',', '.')};${"%.2f".format(iob).replace(',', '.')}\n")
            }
        } finally {
            DateTimeUtils.setCurrentMillisSystem()
        }

        File(outPath).apply { parentFile?.mkdirs() }.writeText(out.toString())
        if (windowMode) File("$outPath.commits.txt").writeText(commitLog.toString().replace(',', '.'))
        if (cardLog.isNotEmpty()) File("$outPath.card8.txt").writeText(cardLog.toString())
        if (troughLog.isNotEmpty()) File("$outPath.trough.txt").writeText(troughLog.toString())
        // The rises are always found with the ISF of the log, so every world is judged on the same rises.
        val riseBasis = DoubleArray(n) { i ->
            val a = row[i]; val b = row.getOrNull(i + 1)
            if (a == null || b == null) Double.NaN else (b.bg - a.bg) + a.isf * loggedAct[i]
        }
        val summary = summarize(row, riseBasis, loggedDose, simDose, simBg, failures, firstFailure, isfScale, mealScale, useAlgorithm) +
            "rescues (BG below $RESCUE_BELOW, fast carbs eaten): $rescues in ${"%.1f".format(idxCount(simBg) / 288.0).replace(',', '.')} days\n" +
            lowSideLine(simBg) +
            kpiLine(row, riseBasis, loggedDose, simDose, simBg, rescues)
        File("$outPath.summary.txt").writeText(summary)
        return summary
    }

    private fun summarize(
        row: Array<FclSimDriver.LogRow?>,
        d: DoubleArray,
        loggedDose: DoubleArray,
        simDose: DoubleArray,
        simBg: DoubleArray,
        failures: Int,
        firstFailure: String,
        isfScale: Double,
        mealScale: Double,
        useAlgorithm: Boolean
    ): String {
        val idx = row.indices.filter { row[it] != null && !simBg[it].isNaN() }
        val realBg = idx.map { row[it]!!.bg }
        val simB = idx.map { simBg[it] }
        val sb = StringBuilder()
        sb.append("mode=${if (useAlgorithm) "algorithm" else "logged doses"} isfScale=$isfScale mealScale=$mealScale\n")
        sb.append("cycles=${idx.size} failed=$failures\n")
        if (firstFailure.isNotEmpty()) sb.append("first failure:\n$firstFailure\n")
        sb.append("total dose  real=%.1f U  sim=%.1f U\n".format(idx.sumOf { loggedDose[it] }, idx.sumOf { simDose[it] }))
        sb.append(rangeLine("real", realBg))
        sb.append(rangeLine("sim ", simB))
        val er = episodeLead(row, d, loggedDose)
        val es = episodeLead(row, d, simDose)
        sb.append("episodes=${er.size}; minutes from start of a rise to 1.0 U given (120 = not reached)\n")
        sb.append("  real: median=%.0f mean=%.0f\n".format(median(er), er.average()))
        sb.append("  sim : median=%.0f mean=%.0f\n".format(median(es), es.average()))
        return sb.toString()
    }

    private fun rangeLine(name: String, bg: List<Double>): String {
        fun pct(f: (Double) -> Boolean) = 100.0 * bg.count(f) / bg.size
        return "%s: mean=%.2f  <3.0=%.1f%%  <3.9=%.1f%%  3.9-10=%.1f%%  >10=%.1f%%  >13=%.1f%%  min=%.1f max=%.1f\n".format(
            name, bg.average(), pct { it < 3.0 }, pct { it < 3.9 }, pct { it in 3.9..10.0 }, pct { it > 10.0 }, pct { it > 13.0 },
            bg.min(), bg.max()
        )
    }

    /**
     * For every meal like rise that starts in the real data, the minutes until [dose] adds up to 1.0 U. 120 when
     * it does not. A rise starts when the 30 minute sum of the disturbance is more than 2.0 mmol/L above the median
     * of that sum in the 4 hours before (the disturbance is positive most of the day, so only a jump counts).
     * Starts less than 90 minutes after the last time the condition held are one rise. The starts come from the
     * real data, so every run is judged on the same rises. About 3 per day, mostly at breakfast, lunch and dinner.
     */
    private fun episodeLead(row: Array<FclSimDriver.LogRow?>, d: DoubleArray, dose: DoubleArray): List<Double> {
        val n = d.size
        return episodeStarts(d).map { st ->
            var sum = 0.0
            var minutes = 120.0
            for (j in st until min(n, st + 24)) {
                sum += dose[j]
                if (sum >= 1.0) { minutes = (j - st) * 5.0; break }
            }
            minutes
        }
    }

    /**
     * Timing of the insulin in every rise (first 120 minutes): share given in the first 30 minutes, share given in the
     * first 60 minutes, and the minute of the largest single dose. Rises with less than 0.5 U in total are skipped.
     * Result: mean share30, mean share60, mean minute of the largest dose, percent of rises where the largest dose is
     * given after minute 60, number of rises used.
     */
    private fun timingStats(d: DoubleArray, dose: DoubleArray): List<Double> {
        val n = d.size
        val shares30 = ArrayList<Double>()
        val shares60 = ArrayList<Double>()
        val maxMinutes = ArrayList<Double>()
        for (st in episodeStarts(d)) {
            val end = min(n, st + 24)
            val total = (st until end).sumOf { dose[it] }
            if (total < 0.5) continue
            shares30.add((st until min(end, st + 6)).sumOf { dose[it] } / total)
            shares60.add((st until min(end, st + 12)).sumOf { dose[it] } / total)
            val maxIdx = (st until end).maxByOrNull { dose[it] } ?: st
            maxMinutes.add((maxIdx - st) * 5.0)
        }
        if (shares30.isEmpty()) return listOf(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0.0)
        return listOf(
            100.0 * shares30.average(), 100.0 * shares60.average(), maxMinutes.average(),
            100.0 * maxMinutes.count { it > 60.0 } / maxMinutes.size, shares30.size.toDouble()
        )
    }

    /**
     * The night in the simulated BG: percent of night cycles inside target +-1 mmol/L, percent above target +1,
     * percent below target -1, mean BG minus target, and the longest run above target +1 in minutes.
     */
    private fun nightStats(row: Array<FclSimDriver.LogRow?>, simBg: DoubleArray): List<Double> {
        var n = 0
        var inBand = 0
        var above = 0
        var below = 0
        var sumDev = 0.0
        var run = 0
        var longest = 0
        for (i in row.indices) {
            val r = row[i] ?: continue
            if (!r.isNight || simBg[i].isNaN()) { run = 0; continue }
            val dev = simBg[i] - r.target
            n++
            sumDev += dev
            if (dev > 1.0) { above++; run++; if (run > longest) longest = run } else run = 0
            if (dev < -1.0) below++ else if (dev <= 1.0) inBand++
        }
        if (n == 0) return listOf(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0.0)
        return listOf(100.0 * inBand / n, 100.0 * above / n, 100.0 * below / n, sumDev / n, longest * 5.0)
    }

    /** Index of the start of every rise. See [episodeLead]. */
    private fun episodeStarts(d: DoubleArray): List<Int> {
        val n = d.size
        val sum30 = DoubleArray(n) { i ->
            if (i < 5) Double.NaN else {
                var s = 0.0
                var ok = true
                for (j in i - 5..i) { if (d[j].isNaN()) { ok = false; break }; s += d[j] }
                if (ok) s else Double.NaN
            }
        }
        val starts = ArrayList<Int>()
        var last = -100
        for (i in 0 until n) {
            if (sum30[i].isNaN()) continue
            val before = (max(0, i - 54)..(i - 6)).map { sum30.getOrElse(it) { Double.NaN } }.filter { !it.isNaN() }
            if (before.size < 24) continue
            val base = median(before)
            if (sum30[i] - base > 2.0) {
                if (i - last > 18) starts.add(i)
                last = i
            }
        }
        return starts
    }

    /**
     * The low side as two continuous numbers instead of a count of events (22/12/2026).
     *
     * WHY: the rescue count above is one number built from a threshold, so a run that spends hours
     * just over the line scores the same as one that never comes near it. Over the four runs of
     * 22/12 the count gave a different order in each of the three insulin worlds, while the two
     * numbers below gave the same order in all three. The user also eats fast carbs long before the
     * simulated body does: of his eighteen real carb moments in 42 days, three were below 3.9 and
     * the median BG at the moment he decided was 5.8 with 2.2 U still active. The threshold of the
     * count can not be moved to match that, because the simulated BG runs lower than the real one
     * exactly because the early eating is not modelled: moving it to 3.9 + 0.30 x IOB made the body
     * eat 23 times a week against his real 6.5. So the threshold stays and the judgement moves to
     * these two, which need no threshold.
     *
     * WHAT:
     *  - minutes below 4.5 as a share of the run, the level where he starts to watch
     *  - the pressure below 5.0: the mean distance under 5.0 over the whole run, x100. Twice as far
     *    under counts twice as heavy, so a deep dip and a long shallow one are told apart.
     *  - time in tight range 4.0 to 8.0 (23/12/2026, the user). Over the 25 paired week runs of card 11
     *    at 25 against 100 this separated more than twice as sharply as the normal range: +3.56 against
     *    +1.65 points, 22-3 against 20-5, at the same spread. Useful exactly when TIR and TAR hardly
     *    differ. His own 4.0-8.0 scored the same as the field standard 3.9-7.8, so his bounds are used.
     */
    private fun lowSideLine(simBg: DoubleArray): String {
        val bg = simBg.filter { !it.isNaN() }
        if (bg.isEmpty()) return ""
        val below45 = 100.0 * bg.count { it < 4.5 } / bg.size
        val pressure50 = 100.0 * bg.sumOf { maxOf(0.0, 5.0 - it) } / bg.size
        val tight = 100.0 * bg.count { it in 4.0..8.0 } / bg.size
        return "low side: time below 4.5 = ${"%.2f".format(below45).replace(',', '.')} %" +
            ", pressure below 5.0 = ${"%.2f".format(pressure50).replace(',', '.')}" +
            ", tight range 4-8 = ${"%.2f".format(tight).replace(',', '.')} %\n"
    }

    private fun idxCount(simBg: DoubleArray): Int = simBg.count { !it.isNaN() }

    /**
     * One line with the numbers that matter, for a table over many runs:
     * KPI;totalU;meanBg;pctBelow3.9;pctInRange;pctAbove10;rescues;leadMean;leadMedian;pctBelow4.5;pressureBelow5;pctTight4to8
     * (lead = minutes from the start of a rise to 1.0 U given)
     */
    private fun kpiLine(
        row: Array<FclSimDriver.LogRow?>,
        riseBasis: DoubleArray,
        loggedDose: DoubleArray,
        simDose: DoubleArray,
        simBg: DoubleArray,
        rescues: Int
    ): String {
        val idx = row.indices.filter { row[it] != null && !simBg[it].isNaN() }
        val bg = idx.map { simBg[it] }
        fun pct(f: (Double) -> Boolean) = 100.0 * bg.count(f) / bg.size
        val lead = episodeLead(row, riseBasis, simDose)
        val values = listOf(
            idx.sumOf { simDose[it] }, bg.average(), pct { it < 3.9 }, pct { it in 3.9..10.0 }, pct { it > 10.0 },
            rescues.toDouble(), lead.average(), median(lead),
            pct { it < 4.5 }, 100.0 * bg.sumOf { maxOf(0.0, 5.0 - it) } / bg.size,
            pct { it in 4.0..8.0 }
        )
        // The lead of every rise, in the order of the rises, so runs can be compared rise by rise
        val realLead = episodeLead(row, riseBasis, loggedDose)
        fun list(v: List<Double>) = v.joinToString(";") { "%.0f".format(it) }
        return "KPI;" + values.joinToString(";") { "%.2f".format(it).replace(',', '.') } + "\n" +
            "LEADS;" + list(lead) + "\n" + "REALLEADS;" + list(realLead) + "\n" +
            "TIMING;" + timingStats(riseBasis, simDose).joinToString(";") { "%.1f".format(it).replace(',', '.') } + "\n" +
            "NIGHT;" + nightStats(row, simBg).joinToString(";") { "%.1f".format(it).replace(',', '.') } + "\n"
    }

    private fun median(v: List<Double>): Double {
        if (v.isEmpty()) return Double.NaN
        val s = v.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** Sum of past doses times the curve, the dose of slot [i] itself not included. */
    private fun pastEffect(net: DoubleArray, w: DoubleArray, i: Int): Double {
        var s = 0.0
        for (lag in 1 until w.size) { val j = i - lag; if (j < 0) break; s += net[j] * w[lag] }
        return s
    }

    /** Same, with the dose of slot [i] included (lag 0). */
    private fun pastEffectIncluding(net: DoubleArray, w: DoubleArray, i: Int): Double =
        pastEffect(net, w, i) + net[i] * w[0]

    private fun convolve(x: DoubleArray, w: DoubleArray): DoubleArray {
        val out = DoubleArray(x.size)
        for (i in x.indices) out[i] = pastEffectIncluding(x, w, i)
        return out
    }

    private fun slotOf(tsMs: Long): Long = (tsMs.toDouble() / SLOT_MS).roundToLong()

    // Insulin curve of oref (the exponential one): fraction of a dose still active (IOB) and its activity per minute.
    private val tauMin: Double = PEAK_MIN * (1 - PEAK_MIN / DIA_MIN) / (1 - 2 * PEAK_MIN / DIA_MIN)
    private val aCoef: Double = 2 * tauMin / DIA_MIN
    private val sCoef: Double = 1 / (1 - aCoef + (1 + aCoef) * exp(-DIA_MIN / tauMin))

    private fun iobCurve(t: Double): Double {
        if (t >= DIA_MIN) return 0.0
        val tt = max(t, 0.0)
        return 1 - sCoef * (1 - aCoef) * ((tt * tt / (tauMin * DIA_MIN * (1 - aCoef)) - tt / tauMin - 1) * exp(-tt / tauMin) + 1)
    }

    /** Fraction of a dose that acts in one 5 minute slot, at [t] minutes after the dose. */
    private fun actCurve(t: Double): Double {
        if (t < 0 || t >= DIA_MIN) return 0.0
        return sCoef / (tauMin * tauMin) * t * (1 - t / DIA_MIN) * exp(-t / tauMin) * 5.0
    }
}
