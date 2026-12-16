package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal

/**
 * Advice for the two sliders of experiment 4 "Extra insuline bij de eerste grote dosis" ([FirstCommitExtra]): the size of
 * the extra dose and the share that is taken back (15/12/2026).
 *
 * It looks for the best setting: as much extra dose as possible without more low BG. The recent meals (all with an extra
 * dose) are compared with a moving reference: the big meals (a first dose of [FirstCommitExtra.COMMIT_MIN_U] or more) of the
 * [AdvisorSignals.REFERENCE_DAYS] days before the last change. The numbers come from [AdvisorSignals]. Only one slider changes
 * at a time.
 *
 * Rules:
 *  - Lower, direct, from [AdvisorSignals.MIN_MEALS_LOWER] meals (or one low under [AdvisorSignals.SEVERE_LOW_BG]): first raise
 *    the share that is taken back by one step. When it is at its maximum, lower the extra dose by one step.
 *  - Raise the extra dose by one step: at least [AdvisorSignals.MIN_MEALS_RAISE] meals and [AdvisorSignals.MIN_DAYS] days since
 *    the last change, no severe low, no low under [AdvisorSignals.RECENT_LOW_BG] in the last [AdvisorSignals.RECENT_LOW_HOURS]
 *    hours, and not more low area than the reference. At the maximum of the extra dose: advise to talk to the developer. The
 *    advisor never raises a maximum itself.
 *  - Stop message: only when a change of a slider is known (in the last 10 days). The median rise is not clearly lower than in the
 *    reference, which is the older setting. Then a higher extra dose gives nothing more.
 *  - Else keep.
 *
 * The advisor never changes a slider. The reference is from the past, so season and weight can differ: read the advice as a
 * hint. The thresholds are a first estimate.
 */
object FirstCommitExtraAdvisor {

    const val MIN_MEALS_RAISE = AdvisorSignals.MIN_MEALS_RAISE
    const val MIN_DAYS = AdvisorSignals.MIN_DAYS

    private const val MATCH_BEFORE_MS = 30L * 60 * 1000

    sealed class Advice {
        /** The extra dose is off. */
        object Off : Advice()
        data class NotEnoughData(val signals: AdvisorSignals.Signals) : Advice()
        data class Keep(val signals: AdvisorSignals.Signals) : Advice()
        /** Raise the slider that sets the share taken back to [toPercent]. */
        data class PaybackUp(val toPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        /** Lower the extra dose slider to [toPercent] (the share taken back is already at its maximum). */
        data class LowerExtra(val toPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        data class RaiseExtra(val toPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        /** The numbers say more is possible, but the extra dose is at its maximum. Talk to the developer. */
        data class AtMaximum(val maxPercent: Int, val signals: AdvisorSignals.Signals) : Advice()
        /** More extra dose does not lower the rise any more. Only given when a change of a slider is known. */
        data class NoMoreGain(val signals: AdvisorSignals.Signals) : Advice()
    }

    /**
     * [outcomes]: the low area and the lowest BG per meal, by the peak time of the meal ([LowBurden.measure]). [events]: the
     * extra doses that were given ([FirstCommitExtra.loadEvents]). [changedAtMs]: when a slider was last changed, or null when
     * that is not known (then the first extra dose counts as the start).
     */
    fun evaluate(
        meals: List<StoredMeal>,
        events: List<FirstCommitExtra.Event>,
        outcomes: Map<Long, LowBurden.Result>,
        extra: AdvisorKnob,
        payback: AdvisorKnob,
        changedAtMs: Long?,
        nowMs: Long
    ): Advice {
        if (extra.percent <= 0) return Advice.Off

        val given = events.filter { it.extraU > FirstCommitExtra.MIN_STORE_U }
        fun hasExtra(m: StoredMeal) = given.any { it.timestampMs >= m.startMs - MATCH_BEFORE_MS && it.timestampMs <= m.peakMs }
        val s = AdvisorSignals.compute(
            meals = meals, outcomes = outcomes,
            isRecent = { hasExtra(it) },
            isReference = { it.u30 >= FirstCommitExtra.COMMIT_MIN_U },
            changedAtMs = changedAtMs, firstUseMs = given.minOfOrNull { it.timestampMs }, nowMs = nowMs
        )

        if (s.severeLow || s.tooMuchLow) {
            return if (payback.canRaise) {
                Advice.PaybackUp(payback.percent + payback.stepPercent, s)
            } else {
                Advice.LowerExtra((extra.percent - extra.stepPercent).coerceAtLeast(extra.minPercent), s)
            }
        }
        if (!s.enoughForRaise) return Advice.NotEnoughData(s)
        if (!s.recentLow && s.lowsNotWorse) {
            if (s.noGain) return Advice.NoMoreGain(s)
            return if (extra.canRaise) Advice.RaiseExtra(extra.percent + extra.stepPercent, s)
            else Advice.AtMaximum(extra.maxPercent, s)
        }
        return Advice.Keep(s)
    }
}
