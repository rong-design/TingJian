package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.IdentityAssignment

internal data class VoiceClaim(val id:String,val start:Long,val end:Long,val person:String?,val reference:VoiceReference?=null,
 val mayCarry:Boolean=true)
internal data class VoiceAssessment(val conflicts:List<VoiceClaim>,val carry:VoiceClaim?)

/** Earlier local claims survive replacement of an utterance ID by file ASR. */
internal class VoiceClaims(claims:List<VoiceClaim>, private val locallyRejected:Map<String,IdentityAssignment> = emptyMap()){
 private val ordered=claims.sortedBy{it.start}
 fun references()=ordered.mapNotNull{it.reference}.distinct()
 private val furthest=LongArray(ordered.size)

 init{
  var end=0L
  for(index in ordered.indices){end=maxOf(end,ordered[index].end);furthest[index]=end}
 }

 fun rejectedPrior(row:Utterance, old:IdentityAssignment?):Boolean =
  old!=null && StreamVoiceReviewPolicy.requiresLocalReview(old.source) && locallyRejected[row.id]==old &&
   old.audioStart==row.startSample && old.audioEnd==row.endSample

 fun assess(row:Utterance,person:String?,knownConflict:Boolean=false):VoiceAssessment{
  var low=0
  var high=furthest.size
  while(low<high){
   val middle=(low+high) ushr 1
   if(furthest[middle]<=row.startSample)low=middle+1 else high=middle
  }
  val aligned=mutableListOf<VoiceClaim>()
  val exact=mutableListOf<VoiceClaim>()
  for(index in low until ordered.size){
   val claim=ordered[index]
   if(claim.start>=row.endSample)break
   val sameRange=claim.start==row.startSample&&claim.end==row.endSample
   if(claim.person==null&&!sameRange)continue
   val overlap=minOf(claim.end,row.endSample)-maxOf(claim.start,row.startSample)
   val shorter=minOf(claim.end-claim.start,row.endSample-row.startSample)
   if(overlap<SpeakerAttributionPolicy.MIN_SAMPLES||overlap.toDouble()/shorter<0.8)continue
   aligned+=claim
   if(sameRange&&claim.person!=null&&claim.mayCarry)exact+=claim
  }
  val carry=if(person==null)exact.firstOrNull()else null
  val expected=person?:carry?.person
  if(expected!=null&&aligned.any{it.person!=null&&it.person!=expected})return VoiceAssessment(aligned,null)
  if(knownConflict||aligned.any{it.person==null}){
   return VoiceAssessment(aligned.filter{it.start==row.startSample&&it.end==row.endSample},null)
  }
  return VoiceAssessment(emptyList(),carry)
 }

 companion object{
  /** Disjoint changes do not require validating samples in the space between them. */
  fun overlappingRows(prior:List<Utterance>,changed:List<Utterance>):List<Utterance>{
   val windows=changed.sortedBy{it.startSample}
   var first=0
   return prior.sortedBy{it.startSample}.filter{row->
    while(first<windows.size&&windows[first].endSample<=row.startSample)first++
    first<windows.size&&row.endSample>row.startSample&&row.endSample>windows[first].startSample
   }
  }
 }
}
