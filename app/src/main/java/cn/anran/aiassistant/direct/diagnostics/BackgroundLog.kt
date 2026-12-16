package cn.anran.aiassistant.direct.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import cn.anran.aiassistant.direct.publication.InboxContent
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** WorkManager data, names and raw tags may contain private identifiers. Only expose known worker kinds. */
internal class BackgroundLog private constructor(private val items:List<WorkInfo>?) {
    private val byTask=items.orEmpty().flatMap { info ->
        info.tags.filter{it.startsWith("sheet-trace:")}.map { it to info }
    }.groupBy({it.first},{it.second})
    private val linked=mutableMapOf<java.util.UUID,String>()

    fun link(revision:String,logical:String,ref:String):JSONArray {
        val matches=byTask[tag(revision,logical)].orEmpty()
        matches.forEach{linked[it.id]=ref}
        return JSONArray(matches.map(::safe))
    }

    private fun safe(item:WorkInfo):JSONObject {
        val name=item.tags.asSequence().map{it.substringAfterLast('.')}.firstOrNull{it in workers}?:"OTHER"
        val value=JSONObject().put("type",name).put("state",item.state.name)
            .put("attempts",item.runAttemptCount).put("stop_reason",item.stopReason)
            .put("network",item.constraints.requiredNetworkType.name)
        if(item.state==WorkInfo.State.ENQUEUED && item.nextScheduleTimeMillis in 1 until Long.MAX_VALUE)
            value.put("earliest_at",item.nextScheduleTimeMillis)
        linked[item.id]?.let{value.put("conversation_ref",it)}
        return value
    }

    fun write(app:Context,emit:(String,JSONObject)->Unit):JSONObject {
        items.orEmpty().forEach{emit("worker",safe(it))}
        val since=app.getSharedPreferences("settings",0).getLong("diagnostic_since",0)
        val exits=if(Build.VERSION.SDK_INT>=30)runCatching{
            app.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(null,0,0)?.filter{it.timestamp>=since}
        }.getOrNull() else emptyList()
        if(Build.VERSION.SDK_INT>=30)exits.orEmpty().forEach{
            emit("process_exit",JSONObject().put("at",it.timestamp).put("reason",it.reason)
                .put("status",it.status).put("importance",it.importance))
        }
        return JSONObject().put("worker_scope","INSTALLATION_RETAINED_GENERATION_UNKNOWN_UNLESS_LINKED")
            .put("exit_scope",if(since>0)"SINCE_CLEAR_OR_RESTORE" else "INSTALLATION_RETAINED")
            .put("workers",items?.size ?: JSONObject.NULL).put("work_unavailable",items==null)
            .put("exit_history_supported",Build.VERSION.SDK_INT>=30).put("exits",exits?.size ?: JSONObject.NULL)
            .put("unavailable",items==null || exits==null)
    }

    companion object {
        private val workers=setOf(
            "VoiceJobWorker","VoiceWakeWorker","CloudFileWakeWorker","CloudJobWorker","AudioImportWorker",
            "TopicWorker","LogicalSummaryAutoWorker","LogicalSummaryWorker","LogicalSummaryWakeWorker",
            "SheetsLibraryScanWorker","SheetsLibraryWorker","SheetsTimerWorker","SheetsScanWorker","SheetsUploadWorker",
            "ProjectMatchWorker","TaskCalendarWorker","BirthdayNotificationWorker","BirthdayCalendarWorker",
            "PhoneScanWorker","AudioRetentionWorker","CleanupWorker","CleanupWakeWorker","AnonymousGroupWorker",
            "SpeakerOverlapWorker","ShortVoiceReviewWorker","ShortAnonymousWorker","StreamNameReviewWorker",
            "WholeConversationSpeakerWorker"
        )
        fun tag(revision:String,logical:String)="sheet-trace:"+InboxContent.hash("$revision:$logical")
        fun collect(app:Context,logical:String?=null)=BackgroundLog(runCatching {
            val manager=WorkManager.getInstance(app)
            if(logical!=null){
                val revision=cn.anran.aiassistant.direct.sheets.SheetsAccess(app).libraryGrant()?.optString("revision")
                    ?:return@runCatching emptyList<WorkInfo>()
                return@runCatching manager.getWorkInfosByTag(tag(revision,logical)).get(8,TimeUnit.SECONDS)
            }
            val query=WorkQuery.Builder.fromStates(WorkInfo.State.values().toList()).build()
            manager.getWorkInfos(query).get(8,TimeUnit.SECONDS)
        }.getOrNull())
    }
}
