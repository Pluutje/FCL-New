package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

/**
 * Does more insulin in the first 30 minutes of a meal give a better result? Pure calculation on the stored meals.
 *
 * Meals are not equal: a big meal gets more insulin early because it needs more. So the meals are first split by
 * size (the insulin of the first 2 hours: the small half and the big half). Inside each half the meals are split by the
 * share of that insulin that came in the first 30 minutes. Only these groups are compared, so the size of the meal
 * does not make a false link. It only measures. It does not change any dose.
 */
object MealTimingRelation {

    /** A meal needs at least this rise (mmol/L) and this insulin in the first 2 hours (U) to count. */
    const val MIN_RISE_MMOL = 2.5
    const val MIN_INSULIN_U = 2.0

    /** Fewer counted meals than this: no comparison. */
    const val MIN_MEALS = 16

    /** Each group of a comparison needs at least this many meals. */
    const val MIN_GROUP = 6

    /** The early group is clearly better when the peak is this much lower (mmol/L) and the hang this much shorter (min). */
    const val CLEAR_PEAK_DIFF = 0.5
    const val CLEAR_HANG_DIFF_MIN = 15.0

    /** A BG below this counts as a low (mmol/L). */
    const val LOW_MMOL = 3.9

    data class Group(
        val meals: Int,
        /** Mean rise from the start to the peak (mmol/L). */
        val meanRise: Double,
        /** Mean minutes above target + 1.5 in the 3 hours after the peak. */
        val meanHangMin: Double,
        /** Share (0..1) of the meals with a BG below [LOW_MMOL] in the 4 hours after the peak. */
        val lowShare: Double,
        /** Mean share (0..1) of the first-2-hours insulin that came in the first 30 minutes. */
        val meanShare30: Double
    )

    data class Band(
        val big: Boolean,
        val early: Group,
        val late: Group,
        /** Early group lower in peak and hang by the clear limits, and not more often low. */
        val earlyClearlyBetter: Boolean
    )

    data class Result(val counted: Int, val bands: List<Band>)

    private fun groupOf(meals: List<StoredMeal>): Group = Group(
        meals = meals.size,
        meanRise = meals.map { it.rise }.average(),
        meanHangMin = meals.map { it.hangMin.toDouble() }.average(),
        lowShare = meals.count { it.lowAfter < LOW_MMOL }.toDouble() / meals.size,
        meanShare30 = meals.map { it.share30 }.average()
    )

    /** The comparison, or null when there are too few meals. */
    fun compare(all: List<StoredMeal>): Result? {
        val meals = all.filter { it.rise >= MIN_RISE_MMOL && it.u120 >= MIN_INSULIN_U && !it.share30.isNaN() }
        if (meals.size < MIN_MEALS) return null
        val bySize = meals.sortedBy { it.u120 }
        val half = bySize.size / 2
        val bands = listOf(false to bySize.take(half), true to bySize.drop(half)).mapNotNull { (big, part) ->
            val byShare = part.sortedBy { it.share30 }
            val cut = byShare.size / 2
            val late = byShare.take(cut)
            val early = byShare.drop(cut)
            if (early.size < MIN_GROUP || late.size < MIN_GROUP) return@mapNotNull null
            val e = groupOf(early)
            val l = groupOf(late)
            val better = l.meanRise - e.meanRise >= CLEAR_PEAK_DIFF &&
                l.meanHangMin - e.meanHangMin >= CLEAR_HANG_DIFF_MIN &&
                e.lowShare <= l.lowShare + 0.05
            Band(big, e, l, better)
        }
        return Result(meals.size, bands)
    }
}
