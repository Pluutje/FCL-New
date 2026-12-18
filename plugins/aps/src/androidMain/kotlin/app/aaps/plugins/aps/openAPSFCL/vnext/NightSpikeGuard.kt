package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Factor from [MIN_FACTOR] to 1 for the dose of a meal commit at night when the BG curve is not smooth.
 *
 * Night of 17/12/2026: two short spikes (7.8 to 9.6 and 6.6 to 8.4) with a low `consistency` (0.44 to 0.55).
 * Each spike went back within 45 minutes. Most likely this was a sensor error. The commits gave about
 * 4.7 U in two hours and a low BG of 3.3 followed. A real meal gives a smooth curve, with `consistency`
 * of 0.7 or more.
 *
 * The factor falls smoothly when the consistency falls from [CONSISTENCY_FULL] to [CONSISTENCY_LOW].
 * It works only at night: it is scaled with the night fraction (0 by day, 1 at night, smooth at the change).
 * There is no on/off step. Pure function, easy to test.
 */
object NightSpikeGuard {

    const val CONSISTENCY_LOW = 0.45
    const val CONSISTENCY_FULL = 0.70
    const val MIN_FACTOR = 0.2

    /**
     * @param consistency the curve consistency, 0 to 1
     * @param nightFraction 0 by day, 1 at night
     * @return factor for the commit dose, from [MIN_FACTOR] to 1
     */
    fun factor(consistency: Double, nightFraction: Double): Double {
        val doubt = 1.0 - smooth01((consistency - CONSISTENCY_LOW) / (CONSISTENCY_FULL - CONSISTENCY_LOW))
        val night = nightFraction.coerceIn(0.0, 1.0)
        return 1.0 - night * doubt * (1.0 - MIN_FACTOR)
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
