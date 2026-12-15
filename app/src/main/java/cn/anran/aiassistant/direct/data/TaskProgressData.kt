package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName="task_progress_rules",indices=[Index(value=["generation","armedAt"])])
data class TaskProgressRule(
 @PrimaryKey val taskId:String,
 val generation:Long,
 val revision:Int,
 val allowStart:Boolean,
 val allowComplete:Boolean,
 val armedAt:Long?,
)

@Entity(tableName="task_progress_events",indices=[
 Index(value=["taskId","taskRevision"],unique=true),
 Index(value=["taskId","recordingId","audioStart","audioEnd"],unique=true),
])
data class TaskProgressEvent(
 @PrimaryKey val id:String,
 val taskId:String,
 val generation:Long,
 val taskRevision:Int,
 val ruleRevision:Int,
 val recordingId:String,
 val sourceId:String,
 val sourceRevision:Int,
 val audioStart:Long,
 val audioEnd:Long,
 val quote:String,
 val fromStatus:String,
 val toStatus:String,
 val createdAt:Long,
 val restored:Boolean=false,
)

data class TaskProgressEvidence(
 @Embedded val event:TaskProgressEvent,
 val current:Boolean,
)

@Dao interface TaskProgressData {
 @Query("SELECT * FROM task_progress_rules WHERE taskId=:id")
 fun rule(id:String):TaskProgressRule?

 @Query("SELECT * FROM task_progress_rules WHERE generation=:generation")
 fun observeRules(generation:Long):Flow<List<TaskProgressRule>>

 @Query("SELECT * FROM task_progress_rules WHERE generation=:generation AND armedAt IS NOT NULL AND armedAt<:openedAt")
 fun armed(generation:Long,openedAt:Long):List<TaskProgressRule>

 @Insert(onConflict=OnConflictStrategy.REPLACE) fun put(rule:TaskProgressRule)

 @Query("UPDATE task_progress_rules SET armedAt=NULL WHERE taskId=:id AND armedAt IS NOT NULL")
 fun disarm(id:String)

 @Insert(onConflict=OnConflictStrategy.IGNORE) fun add(event:TaskProgressEvent):Long

 @Query("""SELECT p.*, EXISTS(
  SELECT 1 FROM utterances u JOIN recordings r ON r.id=u.recordingId
  WHERE u.id=p.sourceId AND r.id=p.recordingId AND u.revision=p.sourceRevision
   AND u.hidden=0 AND u.final=1 AND u.startSample=p.audioStart AND u.endSample=p.audioEnd
   AND COALESCE(u.overrideText,u.rawText)=p.quote
  ) AS current FROM task_progress_events p WHERE p.taskId=:task ORDER BY p.taskRevision DESC""")
 fun timeline(task:String):Flow<List<TaskProgressEvidence>>
}
