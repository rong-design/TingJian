package cn.anran.aiassistant.direct.cloud

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import java.net.URI
import cn.anran.aiassistant.direct.identity.IdentityPolicy
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ManagedVoice(val id:String,val alias:String)
interface VoiceIdentityPort {
 fun createGroup(alias:String):String
 fun register(url:String,alias:String,group:String,expectedHost:String,beforeDispatch:()->Unit):String
 fun get(expected:Map<String,String>,group:String):List<ManagedVoice>
 fun reconcile(group:String,aliases:Set<String>):List<ManagedVoice>
 fun softDelete(providerId:String)
}
/** Sanitizes provider objects immediately; embeddings and provider audio URLs are never returned. */
class VoiceManagement(private val key:String,private val configurationPermit:Long?=null,private val registrationPermit:Long?=null,private val usage:(String,String)->Unit={_,_->}):VoiceIdentityPort{
 private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(35,TimeUnit.SECONDS).connectTimeout(10,TimeUnit.SECONDS).build().also{CloudNetwork.track(it)}
 private fun invoke(action:String,body:JSONObject,mutation:Boolean=false,beforeDispatch:()->Unit={},guardRead:Boolean=false):JSONObject{
  require(action in setOf("CreateVoiceprintGroup","UpdateVoiceprint","GetVoiceprint","ListVoiceprint"))
  if(key.isBlank())throw ProviderFailure("VOICE_KEY_MISSING")
  var attempted=false;var outcome="UNKNOWN"
  val registration=action=="CreateVoiceprintGroup"||(action=="UpdateVoiceprint"&&body.optInt("Action")==0)
  val permit=configurationPermit.takeIf{registration||guardRead}
  val scope=registrationPermit.takeIf{registration||guardRead}
  try{
   // Canonical trailing slash avoids the provider's POST 307. No cross-origin redirect.
   val payload=body.toString().toRequestBody("application/json".toMediaType())
   val req=Request.Builder().url("https://openspeech.bytedance.com/api/proxy/invoke/?Action=$action").header("X-Api-Key",key).post(if(mutation)CloudNetwork.oneShot(payload)else payload).build()
   return FileProviderConfiguration.dispatch.use(permit){registerConfiguration->
    FileVoiceScope.shared.use(scope){registerVoice->
    CloudNetwork.execute(client,req){call->registerConfiguration(call);registerVoice(call);beforeDispatch();attempted=true}.use{response->
    outcome="HTTP_${response.code}"
    if(response.code!=200)throw ProviderFailure("VOICE_HTTP_${response.code}",mutation&&(response.code>=500||response.code==408))
    val bytes=response.body?.byteStream()?.use{it.readBytesBounded(2*1024*1024)}?:throw ProviderFailure("VOICE_EMPTY_RESPONSE",mutation)
    val root=JSONObject(String(bytes));val error=root.optJSONObject("ResponseMetadata")?.optJSONObject("Error")
    if(error!=null)throw ProviderFailure("VOICE_METADATA_REJECTED",mutation)
    val result=root.optJSONObject("Result")?:throw ProviderFailure("VOICE_RESULT_MISSING",mutation)
    val code=result.optInt("Code",-1)
    outcome="BUSINESS_$code"
    if(code!=1000)throw ProviderFailure("VOICE_BUSINESS_$code",mutation&&code in setOf(-1,1005,1006,1020,1021,1099))
     result
    }
    }
   }
  }catch(error:ProviderFailure){
   if(FileProviderConfiguration.cancelledBeforeExecute(error,permit)){
    attempted=false
    throw ProviderFailure(FileJobResume.PROVIDER_CONFIGURATION_CHANGED)
   }
   if(error.code==CloudNetwork.CANCELLED_BEFORE_EXECUTE&&scope!=null&&!FileVoiceScope.shared.allows(scope)){
    attempted=false
    throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
   }
   throw error
  }catch(_:Exception){throw ProviderFailure("VOICE_RESULT_UNKNOWN",mutation&&attempted)}
  finally{if(attempted)runCatching{usage(action,outcome)}}
 }
 override fun createGroup(alias:String):String{alias(alias);val result=invoke("CreateVoiceprintGroup",JSONObject().put("GroupName",alias),true);return providerId(result,"Group",true)}
 override fun register(url:String,alias:String,group:String,expectedHost:String,beforeDispatch:()->Unit):String{
  alias(alias);id(group);val uri=URI(url);require(uri.scheme=="https"&&uri.host==expectedHost&&uri.path.startsWith("/ai-assistant-direct/")&&uri.userInfo==null)
  return providerId(invoke("UpdateVoiceprint",JSONObject().put("Action",0).put("AudioUrl",url).put("SpeakerName",alias).put("GroupId",group),true,beforeDispatch),"Speak",true)
 }
 override fun get(expected:Map<String,String>,group:String)=query(expected,group,false){}
 internal fun verifyImported(expected:Map<String,String>,group:String,beforeDispatch:()->Unit):List<ManagedVoice>{
  check(configurationPermit!=null&&registrationPermit!=null)
  return query(expected,group,true,beforeDispatch)
 }
 private fun query(expected:Map<String,String>,group:String,guardRead:Boolean,beforeDispatch:()->Unit):List<ManagedVoice>{
  require(expected.size in 1..50);expected.forEach{(id,name)->id(id);alias(name)};id(group)
  val result=invoke("GetVoiceprint",JSONObject().put("SpeakIdList",JSONArray(expected.keys.toList())).put("GroupId",group),
   beforeDispatch=beforeDispatch,guardRead=guardRead)
  val data=result.optJSONArray("AudioEmbedding")
  if(data!=null)for(i in 0 until data.length()){
   val row=data.getJSONObject(i);val rowId=providerId(row,"Speak")
   if(rowId in expected){
    if(row.optInt("Status",-1) !in setOf(1,2))throw ProviderFailure("VOICE_STATUS_UNCONFIRMED")
    if(row.optInt("Status")==1&&row.optString("SpeakerName")!=expected[rowId])throw ProviderFailure("VOICE_MAPPING_CHANGED_REVIEW_REQUIRED")
   }
  }
  return rows(result,expected.values.toSet()).filter{expected[it.id]==it.alias}
 }
 override fun reconcile(group:String,aliases:Set<String>):List<ManagedVoice>{
  id(group);require(aliases.size in 1..50);aliases.forEach{alias(it)}
  val result=invoke("ListVoiceprint",JSONObject().put("GroupId",group).put("Limit",50).put("Offset",0))
  require(result.getInt("TotalCount") in 0..50)
  return rows(result,aliases)
 }
 private fun rows(result:JSONObject,aliases:Set<String>):List<ManagedVoice>{
  if(result.has("AudioEmbedding")&&!result.isNull("AudioEmbedding")&&result.optJSONArray("AudioEmbedding")==null)throw ProviderFailure("VOICE_QUERY_SHAPE_INVALID")
  val list=result.optJSONArray("AudioEmbedding")?:JSONArray();require(list.length()<=50)
  val sanitized=mutableListOf<ManagedVoice>()
  for(i in 0 until list.length()){val row=list.getJSONObject(i);if(row.optInt("Status")==1&&row.optString("SpeakerName") in aliases)sanitized+=ManagedVoice(providerId(row,"Speak"),row.getString("SpeakerName"))}
  require(sanitized.map{it.id}.distinct().size==sanitized.size);return sanitized
 }
 override fun softDelete(providerId:String){id(providerId);invoke("UpdateVoiceprint",JSONObject().put("Action",2).put("SpeakId",providerId),true)}
 private fun providerId(value:JSONObject,name:String,uncertain:Boolean=false):String{try{return IdentityPolicy.idField(listOf(name+"Id",name+"ID").filter{value.has(it)}.associateWith{value.getString(it)},name)}catch(_:Exception){throw ProviderFailure("VOICE_IDENTIFIER_INVALID",uncertain)}}
 companion object {
  fun id(value:String,uncertain:Boolean=false):String{if(runCatching{UUID.fromString(value).toString()==value}.getOrDefault(false))return value;throw ProviderFailure("VOICE_IDENTIFIER_INVALID",uncertain)}
  fun alias(value:String){require(value.matches(Regex("aid_[a-f0-9]{32}")))}
 }
}
