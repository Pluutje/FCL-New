package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import app.aaps.plugins.aps.openAPSFCL.vnext.CommitGate
import app.aaps.plugins.aps.openAPSFCL.vnext.database.CycleTimingRow
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Timing of the insulin against the BG peak. It only measures and shows. It does not change any dose.
 *
 * Two things are measured per meal:
 *  1. The lag: minutes between the BG peak and the peak of the insulin activity. The activity is
 *     calculated from the insulin that was really given (above the profile basal), with an
 *     assumed insulin model ([ASSUMED_PEAK_MIN] minutes to the peak, [ASSUMED_DIA_MIN] minutes in total).
 *     A positive lag means the insulin peak comes after the BG peak (the insulin is late).
 *  2. The wait before the first commit: the cycles where the BG was already rising but the commit was
 *     not there yet, and which limits ([Gate]) were closed in each of these cycles. All closed limits are
 *     listed, not only the first one. The useful number is how often ONE limit was the only one closed:
 *     opening that limit alone would have given the commit. When several limits are closed together,
 *     the BG simply was not rising enough yet.
 *
 * Pure calculation on rows of the cycle log, so it can be tested without Android.
 */
object InsulinTimingHistory {

    /** Assumed minutes from the dose to the peak of the insulin activity. */
    const val ASSUMED_PEAK_MIN = 45.0

    /** Assumed total action time of the insulin in minutes. */
    const val ASSUMED_DIA_MIN = 300.0

    /** Length of one step of the time grid in minutes. */
    const val STEP_MIN = 5

    /** A meal needs at least this rise (mmol/L) from the lowest point to the peak. */
    private const val MIN_RISE_MMOL = 2.0

    /** Meals that need more minutes than this to rise are slow rises and are skipped. */
    private const val MAX_RISE_MIN = 110

    /** The BG must fall at least this much (mmol/L) after the peak, so that it is a real peak. */
    private const val MIN_DROP_MMOL = 1.0

    /** Steps (5 min) to look back for the lowest point before a peak. */
    private const val LOOK_BACK_STEPS = 24

    /** Steps on each side in which the peak must be the highest point. */
    private const val PEAK_HALF_WINDOW = 12

    /** Steps after the peak in which the fall is measured. */
    private const val DROP_STEPS = 36

    /** Longest gap in steps that is filled by a straight line between two BG values. */
    private const val MAX_GAP_STEPS = 6

    /** The first steps of the data are skipped: the insulin before them is not known. */
    private const val WARMUP_STEPS = 36

    /** The BG "hangs" when it is more than this far above the target (mmol/L) after the peak. */
    const val HANG_ABOVE_TARGET = 1.5

    /** Steps (5 min) after the peak in which the hang is counted (3 hours) and the lowest BG is searched (4 hours). */
    private const val HANG_STEPS = 36
    private const val LOW_STEPS = 48

    /** Lag in minutes from which the insulin counts as late. */
    const val LATE_LAG_MIN = 20.0

    /** Lag in minutes (plus or minus) that counts as "in step". */
    const val IN_STEP_LAG_MIN = 10.0

    /** A first commit is a commit of at least this size, with no such commit in the 90 minutes before it. */
    private const val FIRST_COMMIT_MIN_U = 0.5
    private const val FIRST_COMMIT_QUIET_MIN = 90L

    /** The BG counts as rising when the 5 minute rise is above this (mmol/L). */
    private const val RISING_DELTA_5M = 0.04

    /** Most cycles and minutes that are looked back from a first commit. */
    private const val MAX_WAIT_CYCLES = 8
    private const val MAX_WAIT_MIN = 40L

    /** A limit of the commit that can be closed in a cycle. */
    enum class Gate { MEAL_NOT_RECOGNIZED, ACCESS_LEVEL, COMMIT_PAUSE, DELTA_TO_TARGET, SLOW_RISE, ACCELERATION }

    /**
     * One waiting cycle: the limits that were closed, and if the BG was in the smooth start of the
     * commit (between [CommitGate.DELTA_RAMP_START] and [CommitGate.DELTA_RAMP_END] mmol/L above target).
     */
    data class WaitCycle(val closed: Set<Gate>, val inRamp: Boolean)

    data class Episode(
        val peakMs: Long,
        val bgPeak: Double,
        val rise: Double,
        val riseMin: Int,
        /** Insulin above the basal, from just before the rise to a bit after the peak (U). */
        val insulinU: Double,
        /** Minutes from the BG peak to the insulin peak. Positive = the insulin peak is later. */
        val lagMin: Int,
        /** Start of the rise (the lowest point before the peak). 0 when not known. */
        val startMs: Long = 0L,
        /** BG at the start of the rise (mmol/L). */
        val bgStart: Double = Double.NaN,
        /** Insulin above the basal in the first 30, 60, 120 and 240 minutes from the start of the rise (U). */
        val u30: Double = 0.0,
        val u60: Double = 0.0,
        val u120: Double = 0.0,
        val u240: Double = 0.0,
        /** Minutes in the 3 hours after the peak with the BG above target + [HANG_ABOVE_TARGET]. -1 = not complete yet. */
        val hangMin: Int = -1,
        /** Lowest BG in the 4 hours after the peak (mmol/L). NaN = not complete yet. */
        val lowAfter: Double = Double.NaN
    )

    data class FirstCommitWait(
        val timeMs: Long,
        val waitCycles: Int,
        val waitMin: Int,
        val cycles: List<WaitCycle>
    )

    data class Result(val episodes: List<Episode>, val waits: List<FirstCommitWait>)

    data class Summary(
        val episodes: Int,
        val medianLagMin: Double,
        val p25LagMin: Double,
        val p75LagMin: Double,
        /** Share (0..1) of the meals with a lag above [LATE_LAG_MIN]. NaN without meals. */
        val lateShare: Double,
        val firstCommits: Int,
        val medianWaitMin: Double,
        val waitCycles: Int,
        /** Per limit: waiting cycles in which this was the ONLY closed limit. */
        val soleGateCounts: Map<Gate, Int>,
        /** Waiting cycles with two or more closed limits (the BG was not rising enough yet). */
        val severalGatesCycles: Int,
        /** Waiting cycles with no closed limit (the commit was open but small or held back by a brake). */
        val openCycles: Int,
        /** Waiting cycles in the smooth start of the commit (0.5 to 0.8 mmol/L above target). */
        val rampCycles: Int
    )

    data class WeekPoint(val lastDay: LocalDate, val episodes: Int, val medianLagMin: Double)

    // ── Calculation ──────────────────────────────────────────────────────────────

    /** Insulin activity per step (fraction of one unit) for the assumed insulin model. */
    internal fun activityKernel(peakMin: Double = ASSUMED_PEAK_MIN, diaMin: Double = ASSUMED_DIA_MIN): DoubleArray {
        val tau = peakMin * (1.0 - peakMin / diaMin) / (1.0 - 2.0 * peakMin / diaMin)
        val a = 2.0 * tau / diaMin
        val s = 1.0 / (1.0 - a + (1.0 + a) * exp(-diaMin / tau))
        val steps = (diaMin / STEP_MIN).toInt()
        return DoubleArray(steps + 1) { k ->
            val t = k.toDouble() * STEP_MIN
            s / (tau * tau) * t * (1.0 - t / diaMin) * exp(-t / tau) * STEP_MIN
        }
    }

    /** Median of the values, NaN when there are none. */
    internal fun median(values: List<Double>): Double {
        if (values.isEmpty()) return Double.NaN
        val v = values.sorted()
        val mid = v.size / 2
        return if (v.size % 2 == 1) v[mid] else (v[mid - 1] + v[mid]) / 2.0
    }

    /** Value at fraction [p] (0..1) of the sorted values, NaN when there are none. */
    internal fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return Double.NaN
        val v = values.sorted()
        val pos = p * (v.size - 1)
        val lo = pos.toInt()
        val hi = minOf(lo + 1, v.size - 1)
        return v[lo] + (v[hi] - v[lo]) * (pos - lo)
    }

    /** Finds the meals and the waits before the first commits in the rows (sorted on time). */
    fun analyze(rows: List<CycleTimingRow>): Result {
        if (rows.size < 2) return Result(emptyList(), emptyList())
        return Result(findEpisodes(rows), findWaits(rows))
    }

    private fun findEpisodes(rows: List<CycleTimingRow>): List<Episode> {
        val stepMs = STEP_MIN * 60_000L
        val t0 = rows.first().timestampMs / stepMs
        val n = ((rows.last().timestampMs / stepMs) - t0).toInt() + 1
        if (n < WARMUP_STEPS + DROP_STEPS) return emptyList()

        val bgSum = DoubleArray(n)
        val bgCount = IntArray(n)
        val extra = DoubleArray(n)
        val targetAt = DoubleArray(n) { Double.NaN }
        for (r in rows) {
            val i = ((r.timestampMs / stepMs) - t0).toInt()
            if (i < 0 || i >= n) continue
            bgSum[i] += r.bg
            bgCount[i]++
            targetAt[i] = r.target
            val given = r.realDeliveredBolusU + r.realDeliveredBasalU
            val basal = r.profileBasalUH * STEP_MIN / 60.0
            extra[i] += (given - basal).coerceAtLeast(0.0)
        }
        val bg = DoubleArray(n) { if (bgCount[it] > 0) bgSum[it] / bgCount[it] else Double.NaN }
        // A step without a cycle keeps the target of the step before it.
        for (i in 1 until n) if (targetAt[i].isNaN()) targetAt[i] = targetAt[i - 1]
        fillGaps(bg)
        val sm = smooth(bg)

        val kernel = activityKernel()
        val activity = DoubleArray(n)
        for (i in 0 until n) {
            if (extra[i] <= 0.0) continue
            for (k in kernel.indices) {
                if (i + k >= n) break
                activity[i + k] += extra[i] * kernel[k]
            }
        }

        val episodes = ArrayList<Episode>()
        for (i in WARMUP_STEPS until n - PEAK_HALF_WINDOW) {
            val peak = sm[i]
            if (peak.isNaN() || !isLocalMax(sm, i)) continue
            val lo = maxOf(0, i - LOOK_BACK_STEPS)
            var j0 = -1
            // The last lowest point, so a flat start does not make the rise look longer.
            for (k in lo..i) {
                if (!sm[k].isNaN() && (j0 < 0 || sm[k] <= sm[j0])) j0 = k
            }
            if (j0 < 0) continue
            val rise = peak - sm[j0]
            val riseMin = (i - j0) * STEP_MIN
            if (rise < MIN_RISE_MMOL || riseMin >= MAX_RISE_MIN) continue
            if (j0 < WARMUP_STEPS) continue

            var lowest = peak
            var seen = 0
            for (k in i..minOf(n - 1, i + DROP_STEPS)) {
                if (!sm[k].isNaN()) { lowest = minOf(lowest, sm[k]); seen++ }
            }
            if (seen < PEAK_HALF_WINDOW || peak - lowest < MIN_DROP_MMOL) continue

            // The insulin peak is searched up to 1 hour after the BG peak. Later insulin belongs to the next meal.
            val from = maxOf(0, j0 - 6)
            val to = minOf(n - 1, i + PEAK_HALF_WINDOW)
            var best = from
            for (k in from..to) if (activity[k] > activity[best]) best = k
            var insulin = 0.0
            for (k in from..minOf(n - 1, i + PEAK_HALF_WINDOW)) insulin += extra[k]

            // The outcome after the peak is only known when the data is there for 3 hours (hang) and 4 hours (lowest BG).
            var hangMin = -1
            if (i + HANG_STEPS < n) {
                var hang = 0
                var seenHang = 0
                for (k in i..i + HANG_STEPS) {
                    if (sm[k].isNaN() || targetAt[k].isNaN()) continue
                    seenHang++
                    if (sm[k] > targetAt[k] + HANG_ABOVE_TARGET) hang++
                }
                if (seenHang >= HANG_STEPS * 8 / 10) hangMin = hang * STEP_MIN
            }
            var lowAfter = Double.NaN
            if (i + LOW_STEPS < n) {
                var low = Double.MAX_VALUE
                var seenLow = 0
                for (k in i..i + LOW_STEPS) if (!sm[k].isNaN()) { low = minOf(low, sm[k]); seenLow++ }
                if (seenLow >= LOW_STEPS * 8 / 10) lowAfter = low
            }
            fun insulinFrom(startStep: Int, minutes: Int): Double {
                var sum = 0.0
                for (k in startStep until minOf(n, startStep + minutes / STEP_MIN)) sum += extra[k]
                return sum
            }

            episodes.add(
                Episode(
                    peakMs = (t0 + i) * stepMs,
                    bgPeak = peak,
                    rise = rise,
                    riseMin = riseMin,
                    insulinU = insulin,
                    lagMin = (best - i) * STEP_MIN,
                    startMs = (t0 + j0) * stepMs,
                    bgStart = sm[j0],
                    u30 = insulinFrom(j0, 30),
                    u60 = insulinFrom(j0, 60),
                    u120 = insulinFrom(j0, 120),
                    u240 = insulinFrom(j0, 240),
                    hangMin = hangMin,
                    lowAfter = lowAfter
                )
            )
        }
        return episodes
    }

    /** True when the point is the highest of the window around it (the first one when equal). */
    private fun isLocalMax(sm: DoubleArray, i: Int): Boolean {
        val lo = maxOf(0, i - PEAK_HALF_WINDOW)
        val hi = minOf(sm.size - 1, i + PEAK_HALF_WINDOW)
        for (k in lo until i) if (!sm[k].isNaN() && sm[k] >= sm[i]) return false
        for (k in i + 1..hi) if (!sm[k].isNaN() && sm[k] > sm[i]) return false
        return true
    }

    /** Fills short gaps with a straight line. Longer gaps stay NaN. */
    private fun fillGaps(bg: DoubleArray) {
        var i = 0
        while (i < bg.size) {
            if (!bg[i].isNaN()) { i++; continue }
            var j = i
            while (j < bg.size && bg[j].isNaN()) j++
            val gap = j - i
            if (i > 0 && j < bg.size && gap <= MAX_GAP_STEPS) {
                val a = bg[i - 1]
                val b = bg[j]
                for (k in i until j) bg[k] = a + (b - a) * (k - i + 1) / (gap + 1).toDouble()
            }
            i = j
        }
    }

    /** Mean of the point and its two neighbours, without the missing ones. */
    private fun smooth(bg: DoubleArray): DoubleArray = DoubleArray(bg.size) { i ->
        var sum = 0.0
        var cnt = 0
        for (k in maxOf(0, i - 1)..minOf(bg.size - 1, i + 1)) {
            if (!bg[k].isNaN()) { sum += bg[k]; cnt++ }
        }
        if (cnt == 0 || bg[i].isNaN()) Double.NaN else sum / cnt
    }

    private fun findWaits(rows: List<CycleTimingRow>): List<FirstCommitWait> {
        val result = ArrayList<FirstCommitWait>()
        var lastBigCommitMs = Long.MIN_VALUE
        for (i in rows.indices) {
            val r = rows[i]
            if (r.commitDoseRaw <= FIRST_COMMIT_MIN_U) continue
            val quiet = lastBigCommitMs == Long.MIN_VALUE ||
                r.timestampMs - lastBigCommitMs > FIRST_COMMIT_QUIET_MIN * 60_000L
            lastBigCommitMs = r.timestampMs
            if (!quiet) continue

            // Walk back over the cycles in which the BG was already rising.
            var j = i
            while (j > 0 &&
                i - j < MAX_WAIT_CYCLES &&
                rows[j - 1].recentDelta5m > RISING_DELTA_5M &&
                r.timestampMs - rows[j - 1].timestampMs <= MAX_WAIT_MIN * 60_000L
            ) j--
            val waiting = rows.subList(j, i)
            val waitMin = if (waiting.isEmpty()) 0 else ((r.timestampMs - waiting.first().timestampMs) / 60_000L).toInt()
            result.add(FirstCommitWait(r.timestampMs, waiting.size, waitMin, waiting.map { waitCycleOf(it) }))
        }
        return result
    }

    /**
     * All limits that are closed in this cycle. Every limit is checked on its own.
     *
     * The commit pause is only known when the meal was recognized: the algorithm writes it to the log only
     * when it runs the commit path, which needs a recognized meal.
     *
     * The delta limit counts as closed only below [CommitGate.DELTA_RAMP_START]. Between the start and the
     * end of the smooth start the commit is open, with a smaller size. The limits are those of the
     * current algorithm, also for cycles from before they were changed.
     */
    internal fun closedGates(r: CycleTimingRow): Set<Gate> {
        val closed = LinkedHashSet<Gate>()
        val recognized = r.mealState != "NONE"
        if (!recognized)                                                    closed.add(Gate.MEAL_NOT_RECOGNIZED)
        if (r.doseAccess != "NORMAL")                                       closed.add(Gate.ACCESS_LEVEL)
        if (recognized && !r.effectiveCommitAllowed)                        closed.add(Gate.COMMIT_PAUSE)
        if (CommitGate.deltaWeight(r.bg - r.target) <= 0.0)                 closed.add(Gate.DELTA_TO_TARGET)
        if (!CommitGate.fastLane(r.recentDelta5m, r.recentSlope))           closed.add(Gate.SLOW_RISE)
        if (!CommitGate.accelOk(r.accel, r.recentDelta5m))                  closed.add(Gate.ACCELERATION)
        return closed
    }

    /** The waiting cycle for a row: the closed limits and if the BG is in the smooth start of the commit. */
    internal fun waitCycleOf(r: CycleTimingRow): WaitCycle {
        val weight = CommitGate.deltaWeight(r.bg - r.target)
        return WaitCycle(closedGates(r), inRamp = weight > 0.0 && weight < 1.0)
    }

    // ── Summary ──────────────────────────────────────────────────────────────────

    /** Summary of the meals and waits in the last [days] days before [today]. */
    fun summary(result: Result, today: LocalDate, days: Int, zone: ZoneId): Summary {
        val from = today.minusDays((days - 1).toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
        val episodes = result.episodes.filter { it.peakMs >= from }
        val waits = result.waits.filter { it.timeMs >= from }
        val lags = episodes.map { it.lagMin.toDouble() }
        val counts = HashMap<Gate, Int>()
        var several = 0
        var open = 0
        var ramp = 0
        waits.forEach { w ->
            w.cycles.forEach { c ->
                when (c.closed.size) {
                    0    -> open++
                    1    -> c.closed.first().let { g -> counts[g] = (counts[g] ?: 0) + 1 }
                    else -> several++
                }
                if (c.inRamp) ramp++
            }
        }
        return Summary(
            episodes = episodes.size,
            medianLagMin = median(lags),
            p25LagMin = percentile(lags, 0.25),
            p75LagMin = percentile(lags, 0.75),
            lateShare = if (lags.isEmpty()) Double.NaN else lags.count { it > LATE_LAG_MIN }.toDouble() / lags.size,
            firstCommits = waits.size,
            medianWaitMin = median(waits.map { it.waitMin.toDouble() }),
            waitCycles = waits.sumOf { it.waitCycles },
            soleGateCounts = counts,
            severalGatesCycles = several,
            openCycles = open,
            rampCycles = ramp
        )
    }

    /** Median lag per week over the last [weeks] weeks, oldest week first. */
    fun weeklyLag(result: Result, today: LocalDate, weeks: Int, zone: ZoneId): List<WeekPoint> =
        (weeks - 1 downTo 0).map { w ->
            val last = today.minusDays(w * 7L)
            val first = last.minusDays(6)
            val fromMs = first.atStartOfDay(zone).toInstant().toEpochMilli()
            val toMs = last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val lags = result.episodes.filter { it.peakMs in fromMs until toMs }.map { it.lagMin.toDouble() }
            WeekPoint(last, lags.size, median(lags))
        }

    /** The limit that was most often the only closed one, and its share (percent) of all waiting cycles. */
    fun topGate(s: Summary): Pair<Gate, Int>? {
        if (s.waitCycles <= 0) return null
        val top = s.soleGateCounts.maxByOrNull { it.value } ?: return null
        return top.key to (100.0 * top.value / s.waitCycles).roundToInt()
    }
}
