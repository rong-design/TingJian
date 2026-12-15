package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.net.Uri
import cn.anran.aiassistant.direct.cloud.VocabularyDispatch
import cn.anran.aiassistant.direct.phonesync.PhoneStamp
import cn.anran.aiassistant.direct.phonesync.PhoneSync
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import org.json.JSONObject

/** The scanner owns the provider grant and its discovery row. The existing intake owns all private files. */
internal data class SyncedImport(
    val uri: Uri, val name: String, val stamp: PhoneStamp, val key: String, val size: Long, val modified: Long,
    val durationMs: Long, val minimumMs: Long, val participants: Set<String>, val recordingType: String = "AUTO",
    val expectedHash: String? = null, val fromMs: Long = 0, val untilMs: Long = Long.MAX_VALUE, val allowEstimate: Boolean = false,
) {
    fun freeze(app: Context): AudioImportBatch {
        require(recordingType in setOf("AUTO", "CALL", "MEETING"))
        val rule = ImportRule(stamp, key, size, modified, durationMs, minimumMs, expectedHash, fromMs, untilMs, allowEstimate)
        val repo = StrategyRepository.get(app)
        val snapshot = synchronized(repo) {
            val settings = repo.importDefaults().copy(participants = participants, recordingType = recordingType)
            repo.importedFileSnapshot(app, settings)
        }
        val file = PendingImportFile(uri, AudioImportRepository.displayName(name), snapshot, sync = rule)
        val frozen = VocabularyDispatch.freezeImport(app, file.id, stamp.generation, file.strategy)
        return AudioImportBatch(stamp.generation, listOf(file.copy(strategy = frozen)))
    }
}

internal data class SyncedResult(val status: String, val logicalId: String? = null, val notice: String = "") {
    companion object {
        fun failure(error: Exception): SyncedResult {
            val state = when (error.message) {
                "IMPORT_FILTERED" -> "FILTERED"
                "IMPORT_REVIEW", "IMPORT_TIME_RANGE" -> "REVIEW"
                "IMPORT_CHANGED", "IMPORT_SOURCE_INCOMPLETE", "IMPORT_AUDIO_TRUNCATED" -> "CHANGED"
                "IMPORT_CANCELLED", "IMPORT_GENERATION_CHANGED" -> "CANCELLED"
                else -> "FAILED"
            }
            return SyncedResult(state, notice = importFailureNotice(error))
        }
        fun result(row: PendingImportFile) = when (row.status) {
            ImportStatus.SAVED -> SyncedResult("SAVED", row.id)
            ImportStatus.DUPLICATE -> SyncedResult("DUPLICATE", row.duplicateOf, row.error.orEmpty())
            ImportStatus.CANCELLED -> SyncedResult("CANCELLED", notice = "已取消")
            else -> SyncedResult(row.outcome ?: "FAILED", notice = row.error ?: "导入尚未完成，请稍后重试")
        }
    }
}

/** Only pending rows retain the SAF grant reference, filter snapshot and permission epoch. */
internal data class ImportRule(
    val stamp: PhoneStamp, val key: String, val size: Long, val modified: Long, val durationMs: Long,
    val minimumMs: Long, val expectedHash: String?, val fromMs: Long, val untilMs: Long, val allowEstimate: Boolean = false,
) {
    init {
        require(ImportIdentity.validHash(key) && (expectedHash == null || ImportIdentity.validHash(expectedHash)))
        require(!stamp.history || expectedHash != null)
        require(size > 0 && modified > 0 && durationMs > 0 && minimumMs >= 0 && fromMs in 0..untilMs)
    }

    fun verifyAccess(app: Context, valid: () -> Boolean) {
        check(valid() && PhoneSync.valid(app, stamp)) { "IMPORT_SCOPE_CHANGED" }
    }

    fun verifySource(bytes: Long?, time: Long?, name: String?, expectedName: String) {
        check(bytes == size && modified == time && name != null &&
            AudioImportRepository.displayName(name) == expectedName) { "IMPORT_CHANGED" }
    }

    fun verifyCopy(bytes: Long, sha256: String) {
        check(bytes == size && (expectedHash == null || sha256 == expectedHash)) { "IMPORT_CHANGED" }
    }

    fun verifyDecoded(samples: Long, start: AudioImportTime.Start) {
        val actual = samples * 1000 / WaveHeader.RATE
        // Metadata duration rounds to codec frame boundaries. Large discrepancies can be a partial decode.
        check(actual > 0 && kotlin.math.abs(actual - durationMs) <= 250) { "IMPORT_CHANGED" }
        check(actual >= minimumMs) { "IMPORT_FILTERED" }
        check(start.known && (!start.estimated || allowEstimate) && start.at in fromMs..untilMs) { "IMPORT_TIME_RANGE" }
    }

    fun encode(): JSONObject = JSONObject().put("folder", stamp.folder).put("source", stamp.source)
        .put("history", stamp.history).put("sheets", stamp.sheets).put("generation", stamp.generation)
        .put("revision", stamp.revision).put("key", key).put("size", size).put("modified", modified)
        .put("duration", durationMs).put("minimum", minimumMs).put("hash", expectedHash)
        .put("from", fromMs).put("until", untilMs).put("allowEstimate", allowEstimate)

    companion object {
        fun decode(data: JSONObject): ImportRule {
            val stamp = PhoneStamp(data.getString("folder"), data.getString("source"),
                data.getBoolean("history"), data.getBoolean("sheets"), data.getLong("generation"),
                data.getLong("revision"))
            return ImportRule(stamp, data.getString("key"), data.getLong("size"), data.getLong("modified"),
                data.getLong("duration"), data.getLong("minimum"), data.optString("hash").ifBlank { null },
                data.getLong("from"), data.getLong("until"), data.optBoolean("allowEstimate"))
        }
    }
}
