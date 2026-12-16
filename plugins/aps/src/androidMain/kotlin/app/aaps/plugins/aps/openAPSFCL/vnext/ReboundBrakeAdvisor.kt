package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Advice for the slider of experiment 6 "Rem na een lage BG" (`Experiment.REBOUND_BRAKE`, 15/12/2026).
 *
 * The brake holds back insulin in the first hour after a low BG. The goal is no second low after the first one, without a long
 * high BG afterwards. The advisor looks at the low episodes ([LowEpisodes]) since the last change of the slider (at most
 * [RECENT_DAYS] days) and compares them with the [REFERENCE_DAYS] days before that change.
 *
 * Two sides, and they are not equal. A second low is dangerous, a high BG is not. So:
 *  - More brake (raise the slider) is advised fast: one second low under [SEVERE_LOW_BG], or at least [MIN_EPISODES_MORE] episodes
 *    with at least [MIN_SECOND_LOWS] second lows and a second-low rate at least [RATE_MARGIN] higher than in the reference
 *    (or at least [RATE_FIXED] when the reference has too few episodes).
 *  - Less brake (lower the slider) is advised slowly: at least [MIN_EPISODES_LESS] episodes, no second low, no low under
 *    [RECENT_LOW_BG] in the last [RECENT_LOW_HOURS] hours, and at least [OVERSHOOT_SHARE] of the episodes with an overshoot
 *    (more than [OVERSHOOT_MIN] minutes above 10 mmol/L after the low). No second low alone is not a reason: it can mean that
 *    the brake works.
 *  - At the maximum of the slider: talk to the developer. Else keep.
 *
 * The advisor never changes the slider. It cannot see if the brake was the cause, so read the advice as a hint.
 */
object ReboundBrakeAdvisor {

    const val RECENT_DAYS = 14
    const val REFERENCE_DAYS = 42
    const val MIN_DAYS = 3
    const val MIN_EPISODES_MORE = 4
    const val MIN_SECOND_LOWS = 2
    const val MIN_EPISODES_LESS = 4
    const val REFERENCE_MIN_EPISODES = 6
    const val SEVERE_LOW_BG = 3.0
    const val RECENT_LOW_BG = 3.5
    const val RECENT_LOW_HOURS = 48
    const val RATE_MARGIN = 0.15
    const val RATE_FIXED = 0.35

    /** An episode with more minutes than this above 10 mmol/L is an "overshoot" (the BG went too high after the low). */
    const val OVERSHOOT_MIN = 60.0

    /** Less brake: at least this part of the recent episodes must be an overshoot. */
    const val OVERSHOOT_SHARE = 0.5

    private const val MS_PER_DAY = 24L * 60 * 60 * 1000
    private const val MS_PER_HOUR = 60L * 60 * 1000

    /** The numbers of one period. Only episodes with a measured outcome are counted. */
    data class Stats(
        val episodes: Int,
        val secondLows: Int,
        /** Episodes with more than [OVERSHOOT_MIN] minutes above 10 mmol/L in the 4 hours after the low. */
        val overshoots: Int,
        val meanMinutesHigh: Double,
        val meanMaxBg: Double,
        val lowestBg: Double
    ) {
        val secondLowRate: Double get() = if (episodes == 0) 0.0 else secondLows.toDouble() / episodes
    }

    data class Signals(
        val recent: Stats,
        val reference: Stats,
        val daysSinceChange: Int,
        val sinceMs: Long,
        val changeKnown: Boolean,
        /** A second low under [SEVERE_LOW_BG] in the recent period. */
        val severeSecondLow: Boolean,
        /** The lowest BG of a second low in the recent period. NaN when there is none. */
        val lowestSecondLowBg: Double,
        /** A low under [RECENT_LOW_BG] that ended in the last [RECENT_LOW_HOURS] hours. */
        val recentLow: Boolean
    )

    sealed class Advice {
        /** The slider is off. */
        object Off : Advice()
        data class NotEnoughData(val signals: Signals) : Advice()
        data class Keep(val signals: Signals) : Advice()
        data class MoreBrake(val toPercent: Int, val signals: Signals) : Advice()
        data class LessBrake(val toPercent: Int, val signals: Signals) : Advice()
        /** More brake is needed, but the slider is at its maximum. Talk to the developer. */
        data class AtMaximum(val maxPercent: Int, val signals: Signals) : Advice()
    }

    fun signals(episodes: List<LowEpisodes.Episode>, changedAtMs: Long?, nowMs: Long): Signals {
        val recentFrom = nowMs - RECENT_DAYS * MS_PER_DAY
        val since = maxOf(changedAtMs ?: recentFrom, recentFrom)
        val daysSinceChange = ((nowMs - since) / MS_PER_DAY).toInt()
        val recent = episodes.filter { it.complete && it.startMs >= since }
        val reference = episodes.filter { it.complete && it.startMs < since && it.startMs >= since - REFERENCE_DAYS * MS_PER_DAY }
        val lowestSecond = recent.filter { it.secondLow }.minOfOrNull { it.secondLowestBg } ?: Double.NaN
        val severe = !lowestSecond.isNaN() && lowestSecond < SEVERE_LOW_BG
        val recentLow = episodes.any { it.lowestBg < RECENT_LOW_BG && it.endMs >= nowMs - RECENT_LOW_HOURS * MS_PER_HOUR }
        return Signals(
            stats(recent), stats(reference), daysSinceChange, since,
            changeKnown = changedAtMs != null && changedAtMs >= recentFrom, severe, lowestSecond, recentLow
        )
    }

    fun evaluate(episodes: List<LowEpisodes.Episode>, brake: AdvisorKnob, changedAtMs: Long?, nowMs: Long): Advice {
        if (brake.percent <= 0) return Advice.Off
        val s = signals(episodes, changedAtMs, nowMs)

        val referenceRate = if (s.reference.episodes >= REFERENCE_MIN_EPISODES) s.reference.secondLowRate + RATE_MARGIN else RATE_FIXED
        val rateMore = s.recent.episodes >= MIN_EPISODES_MORE && s.recent.secondLows >= MIN_SECOND_LOWS &&
            s.recent.secondLowRate >= referenceRate && s.daysSinceChange >= MIN_DAYS
        if (s.severeSecondLow || rateMore) {
            return if (brake.canRaise) Advice.MoreBrake(brake.percent + brake.stepPercent, s)
            else Advice.AtMaximum(brake.maxPercent, s)
        }

        val lessPossible = s.recent.episodes >= MIN_EPISODES_LESS && s.recent.secondLows == 0 && !s.recentLow &&
            s.recent.overshoots >= s.recent.episodes * OVERSHOOT_SHARE
        if (lessPossible && brake.canLower) return Advice.LessBrake(brake.percent - brake.stepPercent, s)

        if (s.recent.episodes < MIN_EPISODES_MORE) return Advice.NotEnoughData(s)
        return Advice.Keep(s)
    }

    private fun stats(list: List<LowEpisodes.Episode>): Stats {
        if (list.isEmpty()) return Stats(0, 0, 0, 0.0, Double.NaN, Double.NaN)
        val maxes = list.map { it.maxBg }.filter { !it.isNaN() }
        return Stats(
            episodes = list.size,
            secondLows = list.count { it.secondLow },
            overshoots = list.count { it.minutesHigh > OVERSHOOT_MIN },
            meanMinutesHigh = list.map { it.minutesHigh }.average(),
            meanMaxBg = if (maxes.isEmpty()) Double.NaN else maxes.average(),
            lowestBg = list.minOf { it.lowestBg }
        )
    }
}
