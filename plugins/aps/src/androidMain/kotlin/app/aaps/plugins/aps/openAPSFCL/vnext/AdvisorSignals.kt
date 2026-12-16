package app.aaps.plugins.aps.openAPSFCL.vnext

import app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.StoredMeal

/**
 * [meanBurden] in mmol/L x minutes (see [LowBurden]), used for the decisions. [medianRise] in mmol/L (peak minus start).
 * [lowMeals] is the number of meals with a BG under 3.9 while insulin was on board, and [lowestBg] the lowest BG with insulin on
 * board (NaN when there is none). These two are for the person who reads the card.
 */
data class AdvisorStats(
    val meals: Int,
    val meanBurden: Double,
    val medianRise: Double,
    val lowMeals: Int = 0,
    val lowestBg: Double = Double.NaN
)

/** A slider with its range. [percent] is the value now. */
data class AdvisorKnob(val percent: Int, val minPercent: Int, val maxPercent: Int, val stepPercent: Int) {
    val canRaise: Boolean get() = percent + stepPercent <= maxPercent
    val canLower: Boolean get() = percent - stepPercent >= minPercent
}

/**
 * The numbers that the advisors of the tab Experimenteel share (15/12/2026): [FirstCommitExtraAdvisor] and [T1BoostAdvisor].
 *
 * It compares the meals since the last change of a slider (the recent meals) with a moving reference: the meals of the
 * [REFERENCE_DAYS] days before that change. When the user changes a slider, the reference moves on, so the old and the new
 * level are never mixed. A low BG is measured as an area under 3.9 mmol/L, only while insulin is on board ([LowBurden]).
 * Each advisor decides which meals are "recent" and which are "reference", and what to advise from the signals.
 */
object AdvisorSignals {

    const val MIN_MEALS_RAISE = 6
    const val MIN_MEALS_LOWER = 3
    const val MIN_DAYS = 3
    const val RECENT_DAYS = 10
    const val REFERENCE_DAYS = 28
    const val REFERENCE_MIN_MEALS = 6
    const val SEVERE_LOW_BG = 3.0
    const val RECENT_LOW_BG = 3.5
    const val RECENT_LOW_HOURS = 48

    /** Too much low BG: the mean low area is at least this much (mmol/L x minutes) higher than in the reference, and at least [LOWER_MIN_BURDEN]. */
    const val LOWER_MARGIN = 15.0
    const val LOWER_MIN_BURDEN = 10.0

    /** Raise is possible only when the mean low area is not more than this much higher than in the reference. */
    const val RAISE_MARGIN = 2.0

    const val PEAK_MIN_MEALS = 12
    const val PEAK_GAIN = 0.3

    private const val MS_PER_DAY = 24L * 60 * 60 * 1000
    private const val MS_PER_HOUR = 60L * 60 * 1000
    private const val OUTCOME_HOURS = 4L

    data class Signals(
        val recent: AdvisorStats,
        val reference: AdvisorStats,
        val daysSinceChange: Int,
        /** Start of the recent period (ms): the last change of a slider, or [RECENT_DAYS] days ago. */
        val sinceMs: Long,
        /**
         * True when a change of a slider is known and it was in the last [RECENT_DAYS] days. Only then the reference is an
         * older setting. Else both periods have the same setting, and a difference in the rise says nothing about the setting.
         */
        val changeKnown: Boolean,
        /** The lowest BG with insulin on board after the recent meals (mmol/L). NaN when there is none. */
        val lowestRecentBg: Double,
        /** A BG under [SEVERE_LOW_BG] with insulin on board after a recent meal. */
        val severeLow: Boolean,
        /** At least [MIN_MEALS_LOWER] recent meals and clearly more low area than in the reference. */
        val tooMuchLow: Boolean,
        /** A BG under [RECENT_LOW_BG] in the last [RECENT_LOW_HOURS] hours. */
        val recentLow: Boolean,
        /** The mean low area is not more than [RAISE_MARGIN] higher than in the reference. */
        val lowsNotWorse: Boolean,
        /** Enough meals, and the median rise is not at least [PEAK_GAIN] lower than in the reference. */
        val noGain: Boolean
    ) {
        val enoughForRaise: Boolean get() = recent.meals >= MIN_MEALS_RAISE && daysSinceChange >= MIN_DAYS
    }

    /**
     * [outcomes]: the low area and the lowest BG per meal, by the peak time of the meal. A meal without an outcome is not
     * used. [isRecent] and [isReference] choose the meals of each group. [changedAtMs]: when a slider was last changed, or null
     * when that is not known (then [firstUseMs], the first time the experiment gave something, counts as the start).
     */
    fun compute(
        meals: List<StoredMeal>,
        outcomes: Map<Long, LowBurden.Result>,
        isRecent: (StoredMeal) -> Boolean,
        isReference: (StoredMeal) -> Boolean,
        changedAtMs: Long?,
        firstUseMs: Long?,
        nowMs: Long
    ): Signals {
        val recentFrom = nowMs - RECENT_DAYS * MS_PER_DAY
        val since = maxOf(changedAtMs ?: firstUseMs ?: nowMs, recentFrom)
        val daysSinceChange = ((nowMs - since) / MS_PER_DAY).toInt()

        val usable = meals.filter { outcomes.containsKey(it.peakMs) }
        val recent = usable.filter { it.startMs >= since && isRecent(it) }
        val reference = usable.filter { it.startMs < since && it.startMs >= since - REFERENCE_DAYS * MS_PER_DAY && isReference(it) }

        val recentStats = stats(recent, outcomes)
        val referenceStats = stats(reference, outcomes)
        val referenceBurden = if (reference.size >= REFERENCE_MIN_MEALS) referenceStats.meanBurden else 0.0

        val severeLow = recent.any { (outcomes[it.peakMs]?.lowestBg ?: Double.NaN) < SEVERE_LOW_BG }
        val tooMuchLow = recent.size >= MIN_MEALS_LOWER &&
            recentStats.meanBurden >= referenceBurden + LOWER_MARGIN && recentStats.meanBurden >= LOWER_MIN_BURDEN
        val recentLow = recent.any {
            (outcomes[it.peakMs]?.lowestBg ?: Double.NaN) < RECENT_LOW_BG &&
                it.peakMs + OUTCOME_HOURS * MS_PER_HOUR >= nowMs - RECENT_LOW_HOURS * MS_PER_HOUR
        }
        val lowsNotWorse = recentStats.meanBurden <= referenceBurden + RAISE_MARGIN
        val changeKnown = changedAtMs != null && changedAtMs >= recentFrom
        val noGain = changeKnown && recent.size >= PEAK_MIN_MEALS && reference.size >= REFERENCE_MIN_MEALS &&
            recentStats.medianRise > referenceStats.medianRise - PEAK_GAIN
        val lowest = recent.mapNotNull { outcomes[it.peakMs]?.lowestBg?.takeIf { v -> !v.isNaN() } }.minOrNull() ?: Double.NaN

        return Signals(
            recentStats, referenceStats, daysSinceChange, since, changeKnown, lowest,
            severeLow, tooMuchLow, recentLow, lowsNotWorse, noGain
        )
    }

    private fun stats(meals: List<StoredMeal>, outcomes: Map<Long, LowBurden.Result>): AdvisorStats {
        if (meals.isEmpty()) return AdvisorStats(0, 0.0, 0.0)
        return AdvisorStats(
            meals = meals.size,
            meanBurden = meals.map { outcomes[it.peakMs]?.burden ?: 0.0 }.average(),
            medianRise = median(meals.map { it.rise }),
            lowMeals = meals.count { (outcomes[it.peakMs]?.burden ?: 0.0) > 0.0 },
            lowestBg = meals.mapNotNull { outcomes[it.peakMs]?.lowestBg?.takeIf { v -> !v.isNaN() } }.minOrNull() ?: Double.NaN
        )
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2.0
    }
}
