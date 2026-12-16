package cn.anran.aiassistant.direct.diagnostics

import android.database.Cursor
import cn.anran.aiassistant.direct.capture.AudioRecoveryPolicy
import cn.anran.aiassistant.direct.capture.CaptureEventPolicy
import cn.anran.aiassistant.direct.capture.GapPolicy
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.VoiceSuggestionPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

/**
 * Room 28 operational records. Only project fields needed for diagnostics, never an entity or SELECT *.
 * Tables without a generation belong to the open database. Where an owner exists, check its generation
 * too. The caller fences the export against a store replacement and checks cancellation on every emit.
 */
internal object AppDatabaseLogs {
    fun write(store: LocalStore, generation: Long, salt: String, emit: (String, JSONObject) -> Unit): JSONObject {
        require(salt.isNotBlank())
        return Writer(store, generation, salt, emit).write()
    }

    private const val CURRENT = "t.generation=?"
    private const val STORE = ""
    private const val RECORDING = " LEFT JOIN recordings r ON r.id=t.recordingId"
    private const val TURN = " LEFT JOIN utterances u ON u.id=t.utteranceId LEFT JOIN recordings r ON r.id=u.recordingId"
    private const val LOGICAL = "COALESCE(NULLIF(r.logicalId,''),r.id)"
    private const val INGESTION = " LEFT JOIN analysis_runs a ON a.id=t.runId AND a.generation=t.generation" +
        " LEFT JOIN recordings r ON r.id=a.recordingId" +
        " LEFT JOIN logical_summary_jobs j ON substr(t.runId,1,8)='logical:' AND j.id=substr(t.runId,9) AND j.generation=t.generation"

    private class Field(val sql: String, val key: String, val read: (Cursor, Int) -> Any?)
    private val capital = Regex("[A-Z]")
    private fun key(name: String) = capital.replace(name) { "_" + it.value.lowercase() }
    private fun number(name: String, sql: String = "t.$name") = Field(sql, key(name)) { c, i ->
        if (c.getType(i) == Cursor.FIELD_TYPE_INTEGER) c.getLong(i) else null
    }
    private fun flag(name: String, sql: String = "t.$name") = Field(sql, key(name)) { c, i ->
        if (c.getType(i) == Cursor.FIELD_TYPE_INTEGER) when (c.getLong(i)) {
            1L -> true
            0L -> false
            else -> null
        } else null
    }
    private fun present(name: String, column: String) = flag(name, "t.$column IS NOT NULL AND t.$column<>''")
    private fun bounded(sql: String, max: Int) = "CASE WHEN length(CAST($sql AS BLOB))<=$max THEN $sql END"
    private fun code(name: String, choices: Set<String>) = Field(bounded("t.$name", 96), key(name)) { c, i ->
        c.getString(i)?.takeIf { it in choices } ?: "OTHER"
    }
    private fun code(name: String, vararg choices: String) = code(name, choices.toSet())
    private fun error(name: String = "error") = Field("substr(t.$name,1,192)", "failure") { c, i ->
        AppLogValues.failure(c.getString(i))
    }

    private class Writer(
        val store: LocalStore, val generation: Long, val salt: String, val emit: (String, JSONObject) -> Unit,
    ) {
        private val counts = JSONObject()
        private val failed = JSONArray()
        // Transcript rows frequently share a conversation and recording. Keep only a bounded working set.
        private val aliases = object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > 128
        }
        private fun ref(namespace: String, sql: String) = Field(bounded(sql, 512), namespace + "_ref") { c, i ->
            c.getString(i)?.takeIf { it.isNotBlank() }?.let { id ->
                val name = "$namespace:$id"
                aliases.getOrPut(name) { DiagnosticPolicy.alias(salt, name) }
            }
        }
        private val logical = ref("conversation", "t.logicalId")
        private val associated = ref("conversation", LOGICAL)
        private val recording = ref("recording", "t.recordingId")
        private val created = number("createdAt")
        private val updated = number("updatedAt")
        private val revision = number("revision")
        private val sourceRevision = number("sourceRevision")
        private val start = number("startSample")
        private val end = number("endSample")

        /** One cursor per section. No long write transaction, per-row DAO lookups, or log-sized lists. */
        private fun section(table: String, vararg fields: Field, join: String = "", filter: String = CURRENT) {
            val query = "SELECT " + fields.joinToString(",") { it.sql } + " FROM $table t" + join +
                if (filter == STORE) "" else " WHERE $filter"
            var rows = 0L
            var writing = false
            try {
                val db = store.openHelper.readableDatabase
                val cursor = if (filter == STORE) db.query(query) else db.query(query, arrayOf(generation))
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val event = JSONObject()
                        fields.forEachIndexed { i, field -> event.put(field.key, field.read(c, i) ?: JSONObject.NULL) }
                        writing = true
                        emit(table, event)
                        writing = false
                        rows++
                    }
                }
            } catch (e: Exception) {
                if (writing || e is CancellationException || e is InterruptedException) throw e
                failed.put(table)
            }
            counts.put(table, rows)
        }

        fun write(): JSONObject {
            capture()
            recognition()
            analysis()
            meetings()
            tasks()
            people()
            return JSONObject().put("counts", counts).put("unavailable", failed.length() != 0)
                .put("failed_modules", failed)
        }

        private fun capture() {
            section("capture_events", logical, recording, ref("run", "t.runId"),
                number("sequence"), number("observedAt"), number("elapsedAt"), number("omittedBefore"),
                code("mode", CaptureEventPolicy.modes), code("anchor", "NONE", "ATTACHED", "UNAVAILABLE"),
                code("scope", "LIVE", "RESTORED_HISTORY"), number("samples"),
                code("kind", CaptureEventPolicy.kinds),
                Field(bounded("t.detail", 4096), "observation") { c, i ->
                    AppLogValues.capture(c.getString(i - 1).orEmpty(), c.getString(i))
                })
            section("capture_gaps", logical, created, number("startedAt"), number("endedAt"), number("durationMs"),
                number("beforeSample"), number("afterSample"), code("reason", GapPolicy.reasons),
                code("state", GapPolicy.states), code("certainty", GapPolicy.certainties), revision)
            val endings = CaptureEventPolicy.reasons + setOf("ACTIVE", "IMPORTED_AUDIO", "RECOVERED_REVIEW",
                "RECOVERY_DEFERRED", "ORPHAN_RECOVERED_TIME_ESTIMATE")
            section("recordings", ref("conversation", "COALESCE(NULLIF(t.logicalId,''),t.id)"),
                ref("recording", "t.id"), number("startedAt"), number("endedAt"), number("samples"),
                code("endReason", endings + endings.map { "VOICE_SAMPLE_$it" }), filter = STORE)
            section("audio_recoveries", associated, created, updated, number("reviewedAt"),
                code("mode", AudioRecoveryPolicy.modes), code("state", AudioRecoveryPolicy.states),
                code("timeBasis", "KNOWN_RECORD_WALL", "FILE_MTIME_ESTIMATE", "UNCONFIRMED"),
                number("sourceBytes"), number("samples"), error(),
                join = " LEFT JOIN recordings r ON r.id=COALESCE(t.recordingId,t.targetRecordingId)")
        }

        private fun recognition() {
            section("cloud_jobs", associated, recording, created, start, end,
                code("kind", "BACKFILL_ASR", "IDENTITY_BACKFILL"), code("state", AppLogValues.jobs),
                number("attempts"), code("cleanupState", AppLogValues.cleanup), present("hasRequest", "requestId"),
                present("hasObject", "objectKey"), error("errorCode"), join = RECORDING)
            // The usage ledger has no generation. Resolve only known key shapes via primary-key lookups.
            section("cloud_usage", ref("conversation", "COALESCE(q.logicalId,$LOGICAL)"), created,
                code("provider", "volc_asr", "volc_voiceprint", "ark", "airtable"), code("kind", AppLogValues.usageKinds),
                code("unit", AppLogValues.units),
                Field(bounded("t.status", 96), "status") { c, i -> AppLogValues.usageStatus(c.getString(i)) },
                Field("t.quantity", "quantity") { c, i ->
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i).takeIf { it.isFinite() && it >= 0 }
                        else -> null
                    }
                },
                join = """
                    | LEFT JOIN cloud_jobs j ON substr(t.id,1,5)='file:' AND j.id=substr(t.id,6)
                    | LEFT JOIN voice_samples s ON substr(t.id,1,15)='voice-register:' AND s.id=substr(t.id,16)
                    | LEFT JOIN analysis_runs a ON instr(t.id,':')=65 AND a.id=substr(t.id,1,64)
                    | LEFT JOIN logical_summary_requests q ON substr(t.id,1,8)='logical:'
                    |   AND q.id=substr(t.id,9,instr(substr(t.id,9),':')-1)
                    | LEFT JOIN recordings r ON r.id=COALESCE(j.recordingId,s.recordingId,a.recordingId)
                """.trimMargin(),
                filter = "COALESCE(j.generation,s.generation,a.generation,q.generation,?1)=?1")
            section("voice_groups", created, code("state", "NEW", "CREATING", "READY", "REJECTED",
                "UNKNOWN", "UNKNOWN_REPLACED_BY_USER", "RESTORED_REFERENCE"), error())
            section("voice_samples", associated, created, number("reviewedAt"), number("submitAt"),
                number("deleteRequestedAt"), number("nextAttemptAt"), number("queryAttempts"),
                code("state", AppLogValues.samples), code("cleanupState", AppLogValues.cleanup),
                code("providerDeleteState", "NOT_REQUESTED", "SUBMITTING", "ACKNOWLEDGED_SOFT_DELETE",
                    "VERIFIED_NOT_LISTED", "NO_PROVIDER_ID_CREATED", "RESTORED_EXTERNAL_REFERENCE_UNCONFIRMED"),
                error(), join = RECORDING)
            section("voice_suggestions", associated, created, updated, sourceRevision, number("assignmentRevision"),
                code("origin", "LIVE_CORRECTION", "HISTORY_EXPLICIT", "HISTORY_SAMPLE_WINDOW"),
                code("state", VoiceSuggestionPolicy.states), error("reason"), join = RECORDING)
        }

        private fun analysis() {
            section("analysis_runs", associated, recording, created, number("configRevision"),
                code("kind", "REALTIME", "SUMMARY"), code("state", AppLogValues.analysis), error(), join = RECORDING)
            section("logical_summary_jobs", logical, created, updated, number("configRevision"),
                code("state", SelectedSummaryDiagnostics.State.entries.map { it.name }.toSet()),
                Field("substr(t.error,1,192)", "failure") { c, i ->
                    SelectedSummaryDiagnostics.report(c.getString(i - 1).orEmpty(), c.getString(i), 0L, null)
                        .getString("reason")
                })
            section("logical_summary_requests", logical, created, number("submittedAt"), number("attempts"),
                number("configRevision"), code("kind", "MAP", "REDUCE", "FINAL"), code("state", AppLogValues.analysis),
                Field("substr(t.error,1,192)", "failure") { c,i ->
                    val raw=c.getString(i)
                    cn.anran.aiassistant.direct.summary.SummaryOutputIssue.of(raw)?.let{"VALIDATION_"+it.name}
                        ?: AppLogValues.failure(raw)
                })
            section("rule_alerts", logical, recording, created, number("expiresAt"), sourceRevision,
                code("state", "ACTIVE", "PREVIEW", "DISMISSED", "STALE", "RESTORED_REVIEW", "HISTORY_ONLY"),
                code("level", "NORMAL", "IMPORTANT", "URGENT"), code("channel", "TEXT", "HAPTIC", "PRIVATE_AUDIO"),
                code("deliveryStatus", AppLogValues.delivery), present("hasFeedback", "feedback"))
            section("context_suggestions", associated, created, code("kind", "SCENE", "INDUSTRY"),
                code("status", "PENDING", "APPLYING", "APPLIED", "UNKNOWN_APPLY", "REJECTED", "STALE", "DISMISSED", "REVOKED"),
                number("configRevision"), number("appliedRevision"), join = RECORDING)
        }

        private fun meetings() {
            section("meeting_assistant_turns", logical, recording, created, sourceRevision, start, end,
                code("delivery", "PENDING", "TEXT_ONLY", "SENT", "INTERRUPTED", "UNKNOWN"),
                code("sourceKind", "KEYWORD", "NAMED", "CONTEXTUAL"), number("playbackFrom"), number("playbackUntil"),
                number("searchedAt"), present("continuation", "continuationSource"), filter = STORE)
            section("meeting_bookmarks", logical, recording, created, number("sample"), filter = STORE)
            section("conversation_edits", logical, recording, created, sourceRevision,
                code("kind", "TITLE_OVERRIDE", "TEXT", "IDENTITY"))
            section("conversation_mind_maps", logical, updated, revision, filter = STORE)
            section("logical_history_state", logical, number("pinnedAt"), number("favoritedAt"), filter = STORE)
            section("utterances", associated, recording, number("recordingStartedAt", "r.startedAt"),
                start, end, revision, flag("final"), flag("hidden"), present("corrected", "overrideText"),
                join = RECORDING, filter = STORE)
            section("transcript_revisions", associated, created, revision, code("actor", "CLOUD_ASR", "HUMAN",
                "CLOUD_ASR_WAKE", "ASSISTANT_PLAYBACK_ECHO"), join = TURN, filter = STORE)
            val source = code("source", "CLOUD_STREAM", "CLOUD_FILE", "HUMAN", "CLOUD_CONFLICT", "RESTORED_CLOUD_HISTORY")
            val state = code("state", "UNKNOWN", "CONFIRMED", "CLOUD_CANDIDATE", "STALE")
            section("identity_assignments", associated, created, sourceRevision, revision, source, state, join = TURN)
            section("identity_revisions", associated, created, source, state,
                join = TURN + " LEFT JOIN identity_assignments i ON i.utteranceId=t.utteranceId",
                filter = "i.generation IS NULL OR i.generation=?")
        }

        private fun tasks() {
            val statuses = setOf("TODO", "DOING", "DONE", "CANCELLED")
            val owner = " LEFT JOIN user_tasks o ON o.id=t.taskId LEFT JOIN recordings r ON r.id=o.recordingId"
            section("task_candidates", associated, created, sourceRevision,
                code("status", "PENDING", "ACCEPTED", "REJECTED", "DISMISSED", "STALE"), join = RECORDING)
            section("user_tasks", associated, created, updated, revision, code("status", statuses), flag("deleted"), join = RECORDING)
            section("task_progress_events", associated, created, number("taskRevision"), number("ruleRevision"),
                code("fromStatus", statuses), code("toStatus", statuses), flag("restored"), join = RECORDING)
            section("task_progress_rules", associated, number("armedAt"), revision, flag("allowStart"),
                flag("allowComplete"), join = owner, filter = "t.generation=? AND (o.generation IS NULL OR o.generation=t.generation)")
            section("task_revisions", associated, created, revision, code("actor", "HUMAN_ACCEPT", "HUMAN_RECONFIRM_SOURCE",
                "HUMAN_EDIT", "HUMAN_DELETE", "SYSTEM_CALENDAR", "SOURCE_DELETED", "AUTO_PROGRESS"),
                join = owner, filter = "o.generation IS NULL OR o.generation=?")
            section("task_ingestions", ref("conversation", "COALESCE(j.logicalId,$LOGICAL)"), created, join = INGESTION)
        }

        private fun people() {
            section("person_merges", created, number("undoneAt"))
            section("person_contexts", created, updated, number("approvedAt"), revision,
                code("state", "ENABLED", "DISABLED", "STALE", "RESTORED_REVIEW"))
            section("person_context_revisions", created, revision,
                code("actor", "HUMAN_APPROVE_FIELDS", "HUMAN_DISABLE", "PERSON_OR_MERGE_CHANGED",
                    "RESTORED_HISTORY|HUMAN_APPROVE_FIELDS", "RESTORED_HISTORY|HUMAN_DISABLE", "RESTORED_HISTORY|PERSON_OR_MERGE_CHANGED"))
            section("person_relation_events", created, code("action", "CREATED", "EDITED", "REMOVED", "ACCEPTED_CREATED",
                "ACCEPTED_LINKED", "RETAINED_CONFLICT"), filter = STORE)
            section("person_relation_merges", created, number("endedAt"),
                code("ending", "UNDONE", "RELATION_UPDATED", "RELATION_REMOVED", "PERSON_SCOPE_CHANGED"), filter = STORE)
            section("profile_candidates", ref("conversation", "COALESCE(j.logicalId,$LOGICAL)"),
                created, number("lastEvidenceAt"), revision, code("originKind", "REALTIME", "LOGICAL"),
                code("state", "PENDING", "ACCEPTED", "REJECTED", "ARCHIVED", "STALE", "RESTORED_REVIEW", "SOURCE_DELETED"),
                join = INGESTION)
            section("profile_facts", created, updated, revision, flag("deleted"),
                code("evidenceState", "VALID", "CONFLICT", "NEEDS_REVIEW", "RESTORED_REVIEW", "SOURCE_DELETED"))
            section("profile_reviews", created, code("actor", "MODEL_PROPOSAL", "HUMAN_ACCEPT", "HUMAN_REJECT",
                "ARCHIVE_30_DAYS", "SOURCE_CHANGED", "CONFLICT_DETECTED", "HUMAN_ATTACH_EVIDENCE", "HUMAN_REOPEN_HISTORY",
                "HUMAN_REMOVE_FACT", "HUMAN_EDIT_FACT", "HUMAN_RESOLVE_CONFLICT", "RESTORED_HISTORY"))
            section("profile_ingestions", ref("conversation", "COALESCE(j.logicalId,$LOGICAL)"), created, join = INGESTION)
        }
    }
}
