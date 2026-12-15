package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.PersonRelation
import cn.anran.aiassistant.direct.data.PersonRelationEvent
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONArray
import org.json.JSONObject

enum class RelationReviewDecision { ADD, LINK, KEEP }

data class PersonRelationOptions(val existing:List<PersonRelationView>){
 fun exact(proposed:PersonRelation):PersonRelation?=existing.asSequence().map{it.row}.firstOrNull{
  it.personA==proposed.personA&&it.personB==proposed.personB&&it.bToA==proposed.bToA&&it.aToB==proposed.aToB
 }

 fun decisions(proposed:PersonRelation):Set<RelationReviewDecision> = when{
  exact(proposed)!=null->setOf(RelationReviewDecision.LINK)
  existing.isEmpty()->setOf(RelationReviewDecision.ADD)
  else->setOf(RelationReviewDecision.KEEP,RelationReviewDecision.ADD)
 }
}

object PersonRelationReviewPolicy {
 private val snapshotKeys=setOf("id","personA","personB","bToA","aToB","revision","createdAt","updatedAt")

 fun snapshot(row:PersonRelation)=JSONObject().put("id",row.id).put("personA",row.personA)
  .put("personB",row.personB).put("bToA",row.bToA).put("aToB",row.aToB)
  .put("revision",row.revision).put("createdAt",row.createdAt).put("updatedAt",row.updatedAt)
  .toString()

 private fun number(raw:Any):Long{
  require(raw is Int||raw is Long)
  return (raw as Number).toLong()
 }

 fun relation(value:String):PersonRelation{
  ProfileCandidateCodec.validateJsonInput(value,4096)
  val json=JSONObject(value)
  require(json.keys().asSequence().toSet()==snapshotKeys)
  val revision=number(json.get("revision"))
  require(revision in 1L until Int.MAX_VALUE.toLong())
  return PersonRelation(
   BackupManifest.uuid(json.get("id") as String),BackupManifest.uuid(json.get("personA") as String),
   BackupManifest.uuid(json.get("personB") as String),json.get("bToA") as String,json.get("aToB") as String,
   revision.toInt(),number(json.get("createdAt")),number(json.get("updatedAt")),
  ).also(PersonRelationPolicy::validate)
 }

 /** Preserve the alternatives actually shown to the reviewer, without merged-source names. */
 fun alternatives(proposed:PersonRelation,self:String,options:PersonRelationOptions):String{
  val labels=options.existing.map{view->
   if(self==proposed.personA)view.otherToSelf to view.selfToOther else view.selfToOther to view.otherToSelf
  }.distinct()
  return JSONArray(labels.map{(b,a)->JSONArray(listOf(b,a))}).toString()
 }

 fun labels(value:String):List<Pair<String,String>>{
  ProfileCandidateCodec.validateJsonInput(value,65536)
  val rows=JSONArray(value)
  val labels=(0 until rows.length()).map{index->
   val pair=rows.getJSONArray(index)
   require(pair.length()==2)
   val b=pair.get(0) as String
   val a=pair.get(1) as String
   require(PersonRelationPolicy.labelValid(b)&&b==b.trim()&&PersonRelationPolicy.labelValid(a)&&a==a.trim())
   b to a
  }
  require(labels.size==labels.distinct().size)
  return labels
 }

 fun validate(event:PersonRelationEvent){
  listOfNotNull(event.id,event.relationId,event.candidateId,event.factId,event.personA,event.personB).forEach(BackupManifest::uuid)
  require(event.personA<event.personB&&event.createdAt>=0)
  val before=event.beforeSnapshot?.let(::relation)
  val after=event.afterSnapshot?.let(::relation)
  for(row in listOfNotNull(before,after)){
   require(row.personA==event.personA&&row.personB==event.personB&&row.updatedAt<=event.createdAt)
   require(event.relationId==null||row.id==event.relationId)
  }
  val alternatives=labels(event.alternatives)
  val sourced=event.action in setOf("ACCEPTED_CREATED","ACCEPTED_LINKED","RETAINED_CONFLICT")
  require(if(sourced)event.candidateId!=null&&event.factId!=null else event.candidateId==null&&event.factId==null&&alternatives.isEmpty())
  when(event.action){
   "CREATED","ACCEPTED_CREATED"->require(event.relationId!=null&&before==null&&after?.revision==1)
   "EDITED"->require(event.relationId!=null&&before!=null&&after!=null&&after.revision==Math.addExact(before.revision,1)&&before.createdAt==after.createdAt&&after.updatedAt>=before.updatedAt)
   "REMOVED"->require(event.relationId!=null&&before!=null&&after==null)
   "ACCEPTED_LINKED"->require(event.relationId!=null&&before==null&&after!=null&&alternatives.contains(after.bToA to after.aToB))
   "RETAINED_CONFLICT"->require(event.relationId==null&&before==null&&after?.revision==1&&alternatives.isNotEmpty())
   else->error("Unexpected relationship review action")
  }
 }

 fun fromMap(row:Map<String,Any?>)=PersonRelationEvent(
  row.getValue("id") as String,row["relationId"] as String?,row["candidateId"] as String?,row["factId"] as String?,
  row.getValue("personA") as String,row.getValue("personB") as String,row.getValue("action") as String,
  row["beforeSnapshot"] as String?,row["afterSnapshot"] as String?,row.getValue("alternatives") as String,
  number(requireNotNull(row["createdAt"])),
 ).also(::validate)
}
