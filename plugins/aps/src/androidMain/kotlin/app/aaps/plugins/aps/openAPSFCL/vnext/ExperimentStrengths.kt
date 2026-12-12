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
        val fixedPercent: Int? = null
    ) {
        /**
         * Gentle steady extra dose when the BG rises slowly but keeps rising. See [SlowRiseSupport].
         * Fixed at 100 since 3/12/2026: both users had 100 and the same effect (about 0.4 U per day).
         */
        SLOW_RISE("slow_rise", fixedPercent = 100),

        /** Extra part of the early dose when the rise keeps going. See [EarlyExperimentWeights.extraDoseBonus]. */
        T1_BOOST("t1_boost"),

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
         * Fixed at 35 since 3/12/2026: the users had 40 and 30 with the same effect.
         */
        COVER_DECAY("cover_decay", fixedPercent = 35),

        /** A part of the dose is held back in the first hour after a low BG, while the BG rises again. See [ReboundBrake]. */
        REBOUND_BRAKE("rebound_brake"),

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
         * On a big, fast rise with a high BG, no recent low and a low IOB cover, up to half of the cut of the IOB brake and
         * the step decay brake is given back (0 to 100 percent, off by default). See [BigRiseRelax].
         */
        BIG_RISE_RELAX("big_rise_relax", maxPercent = 100),

        /**
         * The early dose gets smaller when the IOB already covers the predicted peak (0 to 100 percent, off by default).
         * See [EarlyNeedFollow].
         */
        EARLY_NEED_FOLLOW("early_need_follow", maxPercent = 100)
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
        return value.coerceIn(0, experiment.maxPercent)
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

    fun setPercent(context: Context, experiment: Experiment, percent: Int) {
        if (experiment.fixedPercent != null) return
        val editor = prefs(context).edit().putInt(experiment.key, percent.coerceIn(0, experiment.maxPercent))
        if (experiment == Experiment.NIGHT_PLATEAU) editor.putBoolean(NIGHT_PLATEAU_SCALE_V2, true)
        editor.apply()
    }
}
