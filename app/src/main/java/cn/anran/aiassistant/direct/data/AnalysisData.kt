package cn.anran.aiassistant.direct.data
import androidx.room.*
import kotlinx.coroutines.flow.Flow
@Entity(tableName="analysis_runs")
data class AnalysisRun(@PrimaryKey val id:String,val recordingId:String,val kind:String,val configRevision:Long,val generation:Long,val sources:String,val result:String="{}",val state:String="RUNNING",val error:String?=null,val createdAt:Long=System.currentTimeMillis(),val policy:String="")
@Dao interface AnalysisData {
 // Only validated, nonempty event batches carry this key. Keep stale heads to mask superseded assertions.
 @Query("SELECT a.* FROM analysis_runs a JOIN recordings r ON r.id=a.recordingId WHERE a.generation=:generation AND a.kind='REALTIME' AND a.state IN ('COMPLETE','STALE') AND COALESCE(NULLIF(r.logicalId,''),r.id) IN (:logicalIds) AND instr(a.result,:marker)>0 AND instr(a.result,:subject)>0 ORDER BY r.startedAt DESC,a.createdAt DESC,a.id DESC LIMIT 65 OFFSET :offset")
 fun projectEvidence(generation:Long,logicalIds:List<String>,marker:String,subject:String,offset:Int):List<AnalysisRun>
 @Query("SELECT * FROM logical_summary_jobs WHERE generation=:generation AND state IN ('COMPLETE','STALE') AND logicalId IN (:logicalIds) AND finalRequestId IS NOT NULL AND instr(plan,:marker)>0 AND instr(plan,:subject)>0 ORDER BY createdAt DESC,id DESC LIMIT 65 OFFSET :offset")
 fun importEvidence(generation:Long,logicalIds:List<String>,marker:String,subject:String,offset:Int):List<LogicalSummaryJob>
 @Query("UPDATE analysis_runs SET state='STALE',error='PERSON_CONTEXT_OR_IDENTITY_CHANGED' WHERE id=:id")fun staleContext(id:String)
 @Query("SELECT * FROM analysis_runs WHERE state='COMPLETE' AND id>:after AND instr(policy,'local_person_context')>0 ORDER BY id LIMIT 100")fun contextRuns(after:String):List<AnalysisRun>
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(run:AnalysisRun):Long
 @Update fun update(run:AnalysisRun)
 @Query("SELECT * FROM analysis_runs WHERE id=:id")fun find(id:String):AnalysisRun?
 @Query("DELETE FROM analysis_runs WHERE id=:id AND state='RUNNING'")fun discardBeforeSend(id:String)
 @Query("DELETE FROM analysis_runs WHERE id=:id AND state='CANCELLED_BEFORE_SEND' AND error='DIALOGUE_SOURCE_OR_CONTEXT_CHANGED_NO_SUBMISSION'")fun discardLegacyUnsent(id:String)
 @Query("SELECT * FROM analysis_runs ORDER BY createdAt DESC LIMIT 100")fun recent():Flow<List<AnalysisRun>>
 @Query("SELECT * FROM analysis_runs WHERE recordingId IN (:ids) ORDER BY createdAt DESC")fun recordings(ids:List<String>):Flow<List<AnalysisRun>>
 @Query("SELECT a.* FROM analysis_runs a JOIN recordings r ON r.id=a.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND a.kind='REALTIME' AND a.state IN ('COMPLETE','STALE') AND a.generation=:generation AND a.configRevision=:revision ORDER BY a.createdAt DESC,a.id DESC LIMIT 100")
 fun liveRuns(logical:String,generation:Long,revision:Long):List<AnalysisRun>
 @Query("SELECT a.* FROM analysis_runs a JOIN recordings r ON r.id=a.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND a.kind='REALTIME' AND a.state IN ('COMPLETE','STALE') ORDER BY a.createdAt DESC,a.id DESC LIMIT 100")
 fun observeLiveRuns(logical:String):Flow<List<AnalysisRun>>
 @Query("SELECT a.* FROM analysis_runs a JOIN recordings r ON r.id=a.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND a.generation=:generation AND a.kind='REALTIME' AND a.state IN ('COMPLETE','STALE','RESTORED_REVIEW') ORDER BY a.createdAt,a.id")
 fun historicalLiveRuns(logical:String,generation:Long):Flow<List<AnalysisRun>>
 @Query("SELECT * FROM analysis_runs ORDER BY createdAt DESC")fun observe():Flow<List<AnalysisRun>>
 @Query("SELECT * FROM analysis_runs WHERE recordingId=:recordingId ORDER BY createdAt")fun all(recordingId:String):List<AnalysisRun>
 @Query("SELECT * FROM analysis_runs WHERE state='COMPLETE' ORDER BY createdAt")fun allCompleted():List<AnalysisRun>
 @Query("SELECT * FROM analysis_runs WHERE recordingId=:recordingId AND state IN ('COMPLETE','RESTORED_REVIEW')")fun completed(recordingId:String):List<AnalysisRun>
 @Query("SELECT a.* FROM analysis_runs a JOIN recordings r ON r.id=a.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND a.state='COMPLETE' AND a.kind='REALTIME'")
 fun completedLive(logical:String):List<AnalysisRun>
 @Query("UPDATE analysis_runs SET state='UNKNOWN',error='PROCESS_INTERRUPTED_NO_AUTORETRY' WHERE state='RUNNING' AND createdAt<:before")fun recover(before:Long)
 @Query("UPDATE analysis_runs SET state='STALE' WHERE id=:id")fun stale(id:String)
}
