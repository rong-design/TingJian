package cn.anran.aiassistant.direct.phonesync

import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.AudioImportTime
import cn.anran.aiassistant.direct.capture.SyncedResult
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ApprovedFile(
    val row: ScanEntry, val file: ScanFile, val track: ScanTrack, val decision: SyncDecision,
    val stamp: PhoneStamp,
)

internal class ScanEngine(
    private val config: SyncConfig,
    private val clock: () -> Long,
    private val classify: (SyncFolder, ScanFile, Long, String?) -> SyncDecision,
    private val duplicate: (String) -> Boolean,
    val sheetsEnabled: Boolean = config.sheets,
) {
    private suspend fun <T> readable(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) { throw error }
    catch (error: MaintenanceBusy) { throw error }
    catch (error: SecurityException) { throw error }
    catch (_: Exception) { null }

    private suspend fun track(documents: ScanDocuments, file: ScanFile): ScanTrack? {
        if (!file.stableMetadata(clock()) || file.size > AudioImportRepository.SOURCE_LIMIT) return null
        return readable { documents.probe(file) }?.takeIf { it.durationMs > 0 }
    }

    /** No worker registration, ledger writes or network APIs are reachable from this path. */
    suspend fun preview(
        fromMs: Long, untilMs: Long, providers: List<Pair<SyncFolder, ScanDocuments>>,
        snapshot: (SyncFolder) -> Map<String, ScanEntry>, active: (SyncFolder) -> Boolean,
    ): SyncPreview {
        require(fromMs >= 0 && untilMs > fromMs)
        val choices = mutableListOf<HistoryChoice>()
        val hashes = mutableSetOf<String>()
        var duplicates = 0
        var filtered = 0
        var review = 0
        var duration = 0L
        for ((folder, documents) in providers) {
            check(active(folder))
            val seen = snapshot(folder)
            for (file in documents.list()) {
                currentCoroutineContext().ensureActive()
                check(active(folder))
                val now = clock()
                val fromName = AudioImportTime.fromName(file.name, now)
                if (fromName != null && fromName !in fromMs until untilMs) continue
                val track = track(documents, file)
                if (track == null) {
                    review++
                    continue
                }
                val start = AudioImportTime.resolve(file.name, track.date, file.modified, track.durationMs, now)
                if (!start.known || (start.estimated && (fromMs != 0L || untilMs != Long.MAX_VALUE))) {
                    review++
                    continue
                }
                if (start.at !in fromMs until untilMs) continue
                val previous = seen[file.id]
                if (previous?.key == file.key && previous.phase in setOf(
                        ScanPhase.RUNNING, ScanPhase.QUEUED, ScanPhase.SAVED, ScanPhase.DUPLICATE)) {
                    duplicates++
                    continue
                }
                val decision = classify(folder, file, track.durationMs, null)
                when (decision.status) {
                    "FILTERED" -> filtered++
                    "OK" -> {
                        check(active(folder))
                        val hash = readable { documents.digest(file) }
                        when {
                            hash == null -> review++
                            !hashes.add(hash) || duplicate(hash) -> duplicates++
                            else -> {
                                choices.add(HistoryChoice(file, previous, hash, decision.source, now, track.durationMs))
                                duration = Math.addExact(duration, track.durationMs)
                            }
                        }
                    }
                    else -> review++
                }
            }
            check(active(folder))
        }
        val count = choices.size
        return SyncPreview(count + duplicates + filtered + review, count, filtered, duplicates, review,
            duration, config.generation, config.revision, fromMs, untilMs - 1, choices.toList(), sheetsEnabled)
    }

    /** Seal a history selection as an all-or-nothing transaction. Never substitute a fresh directory listing. */
    fun confirmed(
        preview: SyncPreview, allowSheets: Boolean, current: (HistoryChoice) -> ScanEntry?,
    ): List<ScanEntry> {
        check(config.enabled && preview.generation == config.generation && preview.revision == config.revision &&
            preview.choices.isNotEmpty() && preview.choices.size == preview.eligible)
        return preview.choices.map { choice ->
            check(config.folders.any { it.id == choice.file.folder } && choice.source in config.sources)
            check(current(choice) == choice.seen)
            ScanPolicy.approved(choice, preview, preview.sheets && allowSheets && sheetsEnabled, clock())
        }
    }

    suspend fun process(
        folder: SyncFolder, documents: ScanDocuments, row: ScanEntry, file: ScanFile, ready: () -> Boolean,
        submit: suspend (ApprovedFile) -> SyncedResult,
    ): ScanEntry {
        val now = clock()
        check(row.id == file.id && file.folder == folder.id && row.key == file.key)
        if (!row.pending || now < row.nextCheck || now < row.observedAt + ScanPolicy.QUIET) return row
        if (row.history && row.revision != config.revision)
            return row.state(ScanPhase.HISTORY, now, "设置已变更，请重新预扫历史录音")
        if (file.size > AudioImportRepository.SOURCE_LIMIT)
            return row.state(ScanPhase.FAILED, now, "单个文件最大支持 1 GiB")
        if (!ScanPolicy.ready(row, file, now))
            return row.unstable(now, "文件仍在写入或缺少大小、修改时间")
        val track = track(documents, file) ?: return row.unstable(now, "无法确认完整音轨和时长，请核对文件")
        val start = AudioImportTime.resolve(file.name, track.date, file.modified, track.durationMs, now)
        if (!start.known || start.at !in row.fromMs..row.untilMs ||
            (!row.history && row.fromMs < folder.addedAt) || (row.history && start.estimated && !row.allowEstimate))
            return row.state(ScanPhase.HISTORY, now, "录音时间不在已确认范围内，请重新预扫")
        val decision = classify(folder, file, track.durationMs, row.explicit)
        val selected = row.copy(source = decision.source, revision = config.revision,
            sheets = row.sheets && sheetsEnabled)
        when {
            decision.status == "FILTERED" -> return selected.state(ScanPhase.FILTERED, now, decision.reason)
            decision.status != "OK" -> return selected.state(ScanPhase.REVIEW, now, decision.reason)
            row.history && row.source != decision.source ->
                return row.state(ScanPhase.HISTORY, now, "来源发生变化，请重新预扫")
            !ready() -> return selected.state(ScanPhase.AUTH, now, "请核对云转写与临时存储授权")
        }
        if (start.estimated && !selected.allowEstimate)
            return selected.state(ScanPhase.REVIEW, now, ScanPolicy.CONFIRM_ESTIMATE)
        val stamp = PhoneStamp(folder.id, decision.source, row.history, selected.sheets, config.generation, config.revision)
        val result = submit(ApprovedFile(selected.state(ScanPhase.RUNNING, now), file, track, decision, stamp))
        val finished = clock()
        return when (result.status) {
            "SAVED" -> selected.state(ScanPhase.SAVED, finished, result.notice, result.logicalId)
            "DUPLICATE" -> selected.state(ScanPhase.DUPLICATE, finished, result.notice, result.logicalId)
            "FILTERED" -> selected.state(ScanPhase.FILTERED, finished, result.notice)
            "REVIEW" -> selected.state(ScanPhase.REVIEW, finished, result.notice)
            "CANCELLED" -> selected.state(ScanPhase.CANCELLED, finished, result.notice)
            "CHANGED" -> if (row.history) selected.state(ScanPhase.HISTORY, finished, "文件已变化，请重新预扫")
                else selected.unstable(finished, "文件仍在变化，请等待录音结束")
            else -> selected.state(ScanPhase.FAILED, finished, result.notice.ifBlank { "请核对录音后重试" })
        }
    }
}
