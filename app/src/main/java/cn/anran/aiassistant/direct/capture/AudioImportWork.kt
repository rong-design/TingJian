package cn.anran.aiassistant.direct.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteException
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.*
import cn.anran.aiassistant.direct.MainActivity
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal data class ImportLive(val stage: String, val percent: Int?, val cancellable: Boolean = true) {
    val text get() = stage + (percent?.let { " $it%" } ?: "")
}

internal object AudioImportWork {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registration = Any()
    private val reception = Mutex()
    private val conversion = Mutex()
    private val syncing = Mutex()
    private val running = ConcurrentHashMap<String, Job>()
    private val updates = MutableStateFlow<Map<String, ImportLive>>(emptyMap())
    val live = updates.asStateFlow()

    fun syncedDuplicate(context: Context, generation: Long, hash: String): Boolean =
        ImportIdentity.duplicate(context, generation, hash)

    /** Runs in the scanner's Worker so it can await the real commit and recheck its own discovery row.
     * Only the scanner may resume a synced receipt. Manual imports keep their immediate grant handling. */
    suspend fun synchronize(context: Context, input: SyncedImport, valid: () -> Boolean): SyncedResult =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val generation = input.stamp.generation
            syncing.withLock {
                try {
                    check(valid()) { "IMPORT_SCOPE_CHANGED" }
                    val previous = AudioImportBatch.pending(app, generation, input.key)
                    val batch = if (previous == null) {
                        input.freeze(app).also {
                            it.files.single().sync!!.verifyAccess(app, valid)
                            synchronized(registration) { it.save(app) }
                        }
                    } else {
                        val old = previous.files.single()
                        val rule = requireNotNull(old.sync)
                        if (rule.stamp != input.stamp || old.uri != input.uri || rule.expectedHash != input.expectedHash ||
                            rule.size != input.size || rule.modified != input.modified || rule.minimumMs != input.minimumMs ||
                            rule.allowEstimate != input.allowEstimate || rule.fromMs < input.fromMs || rule.untilMs > input.untilMs) {
                            retire(app, previous, old)
                            return@withLock SyncedResult("REVIEW", notice = "同步范围已变更，请核对后重试")
                        }
                        previous
                    }
                    run(app, batch, valid)
                    val id = batch.files.single().id
                    val row = batch.reload(app, id) ?: return@withLock SyncedResult("CANCELLED", notice = "记录已移除")
                    SyncedResult.result(row)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    SyncedResult.failure(failure)
                }
            }
        }

    /** Called only with the complete provider listing, before processing renamed or replaced files. */
    suspend fun reconcile(app: Context, generation: Long, folder: String, keys: Set<String>) =
        withContext(Dispatchers.IO) {
            syncing.withLock {
                for (batch in AudioImportBatch.list(app, generation)) {
                    currentCoroutineContext().ensureActive()
                    val file = batch.files.singleOrNull() ?: continue
                    val rule = file.sync ?: continue
                    if (!file.status.pending || rule.stamp.generation != generation ||
                        rule.stamp.folder != folder || rule.key in keys) continue
                    if (AudioImportBatch.pending(app, generation, rule.key)?.id != batch.id) continue
                    retire(app, batch, file)
                }
            }
        }

    private fun retire(app: Context, batch: AudioImportBatch, file: PendingImportFile) {
        if (file.sync == null || !file.status.pending || running.containsKey(file.id)) return
        val uncommitted = OperationGate.shared {
            if (batch.reload(app, file.id) != file) return@shared false
            val db = cn.anran.aiassistant.direct.data.LocalStore.get(app).openHelper.readableDatabase
            val ids = if (file.status != ImportStatus.SAVING) listOf(file.id) else
                AudioImportCommit.unpack(org.json.JSONObject(requireNotNull(file.plan)),
                    java.io.File(app.filesDir, "audio"), file.id).map { it.row.id }
            ids.none { id ->
                db.query("SELECT 1 FROM recordings WHERE id=? OR logicalId=? UNION ALL " +
                    "SELECT 1 FROM cloud_jobs WHERE recordingId=? LIMIT 1", arrayOf(id, file.id, id))
                    .use { it.moveToFirst() }
            }
        }
        if (!uncommitted) return
        if (file.status == ImportStatus.SAVING) AudioImportRepository.retract(app, batch, file)
        if (batch.change(app, file, file.end(ImportStatus.FAILED, "同步范围已变更").copy(outcome = "REVIEW")))
            AudioImportRepository.discard(app, file.id)
    }

    fun submit(app: Context, batch: AudioImportBatch) {
        batch.requireCurrent(app)
        val frozen = batch.copy(files = batch.files.map { file ->
            file.copy(strategy = cn.anran.aiassistant.direct.cloud.VocabularyDispatch.freezeImport(
                app, file.id, batch.generation, file.strategy))
        })
        register(app, frozen)
    }

    private fun register(app: Context, batch: AudioImportBatch) {
        synchronized(registration) { batch.save(app) }
        // ACTION_SEND grants can disappear with the source task. Start receiving now,
        // without waiting for a Worker or holding up the confirmation UI.
        scope.launch { runCatching { receive(app, batch) } }
        schedule(app, batch)
    }

    private fun schedule(app: Context, batch: AudioImportBatch) {
        val work = OneTimeWorkRequestBuilder<AudioImportWorker>()
            .setInputData(workDataOf("batch" to batch.id, "generation" to batch.generation)).build()
        WorkManager.getInstance(app).enqueueUniqueWork("audio-import-" + batch.id, ExistingWorkPolicy.KEEP, work)
    }

    fun resumeAsync(context: Context) {
        val app = context.applicationContext
        scope.launch {
            runCatching { resume(app, app.getSharedPreferences("settings", 0).getLong("generation", 0)) }
        }
    }

    fun resume(app: Context, generation: Long) {
        val batches = synchronized(registration) {
            OperationGate.shared {
                check(app.getSharedPreferences("settings", 0).getLong("generation", 0) == generation) { "IMPORT_GENERATION_CHANGED" }
                val all = AudioImportBatch.list(app, generation, prune = true)
                AudioImportRepository.prune(app, all.flatMap { it.files }.filter { it.status.pending }.map { it.id }.toSet())
                all
            }
        }
        for (batch in batches.asReversed()) {
            val file = batch.files.singleOrNull()
            val rule = file?.sync
            if (rule == null) {
                if (batch.files.any { it.status.pending }) schedule(app, batch)
            } else if (System.currentTimeMillis() - batch.created > 24L * 3600 * 1000 ||
                !cn.anran.aiassistant.direct.phonesync.PhoneSync.valid(app, rule.stamp)) {
                scope.launch { syncing.withLock { runCatching { retire(app, batch, file) } } }
            }
        }
    }

    fun diagnostics(app: Context, generation: Long): String {
        val files = AudioImportBatch.list(app, generation).flatMap { it.files }
        val status = files.groupingBy { it.status }.eachCount()
        val active = files.mapNotNull { live.value[it.id] }
        return "audio_import " + ImportStatus.entries.joinToString(" ") { it.name + "=" + (status[it] ?: 0) } +
            " active=" + active.joinToString(",") { it.text }
    }

    fun cancel(app: Context, batchId: String, generation: Long, fileId: String): Boolean {
        val batch = AudioImportBatch.load(app, batchId) ?: return false
        if (batch.generation != generation || batch.files.none { it.id == fileId }) return false
        // A read may have become READY just before the cancel. A SAVING row owns its result.
        repeat(2) {
            val file = batch.reload(app, fileId) ?: return false
            if (!file.status.cancellable) return false
            if (batch.change(app, file, file.end(ImportStatus.CANCELLED))) {
                running[fileId]?.cancel(CancellationException("IMPORT_CANCELLED"))
                if (!running.containsKey(fileId)) AudioImportRepository.discard(app, fileId)
                return true
            }
        }
        return false
    }

    fun cancelAsync(app: Context, batchId: String, generation: Long, fileId: String, done: () -> Unit) {
        scope.launch {
            try { runCatching { cancel(app, batchId, generation, fileId) } }
            finally { done() }
        }
    }

    private suspend fun receive(app: Context, batch: AudioImportBatch, valid: () -> Boolean = { false }) = reception.withLock {
        for (entry in batch.files) {
            currentCoroutineContext().ensureActive()
            val file = batch.reload(app, entry.id) ?: continue
            if (file.status == ImportStatus.QUEUED) process(app, batch, file, valid, false)
        }
    }

    suspend fun run(app: Context, batch: AudioImportBatch, valid: () -> Boolean = { false }) {
        receive(app, batch, valid)
        conversion.withLock {
            for (entry in batch.files) {
                currentCoroutineContext().ensureActive()
                val file = batch.reload(app, entry.id) ?: continue
                if (file.status == ImportStatus.READY || file.status == ImportStatus.SAVING)
                    process(app, batch, file, valid, entry.status != ImportStatus.QUEUED)
            }
        }
    }

    private suspend fun process(app: Context, batch: AudioImportBatch, file: PendingImportFile,
                                valid: () -> Boolean, resumed: Boolean) = supervisorScope {
        val id = file.id
        val reading = file.status == ImportStatus.QUEUED
        val lastActivity = AtomicLong(SystemClock.elapsedRealtime())
        val unit = async(start = CoroutineStart.LAZY) {
            if (batch.reload(app, id) != file) return@async
            var lastReport = -1L
            fun report(stage: String, fraction: Double?, cancellable: Boolean = true) {
                val now = SystemClock.elapsedRealtime()
                lastActivity.set(now)
                if (lastReport >= 0 && now - lastReport < 750 && cancellable) return
                lastReport = now
                val value = ImportLive(stage, fraction?.let { (it * 100).toInt().coerceIn(0, 99) }, cancellable)
                updates.update { it + (id to value) }
            }
            if (reading) {
                report("接收中", null)
                AudioImportRepository.receive(app, batch, file, valid) { bytes, expected ->
                    report("接收中", expected.takeIf { it > 0 }?.let { bytes.toDouble() / it })
                }
            } else {
                if (file.status == ImportStatus.SAVING) report("保存中", null, false) else report("转换中", null)
                AudioImportRepository.convert(app, batch, file, valid, resumed) { samples, duration ->
                    if (samples < 0) report("保存中", null, false)
                    else report("转换中", duration?.let { samples.toDouble() * 1_000_000 / WaveHeader.RATE / it })
                }
            }
        }
        check(running.putIfAbsent(id, unit) == null)
        // A provider ignoring a blocked read must not prevent cancellation or strand the entire batch.
        val timeout = if (reading) launch {
            while (isActive) {
                delay(5000)
                if (SystemClock.elapsedRealtime() - lastActivity.get() > 60_000) {
                    unit.cancel(CancellationException("IMPORT_PROVIDER_BUSY"))
                    break
                }
            }
        } else null
        try {
            unit.await()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is MaintenanceBusy || error is SQLiteException || error.message == "IMPORT_GENERATION_CHANGED") {
                throw error
            }
            val current = batch.reload(app, id)
            if (current != null && current.status.pending) {
                if (current.status == ImportStatus.SAVING && current.sync != null)
                    AudioImportRepository.retract(app, batch, current)
                val result = if (error is ExistingImport && current.status.cancellable) {
                    val notice = if (error.logical == null) "曾删除或取消，需手动导入" else "已导入，无需重复转写"
                    current.end(ImportStatus.DUPLICATE, notice).copy(duplicateOf = error.logical,
                        outcome = current.sync?.let { "DUPLICATE" })
                } else current.end(ImportStatus.FAILED, importFailureNotice(error))
                    .copy(outcome = current.sync?.let { SyncedResult.failure(error).status })
                batch.change(app, current, result)
            }
        } finally {
            timeout?.cancel()
            running.remove(id, unit)
            updates.update { it - id }
            runCatching {
                if (batch.reload(app, id)?.status?.pending != true) AudioImportRepository.discard(app, id)
            }
        }
    }
}

class AudioImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        val batchId = inputData.getString("batch") ?: return@withContext Result.failure()
        val generation = inputData.getLong("generation", -1)
        try {
            if (app.getSharedPreferences("settings", 0).getLong("generation", 0) != generation)
                return@withContext Result.success()
            val batch = AudioImportBatch.load(app, batchId) ?: return@withContext Result.success()
            if (batch.generation != generation || batch.files.none { it.status.pending }) return@withContext Result.success()
            setForeground(notification(batch, null))
            val notifier = launch {
                AudioImportWork.live.map { map ->
                    batch.files.firstNotNullOfOrNull { file -> map[file.id]?.let { file.id to it } }
                }.distinctUntilChanged().collect { active -> setForeground(notification(batch, active)) }
            }
            try {
                AudioImportWork.run(app, batch)
            } finally { notifier.cancelAndJoin() }
            Result.success()
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) {
            if (failure.message == "IMPORT_GENERATION_CHANGED") Result.success() else Result.retry()
        }
    }

    private fun notification(batch: AudioImportBatch, active: Pair<String, ImportLive>?): ForegroundInfo {
        val app = applicationContext
        val channel = "audio-import"
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "导入音频", NotificationManager.IMPORTANCE_LOW))
        val number = batch.files.indexOfFirst { it.id == active?.first } + 1
        val value = active?.second
        val open = PendingIntent.getActivity(app, 0,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(app, channel).setSmallIcon(R.drawable.ic_tingjian_notification)
            .setContentTitle(if (number == 0) "准备导入音频" else "导入音频  $number / " + batch.files.size)
            .setContentText(value?.text ?: "可在历史中查看进度").setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open)
            .setProgress(100, value?.percent ?: 0, value?.percent == null).setOngoing(true)
        if (active != null && active.second.cancellable) {
            val intent = Intent(app, AudioImportCancelReceiver::class.java).setAction(active.first)
                .putExtra("batch", batch.id).putExtra("generation", batch.generation)
            val cancel = PendingIntent.getBroadcast(app, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, "取消此文件", cancel)
        }
        val notificationId = 0x41000000 or (batch.id.hashCode() and 0x00ffffff)
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(notificationId, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notificationId, builder.build())
    }
}

class AudioImportCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val batch = intent.getStringExtra("batch") ?: return
        val file = intent.action ?: return
        val generation = intent.getLongExtra("generation", -1L)
        val pending = goAsync()
        AudioImportWork.cancelAsync(context.applicationContext, batch, generation, file) { pending.finish() }
    }
}

internal fun importFailureNotice(failure: Exception): String = when (failure.message) {
    "IMPORT_FILTERED" -> "实际录音时长未达到同步条件"
    "IMPORT_CHANGED" -> "文件仍在变化，请稍后重试"
    "IMPORT_SCOPE_CHANGED" -> "同步设置或授权已变更，请重新检查"
    "IMPORT_TIME_RANGE" -> "录音时间无法确认或不在本次同步范围内"
    "IMPORT_REVIEW" -> "可能已导入，请先核对历史记录"
    "IMPORT_SAVING" -> "相同内容正在保存，请稍后再试"
    "IMPORT_CANCELLED" -> "已取消"
    "LOW_STORAGE" -> "本机空间不足，请释放空间后重新导入"
    "IMPORT_SOURCE_TOO_LARGE" -> "单个源文件最大支持 1 GiB"
    "SEGMENT_LIMIT" -> "此文件超过取样时长限制"
    "IMPORT_AUDIO_TRACK" -> "文件中没有可导入的音轨"
    "IMPORT_SOURCE_TYPE" -> "此文件不是支持的音频或 MP4"
    "IMPORT_PROVIDER_BUSY" -> "文件应用暂未响应，请稍后重新导入"
    "IMPORT_ALREADY_ACCEPTED" -> "这批文件已提交，请到历史查看"
    "IMPORT_DELETED" -> "该文件的历史记录已删除"
    "IMPORT_RECEIPT_CHANGED" -> "文件与导入回执不一致，请核对原文件"
    "IMPORT_AUDIO_DECODER" -> "设备无法解码文件中的音轨"
    "IMPORT_SOURCE_UNAVAILABLE", "IMPORT_SOURCE_INCOMPLETE" -> "原文件已失效或接收不完整，请重新选择"
    "IMPORT_AUDIO_TIMELINE", "IMPORT_TIMELINE_GAP_LIMIT" -> "音轨时间异常，无法可靠定位原音"
    "IMPORT_GENERATION_CHANGED", "MAINTENANCE_BUSY" -> "数据空间正在变更，音频未导入"
    else -> if (failure is SecurityException) "无法读取共享音频，请重新分享或从历史导入"
        else "无法导入此音频，请核对文件是否完整以及设备能否读取其格式"
}

