package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer

import android.content.Context

/**
 * Which tab the Learner notification opens (23/12/2026, the user).
 *
 * WHY: the notification "Learner: nieuw voorstel klaar om te bekijken" always opened the Auto Learner on
 * its first tab, the day tab. On 23/12 at 07:05 the waiting proposal was the night one, NF 3.8 to 4.8, so
 * the user landed on a tab that showed day levels and no proposal at all, and had to find the night tab
 * himself. The jump to the night tab already existed (startOnNacht in AdvisorScreen); the notification
 * simply never used it.
 *
 * WHAT: [startsOnNight] says where the waiting proposal is. The night tab is chosen only when there is a
 * night proposal and no day proposal, so a day proposal, or both at once, keeps the old behaviour and the
 * user still sees the day tab first. Pure function of what is stored, so it can be read before the screen
 * is built and needs no Compose to test.
 */
object FclLearnerNavigation {

    /** True when the waiting proposal is the night one and there is no day proposal next to it. */
    fun startsOnNight(context: Context): Boolean =
        startsOnNight(
            dayPending = FclLearnerPendingProposal.hasPending(context),
            nightPending = NachtLearnerPendingProposal.hasPending(context)
        )

    /** The rule itself, apart from the storage, so a test can pin all four cases. */
    fun startsOnNight(dayPending: Boolean, nightPending: Boolean): Boolean = nightPending && !dayPending
}
