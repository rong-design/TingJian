package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.provider.DocumentsContract
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.diagnostics.AudioInventory
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.maintenance.AudioRetention
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

internal class ExistingImport(val logical: String?) : IllegalStateException("IMPORT_DUPLICATE")

/** All claims and their file-state changes commit together. Keys are local-only, never exported. */
internal object ImportIdentity {
    private const val STOP = "-"
    private const val OWNER = "audio-import:owner:"
    private val hash = Regex("[0-9a-f]{64}")
    fun validHash(value: String) = hash.matches(value)
    private fun digest(value: String) =
        WavePreservation.hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
    private fun raw(generation: Long, hash: String) = "audio-import:sha:$generation:$hash"
    private fun pcm(generation: Long, hash: String) = "audio-import:pcm:$generation:$hash"
    private fun cancelled(generation: Long, file: PendingImportFile): String {
        val doc = runCatching { DocumentsContract.getDocumentId(file.uri) }.getOrNull() ?: file.uri.toString()
        return "audio-import:stop:$generation:" + digest(file.uri.authority.orEmpty() + "|" + doc)
    }

    fun pcmHash(parts: List<ImportPart>) = digest(parts.joinToString("|") { it.samples.toString() + ":" + it.digest })

    // Both byte-identical and decoded-audio duplicates must stay recognizable after local retention.
    fun ownsFingerprint(store: LocalStore, generation: Long, logical: String): Boolean {
        val meta = store.maintenance()
        val keys = meta.value(OWNER + logical)?.split('|') ?: return false
        return listOf(raw(generation, ""), pcm(generation, "")).all { prefix ->
            keys.any { key -> key.startsWith(prefix) && validHash(key.removePrefix(prefix)) && meta.value(key) == "+" + logical }
        }
    }

    fun duplicate(context: Context, generation: Long, sha: String): Boolean = OperationGate.shared {
        require(validHash(sha))
        check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation) { "IMPORT_GENERATION_CHANGED" }
        val state = LocalStore.get(context).maintenance().value(raw(generation, sha))
        // A concurrent uncommitted save may still fail. Don't mark that source as permanently consumed.
        state == STOP || state?.startsWith("+") == true
    }

    private fun checkKey(store: LocalStore, file: PendingImportFile, key: String, deferPending: Boolean = false) {
        val value = store.maintenance().value(key) ?: return
        when {
            value == STOP -> if (file.sync != null) throw ExistingImport(null)
            value == "~" + file.id || value == "~-" + file.id -> return
            value.startsWith("~") && deferPending -> return
            value.startsWith("~") -> error("IMPORT_SAVING")
            value.startsWith("+") -> {
                val logical = value.drop(1)
                if (store.recordings().find(logical) != null) throw ExistingImport(logical)
                if (file.sync != null) throw ExistingImport(null)
            }
            else -> error("IMPORT_REVIEW")
        }
    }

    // Called from AudioImportBatch.change under the same Room transaction as the receipt.
    fun transition(store: LocalStore, generation: Long, file: PendingImportFile, next: PendingImportFile) {
        val meta = store.maintenance()
        when (next.status) {
            ImportStatus.READY -> {
                if (file.sync != null && meta.value(cancelled(generation, file)) != null) throw ExistingImport(null)
                // A copy can overlap the prior owner's final move. The conversion mutex will serialize
                // them and recheck the claim at SAVING, when the previous row is normally committed.
                next.sourceHash?.let { checkKey(store, next, raw(generation, it), deferPending = true) }
            }
            ImportStatus.SAVING -> {
                val keys = listOfNotNull(next.sourceHash?.let { raw(generation, it) }, next.audioHash?.let { pcm(generation, it) })
                for (key in keys) checkKey(store, next, key)
                for (key in keys) {
                    val prefix = if (meta.value(key) == STOP) "~-" else "~"
                    meta.put(LocalMeta(key, prefix + file.id))
                }
            }
            ImportStatus.SAVED -> {
                val keys = listOfNotNull(file.sourceHash?.let { raw(generation, it) }, file.audioHash?.let { pcm(generation, it) })
                for (key in keys) checkKey(store, file, key)
                for (key in keys) meta.put(LocalMeta(key, "+" + file.id))
                if (keys.isNotEmpty()) meta.put(LocalMeta(OWNER + file.id, keys.joinToString("|")))
                meta.remove(cancelled(generation, file))
            }
            ImportStatus.FAILED -> {
                val keys = listOfNotNull(file.sourceHash?.let { raw(generation, it) }, file.audioHash?.let { pcm(generation, it) })
                for (key in keys) when (meta.value(key)) {
                    "~" + file.id -> meta.remove(key)
                    "~-" + file.id -> meta.put(LocalMeta(key, STOP))
                }
            }
            ImportStatus.CANCELLED -> {
                val key = file.sourceHash?.let { raw(generation, it) } ?: cancelled(generation, file)
                if (meta.value(key) == null) meta.put(LocalMeta(key, STOP))
            }
            else -> Unit
        }
    }

    fun forget(store: LocalStore, logical: String) {
        val meta = store.maintenance()
        val entry = meta.value(OWNER + logical) ?: return
        for (key in entry.split('|')) {
            if (meta.value(key) == "+" + logical) meta.put(LocalMeta(key, STOP))
        }
        meta.remove(OWNER + logical)
    }

    // Old imports and restores have no digest index. Only read a small set of plausible private WAVs,
    // outside any transaction. Duration, time and names alone never merge sessions.
    internal const val LEGACY_SQL = """
        SELECT COALESCE(NULLIF(r.logicalId,''),r.id) AS lid, SUM(r.samples), MIN(r.startedAt)
        FROM recordings r
        WHERE r.endReason='IMPORTED_AUDIO'
          AND NOT EXISTS (SELECT 1 FROM local_meta m
                          WHERE m.id='audio-import:owner:'||COALESCE(NULLIF(r.logicalId,''),r.id))
        GROUP BY COALESCE(NULLIF(r.logicalId,''),r.id)
        HAVING ABS(SUM(r.samples)-?)<=4000
        ORDER BY ABS(SUM(r.samples)-?) LIMIT 17
    """

    private data class Candidate(val logical: String, val samples: Long, val at: Long)

    fun verifyLegacy(app: Context, file: PendingImportFile, parts: List<ImportPart>, start: Long, check: () -> Unit) {
        val samples = parts.sumOf { it.samples }
        val candidates = OperationGate.shared {
            check()
            val store = LocalStore.get(app)
            val db = store.openHelper.readableDatabase
            // Restores deliberately omit the original phone's import claims. No WAV remains
            // for a definitive comparison after retention. Require review before billing, even
            // for a manual pick. Do not automatically merge merely on a matching duration.
            val generation = app.getSharedPreferences("settings", 0).getLong("generation", 0)
            if (db.query(CLEARED_LEGACY_SQL, arrayOf(AudioRetention.key(generation, ""), AudioRetention.CLEARED, samples))
                    .use { it.moveToFirst() }) error("IMPORT_REVIEW")
            db.query(LEGACY_SQL, arrayOf(samples, samples)).use { row ->
                buildList { while (row.moveToNext()) add(Candidate(row.getString(0), row.getLong(1), row.getLong(2))) }
            }
        }
        val root = File(app.filesDir, "audio")
        var unsure = candidates.size > 16
        for (old in candidates.take(16)) {
            val (rows, name) = OperationGate.shared {
                check()
                val db = LocalStore.get(app)
                val info = db.maintenance().value(SessionInfo.key(old.logical))
                db.business().conversationSegmentsNow(old.logical) to info?.let { JSONObject(it).optString("name") }
            }
            val sameLength = samples == old.samples
            val similar = name == file.name || kotlin.math.abs(old.at - start) < 1000
            if (!sameLength || rows.map { it.samples } != parts.map { it.samples }) {
                if (similar || sameLength) unsure = true
                continue
            }
            val same = try {
                rows.indices.all { i ->
                    val source = File(rows[i].path)
                    if (!AudioInventory.inside(root, source) || source.length() != 44L + parts[i].samples * 2) {
                        unsure = true
                        false
                    } else match(source, parts[i], check)
                }
            } catch (_: java.io.IOException) {
                unsure = true
                false
            }
            if (same) {
                OperationGate.shared {
                    check()
                    if (LocalStore.get(app).business().conversationSegmentsNow(old.logical) == rows)
                        throw ExistingImport(old.logical)
                }
                unsure = true
            }
        }
        if (unsure && file.sync != null) error("IMPORT_REVIEW")
    }

    internal const val CLEARED_LEGACY_SQL = """
        SELECT 1 FROM recordings r
        LEFT JOIN local_meta m ON m.id=?||r.id AND m.value=?
        WHERE r.endReason='IMPORTED_AUDIO'
          AND NOT EXISTS (SELECT 1 FROM local_meta o
                          WHERE o.id='audio-import:owner:'||COALESCE(NULLIF(r.logicalId,''),r.id))
        GROUP BY COALESCE(NULLIF(r.logicalId,''),r.id)
        HAVING COUNT(m.id)>0 AND SUM(r.samples)=?
        LIMIT 1
    """

    internal fun match(source: File, part: ImportPart, check: () -> Unit): Boolean {
        DataInputStream(source.inputStream()).use { input ->
            val header = ByteArray(44)
            input.readFully(header)
            if (!header.contentEquals(WaveHeader.bytes(part.samples * 2))) throw java.io.IOException("IMPORT_RECEIPT_CHANGED")
            val sha = MessageDigest.getInstance("SHA-256")
            val block = ByteArray(128 * 1024)
            while (true) {
                check()
                val count = input.read(block)
                if (count < 0) break
                sha.update(block, 0, count)
            }
            return WavePreservation.hex(sha.digest()) == part.digest
        }
    }
}
