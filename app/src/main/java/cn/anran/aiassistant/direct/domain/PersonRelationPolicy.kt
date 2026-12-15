package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonRelation

data class PersonRelationView(
 val row:PersonRelation,
 val other:Person,
 val otherToSelf:String,
 val selfToOther:String,
 val originalSelf:Person,
 val originalOther:Person,
 val grouped:Boolean=false,
){
 val fromMerge:Boolean get()=originalSelf.mergedInto!=null||originalOther.mergedInto!=null
}

object PersonRelationPolicy {
 fun labelValid(value:String)=value.trim().length in 1..60&&value.none{it.isISOControl()}

 fun create(id:String,self:String,other:String,otherToSelf:String,selfToOther:String,now:Long):PersonRelation{
  require(self!=other){"请选另一位人物"}
  require(labelValid(otherToSelf)&&labelValid(selfToOther)){"请填写两边的关系，每项 1–60 字"}
  return if(self<other)PersonRelation(id,self,other,otherToSelf.trim(),selfToOther.trim(),1,now,now)
  else PersonRelation(id,other,self,selfToOther.trim(),otherToSelf.trim(),1,now,now)
 }

 fun validate(row:PersonRelation){
  require(row.personA<row.personB&&row.revision in 1 until Int.MAX_VALUE&&row.createdAt>=0&&row.updatedAt>=row.createdAt)
  require(row.bToA==row.bToA.trim()&&labelValid(row.bToA)&&row.aToB==row.aToB.trim()&&labelValid(row.aToB))
 }

 fun display(self:String,people:List<Person>,rows:List<PersonRelation>):List<PersonRelationView>{
  val byId=people.associateBy{it.id}
  val parents=people.associate{it.id to it.mergedInto}
  val roots=mutableMapOf<String,Person?>()
  fun root(id:String):Person?=roots.getOrPut(id){
   if(byId[id]?.deleted!=false)null else byId[PersonGraph.resolve(id,parents)]?.takeUnless{it.deleted}
  }
  return rows.mapNotNull{row->
   val a=root(row.personA)?:return@mapNotNull null
   val b=root(row.personB)?:return@mapNotNull null
   if(a.id==b.id)return@mapNotNull null
   when(self){
    a.id->PersonRelationView(row,b,row.bToA,row.aToB,byId.getValue(row.personA),byId.getValue(row.personB))
    b.id->PersonRelationView(row,a,row.aToB,row.bToA,byId.getValue(row.personB),byId.getValue(row.personA))
    else->null
   }
  }
 }
}
