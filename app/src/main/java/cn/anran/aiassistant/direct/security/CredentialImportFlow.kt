package cn.anran.aiassistant.direct.security

import org.json.JSONObject
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException

enum class CredentialImportProblem{PASSWORD_LENGTH,FORMAT,DECRYPT,CRYPTO_UNAVAILABLE,MISSING_SPEECH,INVALID_TEXT_MODEL,SAVE_FAILED,READBACK_FAILED}
class CredentialImportFailure(val problem:CredentialImportProblem,cause:Throwable?=null):Exception(problem.name,cause)
data class CredentialReceipt(val speech:Boolean,val ark:Boolean,val temporaryObjects:Boolean)
enum class CredentialStorage{EMPTY,READABLE,UNREADABLE}
data class CredentialSnapshot(
 val storage:CredentialStorage,
 val receipt:CredentialReceipt=CredentialReceipt(false,false,false),
 val realtimeModelName:String=ArkTextModels.displayName(ArkTextModels.DEFAULT_REALTIME),
 val summaryModelName:String=ArkTextModels.displayName(ArkTextModels.DEFAULT_SUMMARY),
)

/** No Android, networking or logging. Success requires persistence AND independent readback. */
object CredentialImportFlow {
 fun receipt(value:JSONObject):CredentialReceipt{
  fun filled(key:String)=(value.opt(key) as? String)?.isNotBlank()==true
  return CredentialReceipt(filled("speech_api_key"),ArkTextModels(value).key.isNotBlank(),listOf("tos_ak","tos_sk","tos_region").all(::filled)&&(filled("tos_bucket")||filled("reference_bucket")))
 }
 fun execute(bytes:ByteArray,password:CharArray,persist:(JSONObject)->Unit,readBack:()->JSONObject):CredentialReceipt{
  var plain:ByteArray?=null
  try{
   if(password.size !in 12..128)throw CredentialImportFailure(CredentialImportProblem.PASSWORD_LENGTH)
   val outer=try{require(bytes.size in 1..65536);JSONObject(String(bytes,Charsets.UTF_8)).also{require(it.getInt("version")==1&&it.getInt("iterations")==ImportEnvelope.ITERATIONS)}}catch(e:Exception){throw CredentialImportFailure(CredentialImportProblem.FORMAT,e)}
   plain=try{ImportEnvelope.open(outer.getString("salt"),outer.getString("iv"),outer.getString("sealed"),password,outer.getInt("iterations"))}
   catch(e:AEADBadTagException){throw CredentialImportFailure(CredentialImportProblem.DECRYPT,e)}
   catch(e:BadPaddingException){throw CredentialImportFailure(CredentialImportProblem.DECRYPT,e)}
   catch(e:IllegalArgumentException){throw CredentialImportFailure(CredentialImportProblem.FORMAT,e)}
   catch(e:org.json.JSONException){throw CredentialImportFailure(CredentialImportProblem.FORMAT,e)}
   catch(e:Exception){throw CredentialImportFailure(CredentialImportProblem.CRYPTO_UNAVAILABLE,e)}
   val value=try{JSONObject(String(plain,Charsets.UTF_8))}catch(e:Exception){throw CredentialImportFailure(CredentialImportProblem.FORMAT,e)}
   if(!receipt(value).speech)throw CredentialImportFailure(CredentialImportProblem.MISSING_SPEECH)
   if(!ArkTextModels.validOverrides(value))throw CredentialImportFailure(CredentialImportProblem.INVALID_TEXT_MODEL)
   try{persist(value)}catch(e:Exception){throw CredentialImportFailure(CredentialImportProblem.SAVE_FAILED,e)}
   val saved=try{readBack()}catch(e:Exception){throw CredentialImportFailure(CredentialImportProblem.READBACK_FAILED,e)}
   val keys=value.keys().asSequence().toSet()
   if(!receipt(saved).speech||saved.keys().asSequence().toSet()!=keys||keys.any{val before=value.get(it);val after=saved.get(it);before.toString()!=after.toString()||(before is String)!=(after is String)||(before is Boolean)!=(after is Boolean)})throw CredentialImportFailure(CredentialImportProblem.READBACK_FAILED)
   return receipt(saved)
  }finally{plain?.fill(0);password.fill('\u0000')}
 }
 fun message(problem:CredentialImportProblem)=when(problem){
  CredentialImportProblem.PASSWORD_LENGTH->"口令需为12–128个字符，请输入电脑窗口中的完整口令。"
  CredentialImportProblem.FORMAT->"文件格式不正确或文件不完整，请重新选择原始 .aidkeys 文件。"
  CredentialImportProblem.DECRYPT->"口令不正确或文件已受损。请核对大小写和完整口令后重试。"
  CredentialImportProblem.CRYPTO_UNAVAILABLE->"手机加密组件未能解密配置，请重试并保留此错误反馈。"
  CredentialImportProblem.MISSING_SPEECH->"文件没有包含语音 Key，请使用直连版模型配置文件。"
  CredentialImportProblem.INVALID_TEXT_MODEL->"配置文件中的实时或会后模型格式无效，模型编号须为文字。"
  CredentialImportProblem.SAVE_FAILED->"配置未能保存到手机安全存储，请检查维护状态后重试；尚未确认导入成功。"
  CredentialImportProblem.READBACK_FAILED->"写入后未能读回一致的配置，尚未确认导入成功，请重试。"
 }
}
