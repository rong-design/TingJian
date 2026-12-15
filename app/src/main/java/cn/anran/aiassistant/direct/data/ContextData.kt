package cn.anran.aiassistant.direct.data
import androidx.room.*
import kotlinx.coroutines.flow.Flow
@Entity(tableName="context_suggestions",indices=[Index(value=["runId"])])
data class ContextSuggestion(@PrimaryKey val id:String,val runId:String,val recordingId:String,val kind:String,val profileId:String,val sourceId:String,val sourceRevision:Int,val quote:String,val reason:String,val configRevision:Long,val generation:Long,val status:String="PENDING",val appliedRevision:Long?=null,val targetSelection:String="",val createdAt:Long=System.currentTimeMillis())
@Dao interface ContextData {
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(item:ContextSuggestion):Long
 @Update fun update(item:ContextSuggestion)
 @Query("SELECT * FROM context_suggestions WHERE generation=:generation AND recordingId=:recording AND configRevision=:revision AND kind=:kind AND status='PENDING' ORDER BY createdAt DESC LIMIT 100")
 fun observePending(recording:String,generation:Long,revision:Long,kind:String):Flow<List<ContextSuggestion>>
 @Query("SELECT * FROM context_suggestions WHERE generation=:generation AND recordingId=:recording AND configRevision=:revision AND runId=:run AND status='PENDING' ORDER BY createdAt DESC,kind,id")
 fun observePendingRun(recording:String,generation:Long,revision:Long,run:String):Flow<List<ContextSuggestion>>
 @Query("SELECT * FROM context_suggestions WHERE generation=:generation AND kind=:kind AND status='UNKNOWN_APPLY' ORDER BY createdAt DESC LIMIT 50")
 fun observeUnknown(generation:Long,kind:String):Flow<List<ContextSuggestion>>
 @Query("SELECT * FROM context_suggestions WHERE id=:id")fun find(id:String):ContextSuggestion?
 @Query("SELECT * FROM context_suggestions WHERE status='APPLYING'")fun interrupted():List<ContextSuggestion>
 @Query("UPDATE context_suggestions SET status='STALE' WHERE status='PENDING' AND (generation!=:generation OR configRevision!=:revision OR NOT EXISTS(SELECT 1 FROM utterances u WHERE u.id=context_suggestions.sourceId AND u.hidden=0 AND u.revision=context_suggestions.sourceRevision AND instr(COALESCE(u.overrideText,u.rawText),context_suggestions.quote)>0) OR NOT EXISTS(SELECT 1 FROM analysis_runs a WHERE a.id=context_suggestions.runId AND a.state='COMPLETE'))")fun reconcile(generation:Long,revision:Long)
}
