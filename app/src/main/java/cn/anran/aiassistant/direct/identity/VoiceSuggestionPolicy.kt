package cn.anran.aiassistant.direct.identity

data class VoiceWindow(val start:Long,val end:Long)
data class VoiceSourceProof(
 val generation:Long,val sourceRevision:Int,val assignmentRevision:Int,val personId:String,
 val consentVersion:Int,val consentAt:Long,val sourceStart:Long,val sourceEnd:Long
)
object VoiceSuggestionPolicy {
 const val HISTORY_SAMPLE_WINDOW="HISTORY_SAMPLE_WINDOW"
 val activeStates=setOf("WAITING_SEAL","READY","ACCEPTED")
 val states=activeStates+setOf("QUALITY_REJECTED","DUPLICATE","UNAVAILABLE","STALE","DISMISSED","RESTORED_HISTORY")
 /** At most three local windows. Never pad a short turn or join across files. */
 fun windows(start:Long,end:Long):List<VoiceWindow>{
  if(start<0||end<start||end-start<80000)return emptyList()
  val size=minOf(240000L,end-start)
  return listOf(start,start+(end-start-size)/2,end-size).distinct().map{VoiceWindow(it,it+size)}
 }
 fun safe(window:VoiceWindow,overlaps:List<VoiceWindow>,boundaries:List<Long?>):Boolean {
  if(window.start<0||window.end<window.start||window.end-window.start !in 80000..480000)return false
  if(overlaps.any{it.start<window.end&&it.end>window.start})return false
  return boundaries.none{it==null||it<0||it>window.start&&it<window.end}
 }
 private fun sameSource(expected:VoiceSourceProof,actual:VoiceSourceProof,final:Boolean,hidden:Boolean,authorized:Boolean,unmerged:Boolean)=
  expected==actual&&expected.sourceRevision>=1&&expected.consentVersion>=1&&
   expected.generation>=0&&expected.consentAt>=0&&expected.personId.isNotBlank()&&windows(expected.sourceStart,expected.sourceEnd).isNotEmpty()&&
   final&&!hidden&&authorized&&unmerged
 fun current(expected:VoiceSourceProof,actual:VoiceSourceProof,final:Boolean,hidden:Boolean,human:Boolean,confirmed:Boolean,authorized:Boolean,unmerged:Boolean)=
  expected.assignmentRevision>=1&&human&&confirmed&&sameSource(expected,actual,final,hidden,authorized,unmerged)
 fun currentSampleWindow(expected:VoiceSourceProof,actual:VoiceSourceProof,final:Boolean,hidden:Boolean,authorized:Boolean,unmerged:Boolean)=
  expected.assignmentRevision==0&&sameSource(expected,actual,final,hidden,authorized,unmerged)
 fun mayRequest(currentConversation:Boolean,explicitHistory:Boolean)=currentConversation||explicitHistory
 fun mayAccept(state:String,sourceCurrent:Boolean,qualityEligible:Boolean,hashMatches:Boolean,duplicate:Boolean)=
  state=="READY"&&sourceCurrent&&qualityEligible&&hashMatches&&!duplicate
 fun sampleUsable(state:String,sourceCurrent:Boolean,linkedSample:String?,sample:String)=state=="ACCEPTED"&&sourceCurrent&&linkedSample==sample
 fun validateHistory(row:Map<String,Any?>){
  fun number(key:String):Long {val value=row[key];require(value is Int||value is Long);return (value as Number).toLong().also{require(it>=0)}}
  for(key in listOf("id","personId","recordingId")){val value=row[key] as String;require(java.util.UUID.fromString(value).toString()==value)}
  row["sampleId"]?.let{require(it is String&&java.util.UUID.fromString(it).toString()==it)}
  require((row["utteranceId"] as String).length in 1..512)
  for(key in listOf("sourceRevision","consentVersion"))require(number(key) in 1..Int.MAX_VALUE)
  if(row["origin"]==HISTORY_SAMPLE_WINDOW){
   require(number("assignmentRevision")==0L&&row["sampleId"]!=null&&row["state"] in setOf("ACCEPTED","STALE","DISMISSED","RESTORED_HISTORY"))
  }else require(number("assignmentRevision") in 1..Int.MAX_VALUE)
  for(key in listOf("generation","consentAt","createdAt","updatedAt"))number(key)
  val start=number("startSample");val end=number("endSample");val sourceStart=number("sourceStart");val sourceEnd=number("sourceEnd")
  require(start>=sourceStart&&end>=start&&end<=sourceEnd&&end-start in 80000..480000)
  require(row["state"] in states&&row["origin"] in setOf("LIVE_CORRECTION","HISTORY_EXPLICIT",HISTORY_SAMPLE_WINDOW))
  require((row["quality"] as String).length<=32768&&(row["reason"]==null||(row["reason"] as String).length<=160))
  require((row["pcmHash"] as String).let{it.isEmpty()||it.matches(Regex("[0-9a-f]{64}"))})
  if(row["state"]=="ACCEPTED")require(row["sampleId"]!=null)
 }
}
