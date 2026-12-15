package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.CloudJob
import org.json.JSONObject

/** An ETag is an opaque object version witness, never inferred from the WAV's digest. */
internal data class UploadedAudio(val sha256: String, val bytes: Long, val etag: String?) {
    fun matches(length: Long?, tag: String?) =
        bytes == length && !etag.isNullOrBlank() && etag == tag
}

/** The numbered marker is deleted with the job and never restored from a backup.
 * A held receipt is not permission to submit. A claimed one is written in the same
 * Room transaction that puts that exact, explicitly rejected job back in the queue. */
internal object FileObjectPolicy {
    const val HOLD_MS = 10 * 60_000L
    const val HELD = "REUSE_HELD"
    private const val CHOSEN = "1|"
    private val hash = Regex("[a-f0-9]{64}")
    fun key(job: CloudJob) = "file-numbered:" + job.id
    fun numbered(value: String?) = value == "1" || value?.startsWith(CHOSEN) == true
    fun claimed(job: CloudJob, value: String?) = job.cleanupState == "PENDING" && value?.startsWith(CHOSEN) == true &&
        job.state in setOf("QUEUED", "PREPARING", "UPLOADING", "WAITING_AUTH", "WAITING_STORAGE", "WAITING_CONFIG") &&
        job.requestId == null && job.attempts == 0 && job.voiceRoster == "[]"

    fun owns(job: CloudJob, installation: String?): Boolean =
        !installation.isNullOrBlank() && !job.configId.isNullOrBlank() &&
            job.objectKey == "ai-assistant-direct/$installation/${job.generation}/${TosSigning.hash(job.id.toByteArray())}.wav"

    private fun binding(job: CloudJob) = TosSigning.hash(
        listOf(job.id, job.recordingId, job.kind, job.generation, job.createdAt, job.startSample,
            job.endSample, job.objectKey, job.configId).joinToString("") { "${it.toString().length}:$it" }.toByteArray()
    )

    fun canChoose(job: CloudJob) = job.kind == "BACKFILL_ASR" && job.state == "FINISHED_WITH_ERROR" &&
        job.requestId == null && job.errorCode.orEmpty().startsWith("FILE_ROSTER_REJECTED_") &&
        (job.cleanupState == "VERIFIED" || (job.cleanupState == HELD && job.objectKey != null && job.attempts == 1))

    data class Hold(val remaining: Long, val audio: UploadedAudio)

    /** Only a definitive, unambiguous rejection of a nonempty roster may start this clock. */
    fun reserve(job: CloudJob, response: FileResult, audio: UploadedAudio?, now: Long): String? {
        if (job.kind != "BACKFILL_ASR" || job.state != "SUBMITTING" || job.requestId.isNullOrBlank() ||
            job.attempts != 1 || job.cleanupState != "PENDING" || job.objectKey.isNullOrBlank() ||
            job.configId.isNullOrBlank() || job.voiceRoster == "[]" || job.voiceRoster.isBlank() ||
            !response.rosterRejected || response.hintsRejected || response.http != 400 || response.code != "45000001" ||
            SubmissionPolicy.classify(response.http, response.code) != SubmissionOutcome.REJECTED ||
            audio == null || !hash.matches(audio.sha256) || audio.etag.isNullOrBlank() || audio.etag.length > 512 ||
            audio.bytes != 44L + (job.endSample - job.startSample) * 2L || now <= 0L) return null
        return JSONObject().put("scope", binding(job)).put("since", now).put("hash", audio.sha256)
            .put("bytes", audio.bytes).put("etag", audio.etag).toString()
    }

    fun hold(job: CloudJob, value: String?, now: Long): Hold? {
        if (value == null || value.length > 2048 || job.requestId != null) return null
        if (job.cleanupState == HELD) {
            if (!canChoose(job) || numbered(value)) return null
        } else if (!claimed(job, value)) return null
        return runCatching {
            val raw = JSONObject(value.removePrefix(CHOSEN))
            val start = raw.getLong("since")
            require(start > 0 && now >= start && now - start < HOLD_MS && raw.getString("scope") == binding(job))
            val audio = UploadedAudio(raw.getString("hash"), raw.getLong("bytes"), raw.getString("etag"))
            require(hash.matches(audio.sha256) && !audio.etag.isNullOrBlank() && audio.etag.length <= 512 &&
                audio.bytes == 44L + (job.endSample - job.startSample) * 2L)
            Hold(HOLD_MS - (now - start), audio)
        }.getOrNull()
    }

    fun choose(job: CloudJob, value: String?, now: Long): Pair<CloudJob, String> {
        require(canChoose(job))
        val queued = job.copy(state = "QUEUED", voiceRoster = "[]", errorCode = null, attempts = 0)
        if (job.cleanupState == "VERIFIED") return queued.copy(objectKey = null, configId = null, cleanupState = "NOT_NEEDED") to "1"
        if (hold(job, value, now) == null) return reupload(queued) to "1"
        return queued.copy(cleanupState = "PENDING") to (CHOSEN + value)
    }

    /** A transient network error propagates to the worker and must not trigger a PUT. */
    fun resolveReuse(job: CloudJob, value: String?, now: () -> Long, verify: (UploadedAudio) -> Boolean): UploadedAudio? {
        require(numbered(value) && job.cleanupState == "PENDING" && job.requestId == null && job.attempts == 0)
        val current = hold(job, value, now()) ?: return null
        return current.audio.takeIf { verify(it) && hold(job, value, now()) != null }
    }

    /** Delete outside Room. The worker persists this result only after checking ownership again. */
    fun release(job: CloudJob, objects: TemporaryObjectPort): CloudJob {
        require(job.state in setOf("CLEANUP_PENDING", "RESULT_SAVED"))
        if (job.cleanupState == "VERIFIED" && job.objectKey == null) return job
        require(job.cleanupState == "PENDING")
        if (!objects.deleteAndVerify(checkNotNull(job.objectKey))) throw ProviderFailure("TOS_CLEANUP_UNCONFIRMED")
        return job.copy(objectKey = null, cleanupState = "VERIFIED")
    }

    fun reupload(job: CloudJob): CloudJob {
        require(job.requestId == null && job.attempts == 0)
        return job.copy(state = "CLEANUP_PENDING", cleanupState = "PENDING", errorCode = FileJobResume.REUPLOAD)
    }

    fun abandon(job: CloudJob): CloudJob {
        require(canChoose(job) && job.cleanupState == HELD)
        return job.copy(state = "CLEANUP_PENDING", cleanupState = "PENDING")
    }

    /** Only for an explicit, exclusively locked deletion. A staged upload loses its
     * owner at commit. Submitted objects remain protected without a completed result. */
    fun retireOnDeletion(job: CloudJob, completed: Boolean): Boolean {
        if (job.kind !in setOf("BACKFILL_ASR", "IDENTITY_BACKFILL") ||
            job.cleanupState !in setOf(HELD, "PENDING") || job.state.startsWith("RESTORED")) return false
        if (job.state in setOf("SUBMITTING", "UNKNOWN_SUBMISSION", "RUNNING")) return false
        if (job.requestId != null) return completed
        if (job.attempts == 0) return true
        return job.state == "REJECTED" || job.errorCode == "REJECTED" || job.errorCode.orEmpty().startsWith("FILE_ROSTER_REJECTED_") ||
            job.errorCode.orEmpty().startsWith("FILE_SUBMIT_HTTP_")
    }

    /** No bucket listing. Only owned terminal references are candidates. Even a stale
     * generation or a missing receipt is insufficient to release an in-flight request. */
    fun recover(job: CloudJob, completed: Boolean, remaining: Long?): CloudJob? {
        if (job.objectKey == null || job.configId == null || job.cleanupState !in setOf("PENDING", HELD) ||
            job.kind !in setOf("BACKFILL_ASR", "IDENTITY_BACKFILL")) return null
        if (job.cleanupState == HELD) return if (canChoose(job) && remaining == null) abandon(job) else null
        val terminal = when (job.state) {
            "SUCCEEDED" -> completed
            "FINISHED_WITH_ERROR", "CANCELLED", "REJECTED" -> completed || (job.requestId == null &&
                (job.attempts == 0 || job.state == "REJECTED" || job.errorCode.orEmpty().startsWith("FILE_ROSTER_REJECTED_") ||
                    job.errorCode.orEmpty().startsWith("FILE_SUBMIT_HTTP_")))
            else -> false
        }
        if (!terminal) return null
        return job.copy(state = "CLEANUP_PENDING", errorCode = if (job.state == "SUCCEEDED") null else job.errorCode ?: job.state)
    }
}
