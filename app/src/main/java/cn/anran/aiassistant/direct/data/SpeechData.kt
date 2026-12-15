package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="utterances",indices=[Index(value=["recordingId","startSample"])])
data class Utterance(@PrimaryKey val id:String,val recordingId:String,val epoch:String,val startSample:Long,val endSample:Long,val rawText:String,val overrideText:String?=null,val sourceSpeaker:String?=null,val final:Boolean=false,val revision:Int=1,val hidden:Boolean=false){val displayText:String get()=overrideText?:rawText}
@Entity(tableName="transcript_revisions")
data class TranscriptRevision(@PrimaryKey(autoGenerate=true)val id:Long=0,val utteranceId:String,val revision:Int,val text:String,val actor:String,val createdAt:Long=System.currentTimeMillis())
@Entity(tableName="cloud_jobs")
data class CloudJob(@PrimaryKey val id:String,val recordingId:String,val kind:String,val startSample:Long,val endSample:Long,val state:String="QUEUED",val generation:Long,val createdAt:Long=System.currentTimeMillis(),val requestId:String?=null,val objectKey:String?=null,val errorCode:String?=null,@ColumnInfo(defaultValue="0")val attempts:Int=0,@ColumnInfo(defaultValue="'NOT_NEEDED'")val cleanupState:String="NOT_NEEDED",val configId:String?=null,@ColumnInfo(defaultValue="'[]'")val voiceRoster:String="[]")
data class FileJobTurn(@Embedded val job:CloudJob,val retryAt:Long)
@Entity(tableName="cloud_usage")
data class CloudUsage(@PrimaryKey val id:String,val provider:String,val kind:String,val quantity:Double,val unit:String,val status:String,val createdAt:Long=System.currentTimeMillis())
data class DailyCloudUsage(val audioSeconds:Double,val textRequests:Long)
private const val SPEAKER_CONFLICTS="SELECT u.id FROM utterances u JOIN recordings r ON r.id=u.recordingId WHERE CASE WHEN r.logicalId='' THEN r.id ELSE r.logicalId END=:logical AND u.hidden=0 AND EXISTS(SELECT 1 FROM utterances o WHERE o.recordingId=u.recordingId AND o.epoch=u.epoch AND o.id!=u.id AND o.hidden=0 AND o.final=1 AND o.endSample>o.startSample AND o.startSample<u.endSample AND o.endSample>u.startSample AND o.sourceSpeaker IS NOT u.sourceSpeaker)"
private const val HAS_SPEAKER_CONFLICT="SELECT EXISTS(SELECT 1 FROM utterances u JOIN utterances o ON o.recordingId=u.recordingId AND o.epoch=u.epoch AND o.id!=u.id WHERE u.id=:id AND o.hidden=0 AND o.final=1 AND o.endSample>o.startSample AND o.startSample<u.endSample AND o.endSample>u.startSample AND o.sourceSpeaker IS NOT u.sourceSpeaker)"
@Dao interface SpeechData {
 @Query(HAS_SPEAKER_CONFLICT)fun speakerConflict(id:String):Boolean
 @Query(HAS_SPEAKER_CONFLICT)fun observeSpeakerConflict(id:String):Flow<Boolean>
 @Query(SPEAKER_CONFLICTS)fun speakerConflicts(logical:String):Flow<List<String>>
 @Query(SPEAKER_CONFLICTS)fun speakerConflictsNow(logical:String):List<String>
 @Query("SELECT * FROM utterances WHERE id IN (:ids)")fun contextRows(ids:List<String>):List<Utterance>
 @Query("SELECT * FROM utterances WHERE hidden=0 ORDER BY recordingId,startSample,id")fun observe():Flow<List<Utterance>>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND hidden=0 ORDER BY startSample,id")fun visible(recording:String):Flow<List<Utterance>>
 @Query("SELECT * FROM transcript_revisions WHERE utteranceId=:id ORDER BY revision DESC,id DESC")fun revisionsFor(id:String):List<TranscriptRevision>
 @Query("""WITH candidates AS (
  SELECT id FROM utterances WHERE recordingId=:recording AND startSample>=:start
  AND endSample<=:end AND final=1 AND hidden=1 AND overrideText IS NULL
 ), lastRevision AS (
  SELECT r.utteranceId,r.revision,MAX(r.id) AS revisionId FROM transcript_revisions r
  WHERE r.utteranceId IN (SELECT id FROM candidates)
  GROUP BY r.utteranceId,r.revision
 ) SELECT u.* FROM lastRevision l JOIN transcript_revisions e ON e.id=l.revisionId
 JOIN utterances u ON u.id=l.utteranceId AND u.revision=l.revision
 WHERE e.actor='ASSISTANT_PLAYBACK_ECHO' AND e.text=u.rawText
 ORDER BY u.startSample,u.id""")
 fun confirmedEchoesInClip(recording:String,start:Long,end:Long):List<Utterance>
 @Query("SELECT * FROM cloud_jobs ORDER BY createdAt DESC LIMIT 50")fun recentJobs():Flow<List<CloudJob>>
 @Query("SELECT COUNT(*) FROM cloud_jobs")fun jobCount():Flow<Int>
 @Query("SELECT * FROM cloud_jobs WHERE recordingId IN (:ids) ORDER BY createdAt DESC")fun jobsFor(ids:List<String>):Flow<List<CloudJob>>
 @Query("SELECT EXISTS(SELECT 1 FROM utterances WHERE recordingId=:id AND final=1 AND hidden=0 AND trim(COALESCE(overrideText,rawText))<>'')")
 fun hasImportedText(id:String):Boolean
 @Query("SELECT * FROM cloud_jobs WHERE recordingId=:id")fun recordingJobs(id:String):List<CloudJob>
 @Query("SELECT j.id FROM cloud_jobs j JOIN cloud_usage u ON u.id='file:'||j.id WHERE j.recordingId=:recording AND j.generation=:generation AND u.provider='volc_asr' AND u.kind IN ('file_audio','file_identity_audio') AND u.status='COMPLETED_ESTIMATE'")
 fun returnedImportJobs(recording:String,generation:Long):List<String>
 @Query("SELECT * FROM cloud_usage ORDER BY createdAt DESC LIMIT 100")fun recentUsage():Flow<List<CloudUsage>>
 @Query("""
  SELECT COALESCE(SUM(CASE WHEN provider='volc_asr' AND unit='submitted_audio_seconds_estimate'
    AND quantity>0 THEN quantity ELSE 0.0 END),0.0) AS audioSeconds,
   COUNT(CASE WHEN provider='ark' AND unit IN ('request_count','request_attempt_count')
    AND quantity=1 THEN 1 END) AS textRequests
  FROM cloud_usage WHERE createdAt>=:start AND createdAt<:end AND provider IN ('volc_asr','ark')
 """)fun dailyUsage(start:Long,end:Long):DailyCloudUsage
 @Query("SELECT * FROM utterances WHERE epoch=:epoch")fun epoch(epoch:String):List<Utterance>
 @Query("SELECT * FROM utterances WHERE recordingId=:recordingId")fun recording(recordingId:String):List<Utterance>
 // Include this job's older rows so replay still sees a manual correction with a moved anchor.
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND hidden=0 AND (epoch=:epoch OR (startSample<:end AND endSample>:start))")
 fun fileContext(recording:String,epoch:String,start:Long,end:Long):List<Utterance>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND epoch=:epoch AND final=0 AND hidden=0 AND overrideText IS NULL AND startSample BETWEEN :start AND :end AND (id=(epoch||':draft') OR instr(id,epoch||':draft:')=1)")
 fun unlocatedRealtimeDrafts(recording:String,epoch:String,start:Long,end:Long):List<Utterance>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND epoch=:epoch AND final=0 AND hidden=0 AND overrideText IS NULL AND startSample IN (:starts) AND instr(id,epoch||':bounded:')=1")
 fun boundedDrafts(recording:String,epoch:String,starts:List<Long>):List<Utterance>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND final=0 AND hidden=0 AND overrideText IS NULL AND (id=(epoch||':draft') OR instr(id,epoch||':draft:')=1)")
 fun previousRealtimeDrafts(recording:String):List<Utterance>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND final=1 AND hidden=0 AND startSample<=:end AND endSample>=:start")
 fun timedFinalsForDraftRepair(recording:String,start:Long,end:Long):List<Utterance>
 @Query("SELECT COALESCE(overrideText,rawText) FROM utterances WHERE recordingId=:recording AND final=1 AND hidden=0 AND startSample>=0 AND endSample>startSample AND id!=(epoch||':draft') AND instr(id,epoch||':draft:')!=1 ORDER BY startSample DESC,id LIMIT 2")
 fun recentFinalText(recording:String):List<String>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND epoch=:epoch AND hidden=0 AND overrideText IS NULL AND startSample BETWEEN :start AND :end AND endSample<=:end AND endSample>startSample")
 fun replaceableInRange(recording:String,epoch:String,start:Long,end:Long):List<Utterance>
 @Query("SELECT u.* FROM utterances u JOIN identity_assignments a ON a.utteranceId=u.id WHERE u.recordingId=:recording AND u.final=1 AND u.startSample<:end AND u.endSample>:start AND a.generation=:generation AND (a.source='CLOUD_CONFLICT' OR (u.hidden=0 AND a.source IN ('CLOUD_FILE','CLOUD_STREAM')))")
 fun cloudClaimTurns(recording:String,start:Long,end:Long,generation:Long):List<Utterance>
 @Query("SELECT * FROM utterances WHERE id=:id")fun row(id:String):Utterance?
 @Query("SELECT EXISTS(SELECT 1 FROM utterances WHERE recordingId=:recording AND id!=:exclude AND id!=:matchingDraft AND hidden=0 AND startSample>=0 AND endSample>startSample AND id!=(epoch||':draft') AND instr(id,epoch||':draft:')!=1 AND startSample<:end AND endSample>:start)")
 fun overlaps(recording:String,exclude:String,start:Long,end:Long,matchingDraft:String=exclude):Boolean
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun put(row:Utterance)
 @Insert fun revision(row:TranscriptRevision)
 @Query("UPDATE utterances SET hidden=1 WHERE id=:id")fun hide(id:String)
 @Query("UPDATE utterances SET hidden=1 WHERE final=0 AND overrideText IS NULL AND hidden=0 AND instr(id,epoch||':doubao:')=1 AND substr(id,-6)=':draft'")
 fun hideInterruptedDoubaoDrafts()
 @Query("SELECT * FROM cloud_jobs ORDER BY createdAt DESC")fun jobs():Flow<List<CloudJob>>
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun enqueue(job:CloudJob):Long
 @Query("SELECT * FROM cloud_jobs WHERE id=:id")fun job(id:String):CloudJob?
 @Query("SELECT * FROM cloud_jobs WHERE recordingId=:recording AND generation=:generation AND kind='BACKFILL_ASR' ORDER BY createdAt,id LIMIT 1001")
 fun recoveryJobs(recording:String,generation:Long):List<CloudJob>
 @Query("SELECT * FROM utterances WHERE recordingId=:recording AND final=1 AND hidden=0 AND instr(id,epoch||':uncovered:')!=1 AND instr(id,epoch||':timed-words:')!=1 AND startSample<:end AND endSample>:start")
 fun voiceBackfillTurns(recording:String,start:Long,end:Long):List<Utterance>
 @Query("SELECT MAX(endSample) FROM utterances WHERE recordingId=:recording AND hidden=0 AND startSample>=0 AND endSample>startSample AND id!=(epoch||':draft') AND instr(id,epoch||':draft:')!=1 AND (final=1 OR overrideText IS NOT NULL)")
 fun settledRecoveryEnd(recording:String):Long?
 @Query("SELECT startSample AS `start`,endSample AS `end` FROM utterances WHERE recordingId=:recording AND hidden=0 AND startSample>=0 AND endSample>startSample AND id!=(epoch||':draft') AND instr(id,epoch||':draft:')!=1 AND (final=1 OR overrideText IS NOT NULL)")
 fun locatedCoverage(recording:String):List<SampleRange>
 @Update fun updateJob(job:CloudJob)
 @Query("""SELECT * FROM cloud_jobs WHERE kind IN ('BACKFILL_ASR','IDENTITY_BACKFILL') AND
   ((objectKey IS NOT NULL AND configId IS NOT NULL AND cleanupState IN ('REUSE_HELD','PENDING')
     AND state IN ('FINISHED_WITH_ERROR','CANCELLED','REJECTED','SUCCEEDED'))
    OR (objectKey IS NOT NULL AND configId IS NOT NULL AND cleanupState='PENDING' AND requestId IS NULL AND attempts=0
     AND state IN ('QUEUED','PREPARING','UPLOADING','WAITING_AUTH','WAITING_STORAGE','WAITING_CONFIG')
     AND EXISTS (SELECT 1 FROM local_meta m WHERE m.id='file-numbered:'||cloud_jobs.id AND m.value LIKE '1|%'))
    OR (state='WAITING_AUTH' AND requestId IS NULL AND attempts=0 AND errorCode IN ('PHONE_WIFI','PHONE_PAUSED')))""")
 fun recoverableFileObjects():List<CloudJob>
 @Query("SELECT EXISTS(SELECT 1 FROM cloud_jobs WHERE id!=:owner AND objectKey=:objectKey AND cleanupState!='VERIFIED')")
 fun sharedFileObject(owner:String,objectKey:String):Boolean
 @Query("SELECT * FROM cloud_jobs WHERE kind='IDENTITY_BACKFILL' AND state IN ('QUEUED','PREPARING','UPLOADING','WAITING_STORAGE') AND requestId IS NULL AND objectKey IS NOT NULL AND cleanupState='PENDING'")
 fun stagedIdentityUploads():List<CloudJob>
 @Query("UPDATE cloud_jobs SET state='CLEANUP_PENDING',errorCode=:reason WHERE id=:id AND kind='IDENTITY_BACKFILL' AND state IN ('QUEUED','PREPARING','UPLOADING','WAITING_STORAGE') AND requestId IS NULL AND objectKey=:objectKey AND cleanupState='PENDING'")
 fun markStagedIdentityCleanup(id:String,objectKey:String,reason:String):Int
 // A future turn is returned only when nothing can run now. Due retries and first
 // attempts alternate, and an older failed job goes to the back of its own queue.
 @Query("""
  WITH revoked_objects AS (
   SELECT id FROM cloud_jobs WHERE state IN ('QUEUED','PREPARING','UPLOADING','WAITING_STORAGE')
    AND requestId IS NULL AND objectKey IS NOT NULL AND cleanupState='PENDING'
    AND (NOT :storageAllowed OR (kind='BACKFILL_ASR' AND NOT :asrAllowed)
      OR (kind='IDENTITY_BACKFILL' AND NOT :identityAllowed))),
  candidates AS (
   SELECT j.*, CASE WHEN j.id IN (SELECT id FROM revoked_objects) THEN 0
     WHEN CAST(m.value AS INTEGER) BETWEEN 1 AND :latestRetry THEN CAST(m.value AS INTEGER) ELSE 0 END AS retryAt
   FROM cloud_jobs j LEFT JOIN local_meta m ON m.id='file-retry:'||j.id
     AND substr(m.value,instr(m.value,'/'))='/'||j.generation||'/'||j.state
   WHERE j.kind IN ('BACKFILL_ASR','IDENTITY_BACKFILL')
    AND (j.state IN ('SUBMITTING','UNKNOWN_SUBMISSION','RUNNING','RESULT_SAVED','CLEANUP_PENDING')
     OR (j.state IN ('QUEUED','PREPARING','UPLOADING') AND :allowNewProcessing AND :storageAllowed
      AND ((j.kind='BACKFILL_ASR' AND :asrAllowed) OR (j.kind='IDENTITY_BACKFILL' AND :identityAllowed)))
     OR j.id IN (SELECT id FROM revoked_objects))
  )
  SELECT * FROM candidates
   ORDER BY CASE WHEN retryAt>:now THEN retryAt ELSE 0 END,
    CASE WHEN retryAt=0 AND (state='CLEANUP_PENDING' OR id IN (SELECT id FROM revoked_objects)) THEN 0
     WHEN (retryAt>0)=:preferRetry THEN 1 ELSE 2 END, retryAt,
    CASE WHEN state='RESULT_SAVED' THEN 1 WHEN state='RUNNING' THEN 2
     WHEN state IN ('UNKNOWN_SUBMISSION','SUBMITTING') THEN 3 ELSE 4 END,createdAt,id LIMIT 1
 """)
 fun nextJob(storageAllowed:Boolean,asrAllowed:Boolean,identityAllowed:Boolean,allowNewProcessing:Boolean,
             now:Long,latestRetry:Long,preferRetry:Boolean):FileJobTurn?
 @Query("DELETE FROM local_meta WHERE id>='file-retry:' AND id<'file-retry;' AND NOT EXISTS (SELECT 1 FROM cloud_jobs j WHERE j.id=substr(local_meta.id,length('file-retry:')+1) AND substr(local_meta.value,instr(local_meta.value,'/'))='/'||j.generation||'/'||j.state)")
 fun pruneFileRetries():Int
 @Query("UPDATE cloud_jobs SET state='QUEUED',errorCode=NULL WHERE kind='IDENTITY_BACKFILL' AND generation=:generation AND state='WAITING_AUTH' AND requestId IS NULL AND attempts=0 AND objectKey IS NULL AND cleanupState='NOT_NEEDED' AND errorCode=:reason AND (:recording IS NULL OR recordingId=:recording) AND NOT EXISTS (SELECT 1 FROM local_meta WHERE id='voice-plan:'||cloud_jobs.generation||':'||cloud_jobs.recordingId AND value LIKE 'held:%')")
 fun resumeAutomaticVoiceFiles(generation:Long,reason:String,recording:String?):Int
 @Query("SELECT * FROM cloud_jobs WHERE kind='IDENTITY_BACKFILL' AND recordingId=:recording AND generation=:generation AND id>=:lower AND id<:upper AND (errorCode IN (:covered,:noRoster) OR (:manual=1 AND errorCode=:waiting)) AND requestId IS NULL AND attempts=0")
 fun deferredIdentityParts(recording:String,generation:Long,lower:String,upper:String,covered:String,noRoster:String,manual:Boolean,waiting:String):List<CloudJob>
 @Query("SELECT * FROM cloud_jobs WHERE kind='IDENTITY_BACKFILL' AND recordingId=:recording AND generation=:generation AND id>=:lower AND id<:upper")
 fun identityFileParts(recording:String,generation:Long,lower:String,upper:String):List<CloudJob>
 @Query("SELECT * FROM cloud_jobs WHERE state IN ('WAITING_CONFIG','WAITING_CLEANUP_CONFIG','WAITING_AUTH','WAITING_STORAGE') OR (state='NEEDS_REVIEW' AND requestId IS NOT NULL)")fun waitingJobs():List<CloudJob>
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun usage(row:CloudUsage)
 @Query("SELECT * FROM cloud_usage ORDER BY createdAt DESC")fun usage():Flow<List<CloudUsage>>
}

data class SampleRange(val start:Long,val end:Long){init{require(start>=0&&end>=start)}}
object Coverage {
 fun merge(ranges:List<SampleRange>):List<SampleRange> = buildList{
  for(range in ranges.sortedBy{it.start}){
   val last=lastOrNull()
   if(last!=null&&last.end>=range.start)set(lastIndex,SampleRange(last.start,maxOf(last.end,range.end)))
   else add(range)
  }
 }

 /** Gaps are relative to local audio; sent packets or drafts are not final coverage. */
 fun missing(range:SampleRange,covered:List<SampleRange>):List<SampleRange>{
  var at=range.start;val missing=mutableListOf<SampleRange>()
  covered.sortedBy{it.start}.forEach{part->
   val start=part.start.coerceIn(range.start,range.end);val end=part.end.coerceIn(range.start,range.end)
   if(start>at)missing+=SampleRange(at,start)
   at=maxOf(at,end)
  }
  if(at<range.end)missing+=SampleRange(at,range.end)
  return missing
 }
}

object TranscriptReducer {
 fun isBoundedDraft(row:Utterance)=row.id.startsWith("${row.epoch}:bounded:")
 fun sameBoundedTurn(first:Utterance,second:Utterance):Boolean{
  if(first.recordingId!=second.recordingId || first.epoch!=second.epoch || first.startSample!=second.startSample)return false
  if(first.sourceSpeaker!=null && second.sourceSpeaker!=null)return first.sourceSpeaker==second.sourceSpeaker
  // With no speaker evidence the replacement must retain the earlier wording.
  return RealtimeDraftPolicy.compatibleBoundedText(first.rawText,second.rawText)
 }
 fun isPartialFileRecovery(row:Utterance)=row.id.startsWith("${row.epoch}:uncovered:")
 fun isFileWordRecovery(row:Utterance)=isPartialFileRecovery(row)||row.id.startsWith("${row.epoch}:timed-words:")

 fun hasAudioAnchor(row:Utterance)=hasAudioAnchor(row.id,row.epoch,row.startSample,row.endSample)

 internal fun hasAudioAnchor(id:String,epoch:String,start:Long,end:Long)=start>=0&&end>start&&
  id!="$epoch:draft"&&!id.startsWith("$epoch:draft:")

 internal fun provisionalAggregate(row:Utterance)=row.id=="${row.epoch}:draft"||row.id.startsWith("${row.epoch}:draft:aggregate:")

 internal fun supersededAtWrite(previous:Utterance,incoming:List<Utterance>,resolvedAggregates:Set<String>,
  existingFinalIds:Set<String>,humanSpeaker:(String)->Boolean={false},storedAtArrival:()->List<Utterance>):Boolean =
  supersededDraft(previous,incoming,resolvedAggregates,existingFinalIds) &&
   (hasAudioAnchor(previous) || RealtimeDraftPolicy.canRetireAtArrival(previous,incoming,storedAtArrival(),humanSpeaker))

 internal fun replacedByLocatedRows(previous:Utterance,incoming:List<Utterance>,replacements:List<SampleRange>):Boolean =
  hasAudioAnchor(previous) && (if(isBoundedDraft(previous))supersededDraft(previous,incoming)
   else Coverage.missing(SampleRange(previous.startSample,previous.endSample),replacements).isEmpty())

 /** Earlier unedited drafts for the same audio can be retired when their times shift. */
 fun supersededDraft(previous:Utterance,incoming:List<Utterance>,resolvedAggregateTexts:Set<String> = emptySet(),
  existingFinalIds:Set<String> = emptySet()):Boolean {
  if(previous.final||previous.hidden||previous.overrideText!=null||incoming.any{it.id==previous.id})return false
  if(isBoundedDraft(previous)){
   val sameStart=incoming.filter{it.epoch==previous.epoch && it.recordingId==previous.recordingId &&
    it.startSample==previous.startSample && hasAudioAnchor(it)}
   val replacement=sameStart.singleOrNull()?:return false
   return sameBoundedTurn(previous,replacement)
  }
  val aggregate=provisionalAggregate(previous)
  if(aggregate&&previous.rawText in resolvedAggregateTexts&&incoming.any{
    it.recordingId==previous.recordingId&&it.epoch==previous.epoch&&it.final&&hasAudioAnchor(it)&&it.startSample<=previous.endSample&&
     previous.endSample-it.endSample<=(if(it.id in existingFinalIds)0L else RealtimeDraftPolicy.FINAL_GRACE_SAMPLES)
   })return true
  val unlocated=!hasAudioAnchor(previous)
  val atArrival=if(unlocated && incoming.size>1)incoming.filter{row -> row.recordingId==previous.recordingId &&
   row.final && hasAudioAnchor(row) && previous.endSample in row.startSample..row.endSample} else emptyList()
  if(atArrival.size>1)return false
  return incoming.any{row->
   if(row.recordingId!=previous.recordingId||row.epoch!=previous.epoch)return@any false
   if(unlocated&&!hasAudioAnchor(row))return@any RealtimeDraftPolicy.updated(previous,row)
   if(!hasAudioAnchor(row))return@any false
   if(unlocated)row.final&&(atArrival.isEmpty()||atArrival.single().id==row.id)&&RealtimeDraftPolicy.resolved(previous,row,row.id !in existingFinalIds)
   else row.startSample<previous.endSample&&row.endSample>previous.startSample
  }
 }

 fun revise(previous:Utterance?,next:Utterance):Utterance? {
  if(previous==null)return next
  if(previous.final&&!next.final)return null
  if(!hasAudioAnchor(previous)&&!hasAudioAnchor(next)&&previous.id==next.id&&previous.rawText==next.rawText){
   val newOccurrence=previous.hidden&&previous.overrideText==null&&next.endSample>=previous.endSample&&
    next.endSample-previous.endSample>RealtimeDraftPolicy.UPDATE_SAMPLES
   if(!newOccurrence)return null
  }
  val revised=next.copy(overrideText=previous.overrideText,revision=previous.revision,hidden=false)
  if(revised==previous)return null
  return revised.copy(revision=previous.revision+1)
 }
}
