package cn.anran.aiassistant.direct.cloud

import android.content.Context
import cn.anran.aiassistant.direct.maintenance.OperationGate
import androidx.work.*
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.WaveExcerpt
import cn.anran.aiassistant.direct.capture.WaveReadFailure
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.cloud.FileQueuePolicy.Outcome
import cn.anran.aiassistant.direct.security.ProviderVault
import cn.anran.aiassistant.direct.phonesync.PhoneSync
import cn.anran.aiassistant.direct.strategy.LocalReminders
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.VoiceReference
import cn.anran.aiassistant.direct.domain.PersonContextRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.EOFException
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

object CloudJobs {
 const val WORK_TAG="direct-cloud-file-dispatch"
 private const val WAKE="direct-cloud-file-wake"
 fun schedule(context:Context):Operation{
  // An older worker can be in WorkManager backoff. A fresh wake must not depend on that chain.
  val request=OneTimeWorkRequestBuilder<CloudJobWorker>().addTag(WORK_TAG)
   .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
   .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,10,TimeUnit.SECONDS).build()
  return WorkManager.getInstance(context).enqueue(request)
 }
 internal fun scheduleAfter(context:Context,delayMs:Long):Operation{
  if(delayMs<=0)return schedule(context)
  val timer=OneTimeWorkRequestBuilder<CloudFileWakeWorker>().addTag(WORK_TAG)
   .setInitialDelay(delayMs,TimeUnit.MILLISECONDS).build()
  // Replace only the timer. A wake never cancels an active transfer or query.
  return WorkManager.getInstance(context).enqueueUniqueWork(WAKE,ExistingWorkPolicy.REPLACE,timer)
 }
 internal fun resumeMatchingConfigurationWaits(context:Context)=OperationGate.shared{
  val permit=FileProviderConfiguration.dispatch.permit()?:return@shared
  val cfg=ProviderVault(context).read()
  val objectId=TemporaryObjects.configId(cfg)
  val voiceId=VoiceIdentity.configId(cfg)
  val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  val store=LocalStore.get(context)
  val (filesRecovered,voiceRecovered)=store.runInTransaction<Pair<Boolean,Boolean>>{
   val files=store.speech().waitingJobs().mapNotNull{FileJobResume.resumeIfOriginalConfiguration(it,objectId)}
   val voices=store.voices().waitingConfiguration(generation)
    .mapNotNull{sample->
     val key=FileProviderConfiguration.voiceWaitKey(sample)
     FileProviderConfiguration.resumeVoiceIfOriginalConfiguration(sample,voiceId,objectId,generation,store.maintenance().value(key))
    }
   files.forEach(store.speech()::updateJob)
   for(sample in voices){
    store.voices().update(sample)
    store.maintenance().remove(FileProviderConfiguration.voiceWaitKey(sample))
   }
   FileProviderConfiguration.requireCurrent(permit)
   files.isNotEmpty() to voices.isNotEmpty()
  }
  if(filesRecovered)schedule(context)
  if(voiceRecovered)VoiceJobs.schedule(context)
 }
 fun canUseNumbers(job:CloudJob)=FileObjectPolicy.canChoose(job)
 fun abandonReuse(context:Context,expected:CloudJob)=OperationGate.shared{
  val store=LocalStore.get(context)
  store.runInTransaction{
   val job=checkNotNull(store.speech().job(expected.id))
   check(job==expected&&job.generation==context.getSharedPreferences("settings",0).getLong("generation",0))
   store.speech().updateJob(FileObjectPolicy.abandon(job))
   store.maintenance().remove(FileObjectPolicy.key(job))
  }
  schedule(context)
 }
 fun useNumbers(context:Context,expected:CloudJob)=OperationGate.shared{
  val store=LocalStore.get(context)
  val prefs=context.getSharedPreferences("settings",0)
  val permit=checkNotNull(FileProviderConfiguration.dispatch.permit())
  val cfg=ProviderVault(context).read()
  store.runInTransaction{
   val job=checkNotNull(store.speech().job(expected.id))
   check(job==expected&&job.generation==prefs.getLong("generation",0)&&canUseNumbers(job))
   check(prefs.getBoolean("cloud_storage",false)&&prefs.getBoolean("cloud_asr",false)&&
    PhoneSync.block(context,store,job.recordingId)==null&&store.recordings().find(job.recordingId)?.endedAt!=null)
   if(job.cleanupState==FileObjectPolicy.HELD){
    check(job.configId==TemporaryObjects.configId(cfg)&&FileObjectPolicy.owns(job,prefs.getString("installation_namespace",null)))
    check(!store.speech().sharedFileObject(job.id,checkNotNull(job.objectKey)))
   }
   val key=FileObjectPolicy.key(job)
   val (next,value)=FileObjectPolicy.choose(job,store.maintenance().value(key),System.currentTimeMillis())
   store.maintenance().put(LocalMeta(key,value))
   store.speech().updateJob(next)
   FileProviderConfiguration.requireCurrent(permit)
  }
  schedule(context)
 }
 fun retryWaiting(context:Context){
  VoiceJobs.retryWaiting(context)
  LocalStore.writes.execute{
   val store=LocalStore.get(context)
   store.runInTransaction{
    val dao=store.speech()
    for(job in dao.waitingJobs()){
     if(job.state=="WAITING_AUTH"&&job.errorCode==FileJobResume.AUTOMATIC_VOICE_OFF&&
      VoiceBackfillPlanner.isImportHeld(store,job.recordingId,job.generation))continue
     dao.updateJob(FileJobResume.afterConfigurationRetry(job))
    }
   }
   schedule(context)
   runCatching{TranscriptTailRecovery.resumePending(context)}
   runCatching{cn.anran.aiassistant.direct.summary.LogicalSummaries.resumeAutomatic(context)}
   runCatching{VoiceBackfillPlanner.resumePending(context)}
  }
 }
}

class CloudFileWakeWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  try{CloudJobs.schedule(applicationContext).result.get(5,TimeUnit.SECONDS);Result.success()}
  catch(_:Exception){Result.retry()}
 }
}

class CloudJobWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 private val store=LocalStore.get(context)
 private val prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE)
 private fun generation()=prefs.getLong("generation",0)
 private fun nextPermittedJob(now:Long,allowNewProcessing:Boolean)=store.speech().nextJob(
  storageAllowed=prefs.getBoolean("cloud_storage",false),
  asrAllowed=prefs.getBoolean("cloud_asr",false),
  identityAllowed=false,
  allowNewProcessing=allowNewProcessing,
  now=now,latestRetry=now+FileQueuePolicy.MAX_DELAY_MS,preferRetry=FileQueuePolicy.preferRetry(store),
 )
 private fun newProcessingAllowed(kind:String)=kind=="BACKFILL_ASR"&&prefs.getBoolean("cloud_storage",false)&&prefs.getBoolean("cloud_asr",false)
 private fun phoneBlock(job:CloudJob)=PhoneSync.block(applicationContext,store,job.recordingId)
 private fun requireNewProcessing(job:CloudJob,chunk:(()->String?)?=null){
  if(isStopped)throw ProviderFailure("BACKGROUND_WORK_STOPPED")
  if(job.generation!=generation())throw ProviderFailure("GENERATION_STALE")
  if(!newProcessingAllowed(job.kind))throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
  (if(chunk==null)phoneBlock(job) else chunk())?.let{throw ProviderFailure(it)}
  if(FileJobResume.foregroundBusy(CaptureStatus.state.value))throw ProviderFailure(FileJobResume.FOREGROUND_ACTIVE)
 }
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  FileQueuePolicy.serialized{
   try{dispatch()}catch(_:Exception){Result.retry()}
  }
 }

 private fun dispatch():Result{
  if(isStopped||cn.anran.aiassistant.direct.maintenance.MaintenanceLedger.pending(applicationContext))return Result.retry()
  if(!OperationGate.enter())return Result.retry()
  val delay=try{
   recoverObjects(System.currentTimeMillis())
   store.speech().pruneFileRetries()
   val now=System.currentTimeMillis()
   val turn=nextPermittedJob(now,!FileJobResume.foregroundBusy(CaptureStatus.state.value))
   if(turn!=null&&turn.retryAt<=now){
    val outcome=process(turn.job)
    FileQueuePolicy.finish(store,turn,outcome,System.currentTimeMillis())
   }
   val after=System.currentTimeMillis()
   val busy=FileJobResume.foregroundBusy(CaptureStatus.state.value)
   val next=nextPermittedJob(after,!busy)
   val normal=FileQueuePolicy.wakeDelay(after,next,busy&&nextPermittedJob(after,true)!=next)
   listOfNotNull(normal,holdWake(after)).minOrNull()
  }finally{OperationGate.leave()}
  // Persist the next wake before acknowledging this one, including after process recovery.
  if(delay!=null)CloudJobs.scheduleAfter(applicationContext,delay).result.get(5,TimeUnit.SECONDS)
  return Result.success()
 }

 // Called on cold start and on each serialized worker wake. The transaction arbitrates
 // expiry versus a user choosing numbers. Never hold the transaction while calling TOS.
 private fun recoverObjects(now:Long){
  val dao=store.speech()
  for(snapshot in dao.recoverableFileObjects()){
   val block=if(snapshot.kind=="BACKFILL_ASR"&&snapshot.requestId==null)phoneBlock(snapshot) else null
   store.runInTransaction{
    val job=dao.job(snapshot.id)?.takeIf{it==snapshot}?:return@runInTransaction
    val marker=FileObjectPolicy.key(job)
    val value=store.maintenance().value(marker)
    if(FileObjectPolicy.claimed(job,value)&&owned(job)&&FileObjectPolicy.hold(job,value,now)==null){
     // A stopped worker or a Wi-Fi pause must not extend the user's ten-minute window.
     // Keep the choice of numbers, discard the old receipt only after verified cleanup.
     store.maintenance().put(LocalMeta(marker,"1"))
     save(if(job.generation==generation())FileObjectPolicy.reupload(job)else
      job.copy(state="CLEANUP_PENDING",errorCode="GENERATION_STALE"))
     return@runInTransaction
    }
    if(job.state=="WAITING_AUTH"&&job.errorCode in FileJobResume.PHONE_BLOCKS){
     if(job.generation==generation()){
      val next=if(!newProcessingAllowed(job.kind)&&job.objectKey!=null)FileJobResume.phoneWait(job,"PHONE_PAUSED")
       else if(block==null)FileJobResume.afterConfigurationRetry(job)
       else FileJobResume.phoneWait(job,block)
      if(next!=job)save(next)
     }
     return@runInTransaction
    }
    if(!owned(job))return@runInTransaction
    val hold=if(job.cleanupState==FileObjectPolicy.HELD&&job.generation==generation()&&
     newProcessingAllowed(job.kind)&&block!="PHONE_PAUSED")FileObjectPolicy.hold(job,value,now) else null
    val completed=job.requestId!=null&&job.id in dao.returnedImportJobs(job.recordingId,job.generation)
    val pending=FileObjectPolicy.recover(job,completed,hold?.remaining)?:return@runInTransaction
    if(job.cleanupState==FileObjectPolicy.HELD)store.maintenance().remove(marker)
    save(pending)
   }
  }
 }
 private fun holdWake(now:Long)=store.speech().recoverableFileObjects().mapNotNull{job->
  val value=store.maintenance().value(FileObjectPolicy.key(job))
  val wifi=job.state=="WAITING_AUTH"&&job.errorCode=="PHONE_WIFI"&&job.generation==generation()
  val held=job.cleanupState==FileObjectPolicy.HELD&&FileObjectPolicy.canChoose(job)
  val deadline=if((held||FileObjectPolicy.claimed(job,value))&&owned(job))
    FileObjectPolicy.hold(job,value,now)?.remaining?:0L else null
  if(wifi)minOf(deadline?:Long.MAX_VALUE,FileQueuePolicy.MAX_DELAY_MS) else deadline
 }.minOrNull()
 private fun owned(job:CloudJob)=FileObjectPolicy.owns(job,prefs.getString("installation_namespace",null))&&
  !store.speech().sharedFileObject(job.id,checkNotNull(job.objectKey))

 private fun process(initial:CloudJob):Outcome{
  var job=initial
  var importVoice:ImportVoiceDispatch.Lease?=null
  return try{
   job=resumeSavedResult(job)
   // Withdrawn consent takes an unsubmitted staged object straight to cleanup, even
   // when a previous upload has a retry timer or provider settings cannot be read.
   if(job.requestId==null&&job.objectKey!=null&&job.cleanupState=="PENDING"&&
    job.state in setOf("QUEUED","PREPARING","UPLOADING","WAITING_STORAGE")&&!newProcessingAllowed(job.kind)){
    save(if(job.kind=="IDENTITY_BACKFILL")job.copy(state="CLEANUP_PENDING",errorCode="FILE_IDENTITY_RETIRED")
     else FileJobResume.pauseBeforeDispatch(job))
    return Outcome.ADVANCED
   }
   val configurationPermit=FileProviderConfiguration.dispatch.permit()?:return Outcome.RETRY
   val cfg=ProviderVault(applicationContext).read();val configId=TemporaryObjects.configId(cfg)
   FileProviderConfiguration.requireCurrent(configurationPermit)
   if(job.configId!=null&&job.configId!=configId){
    val released=FileJobResume.releaseUnsentConfiguration(job)
    if(released!=null){job=released;save(job)}
    else{
     val waiting=FileJobResume.waitForOriginalConfiguration(job)
     save(waiting)
     if(!FileProviderConfiguration.dispatch.allows(configurationPermit)){
      store.runInTransaction{if(store.speech().job(job.id)==waiting)save(job)}
      return Outcome.RETRY
     }
     return Outcome.ADVANCED
    }
   }
   val objects=TemporaryObjects(cfg,prefs.getBoolean("tos_scope_acknowledged",false)||cfg.optBoolean("tos_scope_acknowledged",false),applicationContext)
   if(job.state=="CLEANUP_PENDING"){cleanup(job,objects);return Outcome.ADVANCED}
   if(job.generation!=generation()){
    if(job.requestId!=null||job.attempts!=0)save(job.copy(state="NEEDS_REVIEW",errorCode="GENERATION_STALE"))
    else if(job.objectKey!=null)save(job.copy(state="CLEANUP_PENDING",errorCode="GENERATION_STALE"))else save(job.copy(state="CANCELLED",errorCode="GENERATION_STALE"))
    return Outcome.ADVANCED
   }
   if(job.kind=="IDENTITY_BACKFILL"&&job.requestId==null){
    save(job.copy(state=if(job.objectKey==null)"CANCELLED" else "CLEANUP_PENDING",errorCode="FILE_IDENTITY_RETIRED"))
    return Outcome.ADVANCED
   }
   if(job.state in setOf("QUEUED","PREPARING","UPLOADING","WAITING_STORAGE")&&!newProcessingAllowed(job.kind)){
    save(FileJobResume.pauseBeforeDispatch(job))
    return Outcome.ADVANCED
   }
   if(job.state=="WAITING_STORAGE")return Outcome.ADVANCED
   if(job.state in setOf("QUEUED","PREPARING","UPLOADING")){
    if(job.requestId!=null||job.attempts!=0){
     save(FileJobResume.afterConfigurationRetry(job))
     return Outcome.ADVANCED
    }
    requireNewProcessing(job)
    if(cfg.optString("speech_api_key").isBlank()){
     save(job.copy(state="WAITING_AUTH",errorCode="SPEECH_KEY_MISSING"))
     return Outcome.ADVANCED
    }
    val recording=store.recordings().find(job.recordingId)?:throw ProviderFailure("AUDIO_NOT_FOUND")
    if(recording.endedAt==null)return Outcome.RETRY
    val importedAsr=job.kind=="BACKFILL_ASR"&&recording.endReason==AudioImportRepository.IMPORTED
    val chunk=if(importedAsr)PhoneSync.chunkGuard(applicationContext,store,recording.logicalId.ifBlank{recording.id}) else null
    val sampleLimit=if(importedAsr)FileJobResume.MAX_IMPORT_SAMPLES else FileJobResume.MAX_CLIP_SAMPLES
    if(job.endSample-job.startSample>sampleLimit){
     store.runInTransaction{
      var start=job.startSample
      while(start<job.endSample){val end=minOf(start+sampleLimit,job.endSample);store.speech().enqueue(job.copy(id=job.id+":$start",startSample=start,endSample=end,state="QUEUED",requestId=null,objectKey=null,configId=null));start=end}
      store.speech().updateJob(job.copy(state="SPLIT"))
     };return Outcome.ADVANCED
    }
    val importSnapshot=if(importedAsr)readImportSnapshot(recording.id) else null
    val recordingType=ImportRecordingType.fromSnapshot(importSnapshot)
    val noHintsKey="file-no-hints:"+job.id
    val frozen=FrozenVocabulary.read(importSnapshot,recording.logicalId.ifBlank{recording.id},job.generation)
    // Never recompile an old file from the current defaults, even on a resumed upload.
    val eligible=frozen?.takeIf{store.maintenance().value(noHintsKey)==null &&
     !VocabularyDispatch.approve(applicationContext,it).hints.empty}
    val voicePermit=if(importedAsr)FileVoiceScope.shared.permit() else null
    if(importedAsr)importVoice=ImportVoiceDispatch.acquire(recording.id,job.generation)
    val importPermit=if(importedAsr)FileVoiceScope.automatic.permit() else null
    fun importCanMatch()=voicePermit!=null&&FileVoiceScope.shared.allows(voicePermit)&&importPermit!=null&&
     FileVoiceScope.automatic.allows(importPermit)&&importVoice?.allows()==true&&
     VoiceBackfillPlanner.importMatchingAllowed(applicationContext,store,recording.id,job.generation)
    val numberedKey=FileObjectPolicy.key(job)
    val numberMarker=store.maintenance().value(numberedKey)
    val numbered=FileObjectPolicy.numbered(numberMarker)
    val uploadRoster=if(!numbered&&importCanMatch())VoiceIdentity.roster(applicationContext,cfg,participants=importParticipants(job.recordingId)) else emptyList()
    FileProviderConfiguration.requireCurrent(configurationPermit)
    job=job.copy(state="PREPARING",configId=configId,voiceRoster=VoiceIdentity.json(uploadRoster).toString());save(job)
    val clip=if(importedAsr&&job.startSample==0L&&job.endSample==recording.samples&&
     java.io.File(recording.path).let{it.parentFile?.canonicalFile==java.io.File(applicationContext.filesDir,"audio").canonicalFile&&
      !Files.isSymbolicLink(it.toPath())&&it.isFile&&it.length()==44+recording.samples*2&&runCatching{
       WaveExcerpt(it,0L,recording.samples,recording.samples).use{true}
      }.getOrDefault(false)}) java.io.File(recording.path) else clip(recording,job)
    val installation=prefs.getString("installation_namespace",null)?:UUID.randomUUID().toString().also{check(prefs.edit().putString("installation_namespace",it).commit())}
    val objectKey=job.objectKey?:"ai-assistant-direct/$installation/${job.generation}/${TosSigning.hash(job.id.toByteArray())}.wav"
    val prepared=job
    if(!owned(job.copy(objectKey=objectKey)))throw ProviderFailure("FILE_OBJECT_OWNER_CHANGED")
    var uploaded:UploadedAudio?=null
    if(numbered&&numberMarker!="1"){
     uploaded=FileObjectPolicy.resolveReuse(job,numberMarker,System::currentTimeMillis){audio->
      objects.reusable(objectKey,clip,audio,configurationPermit){requireNewProcessing(job)}
     }
     if(uploaded==null){
      // Expired, replaced or gone. Drop the old multipart receipt only through verified
      // cleanup. A fresh upload must not accept the old length-only completion checkpoint.
      store.runInTransaction{
       check(store.speech().job(job.id)==job&&store.maintenance().value(numberedKey)==numberMarker)
       store.maintenance().put(LocalMeta(numberedKey,"1"))
       save(FileObjectPolicy.reupload(job))
      }
      return Outcome.ADVANCED
     }
    }else objects.upload(objectKey,clip,null,configurationPermit=configurationPermit,logical=if(importedAsr)recording.logicalId.ifBlank{recording.id}else null,
     stagePut={job=prepared.copy(state="UPLOADING",objectKey=objectKey,cleanupState="PENDING");save(job)},
     rollbackUnsentPut={save(prepared);job=prepared},uploaded={uploaded=it},chunkCheck={requireNewProcessing(job,chunk)}){requireNewProcessing(job)}
    val submissionRoster=if(importCanMatch())uploadRoster.filter{VoiceIdentity.usable(applicationContext,it)} else emptyList()
    FileProviderConfiguration.requireCurrent(configurationPermit)
    val submitPermit=if(submissionRoster.isNotEmpty())voicePermit?:throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)else null
    val beforeSubmission=job
    val matchPermit=importPermit.takeIf{submissionRoster.isNotEmpty()}
    var grant=VocabularyDispatch.approve(applicationContext,eligible)
    while(true){
    val requestId=UUID.randomUUID().toString()
    val started=android.os.SystemClock.elapsedRealtime()
    fun observe(stage:HintDiagnostics.Stage){
     if(importedAsr)HintDiagnostics.record(job.generation,HintDiagnostics.Route.FILE,stage,frozen,grant.hints,
      android.os.SystemClock.elapsedRealtime()-started)
    }
    observe(HintDiagnostics.Stage.PREPARED)
    val response=try{FileRecognition(cfg.optString("speech_api_key")).submit(requestId,objects.downloadUrl(objectKey),null,submissionRoster.map{it.providerId},submitPermit,matchPermit,configurationPermit,importVoice.takeIf{matchPermit!=null},speakerVersion=recordingType.speakerVersion,speakerInfo=importedAsr,
     hints=grant.hints,hintsPermit=grant.permit,sendBlock={
      when{
       job.generation!=generation()||!newProcessingAllowed(job.kind)->FileJobResume.PERMISSION_CHANGED
       else->phoneBlock(job)
      }
     }){
     val rosterCurrent=submissionRoster.all{VoiceIdentity.usable(applicationContext,it)}
     requireNewProcessing(job)
     if(!grant.hints.empty&&VocabularyDispatch.approve(applicationContext,eligible).permit!=grant.permit)
      throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
     if(importedAsr&&submissionRoster.isNotEmpty()&&!importCanMatch())throw ProviderFailure(FileJobResume.AUTOMATIC_VOICE_OFF)
     if(!rosterCurrent)throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
     val submitting=job.copy(state="SUBMITTING",requestId=requestId,attempts=job.attempts+1,voiceRoster=VoiceIdentity.json(submissionRoster).toString())
     store.runInTransaction{
      check(store.speech().job(job.id)==beforeSubmission)
      check(store.maintenance().value(numberedKey)==numberMarker)
      requireNewProcessing(job)
      FileProviderConfiguration.requireCurrent(configurationPermit)
      save(submitting)
      usage(submitting,"SUBMITTED_UNKNOWN")
     }
     job=submitting
    }}catch(error:ProviderFailure){
     if(error.code in FileJobResume.PHONE_BLOCKS||error.code in setOf(FileJobResume.PERMISSION_CHANGED,CloudNetwork.CANCELLED_BEFORE_EXECUTE,FileJobResume.AUTOMATIC_VOICE_OFF,FileJobResume.PROVIDER_CONFIGURATION_CHANGED)){
      if(job.requestId==requestId){
       store.runInTransaction{check(store.speech().job(job.id)==job);save(beforeSubmission);usage(beforeSubmission,"NOT_SUBMITTED",0.0)}
       job=beforeSubmission
      }
      throw ProviderFailure(if(error.code==CloudNetwork.CANCELLED_BEFORE_EXECUTE)FileJobResume.PERMISSION_CHANGED else error.code)
     }
     if(error.uncertain){observe(HintDiagnostics.Stage.UNKNOWN);save(job.copy(state="UNKNOWN_SUBMISSION",errorCode=error.code));return Outcome.RETRY}else throw error
    }
    observe(HintDiagnostics.Stage.SENT)
    when(SubmissionPolicy.classify(response.http,response.code)){
     SubmissionOutcome.ACCEPTED->{observe(HintDiagnostics.Stage.ACCEPTED);job=job.copy(state="RUNNING",errorCode=null);save(job);break}
     SubmissionOutcome.REJECTED->{
      observe(HintDiagnostics.Stage.REJECTED)
      if(!grant.hints.empty&&response.hintsRejected&&!response.rosterRejected){
       // Clear the known-rejected request and durably suppress vocabulary in the same
       // transaction. A crash before commit still queries the original request only.
       store.runInTransaction{
        check(store.speech().job(job.id)==job&&job.generation==generation()&&store.maintenance().value(noHintsKey)==null)
        store.maintenance().put(LocalMeta(noHintsKey,"1"))
        save(beforeSubmission)
        usage(beforeSubmission,"REJECTED_NO_BILLING_ASSERTION",0.0)
       }
       job=beforeSubmission
       grant=VocabularyDispatch.none
       observe(HintDiagnostics.Stage.WITHOUT_HINTS)
       continue
      }
      val rejectedRoster=submissionRoster.isNotEmpty()&&response.rosterRejected&&!response.hintsRejected
      val reserve=if(rejectedRoster)FileObjectPolicy.reserve(job,response,uploaded,System.currentTimeMillis())else null
      val rejected=job.copy(state=if(reserve!=null)"FINISHED_WITH_ERROR"else "CLEANUP_PENDING",
       cleanupState=if(reserve!=null)FileObjectPolicy.HELD else "PENDING",requestId=null,
       errorCode=if(rejectedRoster)"FILE_ROSTER_REJECTED_${response.code}" else "FILE_SUBMIT_HTTP_${response.http}_${response.code}")
      store.runInTransaction{
       check(store.speech().job(job.id)==job&&job.generation==generation())
       if(reserve!=null)store.maintenance().put(LocalMeta(numberedKey,reserve))
       save(rejected);usage(rejected,"REJECTED_NO_BILLING_ASSERTION")
      }
      if(reserve!=null)return Outcome.ADVANCED
      job=rejected
      cleanup(job,objects);return Outcome.ADVANCED
     }
     SubmissionOutcome.UNKNOWN->{observe(HintDiagnostics.Stage.UNKNOWN);save(job.copy(state="UNKNOWN_SUBMISSION",errorCode="FILE_SUBMIT_RESULT_UNKNOWN"));return Outcome.RETRY}
    }
    }
   }
   // Surviving SUBMITTING always queries the old request; no new paid submission.
   if(job.state in setOf("RUNNING","UNKNOWN_SUBMISSION","SUBMITTING")){
    val requestId=job.requestId?:throw ProviderFailure("REQUEST_ID_MISSING")
    val response=FileRecognition(cfg.optString("speech_api_key")).query(requestId,configurationPermit,readTranscript=job.kind=="BACKFILL_ASR")
    if(job.generation!=generation())throw ProviderFailure("GENERATION_STALE")
    if(response.http in setOf(408,429)||response.http in 500..599){
     save(job.copy(state=SubmissionPolicy.pauseFile(job.state),errorCode="FILE_QUERY_HTTP_${response.http}"))
     return Outcome.RETRY
    }
    when(response.code){
     "20000001","20000002"->{
      store.runInTransaction {
       check(store.speech().job(job.id)==job&&generation()==job.generation)
       save(job.copy(state="RUNNING",errorCode=null))
       store.maintenance().put(LocalMeta("asr-poll:"+job.id,response.code))
      }
      return Outcome.POLL
     }
     "20000000","20000003"->{
      val result=if(job.kind=="BACKFILL_ASR"&&response.code=="20000000")resultData(response.body) else null
      val clip=SampleRange(job.startSample,job.endSample)
      val incoming=result?.let{resultTurns(job,it,clip)}.orEmpty()
      val imported=result!=null&&store.recordings().find(job.recordingId)?.endReason==AudioImportRepository.IMPORTED
      val submittedRoster=if(imported)VoiceIdentity.parse(job.voiceRoster) else emptyList()
      val resultVoicePermit=if(submittedRoster.isEmpty())null else FileVoiceScope.shared.permit()?:return Outcome.RETRY
      val finished=job.copy(state=if(result!=null)"RESULT_SAVED"else "CLEANUP_PENDING",errorCode=null)
      store.runInTransaction{
       OperationGate.assertAvailable()
       check(job.generation==generation()&&store.speech().job(job.id)==job)
       if(result!=null){
        val roster=if(imported&&VoiceBackfillPlanner.importMatchingAllowed(applicationContext,store,job.recordingId,job.generation))submittedRoster else emptyList()
        applyTranscript(job,clip,incoming,roster,imported)
       }
       OperationGate.assertAvailable()
       FileProviderConfiguration.requireCurrent(configurationPermit)
       if(resultVoicePermit!=null)check(FileVoiceScope.shared.allows(resultVoicePermit))
       usage(job,"COMPLETED_ESTIMATE")
       save(finished)
      }
      job=finished
      job=resumeSavedResult(job)
      cleanup(job,objects)
      return Outcome.ADVANCED
     }
     else->{save(job.copy(state=if(response.http in setOf(401,403))"WAITING_AUTH" else "NEEDS_REVIEW",errorCode="FILE_QUERY_HTTP_${response.http}_${response.code}"));return Outcome.ADVANCED}
    }
   }
   Outcome.ADVANCED
  }catch(error:ProviderFailure){
   if(error.code==FileJobResume.FOREGROUND_ACTIVE)return Outcome.FOREGROUND
   if(error.code=="BACKGROUND_WORK_STOPPED")return Outcome.RETRY
   if(error.code==FileJobResume.PROVIDER_CONFIGURATION_CHANGED)return Outcome.RETRY
   job=store.speech().job(job.id)?:job
   if(error.code in FileJobResume.PHONE_BLOCKS){
    if(job.requestId!=null||job.attempts!=0)return Outcome.RETRY
    save(FileJobResume.phoneWait(job,error.code))
    return Outcome.ADVANCED
   }
   if(error.code in FileJobResume.LOCAL_AUDIO_FAILURES&&job.requestId==null){
    val cached=clipPath(job)
    cached.delete()
    File(cached.parentFile,cached.name+".part").delete()
    save(FileJobResume.localAudioUnavailable(job,error.code))
    return Outcome.ADVANCED
   }
   if(error.code==FileJobResume.PERMISSION_CHANGED||error.code==CloudNetwork.CANCELLED_BEFORE_EXECUTE||
    (job.kind=="BACKFILL_ASR"&&job.requestId==null&&error.code==FileJobResume.AUTOMATIC_VOICE_OFF)){
    if(job.requestId!=null||job.state !in setOf("QUEUED","PREPARING","UPLOADING","WAITING_STORAGE"))return Outcome.RETRY
    save(FileJobResume.pauseBeforeDispatch(job))
    return Outcome.ADVANCED
   }
   if(OperationGate.busy||error.code=="MAINTENANCE_IN_PROGRESS"){save(job.copy(state=SubmissionPolicy.pauseFile(job.state),errorCode=if(job.state=="CLEANUP_PENDING")job.errorCode else "PAUSED_FOR_BACKUP"));return Outcome.RETRY}
   val state=when{
    job.state in setOf("RESULT_SAVED","CLEANUP_PENDING")->job.state
    job.state=="SUBMITTING"||error.uncertain->"UNKNOWN_SUBMISSION"
    error.code=="FILE_QUERY_RESULT_UNKNOWN"&&job.requestId!=null->"UNKNOWN_SUBMISSION"
    error.code.startsWith("TOS_")->"WAITING_STORAGE"
    error.code=="GENERATION_STALE"->if(job.requestId!=null||job.attempts!=0)"NEEDS_REVIEW" else if(job.objectKey==null)"CANCELLED" else "CLEANUP_PENDING"
    else->"NEEDS_REVIEW"
   }
   save(job.copy(state=state,errorCode=if(state=="CLEANUP_PENDING"&&job.state=="CLEANUP_PENDING")job.errorCode else error.code))
   if(state in setOf("RESULT_SAVED","CLEANUP_PENDING","UNKNOWN_SUBMISSION"))Outcome.RETRY else Outcome.ADVANCED
  }catch(failure:Exception){
   job=store.speech().job(job.id)?:job
   val state=SubmissionPolicy.pauseFile(job.state)
   val error=if(state=="CLEANUP_PENDING")job.errorCode else when(failure){
    is java.net.SocketTimeoutException -> "TIMEOUT_"+job.state
    is java.net.UnknownHostException -> "DNS_"+job.state
    is java.net.SocketException -> "SOCKET_"+job.state
    is java.io.IOException -> "IO_"+job.state
    is org.json.JSONException -> "INVALID_RESPONSE_"+job.state
    else -> "PROCESSING_"+job.state
   }
   save(job.copy(state=state,errorCode=error));Outcome.RETRY
  }finally{importVoice?.close()}
 }
 private fun save(job:CloudJob){
  store.speech().updateJob(job)
  if(job.state!="RUNNING") store.maintenance().remove("asr-poll:"+job.id)
 }
 private fun usage(job:CloudJob,status:String,quantity:Double=(job.endSample-job.startSample)/16000.0){store.speech().usage(CloudUsage("file:${job.id}","volc_asr",if(job.kind=="IDENTITY_BACKFILL")"file_identity_audio"else "file_audio",quantity,"submitted_audio_seconds_estimate",status))}
 private fun cleanup(job:CloudJob,objects:TemporaryObjects){
  check(job.state=="CLEANUP_PENDING"||job.state=="RESULT_SAVED")
  val key=FileObjectPolicy.key(job)
  val verified=job.cleanupState=="VERIFIED"&&job.objectKey==null
  val permitted=store.runInTransaction<Boolean>{
   if(store.speech().job(job.id)!=job)return@runInTransaction false
   val completed=job.requestId!=null&&job.id in store.speech().returnedImportJobs(job.recordingId,job.generation)
   if(!verified&&(!FileObjectPolicy.retireOnDeletion(job,completed)||job.cleanupState!="PENDING"||!owned(job))){
    save(job.copy(state="CLEANUP_REVIEW",errorCode="FILE_OBJECT_OWNERSHIP_UNCONFIRMED"))
    return@runInTransaction false
   }
   true
  }
  if(!permitted)return
  val cleared=FileObjectPolicy.release(job,objects)
  clipPath(job).delete()
  store.runInTransaction{
   check(store.speech().job(job.id)==job)
   val next=if(job.state=="RESULT_SAVED")cleared else FileJobResume.afterVerifiedCleanup(cleared)
   if(FileObjectPolicy.numbered(store.maintenance().value(key)))store.maintenance().put(LocalMeta(key,"1"))
   else store.maintenance().remove(key)
   save(next)
  }
 }
 private fun clipPath(job:CloudJob)=File(applicationContext.cacheDir,"cloud-clips/${TosSigning.hash(job.id.toByteArray())}.wav")
 private fun clip(recording:Recording,job:CloudJob):File {
  val file=File(recording.path)
  val privateSource=try{
   val root=File(applicationContext.filesDir,"audio").canonicalFile.toPath()
   !Files.isSymbolicLink(file.toPath())&&file.canonicalFile.toPath().startsWith(root)
  }catch(_:IOException){throw ProviderFailure("AUDIO_READ_FAILED")}
  if(!privateSource)throw ProviderFailure("AUDIO_OUTSIDE_PRIVATE_ROOT")
  if(!file.isFile)throw ProviderFailure("AUDIO_NOT_FOUND")
  if(job.startSample<0||job.endSample<=job.startSample||job.endSample>recording.samples)throw ProviderFailure("INVALID_AUDIO_RANGE")
  val destination=clipPath(job)
  val excerpt=try{WaveExcerpt(file,job.startSample,job.endSample,recording.samples)}
   catch(_:IllegalArgumentException){throw ProviderFailure("CANONICAL_WAV_REQUIRED")}
   catch(_:EOFException){throw ProviderFailure("CANONICAL_WAV_REQUIRED")}
   catch(_:IOException){throw ProviderFailure("AUDIO_READ_FAILED")}
  try{
   excerpt.use{it.writeTo(destination)}
  }catch(_:IllegalArgumentException){throw ProviderFailure("CANONICAL_WAV_REQUIRED")}
  catch(error:WaveReadFailure){throw ProviderFailure(if(error.cause is EOFException)"CANONICAL_WAV_REQUIRED" else "AUDIO_READ_FAILED")}
  catch(_:IOException){throw ProviderFailure("AUDIO_CLIP_CACHE_UNAVAILABLE")}
  return destination
 }
 private fun resultData(body:JSONObject):JSONObject {
  val raw=body.opt("result");val data=if(raw is org.json.JSONArray)raw.optJSONObject(0)else raw as? JSONObject
  return data?:throw ProviderFailure("FILE_RESULT_SHAPE_INVALID")
 }
 private fun importParticipants(recording:String):Set<String>{
  val raw=store.maintenance().value(cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy.importKey(recording))
  val ids=raw?.let{JSONObject(it).optJSONArray("participants")}
  return if(ids!=null)(0 until ids.length()).mapTo(mutableSetOf()){ids.getString(it)}
   else cn.anran.aiassistant.direct.identity.SessionParticipants.selected(applicationContext,emptySet())
 }
 private fun readImportSnapshot(recordingId:String):JSONObject? {
  val raw=store.maintenance().value(cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy.importKey(recordingId))
  return try{raw?.let{JSONObject(it)}}catch(_:org.json.JSONException){null}
 }

 private fun resultTurns(job:CloudJob,data:JSONObject,clip:SampleRange):List<Utterance>{
  val epoch="backfill:"+job.id
  val items=data.optJSONArray("utterances")
  val incoming=buildList{
   var previousStart=clip.start
   if(items!=null)for(i in 0 until items.length()){
    val item=items.optJSONObject(i)?:continue
    val text=(item.opt("text") as? String)?.takeIf{it.isNotBlank()}?:continue
    val range=FileBackfillEvidence.timeRange(clip,item.opt("start_time"),item.opt("end_time"))
    val start=range?.start?:previousStart
    previousStart=start
    add(Utterance(epoch+":"+i.toString().padStart(8,'0'),job.recordingId,epoch,start,range?.end?:start,text,
     sourceSpeaker=RealtimeTranscriptParser.speakerLabel(item),final=true))
   }
  }
  return incoming.ifEmpty{
   val text=(data.opt("text") as? String)?.takeIf{it.isNotBlank()}?:return@ifEmpty emptyList()
   listOf(Utterance(epoch+":whole",job.recordingId,epoch,clip.start,clip.start,text,final=true))
  }
 }
 private fun applyTranscript(job:CloudJob,clip:SampleRange,incoming:List<Utterance>,roster:List<VoiceReference>,imported:Boolean){
  check(store.inTransaction())
  val dao=store.speech()
  val settled=if(imported)emptyList() else dao.recording(job.recordingId).filter {
   !it.hidden&&(it.final||it.overrideText!=null)
  }
  val occupied=settled.filter{TranscriptReducer.hasAudioAnchor(it)}.map{SampleRange(it.startSample,it.endSample)}
  val unlocated=settled.any{!TranscriptReducer.hasAudioAnchor(it)&&it.startSample in clip.start..clip.end}
  val inserted=mutableListOf<Utterance>()
  for(source in incoming){
   if(dao.row(source.id)!=null)continue
   if(!imported){
    val range=if(TranscriptReducer.hasAudioAnchor(source))SampleRange(source.startSample,source.endSample) else clip
    if(unlocated||occupied.any{it.start<range.end&&range.start<it.end})continue
   }
   val row=if(imported)source else source.copy(sourceSpeaker=null)
   dao.put(row)
   dao.revision(TranscriptRevision(utteranceId=row.id,revision=row.revision,text=row.rawText,actor="CLOUD_ASR"))
   inserted+=row
  }
  if(inserted.isNotEmpty()){
   if(imported)VoiceIdentity.applyProviderLabels(applicationContext,store,inserted,roster,job.generation,"CLOUD_FILE")
   store.business().invalidateAutomaticTitle(job.recordingId)
   cn.anran.aiassistant.direct.project.invalidateProjectSources(store,job.recordingId,job.generation)
   store.business().reconcileCandidates(job.recordingId)
   store.business().reconcileTasks(job.recordingId)
  }
 }
 private fun resumeSavedResult(job:CloudJob):CloudJob{
  if(job.state!="RESULT_SAVED")return job
  try{return scheduleSavedResult(job)}
  catch(failure:Exception){
   // A broken local reminder or summary must not keep the WAV online. Retain the
   // RESULT_SAVED checkpoint so the local work can continue without another ASR call.
   if(job.cleanupState=="PENDING"&&!OperationGate.busy)runCatching{
    val permit=checkNotNull(FileProviderConfiguration.dispatch.permit())
    val cfg=ProviderVault(applicationContext).read()
    FileProviderConfiguration.requireCurrent(permit)
    if(job.configId==TemporaryObjects.configId(cfg))cleanup(job,TemporaryObjects(cfg,
     prefs.getBoolean("tos_scope_acknowledged",false)||cfg.optBoolean("tos_scope_acknowledged",false),applicationContext))
   }
   throw failure
  }
 }
 private fun scheduleSavedResult(job:CloudJob):CloudJob{
  OperationGate.assertAvailable()
  val current=job.generation==generation()
  val recording=if(current)store.recordings().find(job.recordingId)else null
  if(current){
   val epoch="backfill:${job.id}"
   val rows=store.speech().epoch(epoch).filter{it.final&&!it.hidden&&it.id!="$epoch:aggregate"&&!TranscriptReducer.isFileWordRecovery(it)}
    .sortedWith(compareBy<Utterance>{it.startSample}.thenBy{it.id})
   LocalReminders.processFileHistory(applicationContext,rows,job.generation)
   StrategyAnalysis.get(applicationContext).invalidateHeld(job.recordingId)
   PersonContextRepository.changed(applicationContext)
   val logical=recording?.let{it.logicalId.ifBlank{it.id}}
   if(logical!=null)runCatching{cn.anran.aiassistant.direct.summary.TopicWorker.schedule(applicationContext,logical,job.generation,
    fromCapture=recording?.endReason!=AudioImportRepository.IMPORTED)}
   if(logical!=null)cn.anran.aiassistant.direct.summary.LogicalSummaries.refreshAfterFileResult(applicationContext,logical,job.generation,job.id)
  }
  OperationGate.assertAvailable()
  val saved=job.copy(state="CLEANUP_PENDING",errorCode=if(current)null else "GENERATION_STALE")
  // Local scheduling survives a restart independently of the temporary cloud audio cleanup.
  save(saved)
  if(current&&job.kind=="BACKFILL_ASR")runCatching{
   store.recordings().find(job.recordingId)?.let{
    cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(applicationContext,it.logicalId.ifBlank{it.id},job.generation)
   }
  }
  return saved
 }
}
