package cn.anran.aiassistant.direct.domain

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Text evidence only: an ASR speaker label never identifies the subject of a claim. */
data class ProfileEvidence(val sourceId:String,val recordingId:String,val revision:Int,val quote:String)
data class ProfileEvidenceSource(val sourceId:String,val recordingId:String,val revision:Int,val text:String,val generation:Long,val final:Boolean=true,val hidden:Boolean=false)
data class ProfileProposal(val text:String,val evidence:List<ProfileEvidence>)
enum class ProfileCandidateState { PENDING,ACCEPTED,REJECTED,ARCHIVED,STALE,RESTORED_REVIEW,SOURCE_DELETED }
data class ProfileCandidateTicket(
 val id:String,val generation:Long,val revision:Int,val proposal:ProfileProposal,
 val state:ProfileCandidateState,val createdAt:Long,val lastEvidenceAt:Long,
 val subjectId:String?=null,val acceptedFactId:String?=null,
)
/** All four checks must come from the review UI, never from a model's claimed confidence. */
data class ProfileReviewAttestation(val subjectVerified:Boolean,val factBased:Boolean,val notSensitive:Boolean,val notStableTrait:Boolean)
data class ProfileReviewPerson(val id:String,val revision:Int,val deleted:Boolean=false,val mergedInto:String?=null)
data class ProfileConfirmedValue(val id:String,val personId:String,val fieldKey:String,val value:String,val generation:Long,val revision:Int,val active:Boolean=true)
/** Persist priorProposal in immutable evidence history together with the new ticket. */
data class ProfileProofUpdate(val ticket:ProfileCandidateTicket,val priorProposal:ProfileProposal?,val addedEvidence:List<ProfileEvidence>)

/**
 * Pure business rules for PPL-003/004. Callers must persist the ticket, confirmed fact,
 * evidence and review history in ONE guarded transaction. This object does not grant
 * cloud/background/biometric permission and does not mutate a Person profile.
 */
object ProfileCandidatePolicy {
 const val ARCHIVE_AFTER_MS=30L*24*60*60*1000
 internal const val DELETED_SOURCE_TEXT="原会话已删除"
 private fun identifier(value:String)=value.isNotBlank()&&value.length<=512&&!value.any{it=='\u0000'||it=='\r'||it=='\n'}
 fun normalized(value:String)=Normalizer.normalize(value,Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT).replace(Regex("\\s+")," ")
 fun validate(proposal:ProfileProposal){
  require(proposal.text.isNotBlank()&&proposal.text.length<=1200&&!proposal.text.contains('\u0000'))
  require(proposal.evidence.size in 1..3&&proposal.evidence.distinct().size==proposal.evidence.size)
  proposal.evidence.forEach{require(identifier(it.sourceId)&&identifier(it.recordingId)&&it.revision in 1 until Int.MAX_VALUE&&it.quote.isNotBlank()&&it.quote.length<=1200&&!it.quote.contains('\u0000'))}
 }
 private fun validate(ticket:ProfileCandidateTicket){
  if(ticket.state==ProfileCandidateState.SOURCE_DELETED){
   require(ticket.proposal.text==DELETED_SOURCE_TEXT&&ticket.proposal.evidence.isEmpty()&&ticket.subjectId!=null)
  }else validate(ticket.proposal)
  require(identifier(ticket.id)&&ticket.generation>=0&&ticket.revision in 1 until Int.MAX_VALUE)
  require(ticket.createdAt>=0&&ticket.lastEvidenceAt>=ticket.createdAt)
  require(ticket.subjectId==null||identifier(ticket.subjectId))
  require(ticket.acceptedFactId==null||identifier(ticket.acceptedFactId))
  require((ticket.state==ProfileCandidateState.ACCEPTED)==(ticket.acceptedFactId!=null))
  if(ticket.state==ProfileCandidateState.ACCEPTED)require(ticket.subjectId!=null)
 }
 fun validateSnapshot(ticket:ProfileCandidateTicket)=validate(ticket)
 internal fun withoutSource(ticket:ProfileCandidateTicket):ProfileCandidateTicket {
  validate(ticket)
  require(ticket.subjectId!=null)
  if(ticket.state==ProfileCandidateState.SOURCE_DELETED)return ticket
  return ticket.copy(state=ProfileCandidateState.SOURCE_DELETED,revision=nextRevision(ticket),acceptedFactId=null,
   proposal=ProfileProposal(DELETED_SOURCE_TEXT,emptyList())).also(::validate)
 }
 fun evidenceCurrent(proposal:ProfileProposal,sources:List<ProfileEvidenceSource>,generation:Long):Boolean=runCatching{
  validate(proposal);require(generation>=0&&sources.size<=20000)
  val byId=sources.groupBy{it.sourceId}
  proposal.evidence.all{ref->
   // Ambiguous IDs, wrong recording/revision, drafts, hidden rows and old generations fail closed.
   val source=byId[ref.sourceId]?.singleOrNull()
   source!=null&&source.recordingId==ref.recordingId&&source.revision==ref.revision&&source.generation==generation&&source.final&&!source.hidden&&source.text.contains(ref.quote)
  }
 }.getOrDefault(false)
 /** Narrow deduplication only. Different sources/quotes/people are not semantic duplicates. */
 fun duplicateKey(proposal:ProfileProposal):String{
  validate(proposal);val digest=MessageDigest.getInstance("SHA-256")
  fun append(value:String){val bytes=value.toByteArray(StandardCharsets.UTF_8);digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array());digest.update(bytes)}
  append("profile-candidate-v1");append(normalized(proposal.text))
  proposal.evidence.sortedWith(compareBy<ProfileEvidence>({it.recordingId},{it.sourceId},{it.revision},{it.quote})).forEach{append(it.recordingId);append(it.sourceId);append(it.revision.toString());append(it.quote)}
  return digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
 }
 fun create(id:String,proposal:ProfileProposal,sources:List<ProfileEvidenceSource>,generation:Long,now:Long):ProfileCandidateTicket{
  require(evidenceCurrent(proposal,sources,generation)&&now>=0)
  return ProfileCandidateTicket(id,generation,1,proposal.copy(evidence=proposal.evidence.toList()),ProfileCandidateState.PENDING,now,now).also{validate(it)}
 }
 private fun current(ticket:ProfileCandidateTicket,expectedRevision:Int,generation:Long){
  validate(ticket);require(ticket.revision==expectedRevision&&ticket.generation==generation)
 }
 private fun nextRevision(ticket:ProfileCandidateTicket):Int{require(ticket.revision<Int.MAX_VALUE-1);return ticket.revision+1}
 private fun next(ticket:ProfileCandidateTicket,state:ProfileCandidateState)=ticket.copy(state=state,revision=nextRevision(ticket))
 fun reject(ticket:ProfileCandidateTicket,expectedRevision:Int,generation:Long):ProfileCandidateTicket{
  current(ticket,expectedRevision,generation);require(ticket.state in setOf(ProfileCandidateState.PENDING,ProfileCandidateState.ARCHIVED,ProfileCandidateState.STALE,ProfileCandidateState.RESTORED_REVIEW))
  return next(ticket,ProfileCandidateState.REJECTED)
 }
 fun archiveDue(ticket:ProfileCandidateTicket,now:Long,lastHumanReviewAt:Long?=null):ProfileCandidateTicket{
  validate(ticket)
  require(lastHumanReviewAt==null||lastHumanReviewAt>=0)
  val since=maxOf(ticket.lastEvidenceAt,lastHumanReviewAt?:ticket.lastEvidenceAt)
  // Subtraction is safe for nonnegative ordered timestamps; a wall-clock rollback never ages a row.
  return if(ticket.state==ProfileCandidateState.PENDING&&now>=since&&now-since>=ARCHIVE_AFTER_MS)next(ticket,ProfileCandidateState.ARCHIVED)else ticket
 }
 fun invalidate(ticket:ProfileCandidateTicket):ProfileCandidateTicket{
  validate(ticket)
  // Confirmed facts retain their human decisions; their separate evidence state must be marked NEEDS_REVIEW.
  return if(ticket.state in setOf(ProfileCandidateState.PENDING,ProfileCandidateState.ARCHIVED,ProfileCandidateState.RESTORED_REVIEW))next(ticket,ProfileCandidateState.STALE)else ticket
 }
 /**
  * Explicitly attach proof to this candidate after verifying the subject. Matching text alone
  * cannot join unknown people. New independent evidence can reopen an archived/stale row;
  * rejected/accepted rows retain the human decision and need a separate review action.
  */
 fun attachEvidence(ticket:ProfileCandidateTicket,proposal:ProfileProposal,subjectId:String,subjectVerified:Boolean,seenEvidence:Set<ProfileEvidence>,sources:List<ProfileEvidenceSource>,expectedRevision:Int,generation:Long,now:Long):ProfileProofUpdate{
  current(ticket,expectedRevision,generation);require(subjectVerified&&identifier(subjectId)&&now>=ticket.lastEvidenceAt)
  require(ticket.state in setOf(ProfileCandidateState.PENDING,ProfileCandidateState.ARCHIVED,ProfileCandidateState.STALE))
  require(ticket.subjectId==null||ticket.subjectId==subjectId)
  require(normalized(ticket.proposal.text)==normalized(proposal.text)&&evidenceCurrent(proposal,sources,generation))
  require(seenEvidence.containsAll(ticket.proposal.evidence))
  val added=proposal.evidence.filter{it !in seenEvidence}
  if(added.isEmpty())return ProfileProofUpdate(ticket,null,emptyList())
  // Three citations is the per-model-item contract, never a lifetime evidence cap.
  // The repository must append priorProposal to a separate history in the same transaction.
  val updated=next(ticket,ProfileCandidateState.PENDING).copy(subjectId=subjectId,proposal=proposal.copy(evidence=proposal.evidence.toList()),lastEvidenceAt=now)
  validate(updated);return ProfileProofUpdate(updated,ticket.proposal,added.toList())
 }
 /** Source corrections require a fresh proposal; they do not make old proof current. */
 fun accept(ticket:ProfileCandidateTicket,person:ProfileReviewPerson,expectedPersonRevision:Int,factId:String,attestation:ProfileReviewAttestation,sources:List<ProfileEvidenceSource>,expectedRevision:Int,generation:Long):ProfileCandidateTicket{
  current(ticket,expectedRevision,generation)
  require(ticket.state==ProfileCandidateState.PENDING&&evidenceCurrent(ticket.proposal,sources,generation))
  require(identifier(person.id)&&!person.deleted&&person.mergedInto==null&&person.revision==expectedPersonRevision&&person.revision in 1 until Int.MAX_VALUE&&identifier(factId))
  require(ticket.subjectId==null||ticket.subjectId==person.id)
  require(attestation.subjectVerified&&attestation.factBased&&attestation.notSensitive&&attestation.notStableTrait)
  return next(ticket,ProfileCandidateState.ACCEPTED).copy(subjectId=person.id,acceptedFactId=factId).also{validate(it)}
 }
 /** A restored decision remains historical; no accepted status, inference or permission is replayed. */
 fun restored(ticket:ProfileCandidateTicket,newGeneration:Long):ProfileCandidateTicket{
  validate(ticket);require(newGeneration>=0)
  val state=when(ticket.state){ProfileCandidateState.REJECTED,ProfileCandidateState.SOURCE_DELETED->ticket.state;else->ProfileCandidateState.RESTORED_REVIEW}
  return ticket.copy(generation=newGeneration,state=state,acceptedFactId=null,revision=nextRevision(ticket))
 }
 fun reopenRestored(ticket:ProfileCandidateTicket,subjectVerified:Boolean,sources:List<ProfileEvidenceSource>,expectedRevision:Int,generation:Long):ProfileCandidateTicket{
  current(ticket,expectedRevision,generation);require(ticket.state==ProfileCandidateState.RESTORED_REVIEW&&subjectVerified&&evidenceCurrent(ticket.proposal,sources,generation))
  return next(ticket,ProfileCandidateState.PENDING)
 }
 fun reopenStale(ticket:ProfileCandidateTicket,subjectVerified:Boolean,sources:List<ProfileEvidenceSource>,expectedRevision:Int,generation:Long):ProfileCandidateTicket{
  current(ticket,expectedRevision,generation);require(ticket.state==ProfileCandidateState.STALE&&subjectVerified&&evidenceCurrent(ticket.proposal,sources,generation))
  return next(ticket,ProfileCandidateState.PENDING)
 }
 /** Human-selected fields only. Return conflicting rows; never overwrite them or decide which is true. */
 fun conflicts(personId:String,fieldKey:String,value:String,generation:Long,facts:List<ProfileConfirmedValue>):List<ProfileConfirmedValue>{
  require(identifier(personId)&&fieldKey.matches(Regex("[a-z][a-z0-9_]{0,63}"))&&value.isNotBlank()&&value.length<=1200&&generation>=0&&facts.size<=10000)
  return facts.filter{it.personId==personId&&it.fieldKey==fieldKey&&it.generation==generation&&it.active&&normalized(it.value)!=normalized(value)}
 }
}
