package cn.anran.aiassistant.direct.data

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.Executors
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName="recordings")
data class Recording(@PrimaryKey val id: String,val startedAt: Long,val endedAt: Long?,val path: String,val samples: Long=0,val endReason: String="ACTIVE",@ColumnInfo(defaultValue="''")val logicalId:String="")
@Dao interface Recordings {
 @Query("UPDATE recordings SET startedAt=:start,endedAt=:end WHERE id=:id AND endedAt IS NOT NULL")
 fun changeTime(id:String,start:Long,end:Long):Int
 @Insert(onConflict=OnConflictStrategy.ABORT) fun insert(record: Recording)
 @Query("UPDATE recordings SET endedAt=:time,path=:path,samples=:samples,endReason=:reason WHERE id=:id") fun finish(id:String,time:Long,path:String,samples:Long,reason:String)
 @Query("SELECT * FROM recordings ORDER BY startedAt DESC") fun observe(): Flow<List<Recording>>
 @Query("SELECT * FROM recordings WHERE endedAt IS NULL") fun unfinished():List<Recording>
 @Query("SELECT * FROM recordings WHERE id=:id") fun find(id:String):Recording?
 @Query("SELECT EXISTS(SELECT 1 FROM recordings WHERE id=:id AND NOT EXISTS (SELECT 1 FROM local_meta WHERE id=:tombstone))")
 fun acceptsDeferredWrite(id:String,tombstone:String):Boolean
 @Query("UPDATE recordings SET endReason='USER_ENDED' WHERE id=:id AND endedAt IS NOT NULL AND endReason!='USER_ENDED'") fun manualBarrier(id:String):Int
 @Query("UPDATE recordings SET endReason=CASE WHEN endReason LIKE 'VOICE_SAMPLE%' THEN 'VOICE_SAMPLE_RECOVERY_DEFERRED' ELSE 'RECOVERY_DEFERRED' END WHERE id=:id AND endedAt IS NULL") fun recoveryDeferred(id:String)
}
@Database(entities=[Recording::class,Utterance::class,TranscriptRevision::class,CloudJob::class,CloudUsage::class,RuleAlert::class,AnalysisRun::class,Person::class,VoiceGroup::class,VoiceSample::class,IdentityAssignment::class,IdentityRevision::class,PersonMerge::class,TaskCandidate::class,UserTask::class,TaskRevision::class,SessionMetadata::class,TaskIngestion::class,AnalysisSearch::class,ContextSuggestion::class,LocalMeta::class,LogicalSummaryJob::class,LogicalSummaryRequest::class,CaptureGap::class,VoiceSuggestion::class,AudioRecoveryReceipt::class,CaptureEvent::class,PersonContext::class,PersonContextRevision::class,ProfileCandidateRecord::class,ProfileFactRecord::class,ProfileReviewRecord::class,ProfileIngestion::class,PersonDetails::class,PersonRelation::class,PersonBirthday::class,PersonAvatar::class,PersonRelationEvent::class,PersonRelationMerge::class,TaskProgressRule::class,TaskProgressEvent::class,SavedConversationMindMap::class,LogicalHistoryState::class,MeetingAssistantTurn::class,ConversationEdit::class,MeetingBookmark::class],version=28,exportSchema=true)
abstract class LocalStore: RoomDatabase() {
 abstract fun recordings():Recordings
 abstract fun speech():SpeechData
 abstract fun reminders():ReminderData
 abstract fun analysis():AnalysisData
 abstract fun voices():VoiceData
 abstract fun personDetails():PersonDetailsData
 abstract fun personRelations():PersonRelationData
 abstract fun personRelationEvents():PersonRelationEventData
 abstract fun personRelationMerges():PersonRelationMergeData
 abstract fun personTalkSources():PersonTalkSourceData
 abstract fun taskProgress():TaskProgressData
 abstract fun mindMaps():ConversationMindMapData
 abstract fun personBirthdays():PersonBirthdayData
 abstract fun personAvatars():PersonAvatarData
 abstract fun business():BusinessData
 abstract fun contexts():ContextData
 abstract fun summaries():SummaryData
 abstract fun recoveries():AudioRecoveryData
 abstract fun suggestions():VoiceSuggestionData
 abstract fun gaps():CaptureGapData
 abstract fun events():CaptureEventData
 abstract fun profiles():ProfileData
 abstract fun personContexts():PersonContextData
 abstract fun maintenance():LocalMetaData
 abstract fun edits():ConversationEditData
 abstract fun bookmarks():MeetingBookmarkData
 abstract fun meetingAssistant():MeetingAssistantData
 companion object {
  @Volatile private var instance:LocalStore?=null
  private val writeExecutor=Executors.newSingleThreadExecutor()
  val writes=java.util.concurrent.Executor{command->val epoch=cn.anran.aiassistant.direct.maintenance.OperationGate.epoch.get();writeExecutor.execute{cn.anran.aiassistant.direct.maintenance.OperationGate.queued(epoch){command.run()}}}
  /** Same FIFO as audio metadata; caller must fence mutation inside its own finally-protected task. */
  fun observation(command:Runnable)=writeExecutor.execute(command)
  val MIGRATION_1_2=object:Migration(1,2){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("ALTER TABLE recordings ADD COLUMN logicalId TEXT NOT NULL DEFAULT ''")
   db.execSQL("UPDATE recordings SET logicalId=id")
   db.execSQL("CREATE TABLE IF NOT EXISTS utterances (id TEXT NOT NULL PRIMARY KEY,recordingId TEXT NOT NULL,epoch TEXT NOT NULL,startSample INTEGER NOT NULL,endSample INTEGER NOT NULL,rawText TEXT NOT NULL,overrideText TEXT,sourceSpeaker TEXT,final INTEGER NOT NULL,revision INTEGER NOT NULL,hidden INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS transcript_revisions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,utteranceId TEXT NOT NULL,revision INTEGER NOT NULL,text TEXT NOT NULL,actor TEXT NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS cloud_jobs (id TEXT NOT NULL PRIMARY KEY,recordingId TEXT NOT NULL,kind TEXT NOT NULL,startSample INTEGER NOT NULL,endSample INTEGER NOT NULL,state TEXT NOT NULL,generation INTEGER NOT NULL,createdAt INTEGER NOT NULL)")
  }}
  val MIGRATION_2_3=object:Migration(2,3){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN requestId TEXT")
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN objectKey TEXT")
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN errorCode TEXT")
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0")
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN cleanupState TEXT NOT NULL DEFAULT 'NOT_NEEDED'")
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN configId TEXT")
   db.execSQL("CREATE TABLE IF NOT EXISTS cloud_usage (id TEXT NOT NULL PRIMARY KEY,provider TEXT NOT NULL,kind TEXT NOT NULL,quantity REAL NOT NULL,unit TEXT NOT NULL,status TEXT NOT NULL,createdAt INTEGER NOT NULL)")
  }}
  val MIGRATION_3_4=object:Migration(3,4){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS rule_alerts (id TEXT NOT NULL PRIMARY KEY,recordingId TEXT NOT NULL,logicalId TEXT NOT NULL,sourceId TEXT NOT NULL,sourceRevision INTEGER NOT NULL,topic TEXT NOT NULL,text TEXT NOT NULL,evidence TEXT NOT NULL,level TEXT NOT NULL,channel TEXT NOT NULL,createdAt INTEGER NOT NULL,expiresAt INTEGER NOT NULL,state TEXT NOT NULL,ruleId TEXT NOT NULL,ruleVersion INTEGER NOT NULL,configRevision INTEGER NOT NULL,generation INTEGER NOT NULL,feedback TEXT,deliveryStatus TEXT NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS analysis_runs (id TEXT NOT NULL PRIMARY KEY,recordingId TEXT NOT NULL,kind TEXT NOT NULL,configRevision INTEGER NOT NULL,generation INTEGER NOT NULL,sources TEXT NOT NULL,result TEXT NOT NULL,state TEXT NOT NULL,error TEXT,createdAt INTEGER NOT NULL,policy TEXT NOT NULL)")
  }}
  val MIGRATION_4_5=object:Migration(4,5){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS people (id TEXT NOT NULL PRIMARY KEY,name TEXT NOT NULL,notes TEXT NOT NULL,consentAt INTEGER,consentVersion INTEGER NOT NULL,revokedAt INTEGER,deleted INTEGER NOT NULL,revision INTEGER NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS voice_groups (id TEXT NOT NULL PRIMARY KEY,alias TEXT NOT NULL,voiceConfigId TEXT NOT NULL,generation INTEGER NOT NULL,providerId TEXT,state TEXT NOT NULL,error TEXT,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS voice_samples (id TEXT NOT NULL PRIMARY KEY,personId TEXT NOT NULL,recordingId TEXT NOT NULL,startSample INTEGER NOT NULL,endSample INTEGER NOT NULL,alias TEXT NOT NULL,generation INTEGER NOT NULL,consentVersion INTEGER NOT NULL,consentAt INTEGER NOT NULL,state TEXT NOT NULL,quality TEXT NOT NULL,pcmHash TEXT NOT NULL,reviewedAt INTEGER,groupId TEXT,providerId TEXT,voiceConfigId TEXT,objectConfigId TEXT,objectKey TEXT,cleanupState TEXT NOT NULL,deleteRequestedAt INTEGER,providerDeleteState TEXT NOT NULL,error TEXT,createdAt INTEGER NOT NULL,nextAttemptAt INTEGER NOT NULL,providerCandidates TEXT NOT NULL,queryAttempts INTEGER NOT NULL,submitAt INTEGER)")
   db.execSQL("CREATE TABLE IF NOT EXISTS identity_assignments (utteranceId TEXT NOT NULL PRIMARY KEY,sourceRevision INTEGER NOT NULL,personId TEXT,sampleId TEXT,source TEXT NOT NULL,state TEXT NOT NULL,revision INTEGER NOT NULL,generation INTEGER NOT NULL,createdAt INTEGER NOT NULL,audioStart INTEGER NOT NULL,audioEnd INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS identity_revisions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,utteranceId TEXT NOT NULL,personId TEXT,source TEXT NOT NULL,state TEXT NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("ALTER TABLE cloud_jobs ADD COLUMN voiceRoster TEXT NOT NULL DEFAULT '[]'")
  }}
  val MIGRATION_5_6=object:Migration(5,6){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("ALTER TABLE people ADD COLUMN mergedInto TEXT")
   db.execSQL("ALTER TABLE people ADD COLUMN aliases TEXT NOT NULL DEFAULT ''")
   db.execSQL("ALTER TABLE people ADD COLUMN company TEXT NOT NULL DEFAULT ''")
   db.execSQL("ALTER TABLE people ADD COLUMN position TEXT NOT NULL DEFAULT ''")
   db.execSQL("ALTER TABLE people ADD COLUMN profession TEXT NOT NULL DEFAULT ''")
   db.execSQL("CREATE TABLE IF NOT EXISTS person_merges (id TEXT NOT NULL PRIMARY KEY,fromId TEXT NOT NULL,toId TEXT NOT NULL,generation INTEGER NOT NULL,createdAt INTEGER NOT NULL,undoneAt INTEGER)")
   db.execSQL("CREATE TABLE IF NOT EXISTS task_candidates (id TEXT NOT NULL PRIMARY KEY,runId TEXT NOT NULL,recordingId TEXT NOT NULL,sourceId TEXT NOT NULL,sourceRevision INTEGER NOT NULL,quote TEXT NOT NULL,text TEXT NOT NULL,ownerText TEXT,dueText TEXT,generation INTEGER NOT NULL,status TEXT NOT NULL,taskId TEXT,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS user_tasks (id TEXT NOT NULL PRIMARY KEY,title TEXT NOT NULL,owner TEXT,dueDate TEXT,dueText TEXT,zoneId TEXT NOT NULL,status TEXT NOT NULL,notes TEXT NOT NULL,recordingId TEXT,sourceId TEXT,sourceRevision INTEGER,quote TEXT NOT NULL,evidenceState TEXT NOT NULL,generation INTEGER NOT NULL,revision INTEGER NOT NULL,createdAt INTEGER NOT NULL,updatedAt INTEGER NOT NULL,deleted INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS task_revisions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,taskId TEXT NOT NULL,revision INTEGER NOT NULL,snapshot TEXT NOT NULL,actor TEXT NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS analysis_search (runId TEXT NOT NULL PRIMARY KEY,recordingId TEXT NOT NULL,text TEXT NOT NULL,generation INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS task_ingestions (runId TEXT NOT NULL PRIMARY KEY,generation INTEGER NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_task_candidates_sourceId ON task_candidates (sourceId)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_user_tasks_sourceId ON user_tasks (sourceId)")
   db.execSQL("CREATE TABLE IF NOT EXISTS session_metadata (logicalId TEXT NOT NULL PRIMARY KEY,title TEXT NOT NULL,labels TEXT NOT NULL,notes TEXT NOT NULL,revision INTEGER NOT NULL)")
  }}
  val MIGRATION_6_7=object:Migration(6,7){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS context_suggestions (id TEXT NOT NULL PRIMARY KEY,runId TEXT NOT NULL,recordingId TEXT NOT NULL,kind TEXT NOT NULL,profileId TEXT NOT NULL,sourceId TEXT NOT NULL,sourceRevision INTEGER NOT NULL,quote TEXT NOT NULL,reason TEXT NOT NULL,configRevision INTEGER NOT NULL,generation INTEGER NOT NULL,status TEXT NOT NULL,appliedRevision INTEGER,targetSelection TEXT NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_context_suggestions_runId ON context_suggestions(runId)")
  }}
  val MIGRATION_7_8=object:Migration(7,8){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS local_meta (id TEXT NOT NULL PRIMARY KEY,value TEXT NOT NULL)")
  }}
  val MIGRATION_8_9=object:Migration(8,9){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS logical_summary_jobs (id TEXT NOT NULL PRIMARY KEY,logicalId TEXT NOT NULL,anchorId TEXT NOT NULL,generation INTEGER NOT NULL,configRevision INTEGER NOT NULL,providerFingerprint TEXT NOT NULL,model TEXT NOT NULL,inputHash TEXT NOT NULL,policy TEXT NOT NULL,plan TEXT NOT NULL,state TEXT NOT NULL,finalRequestId TEXT,error TEXT,createdAt INTEGER NOT NULL,updatedAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_logical_summary_jobs_logicalId ON logical_summary_jobs(logicalId)")
   db.execSQL("CREATE TABLE IF NOT EXISTS logical_summary_requests (id TEXT NOT NULL PRIMARY KEY,logicalId TEXT NOT NULL,generation INTEGER NOT NULL,configRevision INTEGER NOT NULL,providerFingerprint TEXT NOT NULL,model TEXT NOT NULL,kind TEXT NOT NULL,input TEXT NOT NULL,output TEXT NOT NULL,state TEXT NOT NULL,attempts INTEGER NOT NULL,submittedAt INTEGER,error TEXT,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_logical_summary_requests_logicalId_generation ON logical_summary_requests(logicalId,generation)")
  }}
  val MIGRATION_9_10=object:Migration(9,10){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS capture_gaps (id TEXT NOT NULL PRIMARY KEY,logicalId TEXT,beforeRecordingId TEXT,afterRecordingId TEXT,beforeSample INTEGER,afterSample INTEGER,reason TEXT NOT NULL,startedAt INTEGER NOT NULL,endedAt INTEGER,durationMs INTEGER,startElapsed INTEGER,endElapsed INTEGER,clockId TEXT,certainty TEXT NOT NULL,state TEXT NOT NULL,generation INTEGER NOT NULL,revision INTEGER NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_capture_gaps_logicalId ON capture_gaps(logicalId)")
  }}
  val MIGRATION_10_11=object:Migration(10,11){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE INDEX IF NOT EXISTS index_utterances_recordingId_startSample ON utterances(recordingId,startSample)")
   db.execSQL("CREATE TABLE IF NOT EXISTS voice_suggestions (id TEXT NOT NULL PRIMARY KEY,utteranceId TEXT NOT NULL,sourceRevision INTEGER NOT NULL,assignmentRevision INTEGER NOT NULL,personId TEXT NOT NULL,consentVersion INTEGER NOT NULL,consentAt INTEGER NOT NULL,recordingId TEXT NOT NULL,sourceStart INTEGER NOT NULL,sourceEnd INTEGER NOT NULL,startSample INTEGER NOT NULL,endSample INTEGER NOT NULL,generation INTEGER NOT NULL,origin TEXT NOT NULL,state TEXT NOT NULL,quality TEXT NOT NULL,pcmHash TEXT NOT NULL,sampleId TEXT,reason TEXT,createdAt INTEGER NOT NULL,updatedAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_voice_suggestions_recordingId ON voice_suggestions(recordingId)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_voice_suggestions_sampleId ON voice_suggestions(sampleId)")
  }}
  val MIGRATION_11_12=object:Migration(11,12){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS audio_recoveries (id TEXT NOT NULL PRIMARY KEY,recordingId TEXT,targetRecordingId TEXT,sourceRelative TEXT,sourceBytes INTEGER NOT NULL,sourceModifiedAt INTEGER NOT NULL,sourceSha256 TEXT NOT NULL,headerHex TEXT NOT NULL,tailHex TEXT NOT NULL,samples INTEGER NOT NULL,copySha256 TEXT,mode TEXT NOT NULL,state TEXT NOT NULL,generation INTEGER NOT NULL,timeBasis TEXT NOT NULL,evidence TEXT NOT NULL,error TEXT,reviewedAt INTEGER,createdAt INTEGER NOT NULL,updatedAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_audio_recoveries_recordingId ON audio_recoveries(recordingId)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_audio_recoveries_state_generation ON audio_recoveries(state,generation)")
  }}
  val MIGRATION_12_13=object:Migration(12,13){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS capture_events (id TEXT NOT NULL PRIMARY KEY,generation INTEGER NOT NULL,runId TEXT NOT NULL,sequence INTEGER NOT NULL,clockId TEXT NOT NULL,observedAt INTEGER NOT NULL,elapsedAt INTEGER NOT NULL,kind TEXT NOT NULL,mode TEXT NOT NULL,recordingId TEXT,logicalId TEXT,samples INTEGER,anchor TEXT NOT NULL,detail TEXT NOT NULL,omittedBefore INTEGER NOT NULL,scope TEXT NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_capture_events_recordingId_observedAt ON capture_events(recordingId,observedAt)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_capture_events_runId_sequence ON capture_events(runId,sequence)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_capture_events_generation_observedAt ON capture_events(generation,observedAt)")
  }}
  val MIGRATION_13_14=object:Migration(13,14){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_contexts (personId TEXT NOT NULL PRIMARY KEY,personRevision INTEGER NOT NULL,fields TEXT NOT NULL,allowCloudCandidate INTEGER NOT NULL,revision INTEGER NOT NULL,generation INTEGER NOT NULL,state TEXT NOT NULL,approvedAt INTEGER,createdAt INTEGER NOT NULL,updatedAt INTEGER NOT NULL)")
   db.execSQL("CREATE TABLE IF NOT EXISTS person_context_revisions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,personId TEXT NOT NULL,revision INTEGER NOT NULL,snapshot TEXT NOT NULL,actor TEXT NOT NULL,generation INTEGER NOT NULL,createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_context_revisions_personId ON person_context_revisions(personId)")
  }}
  val MIGRATION_14_15=object:Migration(14,15){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS profile_candidates (id TEXT NOT NULL PRIMARY KEY,generation INTEGER NOT NULL,revision INTEGER NOT NULL,state TEXT NOT NULL,subjectId TEXT,acceptedFactId TEXT,createdAt INTEGER NOT NULL,lastEvidenceAt INTEGER NOT NULL,snapshot TEXT NOT NULL,dedupKey TEXT NOT NULL,runId TEXT NOT NULL,originKind TEXT NOT NULL,modelRef TEXT)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_profile_candidates_generation_dedupKey ON profile_candidates(generation,dedupKey)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_candidates_runId ON profile_candidates(runId)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_candidates_state_createdAt ON profile_candidates(state,createdAt)")
   db.execSQL("CREATE TABLE IF NOT EXISTS profile_facts (id TEXT NOT NULL PRIMARY KEY,personId TEXT NOT NULL,fieldKey TEXT NOT NULL,value TEXT NOT NULL,candidateId TEXT NOT NULL,generation INTEGER NOT NULL,revision INTEGER NOT NULL,evidenceState TEXT NOT NULL,deleted INTEGER NOT NULL,createdAt INTEGER NOT NULL,updatedAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_facts_personId_fieldKey ON profile_facts(personId,fieldKey)")
   db.execSQL("CREATE TABLE IF NOT EXISTS profile_reviews (id TEXT NOT NULL PRIMARY KEY,candidateId TEXT NOT NULL,personId TEXT,factId TEXT,generation INTEGER NOT NULL,actor TEXT NOT NULL,beforeSnapshot TEXT,afterSnapshot TEXT NOT NULL,createdAt INTEGER NOT NULL,provenance TEXT NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_reviews_candidateId ON profile_reviews(candidateId)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_reviews_personId ON profile_reviews(personId)")
   db.execSQL("CREATE TABLE IF NOT EXISTS profile_ingestions (runId TEXT NOT NULL PRIMARY KEY,generation INTEGER NOT NULL,createdAt INTEGER NOT NULL)")
  }}
  val MIGRATION_15_16=object:Migration(15,16){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_details (personId TEXT NOT NULL PRIMARY KEY, gender TEXT, phone TEXT, birthDate TEXT, observedAge INTEGER, observedOn TEXT)")
  }}
  val MIGRATION_16_17=object:Migration(16,17){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_relations (id TEXT NOT NULL PRIMARY KEY, personA TEXT NOT NULL, personB TEXT NOT NULL, bToA TEXT NOT NULL, aToB TEXT NOT NULL, revision INTEGER NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_person_relations_personA_personB_bToA_aToB ON person_relations(personA,personB,bToA,aToB)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relations_personB ON person_relations(personB)")
  }}
  val MIGRATION_17_18=object:Migration(17,18){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_birthdays (personId TEXT NOT NULL PRIMARY KEY, calendar TEXT NOT NULL, year INTEGER, month INTEGER NOT NULL, day INTEGER NOT NULL, leapMonth INTEGER NOT NULL, remindBeforeDays INTEGER, remindOnDay INTEGER NOT NULL)")
  }}
  val MIGRATION_18_19=object:Migration(18,19){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_avatars (personId TEXT NOT NULL PRIMARY KEY, jpegBase64 TEXT NOT NULL)")
  }}
  val MIGRATION_19_20=object:Migration(19,20){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_relation_events (id TEXT NOT NULL PRIMARY KEY, relationId TEXT, candidateId TEXT, factId TEXT, personA TEXT NOT NULL, personB TEXT NOT NULL, action TEXT NOT NULL, beforeSnapshot TEXT, afterSnapshot TEXT, alternatives TEXT NOT NULL, createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relation_events_relationId ON person_relation_events (relationId)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_person_relation_events_candidateId ON person_relation_events (candidateId)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relation_events_personA_personB ON person_relation_events (personA, personB)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relation_events_personB ON person_relation_events (personB)")
  }}
  val MIGRATION_20_21=object:Migration(20,21){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS person_relation_merges (id TEXT NOT NULL, sourceRelationId TEXT NOT NULL, targetRelationId TEXT NOT NULL, scopeA TEXT NOT NULL, scopeB TEXT NOT NULL, sourceA TEXT NOT NULL, sourceB TEXT NOT NULL, targetA TEXT NOT NULL, targetB TEXT NOT NULL, sourceSnapshot TEXT NOT NULL, targetSnapshot TEXT NOT NULL, createdAt INTEGER NOT NULL, endedAt INTEGER, ending TEXT, PRIMARY KEY(id))")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relation_merges_sourceRelationId_endedAt ON person_relation_merges (sourceRelationId, endedAt)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relation_merges_targetRelationId_endedAt ON person_relation_merges (targetRelationId, endedAt)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_person_relation_merges_scopeA_scopeB_endedAt ON person_relation_merges (scopeA, scopeB, endedAt)")
  }}
  val MIGRATION_21_22=object:Migration(21,22){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE INDEX IF NOT EXISTS index_identity_assignments_personId_generation ON identity_assignments (personId, generation)")
  }}
  val MIGRATION_22_23=object:Migration(22,23){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS task_progress_rules (taskId TEXT NOT NULL, generation INTEGER NOT NULL, revision INTEGER NOT NULL, allowStart INTEGER NOT NULL, allowComplete INTEGER NOT NULL, armedAt INTEGER, PRIMARY KEY(taskId))")
   db.execSQL("CREATE TABLE IF NOT EXISTS task_progress_events (id TEXT NOT NULL, taskId TEXT NOT NULL, generation INTEGER NOT NULL, taskRevision INTEGER NOT NULL, ruleRevision INTEGER NOT NULL, recordingId TEXT NOT NULL, sourceId TEXT NOT NULL, sourceRevision INTEGER NOT NULL, audioStart INTEGER NOT NULL, audioEnd INTEGER NOT NULL, quote TEXT NOT NULL, fromStatus TEXT NOT NULL, toStatus TEXT NOT NULL, createdAt INTEGER NOT NULL, restored INTEGER NOT NULL, PRIMARY KEY(id))")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_task_progress_rules_generation_armedAt ON task_progress_rules (generation, armedAt)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_task_progress_events_taskId_taskRevision ON task_progress_events (taskId, taskRevision)")
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_task_progress_events_taskId_recordingId_audioStart_audioEnd ON task_progress_events (taskId, recordingId, audioStart, audioEnd)")
  }}
  val MIGRATION_23_24=object:Migration(23,24){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS conversation_mind_maps (logicalId TEXT NOT NULL, revision INTEGER NOT NULL, updatedAt INTEGER NOT NULL, document TEXT NOT NULL, PRIMARY KEY(logicalId))")
  }}
  val MIGRATION_24_25=object:Migration(24,25){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS `logical_history_state` (`logicalId` TEXT NOT NULL, `pinnedAt` INTEGER, `favoritedAt` INTEGER, `autoTitle` TEXT, `titleJobId` TEXT, `titleRequestId` TEXT, PRIMARY KEY(`logicalId`))")
  }}
  val MIGRATION_25_26=object:Migration(25,26){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS `meeting_assistant_turns` (`sourceId` TEXT NOT NULL, `logicalId` TEXT NOT NULL, `recordingId` TEXT NOT NULL, `sourceEpoch` TEXT NOT NULL, `sourceRevision` INTEGER NOT NULL, `startSample` INTEGER NOT NULL, `endSample` INTEGER NOT NULL, `wakeStartSample` INTEGER NOT NULL, `wakeEndSample` INTEGER NOT NULL, `question` TEXT NOT NULL, `answer` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `delivery` TEXT NOT NULL, `playbackFrom` INTEGER, `playbackUntil` INTEGER, `sourceKind` TEXT NOT NULL, `publicSources` TEXT NOT NULL, `searchedAt` INTEGER, `contextSources` TEXT NOT NULL, `continuationSource` TEXT, `meetingContext` TEXT NOT NULL, PRIMARY KEY(`sourceId`))")
   db.execSQL("CREATE INDEX IF NOT EXISTS `index_meeting_assistant_turns_logicalId_createdAt` ON `meeting_assistant_turns` (`logicalId`, `createdAt`)")
  }}
  val MIGRATION_26_27=object:Migration(26,27){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS conversation_edits (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, logicalId TEXT NOT NULL, generation INTEGER NOT NULL, kind TEXT NOT NULL, recordingId TEXT, utteranceId TEXT, sourceRevision INTEGER, beforeValue TEXT NOT NULL, afterValue TEXT NOT NULL, createdAt INTEGER NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_conversation_edits_logicalId_id ON conversation_edits (logicalId, id)")
  }}
  val MIGRATION_27_28=object:Migration(27,28){override fun migrate(db:SupportSQLiteDatabase){
   db.execSQL("CREATE TABLE IF NOT EXISTS meeting_bookmarks (id TEXT NOT NULL PRIMARY KEY, logicalId TEXT NOT NULL, recordingId TEXT NOT NULL, sample INTEGER NOT NULL, createdAt INTEGER NOT NULL, jpegBase64 TEXT, candidates TEXT NOT NULL, selected TEXT NOT NULL)")
   db.execSQL("CREATE INDEX IF NOT EXISTS index_meeting_bookmarks_logicalId_createdAt ON meeting_bookmarks (logicalId, createdAt)")
  }}
  fun get(context:Context):LocalStore=instance?:synchronized(this){instance?:Room.databaseBuilder(context.applicationContext,LocalStore::class.java,"direct.db").addMigrations(MIGRATION_1_2,MIGRATION_2_3,MIGRATION_3_4,MIGRATION_4_5,MIGRATION_5_6,MIGRATION_6_7,MIGRATION_7_8,MIGRATION_8_9,MIGRATION_9_10,MIGRATION_10_11,MIGRATION_11_12,MIGRATION_12_13,MIGRATION_13_14,MIGRATION_14_15,MIGRATION_15_16,MIGRATION_16_17,MIGRATION_17_18,MIGRATION_18_19,MIGRATION_19_20,MIGRATION_20_21,MIGRATION_21_22,MIGRATION_22_23,MIGRATION_23_24,MIGRATION_24_25,MIGRATION_25_26,MIGRATION_26_27,MIGRATION_27_28).build().also {instance=it}}
 }
}
