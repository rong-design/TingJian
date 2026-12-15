package cn.anran.aiassistant.direct.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.cloud.CloudJobs
import cn.anran.aiassistant.direct.cloud.FileJobResume
import cn.anran.aiassistant.direct.cloud.FileQueuePolicy
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.ImportProcessingRepository
import cn.anran.aiassistant.direct.security.ProviderVault
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Snapshot only. Do not refresh credentials, enqueue work or include provider values. */
internal object FileQueueDiagnostics {
    private fun connectivity(app:Context):String=runCatching {
        val manager=app.getSystemService(ConnectivityManager::class.java) ?: return "UNKNOWN"
        val caps=manager.getNetworkCapabilities(manager.activeNetwork) ?: return "OFFLINE"
        if(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "VALIDATED" else "UNVERIFIED"
    }.getOrDefault("UNKNOWN")

    private fun workers(app:Context,legacy:Boolean):JSONObject=runCatching {
        val builder=if(legacy) WorkQuery.Builder.fromUniqueWorkNames(listOf("direct-cloud-jobs"))
            else WorkQuery.Builder.fromTags(listOf(CloudJobs.WORK_TAG))
        val query=builder.addStates(listOf(WorkInfo.State.ENQUEUED,WorkInfo.State.RUNNING,WorkInfo.State.BLOCKED)).build()
        val rows=WorkManager.getInstance(app).getWorkInfos(query).get(1,TimeUnit.SECONDS)
        JSONObject().put("running",rows.count{it.state==WorkInfo.State.RUNNING})
            .put("waiting",rows.count{it.state==WorkInfo.State.ENQUEUED})
            .put("blocked",rows.count{it.state==WorkInfo.State.BLOCKED})
            .put("max_attempts",rows.maxOfOrNull{it.runAttemptCount}?:0)
    }.getOrElse{JSONObject().put("unavailable",true)}

    fun snapshot(app:Context,store:LocalStore,generation:Long):JSONObject {
        val prefs=app.getSharedPreferences("settings",0)
        val storage=prefs.getBoolean("cloud_storage",false)
        val asr=prefs.getBoolean("cloud_asr",false)
        val busy=FileJobResume.foregroundBusy(CaptureStatus.state.value)
        val now=System.currentTimeMillis()
        val out=JSONObject().put("upload_allowed",storage).put("asr_allowed",asr)
            .put("capture_priority",busy).put("network",connectivity(app))
            .put("configuration_complete",runCatching{
                ImportProcessingRepository.storageConfigured(prefs,ProviderVault(app).read())
            }.getOrNull()?:JSONObject.NULL)
            .put("dispatch",workers(app,false)).put("legacy_dispatch",workers(app,true))
        val counts=JSONObject()
        store.openHelper.readableDatabase.query(
            "SELECT state,COUNT(*),MIN(createdAt) FROM cloud_jobs WHERE generation=? AND kind='BACKFILL_ASR' AND state IN ('QUEUED','PREPARING','UPLOADING','SUBMITTING','RUNNING','UNKNOWN_SUBMISSION','RESULT_SAVED','WAITING_STORAGE','WAITING_AUTH','WAITING_CONFIG','WAITING_CLEANUP_CONFIG','CLEANUP_PENDING','NEEDS_REVIEW') GROUP BY state",
            arrayOf(generation)
        ).use { c -> while(c.moveToNext()) counts.put(c.getString(0),JSONObject().put("count",c.getLong(1))
            .put("oldest_seconds",(now-c.getLong(2)).coerceAtLeast(0)/1000)) }
        val turn=store.speech().nextJob(storage,asr,false,!busy,now,now+FileQueuePolicy.MAX_DELAY_MS,FileQueuePolicy.preferRetry(store))
        return out.put("stages",counts).put("next_state",turn?.job?.state?.let{VoiceDiagnostics.safeJobCode(it)}?:"NONE")
            .put("next_delay_ms",turn?.let{(it.retryAt-now).coerceAtLeast(0)}?:JSONObject.NULL)
    }
}
