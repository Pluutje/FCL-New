package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context

/**
 * Strength of the experiments for slow and fast meals (6/11/2026).
 *
 * Each experiment has one strength from 0 to [MAX_PERCENT] percent. 0 is off and is the default, so nothing changes
 * until the user moves a slider. The strength is not a switch: it scales the size of the effect of that experiment.
 * Inside each experiment all weights are gradual (no hard steps).
 */
object ExperimentStrengths {

    /**
     * [maxPercent], [defaultPercent] and [stepPercent] are the range of the slider. [lowerIsRisky] is true when a LOWER
     * strength gives more insulin (then lowering needs the PIN, not raising).
     */
    enum class Experiment(
        val key: String,
        val maxPercent: Int = MAX_PERCENT,
        val defaultPercent: Int = 0,
        val stepPercent: Int = STEP_PERCENT,
        val lowerIsRisky: Boolean = false,
        /** Not null = the strength is fixed in the code (no card, no slider). The saved value is ignored. */
        val fixedPercent: Int? = null,
        /** The lowest value of the slider. Most experiments start at 0 (off). */
        val minPercent: Int = 0
    ) {
        /**
         * Gentle steady extra dose when the BG rises slowly but keeps rising. See [SlowRiseSupport].
         * Fixed at 100 since 3/12/2026: both users had 100 and the same effect (about 0.4 U per day).
         */
        SLOW_RISE("slow_rise", fixedPercent = 100),

        /** Extra part of the early dose when the rise keeps going. See [EarlyExperimentWeights.extraDoseBonus]. */
        T1_BOOST("t1_boost", stepPercent = 5),

        /**
         * Lower predicted peak needed to watch a meal early. See [EarlyExperimentWeights.peakStartThreshold].
         * Fixed at 75 since 3/12/2026: the users had 70 and 80 with the same effect.
         */
        EARLY_ALERT("early_alert", fixedPercent = 75),

        /**
         * A part of the dose passes when the BG falls mildly but is still well above target. See [DowntrendPass].
         * Fixed at 75 since 8/12/2026: the users had 70 and 80 with the same effect.
         */
        DOWNTREND_PASS("downtrend_pass", fixedPercent = 75),

        /**
         * The decay after the first commit follows the IOB cover and not the number of commits. See [CoverDecay].
         *
         * Was fixed at 35 from 3/12/2026 ("the users had 40 and 30 with the same effect"), but that was measured when
         * the blend weight at 100 percent was 0.20, so the real weight was 0.07 and of course 30 and 40 looked the
         * same. Since 21/12/2026 the weight at 100 percent is 1.0 and the setting really decides. The closed-loop
         * measurement of 21/12 wants 100 for one user and about 25 for the other, so it has to be a slider.
         * 100 percent = the decay follows the cover alone. Above 100 changes nothing, see [CoverDecay.weight].
         */
        COVER_DECAY("cover_decay", maxPercent = 100, defaultPercent = 35, stepPercent = 5),

        /** A part of the dose is held back in the first hour after a low BG, while the BG rises again. See [ReboundBrake]. */
        REBOUND_BRAKE("rebound_brake", stepPercent = 5),

        /**
         * The IOB brakes may be looser when the relative IOB cover is low. See [IobRelax].
         * Fixed at 0 (off) since 8/12/2026: in a week of data (Rick, 30 percent) the brake changed in only 34 of 1093
         * active cycles, so there is no measurable effect. The old behaviour stays. The code can be removed later.
         */
        IOB_RELAX("iob_relax", fixedPercent = 0),

        /**
         * Extra share (0 to 50 percent, on by default at 15) that is taken back from later doses of a rise, on top of the
         * advance that the gradual new-meal reset gave. See [NewMealPayback]. Not an on/off switch: the advance is always
         * paid back one to one, this is only the extra.
         * Fixed at 15 since 8/12/2026: it came into play only 2 times in a week, too few to tune. No card.
         */
        NEWMEAL_PAYBACK("newmeal_payback", maxPercent = 50, defaultPercent = 15, stepPercent = 5, lowerIsRisky = true, fixedPercent = 15),

        /**
         * At night the TAPER CLAMP ceiling moves toward the wanted dose when the BG hangs above target (0 to 25 percent,
         * off by default). Also scaled by a quality that the card learns itself. See [NightPlateau].
         */
        NIGHT_PLATEAU("night_plateau", maxPercent = 100, stepPercent = 5),

        /**
         * By day, when the BG hangs above target, the dose that the brakes let through is added once more (0 to 100 percent,
         * off by default). At 100 percent the dose can be at most doubled. See [DayPlateau].
         */
        DAY_PLATEAU("day_plateau", maxPercent = 100, stepPercent = 5),

        /**
         * Extra dose when the BG climbs hard while almost nothing comes out, several cycles in a row. Sits behind
         * every brake, with only the IOB controls after it. See [RiseWithoutDose]. Starts at 0: not measured yet.
         */
        RISE_WITHOUT_DOSE("rise_without_dose", maxPercent = 100, stepPercent = 5),

        /**
         * The floor under the peak prediction follows the rise where that asks for MORE than the fixed 1.2
         * mmol (0 to 100 percent, off by default). See [PeakRiseEstimate]. It never lowers the floor, so the
         * cycles where the estimate is smaller stay exactly as they were; it only acts on a real fast rise.
         * Starts at 0, which is bit for bit the old behavior.
         */
        PEAK_RISE("peak_rise", maxPercent = 100, stepPercent = 5),

        /**
         * The predicted peak is lifted early in a meal that is already running big, by up to the 1.2 mmol by which
         * it was measured to fall short there (0 to 100 percent, off by default). See [BigMealEarlyPeak]. It acts
         * on about a quarter of the meals and does nothing in the rest. Starts at 0, which is bit for bit the old
         * behavior.
         */
        BIG_MEAL_PEAK("big_meal_peak", maxPercent = 100, stepPercent = 5),

        /**
         * The pool of extra insulin for one big meal, as a share of the max SMB (0 to 100 percent, off by default).
         * See [BigMealBolus]. The extra insulin of a meal can never be more than one max SMB.
         */
        BIG_MEAL_POOL("big_meal_pool", maxPercent = 100, stepPercent = 5),

        /**
         * How fast that pool may empty (0 to 100 percent, off by default). See [BigMealBolus]. The release rule is
         * the override's own: more when the BG rises fast, nothing once the rise flattens.
         */
        BIG_MEAL_RELEASE("big_meal_release", maxPercent = 100, stepPercent = 5),

        /**
         * On a big, fast rise with a high BG, no recent low and a low IOB cover, up to half of the cut of the IOB brake and
         * the step decay brake is given back (0 to 100 percent, off by default). See [BigRiseRelax].
         */
        BIG_RISE_RELAX("big_rise_relax", maxPercent = 100),

        /**
         * The first commit of a meal gets a fixed extra dose: this share (0 to 50 percent, off by default) of the max SMB.
         * Half of the extra dose is taken back from the next cycles. See [FirstCommitExtra].
         */
        FIRST_COMMIT_EXTRA("first_commit_extra", maxPercent = 50, stepPercent = 5),

        /**
         * The share of the extra dose of [FIRST_COMMIT_EXTRA] that is taken back from the next doses (25 to 75 percent,
         * 50 by default). A lower share gives more insulin, so lowering it needs the PIN. See [FirstCommitExtra].
         */
        FIRST_COMMIT_PAYBACK(
            "first_commit_payback", maxPercent = 75, defaultPercent = 50, stepPercent = 5, lowerIsRisky = true, minPercent = 25
        ),

        /**
         * Card 9 (18/12/2026): less insulin late in a meal (from 120 minutes after the start), when the meal already had about as
         * much as a usual meal needs (0 to 100 percent, off by default; 100 is the strongest brake). A higher strength gives LESS
         * insulin, so lowering it needs the PIN. See [LatePot].
         */
        LATE_POT("late_pot", maxPercent = 100, stepPercent = 5, lowerIsRisky = true),

        /**
         * Tried on 29/12/2026 and REJECTED: not on the screen, strength stays 0. The idea was to fade out the split that
         * holds a part of an early dose back while the meal is still uncertain. The reason looked strong: over seven days
         * of two users, of the insulin that the split held back, 78 percent (one tester) and 60 percent (the developer)
         * was never given at all, because a new commit wipes the reserve instead of releasing it.
         *
         * WHAT THE SIMULATOR SAID (closed loop, five ISF scenarios, both users, 0 against 100): the opposite of what it was
         * built for. For the tester the share of the insulin in the first 30 minutes of a rise FELL in four of the five
         * scenarios, and the share of rises whose largest dose comes after minute 60 ROSE in four of the five (for example
         * 39.1 to 47.8 percent at isf070). His outcome did not move either: TITR +0.10 against 0.35 more time below 4.5,
         * which is 0.29 TITR per point, far under the 3.43 of the ten cards together. For the developer both axes did
         * improve (TITR +1.32, time below 4.5 -0.34), but the timing moved the wrong way there too and the spread over the
         * scenarios was wide, so that is not worth leaning on.
         *
         * WHY: the full dose early raises the IOB sooner, which arms IOB_STEP_BRAKE and COMMIT_DECAY_ANCHOR_CAPS earlier
         * in the rise. Those two are 57 percent of all the cutting for this tester, so they take back exactly what the
         * split lets go, and the catch-up dose moves later instead of earlier. The reserve was never the cause of late
         * insulin; it is a symptom of the same brakes. The code and this note stay for the next idea in this area.
         * See computePreReserveSplit in FCLvNext.kt.
         */
        PRE_RESERVE_RELAX("pre_reserve_relax", maxPercent = 100, stepPercent = 5)
    }

    /** Old settings from before 8/11/2026. They are read once, until the user saves a new strength. */
    private const val OLD_T1_PREFS = "fcl_expert_prefs"
    private const val OLD_T1_KEY = "sustain_t1_boost_active"

    const val PREFS_NAME = "fcl_experiment_strengths"
    const val MAX_PERCENT = 150
    const val STEP_PERCENT = 10

    /** PIN to raise a strength. Lowering or switching off needs no PIN. */
    private const val PIN = "0000"

    fun isPinCorrect(pin: String): Boolean = pin == PIN

    /** True when the change goes toward more insulin: higher for most experiments, lower for [Experiment.lowerIsRisky]. */
    fun needsPin(experiment: Experiment, oldPercent: Int, newPercent: Int): Boolean =
        if (experiment.lowerIsRisky) newPercent < oldPercent else newPercent > oldPercent

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Strength in percent, 0 to [MAX_PERCENT]. 0 = off. */
    fun percent(context: Context, experiment: Experiment): Int {
        experiment.fixedPercent?.let { return it }
        val saved = prefs(context)
        if (!saved.contains(experiment.key)) return oldValuePercent(context, experiment)
        val value = saved.getInt(experiment.key, experiment.defaultPercent)
        // 12/12/2026: the night plateau slider got a new scale (see [NightPlateau.MAX_SHARE]). A value saved on the old scale
        // (100 percent was the whole cut) counts twice as much on the new one, so the behavior stays the same.
        // The flag is set when the user saves a new value.
        if (experiment == Experiment.NIGHT_PLATEAU && !saved.getBoolean(NIGHT_PLATEAU_SCALE_V2, false)) {
            return (value * 2).coerceIn(0, experiment.maxPercent)
        }
        return value.coerceIn(experiment.minPercent, experiment.maxPercent)
    }

    private const val NIGHT_PLATEAU_SCALE_V2 = "night_plateau_scale_v2"

    /** Strength that matches the old setting of the same experiment. 0 when there is none. */
    private fun oldValuePercent(context: Context, experiment: Experiment): Int = when (experiment) {
        Experiment.T1_BOOST ->
            if (context.getSharedPreferences(OLD_T1_PREFS, Context.MODE_PRIVATE).getBoolean(OLD_T1_KEY, false)) 100 else 0

        else -> experiment.defaultPercent
    }

    /** Strength as a factor: 0.0 (off) to 1.5. 1.0 is the normal strength. */
    fun factor(context: Context, experiment: Experiment): Double = percent(context, experiment) / 100.0

    /** How many experiments have a strength that is not the default (off for most of them). */
    fun activeCount(context: Context): Int =
        Experiment.entries.count { it.fixedPercent == null && percent(context, it) != it.defaultPercent }

    /** When the strength was last changed (ms), or null when it is not known. Used by the advisors of the tab Experimenteel. */
    fun changedAtMs(context: Context, experiment: Experiment): Long? =
        prefs(context).getLong(experiment.key + CHANGED_AT_SUFFIX, -1L).takeIf { it > 0 }

    private const val CHANGED_AT_SUFFIX = "_changed_at_ms"
    private const val HISTORY_SUFFIX = "_history"
    private const val HISTORY_KEEP = 20

    /** One change of a strength. [fromPercent] is -1 when the old value is not known. */
    data class Change(val atMs: Long, val fromPercent: Int, val toPercent: Int)

    /** The text for the history: "time:from:to" per change, separated by ";", the newest last. */
    internal fun appendHistory(raw: String, change: Change, keep: Int = HISTORY_KEEP): String =
        (raw.split(";").filter { it.isNotBlank() } + "${change.atMs}:${change.fromPercent}:${change.toPercent}").takeLast(keep).joinToString(";")

    /** The changes in the history text, the newest first. Lines that cannot be read are skipped. */
    internal fun parseHistory(raw: String): List<Change> = raw.split(";").mapNotNull { part ->
        val p = part.split(":")
        if (p.size != 3) return@mapNotNull null
        val at = p[0].toLongOrNull()
        val from = p[1].toIntOrNull()
        val to = p[2].toIntOrNull()
        if (at == null || from == null || to == null) null else Change(at, from, to)
    }.sortedByDescending { it.atMs }

    /**
     * The last [limit] changes of a strength, the newest first. The history is kept from the version that introduced it. For a
     * change from before that, only the time of the last change is known: then one line without the old value is returned.
     */
    fun history(context: Context, experiment: Experiment, limit: Int = 5): List<Change> {
        val saved = parseHistory(prefs(context).getString(experiment.key + HISTORY_SUFFIX, "") ?: "").take(limit)
        if (saved.isNotEmpty()) return saved
        val at = changedAtMs(context, experiment) ?: return emptyList()
        return listOf(Change(at, -1, percent(context, experiment)))
    }

    fun setPercent(context: Context, experiment: Experiment, percent: Int) {
        if (experiment.fixedPercent != null) return
        val newPercent = percent.coerceIn(experiment.minPercent, experiment.maxPercent)
        val oldPercent = ExperimentStrengths.percent(context, experiment)
        val editor = prefs(context).edit().putInt(experiment.key, newPercent)
        if (newPercent != oldPercent) {
            val now = System.currentTimeMillis()
            editor.putLong(experiment.key + CHANGED_AT_SUFFIX, now)
            val raw = prefs(context).getString(experiment.key + HISTORY_SUFFIX, "") ?: ""
            editor.putString(experiment.key + HISTORY_SUFFIX, appendHistory(raw, Change(now, oldPercent, newPercent)))
        }
        if (experiment == Experiment.NIGHT_PLATEAU) editor.putBoolean(NIGHT_PLATEAU_SCALE_V2, true)
        editor.apply()
    }
}
