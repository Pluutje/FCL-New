package app.aaps.plugins.aps.openAPSFCL.vnext

/**
 * The strength of the turn brake, so a simulation can measure what it costs.
 *
 * [POST_OMSLAG_DIRECT_CUT_FRACTIE] feeds BOTH turn brakes: it scales the direct brake on lateDecayMul and
 * the brake on the first-anchor cap, and lateDecayMul then enters that cap as well, so the same number
 * works through twice. Both are scaled by omslagDiepte, the belief that the peak has passed.
 *
 * That belief rests on the peak machinery, and on 24/12/2026 the peak floor turned out to set the whole
 * prediction in 62 percent of all rising cycles (see [PeakRiseEstimate]). So these brakes were tuned against
 * an input that carried no information. Whether they now take away too much can only be answered by a paired
 * run with a weaker brake, and this switch is what makes that run possible.
 *
 * THIS IS A SAFETY LAYER. The app always runs on [DEFAULT_DIRECT_CUT_FRACTION]; only a simulation sets
 * another value, through "sim:omslag_cut" in FclSimDriver. The user approved this switch on 24/12/2026 for
 * measurement only. Nothing here changes what the pump does.
 */
object OmslagBrake {

    /** The value the algorithm has always used, and the only value the app runs on. */
    const val DEFAULT_DIRECT_CUT_FRACTION = POST_OMSLAG_DIRECT_CUT_FRACTIE

    /** Only a simulation writes this. 0.0 means no turn brake at all, 0.60 is the normal strength. */
    @Volatile var directCutFraction: Double = DEFAULT_DIRECT_CUT_FRACTION
}
