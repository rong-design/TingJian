package cn.anran.aiassistant.direct.summary

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import androidx.work.*
import cn.anran.aiassistant.direct.cloud.BriefText
import cn.anran.aiassistant.direct.cloud.ArkTextDispatch
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.ConversationActivity
import cn.anran.aiassistant.direct.cloud.TextRequests
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.concurrent.TimeUnit

/** One independent, version-bound title attempt. No minutes job is needed. */
class TopicWorker(app: Context, params: WorkerParameters) : Worker(app, params) {
    override fun doWork(): Result {
        val logical = inputData.getString("logical") ?: return Result.failure()
        val generation = inputData.getLong("generation", -1L)
        val token = inputData.getString("seal")
        if (MaintenanceLedger.pending(applicationContext)) return Result.retry()
        val result = generate(applicationContext, logical, generation, manual = false, token = token) { isStopped }
        if (isStopped || retry(result, runAttemptCount, token != null)) return Result.retry()
        if (token != null) try {
            OperationGate.shared {
                val db = LocalStore.get(applicationContext)
                db.runInTransaction { TopicJournal(db.maintenance(), generation).complete(logical, token) }
            }
        } catch (_: MaintenanceBusy) {
            return Result.retry()
        } catch (_: SQLiteException) {
            return Result.retry()
        }
        return Result.success()
    }

    internal enum class TitleStatus(val notice: String) {
        MERGING("等待对话结束"), BUSY("请在录音结束后生成标题"), COMPLETE("已生成标题"), WAITING("转写完成后可生成标题"), EXISTS("已有标题，已保留"),
        NO_TEXT("暂时没有可用于生成标题的原话"), DISABLED("请先开启云端分析"),
        STALE("会话已变化，未覆盖现有标题"), FAILED("标题未生成，可稍后再试"),
    }

    companion object {
        // WorkManager counts merge/recording deferrals too. They must not exhaust the wait for
        // a confirmed live transcript. A permanently incomplete import keeps its bounded wait.
        internal fun retry(status: TitleStatus, attempts: Int, liveSeal: Boolean) = when (status) {
            TitleStatus.BUSY, TitleStatus.MERGING -> true
            TitleStatus.WAITING -> liveSeal || attempts < 6
            else -> false
        }

        internal fun sample(sources: List<SummarySource>): String {
            if (sources.isEmpty()) return ""
            val stepCount = minOf(sources.size, 48)
            return (0 until stepCount).joinToString("\n") { i ->
                val idx = (i.toLong() * (sources.size - 1) / maxOf(1, stepCount - 1)).toInt()
                sources[idx].text.trim().take(220)
            }.trim()
        }

        internal fun merging(reason: String?, endedAt: Long?, now: Long) =
            reason == "AUTO_SILENCE" && endedAt != null && now - endedAt in 0L..180_000L

        internal fun holdTitle(reason: String?, endedAt: Long?, now: Long, captureUnsettled: Boolean) =
            merging(reason, endedAt, now) ||
                (captureUnsettled && reason != "USER_ENDED" && reason != "MONITOR_STOPPED")

        private fun capturing() = ConversationActivity.blocksNewSummary(CaptureStatus.state.value)

        internal fun shouldAttempt(manual: Boolean, prior: String?, hash: String): Boolean =
            manual || (prior != "1" && prior?.substringAfter(':') != hash)

        internal fun generate(app: Context, logical: String, generation: Long, manual: Boolean, token: String? = null,
                              stopped: () -> Boolean = { false }): TitleStatus = try {
            if (capturing()) TitleStatus.BUSY else TextRequests.serial {
                OperationGate.shared {
                    val db = LocalStore.get(app)
                    val key = "topic-attempt:$logical"
                    val meta = db.maintenance()
                    val journal = TopicJournal(meta, generation)
                    val permit = ArkTextDispatch.summary.permit() ?: return@shared TitleStatus.DISABLED
                    fun phoneBlock() = if(manual) null else cn.anran.aiassistant.direct.phonesync.PhoneSync.blocked(app,db,logical)
                    if(phoneBlock()=="PHONE_WIFI")return@shared TitleStatus.BUSY
                    fun allowed() = !stopped() && phoneBlock()==null && ArkTextDispatch.summary.allows(permit) && PostMeetingSettings.authorized(app, generation) &&
                        (manual || (journal.permits(logical, token) {
                            db.business().conversationSegmentsNow(logical).map { it.endReason }
                        } &&
                            PostMeetingSettings.auto(app, PostMeetingSettings.TITLE) &&
                            PostMeetingSettings.isNew(app, logical, generation)))
                    fun vacant() = db.business().displayTitleNow(logical).isBlank()
                    fun mergePending(): Boolean {
                        if (manual) return false
                        val last = db.business().conversationSegmentsNow(logical).lastOrNull()
                        return holdTitle(last?.endReason, last?.endedAt, System.currentTimeMillis(),
                            CaptureStatus.inboxUnsettled(logical, generation, SystemClock.elapsedRealtime()))
                    }
                    if (capturing()) return@shared TitleStatus.BUSY
                    // Exclude names and metadata from the prompt. Hash all source revisions, even those not sampled.
                    fun catalog() = db.runInTransaction<SummaryCatalog> {
                        SummaryCatalogReader.read(logical, includeCloudFinals = true) { sql, args ->
                            db.openHelper.readableDatabase.query(sql, args)
                        }
                    }
                    if (!allowed()) return@shared TitleStatus.DISABLED
                    if (!vacant()) return@shared TitleStatus.EXISTS
                    if (mergePending()) return@shared TitleStatus.MERGING
                    fun waiting() = SummarySourceGate.waiting(app, db, logical, generation)
                    if (waiting()) return@shared TitleStatus.WAITING
                    val original = catalog()
                    val text = sample(original.sources)
                    if (text.isBlank()) return@shared TitleStatus.NO_TEXT
                    val hash = original.hash
                    if (!shouldAttempt(manual, meta.value(key), hash)) return@shared TitleStatus.FAILED
                    fun valid() = allowed() && vacant() && !mergePending() && !waiting() && catalog().hash == hash
                    val receipt = "SENT:$hash"
                    val title = try {
                        BriefText.request(app, generation, BriefText.Kind.TOPIC, text) {
                            if (capturing() || !valid() || !shouldAttempt(manual, meta.value(key), hash)) false
                            else { meta.put(LocalMeta(key, receipt)); true }
                        }.let(HistoryTitlePolicy::topic)
                    } catch (_: MaintenanceBusy) { return@shared TitleStatus.BUSY }
                    catch (_: SQLiteException) { return@shared TitleStatus.BUSY }
                    catch (_: Exception) { null }
                    // A last-moment deferral before dispatch did not spend a request.
                    if (title == null && meta.value(key) != receipt && allowed()) {
                        if (capturing() || OperationGate.busy) return@shared TitleStatus.BUSY
                        if (mergePending()) return@shared TitleStatus.MERGING
                        if (waiting()) return@shared TitleStatus.WAITING
                        if (catalog().hash != hash) return@shared if (manual) TitleStatus.STALE else TitleStatus.BUSY
                    }
                    db.runInTransaction<TitleStatus> {
                        if (meta.value(key) != receipt || !allowed()) return@runInTransaction TitleStatus.FAILED
                        val status = when {
                            title == null -> TitleStatus.FAILED
                            !valid() -> TitleStatus.STALE
                            else -> {
                                meta.put(LocalMeta("auto-topic:$logical", title))
                                TitleStatus.COMPLETE
                            }
                        }
                        meta.put(LocalMeta(key, status.name + ":" + hash))
                        status
                    }.also { outcome ->
                        if (outcome == TitleStatus.COMPLETE) runCatching {
                            cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(app, logical, generation)
                        }
                    }
                }
            }
        } catch (_: MaintenanceBusy) { TitleStatus.BUSY }
        catch (_: SQLiteException) { TitleStatus.BUSY }
        catch (_: Exception) { TitleStatus.FAILED }

        internal fun saveSeal(app: Context, db: LocalStore, logical: String, recording: String, generation: Long) {
            check(db.inTransaction())
            TopicJournal(db.maintenance(), generation).seal(logical, recording,
                PostMeetingSettings.authorized(app, generation) && PostMeetingSettings.auto(app, PostMeetingSettings.TITLE) &&
                    PostMeetingSettings.isNew(app, logical, generation))
        }

        internal fun resumePending(app: Context, generation: Long) {
            if (!PostMeetingSettings.authorized(app, generation) ||
                !PostMeetingSettings.auto(app, PostMeetingSettings.TITLE)) return
            val journal = TopicJournal(LocalStore.get(app).maintenance(), generation)
            var after = ""
            while (true) {
                val page = journal.page(after)
                if (page.isEmpty()) break
                for (logical in page) journal.pending(logical)?.let { enqueue(app, logical, generation, it) }
                after = page.last()
            }
        }

        internal fun schedule(app: Context, logical: String, generation: Long, fromCapture: Boolean) {
            runCatching { cn.anran.aiassistant.direct.project.ProjectMatchWorker.schedule(app,logical,generation) }
            if (!PostMeetingSettings.authorized(app, generation) ||
                !PostMeetingSettings.auto(app, PostMeetingSettings.TITLE)) return
            val token = TopicJournal(LocalStore.get(app).maintenance(), generation).pending(logical)
            if (fromCapture && token == null) return
            enqueue(app, logical, generation, token)
        }

        private fun enqueue(app: Context, logical: String, generation: Long, token: String?) {
            val work = OneTimeWorkRequestBuilder<TopicWorker>()
                .setInputData(workDataOf("logical" to logical, "generation" to generation, "seal" to token))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(12, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 20, TimeUnit.SECONDS).build()
            // A resumed or merged segment gets its own wakeup even as the previous worker exits.
            val name = "direct-topic:$generation:$logical" + (token?.let { ":$it" } ?: "")
            WorkManager.getInstance(app).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work)
        }
    }
}
