package cn.anran.aiassistant.direct.cloud

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.SummarySourceJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Restores the local queue for a sealed native recording before downstream analysis consumes its text. */
class TranscriptTailRecovery(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  val app=applicationContext
  val recording=inputData.getString("recording")?:return@withContext Result.success()
  val generation=inputData.getLong("generation",-1)
  if(isStopped||!currentGeneration(app,generation))return@withContext Result.success()
  if(MaintenanceLedger.pending(app))return@withContext Result.retry()
  try{
   OperationGate.shared{
    val store=LocalStore.get(app)
    val source=store.summaries().physicalSource(recording,generation)?:return@shared Result.success()
    if(source.endedAt==null)return@shared Result.success()
    val speech=DirectSpeech.get(app)
    if(isStopped)return@shared Result.success()
    val live=recording in speech.pendingTranscriptRecordings(includeStalled=false)
    val stalled=speech.stalledTails(recording)
    if((!live&&source.tail!=null&&allowed(app,generation))||stalled.isNotEmpty()){
     val checkpointed=SummarySourceJournal.recoverRecordingTail(app,store,recording,generation,stalled,canRegister=!live)
     speech.releaseRecoveredStreams(recording,checkpointed)
    }
    if(live&&allowed(app,generation))return@shared Result.retry()
    // The previous attempt may have committed file rows and stopped before persisting their work request.
    if(allowed(app,generation)&&store.summaries().activeFileSourcesForRecording(recording,generation).isNotEmpty())
     CloudJobs.schedule(app).result.get(5,TimeUnit.SECONDS)
    Result.success()
   }
  }catch(_:MaintenanceBusy){Result.retry()}
   catch(_:SQLiteException){Result.retry()}
   catch(_:java.util.concurrent.TimeoutException){Result.retry()}
   catch(_:java.util.concurrent.ExecutionException){Result.retry()}
 }

 companion object{
  private fun currentGeneration(context:Context,generation:Long)=context.getSharedPreferences("settings",0).getLong("generation",0)==generation
  internal fun allowed(context:Context,generation:Long):Boolean{
   val settings=context.getSharedPreferences("settings",0)
   return settings.getLong("generation",0)==generation&&settings.getBoolean("cloud_asr",false)&&settings.getBoolean("cloud_storage",false)
  }

  internal fun schedule(context:Context,recording:String,generation:Long,preserveLocalEvidence:Boolean=false){
   if(!currentGeneration(context,generation)||(!preserveLocalEvidence&&!allowed(context,generation)))return
   val work=OneTimeWorkRequestBuilder<TranscriptTailRecovery>()
    .setInputData(workDataOf("recording" to recording,"generation" to generation))
    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,10,TimeUnit.SECONDS)
    .build()
   WorkManager.getInstance(context).enqueueUniqueWork("direct-transcript-tail:$generation:$recording",ExistingWorkPolicy.REPLACE,work)
  }

  internal fun resumePending(context:Context)=OperationGate.shared{
   val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
   if(!allowed(context,generation))return@shared
   val store=LocalStore.get(context)
   val stalled=DirectSpeech.get(context).stalledRecordings().toMutableSet()
   var after=""
   while(true){
    val recordings=SummarySourceJournal.pendingRecordings(store,generation,after)
    if(recordings.isEmpty())break
    for(recording in recordings){
     schedule(context,recording,generation)
     stalled.remove(recording)
    }
    after=recordings.last()
   }
   for(recording in stalled)schedule(context,recording,generation,preserveLocalEvidence=true)
  }
 }
}
