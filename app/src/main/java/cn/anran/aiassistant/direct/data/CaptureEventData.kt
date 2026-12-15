package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="capture_events",indices=[Index(value=["recordingId","observedAt"]),Index(value=["runId","sequence"],unique=true),Index(value=["generation","observedAt"])])
data class CaptureEvent(
 @PrimaryKey val id:String,val generation:Long,val runId:String,val sequence:Long,val clockId:String,
 val observedAt:Long,val elapsedAt:Long,val kind:String,val mode:String,val recordingId:String?,val logicalId:String?,
 val samples:Long?,val anchor:String,val detail:String,val omittedBefore:Long,val scope:String="LIVE"
)
@Dao interface CaptureEventData {
 @Query("SELECT EXISTS(SELECT 1 FROM capture_events WHERE id=:id AND generation=:generation AND scope='LIVE' AND kind IN ('SAMPLE_AUDITION_START','ASSISTANT_STREAM_START'))")
 fun hasLivePlaybackExposure(id:String,generation:Long):Boolean
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(row:CaptureEvent):Long
 @Query("UPDATE capture_events SET samples=:end WHERE id=:id AND kind='ASSISTANT_TAIL_PREFIX' AND samples=0 AND scope='LIVE'")
 fun closeAssistantTail(id:String,end:Long):Int
 @Query("DELETE FROM capture_events WHERE id=:id AND kind='ASSISTANT_TAIL_PREFIX' AND samples=0 AND scope='LIVE'")
 fun removeEmptyAssistantTail(id:String):Int
 @Query("SELECT * FROM capture_events WHERE kind='ASSISTANT_TAIL_PREFIX' AND recordingId=:recording AND logicalId=:logical AND generation=:generation AND anchor='ATTACHED'")
 fun assistantTails(recording:String,logical:String,generation:Long):List<CaptureEvent>
 @Query("SELECT * FROM capture_events WHERE kind='ASSISTANT_ECHO_CONFIRMED' AND recordingId=:recording AND generation=:generation AND anchor='ATTACHED' AND scope='LIVE' AND samples>:start ORDER BY samples LIMIT 201")
 fun assistantEchoes(recording:String,generation:Long,start:Long):List<CaptureEvent>
 @Query("UPDATE capture_events SET samples=:end,detail=:detail WHERE id=:id AND kind='ASSISTANT_ECHO_CONFIRMED' AND scope='LIVE' AND samples<=:end AND detail!=:detail")
 fun extendAssistantEcho(id:String,end:Long,detail:String):Int
 @Query("SELECT * FROM capture_events ORDER BY observedAt DESC,runId,sequence DESC LIMIT 1001")fun recent():Flow<List<CaptureEvent>>
 @Query("SELECT * FROM capture_events WHERE logicalId=:logical ORDER BY observedAt DESC,runId,sequence DESC LIMIT 1001")fun logical(logical:String):Flow<List<CaptureEvent>>
}
