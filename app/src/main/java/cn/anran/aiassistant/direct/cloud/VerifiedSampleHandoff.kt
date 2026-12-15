package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.capture.CaptureView
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.identity.VoiceReference
import kotlinx.coroutines.delay

/** A null read is a temporarily busy local database; an empty list is an authoritative roster. */
internal suspend fun readHandoffRoster(
    isCurrent: () -> Boolean,
    read: () -> Set<String>?,
    wait: suspend (Long) -> Unit = { delay(it) },
): Set<String>? {
    for (attempt in 0..3) {
        if (!isCurrent()) return null
        read()?.let { return it }
        if (attempt < 3) wait(250L shl attempt)
    }
    return null
}

/** One instance per ASR connection, accessed under the DirectSpeech lock. */
internal class VerifiedSampleHandoff {
    private val pending = mutableSetOf<String>()

    fun verified(sampleId: String, eligible: Set<String>) {
        pending.retainAll(eligible)
        if (sampleId in eligible) pending.add(sampleId)
    }

    fun takeAtQuietBoundary(initialized: Boolean, roster: List<VoiceReference>): Boolean {
        if (!initialized || pending.isEmpty()) return false
        val missing = pending.any { id -> roster.none { it.sampleId == id } }
        pending.clear()
        return missing
    }
}

internal fun deferSampleUpload(capture: CaptureView, sourceId: String, sealed: Boolean, hasReviewedCopy: Boolean): Boolean =
    when (capture.mode) {
        "ACTIVE" -> !hasReviewedCopy && (!sealed || capture.sessionId == null || capture.sessionId == sourceId)
        "ENROLLING", "OUTPUT_ISOLATED" -> true
        else -> false
    }

/** Transport retries keep the durable dispatch checkpoint. A register call may have been accepted
 * even when its response never reached the device. Only the lookup can run after that checkpoint. */
internal fun voiceTransportRetryState(sample: VoiceSample): String = when {
    sample.deleteRequestedAt != null || sample.state !in setOf("QUEUED", "PREPARING", "UPLOADING", "SUBMITTING", "UNKNOWN_SUBMISSION", "VERIFYING") -> sample.state
    sample.providerId != null -> "VERIFYING"
    sample.submitAt != null -> "UNKNOWN_SUBMISSION"
    else -> sample.state
}
