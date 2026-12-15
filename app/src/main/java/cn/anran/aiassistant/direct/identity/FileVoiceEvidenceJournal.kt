package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.CloudJob
import cn.anran.aiassistant.direct.data.Utterance
import org.json.JSONArray

/** A split identity request can place evidence on both sides of the same original utterance. */
internal object FileVoiceEvidenceJournal {
 data class Fragment(val start:Long,val end:Long,val sampleToken:String)
 private val digestPattern=Regex("[0-9a-f]{64}")

 fun parentId(part:CloudJob):String? {
  if(part.kind!="IDENTITY_BACKFILL"||part.requestId==null||part.configId.isNullOrBlank())return null
  val prefix="identity:${part.recordingId}:"
  val parent=part.id.substringBeforeLast(':',"")
  if(!parent.startsWith(prefix)||!digestPattern.matches(parent.removePrefix(prefix))||part.id!="$parent:${part.startSample}")return null
  return parent
 }

 fun scope(part:CloudJob,parent:CloudJob):String? {
  if(parentId(part)!=parent.id||parent.state!="SPLIT"||parent.kind!=part.kind||parent.recordingId!=part.recordingId||
   parent.generation!=part.generation||part.startSample<parent.startSample||part.endSample>parent.endSample||part.endSample<=part.startSample)return null
  return hash("${part.generation}\n${parent.id}\n${part.configId}")
 }

 fun recordingPrefix(generation:Long,recording:String)="voice-file-evidence-v2:$generation:$recording:"
 fun anchorPrefix(row:Utterance,generation:Long)="voice-file-evidence-v2:"+IdentityPolicy.conflictAnchorKey(row,generation).substringAfter(':')+":"
 fun legacyAnchorPrefix(row:Utterance,generation:Long)="voice-file-evidence:"+IdentityPolicy.legacyConflictAnchorKey(row,generation).substringAfter(':')+":"
 fun anchor(scope:String,row:Utterance,generation:Long)=anchorPrefix(row,generation)+scope
 fun crosses(part:CloudJob,start:Long,end:Long)=start<part.startSample||end>part.endSample
 fun sampleToken(sampleId:String)=hash(sampleId)

 fun encode(ranges:List<IdentityEvidence>):String = JSONArray(ranges.distinct().map{
  JSONArray().put(it.start).put(it.end).put(sampleToken(it.sampleId))
 }).toString()

 fun decode(text:String,start:Long,end:Long):List<Fragment> {
  val rows=JSONArray(text)
  return (0 until rows.length()).map{index->
   val row=rows.getJSONArray(index)
   require(row.length()==3)
   val left=row.getLong(0);val right=row.getLong(1);val token=row.getString(2)
   require(left>=start&&right<=end&&right>left&&digestPattern.matches(token))
   Fragment(left,right,token)
  }
 }

 private fun hash(value:String)=TosSigning.hash(value.toByteArray(Charsets.UTF_8))
}
