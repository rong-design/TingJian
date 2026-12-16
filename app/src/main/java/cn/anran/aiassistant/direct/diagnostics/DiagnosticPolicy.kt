package cn.anran.aiassistant.direct.diagnostics

import org.json.*
import java.io.OutputStream
import java.security.MessageDigest

/** Explicit allowlist serialization: no raw paths, user text, device names, provider errors or IDs. */
object DiagnosticPolicy {
 val captureModes=setOf("OFF","MONITORING","ACTIVE","OUTPUT_ISOLATED","OUTPUT_STOPPING","PAUSED","PREPARING","ENROLLING","ENROLL_PREPARING","CALL_WAITING","AUDIO_INTERRUPTED")
 fun captureMode(value:String)=value.takeIf{it in captureModes}?:"UNKNOWN"
 internal fun writeCurrent(output:OutputStream,bytes:ByteArray,current:()->Boolean){
  var offset=0
  while(offset<bytes.size){
   check(current())
   val size=minOf(bytes.size-offset,8192)
   output.write(bytes,offset,size)
   offset+=size
  }
  check(current())
  output.flush()
 }
 fun alias(salt:String,value:String):String {
  val hash=MessageDigest.getInstance("SHA-256").digest((salt+":"+value).toByteArray(Charsets.UTF_8))
  val hex="0123456789abcdef"
  return buildString(24){for(i in 0 until 12){
   val n=hash[i].toInt() and 255
   append(hex[n ushr 4]);append(hex[n and 15])
  }}
 }
 fun stateBucket(state:String)=when{
  state in setOf("QUEUED","NEW","WAITING_SEAL")->"QUEUED"
  state in setOf("RUNNING","PREPARING","UPLOADING","SUBMITTING","VERIFYING","CAPTURING")->"RUNNING"
  state.startsWith("UNKNOWN")->"UNKNOWN"
  state.startsWith("WAITING")->"WAITING"
  state in setOf("COMPLETE","COMPLETED","SUCCEEDED","READY","DELETED","ACCEPTED")->"COMPLETE"
  state in setOf("ERROR","FAILED","REJECTED","NEEDS_REVIEW","QUALITY_REJECTED","UNAVAILABLE","STALE","LOCAL_INTERRUPTED")->"REVIEW"
  state.startsWith("RESTORED")->"RESTORED_HISTORY"
  else->"OTHER"
 }
 fun audio(audit:AudioAudit,salt:String):JSONObject {
  val problems=audit.findings.filter{it.code !in setOf("STRUCTURE_VALID","PRESERVED_META_MATCH")}
  return JSONObject().put("inspected",audit.inspected).put("references_checked",audit.referencesChecked).put("directory_entries_checked",audit.entriesChecked).put("incomplete",audit.incomplete)
   .put("counts",JSONObject(audit.findings.groupingBy{it.code}.eachCount())).put("issue_total",problems.size).put("issues_omitted",(problems.size-200).coerceAtLeast(0))
   .put("issues",JSONArray(problems.take(200).map{row->JSONObject().put("code",row.code).put("reference",alias(salt,row.localReference)).put("bytes",row.bytes?:JSONObject.NULL).put("observed_samples",row.samples?:JSONObject.NULL).put("recorded_samples",row.expectedSamples?:JSONObject.NULL)}))
 }
 fun connection(sample:ConnectionMeasure?,now:Long,generation:Long):JSONObject {
  val same=sample?.takeIf{it.generation==generation};val fresh=ConnectionMeasurePolicy.visible(same,now,generation)
  return JSONObject().put("object","ASR_WSS_OPEN_NOT_RTT_OR_TRANSCRIPT_DELAY").put("fresh",fresh).put("valid_ms",ConnectionMeasurePolicy.VALID_MS)
   .put("duration_ms",if(fresh)same!!.durationMs else JSONObject.NULL).put("sampled_at",same?.wallAt?:JSONObject.NULL).put("age_ms",ConnectionMeasurePolicy.age(same,now,generation)?:JSONObject.NULL)
 }
}
