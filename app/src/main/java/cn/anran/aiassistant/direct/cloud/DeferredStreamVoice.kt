package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.identity.AssistantPlaybackProtection
import cn.anran.aiassistant.direct.identity.IdentityPolicy
import cn.anran.aiassistant.direct.identity.VoiceReference

internal data class DeferredStreamVoiceScope(
    val recording: String, val stream: String, val generation: Long, val maintenanceEpoch: Long, val voicePermit: Long,
)

/** Short-lived evidence from the original ASR response. No text or audio is retained. */
internal data class DeferredStreamVoice(
    val id: String, val revision: Int, val reference: VoiceReference, val scope: DeferredStreamVoiceScope,
) {
    enum class Disposition { WAIT, DISCARD, APPLY }

    fun disposition(row: Utterance?, playback: AssistantPlaybackProtection): Disposition {
        if (row == null || row.id != id || row.revision != revision || row.recordingId != scope.recording ||
            row.epoch != scope.stream || row.hidden || !row.final ||
            IdentityPolicy.cloudCandidate(row.sourceSpeaker, listOf(reference)) != reference) return Disposition.DISCARD
        return when {
            playback.blockedOnlyWhilePending(row) -> Disposition.WAIT
            playback.overlaps(row) -> Disposition.DISCARD
            else -> Disposition.APPLY
        }
    }
}
