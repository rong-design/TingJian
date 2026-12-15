package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.Utterance
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.*

data class VoiceQuality(val durationMs:Long,val rmsDbfs:Double,val peakDbfs:Double,val clippedFraction:Double,val energyActiveMs:Long,val pcmHash:String,val reasons:List<String>){val eligible get()=reasons.isEmpty()}
object VoiceQualityPolicy {
 /** Energy heuristics cannot establish human speech, single-speaker purity or identity. */
 fun inspect(pcm:ByteArray):VoiceQuality{
  require(pcm.size%2==0&&pcm.size in 160000..960000){"VOICE_DURATION_5_TO_30_SECONDS_REQUIRED"}
  val data=ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);val count=pcm.size/2
  var square=0.0;var peak=0;var clipped=0;var active=0L;var frameSquare=0.0
  repeat(count){index->val v=data.short.toInt();square+=v.toDouble()*v;frameSquare+=v.toDouble()*v;peak=max(peak,abs(v));if(abs(v)>=32760)clipped++
   if(index%320==319){if(sqrt(frameSquare/320)>=200)active+=20;frameSquare=0.0}
  }
  val rms=sqrt(square/count);val duration=count*1000L/16000;val ratio=clipped.toDouble()/count
  val reasons=mutableListOf<String>();if(rms<184)reasons+="VOICE_TOO_QUIET";if(active<maxOf(2500,duration/2))reasons+="LIMITED_ENERGY_ACTIVITY";if(ratio>0.01)reasons+="EXCESSIVE_CLIPPING"
  fun db(v:Double)=20*log10(max(v,0.001)/32768)
  return VoiceQuality(duration,db(rms),db(peak.toDouble()),ratio,active,MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)},reasons)
 }
}
data class VoiceReference(val sampleId:String,val personId:String,val providerId:String,val alias:String,val consentVersion:Int,val voiceConfigId:String)

/** Account planning limits are distinct from a person's number of local samples. */
object VoiceCapacityPolicy {
 const val PROTOCOL_MAX=50
 fun configured(value:Any?):Int {
  if(value==null)return PROTOCOL_MAX
  require(value is Int||value is Long){"VOICE_CAPACITY_INTEGER_REQUIRED"}
  val number=(value as Number).toLong()
  require(number in 1..PROTOCOL_MAX.toLong()){"VOICE_CAPACITY_OUT_OF_RANGE"}
  return number.toInt()
 }
 /** An already submitted registration keeps its group for reconciliation. */
 fun mayAllocate(occupied:Int,capacity:Int)=occupied>=0&&occupied<configured(capacity)
}
data class IdentityEvidence(val start:Long,val end:Long,val personId:String,val sampleId:String)
data class FileIdentityAssessment(val candidate:IdentityEvidence?=null,val conflicting:List<IdentityEvidence> = emptyList())
object IdentityPolicy {
 internal const val CLOUD_CONFLICT="CLOUD_CONFLICT"
 fun inSelectedScope(canonicalId:String,selected:Set<String>?,parents:Map<String,String?>,excluded:Set<String> = emptySet()):Boolean{
  if(canonicalId !in parents)return false
  if(excluded.any { id -> id in parents && runCatching {
    cn.anran.aiassistant.direct.domain.PersonGraph.resolve(id,parents)==canonicalId
   }.getOrDefault(true) })return false
  return selected==null||selected.any{id->
   id in parents&&runCatching{cn.anran.aiassistant.direct.domain.PersonGraph.resolve(id,parents)==canonicalId}.getOrDefault(false)
  }
 }
 fun balancedRoster(candidates:List<VoiceReference>,limit:Int=50):List<VoiceReference>{
  require(limit in 1..50);val groups=candidates.groupBy{it.personId}.values.map{it.iterator()};val result=mutableListOf<VoiceReference>()
  while(result.size<limit&&groups.any{it.hasNext()})for(group in groups)if(group.hasNext()&&result.size<limit)result+=group.next()
  return result
 }
 fun idField(fields:Map<String,String>,name:String):String{
  val values=listOfNotNull(fields[name+"Id"],fields[name+"ID"]).filter{it.isNotBlank()}.distinct()
  require(values.size==1&&runCatching{UUID.fromString(values.single()).toString()==values.single()}.getOrDefault(false)){"Ambiguous or invalid provider identifier"}
  return values.single()
 }
 fun consentCurrent(granted:Boolean,revoked:Boolean,personVersion:Int,sampleVersion:Int,generation:Long,sampleGeneration:Long,deleting:Boolean,accountMatches:Boolean)=granted&&!revoked&&personVersion==sampleVersion&&generation==sampleGeneration&&!deleting&&accountMatches
 fun cloudCandidate(raw:String?,roster:List<VoiceReference>):VoiceReference?{
  if(raw.isNullOrBlank())return null
  val found=roster.filter{it.alias==raw||it.providerId==raw}
  return found.takeIf{it.map{row->row.personId}.distinct().size==1}?.sortedBy{it.sampleId}?.firstOrNull()
 }
 /** Only sufficient positive coverage can name a candidate. Strong contrary coverage can withdraw one. */
 fun backfill(start:Long,end:Long,evidence:List<IdentityEvidence>):FileIdentityAssessment{
  if(start<0||end<=start||end-start<SpeakerAttributionPolicy.MIN_SAMPLES)return FileIdentityAssessment()
  val overlaps=evidence.filter{it.start>=0&&it.end>it.start&&it.start<end&&it.end>start}
  val people=overlaps.groupBy{it.personId}
  if(people.size>1){
   val conflicts=people.values.filter{coveredSamples(start,end,it)>=SpeakerAttributionPolicy.MIN_SAMPLES}
   return FileIdentityAssessment(conflicting=if(conflicts.size>=2)conflicts.flatten() else emptyList())
  }
  if(coveredSamples(start,end,overlaps).toDouble()/(end-start)<0.8)return FileIdentityAssessment()
  return FileIdentityAssessment(candidate=overlaps.maxByOrNull{minOf(end,it.end)-maxOf(start,it.start)})
 }
 private fun coveredSamples(start:Long,end:Long,ranges:List<IdentityEvidence>):Long{
  val sorted=ranges.map{maxOf(start,it.start) to minOf(end,it.end)}.sortedBy{it.first};var covered=0L;var at=start
  for((left,right) in sorted){if(right>at){covered+=right-maxOf(at,left);at=right}}
  return covered
 }
 fun mayReplace(existingSource:String?)=existingSource!="HUMAN"

 fun matchesAnchor(row:Utterance,assignment:IdentityAssignment,generation:Long)=
  assignment.generation==generation&&assignment.utteranceId==row.id&&assignment.audioStart==row.startSample&&
   assignment.audioEnd==row.endSample&&assignment.sourceRevision in 1..row.revision

 fun manualAnchor(row:Utterance,assignment:IdentityAssignment?,generation:Long)=
  assignment?.source=="HUMAN"&&matchesAnchor(row,assignment,generation)

 // Replayed finals can arrive with a different fallback timestamp. Keep the exact audio
 // the user reviewed without dropping edits to the provider's text or original speaker tag.
 internal fun keepReviewedAudio(previous:Utterance,incoming:Utterance,assignment:IdentityAssignment?,generation:Long):Utterance =
  if(previous.final&&incoming.final&&previous.id==incoming.id&&previous.recordingId==incoming.recordingId&&
   previous.epoch==incoming.epoch&&manualAnchor(previous,assignment,generation))
   incoming.copy(startSample=previous.startSample,endSample=previous.endSample)
  else incoming

 fun cloudConflict(row:Utterance,assignment:IdentityAssignment?,generation:Long)=
  assignment?.source==CLOUD_CONFLICT&&assignment.state=="UNKNOWN"&&matchesAnchor(row,assignment,generation)

 internal fun conflictRecordingPrefix(generation:Long,recording:String)="voice-conflict-v2:$generation:$recording:"
 internal fun conflictAnchorKey(row:Utterance,generation:Long)=
  conflictRecordingPrefix(generation,row.recordingId)+anchorToken(generation,row.recordingId,row.startSample,row.endSample)
 internal fun legacyConflictAnchorKey(row:Utterance,generation:Long)=
  "voice-conflict:"+anchorToken(generation,row.recordingId,row.startSample,row.endSample)
 internal fun anchorToken(generation:Long,recording:String,start:Long,end:Long):String{
  val anchor="$generation:$recording:$start:$end"
  return MessageDigest.getInstance("SHA-256").digest(anchor.toByteArray()).joinToString(""){"%02x".format(it)}
 }

 fun currentCloudCandidate(row:Utterance,assignment:IdentityAssignment?,generation:Long,conflicting:Boolean)=
  assignment!=null&&assignment.source in setOf("CLOUD_FILE","CLOUD_STREAM")&&assignment.state=="CLOUD_CANDIDATE"&&
   assignment.personId!=null&&assignment.sampleId!=null&&matchesAnchor(row,assignment,generation)&&
   SpeakerAttribution.assignment(row,assignment.source,conflicting)

 fun needsFileBackfill(row:Utterance,assignment:IdentityAssignment?,generation:Long,conflicting:Boolean,
  streamRejected:Boolean=false,sampleUsable:(String,String)->Boolean):Boolean{
  if(!mayReplace(assignment?.source)||cloudConflict(row,assignment,generation)||!SpeakerAttribution.assignment(row,"CLOUD_FILE",conflicting))return false
  if(assignment==null||!currentCloudCandidate(row,assignment,generation,conflicting))return true
  if(assignment.source=="CLOUD_STREAM"&&streamRejected)return true
  return !sampleUsable(requireNotNull(assignment.sampleId),requireNotNull(assignment.personId))
 }

 internal fun cloudAssignment(
  row:Utterance,old:IdentityAssignment?,reference:VoiceReference?,source:String,generation:Long,
  previousPerson:String?=null,proposedPerson:String?=reference?.personId,disagreement:Boolean=false,keepCurrentFileMatch:Boolean=false,
 ):IdentityAssignment?{
  if(!mayReplace(old?.source)||cloudConflict(row,old,generation))return null
  val conflict=disagreement||(previousPerson!=null&&proposedPerson!=null&&previousPerson!=proposedPerson)
  if(!conflict&&keepCurrentFileMatch&&old?.source=="CLOUD_FILE"&&previousPerson!=null&&previousPerson==proposedPerson)return null
  if(!conflict&&previousPerson!=null&&reference==null)return null
  val accepted=reference.takeUnless{conflict}
  val next=IdentityAssignment(row.id,row.revision,accepted?.personId,accepted?.sampleId,if(conflict)CLOUD_CONFLICT else source,if(accepted==null)"UNKNOWN"else "CLOUD_CANDIDATE",
   old?.revision?:1,generation,audioStart=row.startSample,audioEnd=row.endSample)
  if(old==null)return next
  if(old.copy(createdAt=next.createdAt)==next)return null
  return next.copy(revision=Math.addExact(old.revision,1))
 }
}
