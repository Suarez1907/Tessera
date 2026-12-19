package com.suarez.coder.edge

import com.suarez.coder.edge.guards.DuplicateWarning
import com.suarez.coder.edge.guards.JobDigest
import com.suarez.coder.edge.guards.MaskResult
import com.suarez.coder.edge.guards.OnDeviceDuplicateJobDetector
import com.suarez.coder.edge.guards.OnDeviceJobEventSummarizer
import com.suarez.coder.edge.guards.OnDeviceSecretMasker
import com.suarez.coder.edge.guards.PastRequest

/** On/off switches for the four on-device shields. All default to on. */
data class OnDeviceGuardFlags(
    val secretMask: Boolean = true,
    val duplicateWarning: Boolean = true,
    val jobDigest: Boolean = true,
    val intentRouting: Boolean = true,
)

/** Quick intent guess for one prompt. Advisory: it never changes which execution path a message takes. */
data class IntentHint(
    val route: Route,
    val confidence: Double,
    val estimatedCloudTokensSaved: Int,
    val lessonIds: List<String>,
)

/** Session counters shown on the NPU screen. They reset when the ViewModel is recreated. */
data class OnDeviceGuardStats(
    val maskedSecrets: Int = 0,
    val duplicateWarnings: Int = 0,
    val lastIntent: Route? = null,
)

/**
 * Single entry point for the on-device shields used by the app. Nothing here touches the network.
 *
 * Every method is fail-open. When a shield is switched off, or when it throws, the method returns null and
 * the caller keeps its existing behavior. A failed shield never blocks a message, a job launch, or a status
 * update. The duplicate check only warns. The secret mask is an extra layer on top of the Tier0 redaction,
 * which still runs first.
 *
 * The collaborators are function seams so tests can inject failures. The defaults are the real guards.
 */
class OnDeviceGuardsCoordinator(
    private val flags: OnDeviceGuardFlags = OnDeviceGuardFlags(),
    private val maskSecrets: (String) -> MaskResult = OnDeviceSecretMasker::mask,
    private val findDuplicate: (String, List<PastRequest>) -> DuplicateWarning? =
        OnDeviceDuplicateJobDetector()::findDuplicate,
    private val digestEvents: (String) -> JobDigest = OnDeviceJobEventSummarizer()::summarize,
    private val routeIntent: (String) -> RoutingDecision = ZeroTokenDecisionRouter()::route,
    private val lessonRag: OnDeviceLessonRag = OnDeviceLessonRag(),
) {
    /**
     * Masks secrets in [text] before it leaves the device as a cloud prompt. Returns null when the shield is off,
     * the text is empty, or masking threw. In those cases the caller sends the original text.
     */
    fun maskOutbound(text: String): MaskResult? {
        if (!flags.secretMask || text.isEmpty()) return null
        return runCatching { maskSecrets(text) }.getOrNull()
    }

    /**
     * Returns an advisory warning when [request] closely matches an entry in [history]. Returns null when there is
     * no close match, the shield is off, or the check threw. The caller shows the warning and still launches the job.
     */
    fun duplicateWarning(request: String, history: List<PastRequest>): DuplicateWarning? {
        if (!flags.duplicateWarning || request.isBlank() || history.isEmpty()) return null
        return runCatching { findDuplicate(request, history) }.getOrNull()
    }

    /** Summarizes a live VPS event stream into 1 to 3 lines. Returns null when the shield is off or the summary threw. */
    fun digest(rawEvents: String): JobDigest? {
        if (!flags.jobDigest || rawEvents.isBlank()) return null
        return runCatching { digestEvents(rawEvents) }.getOrNull()
    }

    /**
     * Classifies [prompt] into an execution lane and lists related lessons. Returns null when the shield is off or
     * the router threw. A failing lesson lookup keeps the route and leaves [IntentHint.lessonIds] empty.
     */
    fun classifyIntent(prompt: String): IntentHint? {
        if (!flags.intentRouting || prompt.isBlank()) return null
        return runCatching {
            val decision = routeIntent(prompt)
            val lessonIds =
                runCatching { lessonRag.retrieve(prompt).map { it.lesson.id } }
                    .getOrDefault(emptyList())
            IntentHint(
                route = decision.route,
                confidence = decision.confidence,
                estimatedCloudTokensSaved = decision.estimatedCloudTokensSaved,
                lessonIds = lessonIds,
            )
        }.getOrNull()
    }
}
