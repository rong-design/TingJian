package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.net.Uri
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalMetaData
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Callable

internal enum class ImportStatus {
    QUEUED, READY, SAVING, SAVED, FAILED, CANCELLED, DUPLICATE;

    val cancellable get() = this == QUEUED || this == READY
    val pending get() = cancellable || this == SAVING
    fun allows(next: ImportStatus): Boolean = when (this) {
        QUEUED -> next == READY || next == CANCELLED || next == FAILED || next == DUPLICATE
        READY -> next == SAVING || next == CANCELLED || next == FAILED || next == DUPLICATE
        SAVING -> next == SAVED || next == FAILED
        else -> false
    }
}

/** Contains a source URI and frozen strategy only until the file has a final result. */
internal data class PendingImportFile(
    val uri: Uri, val name: String, val strategy: String, val id: String = UUID.randomUUID().toString(),
    val status: ImportStatus = ImportStatus.QUEUED, val modified: Long? = null, val bytes: Long? = null,
    val plan: String? = null, val error: String? = null, val finished: Long = 0L,
    val sourceHash: String? = null, val audioHash: String? = null,
    val sync: ImportRule? = null, val duplicateOf: String? = null, val outcome: String? = null,
) {
    init { require(UUID.fromString(id).toString() == id) }
    fun encode() = JSONObject().put("name", name).put("status", status.name)
        .put("uri", uri.toString().takeIf { status.pending })
        .put("strategy", strategy.takeIf { status.pending })
        .put("modified", modified.takeIf { status.pending }).put("bytes", bytes.takeIf { status.pending })
        .put("plan", plan.takeIf { status == ImportStatus.SAVING })
        .put("sourceHash", sourceHash).put("audioHash", audioHash)
        .put("sync", sync?.encode()).put("duplicateOf", duplicateOf).put("outcome", outcome)
        .put("error", error).put("finished", finished).toString()

    fun end(state: ImportStatus, problem: String? = null) = copy(
        status = state, error = problem, finished = System.currentTimeMillis(),
        uri = Uri.EMPTY, strategy = "", plan = null, modified = null, bytes = null,
        sourceHash = null, audioHash = null, sync = null,
    )
    companion object {
        fun decode(id: String, data: String): PendingImportFile {
            val row = JSONObject(data)
            return PendingImportFile(Uri.parse(row.optString("uri")), row.getString("name"), row.optString("strategy"), id,
                ImportStatus.valueOf(row.optString("status", "QUEUED")),
                row.optLong("modified").takeIf { it > 0 }, row.optLong("bytes").takeIf { it > 0 },
                row.optString("plan").takeIf(String::isNotEmpty), row.optString("error").takeIf(String::isNotEmpty),
                row.optLong("finished"),
                row.optString("sourceHash").takeIf(String::isNotEmpty),
                row.optString("audioHash").takeIf(String::isNotEmpty),
                row.optJSONObject("sync")?.let(ImportRule::decode),
                row.optString("duplicateOf").takeIf(String::isNotEmpty),
                row.optString("outcome").takeIf(String::isNotEmpty))
        }
    }
}

/** Per-file Room receipts. Never put a URI, a strategy or user text in WorkManager input data. */
internal data class AudioImportBatch(
    val generation: Long, val files: List<PendingImportFile>, val id: String = UUID.randomUUID().toString(),
    val created: Long = System.currentTimeMillis(),
) {
    init { require(UUID.fromString(id).toString() == id) }
    private fun header() = JSONObject().put("id", id).put("generation", generation).put("created", created)
        .put("files", JSONArray(files.map { it.id })).toString()

    fun save(app: Context) = transaction(app) { store ->
        requireCurrent(app)
        val meta = store.maintenance()
        check(meta.value(confirmation(id)) == null) { "IMPORT_ALREADY_ACCEPTED" }
        require(files.isNotEmpty() && files.distinctBy { it.id }.size == files.size)
        files.forEach { file ->
            check(meta.value(key(file.id)) == null && store.recordings().find(file.id) == null)
            file.sync?.let { rule ->
                require(files.size == 1 && generation == rule.stamp.generation)
                check(meta.value(active(generation, rule.key)) == null) { "IMPORT_ALREADY_ACCEPTED" }
                meta.put(LocalMeta(active(generation, rule.key), id))
            }
            meta.put(LocalMeta(key(file.id), file.encode()))
        }
        meta.put(LocalMeta(prefix + id, header()))
        meta.put(LocalMeta(confirmation(id), "1"))
    }

    fun requireCurrent(app: Context) {
        check(app.getSharedPreferences("settings", 0).getLong("generation", 0) == generation) { "IMPORT_GENERATION_CHANGED" }
    }

    /** The transition and the caller's changes (including the final inserts) share the same commit. */
    fun change(app: Context, file: PendingImportFile, next: PendingImportFile,
               write: (LocalStore) -> Unit = {}): Boolean = transaction(app) { store ->
        requireCurrent(app)
        require(next.id == file.id && file.status.allows(next.status))
        val meta = store.maintenance()
        if (meta.value(prefix + id) == null || readFile(meta, file.id) != file) return@transaction false
        ImportIdentity.transition(store, generation, file, next)
        if (!next.status.pending) file.sync?.let { rule ->
            val pointer = active(generation, rule.key)
            if (meta.value(pointer) == id) meta.remove(pointer)
        }
        write(store)
        meta.put(LocalMeta(key(file.id), next.encode()))
        true
    }

    fun reload(app: Context, fileId: String): PendingImportFile? = OperationGate.shared {
        requireCurrent(app)
        val meta = LocalStore.get(app).maintenance()
        if (meta.value(prefix + id) == null) null else readFile(meta, fileId)
    }

    companion object {
        private const val legacy = "audio-import:confirmed"
        private const val prefix = "audio-import:batch:"
        private const val DAY = 24L * 3600 * 1000
        private fun key(id: String) = "audio-import:file:" + id
        private fun active(generation: Long, token: String) = "audio-import:active:$generation:$token"
        fun pending(app: Context, generation: Long, token: String): AudioImportBatch? = transaction(app) { store ->
            val meta = store.maintenance()
            val ref = meta.value(active(generation, token)) ?: return@transaction null
            decode(meta, checkNotNull(meta.value(prefix + ref))).also {
                check(it.generation == generation && it.files.single().sync?.key == token)
            }
        }
        private fun confirmation(id: String) = "audio-import:accepted:" + id
        private fun readFile(meta: LocalMetaData, id: String) = meta.value(key(id))?.let { PendingImportFile.decode(id, it) }
        private fun <T> transaction(app: Context, block: (LocalStore) -> T): T = OperationGate.shared {
            val store = LocalStore.get(app)
            store.runInTransaction(Callable { block(store) })
        }
        fun accepted(app: Context, id: String) = OperationGate.shared {
            LocalStore.get(app).maintenance().value(confirmation(id)) != null
        }

        fun forgetSaved(store: LocalStore, logical: String) {
            ImportIdentity.forget(store, logical)
            val meta = store.maintenance()
            if (readFile(meta, logical)?.status == ImportStatus.SAVED) meta.remove(key(logical))
        }

        fun dismiss(app: Context, generation: Long, fileId: String) = transaction(app) { store ->
            if (app.getSharedPreferences("settings", 0).getLong("generation", 0) == generation) {
                val meta = store.maintenance()
                if (readFile(meta, fileId)?.status?.pending == false) meta.remove(key(fileId))
            }
        }

        private fun decode(meta: LocalMetaData, data: String): AudioImportBatch {
            val header = JSONObject(data)
            val ids = header.getJSONArray("files")
            val rows = (0 until ids.length()).mapNotNull { readFile(meta, ids.getString(it)) }
            return AudioImportBatch(header.getLong("generation"), rows, header.getString("id"),
                header.optLong("created", System.currentTimeMillis()))
        }

        fun load(app: Context, id: String): AudioImportBatch? = transaction(app) { store ->
            val meta = store.maintenance()
            meta.value(prefix + id)?.let { decode(meta, it) }
        }

        // A confirmed 0.120.3 batch may contain rows whose WAVs were already committed.
        // Never decode those rows again or turn them into new billable work.
        private fun migrate(store: LocalStore) {
            val meta = store.maintenance()
            val data = meta.value(legacy) ?: return
            val batch = decode(meta, data)
            batch.files.forEach { file ->
                val recording = store.recordings().find(file.id)
                val outcome = when {
                    ConversationDeletion.deletedRecording(store, batch.generation, file.id) ->
                        file.end(ImportStatus.FAILED, "该文件的历史记录已删除")
                    recording == null -> null
                    recording.endReason == AudioImportRepository.IMPORTED && recording.logicalId == file.id &&
                        meta.value(StrategySnapshotPolicy.importKey(file.id)) == file.strategy -> file.end(ImportStatus.SAVED)
                    else -> file.end(ImportStatus.FAILED, "已保存记录与原导入回执不一致")
                }
                if (outcome != null) meta.put(LocalMeta(key(file.id), outcome.encode()))
            }
            meta.put(LocalMeta(prefix + batch.id, batch.header()))
            meta.remove(legacy)
        }

        fun list(app: Context, generation: Long, prune: Boolean = false): List<AudioImportBatch> = transaction(app) { store ->
            val meta = store.maintenance()
            if (app.getSharedPreferences("settings", 0).getLong("generation", 0) != generation)
                return@transaction emptyList()
            if (prune) migrate(store)
            val rows = mutableListOf<AudioImportBatch>()
            val now = System.currentTimeMillis()
            var after = prefix
            while (true) {
                val keys = meta.operationalKeys(prefix, "audio-import:batch;", after)
                if (keys.isEmpty()) break
                for (entry in keys) {
                    val batch = decode(meta, meta.value(entry) ?: continue)
                    val live = batch.files.filter { file ->
                        val keep = batch.generation == generation && (file.status.pending || file.status == ImportStatus.FAILED && file.outcome == null ||
                            (file.finished >= now - DAY &&
                                (file.duplicateOf == null || store.recordings().find(file.duplicateOf) != null) &&
                                (file.status != ImportStatus.SAVED || store.recordings().find(file.id) != null)))
                        if (prune && !keep) meta.remove(key(file.id))
                        keep
                    }
                    if (live.isNotEmpty()) rows += batch.copy(files = live)
                    else if (prune) meta.remove(entry)
                }
                after = keys.last()
            }
            rows.sortedByDescending { it.created }
        }
    }
}

