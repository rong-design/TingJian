package cn.anran.aiassistant.direct.phonesync

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalMetaData
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.ImportProcessingRepository
import cn.anran.aiassistant.direct.domain.SessionInfo
import org.json.JSONObject
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.publication.InboxContent
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Callable

/** Generation-local operating state. No raw URIs, PCM or grant tokens in Room or WorkManager. */
internal class ScanLedger(
    private val meta: LocalMetaData, private val config: SyncConfig,
) {
    private val root = "phone-scan-v1:" + config.generation + ":"
    private val buckets = config.folders.associate { it.id to ScanFile.hash(it.id, it.uri) }
    private fun directory(folder: String) = root + buckets.getValue(folder) + ":"
    private fun prefix(folder: String) = directory(folder) + "file:"
    private fun end(prefix: String) = prefix.removeSuffix(":") + ";"

    fun prune() {
        val old = meta.value(root + "folders").orEmpty().split(',').filter { it.matches(Regex("[0-9a-f]{64}")) }
        (old - buckets.values.toSet()).forEach {
            val prefix = root + it + ":"
            meta.removeOperationalRange(prefix, end(prefix))
        }
        val current = buckets.values.joinToString(",")
        if (current != old.joinToString(",")) meta.put(LocalMeta(root + "folders", current))
    }

    fun rows(folder: String, includeBase: Boolean = true): Map<String, ScanEntry> {
        val from = prefix(folder)
        val rows = HashMap<String, ScanEntry>()
        var after = from
        while (true) {
            val keys = meta.operationalKeys(from, end(from), after)
            if (keys.isEmpty()) break
            for (record in meta.values(keys)) {
                if (!includeBase && record.value.startsWith("base:")) continue
                val id = record.id.removePrefix(from)
                rows[id] = decode(folder, id, record.value)
            }
            after = keys.last()
        }
        return rows
    }

    private fun decode(folder: String, id: String, value: String): ScanEntry =
        if (value.startsWith("base:"))
            ScanEntry(id, value.removePrefix("base:"), folder, "", ScanPhase.BASE, 0, 0, 0)
        else ScanEntry.decode(value).also { check(it.id == id && it.folder == folder) }

    fun current(file: ScanFile) = meta.value(prefix(file.folder) + file.id)?.let { decode(file.folder, file.id, it) }

    fun save(row: ScanEntry) {
        val value = when (row.phase) {
            ScanPhase.BASE -> "base:" + row.key
            // SessionInfo owns the original name once imported. Do not retain another copy after deletion.
            ScanPhase.SAVED, ScanPhase.DUPLICATE, ScanPhase.CANCELLED ->
                row.copy(name = callSources[row.source] ?: "录音").encode()
            else -> row.encode()
        }
        meta.put(LocalMeta(prefix(row.folder) + row.id, value))
    }

    private fun last(folder: String) = meta.value(directory(folder) + "scan")?.toLongOrNull()
    fun error(folder: String, reason: String) = meta.put(LocalMeta(directory(folder) + "error", reason))

    /** Called once per fully enumerated directory in the same transaction as its baseline marker. */
    fun observe(folder: SyncFolder, files: List<ScanFile>, now: Long,
                sheetsEnabled: Boolean = config.sheets): List<Pair<ScanEntry, ScanFile>> {
        val pending = mutableListOf<Pair<ScanEntry, ScanFile>>()
        val baselineDone = last(folder.id) != null
        val seen = rows(folder.id).toMutableMap()
        for (file in files) {
            val old = seen.remove(file.id)
            val row = ScanPolicy.observe(file, old, baselineDone, folder.addedAt, config.revision, now, sheetsEnabled)
            if (old != row) save(row)
            if (row.pending) pending += row to file
        }
        for (missing in seen.values.filter { it.pending }) {
            save(missing.state(ScanPhase.FAILED, now, "未找到文件，请核对目录后重试"))
        }
        meta.remove(directory(folder.id) + "error")
        meta.put(LocalMeta(directory(folder.id) + "scan", now.toString()))
        return pending
    }

    fun retry(key: String, explicitSource: String?, now: Long) {
        require(config.enabled && (explicitSource == null || explicitSource in callSources))
        val row = config.folders.asSequence().flatMap { rows(it.id, false).values.asSequence() }
            .single { it.key == key }
        check(row.phase.retryable && (!row.history || row.revision == config.revision))
        check(explicitSource == null || row.phase == ScanPhase.REVIEW && !row.history)
        save(row.copy(phase = ScanPhase.WAIT, observedAt = now, updatedAt = now, attempts = 0,
            revision = config.revision, explicit = explicitSource ?: row.explicit, notice = "已申请重新检查",
            allowEstimate = row.allowEstimate || row.notice == ScanPolicy.CONFIRM_ESTIMATE))
    }

    fun status(today: Long): SyncStatus {
        val folders = config.folders.map { it.id }
        val errors = folders.mapNotNull { folder ->
            meta.value(directory(folder) + "error")?.let { folder to it }
        }.toMap()
        val all = folders.flatMap { rows(it, false).values }
        val latest = all.sortedByDescending { it.updatedAt }.take(100)
        return SyncStatus(folders.mapNotNull(::last).maxOrNull() ?: 0L,
            all.count { it.updatedAt >= today && it.phase == ScanPhase.SAVED },
            all.count { it.updatedAt >= today && it.phase == ScanPhase.FILTERED },
            errors, latest.map { entry ->
                val outdated = entry.history && entry.revision != config.revision && entry.phase.retryable
                SyncRow(entry.key, entry.name, if (outdated) ScanPhase.HISTORY.label else entry.phase.label,
                    if (outdated) "设置已变更，请重新预扫" else entry.notice,
                    entry.logicalId, !outdated && entry.phase.retryable, entry.updatedAt)
            })
    }

    companion object {
        fun <T> transaction(app: Context, cfg: SyncConfig, block: ScanLedger.() -> T): T =
            OperationGate.shared {
                val db = LocalStore.get(app)
                db.runInTransaction(Callable {
                    check(PhoneSync.config(app) == cfg)
                    ScanLedger(db.maintenance(), cfg).block().also { check(PhoneSync.config(app) == cfg) }
                })
            }

        fun readStatus(app: Context, cfg: SyncConfig): SyncStatus = OperationGate.shared {
            val today = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val db = LocalStore.get(app)
            val status = ScanLedger(db.maintenance(), cfg).status(today)
            val sheets = app.getSharedPreferences("sheets_status", 0)
            val rows = status.rows.map { row ->
                val logical = row.logicalId ?: return@map row
                if (db.business().hasGroup(logical) == 0)
                    return@map row.copy(name = "已删除的录音", logicalId = null, notice = "不会自动重新导入")
                if (row.state != ScanPhase.SAVED.label) return@map row
                val incomplete = ImportProcessingRepository.incomplete(db, logical, cfg.generation)
                val stage = if (!incomplete) "已转写" else when (PhoneSync.blocked(app, db, logical)) {
                    "PHONE_WIFI" -> "等待 Wi-Fi"
                    "PHONE_PAUSED" -> "等待授权"
                    else -> {
                        val active = db.summaries().activeFileSources(logical, cfg.generation)
                        when {
                            active.any { it.state == "UNKNOWN_SUBMISSION" } -> "正在核对原请求"
                            active.isNotEmpty() -> "转写处理中"
                            else -> "转写待核对，请打开会话"
                        }
                    }
                }
                val publication = sheets.getString(InboxContent.hash(logical) + ".", null)
                val sessionName = db.maintenance().value(SessionInfo.key(logical))?.let {
                    runCatching { JSONObject(it).optString("name") }.getOrNull()
                }
                row.copy(name = sessionName?.takeIf { it.isNotBlank() } ?: row.name,
                    notice = stage + (publication?.let { " · 表格上次状态 " + it } ?: " · 暂无表格回执"))
            }
            check(PhoneSync.config(app) == cfg)
            status.copy(rows = rows)
        }
    }
}
