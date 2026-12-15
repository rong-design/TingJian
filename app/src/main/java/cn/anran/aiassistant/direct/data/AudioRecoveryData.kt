package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="audio_recoveries",indices=[Index(value=["recordingId"]),Index(value=["state","generation"])])
data class AudioRecoveryReceipt(
 @PrimaryKey val id:String,val recordingId:String?,val targetRecordingId:String?,val sourceRelative:String?,
 val sourceBytes:Long,val sourceModifiedAt:Long,val sourceSha256:String,val headerHex:String,val tailHex:String,
 val samples:Long,val copySha256:String?,val mode:String,val state:String,val generation:Long,
 val timeBasis:String,val evidence:String="{}",val error:String?=null,val reviewedAt:Long?=null,
 val createdAt:Long=System.currentTimeMillis(),val updatedAt:Long=createdAt
)
@Dao interface AudioRecoveryData {
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun add(row:AudioRecoveryReceipt):Long
 @Update fun update(row:AudioRecoveryReceipt)
 @Query("SELECT * FROM audio_recoveries WHERE id=:id")fun find(id:String):AudioRecoveryReceipt?
 @Query("SELECT * FROM audio_recoveries WHERE generation=:generation AND sourceRelative=:relative AND sourceSha256=:sha AND mode='USER_ORPHAN' AND state='COMMITTED' ORDER BY createdAt,id LIMIT 1")fun sourceMatch(relative:String,sha:String,generation:Long):AudioRecoveryReceipt?
 @Query("SELECT * FROM audio_recoveries WHERE recordingId=:id AND generation=:generation AND state IN ('PLANNED','COPY_VERIFIED','COMMITTED','DEFERRED') ORDER BY updatedAt DESC")fun forRecording(id:String,generation:Long):List<AudioRecoveryReceipt>
 @Query("SELECT * FROM audio_recoveries WHERE state IN ('PLANNED','COPY_VERIFIED') AND generation=:generation ORDER BY createdAt,id LIMIT 1001")fun pending(generation:Long):List<AudioRecoveryReceipt>
 @Query("SELECT * FROM audio_recoveries ORDER BY CASE WHEN state IN ('PLANNED','COPY_VERIFIED') THEN 0 WHEN state='DEFERRED' THEN 1 ELSE 2 END,createdAt DESC,id LIMIT 101")fun observe():Flow<List<AudioRecoveryReceipt>>
 @Query("SELECT * FROM audio_recoveries WHERE state='COMMITTED' AND generation=:generation AND sourceRelative IS NOT NULL")fun retained(generation:Long):List<AudioRecoveryReceipt>
 @Query("UPDATE audio_recoveries SET state='RESOLVED',updatedAt=:now WHERE recordingId=:recording AND generation=:generation AND mode='DEFER_RECORDING' AND state='DEFERRED'")fun resolveDeferred(recording:String,generation:Long,now:Long)
 @Query("UPDATE audio_recoveries SET state='RESOLVED',error='SUPERSEDED_BY_USER_DECISION',updatedAt=:now WHERE recordingId=:recording AND generation=:generation AND id!=:keep AND state IN ('PLANNED','COPY_VERIFIED')")fun supersede(recording:String,generation:Long,keep:String,now:Long)
 @Query("UPDATE audio_recoveries SET state='RESOLVED',error='SOURCE_ALREADY_ADOPTED',updatedAt=:now WHERE sourceRelative=:relative AND sourceSha256=:sha AND generation=:generation AND id!=:keep AND mode='USER_ORPHAN' AND state IN ('PLANNED','COPY_VERIFIED')")fun resolveDuplicate(relative:String,sha:String,generation:Long,keep:String,now:Long)
}
