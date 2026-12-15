package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import org.json.JSONObject

object ProfileRecordPolicy {
 const val RELATION_FIELD="relation"
 private fun integer(row:Map<String,Any?>,key:String):Long{val raw=row.getValue(key);require(raw is Int||raw is Long);return (raw as Number).toLong()}
 val fields=linkedMapOf("name" to "姓名事实","company" to "公司","position" to "职务","profession" to "职业","other_fact" to "其他明确事实")
 fun ticket(row:ProfileCandidateRecord):ProfileCandidateTicket=ProfileCandidateCodec.decode(row.snapshot).also{
  require(it.id==row.id&&it.generation==row.generation&&it.revision==row.revision&&it.state.name==row.state&&it.subjectId==row.subjectId&&it.acceptedFactId==row.acceptedFactId&&it.createdAt==row.createdAt&&it.lastEvidenceAt==row.lastEvidenceAt)
  require(row.dedupKey.matches(Regex("[0-9a-f]{64}"))&&row.runId.isNotBlank()&&row.runId.length<=256&&row.originKind in setOf("REALTIME","LOGICAL")&&row.modelRef.orEmpty().length<=256)
  if(it.state==ProfileCandidateState.SOURCE_DELETED)require(row.runId=="source-deleted:${row.id}"&&row.modelRef==null&&row.dedupKey==SummaryPolicy.hash(row.runId))
 }
 fun record(ticket:ProfileCandidateTicket,runId:String,origin:String,model:String?=null)=ProfileCandidateRecord(ticket.id,ticket.generation,ticket.revision,ticket.state.name,ticket.subjectId,ticket.acceptedFactId,ticket.createdAt,ticket.lastEvidenceAt,ProfileCandidateCodec.encode(ticket),ProfileCandidatePolicy.duplicateKey(ticket.proposal),runId,origin,model).also{this.ticket(it)}
 fun update(row:ProfileCandidateRecord,ticket:ProfileCandidateTicket)=row.copy(generation=ticket.generation,revision=ticket.revision,state=ticket.state.name,subjectId=ticket.subjectId,acceptedFactId=ticket.acceptedFactId,createdAt=ticket.createdAt,lastEvidenceAt=ticket.lastEvidenceAt,snapshot=ProfileCandidateCodec.encode(ticket)).also{this.ticket(it)}
 internal fun detach(row:ProfileCandidateRecord):ProfileCandidateRecord {
  val detached=ProfileCandidatePolicy.withoutSource(ticket(row));val marker="source-deleted:${row.id}"
  return update(row.copy(runId=marker,dedupKey=SummaryPolicy.hash(marker),modelRef=null),detached)
 }
 fun fact(row:ProfileFactRecord){require(row.id.isNotBlank()&&row.personId.isNotBlank()&&row.candidateId.isNotBlank()&&(row.fieldKey in fields||row.fieldKey==RELATION_FIELD)&&row.value.isNotBlank()&&row.value.length<=1200&&row.generation>=0&&row.revision in 1 until Int.MAX_VALUE&&row.evidenceState in setOf("VALID","CONFLICT","NEEDS_REVIEW","RESTORED_REVIEW","SOURCE_DELETED")&&row.createdAt>=0&&row.updatedAt>=row.createdAt)}
 fun review(row:ProfileReviewRecord){
  require(row.id.isNotBlank()&&row.candidateId.isNotBlank()&&row.generation>=0&&row.createdAt>=0&&row.actor in setOf("MODEL_PROPOSAL","HUMAN_ACCEPT","HUMAN_REJECT","ARCHIVE_30_DAYS","SOURCE_CHANGED","CONFLICT_DETECTED","HUMAN_ATTACH_EVIDENCE","HUMAN_REOPEN_HISTORY","HUMAN_REMOVE_FACT","HUMAN_EDIT_FACT","HUMAN_RESOLVE_CONFLICT","RESTORED_HISTORY"))
  for(raw in listOfNotNull(row.beforeSnapshot,row.afterSnapshot)){val value=ProfileCandidateCodec.decode(raw);require(value.id==row.candidateId)}
  ProfileCandidateCodec.validateJsonInput(row.provenance,65536)
  val proof=JSONObject(row.provenance);val proofKeys=proof.keys().asSequence().toSet();val required=setOf("before","after","fact_before","fact_after","checks");require(proofKeys.containsAll(required)&&proofKeys.all{it in required||it in setOf("linked_candidate_id","profile_change")})
  if(proof.has("profile_change"))ProfileAdoptionPolicy.validate(proof.getJSONObject("profile_change"))
  if(proof.has("linked_candidate_id"))require(proof.get("linked_candidate_id") is String&&proof.getString("linked_candidate_id").length in 1..512)
  require(!proof.isNull("after"))
  for(key in listOf("before","after"))if(!proof.isNull(key)){val item=proof.getJSONObject(key);require(item.keys().asSequence().toSet()==setOf("run_id","origin_kind","model_ref"));require(item.get("run_id") is String&&item.getString("run_id").length in 1..256&&item.getString("origin_kind") in setOf("REALTIME","LOGICAL"));if(!item.isNull("model_ref"))require(item.get("model_ref") is String&&item.getString("model_ref").length<=256)}
  for(key in listOf("fact_before","fact_after"))if(!proof.isNull(key)){val json=proof.getJSONObject(key);require(json.keys().asSequence().toSet()==setOf("id","personId","fieldKey","value","candidateId","generation","revision","evidenceState","deleted","createdAt","updatedAt"));val values=json.keys().asSequence().associateWith{if(json.isNull(it))null else json.get(it)};factFromMap(values)}
  if(!proof.isNull("checks")){val checks=proof.getJSONObject("checks");require(checks.keys().asSequence().toSet()==setOf("subject_verified","fact_based","not_sensitive","not_stable_trait","person_revision"));for(key in listOf("subject_verified","fact_based","not_sensitive","not_stable_trait"))require(checks.get(key) is Boolean);val version=checks.get("person_revision");require((version is Int||version is Long)&&(version as Number).toLong() in 1L until Int.MAX_VALUE.toLong())}
  if(row.actor=="HUMAN_ACCEPT"){
   val before=ProfileCandidateCodec.decode(requireNotNull(row.beforeSnapshot));val after=ProfileCandidateCodec.decode(row.afterSnapshot);require(before.state==ProfileCandidateState.PENDING&&after.state==ProfileCandidateState.ACCEPTED&&after.subjectId==row.personId&&after.acceptedFactId==row.factId)
   val checks=proof.getJSONObject("checks");require(listOf("subject_verified","fact_based","not_sensitive","not_stable_trait").all{checks.get(it)==true});val accepted=factFromMap(proof.getJSONObject("fact_after").let{json->json.keys().asSequence().associateWith{json.get(it)}});require(accepted.id==row.factId&&accepted.personId==row.personId&&accepted.candidateId==row.candidateId)
  }
  if(row.actor=="HUMAN_EDIT_FACT"){
   val checks=proof.getJSONObject("checks");require(listOf("subject_verified","fact_based","not_sensitive","not_stable_trait").all{checks.get(it)==true})
   fun read(key:String)=proof.getJSONObject(key).let{json->factFromMap(json.keys().asSequence().associateWith{json.get(it)})}
   val before=read("fact_before");val after=read("fact_after");require(before.id==after.id&&after.id==row.factId&&after.personId==row.personId&&before.personId==after.personId&&before.fieldKey==after.fieldKey&&after.candidateId==row.candidateId&&after.revision==Math.addExact(before.revision,1))
  }
 }
 fun fromMap(row:Map<String,Any?>):ProfileCandidateRecord{
  fun text(key:String)=row.getValue(key) as String
  fun number(key:String)=integer(row,key)
  return ProfileCandidateRecord(text("id"),number("generation"),number("revision").also{require(it in 1 until Int.MAX_VALUE)}.toInt(),text("state"),row["subjectId"] as String?,row["acceptedFactId"] as String?,number("createdAt"),number("lastEvidenceAt"),text("snapshot"),text("dedupKey"),text("runId"),text("originKind"),row["modelRef"] as String?).also{ticket(it)}
 }
 fun sanitizeCandidate(row:Map<String,Any?>,generation:Long):Map<String,Any?>{
  val original=fromMap(row);val restored=update(original,ProfileCandidatePolicy.restored(ticket(original),generation))
  return row.toMutableMap().apply{this["generation"]=restored.generation;this["revision"]=restored.revision;this["state"]=restored.state;this["acceptedFactId"]=null;this["snapshot"]=restored.snapshot}
 }
 fun factFromMap(row:Map<String,Any?>):ProfileFactRecord{
  fun text(key:String)=row.getValue(key) as String
  fun number(key:String)=integer(row,key)
  require(number("revision") in 1L until Int.MAX_VALUE.toLong()&&number("deleted") in 0L..1L)
  return ProfileFactRecord(text("id"),text("personId"),text("fieldKey"),text("value"),text("candidateId"),number("generation"),number("revision").toInt(),text("evidenceState"),number("deleted")==1L,number("createdAt"),number("updatedAt")).also{fact(it)}
 }
 fun reviewFromMap(row:Map<String,Any?>):ProfileReviewRecord=ProfileReviewRecord(row.getValue("id") as String,row.getValue("candidateId") as String,row["personId"] as String?,row["factId"] as String?,integer(row,"generation"),row.getValue("actor") as String,row["beforeSnapshot"] as String?,row.getValue("afterSnapshot") as String,integer(row,"createdAt"),row.getValue("provenance") as String).also{review(it)}
}
