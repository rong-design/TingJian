package cn.anran.aiassistant.direct.maintenance

import org.json.*
import cn.anran.aiassistant.direct.cloud.ManagedVoice

data class CleanupTask(val reference:JSONObject,val state:String="PENDING",val attempts:Int=0,val authorizedAt:Long,val nextAt:Long=0,val code:String="") {
 val id:String get()=reference.getString("id")
 fun json()=JSONObject().put("reference",reference).put("state",state).put("attempts",attempts).put("authorizedAt",authorizedAt).put("nextAt",nextAt).put("code",code)
 companion object {
  val states=setOf("PENDING","DELETING","RETRY","WAITING_CONFIG","WAITING_AUTH","MANUAL_REVIEW","VERIFIED_ABSENT","SOFT_DELETE_NOT_LISTED","EXPANDED")
  fun parse(value:JSONObject):CleanupTask {
   require(BackupManifest.keys(value)==setOf("reference","state","attempts","authorizedAt","nextAt","code"))
   val ref=value.getJSONObject("reference");CloudReferencePolicy.validate(ref)
   val state=BackupManifest.text(value,"state");require(state in states)
   val code=BackupManifest.text(value,"code",120);require(code.matches(Regex("[A-Z0-9_]*")))
   return CleanupTask(ref,state,BackupManifest.integer(value,"attempts",0,1000000).toInt(),BackupManifest.integer(value,"authorizedAt",1),BackupManifest.integer(value,"nextAt"),code)
  }
 }
}
data class CleanupOutcome(val state:String,val code:String,val discovered:List<String> = emptyList())
/** Destructive port deliberately has no upload, register, create-group or paid ASR operation. */
interface CleanupPort {
 fun getVoice(id:String,alias:String,group:String):List<ManagedVoice>
 fun findVoice(alias:String,group:String):List<ManagedVoice>
 fun softDelete(id:String)
 fun deleteObjectAndVerify(key:String):Boolean
}
object CleanupPolicy {
 fun failure(code:String,uncertain:Boolean):CleanupOutcome {
  val auth=code.contains("_401")||code.contains("_403")||code=="VOICE_BUSINESS_1002"||code in setOf("VOICE_KEY_MISSING","TOS_NOT_CONFIGURED","TOS_SCOPE_CONFIRMATION_REQUIRED")
  val retry=uncertain||code.contains("_429")||Regex(".*_HTTP_5[0-9]{2}").matches(code)||code in setOf("MAINTENANCE_IN_PROGRESS","TOS_CLEANUP_UNCONFIRMED","VOICE_BUSINESS_1003","VOICE_BUSINESS_1005","VOICE_BUSINESS_1006","VOICE_BUSINESS_1020","VOICE_BUSINESS_1021","VOICE_BUSINESS_1099")
  return CleanupOutcome(if(auth)"WAITING_AUTH"else if(retry)"RETRY"else "MANUAL_REVIEW",code.take(120).replace(Regex("[^A-Z0-9_]"),"_"))
 }
 fun eligible(task:CleanupTask,now:Long)=task.state in setOf("PENDING","DELETING","RETRY")&&task.nextAt<=now
 fun execute(task:CleanupTask,voiceConfig:String,objectConfig:String,port:CleanupPort,now:Long):CleanupOutcome {
  CloudReferencePolicy.validate(task.reference);require(task.authorizedAt>0)
  val ref=task.reference
  return when(ref.getString("kind")) {
   "OBJECT"->{
    if(ref.optString("objectConfigId").isBlank()||ref.optString("objectConfigId")!=objectConfig)CleanupOutcome("WAITING_CONFIG","ORIGINAL_OBJECT_CONFIG_REQUIRED")
    else if(!ref.has("objectKey"))CleanupOutcome("MANUAL_REVIEW","OBJECT_KEY_MISSING")
    else if(port.deleteObjectAndVerify(ref.getString("objectKey"))){if(task.attempts<2||now-task.authorizedAt<60000)CleanupOutcome("RETRY","OBJECT_DELAYED_RECHECK_REQUIRED")else CleanupOutcome("VERIFIED_ABSENT","DELETE_AND_DELAYED_HEAD_404")}else CleanupOutcome("RETRY","OBJECT_DELETE_UNCONFIRMED")
   }
   "VOICE"->{
    if(ref.optString("voiceConfigId").isBlank()||ref.optString("voiceConfigId")!=voiceConfig)return CleanupOutcome("WAITING_CONFIG","ORIGINAL_VOICE_CONFIG_REQUIRED")
    val group=ref.optString("groupId");val alias=ref.optString("alias")
    if(group.isBlank()||alias.isBlank())return CleanupOutcome("MANUAL_REVIEW","VOICE_GROUP_OR_ALIAS_MISSING")
    val id=ref.optString("providerId")
    if(id.isBlank()){
     val found=port.findVoice(alias,group);require(found.size<=50&&found.all{it.alias==alias}&&found.map{it.id}.distinct().size==found.size)
     found.forEach{BackupManifest.uuid(it.id)}
     if(found.isNotEmpty())CleanupOutcome("EXPANDED","DISCOVERED_IDS_SAVED_BEFORE_DELETE",found.map{it.id})
     else CleanupOutcome(if(task.attempts>=6)"MANUAL_REVIEW"else "RETRY","UNKNOWN_REGISTRATION_NOT_CONFIRMED_ABSENT")
    }else{
     fun present():Boolean {val rows=port.getVoice(id,alias,group);require(rows.size<=1&&rows.all{it.id==id&&it.alias==alias});return rows.isNotEmpty()}
     if(present())port.softDelete(id)
     if(present())CleanupOutcome("RETRY","VOICE_STILL_LISTED")else CleanupOutcome("SOFT_DELETE_NOT_LISTED","NOT_LISTED_NOT_PHYSICAL_ERASURE")
    }
   }
   "FILE_REQUEST"->CleanupOutcome("MANUAL_REVIEW","FILE_TASK_DELETE_API_NOT_VERIFIED")
   "GROUP_UNKNOWN"->CleanupOutcome("MANUAL_REVIEW","GROUP_DELETE_API_NOT_VERIFIED")
   else->error("UNSUPPORTED_CLEANUP_REFERENCE")
  }
 }
}
