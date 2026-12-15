package cn.anran.aiassistant.direct.data

import androidx.sqlite.db.SupportSQLiteDatabase
import cn.anran.aiassistant.direct.cloud.FileProviderConfiguration
import cn.anran.aiassistant.direct.domain.ProfileCandidateCodec
import cn.anran.aiassistant.direct.domain.ProfileRecordPolicy
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import org.json.JSONObject

/** All selectors are evaluated before their referenced tables are cleaned up. */
internal class ConversationDeletionData(private val store: LocalStore, private val logical: String) {
    private val database: SupportSQLiteDatabase = store.openHelper.writableDatabase
    private val recordings = "SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?"
    private val turns = "SELECT id FROM utterances WHERE recordingId IN ($recordings)"
    private val runs = "SELECT id FROM analysis_runs WHERE recordingId IN ($recordings) UNION ALL SELECT 'logical:'||id FROM logical_summary_jobs WHERE logicalId=?"

    private fun execute(sql: String) = database.execSQL(sql, Array(sql.count { it == '?' }) { logical })

    private fun strings(sql: String): Set<String> = database.query(sql, Array(sql.count { it == '?' }) { logical }).use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    fun classifyRegistrations(sampleAllowed: (VoiceSample) -> Boolean, retain: (VoiceSample, Boolean) -> Unit): List<String> {
        check(store.inTransaction())
        return strings("SELECT id FROM voice_samples WHERE recordingId IN ($recordings) AND ${registeredSample()}")
            .filter { id ->
                val sample = checkNotNull(store.voices().sample(id))
                val wait = store.maintenance().value(FileProviderConfiguration.voiceWaitKey(sample))
                val allowed = FileProviderConfiguration.matchingWasReady(sample, wait) && sampleAllowed(sample)
                retain(sample, allowed)
                !allowed
            }
    }

    fun erase(now: Long, disabledSamples: List<String>) {
        check(store.inTransaction())
        val recordingIds = strings(recordings)
        check(recordingIds.isNotEmpty())
        val turnIds = strings(turns)
        val runIds = strings(runs)
        val removedProgress = strings("SELECT id FROM task_progress_events WHERE recordingId IN ($recordings) OR sourceId IN ($turns)")
        detachTasks(now, recordingIds, turnIds, runIds, removedProgress)
        detachProfiles(now, recordingIds, turnIds, runIds)

        execute("DELETE FROM conversation_edits WHERE logicalId=?")
        execute("DELETE FROM meeting_bookmarks WHERE logicalId=?")
        execute("DELETE FROM task_progress_events WHERE recordingId IN ($recordings) OR sourceId IN ($turns)")
        execute("DELETE FROM task_candidates WHERE recordingId IN ($recordings) OR sourceId IN ($turns) OR runId IN ($runs)")
        for (table in listOf("task_ingestions", "profile_ingestions")) execute("DELETE FROM $table WHERE runId IN ($runs)")
        execute("DELETE FROM analysis_search WHERE recordingId IN ($recordings) OR runId IN ($runs)")
        execute("DELETE FROM context_suggestions WHERE recordingId IN ($recordings) OR runId IN ($runs) OR sourceId IN ($turns)")
        execute("DELETE FROM rule_alerts WHERE logicalId=? OR recordingId IN ($recordings) OR sourceId IN ($turns)")
        for (table in listOf("identity_assignments", "identity_revisions", "transcript_revisions")) execute("DELETE FROM $table WHERE utteranceId IN ($turns)")
        execute("DELETE FROM voice_suggestions WHERE recordingId IN ($recordings) OR utteranceId IN ($turns)")
        execute("DELETE FROM identity_assignments WHERE source!='HUMAN' AND sampleId IN (SELECT id FROM voice_samples WHERE recordingId IN ($recordings) AND NOT (${registeredSample()}))")
        execute("DELETE FROM voice_samples WHERE recordingId IN ($recordings) AND NOT (${registeredSample()})")
        execute("UPDATE voice_samples SET recordingId='',startSample=0,endSample=0,quality='{}',pcmHash='' WHERE recordingId IN ($recordings)")
        for (id in disabledSamples) {
            val sample = checkNotNull(store.voices().sample(id))
            VoiceIdentity.keepMatchingDisabledAfterDeletion(store, sample)
            database.execSQL("UPDATE voice_samples SET state='SOURCE_DELETED_DISABLED' WHERE id=? AND state!='WAITING_CONFIG'", arrayOf(id))
        }
        execute("DELETE FROM capture_gaps WHERE logicalId=? OR beforeRecordingId IN ($recordings) OR afterRecordingId IN ($recordings)")
        execute("DELETE FROM capture_events WHERE logicalId=? OR recordingId IN ($recordings)")
        execute("DELETE FROM meeting_assistant_turns WHERE logicalId=? OR recordingId IN ($recordings) OR sourceId IN ($turns)")
        // An independent saved copy belongs to another session. Keep its playback proof while erasing the deleted session's source pointer.
        execute("UPDATE audio_recoveries SET recordingId=NULL,sourceRelative='recovered/'||id||'.wav',evidence='{}' WHERE recordingId IN ($recordings) AND targetRecordingId IN (SELECT id FROM recordings WHERE id NOT IN ($recordings)) AND mode='USER_INDEPENDENT' AND state IN ('COMMITTED','RESTORED_HISTORY') AND copySha256 IS NOT NULL")
        execute("DELETE FROM audio_recoveries WHERE recordingId IN ($recordings) OR targetRecordingId IN ($recordings)")
        // Clear only per-job scheduling/numbering hints while the job IDs are still available.
        execute("DELETE FROM local_meta WHERE id IN (SELECT 'asr-poll:'||id FROM cloud_jobs WHERE recordingId IN ($recordings))")
        execute("DELETE FROM local_meta WHERE id IN (SELECT 'file-retry:'||id FROM cloud_jobs WHERE recordingId IN ($recordings))")
        execute("DELETE FROM local_meta WHERE id IN (SELECT 'file-numbered:'||id FROM cloud_jobs WHERE recordingId IN ($recordings))")
        execute("DELETE FROM local_meta WHERE id IN (SELECT 'file-no-hints:'||id FROM cloud_jobs WHERE recordingId IN ($recordings))")
        for (table in listOf("utterances", "cloud_jobs", "analysis_runs")) execute("DELETE FROM $table WHERE recordingId IN ($recordings)")
        for (table in listOf("logical_summary_requests", "logical_summary_jobs", "logical_history_state", "conversation_mind_maps", "session_metadata")) {
            execute("DELETE FROM $table WHERE logicalId=?")
        }
        execute("DELETE FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?")
    }

    // Keep the snapshot ID sets distinct from the SQL selectors. IDs are data, never SQL fragments.
    private fun detachTasks(now: Long, recordingIds: Set<String>, turnIds: Set<String>, runIds: Set<String>, progressIds: Set<String>) {
        val current = strings("SELECT id FROM user_tasks WHERE recordingId IN ($recordings) OR sourceId IN ($turns)")
        val fromProgress = strings("SELECT DISTINCT taskId FROM task_progress_events WHERE recordingId IN ($recordings) OR sourceId IN ($turns)")
        var after = 0L
        while (true) {
            val batch = database.query("SELECT id,snapshot FROM task_revisions WHERE id>? ORDER BY id LIMIT 100", arrayOf(after)).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getLong(0) to rows.getString(1)) }
            }
            if (batch.isEmpty()) break
            for ((id, value) in batch) {
                val snapshot = JSONObject(value)
                if (snapshot.optString("progress_event_id") in progressIds) {
                    database.execSQL("DELETE FROM task_revisions WHERE id=?", arrayOf(id))
                } else if (snapshot.optString("recordingId") in recordingIds || snapshot.optString("sourceId") in turnIds || snapshot.optString("accepted_run_id") in runIds) {
                    for (field in listOf("recordingId", "sourceId", "sourceRevision", "dueText")) snapshot.put(field, JSONObject.NULL)
                    snapshot.put("quote", "").put("evidenceState", "SOURCE_DELETED").remove("accepted_run_id")
                    database.execSQL("UPDATE task_revisions SET snapshot=? WHERE id=?", arrayOf(snapshot.toString(), id))
                }
            }
            after = batch.last().first
        }
        for (id in current + fromProgress) {
            val old = store.business().task(id) ?: continue
            val revised = if (id in current) old.copy(recordingId = null, sourceId = null, sourceRevision = null, quote = "", dueText = null, evidenceState = "SOURCE_DELETED") else old
            val next = revised.copy(revision = Math.addExact(old.revision, 1), updatedAt = maxOf(old.updatedAt, now))
            store.business().update(next)
            store.business().revision(TaskRevision(taskId = id, revision = next.revision, snapshot = TaskRepository.json(next).toString(), actor = "SOURCE_DELETED"))
        }
    }

    private fun detachProfiles(now: Long, recordingIds: Set<String>, turnIds: Set<String>, runIds: Set<String>) {
        fun mentions(snapshot: String?): Boolean = snapshot?.let(ProfileCandidateCodec::decode)?.proposal?.evidence.orEmpty().any {
            it.recordingId in recordingIds || it.sourceId in turnIds
        }
        var reviewAfter = ""
        while (true) {
            val batch = database.query("SELECT id,beforeSnapshot,afterSnapshot,provenance FROM profile_reviews WHERE id>? ORDER BY id LIMIT 100", arrayOf(reviewAfter)).use { rows ->
                buildList { while (rows.moveToNext()) add(List(4) { rows.getString(it) }) }
            }
            if (batch.isEmpty()) break
            for ((id, before, after, provenance) in batch) {
                val source = JSONObject(provenance)
                if (mentions(before) || mentions(after) || listOf("before", "after").any { source.optJSONObject(it)?.optString("run_id") in runIds }) {
                    database.execSQL("DELETE FROM profile_reviews WHERE id=?", arrayOf(id))
                }
            }
            reviewAfter = batch.last()[0]
        }
        var after = ""
        while (true) {
            val batch = store.profiles().page(after)
            if (batch.isEmpty()) break
            for (row in batch) {
                if (row.runId !in runIds && !mentions(row.snapshot)) continue
                database.execSQL("DELETE FROM profile_reviews WHERE candidateId=?", arrayOf(row.id))
                if (store.profiles().candidateFacts(row.id).isEmpty()) {
                    database.execSQL("DELETE FROM profile_facts WHERE candidateId=?", arrayOf(row.id))
                    database.execSQL("DELETE FROM profile_candidates WHERE id=?", arrayOf(row.id))
                } else {
                    store.profiles().update(ProfileRecordPolicy.detach(row))
                    database.execSQL("UPDATE profile_facts SET evidenceState='SOURCE_DELETED',revision=revision+1,updatedAt=MAX(updatedAt,?) WHERE candidateId=?", arrayOf(now, row.id))
                }
            }
            after = batch.last().id
        }
    }

    companion object {
        // Verified registrations no longer need the raw recording. Keep their permission and remote cleanup state.
        fun registeredSample(columnPrefix: String = "voice_samples.") =
            "${columnPrefix}providerId IS NOT NULL AND ${columnPrefix}providerId!='' AND ${columnPrefix}deleteRequestedAt IS NULL AND (" +
                "${columnPrefix}state='READY' OR (${columnPrefix}state='WAITING_CONFIG' AND EXISTS (SELECT 1 FROM local_meta AS m WHERE m.id='voice-config-resume:'||${columnPrefix}generation||':'||${columnPrefix}id AND substr(m.value,1,instr(m.value,char(10))-1)='READY')) OR " +
                "(${columnPrefix}state IN ('WAITING_CONFIG','WAITING_AUTH','WAITING_STORAGE','NEEDS_REVIEW') AND EXISTS (SELECT 1 FROM cloud_usage AS u WHERE u.id='voice-register:'||${columnPrefix}id AND u.provider='volc_voiceprint' AND u.kind='registration' AND u.status='REGISTER_VERIFIED')))"
    }
}
