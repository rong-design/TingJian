package cn.anran.aiassistant.direct.data
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="person_merges")
data class PersonMerge(@PrimaryKey val id:String,val fromId:String,val toId:String,val generation:Long,val createdAt:Long=System.currentTimeMillis(),val undoneAt:Long?=null)
@Entity(tableName="task_candidates",indices=[Index(value=["sourceId"])])
data class TaskCandidate(@PrimaryKey val id:String,val runId:String,val recordingId:String,val sourceId:String,val sourceRevision:Int,val quote:String,val text:String,val ownerText:String?,val dueText:String?,val generation:Long,val status:String="PENDING",val taskId:String?=null,val createdAt:Long=System.currentTimeMillis())
@Entity(tableName="user_tasks",indices=[Index(value=["sourceId"])])
data class UserTask(@PrimaryKey val id:String,val title:String,val owner:String?,val dueDate:String?,val dueText:String?,val zoneId:String,val status:String="TODO",val notes:String="",val recordingId:String?=null,val sourceId:String?=null,val sourceRevision:Int?=null,val quote:String="",val evidenceState:String="MANUAL",val generation:Long,val revision:Int=1,val createdAt:Long=System.currentTimeMillis(),val updatedAt:Long=System.currentTimeMillis(),val deleted:Boolean=false)
@Entity(tableName="task_revisions")
data class TaskRevision(@PrimaryKey(autoGenerate=true)val id:Long=0,val taskId:String,val revision:Int,val snapshot:String,val actor:String,val createdAt:Long=System.currentTimeMillis())
@Entity(tableName="session_metadata")
data class SessionMetadata(@PrimaryKey val logicalId:String,val title:String="",val labels:String="",val notes:String="",val revision:Int=1)

@Entity(tableName="task_ingestions")
data class TaskIngestion(@PrimaryKey val runId:String,val generation:Long,val createdAt:Long=System.currentTimeMillis())

@Entity(tableName="analysis_search")
data class AnalysisSearch(@PrimaryKey val runId:String,val recordingId:String,val text:String,val generation:Long)

data class HistoryGroup(val logicalId:String,val startedAt:Long,val endedAt:Long?,val segments:Int,val samples:Long,val title:String,val labels:String,val reviewPending:Int=0,val pinnedAt:Long?=null,val favoritedAt:Long?=null,val info:String?=null,val sortAt:Long=startedAt)
data class HistoryQuoteCandidate(@Embedded val turn:Utterance,val logicalId:String,val spokenAt:Long,val sortAt:Long)
data class RecentConversation(val logicalId:String,val recordingId:String,val startedAt:Long,val samples:Long,val title:String)
data class InboxDeliveryRow(val logicalId:String,val title:String,val statusJson:String)
data class HistoryName(val owner:String,val person:String?,val sample:String?)
// API 26 SQLite need not provide JSON1. Session info is compact JSON with source and addedAt first.
private const val HISTORY_ORIGIN=" AND (:source='' OR (:source='IMPORT' AND r.endReason='IMPORTED_AUDIO') OR instr(info.value,'{\"source\":\"'||:source||'\"')=1 OR (r.endReason='IMPORTED_AUDIO' AND ((:source='LOCAL' AND instr(COALESCE(info.value,''),'\"autoSync\":true')=0) OR (:source='APPS' AND (instr(info.value,'\"mediaOrigin\":\"WECHAT\"')>0 OR instr(info.value,'\"mediaOrigin\":\"QQ\"')>0 OR instr(info.value,'\"mediaOrigin\":\"OTHER\"')>0)) OR instr(info.value,'\"mediaOrigin\":\"'||:source||'\"')>0))) "
private const val HISTORY_ADDED="CASE WHEN :source='IMPORT' AND instr(info.value,'\"addedAt\":')>0 THEN NULLIF(CAST(substr(info.value,instr(info.value,'\"addedAt\":')+10) AS INTEGER),0) END"
private const val HISTORY_ORDER=" ORDER BY CASE WHEN :pin THEN pinnedAt END DESC, CASE WHEN :newer THEN sortAt END ASC, CASE WHEN :newer THEN COALESCE(NULLIF(r.logicalId,''),r.id) END ASC, sortAt DESC, logicalId DESC "
private const val HISTORY_INFO=" LEFT JOIN local_meta info ON info.id='session-info:'||COALESCE(NULLIF(r.logicalId,''),r.id) "
private const val HISTORY_TITLE="COALESCE(NULLIF(m.title,''),CASE WHEN j.state IN ('COMPLETE','RESTORED_HISTORY') AND j.finalRequestId=p.titleRequestId AND q.state IN ('COMPLETE','RESTORED_HISTORY') THEN NULLIF(p.autoTitle,'') END,topic.value,'')"
private const val HISTORY_SOURCE=" LEFT JOIN logical_summary_jobs j ON j.id=p.titleJobId AND j.logicalId=p.logicalId LEFT JOIN logical_summary_requests q ON q.id=p.titleRequestId AND q.logicalId=p.logicalId AND q.kind='FINAL'"
private const val HISTORY_PAGE_DETAILS=" COALESCE(m.labels,'') AS labels, "+HISTORY_TITLE+" AS title FROM page LEFT JOIN local_meta topic ON topic.id='auto-topic:'||page.logicalId LEFT JOIN session_metadata m ON m.logicalId=page.logicalId LEFT JOIN logical_history_state p ON p.logicalId=page.logicalId"+HISTORY_SOURCE
private const val HISTORY_PAGE_ORDER=" ORDER BY CASE WHEN :pin THEN page.pinnedAt END DESC,CASE WHEN :newer THEN page.sortAt END ASC,CASE WHEN :newer THEN page.logicalId END ASC,page.sortAt DESC,page.logicalId DESC"
// Capture inserts physical segments in order through its FIFO writer. Wall time can move during an interruption.
private const val CONVERSATION_TRANSCRIPT_SOURCE="SELECT u.* FROM utterances u JOIN recordings r ON r.id=u.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND u.hidden=0"
private const val CONVERSATION_TRANSCRIPT_ORDER=" ORDER BY r.rowid,u.startSample,u.id"
private const val CONVERSATION_TRANSCRIPT=CONVERSATION_TRANSCRIPT_SOURCE+CONVERSATION_TRANSCRIPT_ORDER
// Keep this coarse filter in sync with TaskEvidencePolicy.hasFollowUpWording.
private const val TASK_FOLLOW_UP_FILTER=" AND u.final<>0 AND (instr(COALESCE(u.overrideText,u.rawText),'改在')>0 OR instr(COALESCE(u.overrideText,u.rawText),'撤回')>0 OR instr(COALESCE(u.overrideText,u.rawText),'取消')>0 OR instr(COALESCE(u.overrideText,u.rawText),'作废')>0 OR instr(COALESCE(u.overrideText,u.rawText),'暂停')>0)"
private const val CONVERSATION_ASSIGNMENTS="SELECT a.* FROM identity_assignments a JOIN utterances u ON u.id=a.utteranceId JOIN recordings r ON r.id=u.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND u.hidden=0 AND a.generation=:generation"
private const val REVISION_SCOPE=" FROM transcript_revisions rev JOIN utterances u ON u.id=rev.utteranceId JOIN recordings r ON r.id=u.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical"
private const val TASK_BOARD_ORDER=" ORDER BY CASE status WHEN 'DONE' THEN 1 ELSE 0 END,CASE WHEN dueDate IS NULL THEN 1 ELSE 0 END,dueDate,updatedAt DESC"
data class ConversationRevision(val id:Long,val revision:Int,val text:String,val actor:String,val createdAt:Long,val startedAt:Long,
 val utteranceId:String,val epoch:String,val startSample:Long,val endSample:Long,val sealedSamples:Long?,val recordingId:String)
data class FinalTurnStamp(val id:String,val storageRow:Long,val revision:Int)
@Dao interface BusinessData {
 // The cloud-only transcript reads direct, current anchors. Keep the row tests in sync with
 // IdentityPolicy.matchesAnchor. Deduplicate before crossing the cursor, never copy transcript text.
 // Start with the requested recordings and use the recordingId/startSample and assignment PK indexes.
 @Query("""
 SELECT COALESCE(NULLIF(r.logicalId,''),r.id) AS owner,
        CASE WHEN a.source='HUMAN' THEN a.personId END AS person,
        CASE WHEN a.source!='HUMAN' THEN a.sampleId END AS sample
 FROM recordings r CROSS JOIN utterances u ON u.recordingId=r.id
 CROSS JOIN identity_assignments a ON a.utteranceId=u.id
 WHERE COALESCE(NULLIF(r.logicalId,''),r.id) IN (:owners) AND r.endReason NOT LIKE 'VOICE_SAMPLE%'
   AND u.final=1 AND u.hidden=0 AND a.generation=:generation
   AND a.audioStart=u.startSample AND a.audioEnd=u.endSample AND a.sourceRevision BETWEEN 1 AND u.revision
   AND ((a.source='HUMAN' AND a.state='CONFIRMED' AND a.personId IS NOT NULL)
     OR (a.source IN ('CLOUD_STREAM','CLOUD_FILE') AND a.sampleId IS NOT NULL))
 GROUP BY owner,person,sample
 ORDER BY owner,MIN(printf('%020d',u.startSample)||u.id)
 """)
 fun historyNames(owners:List<String>,generation:Long):List<HistoryName>

 // Only skip the detailed progress reader when its output is provably invisible. A partial range,
 // incomplete segment, empty transcript or uncertain receipt still goes through the normal policy.
 @Query("""
 WITH parts AS (
   SELECT r.logicalId AS owner,r.id AS segment,COUNT(j.id) AS jobs,tail.id AS tailId,
     MAX(CASE WHEN j.requestId IS NOT NULL AND j.startSample=0 AND j.endSample=r.samples AND r.samples>0
       AND ((j.state='SUCCEEDED' AND j.errorCode IS NULL) OR receipt.id IS NOT NULL) THEN 1 ELSE 0 END) AS covered,
     EXISTS(SELECT 1 FROM utterances u WHERE u.recordingId=r.id AND u.final=1 AND u.hidden=0
         AND trim(COALESCE(u.overrideText,u.rawText))<>'') AS hasText
   FROM recordings r
   LEFT JOIN local_meta tail ON tail.id='summary-tail:'||:generation||':'||r.id
   LEFT JOIN cloud_jobs j ON j.recordingId=r.id AND j.kind='BACKFILL_ASR' AND j.generation=:generation
     AND j.state!='SPLIT' AND j.state NOT LIKE 'RESTORED%'
   LEFT JOIN cloud_usage receipt ON receipt.id='file:'||j.id AND receipt.provider='volc_asr'
     AND receipt.kind IN ('file_audio','file_identity_audio') AND receipt.status='COMPLETED_ESTIMATE'
   WHERE r.logicalId IN (:owners) AND r.endReason='IMPORTED_AUDIO'
   GROUP BY r.id
 )
 SELECT owner FROM parts GROUP BY owner
 HAVING (SUM(jobs)=0 AND COUNT(tailId)=0) OR (MIN(covered)=1 AND MAX(hasText)=1)
 """)
 fun quietHistoryImports(owners:List<String>,generation:Long):Flow<List<String>>
 @Query("UPDATE task_candidates SET status='STALE' WHERE runId=:run AND status='PENDING'")fun staleRunCandidates(run:String)
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun searchDocument(document:AnalysisSearch)
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun ingested(record:TaskIngestion)
 @Query("SELECT a.* FROM analysis_runs a LEFT JOIN task_ingestions i ON i.runId=a.id WHERE a.state='COMPLETE' AND i.runId IS NULL ORDER BY a.createdAt LIMIT 50")fun unmaterialized():List<AnalysisRun>
 @Query("""SELECT u.*,COALESCE(NULLIF(r.logicalId,''),r.id) AS logicalId,r.startedAt+u.startSample/16 AS spokenAt,
   COALESCE("""+HISTORY_ADDED+""",origin.startedAt) AS sortAt
   FROM utterances u JOIN recordings r ON r.id=u.recordingId
   JOIN (SELECT COALESCE(NULLIF(logicalId,''),id) AS groupId, MIN(startedAt) AS startedAt
     FROM recordings WHERE endReason NOT LIKE 'VOICE_SAMPLE%' GROUP BY COALESCE(NULLIF(logicalId,''),id)
   ) origin ON origin.groupId=COALESCE(NULLIF(r.logicalId,''),r.id)
   LEFT JOIN logical_history_state p ON p.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id)
   """+HISTORY_INFO+"""
   WHERE r.endedAt IS NOT NULL AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND u.final=1 AND u.hidden=0
     AND u.startSample>=0 AND u.endSample>u.startSample AND u.endSample<=r.samples
     AND r.startedAt+u.startSample/16>=:fromAt AND r.startedAt+u.startSample/16<:untilAt
     AND sortAt>=:start AND sortAt<:end
     AND (:favorites=0 OR p.favoritedAt IS NOT NULL)
     AND COALESCE(u.overrideText,u.rawText) LIKE :keyword ESCAPE '\'
   """+HISTORY_ORIGIN+" ORDER BY CASE WHEN :newer THEN sortAt END ASC,sortAt DESC,spokenAt DESC,u.id LIMIT :count OFFSET :offset")
 fun quoteCandidates(keyword:String,fromAt:Long,untilAt:Long,favorites:Boolean,count:Int,offset:Int,source:String,start:Long,end:Long,newer:Boolean):List<HistoryQuoteCandidate>
 @Query("SELECT * FROM task_candidates WHERE sourceId=:source")fun sourceCandidates(source:String):List<TaskCandidate>
 @Insert fun merge(merge:PersonMerge)
 @Query("SELECT * FROM person_merges ORDER BY createdAt DESC")fun merges():Flow<List<PersonMerge>>
 @Query("SELECT * FROM person_merges WHERE id=:id")fun merge(id:String):PersonMerge?
 @Query("UPDATE person_merges SET undoneAt=:at WHERE id=:id")fun undo(id:String,at:Long)
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun candidate(candidate:TaskCandidate):Long
 @Query("UPDATE task_candidates SET status='STALE' WHERE recordingId=:recording AND status='PENDING' AND NOT EXISTS(SELECT 1 FROM utterances u WHERE u.id=task_candidates.sourceId AND u.hidden=0 AND u.revision=task_candidates.sourceRevision AND instr(COALESCE(u.overrideText,u.rawText),task_candidates.quote)>0)")fun reconcileCandidates(recording:String)
 @Query("UPDATE user_tasks SET evidenceState='NEEDS_REVIEW' WHERE recordingId=:recording AND deleted=0 AND NOT EXISTS(SELECT 1 FROM utterances u WHERE u.id=user_tasks.sourceId AND u.hidden=0 AND u.revision=user_tasks.sourceRevision AND instr(COALESCE(u.overrideText,u.rawText),user_tasks.quote)>0)")fun reconcileTasks(recording:String)
 @Query("SELECT * FROM task_candidates WHERE status='PENDING'")fun pendingCandidates():List<TaskCandidate>
 @Query("SELECT * FROM task_candidates WHERE generation=:generation AND status='PENDING' ORDER BY createdAt DESC,id")fun pendingCandidatesNow(generation:Long):List<TaskCandidate>
 @Query("SELECT * FROM user_tasks WHERE sourceId IS NOT NULL AND deleted=0")fun sourcedTasks():List<UserTask>
 @Query("""SELECT t.* FROM user_tasks t WHERE t.generation=:generation AND t.deleted=0
  AND t.evidenceState='VALID' AND t.sourceId IS NOT NULL
  AND (t.owner IN (:names) OR t.owner IN ('我','本人','我来') OR t.owner IS NULL OR t.owner='')
  ORDER BY t.updatedAt DESC,t.id""")
 fun personCommitmentCandidates(names:List<String>,generation:Long):List<UserTask>
 @Query("UPDATE user_tasks SET evidenceState=:state WHERE id=:id")fun evidence(id:String,state:String)
 @Query("SELECT * FROM task_candidates ORDER BY createdAt DESC")fun candidates():Flow<List<TaskCandidate>>
 @Query("SELECT * FROM task_candidates WHERE id=:id")fun candidate(id:String):TaskCandidate?
 @Query("UPDATE task_candidates SET status=:status,taskId=:task WHERE id=:id")fun review(id:String,status:String,task:String?)
 @Query("UPDATE task_candidates SET status='STALE' WHERE id=:id AND generation=:generation AND status='PENDING'")fun stalePendingCandidate(id:String,generation:Long)
 @Query("UPDATE task_candidates SET status='STALE' WHERE sourceId=:source AND sourceRevision!=:revision AND status='PENDING'")fun staleCandidate(source:String,revision:Int)
 @Query("SELECT * FROM user_tasks WHERE deleted=0"+TASK_BOARD_ORDER)fun tasks():Flow<List<UserTask>>
 @Query("SELECT * FROM user_tasks WHERE deleted=0 AND generation=:generation"+TASK_BOARD_ORDER)fun tasksNow(generation:Long):List<UserTask>
 @Query("SELECT * FROM user_tasks WHERE id=:id")fun task(id:String):UserTask?
 @Query("SELECT * FROM user_tasks WHERE generation=:generation")fun calendarTasks(generation:Long):List<UserTask>
 @Insert(onConflict=OnConflictStrategy.ABORT)fun task(task:UserTask)
 @Update fun update(task:UserTask)
 @Insert fun revision(revision:TaskRevision)
 @Query("SELECT * FROM task_revisions WHERE taskId=:id ORDER BY revision DESC")fun revisions(id:String):List<TaskRevision>
 @Query("UPDATE user_tasks SET evidenceState='NEEDS_REVIEW' WHERE sourceId=:source AND sourceRevision!=:revision AND deleted=0")fun staleTasks(source:String,revision:Int)
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun metadata(metadata:SessionMetadata)
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun putHistoryState(value:LogicalHistoryState)
 @Query("SELECT * FROM logical_history_state WHERE logicalId=:id")fun historyState(id:String):LogicalHistoryState?
 @Query("UPDATE logical_history_state SET autoTitle=NULL,titleJobId=NULL,titleRequestId=NULL WHERE autoTitle IS NOT NULL AND logicalId=(SELECT COALESCE(NULLIF(logicalId,''),id) FROM recordings WHERE id=:recording)")
 fun clearSummaryTitle(recording:String)
 @Query("DELETE FROM local_meta WHERE id='auto-topic:'||(SELECT COALESCE(NULLIF(logicalId,''),id) FROM recordings WHERE id=:recording)")
 fun clearTopicTitle(recording:String)
 @Transaction fun invalidateAutomaticTitle(recording:String){
  clearSummaryTitle(recording)
  clearTopicTitle(recording)
 }
 @Query("SELECT "+HISTORY_TITLE+" FROM (SELECT :id AS logicalId) anchor LEFT JOIN local_meta topic ON topic.id='auto-topic:'||anchor.logicalId LEFT JOIN session_metadata m ON m.logicalId=anchor.logicalId LEFT JOIN logical_history_state p ON p.logicalId=anchor.logicalId"+HISTORY_SOURCE)
 fun displayTitleNow(id:String):String
 @Query("SELECT "+HISTORY_TITLE+" FROM (SELECT :id AS logicalId) anchor LEFT JOIN local_meta topic ON topic.id='auto-topic:'||anchor.logicalId LEFT JOIN session_metadata m ON m.logicalId=anchor.logicalId LEFT JOIN logical_history_state p ON p.logicalId=anchor.logicalId"+HISTORY_SOURCE)
 fun displayTitle(id:String):Flow<String>
 @Query("WITH inbox AS (SELECT substr(id,length(:prefix)+1) AS logicalId,value AS statusJson,rowid AS orderId FROM local_meta " +
  "WHERE id>=:prefix AND id<:end ORDER BY rowid DESC LIMIT 50) " +
  "SELECT inbox.logicalId,"+HISTORY_TITLE+" AS title,inbox.statusJson FROM inbox " +
  "LEFT JOIN local_meta topic ON topic.id='auto-topic:'||inbox.logicalId LEFT JOIN session_metadata m ON m.logicalId=inbox.logicalId LEFT JOIN logical_history_state p ON p.logicalId=inbox.logicalId"+
  HISTORY_SOURCE+" ORDER BY inbox.orderId DESC")
 fun recentInboxDeliveries(prefix:String,end:String):Flow<List<InboxDeliveryRow>>
 @Query("SELECT COALESCE(NULLIF(r.logicalId,''),r.id) AS logicalId,MIN(r.id) AS recordingId,MIN(r.startedAt) AS startedAt,SUM(r.samples) AS samples,"+HISTORY_TITLE+
  " AS title FROM recordings r LEFT JOIN local_meta topic ON topic.id='auto-topic:'||COALESCE(NULLIF(r.logicalId,''),r.id) LEFT JOIN session_metadata m ON m.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id) LEFT JOIN logical_history_state p ON p.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id)"+HISTORY_SOURCE+
  " WHERE r.endReason NOT LIKE 'VOICE_SAMPLE%' GROUP BY COALESCE(NULLIF(r.logicalId,''),r.id) HAVING COUNT(*)=COUNT(r.endedAt) AND SUM(r.samples)>0 ORDER BY startedAt DESC,logicalId DESC LIMIT 2")
 fun recentCompletedConversations():Flow<List<RecentConversation>>
 @Query("SELECT COUNT(*) FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical")fun hasGroup(logical:String):Int
 @Query("SELECT * FROM session_metadata WHERE logicalId=:id")fun metadata(id:String):SessionMetadata?
 @Query("SELECT * FROM session_metadata WHERE logicalId=:id")fun observeMetadata(id:String):Flow<SessionMetadata?>
 @Query("SELECT * FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical AND endReason NOT LIKE 'VOICE_SAMPLE%' ORDER BY rowid")fun segments(logical:String):Flow<List<Recording>>
 @Query("SELECT * FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical ORDER BY startedAt,id")fun deletableSegments(logical:String):List<Recording>
 @Query("SELECT * FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical AND endReason NOT LIKE 'VOICE_SAMPLE%' ORDER BY rowid")fun conversationSegmentsNow(logical:String):List<Recording>
 @Query("SELECT task.* FROM user_tasks task JOIN recordings r ON r.id=task.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND task.generation=:generation AND task.deleted=0 ORDER BY CASE task.status WHEN 'DONE' THEN 1 ELSE 0 END,CASE WHEN task.dueDate IS NULL THEN 1 ELSE 0 END,task.dueDate,task.updatedAt DESC,task.id")
 fun conversationTasksNow(logical:String,generation:Long):List<UserTask>
 @Query("SELECT candidate.* FROM task_candidates candidate JOIN recordings r ON r.id=candidate.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND candidate.generation=:generation AND candidate.status='PENDING' ORDER BY candidate.createdAt DESC,candidate.id")
 fun conversationPendingTasksNow(logical:String,generation:Long):List<TaskCandidate>
 @Query(CONVERSATION_TRANSCRIPT)fun transcript(logical:String):Flow<List<Utterance>>
 @Query(CONVERSATION_TRANSCRIPT)fun transcriptNow(logical:String):List<Utterance>
 @Query("SELECT u.id,u.rowid AS storageRow,u.revision FROM utterances u JOIN recordings r ON r.id=u.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND u.hidden=0 AND u.final=1"+CONVERSATION_TRANSCRIPT_ORDER)
 fun liveFinalStamps(logical:String):List<FinalTurnStamp>
 @Query(CONVERSATION_TRANSCRIPT_SOURCE+TASK_FOLLOW_UP_FILTER+CONVERSATION_TRANSCRIPT_ORDER)
 fun taskFollowUpsNow(logical:String):List<Utterance>
 @Query(CONVERSATION_TRANSCRIPT_SOURCE+" AND r.endReason NOT LIKE 'VOICE_SAMPLE%'"+CONVERSATION_TRANSCRIPT_ORDER+" LIMIT :limit")
 fun transcriptForDiagnostic(logical:String,limit:Int=1501):List<Utterance>
 @Query(CONVERSATION_ASSIGNMENTS)fun historyAssignments(logical:String,generation:Long):Flow<List<IdentityAssignment>>
 @Query(CONVERSATION_ASSIGNMENTS)fun historyAssignmentsNow(logical:String,generation:Long):List<IdentityAssignment>
 @Query("SELECT COALESCE(MAX(rev.id),0)"+REVISION_SCOPE)fun revisionSnapshot(logical:String):Long
 @Query("SELECT rev.id,rev.revision,rev.text,rev.actor,rev.createdAt,r.startedAt,u.id AS utteranceId,u.epoch,u.startSample,u.endSample,CASE WHEN r.endedAt IS NOT NULL THEN r.samples END AS sealedSamples,u.recordingId"+REVISION_SCOPE+" AND rev.id<=:snapshot ORDER BY rev.id DESC")
 fun conversationRevisions(logical:String,snapshot:Long):Flow<List<ConversationRevision>>
 @Query("SELECT u.* FROM utterances u JOIN recordings r ON r.id=u.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND u.hidden=0 AND u.id IN (SELECT recent.id FROM utterances recent JOIN recordings rr ON rr.id=recent.recordingId WHERE COALESCE(NULLIF(rr.logicalId,''),rr.id)=:logical AND recent.hidden=0 ORDER BY rr.rowid DESC,recent.startSample DESC,recent.id DESC LIMIT 80) ORDER BY r.rowid,u.startSample,u.id")fun liveTranscript(logical:String):Flow<List<Utterance>>
 // Browsing the index does not depend on every transcript edit or speaker assignment.
 // Resolve manual and verified AI titles only for the requested window.
 // Without a source filter, session JSON is not needed for grouping, ordering or date bounds.
 @Query("""
 WITH page AS (
   SELECT COALESCE(NULLIF(r.logicalId,''),r.id) AS logicalId, MIN(r.startedAt) AS startedAt,
          CASE WHEN COUNT(r.endedAt)=COUNT(*) THEN MAX(r.endedAt) END AS endedAt,
          COUNT(*) AS segments, SUM(r.samples) AS samples,
          SUM(CASE WHEN r.endReason LIKE '%RECOVERY_DEFERRED' THEN 1 ELSE 0 END) AS reviewPending,
          flags.pinnedAt, flags.favoritedAt, MIN(r.startedAt) AS sortAt
   FROM recordings r
   LEFT JOIN logical_history_state flags ON flags.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id)
   WHERE (:favorites=0 OR flags.favoritedAt IS NOT NULL) AND r.endReason NOT LIKE 'VOICE_SAMPLE%'
   GROUP BY COALESCE(NULLIF(r.logicalId,''),r.id)
   HAVING sortAt>=:fromAt AND sortAt<:toAt
   """+HISTORY_ORDER+""" LIMIT :limit OFFSET :offset
 )
 SELECT page.*, info.value AS info, """+HISTORY_PAGE_DETAILS+" LEFT JOIN local_meta info ON info.id='session-info:'||page.logicalId"+HISTORY_PAGE_ORDER)
 fun historyHome(fromAt:Long,toAt:Long,favorites:Boolean,limit:Int,offset:Int,newer:Boolean,pin:Boolean):Flow<List<HistoryGroup>>

 @Query("""
 WITH page AS (
   SELECT COALESCE(NULLIF(r.logicalId,''),r.id) AS logicalId, MIN(r.startedAt) AS startedAt,
          CASE WHEN COUNT(r.endedAt)=COUNT(*) THEN MAX(r.endedAt) END AS endedAt,
          COUNT(*) AS segments, SUM(r.samples) AS samples,
          SUM(CASE WHEN r.endReason LIKE '%RECOVERY_DEFERRED' THEN 1 ELSE 0 END) AS reviewPending,
          flags.pinnedAt, flags.favoritedAt,info.value AS info, COALESCE("""+HISTORY_ADDED+""",MIN(r.startedAt)) AS sortAt
   FROM recordings r
   LEFT JOIN logical_history_state flags ON flags.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id)
   """+HISTORY_INFO+"""
   WHERE (:favorites=0 OR flags.favoritedAt IS NOT NULL)
     AND r.endReason NOT LIKE 'VOICE_SAMPLE%' """+HISTORY_ORIGIN+"""
   GROUP BY COALESCE(NULLIF(r.logicalId,''),r.id)
   HAVING sortAt>=:fromAt AND sortAt<:toAt
   """+HISTORY_ORDER+""" LIMIT :limit OFFSET :offset
 )
 SELECT page.*, """+HISTORY_PAGE_DETAILS+HISTORY_PAGE_ORDER)
 fun browseHistory(fromAt:Long,toAt:Long,source:String,favorites:Boolean,limit:Int,offset:Int,newer:Boolean,pin:Boolean):Flow<List<HistoryGroup>>
 @Query(PERSON_SOURCE_PEOPLE+"""
 , person_conversations(logicalId) AS (
   SELECT DISTINCT COALESCE(NULLIF(segment.logicalId,''),segment.id)
 """+PERSON_SOURCE_TABLES+"""
   WHERE
 """+PERSON_SOURCE_CRITERIA+"""
   AND segment.endReason NOT LIKE 'VOICE_SAMPLE%'
 )
 """+"SELECT COALESCE(NULLIF(r.logicalId,''),r.id) AS logicalId,MIN(r.startedAt) AS startedAt,CASE WHEN SUM(CASE WHEN r.endedAt IS NULL THEN 1 ELSE 0 END)>0 THEN NULL ELSE MAX(r.endedAt) END AS endedAt,COUNT(*) AS segments,SUM(r.samples) AS samples,"+HISTORY_TITLE+" AS title,p.pinnedAt AS pinnedAt,p.favoritedAt AS favoritedAt,COALESCE(m.labels,'') AS labels,SUM(CASE WHEN r.endReason LIKE '%RECOVERY_DEFERRED' THEN 1 ELSE 0 END) AS reviewPending,info.value AS info,COALESCE("+HISTORY_ADDED+",MIN(r.startedAt)) AS sortAt FROM recordings r "+HISTORY_INFO+" LEFT JOIN local_meta topic ON topic.id='auto-topic:'||COALESCE(NULLIF(r.logicalId,''),r.id) LEFT JOIN session_metadata m ON m.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id) LEFT JOIN logical_history_state p ON p.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id)"+HISTORY_SOURCE+" WHERE (:favorites=0 OR p.favoritedAt IS NOT NULL) AND r.endReason NOT LIKE 'VOICE_SAMPLE%'"+HISTORY_ORIGIN+" AND (:needle='%%' OR "+HISTORY_TITLE+" LIKE :needle ESCAPE '\\' OR m.labels LIKE :needle ESCAPE '\\' OR m.notes LIKE :needle ESCAPE '\\' OR EXISTS(SELECT 1 FROM utterances u JOIN recordings r2 ON r2.id=u.recordingId WHERE COALESCE(NULLIF(r2.logicalId,''),r2.id)=COALESCE(NULLIF(r.logicalId,''),r.id) AND r2.endReason NOT LIKE 'VOICE_SAMPLE%' AND u.hidden=0 AND COALESCE(u.overrideText,u.rawText) LIKE :needle ESCAPE '\\') OR EXISTS(SELECT 1 FROM analysis_search s JOIN analysis_runs a ON a.id=s.runId JOIN recordings r3 ON r3.id=s.recordingId WHERE COALESCE(NULLIF(r3.logicalId,''),r3.id)=COALESCE(NULLIF(r.logicalId,''),r.id) AND r3.endReason NOT LIKE 'VOICE_SAMPLE%' AND a.state IN ('COMPLETE','RESTORED_REVIEW') AND s.text LIKE :needle ESCAPE '\\') OR EXISTS(SELECT 1 FROM analysis_search ls JOIN logical_summary_jobs lj ON ls.runId='logical:'||lj.id WHERE lj.logicalId=COALESCE(NULLIF(r.logicalId,''),r.id) AND lj.state IN ('COMPLETE','RESTORED_HISTORY') AND ls.text LIKE :needle ESCAPE '\\')) AND (:personId IS NULL OR COALESCE(NULLIF(r.logicalId,''),r.id) IN (SELECT logicalId FROM person_conversations)) GROUP BY COALESCE(NULLIF(r.logicalId,''),r.id) HAVING sortAt>=:fromAt AND sortAt<:toAt"+HISTORY_ORDER+" LIMIT :limit OFFSET :offset")
 fun history(needle:String,fromAt:Long,toAt:Long,source:String,personId:String?,generation:Long,favorites:Boolean,limit:Int,offset:Int=0,newer:Boolean=false,pin:Boolean=true):Flow<List<HistoryGroup>>
}
