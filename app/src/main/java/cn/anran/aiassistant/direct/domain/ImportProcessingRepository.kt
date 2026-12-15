package cn.anran.aiassistant.direct.domain

import android.content.Context
import android.content.SharedPreferences
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.GapPolicy
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject
import java.util.concurrent.Callable

internal enum class ImportRecoveryAction(val label: String) {
    CHECK_AUTHORIZATION("核对授权与配置"), RESUME_TRANSCRIPT("继续转写"),
}

internal data class ImportProcessingSnapshot(
    val phase: ImportPhase, val completed: Int, val total: Int,
    val active: String? = null, val poll: String? = null, val uploading: Int? = null,
    val actions: Set<ImportRecoveryAction> = emptySet(),
)

/** Only the file pipeline is observed here. Looking at history must never start a paid request. */
internal object ImportProcessingRepository {
    fun observe(context: Context, recording: String, generation: Long) = combine(
        LocalStore.get(context).invalidationTrackerFlow(
            "recordings", "utterances", "cloud_jobs", "cloud_usage", "local_meta", "capture_gaps",
        ).conflate(), preferenceChanges(context).conflate(),
    ) { _, _ -> runCatching { read(context, recording, generation) } }.flowOn(Dispatchers.IO)

    private fun preferenceChanges(context: Context) = callbackFlow {
        val preferences = listOf(settings(context), context.getSharedPreferences("provider_private", 0))
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        preferences.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        trySend(Unit)
        awaitClose { preferences.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) } }
    }

    private fun evidence(store: LocalStore, row: Recording, generation: Long, jobs: List<CloudJob>):
        Pair<List<SampleRange>, List<ImportFileEvidence>> {
        val missing = store.gaps().anchored(row.id).mapNotNull { gap ->
            val start = gap.beforeSample
            val end = gap.afterSample
            if (gap.reason == GapPolicy.IMPORTED_GAP && start != null && end != null && start in 0 until end && end <= row.samples)
                SampleRange(start, end) else null
        }
        val required = Coverage.missing(SampleRange(0, row.samples), missing)
        val returned = store.speech().returnedImportJobs(row.id, generation).toSet()
        val files = jobs.asSequence().filter { it.recordingId == row.id &&
            it.startSample in 0 until it.endSample && it.endSample <= row.samples }.map { job ->
            ImportFileEvidence(job, job.id in returned, job.requestId != null && job.voiceRoster != "[]")
        }.toList()
        return required to files
    }

    private fun asrJobs(store: LocalStore, rows: List<Recording>, generation: Long) =
        rows.flatMap { store.speech().recordingJobs(it.id) }
            .filter { it.generation == generation && it.kind == "BACKFILL_ASR" && it.state != "SPLIT" && !it.state.startsWith("RESTORED") }

    /** Queues can be idle while one segment still needs recovery. Never mistake that for completion. */
    fun incomplete(store: LocalStore, logical: String, generation: Long): Boolean {
        val rows = store.business().conversationSegmentsNow(logical)
        if (rows.none { it.endReason == AudioImportRepository.IMPORTED }) return false
        val jobs = asrJobs(store, rows, generation)
        if (jobs.isEmpty()) {
            // Restored historical transcripts have no live ASR jobs and must remain usable.
            return rows.any { store.summaries().physicalSource(it.id, generation)?.tail != null }
        }
        return rows.any { row ->
            val (required, files) = evidence(store, row, generation, jobs)
            !ImportProcessingPolicy.covered(required, files)
        }
    }

    private fun read(context: Context, recording: String, generation: Long): ImportProcessingSnapshot = OperationGate.shared {
        val store = LocalStore.get(context)
        val prefs = settings(context)
        check(prefs.getLong("generation", 0) == generation)
        val config by lazy { runCatching { ProviderVault(context).read() }.getOrDefault(JSONObject()) }
        store.runInTransaction(Callable {
            val rows = findImport(store, recording, generation)
            val tails = rows.filter { store.summaries().physicalSource(it.id, generation)?.tail != null }
            val jobs = asrJobs(store, rows, generation)
            if (jobs.isEmpty() && tails.isEmpty()) {
                return@Callable ImportProcessingSnapshot(ImportPhase.HISTORICAL, 0, rows.size)
            }
            val actions = linkedSetOf<ImportRecoveryAction>()
            val storageConfigured = (jobs.isNotEmpty() && jobs.all { it.state == "SUCCEEDED" }) || storageConfigured(prefs, config)
            val asrPermission = ImportProcessingPolicy.Permission(TranscriptTailRecovery.allowed(context, generation), storageConfigured)
            // Every segment starts at sample zero. Evaluate coverage independently before aggregating.
            val asr = mutableListOf<ImportFileEvidence>()
            val statuses = rows.map { row ->
                val (required, files) = evidence(store, row, generation, jobs)
                asr.addAll(files)
                row.id to ImportProcessingPolicy.transcript(required, files, asrPermission,
                    store.speech().hasImportedText(row.id))
            }
            val transcript = ImportProcessingPolicy.aggregateTranscript(statuses.map { it.second })
            val completed = statuses.count { it.second.phase in setOf(ImportPhase.DONE, ImportPhase.EMPTY) }
            if (transcript.phase == ImportPhase.AUTHORIZATION || transcript.phase == ImportPhase.CONFIGURATION)
                actions += ImportRecoveryAction.CHECK_AUTHORIZATION
            if (completed == rows.size) return@Callable ImportProcessingSnapshot(transcript.phase, completed, rows.size)
            if (asrPermission.authorized && asrPermission.configured && (asr.any { it.canWake || retryFile(it.job, config) != null } ||
                statuses.any { (id, status) -> status.phase == ImportPhase.WAITING && tails.any { it.id == id } })) actions += ImportRecoveryAction.RESUME_TRANSCRIPT
            val pending = asr.filterNot { it.hasResult }.map { it.job }
            val sending = pending.firstOrNull { it.state == "UPLOADING" }
            val polls = pending.filter { it.state == "RUNNING" }.map { store.maintenance().value("asr-poll:" + it.id) }
            val poll = when {
                "20000001" in polls -> "20000001"
                "20000002" in polls -> "20000002"
                else -> null
            }
            val active = sending ?: pending.firstOrNull { it.state == "RUNNING" }
                ?: pending.firstOrNull { !it.requestId.isNullOrEmpty() } ?: pending.firstOrNull()
            ImportProcessingSnapshot(transcript.phase, completed, rows.size, active?.state, poll,
                sending?.let { file -> rows.indexOfFirst { it.id == file.recordingId } + 1 }, actions)
        })
    }

    fun recover(context: Context, recording: String, generation: Long, action: ImportRecoveryAction): String = OperationGate.shared {
        val store = LocalStore.get(context)
        check(settings(context).getLong("generation", 0) == generation)
        val config = if (action == ImportRecoveryAction.RESUME_TRANSCRIPT) ProviderVault(context).read() else JSONObject()
        val pendingTails = mutableListOf<String>()
        store.runInTransaction {
            val rows = findImport(store, recording, generation)
            check(action in read(context, recording, generation).actions)
            when (action) {
                ImportRecoveryAction.RESUME_TRANSCRIPT -> {
                    check(TranscriptTailRecovery.allowed(context, generation) && storageConfigured(settings(context), config))
                    rows.forEach { row ->
                        val jobs = store.speech().recordingJobs(row.id).filter { it.generation == generation && it.kind == "BACKFILL_ASR" }
                        jobs.mapNotNull { retryFile(it, config) }.forEach(store.speech()::updateJob)
                        if (store.summaries().physicalSource(row.id, generation)?.tail != null) pendingTails += row.id
                    }
                }
                else -> error("IMPORT_ACTION_NOT_APPLICABLE")
            }
        }
        when (action) {
            ImportRecoveryAction.RESUME_TRANSCRIPT -> {
                pendingTails.forEach { TranscriptTailRecovery.schedule(context, it, generation) }
                try {
                    CloudJobs.schedule(context).result.get(5, java.util.concurrent.TimeUnit.SECONDS)
                    "已唤醒后台队列，已提交的请求沿用原编号。"
                } catch (_:java.util.concurrent.TimeoutException) {
                    "后台队列尚未确认，请稍后查看进度。"
                }
            }
            else -> error("IMPORT_ACTION_NOT_APPLICABLE")
        }
    }

    private fun findImport(store: LocalStore, recording: String, generation: Long): List<Recording> {
        val rows = store.business().conversationSegmentsNow(recording)
        check(rows.firstOrNull()?.id == recording && rows.all { row ->
            row.logicalId == recording && row.endReason == AudioImportRepository.IMPORTED && row.endedAt != null &&
                ConversationDeletion.mayWriteRecording(store, generation, row.id)
        }) { "会话已不存在或已变更" }
        return rows
    }

    private fun retryFile(job: CloudJob, config: JSONObject): CloudJob? {
        val objectConfig = TemporaryObjects.configId(config)
        if (job.configId != null && job.configId != objectConfig) return null
        if (job.state in setOf("WAITING_CONFIG", "WAITING_CLEANUP_CONFIG", "WAITING_STORAGE", "WAITING_AUTH") ||
            (job.state == "NEEDS_REVIEW" && job.requestId != null)) {
            if (job.requestId != null || job.attempts == 0) return FileJobResume.afterConfigurationRetry(job)
        }
        return null
    }

    private fun settings(context: Context) = context.getSharedPreferences("settings", 0)

    internal fun storageConfigured(prefs: SharedPreferences, config: JSONObject): Boolean =
        listOf("speech_api_key", "tos_ak", "tos_sk", "tos_region").all { config.optString(it).isNotBlank() } &&
            config.optString("tos_bucket", config.optString("reference_bucket")).isNotBlank() &&
            (prefs.getBoolean("tos_scope_acknowledged", false) || config.optBoolean("tos_scope_acknowledged", false))
}
