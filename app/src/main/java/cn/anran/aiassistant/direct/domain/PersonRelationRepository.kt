package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonRelation
import cn.anran.aiassistant.direct.data.PersonRelationEvent
import cn.anran.aiassistant.direct.data.PersonRelationMerge
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.UUID

object PersonRelationRepository {
 fun save(context:Context,self:String,other:String,otherToSelf:String,selfToOther:String,existingId:String?,expectedRevision:Int?,generation:Long)=mutate(context,generation){store->
  requireActive(store,self,other)
  val dao=store.personRelations()
  val proposed=PersonRelationPolicy.create(existingId?:UUID.randomUUID().toString(),self,other,otherToSelf,selfToOther,System.currentTimeMillis())
  val same=dao.duplicate(proposed.personA,proposed.personB,proposed.bToA,proposed.aToB)
  require(same==null||same==existingId){
   if(same in store.personRelationMerges().hiddenIds())"这条关系已收起，请在关系归并记录中查看"else "这条关系已存在"
  }
  if(existingId==null){
   dao.add(proposed)
   record(store,"CREATED",null,proposed)
  }else{
   val old=dao.find(existingId)?:error("关系已移除，请重新打开")
   require(old.revision==expectedRevision&&old.personA==proposed.personA&&old.personB==proposed.personB){"关系资料已变化，请重新打开"}
   require(old.id !in store.personRelationMerges().hiddenIds()){"此关系已收起，请打开归并记录重新核对"}
   if(proposed.bToA==old.bToA&&proposed.aToB==old.aToB)return@mutate
   val next=proposed.copy(revision=Math.addExact(old.revision,1),createdAt=old.createdAt,updatedAt=maxOf(old.updatedAt,proposed.updatedAt))
   PersonRelationPolicy.validate(next)
   dao.update(next)
   store.personRelationMerges().endForRelation(old.id,next.updatedAt,RelationMergeEnding.RELATION_UPDATED.name)
   record(store,"EDITED",old,next)
  }
 }

 fun remove(context:Context,id:String,revision:Int,generation:Long)=mutate(context,generation){store->
  val dao=store.personRelations()
  val old=dao.find(id)?:error("关系已移除，请重新打开")
  require(old.revision==revision){"关系资料已变化，请重新打开"}
  requireActive(store,old.personA,old.personB)
  require(id !in store.personRelationMerges().hiddenIds()){"此关系已收起，请打开归并记录重新核对"}
  dao.remove(id)
  store.personRelationMerges().endForRelation(old.id,System.currentTimeMillis(),RelationMergeEnding.RELATION_REMOVED.name)
  record(store,"REMOVED",old,null)
 }

 fun merge(
  context:Context,self:Person,source:PersonRelationView,target:PersonRelationView,verified:Boolean,generation:Long,
 )=mutate(context,generation){store->
  require(verified&&source.row.id!=target.row.id&&source.other.id==target.other.id){"请核实两条关系描述的是同一对人物"}
  val options=reviewOptions(store,self,target.other)
  require(!source.grouped&&!target.grouped&&options.existing.containsAll(listOf(source,target))){"人物或关系已变化，请重新比较"}
  val merge=PersonRelationMergePolicy.create(UUID.randomUUID().toString(),self.id,target.other.id,source.row,target.row,System.currentTimeMillis())
  store.personRelationMerges().add(merge)
 }

 fun undoMerge(context:Context,seen:PersonRelationMerge,generation:Long)=mutate(context,generation){store->
  val merge=store.personRelationMerges().find(seen.id)
  require(merge==seen&&seen.endedAt==null){"归并已结束，请刷新记录"}
  val relations=store.personRelations()
  require(PersonRelationMergePolicy.snapshotsMatch(seen,relations.find(seen.sourceRelationId),relations.find(seen.targetRelationId))){"关系已变化，请重新打开记录"}
  val people=store.voices().allPeople()
  require(PersonRelationMergePolicy.scopeMatches(seen,roots(people))){"人物归属已变化，请重新打开记录"}
  require(store.personRelationMerges().end(seen.id,System.currentTimeMillis(),RelationMergeEnding.UNDONE.name)==1)
 }

 /** Called in the same transaction as changes to a person merge or its undo. */
 internal fun personScopeChanged(store:LocalStore,people:List<Person>){
  val dao=store.personRelationMerges()
  val active=dao.active()
  if(active.isEmpty())return
  val roots=roots(people)
  val time=System.currentTimeMillis()
  for(row in active)if(!PersonRelationMergePolicy.scopeMatches(row,roots)){
   dao.end(row.id,time,RelationMergeEnding.PERSON_SCOPE_CHANGED.name)
  }
 }

 private fun roots(people:List<Person>)=PersonRelationMergePolicy.roots(
  people.associate{it.id to it.mergedInto},people.filterNot{it.deleted}.map{it.id}.toSet(),
 )

 fun reviewOptions(context:Context,self:Person,other:Person,generation:Long):PersonRelationOptions{
  lateinit var value:PersonRelationOptions
  mutate(context,generation){store->value=reviewOptions(store,self,other)}
  return value
 }

 /** Called inside the same Room transaction as candidate acceptance. */
 internal fun reviewOptions(store:LocalStore,self:Person,other:Person):PersonRelationOptions{
  require(self.id!=other.id)
  for(seen in listOf(self,other)){
   val current=store.voices().person(seen.id)
   require(current!=null&&current.revision==seen.revision&&!current.deleted&&current.mergedInto==null){"PROFILE_RELATION_CHANGED"}
  }
  val people=store.voices().allPeople()
  val selfMembers=PersonRepository.members(self.id,people)
  val otherMembers=PersonRepository.members(other.id,people)
  val relevant=selfMembers.toList().chunked(400).flatMap(store.personRelations()::involving)
   .distinctBy{it.id}.filter{(it.personA in selfMembers&&it.personB in otherMembers)||(it.personB in selfMembers&&it.personA in otherMembers)}
  val grouped=store.personRelationMerges().hiddenIds().toSet()
  return PersonRelationOptions(PersonRelationPolicy.display(self.id,people,relevant.sortedBy{it.id}).map{view->
   if(view.row.id in grouped)view.copy(grouped=true)else view
  })
 }

 internal fun record(
  store:LocalStore,action:String,before:PersonRelation?,after:PersonRelation?,
  candidateId:String?=null,factId:String?=null,alternatives:String="[]",
 ){
  val pair=requireNotNull(after?:before)
  val event=PersonRelationEvent(
   UUID.randomUUID().toString(),pair.id.takeUnless{action=="RETAINED_CONFLICT"},candidateId,factId,
   pair.personA,pair.personB,action,before?.let(PersonRelationReviewPolicy::snapshot),
   after?.let(PersonRelationReviewPolicy::snapshot),alternatives,
   maxOf(System.currentTimeMillis(),before?.updatedAt?:0,after?.updatedAt?:0),
  )
  PersonRelationReviewPolicy.validate(event)
  store.personRelationEvents().add(event)
 }

 private fun mutate(context:Context,generation:Long,block:(LocalStore)->Unit)=OperationGate.shared{
  val store=LocalStore.get(context)
  store.runInTransaction{
   check(context.getSharedPreferences("settings",0).getLong("generation",0)==generation){"数据空间已变化，请重新打开人物页"}
   block(store)
  }
 }

 private fun requireActive(store:LocalStore,vararg ids:String){
  require(ids.all{id->store.voices().person(id)?.let{!it.deleted&&it.mergedInto==null}==true}){"人物已合并或移除，请重新打开资料"}
 }
}
