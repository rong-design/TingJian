package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore

/** Local-only wake tokens. They are committed with assignments and excluded from business backups. */
internal object CloudNameReviewJournal {
    fun enforcedKey(utterance:String,generation:Long)="cloud-name-enforced-v1:$generation:$utterance"
    fun prefix(generation: Long) = "cloud-name-review-v3:$generation:"
    fun key(recording: String, generation: Long) = prefix(generation) + recording
    fun migration(generation: Long) = "cloud-name-review-migration-v3:$generation"

    fun changed(store: LocalStore, recording: String, assignment: IdentityAssignment) {
        check(store.inTransaction())
        if (!StreamVoiceReviewPolicy.requiresLocalReview(assignment.source) || assignment.personId == null ||
            assignment.sampleId == null || assignment.state != "CLOUD_CANDIDATE") return
        val token = TosSigning.hash(listOf(assignment.utteranceId,assignment.revision,assignment.sourceRevision,
            assignment.source,assignment.personId,assignment.sampleId,assignment.audioStart,assignment.audioEnd)
            .joinToString("|").toByteArray(Charsets.UTF_8))
        // Only newly committed candidates opt into mandatory verification. Existing history is not re-enrolled.
        store.maintenance().put(LocalMeta(enforcedKey(assignment.utteranceId,assignment.generation),token))
        store.maintenance().put(LocalMeta(key(recording,assignment.generation),"pending:$token"))
    }

    fun pending(value: String?) = value?.startsWith("pending:") == true
    fun reauthorized(value: String?, unchecked: Boolean, nonce: String): String? =
        if (unchecked && !pending(value)) "pending:reauthorized:$nonce" else null
    fun completed(value: String?, expected: String?): String? =
        if (value != expected) null else if(value?.startsWith("done:")==true) value
        else "done:" + (expected?.removePrefix("pending:") ?: "scan")

    /** Compare-and-set: a late identity commit must keep its own pending wakeup. */
    fun finish(store: LocalStore, recording: String, generation: Long, expected: String?): Boolean {
        check(store.inTransaction())
        if (store.recordings().find(recording)?.endedAt == null) return true
        val key = key(recording,generation)
        val done = completed(store.maintenance().value(key),expected) ?: return false
        store.maintenance().put(LocalMeta(key,done))
        return true
    }
}
