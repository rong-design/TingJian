package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** Observations about unavailable capture, never replacement PCM or transcription. */
@Entity(tableName="capture_gaps",indices=[Index(value=["logicalId"])])
data class CaptureGap(
 @PrimaryKey val id:String,val logicalId:String?,val beforeRecordingId:String?,val afterRecordingId:String?,
 val beforeSample:Long?,val afterSample:Long?,val reason:String,val startedAt:Long,val endedAt:Long?,
 val durationMs:Long?,val startElapsed:Long?,val endElapsed:Long?,val clockId:String?,val certainty:String,
 val state:String,val generation:Long,val revision:Int,val createdAt:Long
)
@Dao interface CaptureGapData {
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun put(row:CaptureGap)
 @Query("SELECT * FROM capture_gaps WHERE id=:id")fun find(id:String):CaptureGap?
 @Query("SELECT * FROM capture_gaps WHERE state='OPEN' LIMIT 1001")fun openRows():List<CaptureGap>
 @Query("SELECT * FROM capture_gaps WHERE beforeRecordingId=:recording OR afterRecordingId=:recording LIMIT 1001")fun anchored(recording:String):List<CaptureGap>
 @Query("SELECT * FROM capture_gaps WHERE generation=:generation AND (beforeRecordingId IN (:recordings) OR afterRecordingId IN (:recordings))")
 fun historyBoundaries(recordings:List<String>,generation:Long):List<CaptureGap>
 @Query("SELECT * FROM capture_gaps WHERE generation=:generation AND logicalId=:logical AND beforeRecordingId IS NULL AND afterRecordingId IS NULL LIMIT 1")
 fun unanchoredInConversation(logical:String,generation:Long):CaptureGap?
 @Query("SELECT * FROM capture_gaps ORDER BY startedAt DESC,id LIMIT 100")fun recent():Flow<List<CaptureGap>>
 // The diagnostic timeline also contains pauses, playback isolation and imported media gaps.
 // Do not apply its 100-row cap before selecting the user's local day.
 @Query("SELECT g.* FROM capture_gaps g LEFT JOIN recordings r ON g.beforeRecordingId=r.id "+
  "WHERE g.generation=:generation AND g.startedAt>=:start AND g.startedAt<:end AND g.state!='RESTORED_HISTORY' "+
  "AND g.reason NOT IN ('PAUSED','OUTPUT_CUE','LOCAL_OUTPUT','IMPORTED_TIMELINE_GAP') "+
  "AND (g.beforeRecordingId IS NULL OR (r.endReason NOT LIKE 'VOICE_SAMPLE%' AND r.endReason NOT LIKE 'IMPORTED%')) "+
  "ORDER BY g.startedAt DESC,g.id")
 fun guardDay(generation:Long,start:Long,end:Long):Flow<List<CaptureGap>>
 @Query("SELECT * FROM capture_gaps WHERE logicalId=:logical OR beforeRecordingId IN (SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical) OR afterRecordingId IN (SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical) ORDER BY startedAt,id LIMIT 1001")fun observe(logical:String):Flow<List<CaptureGap>>
 @Query("UPDATE capture_gaps SET state='UNKNOWN',certainty='PROCESS_UNKNOWN',durationMs=NULL,endElapsed=NULL,revision=revision+1 WHERE state='OPEN' AND (id!=:keep OR generation!=:generation)")fun orphan(keep:String,generation:Long)
}
