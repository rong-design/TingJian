package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName="person_relation_merges",indices=[
 Index(value=["sourceRelationId","endedAt"]),
 Index(value=["targetRelationId","endedAt"]),
 Index(value=["scopeA","scopeB","endedAt"]),
])
data class PersonRelationMerge(
 @PrimaryKey val id:String,
 val sourceRelationId:String,
 val targetRelationId:String,
 val scopeA:String,
 val scopeB:String,
 val sourceA:String,
 val sourceB:String,
 val targetA:String,
 val targetB:String,
 val sourceSnapshot:String,
 val targetSnapshot:String,
 val createdAt:Long,
 val endedAt:Long?=null,
 val ending:String?=null,
)

@Dao interface PersonRelationMergeData {
 @Insert fun add(row:PersonRelationMerge)

 @Query("SELECT * FROM person_relation_merges WHERE id=:id")
 fun find(id:String):PersonRelationMerge?

 @Query("SELECT * FROM person_relation_merges WHERE endedAt IS NULL")
 fun active():List<PersonRelationMerge>

 @Query("SELECT sourceRelationId FROM person_relation_merges WHERE endedAt IS NULL")
 fun hiddenIds():List<String>

 @Query("SELECT DISTINCT targetRelationId FROM person_relation_merges WHERE endedAt IS NULL")
 fun targets():Flow<List<String>>

 @Query("UPDATE person_relation_merges SET endedAt=MAX(createdAt,:time), ending=:reason WHERE id=:id AND endedAt IS NULL")
 fun end(id:String,time:Long,reason:String):Int

 @Query("""UPDATE person_relation_merges SET endedAt=MAX(createdAt,:time), ending=:reason
  WHERE endedAt IS NULL AND (sourceRelationId=:relation OR targetRelationId=:relation)""")
 fun endForRelation(relation:String,time:Long,reason:String)

 @Query("""WITH RECURSIVE members(id) AS (
  SELECT :person UNION SELECT p.id FROM people p JOIN members m ON p.mergedInto=m.id WHERE p.deleted=0
  )
  SELECT * FROM person_relation_merges
  WHERE scopeA IN (SELECT id FROM members) OR scopeB IN (SELECT id FROM members)
   OR sourceA IN (SELECT id FROM members) OR sourceB IN (SELECT id FROM members)
   OR targetA IN (SELECT id FROM members) OR targetB IN (SELECT id FROM members)
  ORDER BY createdAt DESC,id LIMIT :limit""")
 fun history(person:String,limit:Int):Flow<List<PersonRelationMerge>>

 @Query("""DELETE FROM person_relation_merges
  WHERE scopeA IN (:ids) OR scopeB IN (:ids) OR sourceA IN (:ids) OR sourceB IN (:ids)
   OR targetA IN (:ids) OR targetB IN (:ids)""")
 fun removePeople(ids:List<String>)
}
