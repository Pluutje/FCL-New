package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Night plateau (experiment NIGHT_PLATEAU, 4/12/2026): let the TAPER CLAMP go a little at night when the BG hangs above target.
 *
 * WHY: in the nights of 12/11 to 6/12 the BG was on average 1.27 mmol/L above target, and 43 percent of the night cycles
 * were flat and more than 1 mmol/L above it. The layer that took most of the wanted dose in those cycles was TAPER CLAMP
 * (about half of the cut, 1.05 U per night at Ecko): a ceiling from the meal episode that can last for hours, also when
 * there was no meal (dextro, dawn). In 41 of 60 such cycles the dose was cut to exactly the floor of 0.15 U.
 *
 * HOW (all gradual, no hard steps):
 *  - The ceiling moves toward the wanted dose: ceiling + (wanted - ceiling) x strength x quality x weight.
 *    The strength is the slider (0 to 100 percent) times [MAX_SHARE]. The layers after the clamp (down-trend gate, hypo protection, the
 *    hard stops) still act on the result.
 *  - The weight is the product of three smooth parts: how far the BG is above target, how far it is above the low
 *    limit, and that it is not falling. It is 0 at the low limit.
 *  - The low limit is the highest of [MIN_LIMIT] and target minus [LIMIT_BELOW_TARGET].
 *  - After a BG below the low limit the card is off, until the BG has been above the limit plus [RECOVER_MARGIN] for
 *    [RECOVER_MINUTES] minutes. Then it comes back smoothly in [REENTRY_MINUTES] minutes. This holds also for a
 *    compression low, because in real time we cannot tell it from a real one.
 *  - The quality (0.3 to 1.0) is the part of the slider that the card may use. After each night it is updated: a real low
 *    lowers it, a good night with room left raises it a little. A compression low does not count as a real low (see
 *    [findLows]), except when it came within [CARD_WINDOW_MINUTES] minutes after a dose that the card released.
 *
 * The weights and the quality are pure functions and tested. The state (samples, lock, quality) is kept in the app prefs.
 */
object NightPlateau {

    /**
     * The slider goes from 0 to 100 percent (steps of 5). At 100 percent this share of what the brakes cut can be released
     * (before the learned quality and the weights). 12/12/2026: in the night simulator a release of 50 percent gave the
     * gain without more nights below 3.9 (4 nights, the same as without the card, lowest BG 3.4). At 100 percent there were 6 and 2.9.
     */
    const val MAX_SHARE = 0.5

    /** The slider as a factor (0 to 1) becomes the share (0 to [MAX_SHARE]) that the release functions use. */
    fun effectiveStrength(sliderFactor: Double): Double = sliderFactor.coerceIn(0.0, 1.0) * MAX_SHARE

    /** The low limit is never lower than this (mmol/L). */
    const val MIN_LIMIT = 4.0
    const val LIMIT_BELOW_TARGET = 1.0

    const val DEV_FROM = 0.8
    const val DEV_SPAN = 1.2
    const val ROOM_FROM = 0.4
    const val ROOM_SPAN = 1.0

    /** Fast slope in mmol/L/h: the weight is 0 at SLOPE_FROM and 1 at SLOPE_FROM + SLOPE_SPAN (flat). */
    const val SLOPE_FROM = -1.2
    const val SLOPE_SPAN = 1.2

    const val RECOVER_MARGIN = 0.8
    const val RECOVER_MINUTES = 30
    const val REENTRY_MINUTES = 30

    const val Q_MIN = 0.3
    const val Q_MAX = 1.0
    const val Q_START = 0.5
    const val Q_STEP_UP = 0.10
    const val Q_STEP_DOWN_MIN = 0.15
    const val Q_STEP_DOWN_MAX = 0.25

    /** A night may raise the quality only when the BG stayed this far above the low limit (mmol/L) and was high on average. */
    const val UP_MIN_ROOM = 1.0
    const val UP_MIN_MEAN_DEV = 1.0

    // Compression low (the user's rule, 4/12/2026): the level before and after is about the same, the fall was abrupt, and
    // it was short. The detection is wide on purpose.
    const val LEVEL_TOLERANCE = 1.0
    const val STEP5_MIN = 0.5
    const val FALL10_MIN = 1.0
    const val MAX_DURATION_MINUTES = 60
    const val CARD_WINDOW_MINUTES = 90

    private const val PRE_FROM_MIN = 35L
    private const val PRE_TO_MIN = 15L
    private const val POST_FROM_MIN = 20L
    private const val POST_TO_MIN = 45L
    private const val MIN_SAMPLES_PER_NIGHT = 40
    private const val EVAL_AFTER_LAST_SAMPLE_MIN = 20L
    private const val LOCK_STALE_HOURS = 12L

    const val CSV_TOLERANCE_MS = 150_000L
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    private const val MAX_SAMPLES = 1500
    private const val MAX_RELEASES = 200
    private const val PREFS = "fcl_night_plateau"
    private const val KEY_EVENTS = "events_v1"
    private const val KEY_SAMPLES = "samples_v1"
    private const val KEY_RELEASES = "releases_v1"
    private const val KEY_QUALITY = "quality"
    private const val KEY_LOCKED_AT = "locked_at"
    private const val KEY_RECOVER_SINCE = "recover_since"
    private const val KEY_REENTRY_FROM = "reentry_from"
    private const val KEY_EVALUATED = "evaluated_until"
    private const val SEP = "|"

    // ── Pure calculation (tested) ─────────────────────────────────────────

    /** The low limit (mmol/L): the highest of [MIN_LIMIT] and target minus [LIMIT_BELOW_TARGET]. */
    fun lowLimit(targetMmol: Double): Double = max(MIN_LIMIT, targetMmol - LIMIT_BELOW_TARGET)

    /**
     * Weight 0 to 1 of the card in this cycle (before the lock). [recentSlopePerHour] is the fast slope in mmol/L/h.
     * [nightFraction] is the smooth night transition (0 by day, 1 at night).
     */
    fun weight(bgMmol: Double, targetMmol: Double, recentSlopePerHour: Double, nightFraction: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite() || !recentSlopePerHour.isFinite()) return 0.0
        val limit = lowLimit(targetMmol)
        val height = smooth01((bgMmol - targetMmol - DEV_FROM) / DEV_SPAN)
        val room = smooth01((bgMmol - (limit + ROOM_FROM)) / ROOM_SPAN)
        val notFalling = smooth01((recentSlopePerHour - SLOPE_FROM) / SLOPE_SPAN)
        return height * room * notFalling * nightFraction.coerceIn(0.0, 1.0)
    }

    /** The ceiling after the release. Never lower than [ceiling], never higher than [wanted]. */
    fun releasedCeiling(ceiling: Double, wanted: Double, strength: Double, quality: Double, weight: Double): Double {
        if (!ceiling.isFinite() || !wanted.isFinite() || wanted <= ceiling) return ceiling
        val share = (strength.coerceIn(0.0, 1.0) * quality.coerceIn(0.0, 1.0) * weight.coerceIn(0.0, 1.0))
        return ceiling + (wanted - ceiling) * share
    }

    /**
     * 7/12/2026 (night of 6 to 7/12): the hanging BG at night was not held down by the TAPER CLAMP but by other layers: the
     * persistence hold (PERSIST), the peak suppression and the trajectory damping took 90 percent of a wanted dose of about
     * 0.45 U per cycle for hours. These layers also let the card release a part of what they cut.
     */
    val PLATEAU_LAYERS: List<String> = listOf("PERSIST", "PEAK_SUPPRESSION", "TRAJECTORY_DAMPING")

    /**
     * 12/12/2026: every brake gets its own weight (0 to 1), so the brakes can be set relative to each other. The release
     * of a brake is its cut x its weight. In the real night data (1309 cycles with BG above target + 1) the shares of the cut
     * were: PERSIST 21 percent, FALLBACK_TURN_VETO 19, TRAJECTORY_DAMPING 10, TAPER_CLAMP 9 (own ceiling release),
     * PEAK_SUPPRESSION 9, COMMIT_DECAY_ANCHOR_CAPS 7. HOLD_CORRECTIONS and SMALL_CORRECTION_COOLDOWN gave no gain in the
     * simulator and are not in the list.
     * All five brakes have weight 1 since 12/12/2026. In the night simulator FALLBACK_TURN_VETO and COMMIT_DECAY_ANCHOR_CAPS gave
     * about the same gain per percent of the slider (+4.5 and +3.8 points in band at full release), so the same weight is fair.
     * A weight can be changed in the prefs `fcl_night_plateau` under the key `lw_<LAYER>`.
     */
    val LAYER_DEFAULT_WEIGHTS: Map<String, Double> = linkedMapOf(
        "PERSIST" to 1.0,
        "PEAK_SUPPRESSION" to 1.0,
        "TRAJECTORY_DAMPING" to 1.0,
        "FALLBACK_TURN_VETO" to 1.0,
        "COMMIT_DECAY_ANCHOR_CAPS" to 1.0
    )

    /** This brake cuts in the commit path. It is released only in a commit cycle. The others only in a normal cycle. */
    const val COMMIT_LAYER = "COMMIT_DECAY_ANCHOR_CAPS"

    /**
     * The cut (U) that counts for the release: the sum of cut x weight over the brakes. In a commit cycle only [COMMIT_LAYER]
     * counts, in other cycles all the others. A pure function (tested).
     */
    fun weightedCut(cuts: Map<String, Double>, weights: Map<String, Double>, commitCycle: Boolean): Double =
        weights.entries.sumOf { (layer, w) ->
            val inScope = (layer == COMMIT_LAYER) == commitCycle
            if (inScope) (cuts[layer] ?: 0.0).coerceAtLeast(0.0) * w.coerceIn(0.0, 1.0) else 0.0
        }

    /** If one of these layers cut in the cycle, the card releases nothing: they are the safety layers. */
    val SAFETY_LAYERS: List<String> = listOf(
        "HYPO_PROTECTION", "ACCESS_LEVEL", "POSTPEAK_LOCKOUT", "DOWNTREND_GATE", "RESERVE_STASH", "PRE_RESERVE_SPLIT"
    )

    /**
     * The extra dose (U) that the card releases from what the plateau layers cut ([plateauCutU]). Zero when a safety layer
     * cut in the same cycle ([safetyCutU] above a small noise level). Never more than the cut itself.
     */
    fun extraRelease(plateauCutU: Double, safetyCutU: Double, strength: Double, quality: Double, weight: Double): Double {
        if (!plateauCutU.isFinite() || plateauCutU <= 0.0) return 0.0
        if (safetyCutU > 0.005) return 0.0
        val share = strength.coerceIn(0.0, 1.0) * quality.coerceIn(0.0, 1.0) * weight.coerceIn(0.0, 1.0)
        return plateauCutU * share
    }

    // ── Long hang: the BG stays high for longer than the IOB and the ISF say it should ──────────────────────────────
    //
    // 12/12/2026 (night of 11 to 12/12): the BG hung at 9 to 11 mmol/L from 02:00 to 05:50 with 1.4 to 5.4 U on board. The
    // algorithm wanted about 0.5 U per cycle, the brakes cut it to almost nothing (20 U cut, 4.8 U given in 3 hours 20
    // minutes) and the card gave back about a quarter. 3 U by hand at 05:50 then lowered the BG by 2.3 mmol/L in 40 minutes.
    // The brakes assume that the IOB will bring the BG down. When it does not, that assumption is wrong, and more may be given.
    //
    // HOW: the shortfall is what the insulin that acted in the last [SHORTFALL_WINDOW_MIN] minutes should have lowered the BG
    // (absorbed insulin x ISF), minus what the BG really fell. The absorbed insulin is the IOB then, minus the IOB now, plus what was
    // given in between. A big shortfall, a BG that was far above target for a whole hour, and a BG that is not rising fast
    // together give the hang factor (0 to 1, all parts smooth). The factor adds to the share of the cut that is released, up to
    // [HANG_MAX_SHARE] of the slider. The extra release per hour is limited by [BUDGET_FACTOR] times what the excess BG would need
    // at the profile ISF. The safety layers, the hypo check and the lock after a low still switch it off.

    /** The slider can release this much more of the cut, at hang factor 1 (before the quality and the weight). */
    const val HANG_MAX_SHARE = 0.6

    const val SHORTFALL_WINDOW_MIN = 90
    const val LEVEL_WINDOW_MIN = 60
    const val RISE_WINDOW_MIN = 45

    /** Shortfall in mmol/L: factor 0 at [SHORTFALL_FROM], 1 at [SHORTFALL_FROM] + [SHORTFALL_SPAN]. */
    const val SHORTFALL_FROM = 1.0
    const val SHORTFALL_SPAN = 2.0

    /** Lowest BG of the last hour above target in mmol/L: factor 0 at [LEVEL_FROM], 1 at [LEVEL_FROM] + [LEVEL_SPAN]. */
    const val LEVEL_FROM = 1.5
    const val LEVEL_SPAN = 1.5

    /** BG rise in the last [RISE_WINDOW_MIN] minutes: factor 1 up to [RISE_FROM], 0 at [RISE_FROM] + [RISE_SPAN] (a meal is running). */
    const val RISE_FROM = 0.5
    const val RISE_SPAN = 1.0

    /** The extra release in one hour is at most this times (BG - target) / ISF. */
    const val BUDGET_FACTOR = 1.5
    const val BUDGET_WINDOW_MIN = 60

    /**
     * Scale on the whole long-hang part. 1.0 in the app. Only the simulation changes it (12/12/2026), to compare with and without.
     */
    @Volatile
    internal var hangScale: Double = 1.0

    /** What the insulin that acted should have lowered the BG, minus what the BG fell (mmol/L). Positive = the BG fell less. */
    fun shortfall(bgThen: Double, bgNow: Double, iobThen: Double, iobNow: Double, givenSinceU: Double, isf: Double): Double {
        if (!bgThen.isFinite() || !bgNow.isFinite() || !iobThen.isFinite() || !iobNow.isFinite() || !isf.isFinite() || isf <= 0.0) return 0.0
        val absorbed = (iobThen - iobNow + givenSinceU.coerceAtLeast(0.0)).coerceAtLeast(0.0)
        return absorbed * isf - (bgThen - bgNow)
    }

    /** Hang factor 0 to 1. [lowestDevMmol] is the lowest BG of the last hour minus target, [rise45] the BG change in 45 minutes. */
    fun hangFactor(shortfallMmol: Double, lowestDevMmol: Double, rise45: Double): Double {
        if (!shortfallMmol.isFinite() || !lowestDevMmol.isFinite() || !rise45.isFinite()) return 0.0
        val shortfall = smooth01((shortfallMmol - SHORTFALL_FROM) / SHORTFALL_SPAN)
        val level = smooth01((lowestDevMmol - LEVEL_FROM) / LEVEL_SPAN)
        val notRising = 1.0 - smooth01((rise45 - RISE_FROM) / RISE_SPAN)
        return shortfall * level * notRising * hangScale.coerceIn(0.0, 1.0)
    }

    /** The extra share of the cut that is released because of the long hang. */
    fun hangShare(sliderFactor: Double, quality: Double, weight: Double, hang: Double): Double =
        sliderFactor.coerceIn(0.0, 1.0) * HANG_MAX_SHARE * quality.coerceIn(0.0, 1.0) * weight.coerceIn(0.0, 1.0) * hang.coerceIn(0.0, 1.0)

    /** The most the long-hang part may release in one hour (U). */
    fun hangBudgetU(bgMmol: Double, targetMmol: Double, isf: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite() || !isf.isFinite() || isf <= 0.0) return 0.0
        return ((bgMmol - targetMmol) / isf * BUDGET_FACTOR).coerceAtLeast(0.0)
    }

    /** The own dose of the long hang comes at most once per this many minutes. */
    const val HANG_DOSE_MIN_GAP_MIN = 15

    /**
     * Start value of the own dose of the long hang: 35 percent of the need per 15 minutes. The night simulation (12/12/2026, insulin
     * worlds 0.3 and 0.5) gave a little more time in band and no more lows than 20 percent or none. It only acts when the hang factor
     * is above zero, so it stops when the BG rises or falls.
     */
    const val HANG_DOSE_DEFAULT = 0.35

    /**
     * The own dose of the long hang as a share of what the excess BG needs at the profile ISF. 0.0 = off.
     * The simulation sets it with "sim:hang_dose".
     */
    @Volatile
    internal var hangDoseFraction: Double = HANG_DOSE_DEFAULT

    /**
     * The own dose (U) of the long hang: [fraction] x slider x hang factor x weight x (BG - target) / ISF. The slider, the
     * factor and the weight make it fade in and out smoothly. 0 below target or without a valid ISF.
     */
    fun hangDose(fraction: Double, sliderFactor: Double, hang: Double, weight: Double, bgMmol: Double, targetMmol: Double, isf: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite() || !isf.isFinite() || isf <= 0.0 || fraction <= 0.0) return 0.0
        val need = (bgMmol - targetMmol).coerceAtLeast(0.0) / isf
        return fraction * sliderFactor.coerceIn(0.0, 1.0) * hang.coerceIn(0.0, 1.0) * weight.coerceIn(0.0, 1.0) * need
    }

    /** The release of one cycle: the normal part and the part of the long hang. */
    data class Release(val baseU: Double, val hangU: Double) {
        val totalU: Double get() = baseU + hangU
    }

    /**
     * The extra dose of the card with the long-hang part. The normal part is as in [extraRelease]. The long-hang part is the cut x
     * [hangShare], never more than [budgetLeftU]. Both are zero when a safety layer cut in the same cycle.
     */
    fun extraReleaseWithHang(
        plateauCutU: Double, safetyCutU: Double, strength: Double, quality: Double, weight: Double,
        hangShare: Double, budgetLeftU: Double
    ): Release {
        val base = extraRelease(plateauCutU, safetyCutU, strength, quality, weight)
        if (plateauCutU <= 0.0 || safetyCutU > 0.005 || !plateauCutU.isFinite()) return Release(base, 0.0)
        val wanted = plateauCutU * hangShare.coerceIn(0.0, 1.0)
        val hang = min(wanted, budgetLeftU.coerceAtLeast(0.0))
        // Together never more than the cut itself.
        return Release(base, min(hang, (plateauCutU - base).coerceAtLeast(0.0)))
    }

    /** The lock after a low BG. All times are 0 when not set. */
    data class Lock(val lockedAtMs: Long = 0L, val recoverSinceMs: Long = 0L, val reentryFromMs: Long = 0L)

    fun updateLock(lock: Lock, nowMs: Long, bgMmol: Double, limit: Double): Lock {
        if (!bgMmol.isFinite()) return lock
        if (bgMmol < limit) return Lock(lockedAtMs = nowMs)
        if (lock.lockedAtMs <= 0L) return lock
        if (bgMmol < limit + RECOVER_MARGIN) return lock.copy(recoverSinceMs = 0L)
        val since = if (lock.recoverSinceMs > 0L) lock.recoverSinceMs else nowMs
        return if (nowMs - since >= RECOVER_MINUTES * 60_000L) Lock(reentryFromMs = nowMs) else lock.copy(recoverSinceMs = since)
    }

    /** 0 while locked, then a smooth rise to 1 in [REENTRY_MINUTES] minutes, 1 when there was no low. */
    fun lockWeight(lock: Lock, nowMs: Long): Double = when {
        lock.lockedAtMs > 0L -> 0.0
        lock.reentryFromMs > 0L -> smooth01((nowMs - lock.reentryFromMs) / (REENTRY_MINUTES * 60_000.0))
        else -> 1.0
    }

    data class Sample(val tsMs: Long, val bg: Double)

    data class Low(
        val startMs: Long,
        val endMs: Long,
        val minBg: Double,
        val durationMinutes: Int,
        val compression: Boolean,
        val afterCardDose: Boolean
    ) {
        /** A real low for the quality: not a compression low, or a compression low that followed a dose of this card. */
        val counts: Boolean get() = !compression || afterCardDose
    }

    /**
     * The low periods in a night ([samples] sorted by time) below [limit]. A low is a compression low when all three are true:
     * the level before (15 to 35 minutes earlier) and after (20 to 45 minutes later) differ by at most [LEVEL_TOLERANCE],
     * the fall was abrupt (a 5 minute step of [STEP5_MIN] or a 10 minute fall of [FALL10_MIN]), and it lasted at most
     * [MAX_DURATION_MINUTES] minutes. When the level before or after is not known, it is not a compression low.
     */
    fun findLows(samples: List<Sample>, limit: Double, cardDoseTimesMs: List<Long>): List<Low> {
        val result = ArrayList<Low>()
        var i = 0
        while (i < samples.size) {
            if (samples[i].bg >= limit) {
                i++
                continue
            }
            var j = i
            while (j + 1 < samples.size && samples[j + 1].bg < limit) j++
            var lowest = i
            for (k in i..j) if (samples[k].bg < samples[lowest].bg) lowest = k
            val startMs = samples[i].tsMs
            val endMs = samples[j].tsMs
            val duration = ((endMs - startMs) / 60_000L).toInt() + 5
            val pre = meanBetween(samples, startMs - PRE_FROM_MIN * 60_000L, startMs - PRE_TO_MIN * 60_000L)
            val post = meanBetween(samples, endMs + POST_FROM_MIN * 60_000L, endMs + POST_TO_MIN * 60_000L)
            val levelEqual = pre != null && post != null && abs(post - pre) <= LEVEL_TOLERANCE
            var step5 = 0.0
            var fall10 = 0.0
            for (k in max(1, i - 3)..lowest) {
                val dt1 = samples[k].tsMs - samples[k - 1].tsMs
                if (dt1 in 1..420_000L) step5 = max(step5, samples[k - 1].bg - samples[k].bg)
                if (k >= 2) {
                    val dt2 = samples[k].tsMs - samples[k - 2].tsMs
                    if (dt2 in 1..720_000L) fall10 = max(fall10, samples[k - 2].bg - samples[k].bg)
                }
            }
            val abrupt = step5 >= STEP5_MIN || fall10 >= FALL10_MIN
            val compression = levelEqual && abrupt && duration <= MAX_DURATION_MINUTES
            val afterCard = cardDoseTimesMs.any { it in (startMs - CARD_WINDOW_MINUTES * 60_000L)..startMs }
            result.add(Low(startMs, endMs, samples[lowest].bg, duration, compression, afterCard))
            i = j + 1
        }
        return result
    }

    private fun meanBetween(samples: List<Sample>, fromMs: Long, toMs: Long): Double? {
        var sum = 0.0
        var n = 0
        for (s in samples) {
            if (s.tsMs in fromMs..toMs) {
                sum += s.bg
                n++
            }
        }
        return if (n == 0) null else sum / n
    }

    /**
     * The quality after a night. A real low lowers it (more when it was deeper, at most two lows count). A night without a
     * real low raises it a little, only when the BG stayed [UP_MIN_ROOM] above the low limit and was high on average.
     */
    fun nextQuality(quality: Double, realLowMins: List<Double>, limit: Double, nightMinBg: Double, meanDev: Double): Double {
        val q = quality.coerceIn(Q_MIN, Q_MAX)
        if (realLowMins.isNotEmpty()) {
            val lowest = realLowMins.min()
            val depth = ((limit - lowest) / 1.0).coerceIn(0.0, 1.0)
            val step = Q_STEP_DOWN_MIN + (Q_STEP_DOWN_MAX - Q_STEP_DOWN_MIN) * depth
            return (q - step * min(2, realLowMins.size)).coerceIn(Q_MIN, Q_MAX)
        }
        if (nightMinBg >= limit + UP_MIN_ROOM && meanDev >= UP_MIN_MEAN_DEV) return (q + Q_STEP_UP).coerceIn(Q_MIN, Q_MAX)
        return q
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    // ── State in the app prefs ────────────────────────────────────────────

    /** What the card uses in this cycle. */
    data class Cycle(val weight: Double, val quality: Double, val locked: Boolean)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The weight of every brake: the default, or the value in the prefs under `lw_<LAYER>`. */
    fun layerWeights(context: Context): Map<String, Double> {
        val p = prefs(context)
        return LAYER_DEFAULT_WEIGHTS.mapValues { (layer, default) ->
            p.getFloat("lw_$layer", default.toFloat()).toDouble().coerceIn(0.0, 1.0)
        }
    }

    fun quality(context: Context): Double = prefs(context).getFloat(KEY_QUALITY, Q_START.toFloat()).toDouble().coerceIn(Q_MIN, Q_MAX)

    private fun loadLock(context: Context): Lock {
        val p = prefs(context)
        return Lock(p.getLong(KEY_LOCKED_AT, 0L), p.getLong(KEY_RECOVER_SINCE, 0L), p.getLong(KEY_REENTRY_FROM, 0L))
    }

    private fun saveLock(context: Context, lock: Lock) {
        prefs(context).edit()
            .putLong(KEY_LOCKED_AT, lock.lockedAtMs)
            .putLong(KEY_RECOVER_SINCE, lock.recoverSinceMs)
            .putLong(KEY_REENTRY_FROM, lock.reentryFromMs)
            .apply()
    }

    private fun loadSamples(context: Context): List<Sample> {
        val raw = prefs(context).getString(KEY_SAMPLES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            if (p.size != 2) return@mapNotNull null
            try {
                Sample(p[0].toLong(), p[1].toDouble())
            } catch (_: Exception) {
                null
            }
        }.sortedBy { it.tsMs }
    }

    private fun saveSamples(context: Context, samples: List<Sample>) {
        val text = samples.takeLast(MAX_SAMPLES).joinToString("\n") { "${it.tsMs}$SEP${it.bg}" }
        prefs(context).edit().putString(KEY_SAMPLES, text).apply()
    }

    private fun loadReleases(context: Context): List<Long> {
        val raw = prefs(context).getString(KEY_RELEASES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { it.toLongOrNull() }
    }

    /** Remember that the card released a part of a dose at [nowMs] (for the rule of [CARD_WINDOW_MINUTES]). */
    @Synchronized
    fun recordRelease(context: Context, nowMs: Long) {
        val all = (loadReleases(context) + nowMs).takeLast(MAX_RELEASES)
        prefs(context).edit().putString(KEY_RELEASES, all.joinToString("\n")).apply()
    }

    /**
     * Call once per cycle. [strength] is the slider as a factor (0.0 to 0.25). With strength 0 nothing is stored.
     * At night it keeps the BG samples and the lock. By day it updates the quality from the night that just ended.
     */
    @Synchronized
    fun onCycle(
        context: Context,
        nowMs: Long,
        bgMmol: Double,
        targetMmol: Double,
        isNight: Boolean,
        nightFraction: Double,
        recentSlopePerHour: Double,
        strength: Double
    ): Cycle {
        if (strength <= 0.0 || !bgMmol.isFinite() || !targetMmol.isFinite()) return Cycle(0.0, quality(context), false)
        val limit = lowLimit(targetMmol)
        var lock = loadLock(context)
        if (lock.lockedAtMs > 0L && nowMs - lock.lockedAtMs > LOCK_STALE_HOURS * 3_600_000L) lock = Lock()
        if (isNight) {
            val samples = (loadSamples(context) + Sample(nowMs, bgMmol)).filter { it.tsMs >= nowMs - 3 * 86_400_000L }
            saveSamples(context, samples)
        } else {
            evaluatePendingNight(context, nowMs, targetMmol, limit)
        }
        lock = updateLock(lock, nowMs, bgMmol, limit)
        saveLock(context, lock)
        val w = weight(bgMmol, targetMmol, recentSlopePerHour, nightFraction) * lockWeight(lock, nowMs)
        return Cycle(w, quality(context), lock.lockedAtMs > 0L)
    }

    private fun evaluatePendingNight(context: Context, nowMs: Long, targetMmol: Double, limit: Double) {
        val p = prefs(context)
        val evaluated = p.getLong(KEY_EVALUATED, 0L)
        val pending = loadSamples(context).filter { it.tsMs > evaluated }
        if (pending.isEmpty()) return
        if (nowMs - pending.last().tsMs < EVAL_AFTER_LAST_SAMPLE_MIN * 60_000L) return
        val releases = loadReleases(context)
        val nightStart = pending.first().tsMs
        val usedCard = releases.any { it in nightStart..pending.last().tsMs }
        if (pending.size >= MIN_SAMPLES_PER_NIGHT && usedCard) {
            val lows = findLows(pending, limit, releases).filter { it.counts }
            val meanDev = pending.map { it.bg - targetMmol }.average()
            val q = nextQuality(quality(context), lows.map { it.minBg }, limit, pending.minOf { it.bg }, meanDev)
            p.edit().putFloat(KEY_QUALITY, q.toFloat()).apply()
        }
        p.edit().putLong(KEY_EVALUATED, pending.last().tsMs).apply()
    }

    // ── Events (log only, for the card and the CSV) ───────────────────────

    /** One night cycle in which the card had a weight, was locked, or released a part of a dose. */
    data class Event(val timestampMs: Long, val weight: Double, val quality: Double, val releasedU: Double, val locked: Boolean)

    fun loadEvents(context: Context): List<Event> {
        val raw = prefs(context).getString(KEY_EVENTS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            if (p.size != 5) return@mapNotNull null
            try {
                Event(p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toDouble(), p[4] == "1")
            } catch (_: Exception) {
                null
            }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") {
            "${it.timestampMs}$SEP${it.weight}$SEP${it.quality}$SEP${it.releasedU}$SEP${if (it.locked) "1" else "0"}"
        }
        prefs(context).edit().putString(KEY_EVENTS, text).apply()
    }

    /** The event closest to [timestampMs] within [toleranceMs], for the CSV export. */
    fun nearest(sorted: List<Event>, timestampMs: Long, toleranceMs: Long): Event? {
        var best: Event? = null
        var bestD = Long.MAX_VALUE
        for (e in sorted) {
            val d = abs(e.timestampMs - timestampMs)
            if (d <= toleranceMs && d < bestD) {
                best = e
                bestD = d
            }
            if (e.timestampMs - timestampMs > toleranceMs) break
        }
        return best
    }
}
