package app.aaps.plugins.aps.openAPSFCL.sim

import app.aaps.plugins.aps.openAPSFCL.vnext.FCLvNextInput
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
        freezeLearners: Boolean = false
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
                        dose = if (advice.shouldDeliver) advice.bolusAmount + advice.basalRate / 12.0 else 0.0
                        prevBolusU = if (advice.shouldDeliver) advice.bolusAmount else 0.0
                        prevBasalU = if (advice.shouldDeliver) advice.basalRate / 12.0 else 0.0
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
                    if (bg < RESCUE_BELOW && !rescueActive && i - lastRescueSlot > RESCUE_MIN_GAP_SLOTS) {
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
        // The rises are always found with the ISF of the log, so every world is judged on the same rises.
        val riseBasis = DoubleArray(n) { i ->
            val a = row[i]; val b = row.getOrNull(i + 1)
            if (a == null || b == null) Double.NaN else (b.bg - a.bg) + a.isf * loggedAct[i]
        }
        val summary = summarize(row, riseBasis, loggedDose, simDose, simBg, failures, firstFailure, isfScale, mealScale, useAlgorithm) +
            "rescues (BG below $RESCUE_BELOW, fast carbs eaten): $rescues in ${"%.1f".format(idxCount(simBg) / 288.0).replace(',', '.')} days\n" +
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

    private fun idxCount(simBg: DoubleArray): Int = simBg.count { !it.isNaN() }

    /**
     * One line with the numbers that matter, for a table over many runs:
     * KPI;totalU;meanBg;pctBelow3.9;pctInRange;pctAbove10;rescues;leadMean;leadMedian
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
            rescues.toDouble(), lead.average(), median(lead)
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
