package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Entity(tableName="person_relations",indices=[
 Index(value=["personA","personB","bToA","aToB"],unique=true),
 Index(value=["personB"]),
])
data class PersonRelation(
 @PrimaryKey val id:String,
 val personA:String,
 val personB:String,
 val bToA:String,
 val aToB:String,
 val revision:Int,
 val createdAt:Long,
 val updatedAt:Long,
)

@Dao interface PersonRelationData {
 @Query("""SELECT r.* FROM person_relations r
  WHERE NOT EXISTS (SELECT 1 FROM person_relation_merges m WHERE m.sourceRelationId=r.id AND m.endedAt IS NULL)
  ORDER BY r.updatedAt DESC,r.id""")
 fun observe():Flow<List<PersonRelation>>

 @Query("SELECT * FROM person_relations WHERE id=:id")
 fun find(id:String):PersonRelation?

 @Query("SELECT id FROM person_relations WHERE personA=:a AND personB=:b AND bToA=:bToA AND aToB=:aToB")
 fun duplicate(a:String,b:String,bToA:String,aToB:String):String?

 @Query("SELECT * FROM person_relations WHERE personA IN (:ids) OR personB IN (:ids) ORDER BY id")
 fun involving(ids:List<String>):List<PersonRelation>

 @Insert fun add(row:PersonRelation)
 @Update fun update(row:PersonRelation)

 @Query("DELETE FROM person_relations WHERE id=:id")
 fun remove(id:String)

 @Query("DELETE FROM person_relations WHERE personA IN (:ids) OR personB IN (:ids)")
 fun removePeople(ids:List<String>)
}

@Entity(tableName="person_relation_events",indices=[
 Index(value=["relationId"]),
 Index(value=["candidateId"],unique=true),
 Index(value=["personA","personB"]),
 Index(value=["personB"]),
])
data class PersonRelationEvent(
 @PrimaryKey val id:String,
 val relationId:String?,
 val candidateId:String?,
 val factId:String?,
 val personA:String,
 val personB:String,
 val action:String,
 val beforeSnapshot:String?,
 val afterSnapshot:String?,
 val alternatives:String,
 val createdAt:Long,
)

data class PersonRelationHistory(
 @androidx.room.Embedded val event:PersonRelationEvent,
 val evidenceState:String?,
)

@Dao interface PersonRelationEventData {
 @Insert fun add(event:PersonRelationEvent)

 @Query("SELECT * FROM person_relation_events WHERE candidateId=:candidate")
 fun fromCandidate(candidate:String):PersonRelationEvent?

 @Query("""WITH RECURSIVE members(id) AS (
  SELECT :person UNION SELECT p.id FROM people p JOIN members m ON p.mergedInto=m.id WHERE p.deleted=0
  )
  SELECT e.*, f.evidenceState FROM person_relation_events e
  LEFT JOIN profile_facts f ON f.id=e.factId
  WHERE e.personA IN (SELECT id FROM members) OR e.personB IN (SELECT id FROM members)
  ORDER BY e.createdAt DESC,e.id DESC LIMIT :limit""")
 fun observe(person:String,limit:Int):Flow<List<PersonRelationHistory>>

 @Query("DELETE FROM person_relation_events WHERE personA IN (:ids) OR personB IN (:ids)")
 fun removePeople(ids:List<String>)
}
