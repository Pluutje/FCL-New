package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal

/**
 * Advice for the slider of experiment 1 "Extra insuline bij een aanhoudende stijging" (`Experiment.T1_BOOST`, 15/12/2026).
 *
 * The recent meals are the meals that got extra insulin from this experiment since the last change of the slider (the
 * log is [EarlyExperimentLog]). They are compared with the meals of the same kind in the [AdvisorSignals.REFERENCE_DAYS] days
 * before that change. The numbers come from [AdvisorSignals]: a low BG is measured as an area under 3.9 mmol/L, only while
 * insulin is on board.
 *
 * Rules (one step of the slider at a time):
 *  - Lower, direct, from [AdvisorSignals.MIN_MEALS_LOWER] meals (or one low under [AdvisorSignals.SEVERE_LOW_BG]).
 *  - Raise: at least [AdvisorSignals.MIN_MEALS_RAISE] meals and [AdvisorSignals.MIN_DAYS] days since the last change, no severe
 *    low, no low under [AdvisorSignals.RECENT_LOW_BG] in the last [AdvisorSignals.RECENT_LOW_HOURS] hours, and not more low area
 *    than the reference. At the maximum of the slider: advise to talk to the developer.
 *  - Stop message: only when a change of the slider is known (in the last 10 days). The median rise is not clearly lower than in
 *    the reference, which is the older setting. Then more gives nothing more.
 *  - Else keep.
 *
 * The advisor never changes the slider. Meals with this extra insulin are the steeper meals, and the reference is from the
 * past: read the advice as a hint. The thresholds are a first estimate.
 */
object T1BoostAdvisor {

    /** A meal counts as a boost meal when the experiment gave at least this much insulin (U) from just before the start to the peak. */
    const val MIN_BOOST_U = 0.05

    private const val MATCH_BEFORE_MS = 10L * 60 * 1000

    sealed class Advice {
        /** The slider is off. */
        object Off : Advice()
        data class NotEnoughData(val signals: AdvisorSignals.Signals) : Advice()
        data class Keep(val signals: AdvisorSignals.Signals) : Advice()
        data class Lower(val toPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        data class Raise(val toPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        /** The numbers say more is possible, but the slider is at its maximum. Talk to the developer. */
        data class AtMaximum(val maxPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        /** Only given when a change of the slider is known (in the last 10 days). */
        data class NoMoreGain(val signals: AdvisorSignals.Signals) : Advice()
    }

    /** The insulin (U) that the experiment gave from just before the start of the meal to its peak. */
    fun boostU(events: List<EarlyExperimentLog.Event>, meal: StoredMeal): Double =
        events.filter { it.timestampMs >= meal.startMs - MATCH_BEFORE_MS && it.timestampMs <= meal.peakMs }.sumOf { it.t1BonusU }

    fun evaluate(
        meals: List<StoredMeal>,
        events: List<EarlyExperimentLog.Event>,
        outcomes: Map<Long, LowBurden.Result>,
        boost: AdvisorKnob,
        changedAtMs: Long?,
        nowMs: Long
    ): Advice {
        if (boost.percent <= 0) return Advice.Off

        val given = events.filter { it.t1BonusU > 0.005 }
        fun isBoostMeal(m: StoredMeal) = boostU(given, m) >= MIN_BOOST_U
        val s = AdvisorSignals.compute(
            meals = meals, outcomes = outcomes,
            isRecent = { isBoostMeal(it) }, isReference = { isBoostMeal(it) },
            changedAtMs = changedAtMs, firstUseMs = given.minOfOrNull { it.timestampMs }, nowMs = nowMs
        )

        if (s.severeLow || s.tooMuchLow) {
            return Advice.Lower((boost.percent - boost.stepPercent).coerceAtLeast(boost.minPercent), s)
        }
        if (!s.enoughForRaise) return Advice.NotEnoughData(s)
        if (!s.recentLow && s.lowsNotWorse) {
            if (s.noGain) return Advice.NoMoreGain(s)
            return if (boost.canRaise) Advice.Raise(boost.percent + boost.stepPercent, s)
            else Advice.AtMaximum(boost.maxPercent, s)
        }
        return Advice.Keep(s)
    }
}
