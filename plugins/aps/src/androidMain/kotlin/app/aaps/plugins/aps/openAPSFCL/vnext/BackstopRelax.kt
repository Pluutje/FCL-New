package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * Relaxes the backstop layers together, so a simulation can measure whether they are over-determined.
 *
 * The layer audit of 24/12/2026 showed that no single layer in the dose chain has any leverage: take one
 * away and another zeroes the dose in the same cycle. FALLBACK_TURN_VETO zeroed what IOB_STEP_BRAKE left in
 * 91 of its 146 non-decisive cycles and what PEAK_SUPPRESSION left in 43 of 130, and TRAJECTORY_DAMPING was
 * decisive in only 6 percent of the 325 cycles where it cut. The audit also names the overlaps itself:
 * DOWNTREND_SOFT_HOLD sits on top of TRAJECTORY_DAMPING in 100 percent of its cycles.
 *
 * So the question is not what one layer costs but whether the set as a whole holds more back than it needs
 * to. This relaxes six of them at once: FALLBACK_TURN_VETO, SMALL_CORRECTION_COOLDOWN, PERSIST,
 * HOLD_CORRECTIONS, POSTPEAK_LOCKOUT and TRAJECTORY_DAMPING.
 *
 * The hypo layers (HYPO_PROTECTION, POST_HYPO_BRAKE) are deliberately NOT in that set, even though they too
 * catch for the others. They protect against a low, and a result in which they were weakened could never be
 * used: it would not say whether a gain came from removing double work or from less hypo cover.
 *
 * THESE ARE SAFETY LAYERS. The app always runs on [DEFAULT_STRENGTH] = 0, where every cut stands in full and
 * nothing changes. Only a simulation sets another value, through "sim:backstop_relax" in FclSimDriver. The
 * user approved this switch on 24/12/2026 for measurement only. Nothing here changes what the pump does.
 */
object BackstopRelax {

    const val DEFAULT_STRENGTH = 0.0

    /**
     * One value per layer, so a run can let go of a single layer and measure what that one carries. The
     * combined run of 24/12/2026 (all six at 0.5) gave TITR +7.35, TAR -3.80 and time above 13 -1.42, but
     * also time below 4.5 +0.82 and rescues +1.12, all over 25 pairs and all with p below 0.05. Which layer
     * brings the gain and which brings the lows is what these six are for.
     */
    @Volatile var fallbackTurnVeto: Double = DEFAULT_STRENGTH
    @Volatile var smallCorrectionCooldown: Double = DEFAULT_STRENGTH
    @Volatile var persist: Double = DEFAULT_STRENGTH
    @Volatile var holdCorrections: Double = DEFAULT_STRENGTH
    @Volatile var postpeakLockout: Double = DEFAULT_STRENGTH
    @Volatile var trajectoryDamping: Double = DEFAULT_STRENGTH

    /** Sets all six together, for the combined run. */
    fun setAll(value: Double) {
        fallbackTurnVeto = value
        smallCorrectionCooldown = value
        persist = value
        holdCorrections = value
        postpeakLockout = value
        trajectoryDamping = value
    }

    /**
     * Blends a layer's cut back toward the dose it had before. A step that does not lower the dose is left
     * alone, so this can never raise a dose that a layer meant to raise.
     */
    fun relax(before: Double, after: Double, strength: Double): Double {
        if (!before.isFinite() || !after.isFinite() || after >= before) return after
        val weight = if (strength.isFinite()) strength.coerceIn(0.0, 1.0) else 0.0
        if (weight <= 0.0) return after
        return after + weight * (before - after)
    }
}
