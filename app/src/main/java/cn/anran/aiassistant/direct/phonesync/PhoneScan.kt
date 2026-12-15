package cn.anran.aiassistant.direct.phonesync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.capture.AudioImportWork
import cn.anran.aiassistant.direct.capture.SyncedImport
import cn.anran.aiassistant.direct.cloud.CloudJobs
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit

internal object PhoneScan {
    private const val PERIODIC = "phone-recordings-periodic"
    private const val IMMEDIATE = "phone-recordings-check"
    private const val TIMER = "phone-recordings-recheck"
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registration = Mutex()
    private val serial = Mutex()
    private var observer: ContentObserver? = null

    /** Application start, user settings changes, or a renewed read grant. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        background.launch {
            registration.withLock {
                runCatching {
                    val cfg = PhoneSync.config(app)
                    val work = WorkManager.getInstance(app)
                    observer?.let { runCatching { app.contentResolver.unregisterContentObserver(it) } }
                    observer = null
                    if (cfg.enabled && cfg.folders.isNotEmpty()) {
                        val request = PeriodicWorkRequestBuilder<PhoneScanWorker>(15, TimeUnit.MINUTES)
                            .setInitialDelay(15, TimeUnit.MINUTES).build()
                        work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
                        now(app)
                        watch(app, cfg)
                    } else {
                        for (name in listOf(PERIODIC, IMMEDIATE, TIMER)) work.cancelUniqueWork(name)
                    }
                    if (!OperationGate.busy) ScanLedger.transaction(app, cfg) { prune() }
                }
            }
        }
    }

    private fun watch(app: Context, cfg: SyncConfig) {
        val handler = Handler(Looper.getMainLooper())
        val action = Runnable { if (PhoneSync.config(app) == cfg) now(app) }
        val listener = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                handler.removeCallbacks(action)
                handler.postDelayed(action, 2_000L)
            }
        }
        observer = listener
        for (folder in cfg.folders) runCatching {
            val uri = Uri.parse(folder.uri)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            app.contentResolver.registerContentObserver(children, true, listener)
        }
    }

    fun now(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PhoneScanWorker>().build())
    }

    /** Replace only a sleeping timer, never the worker currently copying an approved recording. */
    private fun after(app: Context, next: Long) {
        val delay = (next - System.currentTimeMillis()).coerceAtLeast(2_000)
        WorkManager.getInstance(app).enqueueUniqueWork(TIMER, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<PhoneScanWake>().setInitialDelay(delay, TimeUnit.MILLISECONDS).build())
    }

    suspend fun status(context: Context): SyncStatus = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        ScanLedger.readStatus(app, PhoneSync.config(app))
    }

    suspend fun retry(context: Context, key: String, source: String? = null) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        serial.withLock {
            val cfg = PhoneSync.config(app)
            ScanLedger.transaction(app, cfg) { retry(key, source, System.currentTimeMillis()) }
            now(app)
        }
    }

    private fun engine(app: Context, cfg: SyncConfig) = ScanEngine(cfg, System::currentTimeMillis,
        { folder, file, duration, source -> PhoneSync.classify(app, cfg, folder, file.name, duration, source) },
        { hash -> AudioImportWork.syncedDuplicate(app, cfg.generation, hash) },
        cfg.sheets && PhoneSync.sheetsEnabled(app))

    /** Calendar ranges use an exclusive upper boundary; the importer takes inclusive milliseconds. */
    suspend fun preview(context: Context, fromMs: Long, untilMs: Long): SyncPreview = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cfg = PhoneSync.config(app)
        check(cfg.enabled && cfg.folders.isNotEmpty())
        engine(app, cfg).preview(fromMs, untilMs, cfg.folders.map { it to TreeDocuments(app, it) },
            snapshot = { folder -> ScanLedger.transaction(app, cfg) { rows(folder.id) } },
            active = { folder -> PhoneSync.active(app, cfg, folder) })
    }

    suspend fun confirm(context: Context, preview: SyncPreview, allowSheets: Boolean) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        serial.withLock {
            val cfg = PhoneSync.config(app)
            check(cfg.folders.all { PhoneSync.active(app, cfg, it) })
            val confirmation = engine(app, cfg)
            ScanLedger.transaction(app, cfg) {
                val approved = confirmation.confirmed(preview, allowSheets) { current(it.file) }
                approved.forEach { save(it) }
            }
            now(app)
        }
    }

    private fun reason(failure: Exception) = when (failure) {
        is SecurityException -> "目录授权已失效，请重新选择目录"
        is FileNotFoundException -> "目录不存在或已移动，请重新选择"
        is ScanUnavailable -> failure.reason
        else -> "暂时无法读取目录或保存进度，稍后重试"
    }

    private suspend fun submit(
        app: Context, cfg: SyncConfig, docs: TreeDocuments, approved: ApprovedFile, foreground: suspend () -> Unit,
    ): cn.anran.aiassistant.direct.capture.SyncedResult {
        val (row, file, track, decision, stamp) = approved
        foreground()
        val job = currentCoroutineContext()
        job.ensureActive()
        ScanLedger.transaction(app, cfg) { save(row) }
        val input = SyncedImport(docs.uri(file), file.name, stamp, file.key, file.size, file.modified,
            track.durationMs, decision.minimumMs, decision.people, if (decision.source == "PHONE") "CALL" else "AUTO",
            row.expectedHash, row.fromMs, row.untilMs, row.allowEstimate)
        return AudioImportWork.synchronize(app, input) {
            // The importer additionally checks the actual grant, cloud authorization and stamp.
            job.isActive && !OperationGate.busy && cfg == PhoneSync.config(app) &&
                ScanLedger(LocalStore.get(app).maintenance(), cfg).current(file) == row
        }
    }

    suspend fun scan(app: Context, foreground: suspend () -> Unit) = serial.withLock {
        OperationGate.assertAvailable()
        val cfg = PhoneSync.config(app)
        if (!cfg.enabled || cfg.folders.isEmpty()) return@withLock
        CloudJobs.schedule(app)
        val engine = engine(app, cfg)
        val started = SystemClock.elapsedRealtime()
        var next = Long.MAX_VALUE
        var remaining = 16
        ScanLedger.transaction(app, cfg) { prune() }
        for (folder in cfg.folders) {
            currentCoroutineContext().ensureActive()
            if (PhoneSync.config(app) != cfg) break
            try {
                if (!PhoneSync.granted(app, folder)) throw SecurityException()
                val docs = TreeDocuments(app, folder)
                val files = docs.list()
                currentCoroutineContext().ensureActive()
                if (!PhoneSync.active(app, cfg, folder)) throw SecurityException()
                AudioImportWork.reconcile(app,cfg.generation,folder.id,files.mapTo(hashSetOf()){it.key})
                val pending = ScanLedger.transaction(app, cfg) {
                    observe(folder, files, System.currentTimeMillis(), engine.sheetsEnabled)
                }
                for ((row, file) in pending.sortedWith(compareBy({ it.first.phase == ScanPhase.AUTH }, { it.first.observedAt }))) {
                    currentCoroutineContext().ensureActive()
                    val now = System.currentTimeMillis()
                    if (row.nextCheck > now) {
                        next = minOf(next, row.nextCheck)
                        continue
                    }
                    if (row.phase == ScanPhase.AUTH && !PhoneSync.cloud(app)) continue
                    if (remaining <= 0 || SystemClock.elapsedRealtime() - started > 240_000) {
                        next = minOf(next, now + 3_000)
                        break
                    }
                    if (!PhoneSync.active(app, cfg, folder)) throw SecurityException()
                    remaining--
                    val result = engine.process(folder, docs, row, file, { PhoneSync.ready(app, cfg, folder) }) {
                        submit(app, cfg, docs, it, foreground)
                    }
                    currentCoroutineContext().ensureActive()
                    if (row != result) ScanLedger.transaction(app, cfg) { save(result) }
                    if (result.phase == ScanPhase.WAIT) next = minOf(next, result.nextCheck)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (busy: MaintenanceBusy) { throw busy }
            catch (failure: Exception) {
                if (PhoneSync.config(app) != cfg) break
                ScanLedger.transaction(app, cfg) { error(folder.id, reason(failure)) }
            }
        }
        val current = PhoneSync.config(app)
        if (current.enabled && current.folders.isNotEmpty()) {
            if (current != cfg) after(app, System.currentTimeMillis() + 3_000)
            else if (next != Long.MAX_VALUE) after(app, next)
        }
    }
}

class PhoneScanWake(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (PhoneSync.config(applicationContext).enabled) PhoneScan.now(applicationContext)
        return Result.success()
    }
}

class PhoneScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        var notified = false
        try {
            PhoneScan.scan(app) {
                if (!notified) {
                    setForeground(notification(app))
                    notified = true
                }
            }
            Result.success()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { if (runAttemptCount < 3) Result.retry() else Result.success() }
    }

    private fun notification(app: Context): ForegroundInfo {
        val channel = "audio-import"
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "导入音频", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_tingjian_notification).setContentTitle("正在同步录音")
            .setContentText("可在通话录音中查看同步记录").setOnlyAlertOnce(true).setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setProgress(100, 0, true).build()
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(0x42000001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(0x42000001, notification)
    }
}
