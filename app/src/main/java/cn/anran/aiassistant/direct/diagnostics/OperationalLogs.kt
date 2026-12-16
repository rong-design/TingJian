package cn.anran.aiassistant.direct.diagnostics

import android.content.Context
import cn.anran.aiassistant.direct.capture.CaptureEventHealth
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.AudioRetention
import cn.anran.aiassistant.direct.maintenance.BackupHistory
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.phonesync.ScanEntry
import cn.anran.aiassistant.direct.phonesync.ScanFile
import cn.anran.aiassistant.direct.phonesync.callSources
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CancellationException

/** Read only active operating ledgers. No scanner, picker, migration, recovery, calendar provider or worker calls. */
internal object OperationalLogs {
    fun write(app: Context, store: LocalStore, generation: Long, salt: String, emit: (String, JSONObject) -> Unit): JSONObject {
        require(salt.isNotBlank())
        val settings = app.getSharedPreferences("settings", 0)
        fun current() = settings.getLong("generation", 0) == generation
        check(current())
        val report = Sections(emit)
        val reader = Reader(app, store, generation, salt)
        report.section("conversation_receipts") { reader.conversationReceipts(it) }
        report.section("recording_receipts") { reader.recordingReceipts(it) }
        report.section("phone_folders") { reader.phone(false, it) }
        report.section("phone_files") { reader.phone(true, it) }
        report.section("audio_import") { reader.imports(it) }
        report.section("audio_retention") { reader.audio(it) }
        report.section("backup") { send ->
            val prefs = app.getSharedPreferences("maintenance_private", 0)
            if (prefs.getBoolean("export_pending", false)) send(JSONObject().put("state", "UNCONFIRMED"))
            BackupHistory.read(prefs).forEach {
                send(JSONObject().put("state", "VERIFIED").put("created_at", it.createdAt).put("bytes", it.bytes))
            }
        }
        report.section("maintenance") { reader.maintenance(it) }
        report.section("cleanup") { reader.cleanup(it) }
        for (kind in listOf("task_calendar", "birthday_calendar")) report.section(kind) { send ->
            val prefs = app.getSharedPreferences(kind + "_private", 0)
            if (prefs.getLong("generation", -1) == generation && prefs.contains("token")) {
                val active = prefs.getBoolean("enabled", false)
                val paused = !active && prefs.getBoolean("paused", false)
                val state = if (active) "ENABLED" else if (paused) "PAUSED" else "CLEANUP_PENDING"
                val row = JSONObject().put("state", state)
                    .put("problem", OperationalLogFields.calendarProblem(prefs.getString("problem", null)))
                if (active || paused) row.put("checked_at", prefs.getLong("checkedAt", 0).takeIf { it > 0 })
                    .put("count", prefs.getInt("count", -1).takeIf { it >= 0 })
                send(row)
            }
        }
        report.section("capture_health") { send ->
            val health = CaptureEventHealth.state.value
            send(JSONObject().put("omitted", health.omitted).put("pending", health.pending))
        }
        check(current())
        return report.summary()
    }

    internal class Sections(private val emit: (String, JSONObject) -> Unit) {
        private val counts = JSONObject()
        private val failed = JSONArray()
        fun section(name: String, block: ((JSONObject) -> Unit) -> Unit) {
            var writing = false
            var rows = 0L
            try {
                block { row ->
                    writing = true
                    emit(name, row)
                    writing = false
                    rows++
                }
            } catch (e: Exception) {
                if (writing || e is CancellationException || e is InterruptedException) throw e
                failed.put(name)
            }
            counts.put(name, rows)
        }
        fun summary() = JSONObject().put("counts", counts).put("unavailable", failed.length() > 0).put("failed_modules", failed)
    }

    private class Reader(val app: Context, val store: LocalStore, val generation: Long, val salt: String) {
        private val db get() = store.openHelper.readableDatabase
        private fun value(key: String) = db.query("SELECT value FROM local_meta WHERE id=?", arrayOf(key))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        private fun rows(prefix: String, read: (String, String) -> Unit) {
            val until = prefix.removeSuffix(":") + ";"
            db.query("SELECT id,value FROM local_meta WHERE id>=? AND id<? ORDER BY id", arrayOf(prefix, until)).use { c ->
                while (c.moveToNext()) read(c.getString(0).removePrefix(prefix), c.getString(1))
            }
        }
        private fun exists(id: String) = db.query("SELECT 1 FROM recordings WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
        private fun JSONObject.conversation(logical: String?) = apply {
            if (!logical.isNullOrBlank()) put("conversation_ref", DiagnosticPolicy.alias(salt, "conversation:$logical"))
        }

        // Old title receipts have no generation field, so only join them to extant non-sample groups.
        fun conversationReceipts(send: (JSONObject) -> Unit) {
            db.query("""SELECT c.ref,substr(a.value,1,32),substr(i.value,1,10),substr(j.value,1,10) FROM
                (SELECT DISTINCT COALESCE(NULLIF(logicalId,''),id) AS ref FROM recordings
                 WHERE endReason NOT LIKE 'VOICE_SAMPLE%') c
                LEFT JOIN local_meta a ON a.id='topic-attempt:'||c.ref
                LEFT JOIN local_meta i ON i.id=?||c.ref
                LEFT JOIN local_meta j ON j.id=?||c.ref
                WHERE a.id IS NOT NULL OR i.id IS NOT NULL OR j.id IS NOT NULL""",
                arrayOf("topic-intent:$generation:", "summary-intent:$generation:")).use { c ->
                while(c.moveToNext()) {
                    val row = JSONObject().conversation(c.getString(0))
                    row.put("title", c.getString(1)?.substringBefore(':')
                        ?.takeIf { it in setOf("SENT","COMPLETE","FAILED","STALE") } ?: "NO_STATUS")
                    row.put("title_pending", c.getString(2)?.startsWith("pending:")==true)
                    row.put("summary_intent", intent(c.getString(3)))
                    send(row)
                }
            }
        }

        private fun intent(raw: String?) = when {
            raw==null -> "NONE"
            raw.startsWith("held:") -> "HELD"
            raw.startsWith("pending:") -> "PENDING"
            raw.startsWith("planned:") -> "PLANNED"
            else -> "OTHER"
        }

        fun recordingReceipts(send: (JSONObject) -> Unit) {
            db.query("""SELECT r.id,COALESCE(NULLIF(r.logicalId,''),r.id),substr(s.value,1,160),
                substr(v.value,1,10),t.id IS NOT NULL FROM recordings r
                LEFT JOIN local_meta s ON s.id=?||r.id
                LEFT JOIN local_meta v ON v.id=?||r.id
                LEFT JOIN local_meta t ON t.id=?||r.id
                WHERE s.id IS NOT NULL OR v.id IS NOT NULL OR t.id IS NOT NULL""",
                arrayOf("voice-diag-stream:$generation:", "voice-plan:$generation:", "summary-tail:$generation:")).use { c ->
                while(c.moveToNext()){
                    val row = JSONObject().conversation(c.getString(1))
                        .put("recording_ref", DiagnosticPolicy.alias(salt,"recording:"+c.getString(0)))
                        .put("voice_plan",intent(c.getString(3))).put("has_summary_tail",c.getInt(4)==1)
                    c.getString(2)?.split(':')?.takeIf { it.size==3 }?.let { fields ->
                        row.put("stream_start",fields[1].toLongOrNull()?.takeIf { it>=0 })
                        row.put("acknowledged_voiceprints",fields[2].toIntOrNull()?.takeIf { it in 0..50 })
                    }
                    send(row)
                }
            }
        }

        fun phone(files: Boolean, send: (JSONObject) -> Unit) {
            val settings = app.getSharedPreferences("settings", 0)
            val raw = settings.getString("phone_sync_v1", null) ?: return
            val config = JSONObject(raw)
            if (config.getLong("g") != generation) return
            val folders = config.getJSONArray("folders")
            val enabled = config.getBoolean("on")
            val revision = config.getLong("rev")
            for (i in 0 until folders.length()) {
                val folder = folders.getJSONObject(i)
                val id = folder.getString("id")
                val bucket = ScanFile.hash(id, folder.getString("uri"))
                val prefix = "phone-scan-v1:$generation:$bucket:"
                if (!files) {
                    val kind = folder.optString("kind").takeIf { it == "MIXED" || it in callSources } ?: "UNKNOWN"
                    send(JSONObject().put("folder", i + 1).put("enabled", enabled).put("kind", kind)
                        .put("added_at", folder.getLong("at")).put("last_scan_at", value(prefix + "scan")?.toLongOrNull())
                        .put("reason", OperationalLogFields.reason(value(prefix + "error"))))
                    continue
                }
                var number = 0L
                rows(prefix + "file:") { key, data ->
                    val row = if (data.startsWith("base:")) JSONObject().put("state", "BASE") else {
                        val entry = ScanEntry.decode(data)
                        check(entry.folder == id && entry.id == key)
                        val logical = entry.logicalId?.takeIf(::exists)
                        OperationalLogFields.scan(entry, revision, enabled).conversation(logical)
                            .put("target_removed", entry.logicalId != null && logical == null)
                    }
                    send(row.put("folder", i + 1).put("file", ++number))
                }
            }
            check(raw == settings.getString("phone_sync_v1", null))
        }

        fun imports(send: (JSONObject) -> Unit) {
            val now = System.currentTimeMillis()
            fun batch(id: String?, data: String) {
                val header = JSONObject(data)
                if (header.getLong("generation") != generation) return
                val batchId = header.getString("id")
                check(id == null || batchId == id)
                val files = header.getJSONArray("files")
                val ref = DiagnosticPolicy.alias(salt, "import:$batchId")
                for (i in 0 until files.length()) {
                    val file = files.getString(i)
                    val source = JSONObject(value("audio-import:file:" + file) ?: continue)
                    val row = OperationalLogFields.imported(source, now, generation, file, ::exists) ?: continue
                    val logical = when (row.getString("state")) {
                        "SAVED" -> file
                        "DUPLICATE" -> source.optString("duplicateOf")
                        else -> null
                    }
                    send(row.put("batch_ref", ref).put("file", i + 1).put("legacy", id == null)
                        .put("created_at", header.optLong("created").takeIf { it > 0 }).conversation(logical))
                }
            }
            rows("audio-import:batch:") { id, data -> batch(id, data) }
            value("audio-import:confirmed")?.let { batch(null, it) }
        }

        fun audio(send: (JSONObject) -> Unit) {
            val pending = value("audio-retention-pending:$generation")
            val query = """SELECT r.id,COALESCE(NULLIF(r.logicalId,''),r.id),c.value,a.value=r.samples
                FROM recordings r
                LEFT JOIN local_meta c ON c.id=?||r.id
                LEFT JOIN local_meta a ON a.id=?||r.id
                WHERE r.id=? OR c.id IS NOT NULL OR a.id IS NOT NULL"""
            db.query(query, arrayOf(AudioRetention.key(generation, ""), AudioRetention.inputKey(generation, ""), pending.orEmpty())).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val state = when {
                        pending == id -> "RECONCILIATION_PENDING"
                        c.getString(2) == AudioRetention.CLEARED -> "CLEARED_MARKER"
                        !c.isNull(2) -> "UNKNOWN_MARKER"
                        else -> "INPUT_RECEIPT"
                    }
                    send(JSONObject().put("state", state).put("recording_ref", DiagnosticPolicy.alias(salt, "recording:$id"))
                        .put("input_matched", !c.isNull(3) && c.getInt(3) == 1).conversation(c.getString(1)))
                }
            }
        }

        // AtomicFile.openRead can rename a backup or remove a staging file. Never perform either action.
        private fun journal(name: String): String? = synchronized(MaintenanceLedger) {
            val dir = File(app.filesDir, "maintenance").toPath()
            check(!Files.isSymbolicLink(dir))
            val backup = dir.resolve(name + ".bak")
            val file = if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) backup else dir.resolve(name)
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return@synchronized null
            check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            val size = Files.size(file)
            check(size in 1L..16L * 1024 * 1024)
            val buffer = ByteArray(size.toInt())
            Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
                java.io.DataInputStream(input).readFully(buffer)
                check(input.read() == -1)
            }
            String(buffer, Charsets.UTF_8)
        }

        fun maintenance(send: (JSONObject) -> Unit) {
            value("last_restore")?.let {
                val row = JSONObject(it)
                if (row.getLong("generation") == generation)
                    send(JSONObject().put("state", "RESTORED").put("completed_at", row.getLong("completedAt")))
            }
            journal("last-clear.json")?.let {
                val row = JSONObject(it)
                if (row.getLong("generation") == generation && row.getString("id") == value("last_clear_id"))
                    send(JSONObject().put("state", "CLEARED").put("created_at", row.getLong("createdAt"))
                        .put("cleanup_cloud", row.getBoolean("cleanupCloud"))
                        .put("retention_unverified", row.getBoolean("providerRetentionUnverified")))
            }
            rows("remove-conversation:$generation:") { logical, data ->
                val row = JSONObject(data)
                if (row.getLong("generation") == generation && row.getString("logical") == logical)
                    send(JSONObject().put("state", "DELETION_PENDING").put("audio_count", row.getJSONArray("audio").length())
                        .put("cache_count", row.getJSONArray("cache").length()).put("snapshot_count", row.getJSONArray("snapshots").length()))
            }
        }

        // Cleanup jobs intentionally survive a clear. The active private ledger is their owner, not a restored database.
        fun cleanup(send: (JSONObject) -> Unit) {
            val jobs = JSONArray(journal("cleanup-jobs.json") ?: return)
            check(jobs.length() <= 50_000)
            for (i in 0 until jobs.length()) send(OperationalLogFields.cleanup(jobs.getJSONObject(i)))
        }
    }
}
