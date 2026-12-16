package cn.anran.aiassistant.direct.data
import androidx.room.*
import kotlinx.coroutines.flow.Flow
/** Operational commit marker; excluded from business backups and never rolled back by import. */
@Entity(tableName="local_meta") data class LocalMeta(@PrimaryKey val id:String,val value:String)
@Dao interface LocalMetaData {
 @Query("SELECT value FROM local_meta WHERE id=:id")fun value(id:String):String?
 @Query("SELECT value FROM local_meta WHERE id=:id")fun observeValue(id:String):Flow<String?>
 @Query("SELECT * FROM local_meta WHERE id IN (:ids)")fun values(ids:List<String>):List<LocalMeta>
 @Query("SELECT COUNT(*) FROM local_meta WHERE (id>=:first AND id<:firstEnd) OR (id>=:second AND id<:secondEnd)")
 fun observeOperationalCount(first:String,firstEnd:String,second:String,secondEnd:String):Flow<Int>
 @Query("SELECT id FROM local_meta WHERE id>=:start AND id<:end AND id>:after AND value LIKE 'pending:%' ORDER BY id LIMIT 100")
 fun pendingOperationalIntents(start:String,end:String,after:String):List<String>
 @Query("SELECT id FROM local_meta WHERE id>=:start AND id<:end AND id>:after ORDER BY id LIMIT 100")
 fun operationalKeys(start:String,end:String,after:String):List<String>
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun put(value:LocalMeta)
 @Query("DELETE FROM local_meta WHERE id=:id")fun remove(id:String)
 @Query("DELETE FROM local_meta WHERE id>=:start AND id<:end")fun removeOperationalRange(start:String,end:String)
}
