package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * ISF factor for the "how many mmol does the active insulin (IOB) still cover" calculation.
 *
 * At a high BG one unit of insulin lowers the BG less than the profile ISF says (AutoISF and DynISF
 * model this too). Measured in the logs: "BG - IOB x ISF" predicts the BG 3 hours later about 8 to 11 mmol
 * too low. The factor is 1.0 at target and goes down to about 0.5 far above target.
 *
 * Only used where the cover (IOB x ISF / (BG - target)) is calculated: the commit cover brake,
 * plateau hold and the IOB ceiling at an override. The peak IOB brake still uses the IOB ratio.
 *
 * The fixed curve below is the only curve the algorithm uses. (The Analyser cards that measured the factor per BG class
 * were removed on 8/11/2026: the measured value is a net value and cannot be used as cover.)
 */
object CoverIsf {

    /** Points of the curve: (mmol above target, factor). */
    // 07/11/2026 (de gebruiker): insulinegevoeligheid daalt verder bij nog hogere BG. De curve stopte bij
    // 0,50 vanaf 7 mmol/L boven target. Twee punten erbij (nog steeds glijdend): 0,42 bij 10 en 0,36 bij 13.
    // De gemeten waarde in de Analyser is netto (koolhydraten en eigen dosis zitten erin) en is dus
    // alleen een richting, niet de vorm van de curve.
    private val CURVE_X = doubleArrayOf(0.0, 1.5, 3.0, 4.5, 7.0, 10.0, 13.0)
    private val CURVE_Y = doubleArrayOf(1.0, 0.85, 0.67, 0.58, 0.50, 0.42, 0.36)

    /**
     * Extra scale on the whole curve. 1.0 in the app. Only the simulation changes it (12/12/2026), to test whether the
     * cover is too high: in the logs the BG falls much less than IOB activity x ISF says. Below 1.0 the cover is smaller,
     * so the cover brakes start later.
     */
    @Volatile
    internal var scale: Double = 1.0

    /** Factor on the profile ISF for the cover calculation. 1.0 at or below target (times [scale]). */
    fun factor(bgMmol: Double, targetMmol: Double): Double = factorAbove(bgMmol - targetMmol)

    /** Same as [factor], but with the distance above target already known. */
    fun factorAbove(mmolAboveTarget: Double): Double = curve(mmolAboveTarget) * scale

    private fun curve(mmolAboveTarget: Double): Double {
        val x = mmolAboveTarget
        if (x <= CURVE_X.first()) return CURVE_Y.first()
        if (x >= CURVE_X.last()) return CURVE_Y.last()
        for (i in 1 until CURVE_X.size) {
            if (x <= CURVE_X[i]) {
                val t = (x - CURVE_X[i - 1]) / (CURVE_X[i] - CURVE_X[i - 1])
                return CURVE_Y[i - 1] + t * (CURVE_Y[i] - CURVE_Y[i - 1])
            }
        }
        return CURVE_Y.last()
    }

    // ── Peak IOB brake (19/12/2026) ────────────────────

    /**
     * How much of the cover curve counts for the peak IOB brake. The brake works on the IOB ratio (IOB / max IOB), which does
     * not look at the BG at all, so at a high BG it believes the insulin on board covers more than [factor] says it does.
     * Measured over a week: when the BG was high and flat by day, the brake cut the dose to zero in 7 percent of the cycles for
     * Ecko (10.5 U) and 42 percent for Rick (57.6 U), with a median BG of 10.4 and 9.9. The curve says 0.56 and 0.58 there, so
     * the brake works with about 75 percent more cover than the rest of the code assumes.
     *
     * OFF by default (19/12/2026, the user). This brake sits closer to a real risk than the others: after the cycles where it
     * cut, a BG below 3.9 still followed within four hours in 29 percent (Ecko) and 20 percent (Rick) of the cases, against 3
     * percent for the other brakes. The week runs gave no gain for Ecko (time in range 85.7, 83.5 and 85.1 at blend 0, 0.5 and
     * 1.0, which is noise) and for Rick a monotone gain on the high side with a monotone cost on the low side (below 3.9 from
     * 0.79 to 1.17 to 1.57 percent, below 3.0 from 0.02 to 0.05 to 0.21). Rick is the one with the hypos, so the brake stays
     * as it was until those are understood. At 0 the scale is 1.0 and nothing changes anywhere. A var so the simulation can
     * still try 0.5 (half the curve) and 1.0 (the whole curve).
     */
    @Volatile
    var brakeBlend: Double = DEFAULT_BRAKE_BLEND

    const val DEFAULT_BRAKE_BLEND = 0.0

    /**
     * Scale (0 to 1) on the IOB ratio of the peak IOB brake: 1 - blend x (1 - [factor]). 1.0 at or below target, and 1.0 when
     * the blend is 0 (then nothing changes). A smaller scale means a lower IOB ratio, so the brake starts later.
     */
    fun brakeIobScale(bgMmol: Double, targetMmol: Double): Double {
        if (!bgMmol.isFinite() || !targetMmol.isFinite()) return 1.0
        val blend = brakeBlend.coerceIn(0.0, 1.0)
        if (blend <= 0.0) return 1.0
        return (1.0 - blend * (1.0 - factor(bgMmol, targetMmol))).coerceIn(0.0, 1.0)
    }

    // ── Commit cover brake (used by FCLvNext) ──────────

    /** From this cover (x) the brake starts. */
    private const val COMMIT_COVER_START = 3.0

    /** Length of the ramp: at START + RAMP the commit is cut the most. */
    private const val COMMIT_COVER_RAMP = 5.0

    /** Largest cut of the commit (0.5 = down to 50%). */
    private const val COMMIT_COVER_MAX_CUT = 0.50

    /** Lower limit of the BG above target in the cover calculation (mmol/L). */
    private const val COMMIT_COVER_MIN_NEED_MMOL = 0.5

    /** How many times the IOB covers the BG above target: IOB x ISF x factor / (BG above target). */
    fun commitCoverRatio(iob: Double, isf: Double, factor: Double, mmolAboveTarget: Double): Double =
        iob * isf * factor / mmolAboveTarget.coerceAtLeast(COMMIT_COVER_MIN_NEED_MMOL)

    /** Multiplier (0.5 to 1.0) on the commit for a given cover ratio. */
    fun commitBrake(coverRatio: Double): Double {
        val x = ((coverRatio - COMMIT_COVER_START) / COMMIT_COVER_RAMP).coerceIn(0.0, 1.0)
        return 1.0 - COMMIT_COVER_MAX_CUT * (x * x * (3.0 - 2.0 * x))
    }
}
