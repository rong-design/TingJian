package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.VoiceSample
import org.json.JSONArray

/** The before-dispatch transaction can still roll back to UPLOADING if the call never left.
 * Every subsequent persisted submission checkpoint allows only lookup, verification or deletion. */
internal fun releaseEnrollmentAudio(sample: VoiceSample, beforeDispatch: Boolean = false): Boolean =
    !beforeDispatch && (sample.submitAt != null || sample.providerId != null ||
        sample.state in setOf("UNKNOWN_SUBMISSION", "UNKNOWN_REVIEW_REQUIRED", "VERIFYING", "NEEDS_REVIEW",
            "READY", "QUALITY_REJECTED", "CANCELLED_BEFORE_SUBMIT", "REJECTED", "SOURCE_DELETED_DISABLED"))

/** Both paths only read the provider. The worker persists the returned checkpoint before advancing. */
internal fun reconcileVoiceRegistration(sample: VoiceSample, group: String, api: VoiceIdentityPort, now: Long): VoiceSample {
    val candidates = api.reconcile(group, setOf(sample.alias))
    return when (candidates.size) {
        1 -> sample.copy(providerId = candidates.single().id, state = "VERIFYING", error = null, queryAttempts = sample.queryAttempts + 1)
        0 -> sample.copy(state = if (sample.queryAttempts >= 5) "UNKNOWN_REVIEW_REQUIRED" else "UNKNOWN_SUBMISSION",
            error = "NO_MATCH_YET_NO_AUTOREGISTER", nextAttemptAt = now + 60_000, queryAttempts = sample.queryAttempts + 1)
        else -> sample.copy(state = "NEEDS_REVIEW", error = "MULTIPLE_PROVIDER_IDS_FOR_ALIAS",
            providerCandidates = JSONArray(candidates.map { it.id }).toString())
    }
}

internal fun verifyVoiceRegistration(sample: VoiceSample, group: String, api: VoiceIdentityPort, now: Long): VoiceSample {
    val id = sample.providerId ?: throw ProviderFailure("VOICE_ID_MISSING")
    val found = api.get(mapOf(id to sample.alias), group)
    if (found.singleOrNull() == ManagedVoice(id, sample.alias)) return sample.copy(state = "READY", error = null, nextAttemptAt = 0)
    return sample.copy(state = if (sample.queryAttempts >= 5) "NEEDS_REVIEW" else "VERIFYING", error = "VOICE_REGISTER_NOT_VISIBLE",
        queryAttempts = sample.queryAttempts + 1, nextAttemptAt = now + 60_000)
}
