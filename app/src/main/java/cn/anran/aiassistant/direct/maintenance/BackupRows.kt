package cn.anran.aiassistant.direct.maintenance
import org.json.*
object BackupRows {
 fun decode(json:JSONObject,fields:JSONArray):Map<String,Any?> {
  val columns=(0 until fields.length()).map{fields.getJSONObject(it).getString("name")};require(BackupManifest.keys(json)==columns.toSet());val row=linkedMapOf<String,Any?>()
  for(i in 0 until fields.length()){val field=fields.getJSONObject(i);val key=field.getString("name");val value=if(json.isNull(key))null else json.get(key)
   if(value==null)require(field.getBoolean("nullable"))else when(field.getString("type")){"INTEGER"->require(value is Int||value is Long);"REAL"->require(value is Number&&value.toDouble().isFinite());"TEXT"->require(value is String);else->error("UNSUPPORTED_FIELD")}
   if(value!=null&&(key in setOf("revision","consentVersion","ruleVersion","sourceRevision")))require((value as Number).toLong() in 1..(Int.MAX_VALUE-1).toLong())
   row[key]=value
  };return row
 }
}
object RestoreCommitPolicy {
 fun allowed(currentGeneration:Long,targetGeneration:Long,sameCommit:Boolean,businessEmpty:Boolean)=targetGeneration>0&&currentGeneration in (targetGeneration-1)..targetGeneration&&(sameCommit||businessEmpty)
}
