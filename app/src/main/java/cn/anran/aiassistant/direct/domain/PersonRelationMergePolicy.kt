package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.PersonRelation
import cn.anran.aiassistant.direct.data.PersonRelationMerge
import cn.anran.aiassistant.direct.maintenance.BackupManifest

enum class RelationMergeEnding { UNDONE, RELATION_UPDATED, RELATION_REMOVED, PERSON_SCOPE_CHANGED }

object PersonRelationMergePolicy {
 private fun pair(a:String,b:String):Pair<String,String>?=when{
  a<b->a to b
  b<a->b to a
  else->null
 }

 private fun projected(a:String,b:String,roots:Map<String,String>):Pair<String,String>?{
  val first=roots[a]?:return null
  val second=roots[b]?:return null
  return pair(first,second)
 }

 fun scopeMatches(row:PersonRelationMerge,roots:Map<String,String>):Boolean {
  val scope=row.scopeA to row.scopeB
  return projected(row.sourceA,row.sourceB,roots)==scope&&projected(row.targetA,row.targetB,roots)==scope
 }

 fun roots(parents:Map<String,String?>,live:Set<String>):Map<String,String> =
  live.associateWith{PersonGraph.resolve(it,parents)}.filterValues{it in live}

 fun create(id:String,self:String,other:String,source:PersonRelation,target:PersonRelation,now:Long):PersonRelationMerge{
  val (a,b)=requireNotNull(pair(self,other))
  return PersonRelationMerge(
   id,source.id,target.id,a,b,source.personA,source.personB,target.personA,target.personB,
   PersonRelationReviewPolicy.snapshot(source),PersonRelationReviewPolicy.snapshot(target),
   maxOf(now,source.updatedAt,target.updatedAt),
  ).also{snapshots(it)}
 }

 fun snapshots(row:PersonRelationMerge):Pair<PersonRelation,PersonRelation>{
  listOf(row.id,row.sourceRelationId,row.targetRelationId,row.scopeA,row.scopeB,row.sourceA,row.sourceB,row.targetA,row.targetB)
   .forEach(BackupManifest::uuid)
  require(row.scopeA<row.scopeB&&row.sourceRelationId!=row.targetRelationId)
  require((row.endedAt==null)==(row.ending==null))
  row.endedAt?.let{require(it>=row.createdAt);RelationMergeEnding.valueOf(requireNotNull(row.ending))}
  val source=PersonRelationReviewPolicy.relation(row.sourceSnapshot)
  val target=PersonRelationReviewPolicy.relation(row.targetSnapshot)
  require(source.id==row.sourceRelationId&&source.personA==row.sourceA&&source.personB==row.sourceB)
  require(target.id==row.targetRelationId&&target.personA==row.targetA&&target.personB==row.targetB)
  require(row.createdAt>=maxOf(source.updatedAt,target.updatedAt))
  return source to target
 }

 fun snapshotsMatch(row:PersonRelationMerge,source:PersonRelation?,target:PersonRelation?):Boolean{
  val (savedSource,savedTarget)=snapshots(row)
  return source==savedSource&&target==savedTarget
 }

 /** A relation may be the target of several older groups, with at most one outgoing edge. */
 fun acyclic(parents:Map<String,String>):Boolean {
  val visited=hashSetOf<String>()
  for(start in parents.keys){
   val path=hashSetOf<String>()
   var node=start
   while(node !in visited){
    if(!path.add(node))return false
    node=parents[node]?:break
   }
   visited.addAll(path)
  }
  return true
 }

 fun fromMap(row:Map<String,Any?>):PersonRelationMerge{
  fun text(key:String)=row.getValue(key) as String
  fun integer(value:Any):Long{
   require(value is Int||value is Long)
   return (value as Number).toLong()
  }
  return PersonRelationMerge(
   text("id"),text("sourceRelationId"),text("targetRelationId"),text("scopeA"),text("scopeB"),
   text("sourceA"),text("sourceB"),text("targetA"),text("targetB"),text("sourceSnapshot"),text("targetSnapshot"),
   integer(row.getValue("createdAt")!!),row["endedAt"]?.let(::integer),row["ending"] as String?,
  ).also{snapshots(it)}
 }
}
