package cn.anran.aiassistant.direct.diagnostics

import android.content.Context
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.identity.ConversationSpeaker
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import cn.anran.aiassistant.direct.identity.HistorySpeakerPolicy
import cn.anran.aiassistant.direct.identity.IdentityPolicy
import cn.anran.aiassistant.direct.identity.SpeakerAttributionPolicy
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable

internal object VoiceDiagnostics {
    internal fun safeJobCode(value:String?):String = when {
        value.isNullOrBlank() -> ""
        value in AppLogValues.jobs || value in AppLogValues.cleanup || value == "UPLOAD_FAILED" -> value
        else -> "REDACTED"
    }

    private const val REQUEST_LIMIT = 24
    private const val CONVERSATION_LIMIT = 4
    private const val TURN_LIMIT = 1500
    private const val SELECTED_TURN_LIMIT = 3000
    private const val ROW_LIMIT = 24

    enum class FileDelivery { COMPLETED_RESPONSE, ACCEPTED, REJECTED, UNCERTAIN, NO_SUBMISSION_EVIDENCE }
    enum class Registration { READY, PENDING_OR_UNVERIFIED, OTHER }
    enum class Basis {
        HUMAN, HUMAN_ANONYMOUS, CLOUD_ATTRIBUTED, SAME_RECORDING_GROUP, SHORT, UNLOCATED, PROVISIONAL,
        TIMESTAMP_CONFLICT, CLOUD_DISAGREEMENT, IDENTITY_UNAVAILABLE, NUMBERED_SPEAKER, UNCONFIRMED, LOCAL_ACOUSTIC_OVERLAP,
        LOCAL_SHORT_NAME_CONFLICT, ASSISTANT_PLAYBACK, ACOUSTIC_GROUP_ACROSS_REQUESTS, ACOUSTIC_GROUP_ACROSS_FILES,
    }

    /** One acknowledged stream per physical recording. No provider or sample identity is stored. */
    fun recordStreamAcknowledgement(context: Context, recording: String, generation: Long, epoch: String, start: Long, count: Int) {
        if (start < 0 || count !in 0..50) return
        val store = LocalStore.get(context)
        LocalStore.writes.execute {
            runCatching {
                OperationGate.shared {
                    store.runInTransaction {
                        if (context.getSharedPreferences("settings", 0).getLong("generation", 0) != generation ||
                            store.recordings().find(recording) == null
                        ) return@runInTransaction
                        store.maintenance().put(LocalMeta(streamKey(generation, recording), "$epoch:$start:$count"))
                    }
                }
            }
        }
    }

    fun streamKey(generation: Long, recording: String) = "voice-diag-stream:$generation:$recording"

    fun registration(state: String) = when (state) {
        "READY" -> Registration.READY
        "QUEUED", "PREPARING", "UPLOADING", "SUBMITTING", "VERIFYING",
        "WAITING_CONFIG", "WAITING_AUTH", "WAITING_STORAGE", "WAITING_GROUP",
        "UNKNOWN_SUBMISSION", "UNKNOWN_REVIEW_REQUIRED", "NEEDS_REVIEW" -> Registration.PENDING_OR_UNVERIFIED
        else -> Registration.OTHER
    }

    fun fileDelivery(state: String, requestPresent: Boolean, usage: String?) = when {
        usage == "COMPLETED_ESTIMATE" && requestPresent -> FileDelivery.COMPLETED_RESPONSE
        usage == "REJECTED_NO_BILLING_ASSERTION" || state == "REJECTED" -> FileDelivery.REJECTED
        requestPresent && state in setOf("RUNNING", "RESULT_SAVED") -> FileDelivery.ACCEPTED
        requestPresent -> FileDelivery.UNCERTAIN
        else -> FileDelivery.NO_SUBMISSION_EVIDENCE
    }

    fun basis(row: Utterance, decision: HistorySpeakerDecision, assignment: IdentityAssignment?, generation: Long, conflict: Boolean) = when {
        !TranscriptReducer.hasAudioAnchor(row) -> Basis.UNLOCATED
        !row.final -> Basis.PROVISIONAL
        decision.inheritedFrom.isNotEmpty() -> Basis.SAME_RECORDING_GROUP
        decision.speaker is ConversationSpeaker.Person -> if (assignment?.source == "HUMAN") Basis.HUMAN else Basis.CLOUD_ATTRIBUTED
        IdentityPolicy.manualAnchor(row, assignment, generation) && assignment?.personId == null -> Basis.HUMAN_ANONYMOUS
        decision.overlapsAssistantPlayback -> Basis.ASSISTANT_PLAYBACK
        decision.simultaneousSpeech -> Basis.LOCAL_ACOUSTIC_OVERLAP
        decision.withheldByLocalReview -> Basis.LOCAL_SHORT_NAME_CONFLICT
        conflict -> Basis.TIMESTAMP_CONFLICT
        IdentityPolicy.cloudConflict(row, assignment, generation) -> Basis.CLOUD_DISAGREEMENT
        decision.supportedGroup && decision.speaker is ConversationSpeaker.Cluster && decision.speaker.tag < 0 -> Basis.NUMBERED_SPEAKER
        assignment?.personId != null -> Basis.IDENTITY_UNAVAILABLE
        decision.supportedGroup && decision.speaker is ConversationSpeaker.Cluster && decision.speaker.recording != row.recordingId ->
            Basis.ACOUSTIC_GROUP_ACROSS_FILES
        decision.supportedGroup && decision.speaker is ConversationSpeaker.Cluster && decision.speaker.epoch != row.epoch ->
            Basis.ACOUSTIC_GROUP_ACROSS_REQUESTS
        decision.supportedGroup -> Basis.NUMBERED_SPEAKER
        row.endSample - row.startSample < SpeakerAttributionPolicy.MIN_SAMPLES -> Basis.SHORT
        else -> Basis.UNCONFIRMED
    }

    fun displayCounts(decisions: Collection<HistorySpeakerDecision>): JSONObject {
        val people = decisions.mapNotNull { it.speaker as? ConversationSpeaker.Person }.toSet()
        val groups = decisions.filter(HistorySpeakerDecision::supportedGroup)
            .mapNotNull { it.speaker as? ConversationSpeaker.Cluster }.toSet()
        return JSONObject().put("named_people", people.size).put("numbered_groups", groups.size)
    }

    fun snapshot(context: Context, store: LocalStore, generation: Long, salt: String, includeHistory: Boolean,
                 voiceConversation: String? = null): JSONObject {
        if (!includeHistory) return JSONObject().put("scope", "LIVE_ONLY")
        return store.runInTransaction(Callable {
            val db = store.openHelper.readableDatabase
            var ready = 0
            var waiting = 0
            db.query("SELECT state,COUNT(*) FROM voice_samples WHERE generation=? AND deleteRequestedAt IS NULL GROUP BY state", arrayOf(generation)).use { c ->
                while (c.moveToNext()) when (registration(c.getString(0))) {
                    Registration.READY -> ready = c.getInt(1)
                    Registration.PENDING_OR_UNVERIFIED -> waiting += c.getInt(1)
                    Registration.OTHER -> Unit
                }
            }
            val roster = if (ready <= 200) runCatching { VoiceIdentity.roster(context, reportStatus = false).size }.getOrNull() else null
            val requests = JSONArray()
            db.query(
                "SELECT j.id,j.recordingId,j.kind,j.state,j.requestId IS NOT NULL,j.voiceRoster,u.status,j.startSample,j.endSample,j.errorCode,j.attempts,j.cleanupState FROM cloud_jobs j JOIN recordings r ON r.id=j.recordingId LEFT JOIN cloud_usage u ON u.id='file:'||j.id AND u.provider='volc_asr' AND u.kind IN ('file_audio','file_identity_audio') WHERE j.generation=? AND j.kind IN ('BACKFILL_ASR','IDENTITY_BACKFILL') AND j.state NOT LIKE 'RESTORED%' AND j.state!='SPLIT' AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND (? IS NULL OR COALESCE(NULLIF(r.logicalId,''),r.id)=?) ORDER BY j.createdAt DESC,j.id DESC LIMIT 24",
                arrayOf(generation, voiceConversation, voiceConversation),
            ).use { c ->
                while (c.moveToNext() && requests.length() < REQUEST_LIMIT) {
                    val delivery = fileDelivery(c.getString(3), c.getInt(4) != 0, c.getString(6))
                    val count = if (delivery == FileDelivery.NO_SUBMISSION_EVIDENCE) null else
                        runCatching { JSONArray(c.getString(5)).length().takeIf { it in 0..50 } }.getOrNull()
                    val now = System.currentTimeMillis()
                    val job = store.speech().job(c.getString(0))
                    val retry = job?.let { cn.anran.aiassistant.direct.cloud.FileQueuePolicy.retryAt(store,it,now) }
                    requests.put(JSONObject()
                        .put("age_seconds",job?.let { (now-it.createdAt).coerceAtLeast(0)/1000 } ?: JSONObject.NULL)
                        .put("retry_in_ms",retry?.minus(now) ?: 0L)
                        .put("request_ref", ref(salt, "file", c.getString(0)))
                        .put("recording_ref", ref(salt, "recording", c.getString(1))).put("kind", c.getString(2))
                        .put("state", safeJobCode(c.getString(3))).put("error", AppLogValues.failure(c.getString(9)))
                        .put("attempts", c.getInt(10)).put("cleanup", safeJobCode(c.getString(11)))
                        .put("delivery", delivery.name).put("request_sample_count", count ?: JSONObject.NULL)
                        .put("start_ms", c.getLong(7).coerceAtLeast(0) / 16).put("end_ms", c.getLong(8).coerceAtLeast(0) / 16))
                }
            }
            val logicals = mutableListOf<String>()
            val selected = if (voiceConversation == null) db.query(
                "SELECT COALESCE(NULLIF(logicalId,''),id) AS logical FROM recordings WHERE endReason NOT LIKE 'VOICE_SAMPLE%' GROUP BY logical ORDER BY MAX(startedAt) DESC,logical DESC LIMIT 4",
            ) else db.query(
                "SELECT COALESCE(NULLIF(logicalId,''),id) AS logical FROM recordings WHERE endReason NOT LIKE 'VOICE_SAMPLE%' AND COALESCE(NULLIF(logicalId,''),id)=? LIMIT 1",
                arrayOf(voiceConversation),
            )
            selected.use { c -> while (c.moveToNext() && logicals.size < CONVERSATION_LIMIT) logicals += c.getString(0) }
            val turnLimit = if (voiceConversation == null) TURN_LIMIT else SELECTED_TURN_LIMIT
            val conversations = JSONArray(logicals.map { conversation(context, store, it, generation, salt, turnLimit) })
            JSONObject().put("scope", if (voiceConversation == null) "RECENT_HISTORY" else "SELECTED_CONVERSATION")
                .put("policy_version", 2)
                .put("ready_samples", ready).put("registration_pending_or_unknown", waiting)
                .put("available_for_next_request", roster ?: JSONObject.NULL)
                .put("file_requests", requests).put("conversations", conversations)
        })
    }

    private fun conversation(context: Context, store: LocalStore, logical: String, generation: Long, salt: String,
                             turnLimit: Int): JSONObject {
        val info = JSONObject().put("conversation_ref", ref(salt, "conversation", logical))
        val streams = JSONArray()
        // The latest locally observed acknowledgement for each of the most recent physical recordings.
        val db = store.openHelper.readableDatabase
        val visibleCount = db.query(
            """WITH recording_scope AS (
                 SELECT id,samples FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?
                   AND endReason NOT LIKE 'VOICE_SAMPLE%'
               ), visible_turns AS (
                 SELECT u.id,u.recordingId,u.epoch,u.startSample,u.endSample,u.final,r.samples
                 FROM utterances u JOIN recording_scope r ON r.id=u.recordingId WHERE u.hidden=0
               ), source_epochs AS (
                 SELECT u.epoch,COUNT(*) AS turns FROM visible_turns u
                 WHERE u.final=1 AND u.startSample>=0 AND u.endSample>u.startSample AND u.endSample<=u.samples
                   AND u.id!=(u.epoch||':draft') AND instr(u.id,u.epoch||':draft:')!=1
                 GROUP BY u.recordingId,u.epoch
               )
               SELECT (SELECT COUNT(*) FROM recording_scope), COALESCE(SUM(turns),0),
                 COUNT(CASE WHEN length(epoch)=36 AND substr(epoch,9,1)='-' AND substr(epoch,14,1)='-'
                   AND substr(epoch,19,1)='-' AND substr(epoch,24,1)='-'
                   AND length(replace(epoch,'-',''))=32 AND replace(epoch,'-','') NOT GLOB '*[^0-9a-f]*'
                   THEN 1 END),
                 COUNT(CASE WHEN instr(epoch,'backfill:')=1 THEN 1 END), (SELECT COUNT(*) FROM visible_turns)
               FROM source_epochs""".trimIndent(), arrayOf(logical),
        ).use { row ->
            check(row.moveToFirst())
            info.put("source_counts", JSONObject().put("recording_fragments", row.getLong(0))
                .put("final_audio_turns", row.getLong(1)).put("realtime_streams_with_final_turns", row.getLong(2))
                .put("file_jobs_with_final_turns", row.getLong(3)))
            row.getLong(4)
        }
        db.query(
            "SELECT r.id,m.value FROM recordings r JOIN local_meta m ON m.id=?||r.id WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND r.endReason NOT LIKE 'VOICE_SAMPLE%' ORDER BY r.startedAt DESC,r.id DESC LIMIT 16",
            arrayOf("voice-diag-stream:$generation:", logical),
        ).use { c ->
            while (c.moveToNext()) {
                val fields = c.getString(1).split(':')
                if (fields.size != 3 || fields[0].isBlank()) continue
                val start = fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: continue
                val count = fields[2].toIntOrNull()?.takeIf { it in 0..50 } ?: continue
                streams.put(JSONObject().put("recording_ref", ref(salt, "recording", c.getString(0)))
                    .put("stream_ref", ref(salt, "stream", fields[0])).put("start_ms", start / 16)
                    .put("request_sample_count", count))
            }
        }
        info.put("acknowledged_streams", streams)
        if (visibleCount > turnLimit) return info.put("attribution_scope", "OVER_LIMIT")
        val rows = store.business().transcriptForDiagnostic(logical, turnLimit)
        val assignments = store.business().historyAssignmentsNow(logical, generation).associateBy { it.utteranceId }
        val conflicts = store.speech().speakerConflictsNow(logical).toSet()
        val groupEvidence = mutableMapOf<HistorySpeakerPolicy.GroupEvidence, Int>()
        val decisions = VoiceIdentity.historySpeakers(context, store, rows, assignments, conflicts, generation) { result ->
            groupEvidence[result] = groupEvidence.getOrDefault(result, 0) + 1
        }
        val timeline = rows.map { row -> row to basis(row, decisions.getValue(row.id), assignments[row.id], generation, row.id in conflicts) }
        val cloudSources = timeline.asSequence().filter { it.second == Basis.CLOUD_ATTRIBUTED }
            .groupingBy { (row, _) ->
                when (assignments[row.id]?.source) {
                    "CLOUD_STREAM" -> "realtime_assignment"
                    "CLOUD_FILE" -> "file_assignment"
                    else -> "other_assignment"
                }
            }.eachCount()
        val evidenceCounts = JSONObject()
        HistorySpeakerPolicy.GroupEvidence.entries.forEach { evidenceCounts.put(it.name, groupEvidence.getOrDefault(it, 0)) }
        val counts = JSONObject()
        timeline.groupingBy { it.second }.eachCount().forEach { (kind, count) -> counts.put(kind.name, count) }
        val entries = JSONArray(timeline.takeLast(ROW_LIMIT).map { (row, kind) ->
            val decision = decisions.getValue(row.id)
            val located = TranscriptReducer.hasAudioAnchor(row)
            val id = when (val speaker = decision.speaker) {
                is ConversationSpeaker.Cluster -> {
                    val original = "${speaker.recording}:${speaker.epoch}:${speaker.tag}"
                    val scoped = if (speaker.continuityStart == 0L) original else "$original:${speaker.continuityStart}"
                    ref(salt, "group", scoped)
                }
                is ConversationSpeaker.Isolated -> ref(salt, "group", speaker.id)
                else -> JSONObject.NULL
            }
            JSONObject().put("turn_ref", ref(salt, "turn", row.id))
                .put("recording_ref", ref(salt, "recording", row.recordingId))
                .put("start_ms", if (located) row.startSample / 16 else JSONObject.NULL)
                .put("end_ms", if (located) row.endSample / 16 else JSONObject.NULL)
                .put("basis", kind.name).put("speaker_group_ref", id)
                .put("anchors", JSONArray(decision.inheritedFrom.map { ref(salt, "turn", it) }))
        })
        return info.put("attribution_scope", "FULL_TRANSCRIPT").put("counts", counts)
            .put("cloud_assignment_sources", JSONObject().apply {
                for (key in listOf("realtime_assignment", "file_assignment", "other_assignment")) put(key, cloudSources.getOrDefault(key, 0))
            }).put("group_evidence_counts", evidenceCounts)
            .put("history_display_counts", displayCounts(decisions.values)).put("turns", entries)
            .put("turns_omitted", (timeline.size - entries.length()).coerceAtLeast(0))
    }

    private fun ref(salt: String, domain: String, value: String) = DiagnosticPolicy.alias(salt, "$domain:$value")
}
