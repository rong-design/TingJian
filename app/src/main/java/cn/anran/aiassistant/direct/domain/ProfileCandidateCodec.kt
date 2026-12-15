package cn.anran.aiassistant.direct.domain

import org.json.JSONArray
import org.json.JSONObject

/** Versioned local storage/audit snapshot, never a provider request or permission receipt. */
object ProfileCandidateCodec {
 const val MAX_BYTES=32768
 private val ticketKeys=setOf("version","id","generation","revision","proposal","state","created_at","last_evidence_at","subject_id","accepted_fact_id")
 private val proposalKeys=setOf("text","evidence")
 private val evidenceKeys=setOf("source_id","recording_id","revision","quote")
 private fun keys(value:JSONObject)=value.keys().asSequence().toSet()
 private fun exact(value:JSONObject,expected:Set<String>){require(keys(value)==expected)}
 private fun text(value:JSONObject,key:String):String{val raw=value.get(key);require(raw is String);return raw}
 private fun optional(value:JSONObject,key:String):String?{val raw=value.get(key);return if(raw===JSONObject.NULL)null else text(value,key)}
 private fun number(value:JSONObject,key:String):Long{val raw=value.get(key);require(raw is Int||raw is Long);return (raw as Number).toLong()}
 private fun revision(value:JSONObject,key:String):Int=number(value,key).also{require(it in 1L until Int.MAX_VALUE.toLong())}.toInt()
 private fun boundedStructure(raw:String){
  var depth=0;var quoted=false;var escaped=false
  for(char in raw){
   if(quoted){if(escaped)escaped=false else if(char=='\\')escaped=true else if(char=='"')quoted=false}
   else when(char){'"'->quoted=true;'[','{'->{depth++;require(depth<=8)};']','}'->{depth--;require(depth>=0)}}
  }
  require(depth==0&&!quoted)
 }
 fun validateJsonInput(raw:String,maxBytes:Int=MAX_BYTES){require(maxBytes in 1..131072&&raw.toByteArray(Charsets.UTF_8).size in 1..maxBytes);boundedStructure(raw)}
 fun proposal(value:ProfileProposal):JSONObject{
  ProfileCandidatePolicy.validate(value)
  return JSONObject().put("text",value.text).put("evidence",JSONArray(value.evidence.map{ref->JSONObject().put("source_id",ref.sourceId).put("recording_id",ref.recordingId).put("revision",ref.revision).put("quote",ref.quote)}))
 }
 fun parseProposal(value:JSONObject):ProfileProposal{
  exact(value,proposalKeys);val evidence=value.get("evidence");require(evidence is JSONArray&&evidence.length() in 1..3)
  return ProfileProposal(text(value,"text"),(0 until evidence.length()).map{i->val ref=evidence.getJSONObject(i);exact(ref,evidenceKeys);ProfileEvidence(text(ref,"source_id"),text(ref,"recording_id"),revision(ref,"revision"),text(ref,"quote"))}).also{ProfileCandidatePolicy.validate(it)}
 }
 fun encode(ticket:ProfileCandidateTicket):String{
  ProfileCandidatePolicy.validateSnapshot(ticket)
  val value=if(ticket.state==ProfileCandidateState.SOURCE_DELETED)JSONObject().put("text",ticket.proposal.text).put("evidence",JSONArray())else proposal(ticket.proposal)
  return JSONObject().put("version",1).put("id",ticket.id).put("generation",ticket.generation).put("revision",ticket.revision).put("proposal",value).put("state",ticket.state.name).put("created_at",ticket.createdAt).put("last_evidence_at",ticket.lastEvidenceAt).put("subject_id",ticket.subjectId?:JSONObject.NULL).put("accepted_fact_id",ticket.acceptedFactId?:JSONObject.NULL).toString().also{require(it.toByteArray(Charsets.UTF_8).size<=MAX_BYTES)}
 }
 fun decode(raw:String):ProfileCandidateTicket{
  validateJsonInput(raw)
  val value=JSONObject(raw);exact(value,ticketKeys);require(number(value,"version")==1L)
  val state=ProfileCandidateState.valueOf(text(value,"state"));val rawProposal=value.getJSONObject("proposal")
  val decoded=if(state==ProfileCandidateState.SOURCE_DELETED){exact(rawProposal,proposalKeys);require(rawProposal.getJSONArray("evidence").length()==0);ProfileProposal(text(rawProposal,"text"),emptyList())}else parseProposal(rawProposal)
  return ProfileCandidateTicket(text(value,"id"),number(value,"generation"),revision(value,"revision"),decoded,state,number(value,"created_at"),number(value,"last_evidence_at"),optional(value,"subject_id"),optional(value,"accepted_fact_id")).also{ProfileCandidatePolicy.validateSnapshot(it)}
 }
}
