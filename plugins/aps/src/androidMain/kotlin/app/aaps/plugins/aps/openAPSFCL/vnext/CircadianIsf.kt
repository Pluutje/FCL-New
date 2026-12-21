package app.aaps.plugins.aps.openAPSFCL.vnext

import android.content.Context
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln

/**
 * Circadian ISF (insulin sensitivity over the day).
 *
 * Idea: the user fills in ONE ISF value (the 24 hour average). The code makes a smooth day curve around it:
 * lower ISF (more insulin per mmol) at night, higher ISF in the afternoon. One cosine wave, so there is no
 * step at any hour. The average of the curve over 24 hours is exactly the value the user filled in.
 *
 * The lowest point is the middle of the night window (Nachtstart ... Ochtendstart), the highest point is
 * 12 hours later. The size of the swing is the amplitude: 20% means a range from 0.8 to 1.2 times the average.
 * 20% is the swing of a real, tuned profile (3.1 at night, 4.9 in the afternoon, average 4.0).
 */
object CircadianIsf {

    /** Amplitude limits (percent) for the setting. */
    const val MIN_AMPLITUDE_PCT = 10
    const val DEFAULT_AMPLITUDE_PCT = 20
    const val MAX_AMPLITUDE_PCT = 25

    private const val MINUTES_PER_DAY = 1440.0

    /**
     * Multiplier for the ISF at [minuteOfDay] (0..1439).
     * [troughMinute] = minute of the day with the lowest ISF. [amplitudePct] is clamped to the allowed range.
     */
    fun factor(minuteOfDay: Int, troughMinute: Int, amplitudePct: Int): Double {
        val amplitude = amplitudePct.coerceIn(MIN_AMPLITUDE_PCT, MAX_AMPLITUDE_PCT) / 100.0
        val peakMinute = troughMinute + MINUTES_PER_DAY / 2.0
        val angle = 2.0 * PI * (minuteOfDay - peakMinute) / MINUTES_PER_DAY
        return 1.0 + amplitude * cos(angle)
    }

    /**
     * Reference ISF (mmol/L per U) from the total daily dose, with the 1800 rule of the AAPS dynamic ISF:
     * ISF(mg/dL) = 1800 / (TDD * ln(BG / divisor + 1)), taken at the target BG.
     * The divisor depends on the insulin peak (minutes), the same limits as the dynamic ISF of AAPS.
     * Returns null when the input cannot give a sensible number.
     * Use: a safe scale for the own average ISF, also when the ISF of the profile is wrong.
     */
    fun tddReferenceIsfMmol(tddPerDay: Double, targetMgdl: Double, insulinPeakMin: Int): Double? {
        if (!tddPerDay.isFinite() || tddPerDay <= 0.0 || !targetMgdl.isFinite() || targetMgdl <= 0.0) return null
        val divisor = when {
            insulinPeakMin > 65 -> 55.0
            insulinPeakMin > 50 -> 65.0
            else -> 75.0
        }
        val logPart = ln(targetMgdl / divisor + 1.0)
        if (logPart <= 0.0) return null
        val isfMgdl = 1800.0 / (tddPerDay * logPart)
        return (isfMgdl / 18.0).takeIf { it.isFinite() && it > 0.0 }
    }

    /**
     * The 1800 rule (dynamic ISF formula) gives a value that is only a part of the real ISF: on two real,
     * tuned profiles it was 65% and 82% of it. This is the same as an adjustment factor of the dynamic ISF
     * formula (ISF = 1800 / (TDD * factor * ln(...))). The real ISF is expected at an adjustment factor of
     * 0.5 to 0.85, which means 1.18 to 2 times the formula value. This is an indication for the explanation and
     * for the scale of the slider, never a setting that is used for dosing by itself.
     */
    const val FORMULA_FRACTION_LOW = 0.5
    const val FORMULA_FRACTION_HIGH = 0.85

    /** The expected range of the ISF (mmol/L per U) and the middle of it, used as the centre of the slider scale. */
    data class TddIndication(val lowMmol: Double, val highMmol: Double, val scaleCenterMmol: Double)

    fun tddIndication(tddPerDay: Double, targetMgdl: Double, insulinPeakMin: Int): TddIndication? =
        tddReferenceIsfMmol(tddPerDay, targetMgdl, insulinPeakMin)?.let { rule ->
            TddIndication(
                lowMmol = rule / FORMULA_FRACTION_HIGH,
                highMmol = rule / FORMULA_FRACTION_LOW,
                scaleCenterMmol = rule / ((FORMULA_FRACTION_LOW + FORMULA_FRACTION_HIGH) / 2.0)
            )
        }

    /**
     * Middle of the night window as a minute of the day. The window can pass midnight
     * (for example 22:00 to 07:00 gives 02:30).
     */
    fun nightMiddleMinute(nightStartMinute: Int, morningStartMinute: Int): Int {
        val length = if (morningStartMinute > nightStartMinute) {
            morningStartMinute - nightStartMinute
        } else {
            1440 - nightStartMinute + morningStartMinute
        }
        return (nightStartMinute + length / 2) % 1440
    }
}

/**
 * Plain storage (no AAPS key, same pattern as FclNachtOvergangSettings) for the circadian ISF choice.
 * Default is OFF: the ISF from the profile is used as before.
 */
object CircadianIsfSettings {

    /** The preference file of this card. Public so the settings export can copy it (18/12/2026). */
    const val PREFS_NAME = "fcl_circadian_isf_settings"

    private const val PREFS = PREFS_NAME
    private const val KEY_ENABLED = "enabled"
    private const val KEY_AMPLITUDE = "amplitude_pct"
    private const val KEY_OWN_MEAN = "own_mean_isf_mmol"

    /** Safe outer limits of the own average ISF (mmol/L per U). The slider in the UI is 0.5 to 2 times the reference. */
    const val MIN_OWN_MEAN_MMOL = 0.5
    const val MAX_OWN_MEAN_MMOL = 25.0

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Own average ISF in mmol/L per U. 0 = not set: the ISF of the profile is used as the average. */
    fun ownMeanIsfMmol(context: Context): Double =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_OWN_MEAN, 0f).toDouble()
            .let { if (it in MIN_OWN_MEAN_MMOL..MAX_OWN_MEAN_MMOL) it else 0.0 }

    fun setOwnMeanIsfMmol(context: Context, value: Double) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_OWN_MEAN, if (value in MIN_OWN_MEAN_MMOL..MAX_OWN_MEAN_MMOL) value.toFloat() else 0f)
            .apply()
    }

    fun amplitudePct(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_AMPLITUDE, CircadianIsf.DEFAULT_AMPLITUDE_PCT)
            .coerceIn(CircadianIsf.MIN_AMPLITUDE_PCT, CircadianIsf.MAX_AMPLITUDE_PCT)

    fun setAmplitudePct(context: Context, pct: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_AMPLITUDE, pct.coerceIn(CircadianIsf.MIN_AMPLITUDE_PCT, CircadianIsf.MAX_AMPLITUDE_PCT))
            .apply()
    }
}
