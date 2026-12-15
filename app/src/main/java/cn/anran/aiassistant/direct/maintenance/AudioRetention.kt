package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.ImportIdentity
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.diagnostics.AudioInventory
import cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator
import cn.anran.aiassistant.direct.domain.ImportProcessingRepository
import cn.anran.aiassistant.direct.domain.SessionInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

internal class OriginalCleared : IllegalStateException("ORIGINAL_CLEARED")

/** Local retention is independent of conversation deletion, provider cleanup and phone directory access. */
internal object AudioRetention {
    private const val DAYS = "audio_retention_days"
    private const val GENERATION = "audio_retention_generation"
    private const val WORK = "audio-retention-v1"
    const val CLEARED = "1"
    fun key(generation: Long, id: String) = "audio-cleared:$generation:$id"
    fun inputKey(generation: Long, id: String) = "audio-asr-closed:$generation:$id"
    private fun journal(generation: Long) = "audio-retention-pending:$generation"

    // Only one writer can commit a removal at a time. Never replay an unlink after process death.
    internal fun reconcile(store: LocalStore, generation: Long) {
        val meta = store.maintenance()
        val journal = journal(generation)
        val id = meta.value(journal) ?: return
        val row = store.recordings().find(id)
        val file = row?.let { File(it.path).toPath() }
        store.runInTransaction {
            if (meta.value(journal) != id) return@runInTransaction
            if (file == null || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) meta.remove(key(generation, id))
            else if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return@runInTransaction
            meta.remove(journal)
        }
    }

    fun isCleared(store: LocalStore, generation: Long, id: String): Boolean {
        if (store.maintenance().value(key(generation, id)) != CLEARED) return false
        // The marker precedes unlink. A crash before unlink must not conceal an existing WAV.
        val row = store.recordings().find(id) ?: return false
        return Files.notExists(File(row.path).toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("settings", 0)
    private fun generation(context: Context) = prefs(context).getLong("generation", 0)
    fun readDays(context: Context): Int {
        val prefs = prefs(context)
        return AudioRetentionPolicy.duration(prefs.getInt(DAYS, 0), prefs.getLong(GENERATION, -1), generation(context))
    }

    fun setDays(context: Context, days: Int, expectedGeneration: Long = generation(context)) {
        require(days in AudioRetentionPolicy.periods)
        OperationGate.shared {
            synchronized(this) {
                check(generation(context) == expectedGeneration && !MaintenanceLedger.pending(context))
                val edit = prefs(context).edit()
                if (days == 0) edit.remove(DAYS).remove(GENERATION)
                else edit.putInt(DAYS, days).putLong(GENERATION, expectedGeneration)
                if (!edit.commit()) {
                    // SharedPreferences can reflect a failed write in memory. Fail closed.
                    prefs(context).edit().remove(DAYS).remove(GENERATION).apply()
                    error("RETENTION_SETTING_NOT_SAVED")
                }
                schedule(context)
            }
        }
    }

    @Synchronized fun schedule(context: Context) {
        val app = context.applicationContext
        val manager = WorkManager.getInstance(app)
        val days = readDays(app)
        if (days == 0) {
            manager.cancelUniqueWork(WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<AudioRetentionWorker>(1, TimeUnit.DAYS)
            .setInputData(workDataOf(GENERATION to generation(app), DAYS to days)).build()
        manager.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    data class Estimate(val eligibleBytes: Long, val eligibleCount: Int, val protectedBytes: Long, val protectedCount: Int)

    private fun yieldIfNeeded() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (OperationGate.busy) throw MaintenanceBusy()
    }

    private fun rows(store: LocalStore): List<Recording> {
        val sql = "SELECT id,startedAt,endedAt,path,samples,endReason,logicalId FROM recordings ORDER BY endedAt,id"
        return store.openHelper.readableDatabase.query(sql).use { c ->
            buildList {
                while (c.moveToNext()) {
                    yieldIfNeeded()
                    add(Recording(c.getString(0), c.getLong(1), if (c.isNull(2)) null else c.getLong(2),
                        c.getString(3), c.getLong(4), c.getString(5), c.getString(6)))
                }
            }
        }
    }

    private class Scan(val app: Context, val store: LocalStore, val generation: Long) {
        val root = File(app.filesDir, "audio")
        private val pending = DirectSpeech.get(app).pendingTranscriptRecordings(includeStalled = true)
        private val ready = mutableMapOf<String, Boolean>()

        private fun complete(logical: String): Boolean {
            val rows = store.business().conversationSegmentsNow(logical)
            if (rows.isEmpty()) return false
            for (row in rows) {
                yieldIfNeeded()
                if (row.endedAt == null || row.id in pending ||
                    store.summaries().physicalSource(row.id, generation)?.tail != null) return false
                val imported = row.endReason == "IMPORTED_AUDIO"
                // The last spoken word does not identify the end of the audio. Without a
                // confirmed stream coverage receipt an earlier partial transcript cannot authorize deletion.
                if (!imported && store.maintenance().value(inputKey(generation, row.id)) != row.samples.toString()) return false
                if (imported && !ImportIdentity.ownsFingerprint(store, generation, logical)) return false
                if (!AudioRetentionPolicy.jobsSettled(store.speech().recordingJobs(row.id), generation, imported)) return false
            }
            return !ImportProcessingRepository.incomplete(store, logical, generation)
        }

        fun retentionStart(row: Recording): Long? {
            val logical = row.logicalId.ifBlank { row.id }
            val start = AudioRetentionPolicy.retentionStart(row, store.maintenance().value(SessionInfo.key(logical))) ?: return null
            if (!ready.getOrPut(logical) { complete(logical) }) return null
            if (!store.openHelper.readableDatabase.query(AudioRetentionPolicy.CHECK, arrayOf(row.id)).use {
                    it.moveToFirst() && it.getInt(0) == 1
                }) return null
            val original = AudioRetentionPolicy.original(root, row) ?: return null
            // A replacement or newly restored copy gets the full grace period, too.
            return original.lastModified().takeIf { it > 0 }?.let { maxOf(start, it) }
        }
    }

    fun inspect(context: Context, days: Int): Estimate = OperationGate.shared {
        require(days in AudioRetentionPolicy.periods)
        val app = context.applicationContext
        val store = LocalStore.get(app)
        val scan = Scan(app, store, generation(app))
        val now = System.currentTimeMillis()
        val counted = mutableSetOf<String>()
        var eligible = 0L
        var protected = 0L
        var matches = 0
        var skipped = 0
        for (row in rows(store)) {
            yieldIfNeeded()
            val file = File(row.path)
            if (!AudioInventory.inside(scan.root, file) || !file.isFile || !counted.add(file.canonicalPath)) continue
            val start = scan.retentionStart(row)
            if (start == null) {
                protected += file.length()
                skipped++
            } else if (AudioRetentionPolicy.expired(start, days, now)) {
                eligible += file.length()
                matches++
            }
        }
        Estimate(eligible, matches, protected, skipped)
    }

    private fun idle(app: Context) = !OperationGate.busy && !MaintenanceLedger.pending(app) &&
        CaptureStatus.owner.get() == null && CaptureStatus.state.value.mode == "OFF" && LocalPlayback.idleForRetention()

    internal fun run(app: Context, params: WorkerParameters, stopped: () -> Boolean): Boolean =
        runConfigured(app, params.inputData.getLong(GENERATION, -1), params.inputData.getInt(DAYS, 0), stopped)

    internal fun runConfigured(app: Context, expected: Long, days: Int, stopped: () -> Boolean): Boolean {
        fun current() = !stopped() && days > 0 && generation(app) == expected && readDays(app) == days
        if (!current()) return true
        if (!idle(app)) return false
        val store = LocalStore.get(app)
        val candidates = OperationGate.tryShared {
            if (!current()) return@tryShared emptyList()
            reconcile(store, expected)
            if (store.maintenance().value(journal(expected)) != null) throw MaintenanceBusy()
            rows(store)
        } ?: return false
        if (!current()) return true
        val scan = Scan(app, store, expected)
        var successful = true
        var removed = false
        try {
            for (candidate in candidates) {
                if (!current()) break
                val now = System.currentTimeMillis()
                if (!AudioRetentionPolicy.expired(candidate.endedAt ?: continue, days, now)) continue
                if (!idle(app)) return false
                val due = OperationGate.tryShared {
                    val start = scan.retentionStart(candidate)
                    start != null && AudioRetentionPolicy.expired(start, days, now)
                } ?: return false
                if (!due) continue
                val processed = OperationGate.tryExclusiveIdle {
                    if (!current() || !idle(app)) return@tryExclusiveIdle false
                    val file = File(candidate.path)
                    val receipt = key(expected, candidate.id)
                    // Commit the evidence first. A crash on either side of unlink leaves an
                    // unambiguous state: a still-present source or an intentionally missing one.
                    val mayRemove = store.runInTransaction(Callable {
                        if (store.recordings().find(candidate.id) != candidate) return@Callable false
                        val start = Scan(app, store, expected).retentionStart(candidate) ?: return@Callable false
                        if (!AudioRetentionPolicy.expired(start, days, System.currentTimeMillis()) || !current()) return@Callable false
                        check(store.maintenance().value(journal(expected)) == null)
                        store.maintenance().put(LocalMeta(journal(expected), candidate.id))
                        store.maintenance().put(LocalMeta(receipt, CLEARED))
                        true
                    })
                    if (!mayRemove) return@tryExclusiveIdle true
                    try {
                        val deleted = store.runInTransaction(Callable {
                            if (!current() || !idle(app) || store.recordings().find(candidate.id) != candidate) return@Callable false
                            val start = Scan(app, store, expected).retentionStart(candidate) ?: return@Callable false
                            if (!AudioRetentionPolicy.expired(start, days, System.currentTimeMillis())) return@Callable false
                            LocalPlayback.removeWhenIdle {
                                current() && !OperationGate.busy && CaptureStatus.owner.get() == null &&
                                    CaptureStatus.state.value.mode == "OFF" && Files.deleteIfExists(file.toPath())
                            }
                        })
                        if (deleted) removed = true
                        deleted && Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                    } finally {
                        reconcile(store, expected)
                    }
                } ?: return false
                if (!processed) successful = false
            }
        } finally {
            if (removed) DiagnosticsCoordinator.forget()
        }
        return successful
    }
}

class AudioRetentionWorker(context: Context, private val parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = try {
        if (AudioRetention.run(applicationContext, parameters) { isStopped }) Result.success() else Result.retry()
    } catch (_: Exception) {
        Result.retry()
    }
}
