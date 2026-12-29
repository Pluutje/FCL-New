package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.abs

/**
 * Extra insulin from a small pool, early in a meal that is already proving to be a BIG one.
 *
 * This is the manual override in miniature and on its own. The user starts a positive override when they
 * know a difficult meal is coming; this card does the same thing when the BG itself shows it, and only
 * then. Two sliders, as the override also has two settings:
 *
 *  - the POOL, as a share of the max SMB, so the extra insulin of one meal can never be more than one
 *    max SMB however long the meal lasts;
 *  - the STRENGTH, which decides how fast that pool is allowed to empty.
 *
 * Both start at 0, which is bit for bit the old behavior, and either on 0 turns the card off.
 *
 * WHY THIS SHAPE. A fixed extra dose early in a meal was measured twice and bought nothing: t1_boost adds
 * 2130 U and takes 2153 U back over 25 paired simulations, net -23 U, and first_commit_extra gave TITR
 * -0.48. The release rule of the override is different in a way that matters: it gives as much as the rise
 * asks for, and it closes as soon as the rise flattens or the insulin on board already covers it. That is
 * [OverridePool.requestU], whose rise rule and cover rule this card reuses with the override’s own
 * constants. Its flattening rule is left out; see below.
 *
 * WHICH MEALS. The flag is the same one measured for [BigMealEarlyPeak]: the rise since the start of the
 * meal, which tells the meals that go on to rise 2.0 mmol or more from the rest with an AUC of 0.898 over
 * five weeks of logs, and 0.857 to 0.945 on each week on its own (25/12/2026). At a rise of 1.2 mmol a
 * quarter of the meals is flagged, 77 percent of those really are big, their mean peak is 9.53 against
 * 7.54, and 38 percent of them pass 10 mmol against 2 percent of the rest.
 *
 * WHY THE FLATTENING RULE OF THE OVERRIDE IS LEFT OUT. The first version used [OverridePool.requestU] whole,
 * which closes as soon as the five minute rise falls below half of the fastest rise of this meal. That rule and
 * the flag of this card almost never hold at the same time: the flag opens on the rise SO FAR (0.8 mmol and up)
 * while the flattening rule closes on the rise RIGHT NOW falling back from its own peak, and in a meal that runs
 * hardest at the start the second has already closed by the time the first opens. Measured on a tester log of
 * 27/12/2026: the fastest rise was 0.98 mmol per five minutes at 19:40, the flag opened at 19:55 when the rise
 * was back to 0.27, and the card gave 0.00 U over a meal that went on from 7.7 to 9.4 mmol. Without the
 * flattening rule it gives 0.62 U between 19:55 and 20:15, before that climb.
 *
 * The rise rule itself stays and is what keeps this safe: below 0.05 mmol per five minutes nothing is given at
 * all, so a BG that stops rising still closes the card. The card now reads the rise against zero instead of
 * against the fastest moment of this meal.
 *
 * WHAT IS DELIBERATELY NOT HERE. A manual override also relaxes the low BG gates ([OverrideGateRelax]) and
 * the post-hypo brake ([OverrideBrakeScale]), which is why it always gets through. The reason that is
 * allowed is written in that code: someone who starts a positive override eats. This card has no such
 * signal, so both safety layers stay exactly as they are. The extra insulin is asked for and the guards
 * decide; what does not come through stays in the pool and is asked again next cycle, as with the
 * override's own portions.
 *
 * Lifting the predicted peak instead of giving insulin was measured on 25 pairs and gave nothing: TITR
 * +0.05 (p = 0.893) while time under 4.5 still rose 0.61. So this card takes the other route.
 */
object BigMealBolus {

    /**
     * Where the flag starts to fade in, in mmol risen since the start of the meal. Below this the card does
     * nothing: at a rise of 0.8 the flag is still right in 61 percent of the meals, against 77 percent at 1.2.
     */
    const val RISE_START = 0.8

    /**
     * And where it is fully open. The range is set around the 1.2 mmol that was measured as the best point
     * (a quarter of the meals flagged, 77 percent of them really big), so that 1.2 sits halfway and the card
     * is half open exactly there. A range of 1.0 to 2.0 left the flag only 10 percent open at that very point,
     * which made the strength slider look dead below 75 percent.
     */
    const val RISE_FULL = 1.6

    /** Full until here, in minutes since the meal started. */
    const val FULL_UNTIL_MIN = 30.0

    /** And closed from here on. The peak of these meals comes at 45 to 60 minutes. */
    const val GONE_AFTER_MIN = 45.0

    /**
     * At or below this BG the card gives nothing, and from [BG_FULL_MMOL] it gives its full amount. These are the
     * low BG gates that a manual override stands aside (see OverrideGateRelax): zone LOW at 4.4 and the hard floor
     * of the hypo protection just above it. A card has no one telling it that a meal is coming, so for the card
     * they stay. Measured on 26/12/2026: without this the card gave 0.089 U at a BG of 4.9 with the dose access
     * BLOCKED, which is exactly the state that gate is there for.
     */
    const val BG_NONE_MMOL = 4.4
    const val BG_FULL_MMOL = 5.4

    /** Below this there is no pool worth opening. */
    const val EPS_U = 0.01

    /** 0 to 1: how much of the amount the low BG gates leave through. */
    fun lowBgWeight(bgNow: Double): Double {
        if (!bgNow.isFinite()) return 0.0
        return smooth01((bgNow - BG_NONE_MMOL) / (BG_FULL_MMOL - BG_NONE_MMOL))
    }

    /**
     * How wide the card is open for this meal, 0.0 to 1.0. Zero for a meal that is not running big and zero
     * once the meal is no longer young.
     */
    fun flag(riseSinceMealStart: Double, mealMinutes: Int): Double {
        if (!riseSinceMealStart.isFinite()) return 0.0
        val big = smooth01((riseSinceMealStart - RISE_START) / (RISE_FULL - RISE_START))
        if (big <= 0.0) return 0.0
        val young = 1.0 - smooth01((mealMinutes - FULL_UNTIL_MIN) / (GONE_AFTER_MIN - FULL_UNTIL_MIN))
        return big * young
    }

    /** The whole pool for one meal, in U: a share of the max SMB, so it can never be larger than that. */
    fun poolU(maxSmbU: Double, poolFactor: Double): Double {
        if (!maxSmbU.isFinite() || !poolFactor.isFinite()) return 0.0
        return (maxSmbU.coerceAtLeast(0.0) * poolFactor.coerceIn(0.0, 1.0))
    }

    /**
     * How much of what is left to ask for in this cycle, in U. The release rule is the override's own
     * ([OverridePool.requestU]): more when the BG rises fast, nothing when the rise flattens and nothing
     * when the insulin on board already covers it.
     *
     * @param remainingU what is left of the pool
     * @param flag how wide the card is open for this meal, from [flag]
     * @param strength 0.0 to 1.0, from the strength slider
     * @param bgNow the BG now, for the low BG gates (see [lowBgWeight])
     * @param postHypoSeverity 0 to 1 from OverrideBrakeScale: how deep and how recent a low was. The amount is
     *   scaled by 1 minus this, the same way a manual override scales its own portion.
     */
    fun releaseU(
        remainingU: Double,
        delta5m: Double,
        iobCover: Double,
        flag: Double,
        strength: Double,
        bgNow: Double,
        postHypoSeverity: Double
    ): Double {
        if (!remainingU.isFinite() || remainingU < EPS_U) return 0.0
        if (!flag.isFinite() || flag <= 0.0) return 0.0
        if (!strength.isFinite()) return 0.0
        val s = strength.coerceIn(0.0, 1.0)
        if (s <= 0.0) return 0.0
        val lowBg = lowBgWeight(bgNow)
        if (lowBg <= 0.0) return 0.0
        val hypo = if (postHypoSeverity.isFinite()) postHypoSeverity.coerceIn(0.0, 1.0) else 1.0
        // The rise rule and the cover rule of the override, with its own constants, but WITHOUT its
        // flattening rule. The KDoc above says why that one cannot be used here.
        val rise = smooth01((delta5m - OverridePool.RISE_FROM) / (OverridePool.RISE_FULL - OverridePool.RISE_FROM))
        if (rise <= 0.0) return 0.0
        val coverUsed = iobCover * (1.0 - smooth01(
            (delta5m - OverridePool.COVER_RELAX_FROM) / (OverridePool.COVER_RELAX_FULL - OverridePool.COVER_RELAX_FROM)
        ))
        val keepCover = 1.0 - smooth01((coverUsed - OverridePool.COVER_FROM) / (OverridePool.COVER_FULL - OverridePool.COVER_FROM))
        val part = remainingU * OverridePool.MAX_PART * rise * keepCover
        val asked = part * flag.coerceIn(0.0, 1.0) * s * lowBg * (1.0 - hypo)
        return if (asked < EPS_U) 0.0 else asked
    }

    private fun smooth01(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    // ── Events, for the CSV ─────────────────────────────────────────────

    data class Event(
        val timestampMs: Long,
        /** 0 to 1: how wide the card was open for this meal. */
        val flag: Double,
        /** What the card asked for in this cycle (U). */
        val askedU: Double,
        /** What was still in the dose after all the guards (U). */
        val givenU: Double
    )

    private const val PREFS = "fcl_big_meal_bolus"
    private const val KEY_EVENTS = "events_v1"
    private const val SEP = "|"
    private const val KEEP_DAYS = 60L
    private const val MAX_EVENTS = 3000
    const val CSV_TOLERANCE_MS = 150_000L

    fun loadEvents(context: Context): List<Event> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split(SEP)
            if (p.size != 4) return@mapNotNull null
            try {
                Event(p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toDouble())
            } catch (_: Exception) { null }
        }.sortedBy { it.timestampMs }
    }

    @Synchronized
    fun addEvent(context: Context, event: Event) {
        val first = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val all = (loadEvents(context) + event).filter { it.timestampMs >= first }.takeLast(MAX_EVENTS)
        val text = all.joinToString("\n") { "${it.timestampMs}$SEP${it.flag}$SEP${it.askedU}$SEP${it.givenU}" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_EVENTS, text).apply()
    }

    /** The event closest to [timestampMs] within [toleranceMs], for the CSV export. */
    fun nearest(sorted: List<Event>, timestampMs: Long, toleranceMs: Long): Event? {
        var best: Event? = null
        var bestD = Long.MAX_VALUE
        for (e in sorted) {
            val d = abs(e.timestampMs - timestampMs)
            if (d <= toleranceMs && d < bestD) { best = e; bestD = d }
            if (e.timestampMs - timestampMs > toleranceMs) break
        }
        return best
    }
}
