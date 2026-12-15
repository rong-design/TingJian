package cn.anran.aiassistant.direct.cloud

import android.content.Context
import android.database.sqlite.SQLiteException
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.data.CloudJob
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import androidx.work.*
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal class VoiceBackfillSourcesPending:IllegalStateException("VOICE_BACKFILL_TRANSCRIPT_PENDING")

/** Plan only after the recording's remaining source text can no longer change from current ASR work. */
class VoiceBackfillPlanner(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  val app=applicationContext
  if(MaintenanceLedger.pending(app))return@withContext Result.retry()
  if(!OperationGate.enter())return@withContext Result.retry()
  try{
   val recording=inputData.getString("recording")?:return@withContext Result.failure()
   val generation=inputData.getLong("generation",-1)
   if(isStopped||!allowed(app,generation))return@withContext Result.success()
   val store=LocalStore.get(app)
   val key=intentKey(recording,generation)
   // An eligible WorkManager request from an earlier version already represents a native capture.
   if(!inputData.getBoolean("persistent_intent",false))store.runInTransaction{
    val source=store.summaries().physicalSource(recording,generation)
    if(source?.endedAt!=null&&store.maintenance().value(key)==null&&
     store.recordings().find(recording)?.endReason!=AudioImportRepository.IMPORTED)saveSeal(store,recording,generation)
   }
   val token=store.maintenance().value(key)?.takeIf{it.startsWith("pending:")}?:return@withContext Result.success()
   if(!storageAllowed(app))return@withContext Result.success()
   if(FileJobResume.foregroundBusy(CaptureStatus.state.value))return@withContext Result.retry()
   val roster=VoiceIdentity.roster(app)
   if(roster.isEmpty()||roster.none{VoiceIdentity.usable(app,it)}){
    store.runInTransaction{finishPlan(store,key,token)}
    return@withContext Result.success()
   }
   if(isStopped||!allowed(app,generation)||!storageAllowed(app))return@withContext Result.success()
   VoiceIdentity.queueBackfill(app,recording,false)
   store.runInTransaction{
    if(allowed(app,generation)&&storageAllowed(app)&&store.summaries().physicalSource(recording,generation)?.tail==null)
     finishPlan(store,key,token)
   }
   Result.success()
  }catch(_:VoiceBackfillSourcesPending){Result.retry()}
   catch(_:MaintenanceBusy){Result.retry()}
   catch(_:SQLiteException){Result.retry()}
   finally{OperationGate.leave()}
 }
 companion object {
  private fun intentKey(recording:String,generation:Long)="voice-plan:$generation:$recording"
  internal fun removeRecordingIntent(store:LocalStore,recording:String,generation:Long){store.maintenance().remove(intentKey(recording,generation))}
  private fun finishPlan(store:LocalStore,key:String,token:String){
   if(store.maintenance().value(key)==token)store.maintenance().put(LocalMeta(key,"planned:"+token.removePrefix("pending:")))
  }
  private fun storageAllowed(context:Context)=context.getSharedPreferences("settings",0).getBoolean("cloud_storage",false)
  internal fun setAutomaticEnabled(context:Context,enabled:Boolean){
   FileVoiceScope.automatic.beginChange()
   try{context.getSharedPreferences("settings",0).edit().putBoolean("voice_backfill",enabled).apply()}
   finally{FileVoiceScope.automatic.endChange()}
   CloudJobs.schedule(context)
  }
  internal fun allowed(context:Context,generation:Long):Boolean{
   val settings=context.getSharedPreferences("settings",0)
   return settings.getLong("generation",0)==generation&&settings.getBoolean("cloud_voice",false)&&(cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled||settings.getBoolean("voice_backfill",false))
  }
  internal fun saveSeal(store:LocalStore,recording:String,generation:Long){
   store.maintenance().put(LocalMeta(intentKey(recording,generation),"pending:sealed"))
  }
  internal fun importIntent(store:LocalStore,recording:String,generation:Long)=store.maintenance().value(intentKey(recording,generation))
  internal fun deferImport(store:LocalStore,recording:String,generation:Long){
   check(store.inTransaction())
   store.maintenance().put(LocalMeta(intentKey(recording,generation),"held:import"))
  }
  internal fun resumeImport(store:LocalStore,recording:String,generation:Long){
   check(store.inTransaction())
   saveSeal(store,recording,generation)
   store.speech().resumeAutomaticVoiceFiles(generation,FileJobResume.AUTOMATIC_VOICE_OFF,recording)
  }
  internal fun isImportHeld(store:LocalStore,recording:String,generation:Long)=importIntent(store,recording,generation)?.startsWith("held:")==true
  internal fun importMatchingAllowed(context:Context,store:LocalStore,recording:String,generation:Long):Boolean{
   if(!allowed(context,generation))return false
   val intent=importIntent(store,recording,generation)?:return false
   return intent.startsWith("pending:")||intent.startsWith("planned:")
  }
  internal fun markAutomaticFile(store:LocalStore,job:CloudJob){
   FileJobResume.automaticIdentityKey(job)?.let{store.maintenance().put(LocalMeta(it,"1"))}
  }
  internal fun markManualFile(store:LocalStore,job:CloudJob){
   FileJobResume.automaticIdentityKey(job)?.let(store.maintenance()::remove)
  }
  internal fun isAutomaticFile(store:LocalStore,job:CloudJob)=
   FileJobResume.automaticIdentityKey(job)?.let(store.maintenance()::value)=="1"
  internal fun schedule(context:Context,recording:String,generation:Long):Operation?{
   if(cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled||!allowed(context,generation)||!storageAllowed(context))return null
   val request=OneTimeWorkRequestBuilder<VoiceBackfillPlanner>()
    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,15,TimeUnit.SECONDS)
    .setInputData(workDataOf("recording" to recording,"generation" to generation,"persistent_intent" to true)).build()
   return WorkManager.getInstance(context).enqueueUniqueWork("voice-plan:$recording:$generation",ExistingWorkPolicy.REPLACE,request)
  }
  internal fun refreshAfterFileResult(context:Context,store:LocalStore,job:CloudJob){
   if(context.getSharedPreferences("settings",0).getLong("generation",0)!=job.generation)return
   val key=intentKey(job.recordingId,job.generation)
   val token="file:"+job.id
   val rearmed=store.runInTransaction<Boolean>{
    val current=store.maintenance().value(key)?:return@runInTransaction false
    if(current=="planned:$token"||current.startsWith("held:"))return@runInTransaction false
    store.maintenance().put(LocalMeta(key,"pending:$token"))
    true
   }
   if(rearmed)schedule(context,job.recordingId,job.generation)?.result?.get(5,TimeUnit.SECONDS)
  }
  /** Saved atomically with a new, current sealed-audio rejection; never wake for an empty scan. */
  internal fun saveLocalReviewIntent(context:Context,store:LocalStore,recording:Recording,generation:Long,receiptKey:String):Boolean{
   check(store.inTransaction())
   if(!allowed(context,generation)||!storageAllowed(context)||recording.endedAt==null||
    store.recordings().find(recording.id)!=recording)return false
   val key=intentKey(recording.id,generation)
   val next=pendingAfterLocalRejection(store.maintenance().value(key),receiptKey)?:return false
   store.maintenance().put(LocalMeta(key,next))
   return true
  }
  internal fun pendingAfterLocalRejection(current:String?,receiptKey:String):String?{
   require(receiptKey.matches(Regex("[0-9a-f]{64}")))
   if(current==null||!(current.startsWith("pending:")||current.startsWith("planned:")))return null
   val token="local-review:$receiptKey"
   return if(current=="pending:$token"||current=="planned:$token")null else "pending:$token"
  }
  internal fun resumePending(context:Context)=OperationGate.shared{
   if(cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled)return@shared
   val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
   if(!allowed(context,generation)||!storageAllowed(context))return@shared
   val store=LocalStore.get(context)
   if(store.speech().resumeAutomaticVoiceFiles(generation,FileJobResume.AUTOMATIC_VOICE_OFF,null)>0)CloudJobs.schedule(context)
   val prefix="voice-plan:$generation:"
   var after=prefix
   while(true){
    val keys=store.maintenance().pendingOperationalIntents(prefix,"voice-plan:$generation;",after)
    if(keys.isEmpty())break
    for(key in keys)schedule(context,key.removePrefix(prefix),generation)
    after=keys.last()
   }
  }
 }
}
