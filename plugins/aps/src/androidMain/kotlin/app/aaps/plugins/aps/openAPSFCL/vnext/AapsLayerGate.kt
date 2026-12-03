package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Weight for the AAPS layer (the oref SMB and high temp basal that run after FCL).
 *
 * The AAPS layer is meant to correct a BG that is really above target. At or just above target it gave
 * SMBs of up to 1.5 U on a sensor jump or after a low, while FCL itself held back. So the insulin
 * request of this layer is multiplied by a weight: 0 at target (and just above), full at
 * [FULL_MMOL] above target. The weight rises smoothly, there is no step.
 * The weight is never above 1, so the set AAPS multiplier is never exceeded.
 */
object AapsLayerGate {

    /** Up to this distance above target the AAPS layer gives nothing (mmol/L). */
    const val START_MMOL = 0.5

    /** From this distance above target the AAPS layer has its full strength (mmol/L). */
    const val FULL_MMOL = 3.0

    private const val MGDL_PER_MMOL = 18.0

    /** Weight 0..1 for a BG and target in mg/dL. */
    fun weight(bgMgdl: Double, targetMgdl: Double): Double {
        if (!bgMgdl.isFinite() || !targetMgdl.isFinite()) return 0.0
        val aboveMmol = (bgMgdl - targetMgdl) / MGDL_PER_MMOL
        val t = ((aboveMmol - START_MMOL) / (FULL_MMOL - START_MMOL)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
