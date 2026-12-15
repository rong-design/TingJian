package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.cloud.TranscriptTailRecovery
import cn.anran.aiassistant.direct.cloud.VoiceBackfillPlanner
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy
import cn.anran.aiassistant.direct.summary.LogicalSummaries
import cn.anran.aiassistant.direct.summary.SummarySourceJournal
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/** Journal the intended identities before the first move. Resume the same publication after process death. */
internal object AudioImportCommit {
    fun plan(app: Context, batch: AudioImportBatch, file: PendingImportFile, parts: List<ImportPart>,
             start: Long, now: Long, estimated: Boolean = false): String {
        val rows = JSONArray()
        for ((index, part) in parts.withIndex()) {
            val gaps = JSONArray()
            for (gap in part.gaps) gaps.put(JSONArray().put(gap.start).put(gap.end))
            rows.put(JSONObject().put("id", if (index == 0) file.id else UUID.randomUUID().toString())
                .put("samples", part.samples).put("gaps", gaps).put("hash", part.digest))
        }
        return JSONObject().put("parts", rows).put("start", start).put("added", now).put("estimated", estimated)
            .put("voice", VoiceBackfillPlanner.allowed(app, batch.generation))
            .put("summary", LogicalSummaries.automaticAllowed(app, batch.generation))
            .put("autoOutputs", JSONArray(LogicalSummaries.autoFeatures(app))).toString()
    }

    internal data class Piece(val row: Recording, val gaps: List<SampleRange>, val digest: String)

    internal fun unpack(plan: JSONObject, root: File, logical: String): List<Piece> {
        val parts = plan.getJSONArray("parts")
        require(parts.length() > 0)
        val wall = plan.getLong("start")
        var offset = 0L
        val ids = mutableSetOf<String>()
        return (0 until parts.length()).map { i ->
            val item = parts.getJSONObject(i)
            val id = item.getString("id")
            require(UUID.fromString(id).toString() == id && ids.add(id) && (i != 0 || id == logical))
            val samples = item.getLong("samples")
            require(samples in 1..AudioImportSegments.FOUR_HOURS)
            val start = wall + offset * 1000 / WaveHeader.RATE
            offset += samples
            val end = wall + offset * 1000 / WaveHeader.RATE
            val row = Recording(id, start, end, File(root, "$id.wav").absolutePath, samples,
                AudioImportRepository.IMPORTED, logical)
            val ranges = item.getJSONArray("gaps")
            val gaps = (0 until ranges.length()).map {
                val pair = ranges.getJSONArray(it)
                SampleRange(pair.getLong(0), pair.getLong(1)).also { range ->
                    require(range.start in 0 until range.end && range.end <= samples)
                }
            }
            Piece(row, gaps, item.getString("hash"))
        }
    }

    private fun verify(file: File, piece: Piece, hash: Boolean, check: () -> Unit) {
        val samples = piece.row.samples
        require(!Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() == 44 + 2 * samples) { "IMPORT_RECEIPT_CHANGED" }
        DataInputStream(file.inputStream()).use { input ->
            val header = ByteArray(44)
            input.readFully(header)
            require(header.contentEquals(WaveHeader.bytes(samples * 2))) { "IMPORT_RECEIPT_CHANGED" }
            if (hash) {
                val digest = MessageDigest.getInstance("SHA-256")
                val block = ByteArray(128 * 1024)
                while (true) {
                    check()
                    val n = input.read(block)
                    if (n < 0) break
                    digest.update(block, 0, n)
                }
                require(WavePreservation.hex(digest.digest()) == piece.digest) { "IMPORT_RECEIPT_CHANGED" }
            }
        }
    }

    // An interrupted publish can leave moved WAVs while its transaction was rolled back.
    // Only move checked, unreferenced files from that exact pending receipt back to staging.
    fun retract(app: Context, batch: AudioImportBatch, file: PendingImportFile, folder: File) {
        require(file.status == ImportStatus.SAVING && file.sync != null)
        val root = File(app.filesDir, "audio")
        check(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(folder.toPath()))
        val pieces = unpack(JSONObject(requireNotNull(file.plan)), root, file.id)
        pieces.forEachIndexed { index, piece ->
            val target = File(piece.row.path)
            if (target.exists()) {
                val staged = File(folder, "part-$index.wav")
                verify(target, piece, true) { batch.requireCurrent(app) }
                OperationGate.shared {
                    check(batch.reload(app, file.id) == file && !staged.exists())
                    val db = cn.anran.aiassistant.direct.data.LocalStore.get(app)
                    check(db.recordings().find(piece.row.id) == null)
                    db.openHelper.readableDatabase.query("SELECT 1 FROM recordings WHERE path=? LIMIT 1",
                        arrayOf(target.absolutePath)).use { check(!it.moveToFirst()) }
                    Files.move(target.toPath(), staged.toPath())
                }
            }
        }
    }

    fun publish(app: Context, batch: AudioImportBatch, file: PendingImportFile,
                folder: File, check: () -> Unit, recovering: Boolean, valid: () -> Boolean = { false }) {
        val root = File(app.filesDir, "audio")
        val generation = batch.generation
        val plan = JSONObject(requireNotNull(file.plan))
        val pieces = unpack(plan, root, file.id)
        val now = plan.getLong("added")
        val sources = pieces.indices.map { File(folder, "part-$it.wav") }
        require(!Files.isSymbolicLink(root.toPath()))
        // Expensive verification after an interruption runs outside the maintenance lock
        // and before any further publication. Never adopt an unrelated UUID collision.
        pieces.forEachIndexed { index, piece ->
            val target = File(piece.row.path)
            val present = target.exists()
            require(!present || recovering) { "IMPORT_RECEIPT_CHANGED" }
            verify(if (present) target else sources[index], piece, recovering, check)
        }
        file.sync?.verifyAccess(app, valid)
        OperationGate.shared {
            check()
            check(!Files.isSymbolicLink(root.toPath()) && (root.isDirectory || root.mkdir())) { "IMPORT_AUDIO_DIRECTORY" }
            val moved = mutableListOf<Pair<File, File>>()
            try {
                check(batch.change(app, file, file.end(ImportStatus.SAVED)) { store ->
                    check()
                    file.sync?.verifyAccess(app, valid)
                    val voice = plan.getBoolean("voice") && VoiceBackfillPlanner.allowed(app, generation)
                    val summary = plan.getBoolean("summary") && LogicalSummaries.automaticAllowed(app, generation)
                    val features = plan.optJSONArray("autoOutputs")?.let { list ->
                        LogicalSummaries.autoFeatures(app).intersect(List(list.length()) { list.optString(it) }.toSet())
                    }.orEmpty()
                    pieces.forEachIndexed { index, piece ->
                        val row = piece.row
                        check(!ConversationDeletion.deletedRecording(store, generation, row.id)) { "IMPORT_DELETED" }
                        check(store.recordings().find(row.id) == null) { "IMPORT_RECEIPT_CHANGED" }
                        val target = File(row.path)
                        val source = sources[index]
                        if (!target.exists()) {
                            Files.move(source.toPath(), target.toPath())
                            moved += target to source
                        } else check(recovering && !source.exists()) { "IMPORT_RECEIPT_CHANGED" }
                        verify(target, piece, false, check)
                        store.recordings().insert(row)
                        if (index == 0) SessionInfo.imported(store, file.id, now, file.name,
                            projectIds = StrategySnapshotPolicy.ids(JSONObject(file.strategy), "projectIds"), generation = generation,
                            stamp = file.sync?.stamp, estimated = plan.optBoolean("estimated"))
                        store.maintenance().put(LocalMeta(StrategySnapshotPolicy.importKey(row.id), file.strategy))
                        for (gap in piece.gaps) {
                            store.gaps().put(GapPolicy.imported(row.id, gap.start, gap.end, generation, now)
                                .copy(logicalId = file.id))
                        }
                        val ranges = Coverage.missing(SampleRange(0, row.samples), piece.gaps)
                        SummarySourceJournal.saveSeal(store, file.id, row.id, generation, mapOf("import" to ranges),
                            automatic = summary && index == 0, features = features)
                        if (voice) VoiceBackfillPlanner.saveSeal(store, row.id, generation)
                    }
                    check()
                    file.sync?.verifyAccess(app, valid)
                }) { "IMPORT_RECEIPT_CHANGED" }
            } catch (failure: Throwable) {
                // Move back only our newly created files, and only after verifying the
                // transaction did not commit. An ambiguous commit is left for replay.
                if (runCatching { batch.reload(app, file.id) == file }.getOrDefault(false)) {
                    moved.asReversed().forEach { (target, source) ->
                        runCatching { Files.move(target.toPath(), source.toPath()) }
                    }
                }
                throw failure
            }
        }
        // A crash here is safe. The existing tail, voice and summary scans can redispatch these intents.
        for (piece in pieces) {
            runCatching { TranscriptTailRecovery.schedule(app, piece.row.id, generation) }
            runCatching { VoiceBackfillPlanner.schedule(app, piece.row.id, generation) }
            runCatching { cn.anran.aiassistant.direct.identity.SpeakerOverlapIndex.schedule(app, piece.row, generation) }
        }
        runCatching { LogicalSummaries.scheduleAutomatic(app, file.id, generation) }
        runCatching { cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(app, file.id, generation) }
    }
}

