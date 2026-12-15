package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.ProfileFactRecord

/** Resolve only the precise rows/person/value the user reviewed; preserve opposing history. */
object ProfileFactReviewPolicy {
 fun resolve(id:String,selectedRevision:Int,person:ProfileReviewPerson,personRevision:Int,expected:Map<String,Int>,facts:List<ProfileFactRecord>,generation:Long,sourceCurrent:Boolean,now:Long,retainedProfileConflict:Boolean=false):List<ProfileFactRecord>{
  require(facts.isNotEmpty()&&facts.size<=10000&&facts.map{it.id}.toSet().size==facts.size)
  facts.forEach{ProfileRecordPolicy.fact(it)}
  val selected=facts.single{it.id==id}
  require(selected.revision==selectedRevision&&selected.generation==generation&&!selected.deleted)
  require(person.id==selected.personId&&person.revision==personRevision&&person.revision in 1 until Int.MAX_VALUE&&!person.deleted&&person.mergedInto==null)
  require(facts.all{it.personId==selected.personId&&it.fieldKey==selected.fieldKey&&it.generation==generation&&!it.deleted})
  require(facts.associate{it.id to it.revision}==expected){"PROFILE_FACTS_CHANGED"}
  require(sourceCurrent){"PROFILE_SOURCE_CHANGED"};require(now>=0)
  return facts.mapNotNull{fact->
   val state=if(retainedProfileConflict){if(fact.id==id)"CONFLICT"else fact.evidenceState}else if(fact.id==id)"VALID"else if(selected.fieldKey!="other_fact"&&ProfileCandidatePolicy.normalized(fact.value)!=ProfileCandidatePolicy.normalized(selected.value))"NEEDS_REVIEW"else fact.evidenceState
   if(state==fact.evidenceState)null else fact.copy(evidenceState=state,revision=Math.addExact(fact.revision,1),updatedAt=maxOf(now,fact.updatedAt)).also{ProfileRecordPolicy.fact(it)}
  }
 }
}
