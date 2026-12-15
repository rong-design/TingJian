package cn.anran.aiassistant.direct.cloud

import android.content.Context
import cn.anran.aiassistant.direct.maintenance.OperationGate
import androidx.work.*
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.VoiceSuggestions
import cn.anran.aiassistant.direct.identity.LiveEnrollmentClips
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.TimeUnit

object VoiceJobs {
 fun scheduleCleanup(context:Context){schedule(context)}
 fun wake(context:Context){val request=OneTimeWorkRequestBuilder<VoiceWakeWorker>().setInitialDelay(60,TimeUnit.SECONDS).build();WorkManager.getInstance(context).enqueueUniqueWork("direct-voice-wakeup",ExistingWorkPolicy.REPLACE,request)}
 fun schedule(context:Context){val request=OneTimeWorkRequestBuilder<VoiceJobWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL,15,TimeUnit.SECONDS).build();WorkManager.getInstance(context).enqueueUniqueWork("direct-voice-jobs",ExistingWorkPolicy.APPEND_OR_REPLACE,request)}
 fun retryWaiting(context:Context){LocalStore.writes.execute{
  val store=LocalStore.get(context);val dao=store.voices()
  store.runInTransaction{
   for(person in dao.allPeople())for(sample in dao.personSamples(person.id)){
    if(sample.state !in setOf("WAITING_CONFIG","WAITING_STORAGE","WAITING_AUTH"))continue
    val detached=FileProviderConfiguration.detachedRegistrationState(sample,VoiceIdentity.matchingDisabledAfterDeletion(store,sample))
    val resumed=if(detached!=null){
     store.maintenance().remove(FileProviderConfiguration.voiceWaitKey(sample))
     sample.copy(state=detached,error=null,nextAttemptAt=0)
    }else if(sample.state=="WAITING_CONFIG"){
     val key=FileProviderConfiguration.voiceWaitKey(sample)
     FileProviderConfiguration.afterVoiceConfigurationWait(sample,store.maintenance().value(key))
      .also{store.maintenance().remove(key)}
    }else sample.copy(state=when{
     sample.providerId!=null->"VERIFYING"
     sample.submitAt!=null->"SUBMITTING"
     sample.reviewedAt!=null->"QUEUED"
     else->"LOCAL_REVIEW"
    },error=null,nextAttemptAt=0)
    if(resumed.state=="QUEUED")sample.groupId?.let(dao::group)?.takeIf{it.state=="REJECTED"}
     ?.let{dao.update(it.copy(state="NEW",error=null))}
    dao.update(resumed)
   }
  }
  schedule(context)
 }}
 fun replaceUnknownGroup(context:Context,sampleId:String){val dao=LocalStore.get(context).voices();val sample=dao.sample(sampleId)?:return;require(sample.state=="WAITING_GROUP");sample.groupId?.let{dao.group(it)?.let{group->dao.update(group.copy(state="UNKNOWN_REPLACED_BY_USER"))}};dao.update(sample.copy(groupId=null,state="QUEUED",error=null));schedule(context)}
}

class VoiceJobWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){
 private val store=LocalStore.get(context);private val dao=store.voices();private val prefs=context.getSharedPreferences("settings",0)
 private fun save(sample:VoiceSample,beforeDispatch:Boolean=false){store.runInTransaction{
  val fresh=dao.sample(sample.id)?:return@runInTransaction
  val deletion=fresh.deleteRequestedAt?:sample.deleteRequestedAt
  if(deletion!=null||sample.state=="DELETED")cn.anran.aiassistant.direct.identity.RegisteredVoiceTemplates.remove(store,fresh)
  if(deletion!=null||sample.state=="DELETED")LiveEnrollmentClips.remove(store,fresh)
  else if(releaseEnrollmentAudio(sample,beforeDispatch))LiveEnrollmentClips.releaseAudio(store,fresh)
  dao.update(sample.copy(deleteRequestedAt=deletion,providerDeleteState=if(fresh.deleteRequestedAt!=null&&sample.providerDeleteState=="NOT_REQUESTED")fresh.providerDeleteState else sample.providerDeleteState))
 }}
 private fun allowed(sample:VoiceSample):Boolean{val person=dao.person(sample.personId)?:return false;return VoiceSuggestions.sampleSourceCurrent(applicationContext,sample)&&sample.deleteRequestedAt==null&&sample.generation==prefs.getLong("generation",0)&&!person.deleted&&person.revokedAt==null&&person.consentAt==sample.consentAt&&person.consentVersion==sample.consentVersion}
 private fun requireRegistrationPermission(sampleId:String){
  if(isStopped)throw ProviderFailure("BACKGROUND_WORK_STOPPED")
  val fresh=dao.sample(sampleId)?:throw ProviderFailure("VOICE_SAMPLE_NOT_AUTHORIZED")
  if(fresh.reviewedAt==null||!allowed(fresh))throw ProviderFailure("VOICE_SAMPLE_NOT_AUTHORIZED")
  if(fresh.submitAt==null&&fresh.providerId==null){
   if(!VoiceSuggestions.playbackApprovalAllowed(store,fresh))throw ProviderFailure("VOICE_ASSISTANT_PLAYBACK")
   if(!VoiceSuggestions.acousticApprovalAllowed(store,fresh))throw ProviderFailure("VOICE_LOCAL_OVERLAP")
  }
  if(!prefs.getBoolean("cloud_storage",false))throw ProviderFailure("TOS_UPLOAD_NOT_AUTHORIZED")
 }
 private fun deferred():Result{VoiceJobs.wake(applicationContext);return Result.success()}
 private fun next():Result{if(dao.next(System.currentTimeMillis())!=null)VoiceJobs.schedule(applicationContext)else if(dao.pending()>0)VoiceJobs.wake(applicationContext);return Result.success()}
 private fun waitForOriginalConfiguration(sample:VoiceSample,reason:String,permit:Long):Result{
  val key=FileProviderConfiguration.voiceWaitKey(sample)
  val marker=FileProviderConfiguration.voiceWaitMarker(sample)
  store.runInTransaction{
   save(sample.copy(state="WAITING_CONFIG",error=reason))
   store.maintenance().put(LocalMeta(key,marker))
  }
  if(FileProviderConfiguration.dispatch.allows(permit))return next()
  store.runInTransaction{
   val fresh=dao.sample(sample.id)
   if(fresh?.state=="WAITING_CONFIG"&&fresh.error==reason&&store.maintenance().value(key)==marker){
    dao.update(fresh.copy(state=sample.state,error=sample.error))
    store.maintenance().remove(key)
   }
  }
  return Result.retry()
 }
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  if(isStopped)return@withContext Result.retry()
  if(cn.anran.aiassistant.direct.maintenance.MaintenanceLedger.pending(applicationContext))return@withContext Result.retry()
  if(!OperationGate.enter())return@withContext Result.retry()
  try{
  dao.releaseSealed(prefs.getLong("generation",0))
  var sample=dao.next(System.currentTimeMillis())?:return@withContext if(dao.pending()>0)deferred()else Result.success()
  try{
   val configurationPermit=FileProviderConfiguration.dispatch.permit()?:return@withContext Result.retry()
   val cfg=ProviderVault(applicationContext).read();val voiceConfig=VoiceIdentity.configId(cfg);val objectConfig=TemporaryObjects.configId(cfg)
   FileProviderConfiguration.requireCurrent(configurationPermit)
   if(sample.voiceConfigId!=null&&sample.voiceConfigId!=voiceConfig){
    val released=FileProviderConfiguration.releaseUnsentVoiceConfiguration(sample,sample.groupId?.let(dao::group))
     ?:return@withContext waitForOriginalConfiguration(sample,"VOICE_ACCOUNT_CHANGED",configurationPermit)
    save(released);sample=released
   }
   val registrationPermit=FileVoiceScope.shared.permit()
   val api=VoiceManagement(cfg.optString("speech_api_key"),configurationPermit,registrationPermit){action,outcome->store.speech().usage(CloudUsage("voice-api:"+UUID.randomUUID(),"volc_voiceprint",action,1.0,"provider_api_request_count",outcome))};val objects=TemporaryObjects(cfg,prefs.getBoolean("tos_scope_acknowledged",false)||cfg.optBoolean("tos_scope_acknowledged",false))
   if(!allowed(sample)&&sample.deleteRequestedAt==null){sample=sample.copy(deleteRequestedAt=System.currentTimeMillis());save(sample)}
   val detached=FileProviderConfiguration.detachedRegistrationState(sample,VoiceIdentity.matchingDisabledAfterDeletion(store,sample))
   if(detached!=null){
    // A detached registration can only retry temporary-object cleanup; original audio no longer exists.
    if(sample.state!=detached){sample=sample.copy(state=detached,error=null);save(sample)}
    if(sample.cleanupState=="PENDING")clean(sample,objects,objectConfig)
    return@withContext next()
   }
   if(sample.state=="UNKNOWN_REVIEW_REQUIRED"){
    return@withContext next()
   }
   if(sample.deleteRequestedAt!=null){
    if(sample.submitAt!=null&&sample.providerId==null)sample=reconcile(sample,api)
    if(sample.state=="UNKNOWN_REVIEW_REQUIRED"){save(sample);return@withContext next()}
    val candidates=JSONArray(sample.providerCandidates)
    if(candidates.length()>1){
     val group=sample.groupId?.let{dao.group(it)?.providerId}?:throw ProviderFailure("VOICE_GROUP_MISSING")
     val expected=(0 until candidates.length()).associate{candidates.getString(it) to sample.alias}
     for(voice in api.get(expected,group))api.softDelete(voice.id)
     if(api.get(expected,group).isNotEmpty())throw ProviderFailure("VOICE_MULTIPLE_DELETE_UNCONFIRMED")
     sample=sample.copy(state="DELETED",providerDeleteState="VERIFIED_NOT_LISTED",error=null)
     save(sample);clean(sample,objects,objectConfig);return@withContext next()
    }
    if(sample.providerId!=null){
     val group=sample.groupId?.let{dao.group(it)?.providerId}?:throw ProviderFailure("VOICE_GROUP_MISSING")
     val present=api.get(mapOf(sample.providerId!! to sample.alias),group)
     if(present.isNotEmpty()){
      sample=sample.copy(state="DELETING",providerDeleteState="SUBMITTING");save(sample)
      try{api.softDelete(sample.providerId!!)}catch(error:ProviderFailure){if(error.code!="VOICE_BUSINESS_176")throw error}
      sample=sample.copy(providerDeleteState="ACKNOWLEDGED_SOFT_DELETE");save(sample)
     }
     if(api.get(mapOf(sample.providerId!! to sample.alias),group).isNotEmpty()){save(sample.copy(error="VOICE_DELETE_NOT_YET_ABSENT",nextAttemptAt=System.currentTimeMillis()+60000));return@withContext next()}
     sample=sample.copy(state="DELETED",providerDeleteState="VERIFIED_NOT_LISTED",error=null)
    }else if(sample.submitAt!=null){
     save(sample.copy(state="UNKNOWN_SUBMISSION",error="REVOKED_REGISTRATION_RESULT_UNCONFIRMED",nextAttemptAt=System.currentTimeMillis()+60000));return@withContext next()
    }else sample=sample.copy(state="DELETED",providerDeleteState="NO_PROVIDER_ID_CREATED")
    save(sample);clean(sample,objects,objectConfig);File(applicationContext.cacheDir,"voice-clips/${sample.id}.wav").delete();return@withContext next()
   }
   if(sample.cleanupState=="PENDING"&&voiceCleanupAllowed(sample)){
    clean(sample,objects,objectConfig)
    return@withContext next()
   }
   if(sample.state in setOf("SUBMITTING","UNKNOWN_SUBMISSION")){sample=reconcile(sample,api);save(sample);if(sample.state in setOf("UNKNOWN_SUBMISSION","UNKNOWN_REVIEW_REQUIRED"))return@withContext next()}
   if(sample.state=="VERIFYING"){
    val group=sample.groupId?.let{dao.group(it)?.providerId}?:throw ProviderFailure("VOICE_GROUP_MISSING")
    sample=verifyVoiceRegistration(sample,group,api,System.currentTimeMillis())
    if(sample.state!="READY"){save(sample);return@withContext next()}
    val registered=store.runInTransaction<Boolean>{
     val latest=dao.sample(sample.id)?:return@runInTransaction false
     val current=allowed(latest)
     save(if(current)sample else sample.copy(deleteRequestedAt=latest.deleteRequestedAt?:System.currentTimeMillis()))
     usage(sample,"REGISTER_VERIFIED")
     current
    }
    if(registered)runCatching{cn.anran.aiassistant.direct.identity.LiveSampleParticipants.ready(applicationContext,sample)}
    clean(sample,objects,objectConfig);return@withContext next()
   }
   if(sample.state in setOf("QUEUED","PREPARING","UPLOADING")){
    if(registrationPermit==null)return@withContext Result.retry()
    if(!FileProviderConfiguration.stagedVoiceObjectMatches(sample,objectConfig)){
     return@withContext waitForOriginalConfiguration(sample,"TOS_ORIGINAL_CONFIG_REQUIRED_FOR_CLEANUP",configurationPermit)
    }
    if(!prefs.getBoolean("cloud_storage",false)){save(sample.copy(state="WAITING_STORAGE",error="TEMPORARY_UPLOAD_NOT_AUTHORIZED"));return@withContext next()}
    val capture=CaptureStatus.state.value
    if(deferSampleUpload(capture,sample.recordingId,
      capture.mode=="ACTIVE" && store.recordings().find(sample.recordingId)?.endedAt!=null,
      capture.mode=="ACTIVE" && LiveEnrollmentClips.has(store,sample))){
     save(sample.copy(nextAttemptAt=System.currentTimeMillis()+60000))
     return@withContext next()
    }
    requireRegistrationPermission(sample.id)
    sample=sample.copy(state="PREPARING",voiceConfigId=voiceConfig);save(sample)
    val group=ensureGroup(sample,api,voiceConfig,VoiceIdentity.groupCapacity(cfg));sample=dao.sample(sample.id)!!.copy(groupId=group.id)
    val file=VoiceIdentity.clip(applicationContext,sample)
    val key=sample.objectKey?:"ai-assistant-direct/voice/${sample.generation}/${sample.id}.wav"
    val prepared=sample
    try{objects.upload(key,file,registrationPermit,configurationPermit=configurationPermit,
     stagePut={sample=prepared.copy(state="UPLOADING",objectKey=key,objectConfigId=objectConfig,cleanupState="PENDING");save(sample)},
     rollbackUnsentPut={save(prepared);sample=prepared}){requireRegistrationPermission(sample.id)}}finally{file.delete()}
    val host=cfg.optString("tos_bucket",cfg.optString("reference_bucket"))+".tos-"+cfg.optString("tos_region")+".volces.com"
    val staged=sample
    val id=try{api.register(objects.downloadUrl(key),sample.alias,group.providerId!!,host){
     store.runInTransaction{
      requireRegistrationPermission(sample.id)
      sample=sample.copy(state="SUBMITTING",submitAt=System.currentTimeMillis())
      save(sample,beforeDispatch=true);usage(sample,"REGISTER_SUBMITTED_UNKNOWN")
     }
    }}catch(error:ProviderFailure){
     if(error.code in setOf(FileJobResume.PROVIDER_CONFIGURATION_CHANGED,FileJobResume.PERMISSION_CHANGED)&&sample!==staged){
      store.runInTransaction{save(staged);usage(staged,"NOT_SUBMITTED",0.0)}
      sample=staged
     }
     throw error
    }
    sample=sample.copy(providerId=id,state="VERIFYING",error=null);save(sample);return@withContext next()
   }
   next()
  }catch(error:ProviderFailure){
   if(error.code in setOf("BACKGROUND_WORK_STOPPED",FileJobResume.PROVIDER_CONFIGURATION_CHANGED,FileJobResume.PERMISSION_CHANGED))return@withContext Result.retry()
   sample=dao.sample(sample.id)?:sample
   if(OperationGate.busy||error.code=="MAINTENANCE_IN_PROGRESS"){val paused=if(error.code=="VOICE_GROUP_RESULT_UNKNOWN")"WAITING_GROUP"else SubmissionPolicy.pauseVoice(sample.state,sample.submitAt!=null,sample.providerId!=null);save(sample.copy(state=paused,error=if(paused=="WAITING_GROUP")error.code else "PAUSED_FOR_BACKUP",nextAttemptAt=System.currentTimeMillis()+1000));return@withContext Result.retry()}
   val state=when{
    error.code in setOf("VOICE_HTTP_401","VOICE_HTTP_403","VOICE_BUSINESS_1002")->"WAITING_AUTH"
    error.code=="VOICE_GROUP_MISSING"->"UNKNOWN_REVIEW_REQUIRED"
    sample.deleteRequestedAt!=null->sample.state
    sample.cleanupState=="PENDING"&&sample.state in setOf("READY","DELETED","REJECTED","NEEDS_REVIEW","SOURCE_DELETED_DISABLED")->sample.state
    error.code=="VOICE_RESULT_UNKNOWN"||error.code in setOf("VOICE_HTTP_408","VOICE_HTTP_429","TOS_PUT_HTTP_408","TOS_PUT_HTTP_429")||
     error.code.startsWith("VOICE_HTTP_5")||error.code.startsWith("TOS_PUT_HTTP_5")->voiceTransportRetryState(sample)
    (sample.submitAt!=null&&sample.providerId==null)||error.uncertain->"UNKNOWN_SUBMISSION"
    error.code=="VOICE_GROUP_RESULT_UNKNOWN"->"WAITING_GROUP"
    error.code=="VOICE_SAMPLE_NOT_AUTHORIZED"->"CANCELLED_BEFORE_SUBMIT"
    error.code in setOf("VOICE_LOCAL_OVERLAP","VOICE_ASSISTANT_PLAYBACK")->"QUALITY_REJECTED"
    error.code.startsWith("VOICE_HTTP_401")||error.code.startsWith("VOICE_HTTP_403")||error.code=="VOICE_BUSINESS_1002"->"WAITING_AUTH"
    error.code.startsWith("TOS_")->"WAITING_STORAGE"
    else->"NEEDS_REVIEW"
   }
   save(sample.copy(state=state,error=error.code,nextAttemptAt=System.currentTimeMillis()+60000));next()
  }catch(error:CancellationException){throw error}
  catch(failure:Exception){
   sample=dao.sample(sample.id)?:sample
   if(OperationGate.busy){save(sample.copy(state=SubmissionPolicy.pauseVoice(sample.state,sample.submitAt!=null,sample.providerId!=null),error="PAUSED_FOR_BACKUP",nextAttemptAt=System.currentTimeMillis()+1000));return@withContext Result.retry()}
   val state=when{
    failure is java.io.IOException && failure !is java.io.FileNotFoundException ->voiceTransportRetryState(sample)
    sample.submitAt!=null&&sample.providerId==null->"UNKNOWN_SUBMISSION"
    else->"NEEDS_REVIEW"
   }
   save(sample.copy(state=state,error="VOICE_LOCAL_OR_NETWORK_INTERRUPTED",nextAttemptAt=System.currentTimeMillis()+60000));next()
  }
  }finally{OperationGate.leave()}
 }
 private fun ensureGroup(sample:VoiceSample,api:VoiceIdentityPort,config:String,capacity:Int):VoiceGroup{
  val assigned=sample.groupId?.let{dao.group(it)}
  // Lowering a cap must not redirect a registration whose outcome is already unknown.
  val keep=assigned?.takeIf{it.state!="READY"||sample.submitAt!=null||dao.groupSize(it.id)<=capacity}
  val candidate=keep?:dao.groups(config).firstOrNull{it.state=="READY"&&it.generation==sample.generation&&cn.anran.aiassistant.direct.identity.VoiceCapacityPolicy.mayAllocate(dao.groupSize(it.id),capacity)}?:VoiceGroup(UUID.randomUUID().toString(),"aid_"+UUID.randomUUID().toString().replace("-",""),config,sample.generation).also{dao.add(it)}
  save(sample.copy(groupId=candidate.id))
  if(candidate.state=="READY")return candidate
  if(candidate.state!="NEW")throw ProviderFailure("VOICE_GROUP_RESULT_UNKNOWN")
  requireRegistrationPermission(sample.id)
  dao.update(candidate.copy(state="CREATING"))
  try{val id=api.createGroup(candidate.alias);val ready=candidate.copy(providerId=id,state="READY");dao.update(ready);return ready}
  catch(error:ProviderFailure){
   if(error.code in setOf(FileJobResume.PROVIDER_CONFIGURATION_CHANGED,FileJobResume.PERMISSION_CHANGED)){dao.update(candidate);throw error}
   dao.update(candidate.copy(state=if(error.uncertain)"UNKNOWN"else "REJECTED",error=error.code))
   if(error.uncertain)throw ProviderFailure("VOICE_GROUP_RESULT_UNKNOWN")else throw error
  }
  catch(_:Exception){dao.update(candidate.copy(state="UNKNOWN",error="GROUP_CREATE_RESULT_UNCONFIRMED"));throw ProviderFailure("VOICE_GROUP_RESULT_UNKNOWN")}
 }
 private fun reconcile(sample:VoiceSample,api:VoiceIdentityPort):VoiceSample{
  val group=sample.groupId?.let{dao.group(it)?.providerId}?:throw ProviderFailure("VOICE_GROUP_MISSING")
  return reconcileVoiceRegistration(sample,group,api,System.currentTimeMillis())
 }
 private fun clean(sample:VoiceSample,objects:TemporaryObjects,currentConfig:String){
  val current=dao.sample(sample.id)?:return
  if(current.cleanupState!="PENDING"||!voiceCleanupAllowed(current))return
  val key=current.objectKey
  try{
   check(key=="ai-assistant-direct/voice/${current.generation}/${current.id}.wav"&&current.objectConfigId==currentConfig)
   if(!objects.deleteAndVerify(checkNotNull(key)))throw ProviderFailure("TOS_VOICE_CLEANUP_UNCONFIRMED")
   store.runInTransaction{
    val fresh=dao.sample(current.id)?:return@runInTransaction
    if(fresh.generation==current.generation&&fresh.objectKey==key&&fresh.objectConfigId==currentConfig)
     save(fresh.copy(cleanupState="VERIFIED",objectKey=null))
   }
   File(applicationContext.cacheDir,"voice-clips/${sample.id}.wav").delete()
  }catch(error:CancellationException){throw error}
  catch(_:Exception){
   // A failed DELETE must not turn an already verified registration into a new upload.
   store.runInTransaction{
    val fresh=dao.sample(current.id)?:return@runInTransaction
    if(fresh.generation==current.generation&&fresh.objectKey==key&&fresh.cleanupState=="PENDING")
     save(fresh.copy(nextAttemptAt=System.currentTimeMillis()+60000))
   }
  }
 }
 private fun usage(sample:VoiceSample,status:String,quantity:Double=1.0){store.speech().usage(CloudUsage("voice-register:${sample.id}","volc_voiceprint","registration",quantity,"logical_registration_operation",status))}
}

internal fun voiceCleanupAllowed(sample:VoiceSample)=when(sample.state){
 "READY","DELETED","REJECTED","QUALITY_REJECTED","CANCELLED_BEFORE_SUBMIT","SOURCE_DELETED_DISABLED"->true
 "NEEDS_REVIEW"->sample.submitAt==null||sample.providerId!=null
 else->false
}

/** Timer work does not hold the serial mutation queue, so user deletion is never behind a long retry delay. */
class VoiceWakeWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){override suspend fun doWork():Result{VoiceJobs.schedule(applicationContext);return Result.success()}}
