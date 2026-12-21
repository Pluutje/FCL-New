package app.aaps.plugins.aps.openAPSFCL.vnext

import kotlin.math.exp
import kotlin.math.ln

/**
 * BG dependent ISF with the sigmoid shape (19/12/2026). NOT YET USED FOR DOSING: pure maths, with the tests of Trio.
 *
 * WHY: the ISF is not the same at every BG. At a higher BG one unit lowers the BG less, at a lower BG it lowers it more.
 * FCLvNext uses one ISF for the whole BG range (with the circadian curve over the day on top of it), so a correction at a BG
 * of 8 is as small as one at 5.5. In the week of 12 to 19/12/2026 the BG of Ecko hung above target + 1.5 for about half of
 * the daytime, and card 8, which is meant for that, could not change it (see DayPlateau).
 *
 * WHICH SHAPE: AAPS and Trio have two. The logarithmic one, ISF = 1800 / (TDD x AF x ln(BG / divisor + 1)), is an absolute
 * ISF from the TDD: it replaces the user's own ISF and is not 1 at target. The sigmoid one adjusts the user's OWN ISF by how
 * far the BG is from target, is exactly neutral at target, and runs to a floor and a ceiling instead of on and on. For a full
 * closed loop the second one is the safer and the simpler: the own (circadian) ISF stays the base, and nothing changes at target.
 *
 * NO TDD (19/12/2026, the user): the Swift version multiplies the exponent by the ratio of the TDD of 24 hours to the average
 * of 14 days. In a loop without carb entries a higher TDD mostly means "ate more", not "more resistant", so that would read a
 * meal as resistance. [TDD_FACTOR] is therefore fixed at 1 and the curve depends on the distance to target alone. For the same
 * reason the autosens of AAPS stays off: without carb entries it reads every meal rise as resistance.
 *
 * THE FORMULA, the same as `DynamicISF.swift` of Trio (ported and checked against its unit tests, see SigmoidIsfTest):
 *
 *   bgDev     = BG - target                        (mmol/L)
 *   interval  = max - min
 *   fixOffset = ln((1 - min) / (max - 1))          makes the ratio exactly 1 at target, whatever the limits are
 *   exponent  = bgDev x AF x TDD_FACTOR + fixOffset
 *   ratio     = interval / (1 + e^-exponent) + min
 *   new ISF   = ISF / ratio
 *
 * So above target the ratio is above 1 and the ISF gets smaller (more insulin), below target the ratio is below 1 and the ISF
 * gets bigger (less insulin). AF = 0 gives a ratio of exactly 1 at every BG, so the slider at 0 is off; no separate switch.
 *
 * THE LIMITS are the main safety: they are the most the ISF can ever change. Trio uses the autosens limits of the user for
 * this and says not to go above 1.5 with the sigmoid; FCLvNext has no autosens, so [MIN_RATIO] and [MAX_RATIO] are its own.
 */
object SigmoidIsf {

    /** The ratio never goes below this: at most this much LESS insulin at a low BG (ISF x 1/0.70 = 1.43 times as big). */
    const val MIN_RATIO = 0.70

    /** The ratio never goes above this: at most this much MORE insulin at a high BG. Trio advises at most 1.5 for the sigmoid. */
    const val MAX_RATIO = 1.20

    /** Fixed at 1: see the kdoc. The parameter stays so the tests of Trio, which do use a TDD ratio, can be run. */
    const val TDD_FACTOR = 1.0

    /**
     * The two nudges of the Swift version, kept so the port gives the same numbers. With a floor of exactly 1 the offset has no
     * finite answer (the curve would be flat at 1 and the card would do nothing); with a ceiling of exactly 1 the offset divides
     * by zero. Both are reachable, so both are nudged by 0.01.
     */
    const val NUDGE = 0.01

    /**
     * Sensitivity ratio (clamped between [minRatio] and [maxRatio]). [bgMmol] and [targetMmol] in mmol/L, [adjustmentFactor] 0
     * (off, ratio 1) and up. A ratio above 1 means a smaller ISF, so more insulin.
     */
    fun ratio(
        bgMmol: Double,
        targetMmol: Double,
        adjustmentFactor: Double,
        minRatio: Double = MIN_RATIO,
        maxRatio: Double = MAX_RATIO,
        tddFactor: Double = TDD_FACTOR
    ): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite() || !adjustmentFactor.isFinite()) return 1.0
        val lo = minOf(minRatio, maxRatio)
        val hi = maxOf(minRatio, maxRatio)
        if (hi <= lo || hi < 1.0 || lo > 1.0) return 1.0
        val floor = if (lo == 1.0) lo - NUDGE else lo
        val ceilingMinusOne = if (hi == 1.0) hi + NUDGE - 1.0 else hi - 1.0
        val interval = hi - floor
        val fixOffset = ln((1.0 - floor) / ceilingMinusOne)
        val exponent = (bgMmol - targetMmol) * adjustmentFactor.coerceAtLeast(0.0) * tddFactor + fixOffset
        val raw = interval / (1.0 + exp(-exponent)) + floor
        return raw.coerceIn(lo, hi)
    }

    /** The ISF to use (mmol/L per U): the own (circadian) ISF divided by the ratio. 0 or less gives the ISF unchanged. */
    fun adjustedIsf(
        isfMmol: Double,
        bgMmol: Double,
        targetMmol: Double,
        adjustmentFactor: Double,
        minRatio: Double = MIN_RATIO,
        maxRatio: Double = MAX_RATIO
    ): Double {
        if (!isfMmol.isFinite() || isfMmol <= 0.0) return isfMmol
        val r = ratio(bgMmol, targetMmol, adjustmentFactor, minRatio, maxRatio)
        return if (r > 0.0) isfMmol / r else isfMmol
    }
}
