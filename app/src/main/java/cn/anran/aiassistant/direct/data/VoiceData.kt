package cn.anran.aiassistant.direct.data
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="people")
data class Person(@PrimaryKey val id:String,val name:String,val notes:String="",val consentAt:Long?=null,val consentVersion:Int=1,val revokedAt:Long?=null,val deleted:Boolean=false,val revision:Int=1,val createdAt:Long=System.currentTimeMillis(),val mergedInto:String?=null,@ColumnInfo(defaultValue="''")val aliases:String="",@ColumnInfo(defaultValue="''")val company:String="",@ColumnInfo(defaultValue="''")val position:String="",@ColumnInfo(defaultValue="''")val profession:String="")
@Entity(tableName="voice_groups")
data class VoiceGroup(@PrimaryKey val id:String,val alias:String,val voiceConfigId:String,val generation:Long,val providerId:String?=null,val state:String="NEW",val error:String?=null,val createdAt:Long=System.currentTimeMillis())
@Entity(tableName="voice_samples")
data class VoiceSample(@PrimaryKey val id:String,val personId:String,val recordingId:String,val startSample:Long,val endSample:Long,val alias:String,val generation:Long,val consentVersion:Int,val consentAt:Long,val state:String="LOCAL_REVIEW",val quality:String="{}",val pcmHash:String="",val reviewedAt:Long?=null,val groupId:String?=null,val providerId:String?=null,val voiceConfigId:String?=null,val objectConfigId:String?=null,val objectKey:String?=null,val cleanupState:String="NOT_NEEDED",val deleteRequestedAt:Long?=null,val providerDeleteState:String="NOT_REQUESTED",val error:String?=null,val createdAt:Long=System.currentTimeMillis(),val nextAttemptAt:Long=0,val providerCandidates:String="[]",val queryAttempts:Int=0,val submitAt:Long?=null)
@Entity(tableName="identity_assignments",indices=[Index(value=["personId","generation"])])
data class IdentityAssignment(@PrimaryKey val utteranceId:String,val sourceRevision:Int,val personId:String?,val sampleId:String?,val source:String,val state:String,val revision:Int=1,val generation:Long,val createdAt:Long=System.currentTimeMillis(),val audioStart:Long=0,val audioEnd:Long=0)
@Entity(tableName="identity_revisions")
data class IdentityRevision(@PrimaryKey(autoGenerate=true)val id:Long=0,val utteranceId:String,val personId:String?,val source:String,val state:String,val createdAt:Long=System.currentTimeMillis())
data class VoiceRegistrationTime(val personId:String,val verifiedAt:Long)
data class StreamNameEvent(val sequence:Long,val utteranceId:String)
data class PersonCorrectionCount(val personId:String,val count:Long)
@Dao interface VoiceData {
 @Query("SELECT personId,COUNT(*) AS count FROM identity_revisions WHERE source='HUMAN' AND state IN ('CONFIRMED','CONFIRMED_SCOPE_ONLY','CONFIRMED_BATCH','REAFFIRMED','REAFFIRMED_BATCH') AND personId IS NOT NULL AND createdAt BETWEEN :since AND :now GROUP BY personId")
 fun correctionCounts(since:Long,now:Long):Flow<List<PersonCorrectionCount>>
 // Old single and batch corrections shared the same state. Only an explicit batch receipt
 // for the current assignment can opt a turn back in. Sequence, not wall time, orders edits.
 @Query("SELECT r.utteranceId FROM identity_revisions r JOIN identity_assignments a ON a.utteranceId=r.utteranceId " +
  "JOIN people p ON p.id=a.personId WHERE r.id IN (SELECT MAX(v.id) FROM identity_revisions v " +
  "JOIN utterances u ON u.id=v.utteranceId WHERE u.recordingId=:recording AND u.epoch=:epoch " +
  "AND v.source='HUMAN' AND v.state!='REAFFIRMED_BATCH' GROUP BY v.utteranceId) " +
  "AND r.state='CONFIRMED_BATCH' AND r.personId=a.personId AND r.createdAt=a.createdAt " +
  "AND a.generation=:generation AND a.source='HUMAN' AND a.state='CONFIRMED' AND p.deleted=0 AND p.mergedInto IS NULL")
 fun batchCorrectedTurns(recording:String,epoch:String,generation:Long):List<String>
 @Query("SELECT v.id AS sequence,v.utteranceId FROM identity_revisions v JOIN utterances u ON u.id=v.utteranceId " +
  "JOIN identity_assignments a ON a.utteranceId=u.id JOIN local_meta m ON m.id='cloud-name-enforced-v1:'||a.generation||':'||a.utteranceId " +
  "WHERE u.recordingId=:recording AND v.id>:after AND v.source IN ('CLOUD_STREAM','CLOUD_FILE') AND v.state='CLOUD_CANDIDATE' ORDER BY v.id LIMIT 8")
 fun streamNameEvents(recording:String,after:Long):List<StreamNameEvent>
 @Query("SELECT DISTINCT u.recordingId FROM identity_assignments a JOIN utterances u ON u.id=a.utteranceId " +
  "JOIN recordings r ON r.id=u.recordingId JOIN local_meta m ON m.id='cloud-name-enforced-v1:'||a.generation||':'||a.utteranceId WHERE a.generation=:generation AND a.source IN ('CLOUD_STREAM','CLOUD_FILE') " +
  "AND a.state='CLOUD_CANDIDATE' AND a.personId IS NOT NULL AND a.sampleId IS NOT NULL AND r.endedAt IS NOT NULL " +
  "AND u.recordingId>:after ORDER BY u.recordingId LIMIT 32")
 fun sealedCloudNameRecordings(generation:Long,after:String):List<String>
 @Query("SELECT DISTINCT u.recordingId FROM identity_assignments a JOIN utterances u ON u.id=a.utteranceId " +
  "JOIN recordings r ON r.id=u.recordingId JOIN local_meta m ON m.id='cloud-name-enforced-v1:'||a.generation||':'||a.utteranceId WHERE a.generation=:generation AND a.source IN ('CLOUD_STREAM','CLOUD_FILE') " +
  "AND a.state='CLOUD_CANDIDATE' AND a.personId IN (:people) AND a.sampleId IS NOT NULL AND r.endedAt IS NOT NULL " +
  "AND u.recordingId>:after ORDER BY u.recordingId LIMIT 32")
 fun sealedCloudNameRecordingsForPeople(generation:Long,people:List<String>,after:String):List<String>
 @Query("SELECT EXISTS(SELECT 1 FROM identity_assignments a JOIN utterances u ON u.id=a.utteranceId " +
  "JOIN local_meta m ON m.id='cloud-name-enforced-v1:'||a.generation||':'||a.utteranceId " +
  "WHERE u.recordingId=:recording AND a.generation=:generation AND a.source IN ('CLOUD_STREAM','CLOUD_FILE') AND a.personId IS NOT NULL)")
 fun hasEnforcedCloudName(recording:String,generation:Long):Boolean
 @Query("SELECT personId FROM identity_revisions WHERE source='HUMAN' AND personId IS NOT NULL GROUP BY personId ORDER BY MAX(id) DESC")
 fun recentlyCorrectedPeople():List<String>
 @Query("SELECT s.personId, MAX(u.createdAt) AS verifiedAt FROM voice_samples s JOIN people p ON p.id=s.personId " +
  "JOIN cloud_usage u ON u.id='voice-register:'||s.id WHERE s.generation=:generation AND s.deleteRequestedAt IS NULL " +
  "AND s.providerId IS NOT NULL AND p.deleted=0 AND p.revokedAt IS NULL AND p.consentVersion=s.consentVersion " +
  "AND p.consentAt=s.consentAt AND u.provider='volc_voiceprint' AND u.kind='registration' AND u.status='REGISTER_VERIFIED' GROUP BY s.personId")
 fun verifiedRegistrations(generation:Long):Flow<List<VoiceRegistrationTime>>
 @Query("UPDATE voice_samples SET state='QUEUED' WHERE state='WAITING_SOURCE_SEAL' AND generation=:generation " +
  "AND reviewedAt IS NOT NULL AND deleteRequestedAt IS NULL AND EXISTS (SELECT 1 FROM recordings r WHERE r.id=voice_samples.recordingId AND r.endedAt IS NOT NULL)")
 fun releaseSealed(generation:Long)
 @Query("SELECT * FROM identity_assignments WHERE utteranceId IN (:ids)")fun contextAssignments(ids:List<String>):List<IdentityAssignment>
 @Query("SELECT * FROM people")fun allPeople():List<Person>
 @Query("SELECT * FROM people ORDER BY createdAt DESC")fun people():Flow<List<Person>>
 @Query("SELECT * FROM people WHERE id=:id")fun person(id:String):Person?
 @Insert(onConflict=OnConflictStrategy.ABORT)fun add(person:Person)
 @Update fun update(person:Person)
 @Query("SELECT * FROM voice_samples ORDER BY createdAt DESC")fun samples():Flow<List<VoiceSample>>
 @Query("SELECT * FROM voice_samples WHERE id=:id")fun sample(id:String):VoiceSample?
 @Query("SELECT * FROM voice_samples WHERE id IN (:ids)")fun samplesById(ids:List<String>):List<VoiceSample>
 @Query("SELECT * FROM voice_samples WHERE personId=:personId")fun personSamples(personId:String):List<VoiceSample>
 @Query("SELECT * FROM voice_samples WHERE recordingId=:recording")fun samplesForRecording(recording:String):List<VoiceSample>
 @Query("SELECT * FROM voice_samples WHERE state='WAITING_CONFIG' AND generation=:generation")
 fun waitingConfiguration(generation:Long):List<VoiceSample>
 @Insert(onConflict=OnConflictStrategy.ABORT)fun add(sample:VoiceSample)
 @Update fun update(sample:VoiceSample)
 @Query("SELECT EXISTS(SELECT 1 FROM voice_samples WHERE objectKey=:objectKey AND cleanupState='PENDING')")
 fun activeTemporaryObject(objectKey:String):Boolean
 @Query("SELECT * FROM voice_samples WHERE pcmHash=:hash AND state NOT IN ('DELETED','RESTORED_REVIEW') AND deleteRequestedAt IS NULL")fun duplicate(hash:String):List<VoiceSample>
 @Query("SELECT s.* FROM voice_samples s LEFT JOIN cloud_usage u ON u.id='voice-register:'||s.id " +
  "AND u.provider='volc_voiceprint' AND u.kind='registration' AND u.status='REGISTER_VERIFIED' " +
  "WHERE s.state='READY' AND s.deleteRequestedAt IS NULL " +
  "ORDER BY u.rowid DESC, s.createdAt DESC, s.id")
 fun ready():List<VoiceSample>
 // Unknown registry submissions remain lookup-only until resolved. Never infer a
 // safe deletion from sample age. Blocked transfers must not keep waking the queue.
 @Query("SELECT * FROM voice_samples WHERE nextAttemptAt<=:now AND state NOT IN ('WAITING_CONFIG','WAITING_AUTH') AND ((deleteRequestedAt IS NOT NULL AND state NOT IN ('DELETED','UNKNOWN_REVIEW_REQUIRED')) OR (cleanupState='PENDING' AND (state IN ('READY','DELETED','REJECTED','QUALITY_REJECTED','CANCELLED_BEFORE_SUBMIT','SOURCE_DELETED_DISABLED') OR (state='NEEDS_REVIEW' AND (submitAt IS NULL OR providerId IS NOT NULL)))) OR state IN ('QUEUED','PREPARING','UPLOADING','SUBMITTING','UNKNOWN_SUBMISSION','VERIFYING')) ORDER BY CASE WHEN deleteRequestedAt IS NOT NULL THEN 0 WHEN cleanupState='PENDING' AND state IN ('READY','DELETED','REJECTED','NEEDS_REVIEW') THEN 1 ELSE 2 END,nextAttemptAt,createdAt LIMIT 1")fun next(now:Long):VoiceSample?
 @Query("SELECT COUNT(*) FROM voice_samples WHERE state NOT IN ('WAITING_CONFIG','WAITING_AUTH') AND ((deleteRequestedAt IS NOT NULL AND state NOT IN ('DELETED','UNKNOWN_REVIEW_REQUIRED')) OR (cleanupState='PENDING' AND (state IN ('READY','DELETED','REJECTED','QUALITY_REJECTED','CANCELLED_BEFORE_SUBMIT','SOURCE_DELETED_DISABLED') OR (state='NEEDS_REVIEW' AND (submitAt IS NULL OR providerId IS NOT NULL)))) OR state IN ('QUEUED','PREPARING','UPLOADING','SUBMITTING','UNKNOWN_SUBMISSION','VERIFYING'))")fun pending():Int
 @Query("UPDATE voice_samples SET deleteRequestedAt=:at,providerDeleteState='REQUESTED',nextAttemptAt=0 WHERE id=:id")fun requestDelete(id:String,at:Long)
 @Query("UPDATE voice_samples SET state='SUBMITTING',queryAttempts=0,nextAttemptAt=0 WHERE id=:id AND state IN ('UNKNOWN_SUBMISSION','UNKNOWN_REVIEW_REQUIRED') AND providerId IS NULL")fun requestReconcile(id:String)
 @Query("UPDATE voice_samples SET state='LOCAL_INTERRUPTED',error=:error WHERE id=:id AND state='CAPTURING' AND deleteRequestedAt IS NULL")fun failCapture(id:String,error:String)
 @Query("SELECT * FROM voice_groups WHERE voiceConfigId=:configId ORDER BY createdAt")fun groups(configId:String):List<VoiceGroup>
 @Query("SELECT * FROM voice_groups WHERE id=:id")fun group(id:String):VoiceGroup?
 @Query("SELECT COUNT(*) FROM voice_samples WHERE groupId=:id AND state!='DELETED'")fun groupSize(id:String):Int
 @Insert(onConflict=OnConflictStrategy.ABORT)fun add(group:VoiceGroup)
 @Update fun update(group:VoiceGroup)
 @Query("SELECT * FROM identity_assignments WHERE generation=:generation AND utteranceId IN (:ids)")
 fun observeAssignments(ids:List<String>,generation:Long):Flow<List<IdentityAssignment>>
 @Query("SELECT * FROM identity_assignments WHERE utteranceId=:id")fun assignment(id:String):IdentityAssignment?
 @Insert(onConflict=OnConflictStrategy.REPLACE)fun assign(identity:IdentityAssignment)
 @Insert fun revision(revision:IdentityRevision)
 @Query("UPDATE voice_samples SET state='LOCAL_INTERRUPTED',error='CAPTURE_INTERRUPTED' WHERE state='CAPTURING'")fun recoverCapture()
 @Query("UPDATE voice_samples SET state='LOCAL_INTERRUPTED',error='CAPTURE_INTERRUPTED' WHERE recordingId=:recording AND state='CAPTURING'")fun recoverRecording(recording:String)
 @Query("SELECT EXISTS(SELECT 1 FROM voice_samples WHERE recordingId=:recording AND startSample=0 AND endSample=0 AND state IN ('CAPTURING','LOCAL_INTERRUPTED'))")fun hasInterruptedEnrollment(recording:String):Boolean
}
