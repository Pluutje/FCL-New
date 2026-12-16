package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs
import kotlin.math.min

/**
 * Experiment "extra first commit" (13/12/2026).
 *
 * WHY: a bigger first commit at the start of a meal gives a lower peak and less time above 10 mmol/L. The simulation
 * of 164 meals (Ecko and Rick, see `FclSimMealSafetyTest`) showed that the price is a lower lowest BG afterwards, in
 * about one meal of twelve a real low. The size of the extra dose is therefore a slider, and half of it is paid back.
 *
 * HOW: the first commit of a meal episode (a dose of [COMMIT_MIN_U] or more) gets a fixed extra dose. The extra dose is
 * the slider share of the max SMB (slider 0 to 50 percent). The total dose never gets above the max SMB, and the IOB
 * limit still holds. The extra dose is smaller when the BG has hardly risen since the start of the meal and when much insulin is
 * already on board (14/12/2026). Then [PAYBACK_SHARE] of the extra dose is taken off the doses of [PARTS] cycles in a row, in equal
 * parts, big dose or small dose. The first [SKIP_CYCLES] cycles after the commit pay nothing. A part that is larger than
 * the dose of that cycle is cut to that dose. What is left is not paid.
 *
 * LIMITS: strength 0 is off (the default). The extra dose is added late (after the IOB hard cap and the sustained rise
 * top-up), before the down-trend gate, the absolute safety cap and the restart block. They can still cut it. Payback only
 * makes a dose smaller. The slider is the main safety: a lower slider means a smaller extra dose.
 */
object FirstCommitExtra {

    /** A dose of this size or more (U) counts as a commit. */
    const val COMMIT_MIN_U = 0.9

    /** Default share of the extra dose that is taken off the next doses. The user can set 25 to 75 percent (a second slider). */
    const val PAYBACK_SHARE = 0.5

    /** The payback is split in this number of equal parts, on cycles in a row. */
    const val PARTS = 3

    /** Cycles after the commit with no payback (1 = the next cycle pays nothing, the cycle after it pays). */
    const val SKIP_CYCLES = 1

    /** An extra dose smaller than this (U) is not given. */
    const val MIN_EXTRA_U = 0.02

    /** A payback that is still open this long (minutes) after the commit is dropped. */
    const val PENDING_MAX_MIN = 30L

    /** What is remembered between cycles. [episodeId] is the meal episode that got its extra dose. */
    data class State(
        val episodeId: Long,
        val partU: Double,
        val partsLeft: Int,
        val skipLeft: Int,
        val grantedAtMs: Long
    )

    /** The result of one cycle: the new dose, the extra dose given, the payback taken, and the new state. */
    data class StepResult(
        val doseU: Double,
        val extraU: Double,
        val paybackU: Double,
        val state: State?
    )

    /** The BG rise since the start of the meal (mmol/L) where the extra dose starts to fade in. */
    const val RISE_FROM_MMOL = 0.1

    /** From this rise since the start of the meal (mmol/L) the extra dose has its full size. */
    const val RISE_FULL_MMOL = 0.5

    /** The BG height above target (mmol/L) where the needed rise starts to get smaller, and where it is smallest. */
    const val HEIGHT_START_MMOL = 1.0
    const val HEIGHT_FULL_MMOL = 4.0

    /** At [HEIGHT_FULL_MMOL] above target or higher the needed rise is this share of the normal rise. */
    const val RISE_SHARE_AT_HEIGHT = 0.5

    /**
     * 0 to 1: how much of the extra dose is given for this rise since the start of the meal. Smooth, no step. The higher the
     * BG is above target ([deltaTargetMmol]), the smaller the rise that is needed (down to [RISE_SHARE_AT_HEIGHT] of it). A
     * BG that does not rise at all stays at 0, also high above target.
     */
    fun riseWeight(riseMmol: Double, deltaTargetMmol: Double = 0.0): Double {
        val height = smooth01((deltaTargetMmol - HEIGHT_START_MMOL) / (HEIGHT_FULL_MMOL - HEIGHT_START_MMOL))
        val share = 1.0 - (1.0 - RISE_SHARE_AT_HEIGHT) * height
        return smooth01((riseMmol - RISE_FROM_MMOL * share) / ((RISE_FULL_MMOL - RISE_FROM_MMOL) * share))
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /**
     * Extra dose (U) for a commit of [doseU]. The share [strength] (0 to 0.5) of [maxSmbU], made smaller when the BG has hardly
     * risen since the start of the meal ([riseMmol] and [deltaTargetMmol], see [riseWeight]). The total stays at or below [maxSmbU] and the IOB room
     * [iobRoomU] is not passed. The insulin that is already on board ([iobU]) counts too: IOB + dose + extra stays at or below
     * [maxSmbU] (14/12/2026: a third dose in 10 minutes got an extra dose on top of 1.5 U that was already on board).
     * 0 when the result is below [MIN_EXTRA_U].
     */
    fun extraU(
        strength: Double,
        maxSmbU: Double,
        doseU: Double,
        iobRoomU: Double,
        iobU: Double = 0.0,
        riseMmol: Double = RISE_FULL_MMOL,
        deltaTargetMmol: Double = 0.0
    ): Double {
        if (strength <= 0.0 || maxSmbU <= 0.0) return 0.0
        val wanted = strength.coerceAtMost(0.5) * maxSmbU * riseWeight(riseMmol, deltaTargetMmol)
        val room = min(min(maxSmbU - doseU, maxSmbU - iobU.coerceAtLeast(0.0) - doseU), iobRoomU)
        val extra = min(wanted, room)
        return if (extra >= MIN_EXTRA_U) extra else 0.0
    }

    /**
     * One cycle. [episodeId] is -1 when there is no meal episode (then nothing is given). The order is the same as in the
     * simulation: a cycle with a payback open never gives a new extra dose.
     */
    fun step(
        state: State?,
        episodeId: Long,
        nowMs: Long,
        strength: Double,
        maxSmbU: () -> Double,
        iobRoomU: (doseU: Double) -> Double,
        doseU: Double,
        iobU: Double = 0.0,
        riseMmol: Double = RISE_FULL_MMOL,
        deltaTargetMmol: Double = 0.0,
        paybackShare: Double = PAYBACK_SHARE
    ): StepResult {
        var st = state
        if (st != null && st.partsLeft > 0 && nowMs - st.grantedAtMs > PENDING_MAX_MIN * 60_000L) {
            st = st.copy(partsLeft = 0)
        }
        if (st != null && st.partsLeft > 0) {
            if (st.skipLeft > 0) {
                return StepResult(doseU, 0.0, 0.0, st.copy(skipLeft = st.skipLeft - 1))
            }
            val cut = min(st.partU, doseU).coerceAtLeast(0.0)
            return StepResult(doseU - cut, 0.0, cut, st.copy(partsLeft = st.partsLeft - 1))
        }
        val sameEpisode = st != null && st.episodeId == episodeId
        if (strength > 0.0 && episodeId != -1L && !sameEpisode && doseU >= COMMIT_MIN_U) {
            val extra = extraU(strength, maxSmbU(), doseU, iobRoomU(doseU), iobU, riseMmol, deltaTargetMmol)
            if (extra > 0.0) {
                val granted = State(episodeId, extra * paybackShare.coerceIn(0.0, 1.0) / PARTS, PARTS, SKIP_CYCLES, nowMs)
                return StepResult(doseU + extra, extra, 0.0, granted)
            }
        }
        return StepResult(doseU, 0.0, 0.0, st)
    }

    // ── State and events (for the CSV log) ────────────────────────────────

    /** One cycle in which the card gave an extra dose or took a part back. */
    data class Event(
        val timestampMs: Long,
        /** Extra dose given in this cycle (U). */
        val extraU: Double,
        /** Part taken back in this cycle (U). */
        val paybackU: Double
    )

    /** An event with less than this (U) is not stored. */
    const val MIN_STORE_U = 0.005

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val PREFS = "fcl_first_commit_extra"
    private const val KEY_EVENTS = "events_v1"
    private const val KEY_STATE = "state_v1"
    private const val SEP = "|"

    fun loadState(context: Context): State? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATE, "") ?: ""
        val p = raw.split(SEP)
        if (p.size != 5) return null
        return try {
            State(p[0].toLong(), p[1].toDouble(), p[2].toInt(), p[3].toInt(), p[4].toLong())
        } catch (_: Exception) {
            null
        }
    }

    fun saveState(context: Context, state: State?) {
        val text = state?.let { "${it.episodeId}$SEP${it.partU}$SEP${it.partsLeft}$SEP${it.skipLeft}$SEP${it.grantedAtMs}" } ?: ""
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATE, text).apply()
    }

    fun loadEvents(context: Context): List<Event> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            if (p.size != 3) return@mapNotNull null
            try {
                Event(p[0].toLong(), p[1].toDouble(), p[2].toDouble())
            } catch (_: Exception) {
                null
            }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") { "${it.timestampMs}$SEP${it.extraU}$SEP${it.paybackU}" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_EVENTS, text).apply()
    }

    /** The event closest to [timestampMs] within [toleranceMs], for the CSV export. */
    fun nearest(sorted: List<Event>, timestampMs: Long, toleranceMs: Long): Event? {
        var best: Event? = null
        var bestD = Long.MAX_VALUE
        for (e in sorted) {
            val d = abs(e.timestampMs - timestampMs)
            if (d <= toleranceMs && d < bestD) { best = e; bestD = d }
            if (e.timestampMs - timestampMs > toleranceMs) break
        }
        return best
    }
}
