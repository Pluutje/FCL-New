package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Hold back the "the meal has turned" cuts while the BG is still climbing hard (20/12/2026, the user).
 *
 * WHY: on 20/12 the evening meal ran from 4.3 at 18:52 to 14.2 at 20:07. At 19:17 the BG was 10.6 and rising at
 * 10.85 mmol/L per hour, and in that very cycle the curve fit set curveConfirmtOmslag: the second derivative had
 * turned negative (-80 against a reference of 3.0, r2 0.994), because the rise had eased from 10.85 to 10.25. The
 * algorithm asked 5.06 U in that cycle and 0.41 U went in. Easing off from 10.9 mmol/L per hour is still a ferocious
 * rise, not a peak, and the BG went on to climb four more points.
 *
 * WHAT: a weight 0 to 1 that says how little the turn should count. It is built from two smooth parts and has no
 * hard step:
 *  - how fast the BG still rises, see [SLOPE_FROM] and [SLOPE_TO]
 *  - how far above target it is, see [DELTA_FROM] and [DELTA_TO]
 *
 * [keep] is what is left of the turn, so the caller multiplies the turn depth by it. At a slope of 10.85 and 5.7
 * above target that is 0, so none of the three cuts that the turn drives acts in that cycle: the floor under the
 * late-commit decay, the direct cut and the cap.
 *
 * The turn itself is NOT touched. curveConfirmtOmslag keeps its own meaning everywhere else (it is read in about
 * fifteen places); only how DEEP the turn counts is scaled here, at the one point where that depth is built.
 *
 * At a real peak the slope is low or falling, so the weight is 0 there and nothing changes. Between [SLOPE_FROM]
 * and [SLOPE_TO] it fades, so a meal that genuinely slows down keeps its turn.
 *
 * OFF BY DEFAULT (20/12/2026), because the week it was built on does not carry it. Counted over the 2000 cycles of
 * 13 to 20/12 for Ecko: the turn was confirmed in 445 cycles, and this release would act in 37 of them, 9 of those
 * fully. In only 13 of those 37 was the BG higher an hour later, median -1.3 mmol. So the turn was right about twice
 * as often as it was wrong, and letting it go would add insulin where the BG was already coming down.
 *
 * Worse for the idea itself: the slope, which this whole object is built on, does not separate the two cases at all.
 * With a slope of 4 to 7 the BG went on rising in 8 of 24 cycles, with a slope of 7 or more in 5 of 13 - 33 against
 * 38 percent, with a median fall of 1.5 and 1.3 mmol. The one case this was built for (20/12 19:17, turn confirmed at
 * a slope of 10.85 while the BG climbed on from 10.6 to 14.2) was real, but it is one of 37.
 *
 * A BG band of 11 to 13 did look different (the BG rose on in 9 of 14), but with 14 samples that says nothing: the
 * interval on it runs from about 39 to 84 percent, and the bands line up with the meal phase anyway - above 13 the BG
 * is near its peak almost by definition, so the turn being right there is no finding.
 *
 * Kept, with the switch, so the measurement is not lost and the idea is not rebuilt from scratch. To look at it again,
 * start with a count on more weeks and on a signal other than the slope.
 */
object SteepRiseRelease {

    /** Slope (mmol/L per hour) where the turn starts to count less, and where it counts for nothing at all. */
    const val SLOPE_FROM = 4.0
    const val SLOPE_TO = 8.0

    /** How far above target (mmol/L) the release starts, and where it is full. */
    const val DELTA_FROM = 2.0
    const val DELTA_TO = 4.0

    /**
     * Scale (0 to 1) on the whole release. 1.0 is the card as described above, 0.0 switches it off completely, so the
     * turn keeps its full depth and the code behaves exactly as it did before 20/12/2026. A var so a simulation run can
     * replay the same day with and without it, see "sim:steep_release" in FclSimDriver. Not a user setting.
     */
    @Volatile
    var strength: Double = DEFAULT_STRENGTH

    const val DEFAULT_STRENGTH = 0.0

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** 0 to 1: how much of the turn is released because the BG is still climbing hard and is well above target. */
    fun weight(slopePerHour: Double, bgAboveTarget: Double): Double {
        if (!slopePerHour.isFinite() || !bgAboveTarget.isFinite()) return 0.0
        val slopePart = smooth01((slopePerHour - SLOPE_FROM) / (SLOPE_TO - SLOPE_FROM))
        val deltaPart = smooth01((bgAboveTarget - DELTA_FROM) / (DELTA_TO - DELTA_FROM))
        val scale = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        return (slopePart * deltaPart * scale).coerceIn(0.0, 1.0)
    }

    /** What is left of the turn: 1 keeps it whole, 0 drops it. The caller multiplies the turn depth by this. */
    fun keep(slopePerHour: Double, bgAboveTarget: Double): Double = 1.0 - weight(slopePerHour, bgAboveTarget)
}
