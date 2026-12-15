package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance

internal sealed interface ConversationSpeaker {
 data class Person(val id:String):ConversationSpeaker
 data class Cluster(val recording:String,val epoch:String,val tag:Int,val continuityStart:Long=0,val providerTag:String?=null):ConversationSpeaker
 data class Isolated(val id:String):ConversationSpeaker
}

internal data class ReviewedTurn(val row:Utterance,val assignment:IdentityAssignment?,val batchConfirmed:Boolean=false) {
 fun protectedFromBatch(generation:Long):Boolean = assignment?.source=="HUMAN" &&
  (!batchConfirmed || assignment.personId==null || assignment.state!="CONFIRMED" ||
   !IdentityPolicy.manualAnchor(row,assignment,generation))
}
internal data class CorrectionScope(val logical:String,val generation:Long,val source:ReviewedTurn,
 val speaker:ConversationSpeaker?,val members:List<ReviewedTurn>,val protectedCount:Int=0) {
 val canBatch get()=speaker!=null && members.size>1 && source in members && members.none{it.protectedFromBatch(generation)}
}

internal fun Utterance.providerSpeaker():ConversationSpeaker.Cluster? =
 sourceSpeaker?.takeIf{final && !hidden && epoch.isNotBlank() && it.isNotBlank()}?.let{
  ConversationSpeaker.Cluster(recordingId,epoch,0,providerTag=it)
 }

internal object ConversationSpeakers {
 fun providerReview(logical:String,generation:Long,row:Utterance,transcript:List<Utterance>,
                    assignments:Map<String,IdentityAssignment>,batchReceipts:()->Set<String>):CorrectionScope {
  val speaker=row.providerSpeaker()
  val group=if(speaker==null)listOf(row) else transcript.filter{it.providerSpeaker()==speaker}
  val batch=if(speaker!=null && group.any{assignments[it.id]?.source=="HUMAN"})batchReceipts() else emptySet()
  fun reviewed(turn:Utterance)=ReviewedTurn(turn,assignments[turn.id],turn.id in batch)
  return review(logical,generation,reviewed(row),group.map(::reviewed)){speaker}
 }
 fun key(turn:ReviewedTurn,generation:Long,conflict:Boolean,canonical:(String)->String?,
         cloudPerson:(Utterance,IdentityAssignment,Boolean)->String?):ConversationSpeaker? {
  val (row,assignment)=turn
  if(!row.final||row.hidden||!TranscriptReducer.hasAudioAnchor(row))return null
  if(assignment?.source=="HUMAN"){
   if(!IdentityPolicy.manualAnchor(row,assignment,generation)||assignment.state!="CONFIRMED")return null
   return assignment.personId?.let(canonical)?.let(ConversationSpeaker::Person)
  }
  if(conflict||IdentityPolicy.cloudConflict(row,assignment,generation))return null
  if(assignment?.personId!=null)return cloudPerson(row,assignment,conflict)?.let(ConversationSpeaker::Person)
  if(!SpeakerAttribution.automatic(row,conflict)||row.epoch.isBlank())return null
  val tag=row.sourceSpeaker?.toIntOrNull()?.takeIf{it in 0..9999&&it.toString()==row.sourceSpeaker}?:return null
  return ConversationSpeaker.Cluster(row.recordingId,row.epoch,tag)
 }
 fun review(logical:String,generation:Long,source:ReviewedTurn,rows:List<ReviewedTurn>,
            key:(ReviewedTurn)->ConversationSpeaker?):CorrectionScope {
  val speaker=key(source)
  if(speaker==null || source.protectedFromBatch(generation))
   return CorrectionScope(logical,generation,source,null,listOf(source))
  val same=rows.filter{key(it)==speaker}
  val members=same.filterNot{it.protectedFromBatch(generation)}.sortedBy{it.row.id}
  check(source in members)
  return CorrectionScope(logical,generation,source,speaker,members,same.size-members.size)
 }
 /** A participant in part of a turn cannot identify the whole turn for a bulk human correction. */
 fun correctionKey(id:String,decision:HistorySpeakerDecision?):ConversationSpeaker? {
  val speaker=decision?.speaker ?: return null
  return if(!decision.automaticNameWithOverlap && (speaker is ConversationSpeaker.Person || decision.supportedGroup))
   speaker else ConversationSpeaker.Isolated(id)
 }
 fun matches(expected:CorrectionScope,current:CorrectionScope,all:Boolean):Boolean =
  expected.logical==current.logical&&expected.generation==current.generation&&expected.source==current.source&&
   (!all||(expected.canBatch&&current.canBatch&&expected.speaker==current.speaker&&
    expected.protectedCount==current.protectedCount&&expected.members==current.members))
 fun targets(expected:CorrectionScope,current:CorrectionScope,all:Boolean):List<ReviewedTurn>{
  require(matches(expected,current,all)){"发言人或应用范围已变化，请重新打开确认"}
  return if(all)current.members else listOf(current.source)
 }
}
