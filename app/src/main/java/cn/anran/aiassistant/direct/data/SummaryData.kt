package cn.anran.aiassistant.direct.data
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="logical_summary_jobs",indices=[Index(value=["logicalId"])])
data class LogicalSummaryJob(@PrimaryKey val id:String,val logicalId:String,val anchorId:String,val generation:Long,val configRevision:Long,val providerFingerprint:String,val model:String,val inputHash:String,val policy:String,val plan:String,val state:String="QUEUED",val finalRequestId:String?=null,val error:String?=null,val createdAt:Long=System.currentTimeMillis(),val updatedAt:Long=System.currentTimeMillis())
@Entity(tableName="logical_summary_requests",indices=[Index(value=["logicalId","generation"])])
data class LogicalSummaryRequest(@PrimaryKey val id:String,val logicalId:String,val generation:Long,val configRevision:Long,val providerFingerprint:String,val model:String,val kind:String,val input:String,val output:String="{}",val state:String="PREPARED",val attempts:Int=0,val submittedAt:Long?=null,val error:String?=null,val createdAt:Long=System.currentTimeMillis())
data class SummaryVersionCheck(val id:String,val inputHash:String)
data class SummaryPhysicalSource(val id:String,val endedAt:Long?,val samples:Long=0,val tail:String?=null)
data class SummaryFileSource(val state:String,val requestId:String?,val errorCode:String?)
@Dao interface SummaryData {
 @Query("SELECT r.id,r.endedAt,r.samples,m.value AS tail FROM recordings r LEFT JOIN local_meta m ON m.id=('summary-tail:'||:generation||':'||r.id) WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND r.endReason NOT LIKE 'VOICE_SAMPLE%'")
 fun physicalSources(logical:String,generation:Long):List<SummaryPhysicalSource>
 @Query("SELECT r.id,r.endedAt,r.samples,m.value AS tail FROM recordings r LEFT JOIN local_meta m ON m.id=('summary-tail:'||:generation||':'||r.id) WHERE r.id=:recording AND r.endReason NOT LIKE 'VOICE_SAMPLE%'")
 fun physicalSource(recording:String,generation:Long):SummaryPhysicalSource?
 @Query("SELECT j.state,j.requestId,j.errorCode FROM cloud_jobs j JOIN recordings r ON r.id=j.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND j.kind='BACKFILL_ASR' AND j.generation=:generation AND j.state IN ('QUEUED','PREPARING','UPLOADING','SUBMITTING','UNKNOWN_SUBMISSION','RUNNING','CLEANUP_PENDING')")
 fun activeFileSources(logical:String,generation:Long):List<SummaryFileSource>
 @Query("SELECT state,requestId,errorCode FROM cloud_jobs WHERE recordingId=:recording AND kind='BACKFILL_ASR' AND generation=:generation AND state IN ('QUEUED','PREPARING','UPLOADING','SUBMITTING','UNKNOWN_SUBMISSION','RUNNING','CLEANUP_PENDING')")
 fun activeFileSourcesForRecording(recording:String,generation:Long):List<SummaryFileSource>
 @Query("UPDATE logical_summary_jobs SET state='STALE',error='PERSON_CONTEXT_OR_IDENTITY_CHANGED' WHERE id=:id")fun staleContext(id:String)
 @Query("SELECT * FROM logical_summary_jobs WHERE state IN ('COMPLETE','QUEUED','RUNNING','WAITING_ACTIVE','WAITING_BUDGET','UNKNOWN','NEEDS_REVIEW','PAUSED','WAITING_CONFIG') AND id>:after AND instr(policy,'local_person_context')>0 ORDER BY id LIMIT 100")fun contextJobs(after:String):List<LogicalSummaryJob>
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(job:LogicalSummaryJob):Long
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(request:LogicalSummaryRequest):Long
 @Update fun update(job:LogicalSummaryJob)
 @Update fun update(request:LogicalSummaryRequest)
 @Query("SELECT EXISTS(SELECT 1 FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND finalRequestId IS NOT NULL AND (createdAt>:createdAt OR (createdAt=:createdAt AND id>:id)))")
 fun hasNewerCompletedVersion(logical:String,generation:Long,createdAt:Long,id:String):Boolean
 @Query("SELECT * FROM logical_summary_jobs WHERE id=:id")fun job(id:String):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND configRevision=:revision AND providerFingerprint=:provider AND model=:model AND state NOT LIKE 'RESTORED%' ORDER BY createdAt DESC,id DESC LIMIT 1")
 fun latestCompatiblePlan(logical:String,generation:Long,revision:Long,provider:String,model:String):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND configRevision=:revision AND inputHash=:inputHash AND policy=:policy AND state IN ('QUEUED','RUNNING','WAITING_ACTIVE','WAITING_BUDGET','WAITING_CONFIG','PAUSED','UNKNOWN','NEEDS_REVIEW','COMPLETE') ORDER BY createdAt DESC,id DESC LIMIT 1")
 fun existingAutomaticPlan(logical:String,generation:Long,revision:Long,inputHash:String,policy:String):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND configRevision=:revision AND inputHash=:inputHash AND providerFingerprint=:provider AND model=:model AND instr(policy,'local_airtable_fingerprint')>0 AND state IN ('QUEUED','RUNNING','WAITING_ACTIVE','WAITING_BUDGET','WAITING_CONFIG','PAUSED','UNKNOWN','NEEDS_REVIEW','COMPLETE') ORDER BY createdAt DESC,id DESC")
 fun boundHistoryPlans(logical:String,generation:Long,revision:Long,inputHash:String,provider:String,model:String):List<LogicalSummaryJob>
 @Query("SELECT * FROM logical_summary_requests WHERE id=:id")fun request(id:String):LogicalSummaryRequest?
 @Query("SELECT COUNT(*) FROM logical_summary_requests WHERE logicalId=:logical AND generation=:generation AND kind='MAP' AND state='COMPLETE' AND id IN (:ids)")
 fun observeCompletedMaps(logical:String,generation:Long,ids:List<String>):Flow<Int>
 @Query("SELECT EXISTS(SELECT 1 FROM logical_summary_requests WHERE logicalId=:logical AND generation=:generation AND state NOT LIKE 'RESTORED%')")
 fun hasLocalRequest(logical:String,generation:Long):Boolean
 @Query("SELECT * FROM logical_summary_requests WHERE logicalId=:logical AND generation=:generation AND configRevision=:revision AND model=:model AND input=:input AND id!=:current AND state IN ('COMPLETE','UNKNOWN','SUBMITTING') ORDER BY createdAt DESC")fun reusable(logical:String,generation:Long,revision:Long,model:String,input:String,current:String):List<LogicalSummaryRequest>
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation ORDER BY createdAt DESC,id DESC LIMIT 20")
 fun observe(logical:String,generation:Long):Flow<List<LogicalSummaryJob>>
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND instr(plan,'hiddenMinutes')=0 AND finalRequestId IS NOT NULL AND state IN ('COMPLETE','RESTORED_HISTORY','STALE') ORDER BY createdAt DESC,id DESC LIMIT 20")
 fun observeReadableVersions(logical:String,generation:Long):Flow<List<LogicalSummaryJob>>
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical ORDER BY createdAt DESC LIMIT 1")fun latest(logical:String):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND inputHash=:inputHash AND instr(plan,'hiddenMinutes')=0 ORDER BY createdAt DESC,id DESC LIMIT 1")
 fun latestForInput(logical:String,generation:Long,inputHash:String):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND instr(plan,'hiddenMinutes')=0 AND (state IN ('COMPLETE','RESTORED_HISTORY') OR (:includeHistory=1 AND state IN ('STALE','RESTORED_UNCONFIRMED','RESTORED_INVALID_HISTORY'))) AND finalRequestId IS NOT NULL ORDER BY createdAt DESC,id DESC LIMIT 1")
 fun latestReadable(logical:String,generation:Long,includeHistory:Boolean=false):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE logicalId=:logical AND generation=:generation AND finalRequestId IS NOT NULL AND state IN ('COMPLETE','RESTORED_HISTORY') ORDER BY createdAt DESC,id DESC LIMIT 1")
 fun latestAnalysis(logical:String,generation:Long):LogicalSummaryJob?
 @Query("SELECT * FROM logical_summary_jobs WHERE state IN ('QUEUED','RUNNING','WAITING_ACTIVE') ORDER BY updatedAt LIMIT 1")fun next():LogicalSummaryJob?
 @Query("SELECT EXISTS(SELECT 1 FROM logical_summary_jobs WHERE id!=:id AND generation=:generation AND state IN ('QUEUED','RUNNING'))")fun anotherRunnable(id:String,generation:Long):Boolean
 @Query("SELECT COALESCE(SUM(attempts),0) FROM logical_summary_requests WHERE logicalId=:logical AND generation=:generation")fun attempts(logical:String,generation:Long):Long
 @Query("UPDATE logical_summary_requests SET state='UNKNOWN',error='PROCESS_INTERRUPTED_NO_AUTORETRY' WHERE state='SUBMITTING'")fun recoverRequests()
 @Query("UPDATE logical_summary_jobs SET state='QUEUED' WHERE state='RUNNING'")fun recoverJobs()
 @Query("UPDATE logical_summary_jobs SET state='SUPERSEDED',updatedAt=:now WHERE logicalId=:logical AND id!=:keep AND state IN ('QUEUED','RUNNING','WAITING_ACTIVE','WAITING_BUDGET')")fun supersede(logical:String,keep:String,now:Long)
 @Query("SELECT id,inputHash FROM logical_summary_jobs WHERE logicalId=:logical AND state IN ('COMPLETE','RESTORED_HISTORY')")fun versions(logical:String):List<SummaryVersionCheck>
 @Query("UPDATE logical_summary_jobs SET state='STALE',error='SOURCE_OR_MEMBERSHIP_CHANGED' WHERE id=:id")fun stale(id:String)
 @Query("UPDATE logical_summary_jobs SET state='QUEUED',error=NULL WHERE id=:id AND state IN ('WAITING_BUDGET','WAITING_ACTIVE','PAUSED')")fun resume(id:String)
}
