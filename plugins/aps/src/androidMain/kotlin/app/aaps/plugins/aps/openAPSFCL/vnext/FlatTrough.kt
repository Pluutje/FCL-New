package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * The flat trough: a second way to see that the previous rise is over (19/12/2026, the user).
 *
 * WHY: the trough for a new meal needed the BG to come down at least
 * NIEUWE_MAALTIJD_DECLINE_MIN_DROP (1.0 mmol) below its local top. On 19/12 the morning rise after
 * a near low was read as a meal and got 3.55 U in twenty minutes. The BG then did not come down. It
 * stood still between 6.7 and 7.2 for 66 minutes, because that insulin held it there. The local top
 * was 6.8 and the lowest point 6.7, so the drop was 0.1 mmol and the trough could never be
 * confirmed. The croissant at 10:00 landed on a meal clock that was already 94 minutes old, so the
 * commit decay and the anchor caps treated a fresh meal as an old one: of the 37.9 U asked, 14.2 U
 * was cut by COMMIT_DECAY_ANCHOR_CAPS alone and the BG went to 16.0.
 *
 * WHAT: a long flat stretch with the IOB on its way out is a trough too. The weight is 0 to 1 and
 * is built from three parts, all gradual, so there is no new hard gate:
 *  - how long the BG has not been rising, see [notRisingWeight] and [timeWeight]
 *  - how far the IOB has come down from its top in that stretch, see [iobDropWeight]
 *  - how little the BG moved over the whole stretch, see [netWeight]
 *  - how close to target the stretch lay, see [levelWeight]
 *
 * The last two are latched together in [nextStretchGate].
 *
 * The third part came from the week runs of 19/12/2026: with only the first two the card read a slow
 * steady climb as flat, because every single five-minute slope stays small. It fired 29 to 40 times a
 * week for Rick, most of them in the middle of a rise that was still running, and in two of the three
 * insulin worlds that made his time in range worse. See [NET_FULL] for the cases.
 *
 * The caller keeps the highest [iobDropWeight] of the stretch and feeds that to [weight]. It has to
 * be kept, not read fresh: the first dose of the new meal puts the IOB straight back up, so a fresh
 * reading would say "not a trough" at the one moment the trough is needed. On 19/12 the IOB ratio
 * went 0.13 at 09:48 and 0.27 at 10:02, which would have thrown the whole trough away.
 *
 * The flat minutes are KEPT when a new rise starts, because that is the moment they are used. A
 * rise that keeps going burns them at [BURN_RATE] of the speed they were built, so the credit fades
 * over the rise instead of ending on a fixed window.
 *
 * On the 19/12 morning this gives a trough weight of 1.00 at 09:52 and 09:57 and 0.99 at 10:02,
 * which with NewMealReset.weight comes out as a reset of 0.62 and 0.96 at the front of the meal.
 * From 10:07 the IOB ceiling in NewMealReset (iobRatio 0.52 over its 0.50 limit) ends it by itself.
 *
 * The old falling trough is untouched and still counts as a full trough. This only adds a route
 * where there was none, so a stretch that already confirmed the old way behaves exactly as before.
 */
object FlatTrough {

    /** Fast slope (mmol/L per hour) up to which the BG counts as not rising, and where it counts as rising. */
    const val SLOPE_FULL = 0.5
    const val SLOPE_ZERO = 2.0

    /** Flat minutes where the time part starts to count, and where it counts fully. */
    const val MINUTES_FROM = 25.0
    const val MINUTES_TO = 55.0

    /** Cap on the flat minutes, so a very long flat stretch cannot build an endless credit. */
    const val MAX_MINUTES = 90.0

    /** Share of the build speed at which a real rise burns the flat minutes again. */
    const val BURN_RATE = 0.5

    /** Share of the IOB top that must be gone before the drop counts, and where it counts fully. */
    const val IOB_DROP_FROM = 0.20
    const val IOB_DROP_TO = 0.50

    /** IOB ratio top below which the stretch was not held flat by insulin, so the drop says little. */
    const val IOB_PEAK_MIN = 0.10

    /**
     * Net move (mmol/L) over the whole stretch up to which it still counts as flat, and where it counts
     * for nothing. Added 19/12/2026 after the week runs: without this the card read a slow steady climb
     * as flat, because every single five-minute slope stays under [SLOPE_ZERO]. Rick 12/12 09:11 to
     * 10:06 ran from 8.6 to 11.2 with a weight of 1.00 the whole way, and Ecko 15/12 12:52 from 7.2 to
     * 10.6 with 0.99. Those are rises that were still going, where the meal clock was right to hold the
     * dose back. The 19/12 morning moved 6.8 to 7.2, net 0.4, and keeps its full weight.
     */
    const val NET_FULL = 0.5
    const val NET_ZERO = 1.5

    /**
     * How far above target (mmol/L) a flat stretch still counts fully, and where it counts for nothing.
     * Added 19/12/2026 after the second week runs: with the net gate alone the card still fired hard on
     * stretches that lay flat but HIGH, which is a rise the insulin lost rather than a finished meal.
     * Rick 12/12 16:06 sat between 14.1 and 14.3 for 80 minutes with weight 1.00, and 14/12 00:56
     * between 12.3 and 12.5 with 0.97. Those lifted the commit caps and brought his readings below 3.9
     * from 1.45 to 1.92 percent. More insulin on a hanging high BG is the day plateau card, where it
     * can be bounded on purpose. A flat stretch near target means the carbs are done; the same stretch
     * far above target means they are not.
     */
    const val LEVEL_FULL = 3.0
    const val LEVEL_ZERO = 6.0

    /**
     * Scale (0 to 1) on the whole trough weight. 1.0 is the card as described above, 0.0 switches the
     * flat route off completely so only the old falling trough is left. A var so the simulation can
     * run the week with and without it, see "sim:flat_trough" in FclSimDriver. Not a user setting:
     * the dosing itself is already gradual, this is only there to measure the card against the week.
     */
    @Volatile
    var strength: Double = DEFAULT_STRENGTH

    const val DEFAULT_STRENGTH = 1.0

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private fun lerp(current: Double, target: Double, weight: Double): Double =
        current + (target - current) * weight.coerceIn(0.0, 1.0)

    /** 0 to 1: how much this cycle counts as not rising. 1 below [SLOPE_FULL], 0 above [SLOPE_ZERO]. */
    fun notRisingWeight(recentSlope: Double): Double {
        if (!recentSlope.isFinite()) return 0.0
        return 1.0 - smooth01((recentSlope - SLOPE_FULL) / (SLOPE_ZERO - SLOPE_FULL))
    }

    /**
     * The flat-minutes counter after this cycle. A flat cycle adds its minutes, a rising cycle takes
     * away [BURN_RATE] of them. Never below 0 and never above [MAX_MINUTES].
     */
    fun nextMinutes(flatMinutes: Double, recentSlope: Double, elapsedMinutes: Double): Double {
        if (!flatMinutes.isFinite() || !elapsedMinutes.isFinite()) return 0.0
        val minutes = elapsedMinutes.coerceIn(0.0, 15.0)
        val notRising = notRisingWeight(recentSlope)
        val added = minutes * notRising
        val burnt = minutes * (1.0 - notRising) * BURN_RATE
        return (flatMinutes + added - burnt).coerceIn(0.0, MAX_MINUTES)
    }

    /** 0 to 1: how much the length of the flat stretch counts. */
    fun timeWeight(flatMinutes: Double): Double {
        if (!flatMinutes.isFinite()) return 0.0
        return smooth01((flatMinutes - MINUTES_FROM) / (MINUTES_TO - MINUTES_FROM))
    }

    /**
     * 0 to 1: how much of the IOB top is gone. [iobRatioPeak] is the highest IOB ratio seen in this
     * flat stretch, [iobRatioNow] the one of this cycle. A top that was never meaningful gives 0.
     * The caller keeps the highest value this returns over the stretch, see the kdoc of the object.
     */
    fun iobDropWeight(iobRatioPeak: Double, iobRatioNow: Double): Double {
        if (!iobRatioPeak.isFinite() || !iobRatioNow.isFinite() || iobRatioPeak <= 0.0) return 0.0
        val gone = 1.0 - (iobRatioNow / iobRatioPeak)
        val dropScore = smooth01((gone - IOB_DROP_FROM) / (IOB_DROP_TO - IOB_DROP_FROM))
        val peakRoom = smooth01(iobRatioPeak / IOB_PEAK_MIN)
        return (dropScore * peakRoom).coerceIn(0.0, 1.0)
    }

    /**
     * 0 to 1: how much the net move of the stretch still counts as flat. [netMmol] is the BG now minus
     * the BG at the start of the stretch. A fall counts fully: a BG that came down is a trough anyway.
     */
    fun netWeight(netMmol: Double): Double {
        if (!netMmol.isFinite()) return 0.0
        return 1.0 - smooth01((netMmol - NET_FULL) / (NET_ZERO - NET_FULL))
    }

    /**
     * 0 to 1: how much the level of the stretch still counts as a finished meal. [bgAboveTarget] is the
     * BG now minus the target. At or below target it counts fully, see [LEVEL_FULL] for why.
     */
    fun levelWeight(bgAboveTarget: Double): Double {
        if (!bgAboveTarget.isFinite()) return 0.0
        return 1.0 - smooth01((bgAboveTarget - LEVEL_FULL) / (LEVEL_ZERO - LEVEL_FULL))
    }

    /**
     * The gate of the stretch after this cycle: [netWeight] times [levelWeight], latched. While the BG
     * is flat the gate follows those two; once a new rise starts it freezes at its last flat value,
     * because what that new rise does is not what this gate is about. Without the freeze the gate would
     * kill the reset in the very cycles it is meant for: on 19/12 the BG was 8.1 at 09:57, net 1.3 from
     * the start of the stretch, which reads as a drift while it was the croissant taking off.
     */
    fun nextStretchGate(
        currentGate: Double,
        netMmol: Double,
        bgAboveTarget: Double,
        recentSlope: Double
    ): Double {
        if (!currentGate.isFinite()) return 0.0
        val target = netWeight(netMmol) * levelWeight(bgAboveTarget)
        return lerp(currentGate, target, notRisingWeight(recentSlope)).coerceIn(0.0, 1.0)
    }

    /**
     * 0 to 1: how much of a trough this flat stretch is. [iobDropBest] is the highest [iobDropWeight] of
     * the stretch, [stretchGate] the gate of [nextStretchGate]. All the parts must be there.
     */
    fun weight(flatMinutes: Double, iobDropBest: Double, stretchGate: Double): Double {
        if (!iobDropBest.isFinite() || !stretchGate.isFinite()) return 0.0
        val scale = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        return (timeWeight(flatMinutes) * iobDropBest * stretchGate.coerceIn(0.0, 1.0) * scale)
            .coerceIn(0.0, 1.0)
    }
}
