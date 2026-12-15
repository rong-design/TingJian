package cn.anran.aiassistant.direct.phonesync

import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.WavePreservation
import cn.anran.aiassistant.direct.capture.acceptsSharedAudioType
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

internal data class SyncStatus(
    val lastScan: Long = 0,
    val importedToday: Int = 0,
    val filteredToday: Int = 0,
    val errors: Map<String, String> = emptyMap(),
    val rows: List<SyncRow> = emptyList(),
)

internal data class SyncRow(
    val key: String, val name: String, val state: String, val notice: String,
    val logicalId: String?, val retryable: Boolean, val updatedAt: Long,
)

/** The preview never grants permission. Only confirm() can persist the exact files in this snapshot. */
internal class SyncPreview(
    val found: Int, val eligible: Int, val filtered: Int, val duplicate: Int,
    val review: Int, val durationMs: Long,
    internal val generation: Long, internal val revision: Long, internal val fromMs: Long,
    internal val untilMs: Long, internal val choices: List<HistoryChoice>, val sheets: Boolean,
)

internal data class HistoryChoice(
    val file: ScanFile, val seen: ScanEntry?, val hash: String, val source: String,
    val observedAt: Long, val durationMs: Long,
)

internal data class ScanFile(
    val folder: String, val id: String, val key: String, val name: String,
    val size: Long, val modified: Long, val partial: Boolean,
) {
    fun stableMetadata(now: Long) =
        !partial && size > 0 && modified in 1..now && now - modified >= ScanPolicy.QUIET

    companion object {
        // A document ID can contain ':', slashes, or a complete path. It stays inside the provider adapter.
        fun of(folder: SyncFolder, doc: String, name: String, size: Long, modified: Long, partial: Boolean): ScanFile {
            val id = hash(folder.id, folder.uri, doc)
            return ScanFile(folder.id, id, hash(id, name, size, modified, partial), name, size, modified, partial)
        }

        fun hash(vararg values: Any): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (value in values) {
                val bytes = value.toString().toByteArray(Charsets.UTF_8)
                digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
                digest.update(':'.code.toByte())
                digest.update(bytes)
            }
            return WavePreservation.hex(digest.digest())
        }
    }
}

internal enum class ScanPhase(val label: String, val retryable: Boolean = false) {
    BASE("历史录音"), WAIT("待稳定"), QUEUED("已排队"), AUTH("等待授权"),
    RUNNING("处理中"), SAVED("已导入"), DUPLICATE("重复"), FILTERED("已过滤", true),
    REVIEW("需确认", true), HISTORY("需重新预扫"), FAILED("失败", true), CANCELLED("已取消"),
}

internal data class ScanEntry(
    val id: String, val key: String, val folder: String, val name: String,
    val phase: ScanPhase, val observedAt: Long, val updatedAt: Long,
    val revision: Long, val attempts: Int = 0, val notice: String = "",
    val source: String = "", val explicit: String? = null, val logicalId: String? = null,
    val expectedHash: String? = null, val fromMs: Long = 0, val untilMs: Long = Long.MAX_VALUE,
    val sheets: Boolean = false, val allowEstimate: Boolean = false,
) {
    val history get() = expectedHash != null
    val pending get() = phase in setOf(ScanPhase.WAIT, ScanPhase.QUEUED, ScanPhase.AUTH, ScanPhase.RUNNING)
    val nextCheck get() = when {
        phase != ScanPhase.WAIT -> 0L
        attempts == 0 -> observedAt + ScanPolicy.QUIET
        else -> updatedAt + (ScanPolicy.QUIET shl (attempts - 1).coerceIn(0, 3))
    }

    fun state(next: ScanPhase, now: Long, text: String = "", logical: String? = null): ScanEntry {
        if (phase == next && text == notice && logical == logicalId) return this
        return copy(phase = next, updatedAt = now, notice = text, logicalId = logical)
    }

    fun unstable(now: Long, reason: String): ScanEntry =
        if (attempts >= 4) state(ScanPhase.FAILED, now, reason)
        else copy(phase = ScanPhase.WAIT, attempts = attempts + 1, updatedAt = now, notice = reason)

    fun encode() = JSONObject()
        .put("id", id).put("key", key).put("folder", folder).put("name", name)
        .put("phase", phase.name).put("observed", observedAt).put("updated", updatedAt)
        .put("revision", revision).put("attempts", attempts).put("notice", notice)
        .put("source", source).put("explicit", explicit).put("logical", logicalId)
        .put("expected", expectedHash).put("from", fromMs).put("until", untilMs)
        .put("sheets", sheets).put("allowEstimate", allowEstimate).toString()

    companion object {
        fun decode(value: String) = JSONObject(value).let {
            fun optional(field: String) = if (it.isNull(field)) null else it.getString(field)
            ScanEntry(it.getString("id"), it.getString("key"), it.getString("folder"), it.getString("name"),
                ScanPhase.valueOf(it.getString("phase")), it.getLong("observed"), it.getLong("updated"),
                it.getLong("revision"), it.getInt("attempts"), it.getString("notice"), it.getString("source"),
                optional("explicit"), optional("logical"), optional("expected"), it.getLong("from"),
                it.getLong("until"), it.getBoolean("sheets"), it.optBoolean("allowEstimate"))
        }
    }
}

internal object ScanPolicy {
    const val QUIET = 30_000L
    const val CONFIRM_ESTIMATE = "只能按修改时间估算，可能是复制的旧录音。确认要同步此文件后，请点重新核对并重试"
    private val temporary = Regex("""(?i)(?:^\.|^~|^#|(?:\.|_)(?:tmp|temp|partial|part|pending|download|crdownload|lock|bak|cache|trash)(?:\.|$)|~$)""")
    private val unsupported = setOf("txt", "json", "xml", "png", "jpg", "jpeg", "pdf", "log", "srt", "db")

    fun candidate(name: String, mime: String?): Boolean {
        val display = name.trim().lowercase(Locale.ROOT)
        if (display.isEmpty() || display.length > 255 || '/' in display || '\\' in display ||
            display.any { it.isISOControl() } || temporary.containsMatchIn(display) ||
            display.substringAfterLast('.', "") in unsupported) return false
        val kind = mime?.lowercase(Locale.ROOT)?.substringBefore(';')
        return kind.isNullOrBlank() || acceptsSharedAudioType(kind) ||
            kind in setOf("application/octet-stream", "video/*", "*/*")
    }

    /** No elapsed-time watermark. A partially enumerated directory must be retried as a whole. */
    fun observe(file: ScanFile, previous: ScanEntry?, baselineDone: Boolean, addedAt: Long,
                revision: Long, now: Long, sheets: Boolean = false): ScanEntry {
        if (previous?.key == file.key) {
            return when {
                !previous.pending -> previous
                !previous.history && previous.fromMs < addedAt ->
                    previous.state(ScanPhase.HISTORY, now, "自动同步曾暂停，请通过同步历史录音确认")
                previous.history && previous.revision != revision ->
                    previous.state(ScanPhase.HISTORY, now, "设置已变更，请重新预扫历史录音")
                previous.observedAt > now || previous.updatedAt > now ->
                    previous.copy(phase = ScanPhase.WAIT, observedAt = now, updatedAt = now, attempts = 0)
                else -> previous
            }
        }
        // A new version starts its own observation interval. Never inherit a history batch's grant.
        val phase = when {
            previous?.history == true -> ScanPhase.HISTORY
            previous?.phase in setOf(ScanPhase.FILTERED, ScanPhase.REVIEW, ScanPhase.CANCELLED) -> ScanPhase.REVIEW
            file.modified in 1 until addedAt -> if (baselineDone) ScanPhase.HISTORY else ScanPhase.BASE
            else -> ScanPhase.WAIT
        }
        val notice = when (phase) {
            ScanPhase.HISTORY -> "请通过同步历史录音重新预扫"
            ScanPhase.REVIEW -> "文件已变化，请重新核对筛选条件"
            else -> ""
        }
        return ScanEntry(file.id, file.key, file.folder, if (phase == ScanPhase.BASE) "" else file.name,
            phase, now, now, revision, notice = notice, fromMs = addedAt, sheets = sheets)
    }

    fun ready(entry: ScanEntry, file: ScanFile, now: Long): Boolean =
        entry.key == file.key && entry.pending && now >= entry.observedAt + QUIET &&
            now >= entry.nextCheck && file.stableMetadata(now) && file.size <= AudioImportRepository.SOURCE_LIMIT

    fun approved(choice: HistoryChoice, preview: SyncPreview, sheets: Boolean, now: Long): ScanEntry {
        val file = choice.file
        require(choice.hash.matches(Regex("[0-9a-f]{64}")) && choice.source.isNotBlank())
        return ScanEntry(file.id, file.key, file.folder, file.name, ScanPhase.WAIT,
            choice.observedAt, now, preview.revision, source = choice.source, expectedHash = choice.hash,
            fromMs = preview.fromMs, untilMs = preview.untilMs, sheets = sheets,
            allowEstimate = preview.fromMs == 0L && preview.untilMs == Long.MAX_VALUE - 1)
    }
}
