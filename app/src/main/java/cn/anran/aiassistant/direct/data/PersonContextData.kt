package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="person_contexts")
data class PersonContext(@PrimaryKey val personId:String,val personRevision:Int,val fields:String,val allowCloudCandidate:Boolean,val revision:Int,val generation:Long,val state:String,val approvedAt:Long?,val createdAt:Long,val updatedAt:Long)
@Entity(tableName="person_context_revisions",indices=[Index(value=["personId"])])
data class PersonContextRevision(@PrimaryKey(autoGenerate=true)val id:Long=0,val personId:String,val revision:Int,val snapshot:String,val actor:String,val generation:Long,val createdAt:Long)
@Dao interface PersonContextData {
 @Query("SELECT COUNT(*) FROM person_contexts")fun count():Int
 @Query("SELECT * FROM person_contexts")fun all():List<PersonContext>
 @Query("SELECT * FROM person_contexts")fun observe():Flow<List<PersonContext>>
 @Query("SELECT * FROM person_contexts WHERE personId=:id")fun find(id:String):PersonContext?
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun put(row:PersonContext)
 @Insert fun revision(row:PersonContextRevision)
 @Query("SELECT * FROM person_context_revisions WHERE personId=:id ORDER BY revision DESC,id DESC LIMIT 50")fun history(id:String):Flow<List<PersonContextRevision>>
 @Query("UPDATE person_contexts SET state='STALE',updatedAt=:now WHERE personId IN (:ids) AND state='ENABLED'")fun stale(ids:List<String>,now:Long)
 @Query("DELETE FROM person_contexts WHERE personId IN (:ids)")fun remove(ids:List<String>)
 @Query("DELETE FROM person_context_revisions WHERE personId IN (:ids)")fun removeHistory(ids:List<String>)
}
