package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import cn.anran.aiassistant.direct.capture.AudioRecoveries
import cn.anran.aiassistant.direct.capture.AudioRecoveryPolicy
import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.cloud.FileObjectPolicy
import cn.anran.aiassistant.direct.cloud.VoiceBackfillPlanner
import cn.anran.aiassistant.direct.data.ConversationDeletionData
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator
import cn.anran.aiassistant.direct.diagnostics.VoiceDiagnostics
import cn.anran.aiassistant.direct.domain.ConversationChapterRepository
import cn.anran.aiassistant.direct.export.ConversationExportSave
import cn.anran.aiassistant.direct.identity.VoiceSuggestions
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.RegisteredVoiceTemplates
import cn.anran.aiassistant.direct.summary.SummarySourceJournal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Removes a logical conversation in one database transaction and resumes private-file cleanup after crashes. */
internal object ConversationDeletion {
    private const val JOURNAL = "remove-conversation:"
    private const val JOURNAL_END = "remove-conversation;"
    private const val SOURCE = "原会话已删除"
    private val idPattern = "[a-f0-9-]{36}"
    private val cachePath = Regex("(cloud-clips/[a-f0-9]{64}\\.wav(\\.part)?|voice-clips/$idPattern\\.wav|voice-audition/$idPattern-$idPattern\\.wav)")
    private val snapshotPath = Regex("$idPattern\\.json(\\.bak|\\.new)?")

    private fun generation(context: Context) = context.getSharedPreferences("settings", 0).getLong("generation", 0)
    private fun logicalKey(generation: Long, logical: String) = "deleted-logical:$generation:$logical"
    private fun recordingKey(generation: Long, recording: String) = "deleted-recording:$generation:$recording"
    private fun audioKey(generation: Long, relative: String) = "deleted-audio:$generation:${TosSigning.hash(relative.toByteArray())}"

    fun deletedLogical(store: LocalStore, generation: Long, logical: String) = store.maintenance().value(logicalKey(generation, logical)) != null
    fun deletedRecording(store: LocalStore, generation: Long, recording: String) = store.maintenance().value(recordingKey(generation, recording)) != null
    fun mayWriteRecording(store: LocalStore, generation: Long, recording: String): Boolean {
        check(store.inTransaction())
        return store.recordings().acceptsDeferredWrite(recording, recordingKey(generation, recording))
    }
    fun deletedAudio(store: LocalStore, generation: Long, relative: String) = store.maintenance().value(audioKey(generation, relative)) != null
    fun deletedGap(store: LocalStore, gap: CaptureGap) = gap.logicalId?.let { deletedLogical(store, gap.generation, it) } == true ||
        listOfNotNull(gap.beforeRecordingId, gap.afterRecordingId).any { deletedRecording(store, gap.generation, it) }

    data class Outcome(val filesRemoved: Boolean, val registrationsWithoutTemplate: Int)

    private enum class Failure(val hint: String) {
        CAPTURE("采集还未完全停止，请结束采集后重试。"),
        UNSEALED("会话还有录音未保存完毕，请稍后重新打开。"),
        CHANGED("会话内容已变化，请重新打开并确认删除范围。"),
        MAINTENANCE("正在备份、恢复或清理数据，请等操作完成后重试。"),
        BUSY("后台任务仍在处理，请稍后重试。"),
        STORAGE("本机存储空间不足或无法写入，请检查存储空间后重试。"),
        DATABASE("本机数据库操作失败，请重试。若仍失败，请导出脱敏诊断。"),
        VALIDATION("关联资料未通过校验，请导出脱敏诊断。"),
        OTHER("请稍后重试。若仍失败，请导出脱敏诊断。")
    }

    // Process-local only. Never keep the exception, SQL text, conversation ID or file name.
    @Volatile private var lastResult = "NONE"
    fun diagnosticCode(): String = lastResult
    fun failureMessage(error: Exception): String = "会话未删除。" + failure(error).hint

    private fun failure(error: Exception): Failure = when (error) {
        is SQLiteDatabaseLockedException, is MaintenanceBusy -> Failure.BUSY
        is SQLiteFullException, is SQLiteDiskIOException, is java.io.IOException -> Failure.STORAGE
        is SQLiteException -> Failure.DATABASE
        is IllegalArgumentException, is org.json.JSONException -> Failure.VALIDATION
        else -> when (error.message) {
            "STOP_CAPTURE_TO_DELETE" -> Failure.CAPTURE
            "CONVERSATION_NOT_SEALED" -> Failure.UNSEALED
            "CONVERSATION_DELETE_SCOPE_CHANGED" -> Failure.CHANGED
            "MAINTENANCE_BUSY", "OPERATIONS_NOT_QUIESCENT" -> Failure.BUSY
            "CONVERSATION_MAINTENANCE_PENDING" -> Failure.MAINTENANCE
            else -> Failure.OTHER
        }
    }

    fun delete(context: Context, logical: String, expectedGeneration: Long, expectedRecordings: List<Recording>): Outcome {
        try {
            val result = deleteChecked(context, logical, expectedGeneration, expectedRecordings)
            lastResult = if (result.filesRemoved) "DELETED" else "CLEANUP_PENDING"
            return result
        } catch (error: Exception) {
            lastResult = failure(error).name
            throw error
        }
    }

    private fun deleteChecked(context: Context, logical: String, expectedGeneration: Long, expectedRecordings: List<Recording>): Outcome {
        val app = context.applicationContext
        BackupManifest.uuid(logical)
        requireIdle()
        val store = LocalStore.get(app)
        check(generation(app) == expectedGeneration && expectedRecordings == store.business().deletableSegments(logical)) {
            "CONVERSATION_DELETE_SCOPE_CHANGED"
        }
        val templates = RegisteredVoiceTemplates.prepare(app,store,expectedRecordings,expectedGeneration)
        var missingTemplates = 0
        val journalId = "$JOURNAL$expectedGeneration:$logical"
        return OperationGate.exclusive(beforeWait = {
            cn.anran.aiassistant.direct.sheets.SheetsNetwork.cancel(logical)
            LocalPlayback.interrupt()
            VoiceSuggestions.cancelAuditions(app)
            ConversationExportSave.cancelForMaintenance()
        }) {
            requireIdle()
            check(!MaintenanceLedger.pending(app)) { "CONVERSATION_MAINTENANCE_PENDING" }
            check(generation(app) == expectedGeneration) { "CONVERSATION_DELETE_SCOPE_CHANGED" }
            store.runInTransaction {
                val recordings = store.business().deletableSegments(logical)
                check(recordings.isNotEmpty() && recordings == expectedRecordings) { "CONVERSATION_DELETE_SCOPE_CHANGED" }
                check(recordings.all { it.endedAt != null }) { "CONVERSATION_NOT_SEALED" }
                val receipt = prepare(app, store, logical, recordings, expectedGeneration)
                val deletion = ConversationDeletionData(store, logical)
                val registered = mutableSetOf<String>()
                val disabledSamples = deletion.classifyRegistrations({ sample ->
                    runCatching { VoiceSuggestions.sampleAllowed(app,sample) && VoiceSuggestions.acousticApprovalAllowed(store,sample) }.getOrDefault(false)
                }) { sample, allowed ->
                    registered += sample.id
                    if (!allowed) RegisteredVoiceTemplates.remove(store,sample)
                    else if (RegisteredVoiceTemplates.retain(app,store,sample,templates) == RegisteredVoiceTemplates.Retention.UNAVAILABLE) missingTemplates++
                }
                for (recording in recordings) for (sample in store.voices().samplesForRecording(recording.id)) {
                    cn.anran.aiassistant.direct.identity.LiveEnrollmentClips.remove(store,sample)
                    if (sample.id !in registered) RegisteredVoiceTemplates.remove(store,sample)
                }
                store.maintenance().put(LocalMeta(journalId, receipt.toString()))
                store.maintenance().put(LocalMeta(logicalKey(expectedGeneration, logical), SOURCE))
                for (recording in recordings) {
                    store.maintenance().put(LocalMeta(recordingKey(expectedGeneration, recording.id), SOURCE))
                    store.maintenance().remove(AudioRetention.key(expectedGeneration, recording.id))
                    store.maintenance().remove(AudioRetention.inputKey(expectedGeneration, recording.id))
                    store.maintenance().remove(VoiceDiagnostics.streamKey(expectedGeneration, recording.id))
                    store.maintenance().remove(StrategySnapshotPolicy.importKey(recording.id))
                    VoiceBackfillPlanner.removeRecordingIntent(store, recording.id, expectedGeneration)
                    VoiceIdentity.removeRecordingEvidence(store, recording.id, expectedGeneration)
                }
                SummarySourceJournal.removeConversation(store, logical, recordings.map(Recording::id), expectedGeneration)
                for (path in receipt.paths("audio")) store.maintenance().put(LocalMeta(audioKey(expectedGeneration, path), SOURCE))
                cn.anran.aiassistant.direct.capture.AudioImportBatch.forgetSaved(store,logical)
                for(prefix in listOf("session-info:","auto-topic:","topic-attempt:"))store.maintenance().remove(prefix+logical)
                cn.anran.aiassistant.direct.project.ProjectIndex(store.maintenance(),expectedGeneration).forgetConversation(logical)
                cn.anran.aiassistant.direct.domain.MemoryIndex(store.maintenance(),expectedGeneration).forget(logical)
                store.maintenance().remove(ConversationChapterRepository.marker(expectedGeneration, logical))
                deletion.erase(System.currentTimeMillis(),disabledSamples)
            }
            DiagnosticsCoordinator.forget()
            Outcome(runCatching { finish(app, store, journalId); true }.getOrDefault(false), missingTemplates)
        }
    }

    private fun requireIdle() {
        check(CaptureStatus.state.value.mode == "OFF" && CaptureStatus.owner.get() == null) { "STOP_CAPTURE_TO_DELETE" }
    }

    /** During cold start, clear committed residual files before checking for orphan recordings. */
    fun finishPending(context: Context, store: LocalStore) {
        var after = ""
        while (true) {
            val keys = store.maintenance().operationalKeys(JOURNAL, JOURNAL_END, after)
            if (keys.isEmpty()) return
            for (key in keys) runCatching { finish(context, store, key) }
            after = keys.last()
        }
    }

    private fun JSONObject.paths(key: String): List<String> = getJSONArray(key).let { values ->
        require(values.length() <= 100000)
        List(values.length(), values::getString).distinct()
    }

    private fun prepare(context: Context, store: LocalStore, logical: String, recordings: List<Recording>, generation: Long): JSONObject {
        val files = linkedSetOf<String>()
        val clips = linkedSetOf<String>()
        val snapshots = linkedSetOf<String>()
        val audioRoot = AudioRecoveries.root(context).toPath().toAbsolutePath().normalize()
        val database = store.openHelper.readableDatabase
        val scope = "SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?"
        for (row in recordings) {
            val id = BackupManifest.uuid(row.id)
            val path = File(row.path).toPath().toAbsolutePath().normalize()
            require(path.startsWith(audioRoot) && path != audioRoot)
            files += audioRoot.relativize(path).toString().replace(File.separatorChar, '/')
            files += "$id.wav"
            files += "$id.wav.part"
            snapshots += "$id.json"
            snapshots += "$id.json.bak"
            snapshots += "$id.json.new"
        }
        database.query("SELECT id,sourceRelative,mode,state,copySha256,targetRecordingId FROM audio_recoveries WHERE recordingId IN ($scope) OR targetRecordingId IN ($scope)", arrayOf(logical, logical)).use { rows ->
            while (rows.moveToNext()) {
                if (rows.getString(2) in AudioRecoveryPolicy.copyModes) {
                    val target = rows.getString(5)?.let(store.recordings()::find)
                    val independent = rows.getString(2) == "USER_INDEPENDENT" &&
                        rows.getString(3) in setOf("COMMITTED", "RESTORED_HISTORY") && !rows.isNull(4) &&
                        target != null && target.logicalId.ifBlank { target.id } != logical
                    if (!independent) files += "recovered/${BackupManifest.uuid(rows.getString(0))}.wav"
                    rows.getString(1)?.let(files::add)
                }
            }
        }
        database.query("SELECT id FROM cloud_jobs WHERE recordingId IN ($scope)", arrayOf(logical)).use { rows ->
            while (rows.moveToNext()) {
                val hash = TosSigning.hash(rows.getString(0).toByteArray())
                clips += "cloud-clips/$hash.wav"
                clips += "cloud-clips/$hash.wav.part"
            }
        }
        database.query("SELECT id FROM voice_samples WHERE recordingId IN ($scope)", arrayOf(logical)).use { rows ->
            val auditions = File(context.cacheDir, "voice-audition").takeUnless { Files.isSymbolicLink(it.toPath()) }?.listFiles().orEmpty().map(File::getName)
            while (rows.moveToNext()) {
                val id = BackupManifest.uuid(rows.getString(0))
                clips += "voice-clips/$id.wav"
                auditions.filter { it.startsWith("$id-") && cachePath.matches("voice-audition/$it") }.forEach { clips += "voice-audition/$it" }
            }
        }
        require(files.all(AudioRecoveryPolicy::sourceRelative) && clips.all(cachePath::matches) && snapshots.all(snapshotPath::matches))
        val others = retainedAudio(store, audioRoot, logical)
        val references = ClearReferences.collect(context, logical, logical)
        val namespace = context.getSharedPreferences("settings", 0).getString("installation_namespace", null)
        val owned = mutableSetOf<Pair<String, String>>()
        for (row in recordings) {
            val completed = store.speech().returnedImportJobs(row.id, generation).toSet()
            for (job in store.speech().recordingJobs(row.id)) {
                val key = job.objectKey ?: continue
                val config = job.configId ?: continue
                if (job.generation == generation && FileObjectPolicy.owns(job, namespace) &&
                    FileObjectPolicy.retireOnDeletion(job, job.id in completed) && !store.speech().sharedFileObject(job.id, key))
                    owned += key to config
            }
            for (sample in store.voices().samplesForRecording(row.id)) {
                val config = sample.objectConfigId ?: continue
                val key = sample.objectKey ?: continue
                if (sample.generation == generation && sample.cleanupState == "PENDING" &&
                    key == "ai-assistant-direct/voice/$generation/${sample.id}.wav" &&
                    sample.submitAt == null && sample.providerId == null &&
                    sample.state !in setOf("SUBMITTING", "UNKNOWN_SUBMISSION", "UNKNOWN_REVIEW_REQUIRED", "VERIFYING"))
                    owned += key to config
            }
        }
        // This local deletion journal is transactional and excluded from backup.
        // Never authorize an imported reference, a voice ID or an unresolved ASR request.
        val retired = JSONArray()
        for (i in 0 until references.length()) {
            val ref = references.getJSONObject(i)
            if (ref.optString("kind") == "OBJECT" && ref.optString("sourceBackup") == logical &&
                (ref.optString("objectKey") to ref.optString("objectConfigId")) in owned) retired.put(ref)
        }
        return JSONObject().put("generation", generation).put("logical", logical)
            .put("audio", JSONArray((files - others).toList())).put("cache", JSONArray(clips.toList())).put("snapshots", JSONArray(snapshots.toList()))
            .put("references", references).put("retiredAudio", retired)
    }

    private fun retainedAudio(store: LocalStore, root: java.nio.file.Path, logical: String): Set<String> {
        val sql = "SELECT path FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)!=?"
        val retained = linkedSetOf<String>()
        val database = store.openHelper.readableDatabase
        database.query(sql, arrayOf(logical)).use { rows ->
            while (rows.moveToNext()) {
                val path = File(rows.getString(0)).toPath().toAbsolutePath().normalize()
                if (path.startsWith(root)) retained += root.relativize(path).toString().replace(File.separatorChar, '/')
            }
        }
        val scope = "SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?"
        database.query("SELECT sourceRelative,id,mode FROM audio_recoveries WHERE COALESCE(recordingId,'') NOT IN ($scope) AND COALESCE(targetRecordingId,'') NOT IN ($scope)", arrayOf(logical, logical)).use { rows ->
            while (rows.moveToNext()) {
                rows.getString(0)?.let(retained::add)
                if (rows.getString(2) in AudioRecoveryPolicy.copyModes) retained += "recovered/${BackupManifest.uuid(rows.getString(1))}.wav"
            }
        }
        return retained
    }

    private fun finish(context: Context, store: LocalStore, key: String) {
        val raw = store.maintenance().value(key) ?: return
        val receipt = JSONObject(raw)
        val logical = BackupManifest.uuid(receipt.getString("logical"))
        val generation = BackupManifest.integer(receipt, "generation")
        require(key == "$JOURNAL$generation:$logical" && generation(context) == generation && deletedLogical(store, generation, logical))
        require(store.business().hasGroup(logical) == 0)
        cn.anran.aiassistant.direct.identity.SessionParticipants.forgetDeleted(context,generation,logical)
        cn.anran.aiassistant.direct.sheets.SheetsJobs.erase(context,logical)
        val audioRoot = AudioRecoveries.root(context)
        val retained = retainedAudio(store, audioRoot.toPath().toAbsolutePath().normalize(), logical)
        for (file in receipt.paths("audio")) {
            require(AudioRecoveryPolicy.sourceRelative(file) && deletedAudio(store, generation, file))
            if (file !in retained) removeFile(audioRoot, file)
        }
        for (file in receipt.paths("cache")) { require(cachePath.matches(file)); removeFile(context.cacheDir, file) }
        for (file in receipt.paths("snapshots")) { require(snapshotPath.matches(file)); removeFile(File(context.filesDir, "strategy-snapshots"), file) }
        MaintenanceLedger.addRefs(context, receipt.getJSONArray("references"))
        val retired = receipt.optJSONArray("retiredAudio")
        if (retired != null && retired.length() > 0) {
            for (i in 0 until retired.length()) {
                val ref = retired.getJSONObject(i)
                require(ref.getString("kind") == "OBJECT" && ref.getString("sourceBackup") == logical)
            }
            CleanupLedger.authorize(context, retired, System.currentTimeMillis())
            CleanupJobs.schedule(context)
        }
        store.maintenance().remove(key)
    }

    private fun removeFile(parent: File, relative: String) {
        val root = parent.toPath().toAbsolutePath().normalize()
        val target = root.resolve(relative).normalize()
        require(target.startsWith(root) && target != root)
        var directory = target.parent
        while (directory.startsWith(root)) {
            require(!Files.isSymbolicLink(directory))
            if (directory == root) break
            directory = directory.parent
        }
        require(!Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        Files.deleteIfExists(target)
    }
}
