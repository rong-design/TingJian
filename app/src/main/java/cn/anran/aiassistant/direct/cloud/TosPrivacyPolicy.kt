package cn.anran.aiassistant.direct.cloud

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal object TosPrivacyPolicy {
 private const val PREFIX="ai-assistant-direct/"
 private val objectKey=Regex("[A-Za-z0-9_./-]{1,512}")

 fun objectPath(key:String):String {
  if(!key.startsWith(PREFIX)||!objectKey.matches(key)||key.contains("..")||
     key.removePrefix(PREFIX).split('/').any{it.isEmpty()||it=="."})throw ProviderFailure("TOS_OBJECT_KEY_OUT_OF_SCOPE")
  return "/$key"
 }

 fun requirePrivateAcl(status:Int,body:ByteArray){
  if(status!=200)throw ProviderFailure("TOS_ACL_HTTP_$status")
  val grants=parse(body,"TOS_ACL_RESPONSE_INVALID").optJSONArray("Grants")?:invalidAcl()
  for(index in 0 until grants.length()){
   val grantee=grants.optJSONObject(index)?.optJSONObject("Grantee")?:invalidAcl()
   val canned=grantee.opt("Canned") as? String
   if(canned.equals("AllUsers",true)||canned.equals("AuthenticatedUsers",true))throw ProviderFailure("TOS_PUBLIC_GRANT_REJECTED")
   if(grantee.opt("Type")!="CanonicalUser"||stringValue(grantee.opt("ID"))==null||!canned.isNullOrEmpty())invalidAcl()
  }
 }

 fun requirePrivatePolicy(status:Int,body:ByteArray){
  if(status==404){
   if(parse(body,"TOS_POLICY_RESPONSE_INVALID").opt("Code")=="NoSuchBucketPolicy")return
   throw ProviderFailure("TOS_POLICY_HTTP_404")
  }
  if(status!=200)throw ProviderFailure("TOS_POLICY_HTTP_$status")
  val statements=parse(body,"TOS_POLICY_RESPONSE_INVALID").optJSONArray("Statement")?:invalidPolicy()
  for(index in 0 until statements.length()){
   val statement=statements.optJSONObject(index)?:invalidPolicy()
   when(statement.opt("Effect")){
    "Deny"->continue
    "Allow"->{
     if(statement.has("NotPrincipal"))invalidPolicy()
     val principals=when(val value=statement.opt("Principal")){
      is String->listOf(stringValue(value)?:invalidPolicy())
      is JSONArray->(0 until value.length()).map{stringValue(value.opt(it))?:invalidPolicy()}
      else->invalidPolicy()
     }
     if(principals.isEmpty())invalidPolicy()
     if(principals.any{'*' in it})throw ProviderFailure("TOS_PUBLIC_POLICY_REJECTED")
    }
    else->invalidPolicy()
   }
  }
 }

 private fun parse(body:ByteArray,errorCode:String):JSONObject=try{
  JSONObject(String(body,Charsets.UTF_8))
 }catch(_:JSONException){throw ProviderFailure(errorCode)}

 private fun stringValue(value:Any?)=(value as? String)?.takeIf{it.isNotBlank()}
 private fun invalidAcl():Nothing=throw ProviderFailure("TOS_ACL_RESPONSE_INVALID")
 private fun invalidPolicy():Nothing=throw ProviderFailure("TOS_POLICY_RESPONSE_INVALID")
}
