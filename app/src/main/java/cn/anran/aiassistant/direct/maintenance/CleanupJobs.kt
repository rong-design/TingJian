package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import androidx.work.*
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object CleanupJobs {
 fun schedule(context:Context){val request=OneTimeWorkRequestBuilder<CleanupWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build();WorkManager.getInstance(context).enqueueUniqueWork("direct-maintenance-cleanup",ExistingWorkPolicy.APPEND_OR_REPLACE,request)}
 fun wake(context:Context){val request=OneTimeWorkRequestBuilder<CleanupWakeWorker>().setInitialDelay(60,TimeUnit.SECONDS).build();WorkManager.getInstance(context).enqueueUniqueWork("direct-maintenance-cleanup-wake",ExistingWorkPolicy.REPLACE,request)}
}
class CleanupWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  if(MaintenanceLedger.pending(applicationContext)||!OperationGate.enter())return@withContext Result.retry()
  try {
   val task=CleanupLedger.claim(applicationContext,System.currentTimeMillis())
   if(task==null){if(CleanupLedger.tasks(applicationContext).any{it.state in setOf("PENDING","DELETING","RETRY")})CleanupJobs.wake(applicationContext);return@withContext Result.success()}
   val result=try{
    val cfg=ProviderVault(applicationContext).read();val api=VoiceManagement(cfg.optString("speech_api_key"))
    // This task carries explicit deletion authority, never permission to upload.
    val objects=TemporaryObjects(cfg,true,applicationContext)
    val port=object:CleanupPort {
     override fun getVoice(id:String,alias:String,group:String)=api.get(mapOf(id to alias),group)
     override fun findVoice(alias:String,group:String)=api.reconcile(group,setOf(alias))
     override fun softDelete(id:String){try{api.softDelete(id)}catch(error:ProviderFailure){if(error.code!="VOICE_BUSINESS_176")throw error}}
     override fun deleteObjectAndVerify(key:String):Boolean{
      val store=cn.anran.aiassistant.direct.data.LocalStore.get(applicationContext)
      // A delayed or restored maintenance reference is never authority to delete
      // a current upload, an in-flight submission or a held retry.
      if(store.speech().sharedFileObject("",key)||store.voices().activeTemporaryObject(key))return false
      return objects.deleteAndVerify(key)
     }
    }
    CleanupPolicy.execute(task,VoiceIdentity.configId(cfg),TemporaryObjects.configId(cfg),port,System.currentTimeMillis())
   }catch(error:ProviderFailure){
    CleanupPolicy.failure(error.code,error.uncertain)
   }catch(_:Exception){CleanupOutcome("RETRY","CLEANUP_NETWORK_OR_PARSE_UNCONFIRMED")}
   val bounded=if(result.state=="RETRY"&&task.attempts>=12)CleanupOutcome("MANUAL_REVIEW","RETRY_LIMIT_REQUIRES_REVIEW")else result
   CleanupLedger.finish(applicationContext,task,bounded,System.currentTimeMillis())
   if(CleanupLedger.tasks(applicationContext).any{CleanupPolicy.eligible(it,System.currentTimeMillis())})CleanupJobs.schedule(applicationContext)
   if(CleanupLedger.tasks(applicationContext).any{it.state in setOf("DELETING","RETRY")})CleanupJobs.wake(applicationContext)
   Result.success()
  }catch(_:Exception){Result.retry()}finally{OperationGate.leave()}
 }
}
class CleanupWakeWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){override suspend fun doWork():Result{CleanupJobs.schedule(applicationContext);return Result.success()}}
