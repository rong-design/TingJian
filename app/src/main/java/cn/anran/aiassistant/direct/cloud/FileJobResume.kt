package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.capture.CaptureView
import cn.anran.aiassistant.direct.capture.ConversationActivity
import cn.anran.aiassistant.direct.data.CloudJob

internal object FileJobResume {
 const val PERMISSION_CHANGED="FILE_PROCESSING_PERMISSION_CHANGED"
 const val PROVIDER_CONFIGURATION_CHANGED="PROVIDER_CONFIGURATION_CHANGED"
 const val FOREGROUND_ACTIVE="FILE_PROCESSING_DEFERRED_FOR_REALTIME"
 const val REUPLOAD="FILE_REUPLOAD_AFTER_CLEANUP"
 val PHONE_BLOCKS=setOf("PHONE_WIFI","PHONE_PAUSED")
 const val AUTOMATIC_VOICE_OFF="AUTOMATIC_VOICE_BACKFILL_DISABLED"
 const val AUTOMATIC_VOICE_COVERED="AUTOMATIC_VOICE_ALREADY_COVERED"
 const val ASSISTANT_PLAYBACK="FILE_IDENTITY_OVERLAPS_ASSISTANT_PLAYBACK"
 const val NO_IDENTITY_ROSTER="NO_ELIGIBLE_VOICE_ROSTER"
 val LOCAL_AUDIO_FAILURES=setOf("AUDIO_NOT_FOUND","AUDIO_OUTSIDE_PRIVATE_ROOT","INVALID_AUDIO_RANGE","CANONICAL_WAV_REQUIRED",
  "AUDIO_READ_FAILED","AUDIO_CLIP_CACHE_UNAVAILABLE","AUDIO_CONTENT_CHANGED")
 const val MAX_CLIP_SAMPLES=5L*60*16000
 // Both service limits are strict. The canonical WAV has a 44-byte header and 2 bytes per sample.
 val MAX_IMPORT_SAMPLES=minOf(5L*60*60*16000-1,(512_000_000L-45)/2)
 fun foregroundBusy(capture:CaptureView):Boolean = ConversationActivity.occupiesCloudPriority(capture)

 fun identityRootId(job:CloudJob):String?{
  if(job.kind!="IDENTITY_BACKFILL")return null
  val prefix="identity:${job.recordingId}:"
  if(!job.id.startsWith(prefix))return null
  val fingerprint=job.id.removePrefix(prefix).substringBefore(':')
  return "$prefix$fingerprint"
 }
 fun automaticIdentityKey(job:CloudJob)=identityRootId(job)?.let{"voice-auto-file:${job.generation}:$it"}

 fun canRequeueIdentity(job:CloudJob,generation:Long):Boolean =
  job.kind=="IDENTITY_BACKFILL"&&job.generation==generation&&job.requestId==null&&job.attempts==0&&
   job.errorCode in setOf(NO_IDENTITY_ROSTER,AUTOMATIC_VOICE_OFF,AUTOMATIC_VOICE_COVERED,ASSISTANT_PLAYBACK)&&(
    (job.state in setOf("CANCELLED","WAITING_AUTH")&&job.objectKey==null&&job.cleanupState=="NOT_NEEDED")||
     (job.state=="FINISHED_WITH_ERROR"&&job.cleanupState=="VERIFIED")
   )

 fun recheckDeferredAutomatic(job:CloudJob,generation:Long,stillAutomatic:Boolean,enabled:Boolean):CloudJob {
  val code=job.errorCode
  val mayResume=(!stillAutomatic&&code in setOf(AUTOMATIC_VOICE_OFF,AUTOMATIC_VOICE_COVERED))||
   (enabled&&code==AUTOMATIC_VOICE_OFF)
  return if(mayResume&&canRequeueIdentity(job,generation))
   retryKnownUnsent(job) else job
 }
 fun restoreKnownUnsentRoster(job:CloudJob,generation:Long,roster:String?) =
  if(roster!=null&&job.errorCode==NO_IDENTITY_ROSTER&&canRequeueIdentity(job,generation))
   retryKnownUnsent(job).copy(voiceRoster=roster) else job

 private fun retryKnownUnsent(job:CloudJob)=job.copy(state="QUEUED",errorCode=null,objectKey=null,configId=null,cleanupState="NOT_NEEDED")

 fun localAudioUnavailable(job:CloudJob,reason:String):CloudJob{
  require(job.requestId==null&&reason in LOCAL_AUDIO_FAILURES)
  val cleanup=job.objectKey!=null&&job.cleanupState!="VERIFIED"
  return job.copy(state=if(cleanup)"CLEANUP_PENDING" else "NEEDS_REVIEW",errorCode=reason)
 }

 fun pauseBeforeDispatch(job:CloudJob):CloudJob {
  require(job.requestId==null&&job.state in setOf("QUEUED","PREPARING","UPLOADING","WAITING_STORAGE"))
  return if(job.objectKey!=null&&job.cleanupState=="PENDING")
   job.copy(state="CLEANUP_PENDING",errorCode=PERMISSION_CHANGED)
  else queuedAfterPermissionChange(job)
 }

 fun deferAutomaticVoice(job:CloudJob,reason:String):CloudJob{
  require(job.requestId==null)
  if(job.objectKey!=null&&job.cleanupState=="PENDING")return job.copy(state="CLEANUP_PENDING",errorCode=reason)
  return if(reason==AUTOMATIC_VOICE_OFF)waitingForAutomaticVoice(job)
   else job.copy(state="CANCELLED",errorCode=reason)
 }

 fun afterVerifiedCleanup(job:CloudJob):CloudJob = when {
  job.requestId==null&&job.attempts==0&&job.errorCode==REUPLOAD->queuedAfterPermissionChange(job).copy(errorCode=null)
  job.requestId==null&&job.attempts==0&&job.errorCode=="PHONE_PAUSED"->job.copy(state="WAITING_AUTH",
    objectKey=null,configId=null,cleanupState="NOT_NEEDED")
  job.requestId==null&&job.errorCode==PERMISSION_CHANGED->queuedAfterPermissionChange(job)
  job.requestId==null&&job.errorCode==AUTOMATIC_VOICE_OFF->waitingForAutomaticVoice(job)
  else->job.copy(state=if(job.errorCode==null)"SUCCEEDED" else "FINISHED_WITH_ERROR",cleanupState="VERIFIED")
 }

 fun phoneWait(job:CloudJob,reason:String):CloudJob {
  require(reason in PHONE_BLOCKS&&job.attempts==0&&job.requestId==null)
  val remove=reason=="PHONE_PAUSED"&&job.objectKey!=null&&job.cleanupState=="PENDING"
  return job.copy(state=if(remove)"CLEANUP_PENDING" else "WAITING_AUTH",errorCode=reason)
 }

 private fun waitingForAutomaticVoice(job:CloudJob)=job.copy(state="WAITING_AUTH",objectKey=null,configId=null,
  cleanupState="NOT_NEEDED",errorCode=AUTOMATIC_VOICE_OFF)

 private fun queuedAfterPermissionChange(job:CloudJob) =
  job.copy(state="QUEUED",objectKey=null,configId=null,cleanupState="NOT_NEEDED",errorCode=PERMISSION_CHANGED)

 fun waitForOriginalConfiguration(job:CloudJob):CloudJob =
  if(job.state=="CLEANUP_PENDING")job.copy(state="WAITING_CLEANUP_CONFIG")
  else job.copy(state="WAITING_CONFIG",errorCode=PROVIDER_CONFIGURATION_CHANGED)

 fun releaseUnsentConfiguration(job:CloudJob):CloudJob? =
  job.takeIf{it.requestId==null&&it.objectKey==null&&it.attempts==0&&it.cleanupState=="NOT_NEEDED"&&
   it.state in setOf("QUEUED","PREPARING","UPLOADING")}?.copy(configId=null)

 fun afterConfigurationRetry(job:CloudJob):CloudJob = when {
  job.state=="WAITING_CLEANUP_CONFIG" -> job.copy(state="CLEANUP_PENDING")
  job.requestId!=null -> job.copy(state="UNKNOWN_SUBMISSION",errorCode=null)
  job.attempts!=0 -> job.copy(state="NEEDS_REVIEW",errorCode=job.errorCode?:"FILE_SUBMISSION_ID_MISSING")
  else -> job.copy(state="QUEUED",errorCode=null)
 }

 fun importIdentityQueryNeedsReview(job:CloudJob)=
  job.kind=="IDENTITY_BACKFILL"&&job.state=="NEEDS_REVIEW"&&!job.requestId.isNullOrBlank()

 fun resumeImportIdentityQuery(job:CloudJob,configurationId:String):CloudJob? =
  job.takeIf{importIdentityQueryNeedsReview(it)&&it.configId==configurationId}?.let(::afterConfigurationRetry)

 fun resumeIfOriginalConfiguration(job:CloudJob,configurationId:String):CloudJob? =
  job.takeIf{it.state in setOf("WAITING_CONFIG","WAITING_CLEANUP_CONFIG")&&it.configId==configurationId}
   ?.let(::afterConfigurationRetry)
}
