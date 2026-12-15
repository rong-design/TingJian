package cn.anran.aiassistant.direct.maintenance
import org.json.*
import java.security.MessageDigest
/** Opaque external references, never an authorization or an automatic cloud job. */
object CloudReferencePolicy {
 private val fields=setOf("id","kind","sourceBackup","voiceConfigId","objectConfigId","providerId","groupId","alias","groupAlias","objectKey","requestId","status")
 fun validate(item:JSONObject){require(BackupManifest.keys(item).all{it in fields}&&item.has("id")&&item.has("kind")&&item.has("status"));require(BackupManifest.text(item,"id",64).matches(Regex("[a-f0-9]{64}")));require(BackupManifest.text(item,"kind") in setOf("VOICE","OBJECT","FILE_REQUEST","GROUP_UNKNOWN"));require(BackupManifest.text(item,"status") in setOf("EXTERNAL_REVIEW","WAITING_CONFIG","PENDING","VERIFIED","UNKNOWN","MANUAL_REVIEW"));for(key in BackupManifest.keys(item)-setOf("id","kind","status"))require(item.get(key) is String&&(item.get(key) as String).length<=512);for(key in listOf("sourceBackup","providerId","groupId","requestId"))if(item.has(key))BackupManifest.uuid(item.getString(key));for(key in listOf("voiceConfigId","objectConfigId"))if(item.has(key))require(item.getString(key).matches(Regex("[a-f0-9]{64}")));for(key in listOf("alias","groupAlias"))if(item.has(key))require(item.getString(key).matches(Regex("aid_[a-f0-9]{32}")));if(item.has("objectKey")){val path=item.getString("objectKey");require(path.startsWith("ai-assistant-direct/")&&!path.contains("..")&&path.matches(Regex("[A-Za-z0-9_./-]{1,512}")))}}
 fun reference(kind:String,backup:String,values:Map<String,String?>):JSONObject? {
  val data=JSONObject().put("kind",kind).put("sourceBackup",backup).put("status","EXTERNAL_REVIEW")
  for((key,value) in values)if(!value.isNullOrBlank())data.put(key,value)
  if(kind=="OBJECT"&&!data.optString("objectKey").startsWith("ai-assistant-direct/"))return null
  val identity=(BackupManifest.keys(data)-setOf("sourceBackup","status")).sorted().joinToString("|"){"$it=${data.getString(it)}"}
  data.put("id",MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString(""){"%02x".format(it)});validate(data);return data
 }
 fun merge(current:JSONArray,incoming:JSONArray):JSONArray {require(current.length()+incoming.length()<=100000);val map=linkedMapOf<String,JSONObject>()
  for(i in 0 until current.length()){val item=current.getJSONObject(i);validate(item);require(map.put(item.getString("id"),item)==null)}
  for(i in 0 until incoming.length()){val item=incoming.getJSONObject(i);validate(item);map.putIfAbsent(item.getString("id"),JSONObject(item.toString()).put("status","EXTERNAL_REVIEW"))}
  require(map.size<=50000);return JSONArray(map.values.toList())
 }
}
