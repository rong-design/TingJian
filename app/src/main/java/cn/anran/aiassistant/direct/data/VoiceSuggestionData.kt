package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** A local proposal, never a cloud-registration job or a renewed consent. */
@Entity(tableName="voice_suggestions",indices=[Index(value=["recordingId"]),Index(value=["sampleId"],unique=true)])
data class VoiceSuggestion(
 @PrimaryKey val id:String,val utteranceId:String,val sourceRevision:Int,val assignmentRevision:Int,
 val personId:String,val consentVersion:Int,val consentAt:Long,val recordingId:String,
 val sourceStart:Long,val sourceEnd:Long,val startSample:Long,val endSample:Long,
 val generation:Long,val origin:String,val state:String,val quality:String="{}",val pcmHash:String="",
 val sampleId:String?=null,val reason:String?=null,val createdAt:Long=System.currentTimeMillis(),val updatedAt:Long=createdAt
)
@Dao interface VoiceSuggestionData {
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun add(row:VoiceSuggestion):Long
 @Update fun update(row:VoiceSuggestion)
 @Query("SELECT * FROM voice_suggestions WHERE id=:id")fun find(id:String):VoiceSuggestion?
 @Query("SELECT * FROM voice_suggestions WHERE sampleId=:id")fun forSample(id:String):VoiceSuggestion?
 @Query("SELECT * FROM voice_suggestions WHERE personId IN (:ids) ORDER BY createdAt DESC,id LIMIT 101")fun observe(ids:List<String>):Flow<List<VoiceSuggestion>>
 @Query("SELECT * FROM voice_suggestions WHERE recordingId=:recording AND state='WAITING_SEAL' ORDER BY createdAt,id LIMIT 101")fun waiting(recording:String):List<VoiceSuggestion>
 @Query("SELECT * FROM voice_suggestions WHERE recordingId=:recording AND generation=:generation AND state='READY'")fun readyForRecording(recording:String,generation:Long):List<VoiceSuggestion>
 @Query("SELECT DISTINCT recordingId FROM voice_suggestions WHERE state='WAITING_SEAL'")fun waitingRecordings():List<String>
 @Query("UPDATE voice_suggestions SET state='STALE',reason=:reason,updatedAt=:now WHERE utteranceId=:id AND state IN ('WAITING_SEAL','READY','ACCEPTED') AND (:reason!='HUMAN_ASSIGNMENT_CHANGED' OR origin!='HISTORY_SAMPLE_WINDOW')")fun invalidateSource(id:String,reason:String,now:Long)
 @Query("UPDATE voice_suggestions SET state='STALE',reason=:reason,updatedAt=:now WHERE personId IN (:ids) AND state IN ('WAITING_SEAL','READY','ACCEPTED')")fun invalidatePeople(ids:List<String>,reason:String,now:Long)
}
