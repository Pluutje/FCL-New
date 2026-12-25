package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * A floor under the late-commit decay while a meal is young (20/12/2026, the user).
 *
 * WHY: the decay is `1 - effectiveDecay x (commitNr - 1)`, floored. With an effectiveDecay around 0.56 that term is
 * already negative at the third commit, so from commit 3 on it is the FLOOR alone that decides how big a commit may
 * be. On a rise that produces a commit every cycle the counter reaches 3 in fifteen minutes and 5 in twenty-five, and
 * a taper meant for a meal that is running out arrives while the meal is still starting. On 20/12 the evening meal ran
 * from 4.3 at 18:52 to 14.2 at 20:07; at 19:07 and 19:17 the floor stood at 0.43 and 0.24 and the commits came out at
 * 1.29 and 0.45 U where the chain without the decay would have given about 3.1 and 3.6 U.
 *
 * WHAT IT DOES, measured in the closed loop over a week of real data, three insulin worlds, two users. Floor off ->
 * 0.30 -> 0.50, time in range 3.9-10, share below 3.9, and rescues (a BG under 3.6 with fast carbs eaten):
 *
 *   the user  isf085   TIR 85.4 / 86.5 / 81.2   below 1.83 / 1.83 / 3.60   rescues 10 / 17 / 13
 *             isf100   TIR 84.5 / 88.2 / 85.5   below 2.44 / 2.38 / 3.86   rescues 12 / 12 / 16
 *             isf115   TIR 81.3 / 83.9 / 84.9   below 4.36 / 4.46 / 3.75   rescues 24 / 21 / 17
 *   Rick      isf085   TIR 71.3 / 70.0 / 73.7   below 0.67 / 0.57 / 0.73   rescues  5 /  5 /  8
 *             isf100   TIR 70.2 / 69.2 / 71.4   below 0.83 / 0.78 / 1.40   rescues  6 /  8 / 10
 *             isf115   TIR 67.3 / 68.7 / 69.5   below 0.57 / 1.66 / 1.61   rescues  8 / 13 / 10
 *
 * READ THIS BEFORE CHANGING THE DEFAULT. At 0.50 Rick gains in all three worlds and the user is mixed; at 0.30 the
 * user gains in all three worlds and Rick is worse in two. The direction turns around per person per setting, which
 * is what chance looks like, so the simulation does NOT settle this. The whole week only moves 3 to 9 U of about 310,
 * so this is not about volume: that small amount all lands at the FRONT of a meal, and the front of a meal is where a
 * low two hours later comes from. That is why the rescues move so much on so little insulin.
 *
 * The replay (FclSimReplayTest) says something different and is WRONG about it: there the BG is pinned to the real
 * log, so an extra early dose only lifts IOB and the IOB brakes cut the later cycles while the BG never responds. It
 * reports the floor as moving insulin forward (+9.8 U early, -18.3 U later). In the closed loop, where the BG does
 * respond, five of the six worlds give MORE insulin in total. Measure this card in the closed loop, never the replay.
 *
 * WHAT IT DOES NOT FIX. On the evening of 20/12 the existing floor stood at 0.43 fifteen minutes into the meal and at
 * 0.24 at twenty-five minutes. A floor of 0.30 is BELOW 0.43, so at the first of those cycles it changes nothing at
 * all, and at the second it lifts 0.24 to 0.27 - a commit of 0.45 U becomes 0.50 U. The gain measured above comes
 * from other cycles, later in a meal, where the existing floor had fallen much further. So this card does not answer
 * "five cycles of more than 1 mmol per 5 minutes and no dose": that question is still open.
 *
 * The floor fades out with the age of the meal, so it only lifts the start: whole up to [FULL_MIN] minutes and gone at
 * [ZERO_MIN]. It only ever RAISES the floor, so it can make a commit bigger and never smaller. Everything downstream
 * stays as it was: the hypo check, max SMB, max IOB and all the brakes run after this.
 */
object EarlyDecayFloor {

    /**
     * The floor itself, 0 to 1. 0.0 switches the whole thing off. A var so a simulation can try other values and so
     * it can be turned off without a rebuild.
     */
    @Volatile
    var floorLevel: Double = DEFAULT_FLOOR

    const val DEFAULT_FLOOR = 0.30

    /** Minutes into the meal up to which the floor counts whole, and where it is gone. */
    const val FULL_MIN = 20.0
    const val ZERO_MIN = 45.0

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** 0 to 1: how much of the floor counts at this age of the meal. */
    fun ageWeight(mealAgeMinutes: Double): Double {
        if (!mealAgeMinutes.isFinite() || mealAgeMinutes < 0.0) return 0.0
        return 1.0 - smooth01((mealAgeMinutes - FULL_MIN) / (ZERO_MIN - FULL_MIN))
    }

    /**
     * How much of the floor is put back AFTER the turn cut (23/12/2026, the user). 0 = off, as before this date.
     *
     * WHY: the floor above is set before `OMSLAG DIRECTE REM`, which multiplies the decay again. On 23/12 at
     * 18:59, thirty minutes into a meal, the status read "VROEGE-MAALTIJD VLOER: -0.11->0.19" and one line later
     * "OMSLAG DIRECTE REM: 0.19->0.08 (diepte=1.00)". So the floor did its work and was taken away again.
     *
     * At 0.08 the decay no longer scales the dose, it closes the tap: three gates turn it into an exact zero in
     * that same meal - "TRICKLE-GATE (v91): commit geblokkeerd - lateDecayMul=0.08", "COMMIT skipped (below
     * minCommitDose)", and "FALLBACK-OMSLAG-VETO ... houd 0% -> commandedDose 0.42->0.00U". Between 18:44 and
     * 19:14 the whole meal got 0.35 U, and the BG then went from 7.7 to 12.6.
     *
     * WHAT: after the turn cut, lift the decay back toward the same floor, in proportion to this strength. It can
     * only ever raise, and it fades out with the age of the meal exactly as [floor] does, so a meal older than
     * ZERO_MIN is untouched. The turn signal itself is left alone: a turn is still a turn, it just cannot take a
     * young meal below the floor.
     *
     * Known from the status of that evening: this helps the cycles that were dropped for being under the minimum
     * commit, not the ones that FALLBACK-OMSLAG-VETO zeroed - that veto reads the raw BG (7.30->7.30), not the decay.
     */
    @Volatile
    var afterTurnStrength: Double = DEFAULT_AFTER_TURN

    const val DEFAULT_AFTER_TURN = 0.0

    /** The decay after the turn cut, lifted back toward the floor. Never lowers. */
    fun afterTurn(currentDecay: Double, mealAgeMinutes: Double): Double {
        if (!currentDecay.isFinite()) return currentDecay
        val strength = if (afterTurnStrength.isFinite()) afterTurnStrength.coerceIn(0.0, 1.0) else 0.0
        if (strength <= 0.0) return currentDecay
        val want = floor(mealAgeMinutes)
        if (want <= currentDecay) return currentDecay
        return currentDecay + (want - currentDecay) * strength
    }

    /** The floor under the late-commit decay at this age of the meal (0 when off or when the meal is no longer young). */
    fun floor(mealAgeMinutes: Double): Double {
        val level = if (floorLevel.isFinite()) floorLevel.coerceIn(0.0, 1.0) else 0.0
        return (level * ageWeight(mealAgeMinutes)).coerceIn(0.0, 1.0)
    }
}
