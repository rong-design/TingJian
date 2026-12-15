package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.VoiceGroup
import cn.anran.aiassistant.direct.data.VoiceSample
import org.json.JSONObject

internal object FileProviderConfiguration {
 val dispatch=FileVoiceScope(FileJobResume.PROVIDER_CONFIGURATION_CHANGED)

 @Synchronized fun update(after:JSONObject?,readCurrent:()->JSONObject?={null},persist:()->Unit){
  val before=if(after==null)null else readCurrent()
  if(before!=null&&after!=null&&sameCredentials(before,after)){
   persist()
   return
  }
  dispatch.beginChange()
  try{persist()}finally{dispatch.endChange()}
 }

 fun requireCurrent(permit:Long){
  if(!dispatch.allows(permit))throw ProviderFailure(FileJobResume.PROVIDER_CONFIGURATION_CHANGED)
 }

 fun cancelledBeforeExecute(failure:ProviderFailure,permit:Long?):Boolean =
  failure.code==CloudNetwork.CANCELLED_BEFORE_EXECUTE&&permit!=null&&!dispatch.allows(permit)

 fun stagedVoiceObjectMatches(sample:VoiceSample,configurationId:String):Boolean =
  sample.objectKey==null||sample.cleanupState!="PENDING"||sample.objectConfigId==configurationId

 fun releaseUnsentVoiceConfiguration(sample:VoiceSample,group:VoiceGroup?):VoiceSample?{
  if(sample.state !in setOf("QUEUED","PREPARING","UPLOADING")||sample.submitAt!=null||
   sample.providerId!=null||sample.objectKey!=null||sample.cleanupState!="NOT_NEEDED"||
   sample.providerCandidates!="[]"||sample.deleteRequestedAt!=null)return null
  if(sample.groupId!=null&&(group==null||group.id!=sample.groupId||group.generation!=sample.generation||
    group.voiceConfigId!=sample.voiceConfigId||group.state!="NEW"||group.providerId!=null))return null
  return sample.copy(voiceConfigId=null,groupId=null)
 }

 fun voiceWaitKey(sample:VoiceSample)="voice-config-resume:${sample.generation}:${sample.id}"
 fun voiceWaitMarker(sample:VoiceSample)="${sample.state}\n${sample.error.orEmpty()}"
 internal fun matchingWasReady(sample:VoiceSample,waitMarker:String?):Boolean = sample.state=="READY"||
  (sample.state=="WAITING_CONFIG"&&waitMarker?.substringBefore('\n')=="READY")
 internal fun detachedRegistrationState(sample:VoiceSample,matchingDisabled:Boolean):String?{
  if(sample.recordingId.isNotEmpty()||sample.providerId.isNullOrBlank()||sample.deleteRequestedAt!=null)return null
  return if(matchingDisabled)"SOURCE_DELETED_DISABLED"else "READY"
 }

 fun resumeVoiceIfOriginalConfiguration(sample:VoiceSample,voiceId:String,objectId:String,generation:Long,prior:String?=null):VoiceSample?{
  if(sample.state!="WAITING_CONFIG"||sample.generation!=generation||sample.voiceConfigId!=voiceId||
   !stagedVoiceObjectMatches(sample,objectId))return null
  return afterVoiceConfigurationWait(sample,prior)
 }

 fun afterVoiceConfigurationWait(sample:VoiceSample,prior:String?):VoiceSample{
  val savedState=prior?.substringBefore('\n')?.takeIf{it.isNotBlank()&&it!="WAITING_CONFIG"}
  if(savedState!=null)return sample.copy(state=savedState,error=prior?.substringAfter('\n',"")?.takeIf{it.isNotBlank()},nextAttemptAt=0)
  val state=when{
   sample.providerId!=null->"VERIFYING"
   sample.submitAt!=null&&sample.queryAttempts>=6->"UNKNOWN_REVIEW_REQUIRED"
   sample.submitAt!=null->"SUBMITTING"
   // Older waiting rows do not record whether an unsubmitted object was staged for upload or cleanup.
   sample.objectKey!=null&&sample.cleanupState=="PENDING"->"NEEDS_REVIEW"
   sample.reviewedAt!=null->"QUEUED"
   else->"LOCAL_REVIEW"
  }
  return sample.copy(state=state,error=null,nextAttemptAt=0)
 }

 fun sameCredentials(before:JSONObject,after:JSONObject):Boolean =
  TemporaryObjects.configId(before)==TemporaryObjects.configId(after)&&
   before.optString("tos_sk")==after.optString("tos_sk")&&
   before.optBoolean("tos_scope_acknowledged",false)==after.optBoolean("tos_scope_acknowledged",false)
}
