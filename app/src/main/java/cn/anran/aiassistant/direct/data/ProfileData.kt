package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="profile_candidates",indices=[Index(value=["generation","dedupKey"],unique=true),Index(value=["runId"]),Index(value=["state","createdAt"])])
data class ProfileCandidateRecord(@PrimaryKey val id:String,val generation:Long,val revision:Int,val state:String,val subjectId:String?,val acceptedFactId:String?,val createdAt:Long,val lastEvidenceAt:Long,val snapshot:String,val dedupKey:String,val runId:String,val originKind:String,val modelRef:String?)
@Entity(tableName="profile_facts",indices=[Index(value=["personId","fieldKey"])])
data class ProfileFactRecord(@PrimaryKey val id:String,val personId:String,val fieldKey:String,val value:String,val candidateId:String,val generation:Long,val revision:Int,val evidenceState:String,val deleted:Boolean,val createdAt:Long,val updatedAt:Long)
@Entity(tableName="profile_reviews",indices=[Index(value=["candidateId"]),Index(value=["personId"])])
data class ProfileReviewRecord(@PrimaryKey val id:String,val candidateId:String,val personId:String?,val factId:String?,val generation:Long,val actor:String,val beforeSnapshot:String?,val afterSnapshot:String,val createdAt:Long,val provenance:String)
@Entity(tableName="profile_ingestions")
data class ProfileIngestion(@PrimaryKey val runId:String,val generation:Long,val createdAt:Long)
data class ProfileReviewInbox(@Embedded val candidate:ProfileCandidateRecord,val relationAction:String?)

@Dao interface ProfileData {
 @Query("SELECT a.* FROM analysis_runs a LEFT JOIN profile_ingestions p ON p.runId=a.id WHERE a.state='COMPLETE' AND p.runId IS NULL ORDER BY a.createdAt LIMIT 50")fun pendingRuns():List<AnalysisRun>
 @Query("SELECT j.* FROM logical_summary_jobs j LEFT JOIN profile_ingestions p ON p.runId='logical:'||j.id WHERE j.state='COMPLETE' AND instr(j.plan,'hiddenMinutes')=0 AND p.runId IS NULL ORDER BY j.createdAt LIMIT 50")fun pendingSummaries():List<LogicalSummaryJob>
 @Query(PERSON_SOURCE_PEOPLE+"""SELECT c.*, e.action AS relationAction FROM profile_candidates c
  LEFT JOIN person_relation_events e ON e.candidateId=c.id
  WHERE c.generation=:generation AND (:state='ALL' OR c.state=:state)
  AND (:personId IS NULL OR c.subjectId IN (SELECT id FROM talk_people))
  ORDER BY c.createdAt DESC,c.id LIMIT :limit""")
 fun observe(generation:Long,state:String,limit:Int,personId:String?):Flow<List<ProfileReviewInbox>>
 @Query("SELECT COUNT(*) FROM profile_candidates c WHERE c.generation=:generation AND c.state IN ('PENDING','RESTORED_REVIEW') AND NOT EXISTS (SELECT 1 FROM person_relation_events e WHERE e.candidateId=c.id)")fun pendingCount(generation:Long):Flow<Int>
 @Query("SELECT * FROM profile_candidates WHERE id=:id")fun find(id:String):ProfileCandidateRecord?
 @Query(PERSON_SOURCE_PEOPLE+"""SELECT c.*, e.action AS relationAction FROM profile_candidates c
  LEFT JOIN person_relation_events e ON e.candidateId=c.id
  WHERE c.id=:id AND c.generation=:generation
  AND (:personId IS NULL OR c.subjectId IN (SELECT id FROM talk_people))""")
 fun inbox(id:String,generation:Long,personId:String?):ProfileReviewInbox?
 @Query("SELECT * FROM profile_candidates WHERE id>:after ORDER BY id LIMIT 100")fun page(after:String):List<ProfileCandidateRecord>
 @Query("SELECT * FROM profile_candidates WHERE runId=:run AND generation=:generation AND state IN ('PENDING','ARCHIVED','ACCEPTED') AND id>:after ORDER BY id LIMIT 100")
 fun affectedRun(run:String,generation:Long,after:String):List<ProfileCandidateRecord>
 @Query("SELECT * FROM profile_candidates WHERE runId=:run AND generation=:generation AND state='ACCEPTED' ORDER BY id")
 fun acceptedLogical(run:String,generation:Long):List<ProfileCandidateRecord>
 @Query("SELECT COUNT(*) FROM profile_candidates")fun count():Int
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(row:ProfileCandidateRecord):Long
 @Update fun update(row:ProfileCandidateRecord)
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun ingested(row:ProfileIngestion)
 @Query("SELECT * FROM profile_facts WHERE personId=:person AND deleted=0 AND fieldKey!='relation' ORDER BY createdAt DESC,id LIMIT :limit")fun facts(person:String,limit:Int):Flow<List<ProfileFactRecord>>
 @Query("SELECT * FROM profile_facts WHERE personId=:person AND fieldKey=:field AND deleted=0")fun fieldFacts(person:String,field:String):List<ProfileFactRecord>
 @Query("SELECT * FROM profile_facts WHERE id=:id")fun fact(id:String):ProfileFactRecord?
 @Query("SELECT * FROM profile_facts WHERE candidateId=:id AND deleted=0")fun candidateFacts(id:String):List<ProfileFactRecord>
 @Insert fun fact(row:ProfileFactRecord)
 @Update fun update(row:ProfileFactRecord)
 @Insert fun review(row:ProfileReviewRecord)
 @Query("SELECT * FROM profile_reviews WHERE candidateId=:candidate ORDER BY createdAt DESC,id LIMIT :limit")fun history(candidate:String,limit:Int):Flow<List<ProfileReviewRecord>>
 @Query("SELECT * FROM profile_reviews WHERE candidateId=:candidate ORDER BY createdAt,id")fun allHistory(candidate:String):List<ProfileReviewRecord>
 @Query("SELECT * FROM profile_reviews WHERE candidateId=:candidate AND id>:after ORDER BY id LIMIT 100")fun historyPage(candidate:String,after:String):List<ProfileReviewRecord>
 @Query("SELECT id FROM profile_reviews WHERE candidateId=:candidate AND generation=:generation AND actor='HUMAN_REOPEN_HISTORY' LIMIT 1")fun reopenReceipt(candidate:String,generation:Long):String?
 @Query("SELECT MAX(createdAt) FROM profile_reviews WHERE candidateId=:candidate AND generation=:generation AND actor='HUMAN_REOPEN_HISTORY'")fun lastHumanReviewAt(candidate:String,generation:Long):Long?
 @Query("DELETE FROM profile_reviews WHERE personId IN (:ids) OR candidateId IN (SELECT id FROM profile_candidates WHERE subjectId IN (:ids))")fun removePeopleHistory(ids:List<String>)
 @Query("DELETE FROM profile_facts WHERE personId IN (:ids)")fun removePeopleFacts(ids:List<String>)
 @Query("DELETE FROM profile_candidates WHERE subjectId IN (:ids)")fun removePeopleCandidates(ids:List<String>)
 @Query("DELETE FROM profile_reviews WHERE candidateId IN (SELECT candidateId FROM person_relation_events WHERE personA IN (:ids) OR personB IN (:ids))")
 fun removeRelationCandidateHistory(ids:List<String>)
 @Query("DELETE FROM profile_facts WHERE candidateId IN (SELECT candidateId FROM person_relation_events WHERE personA IN (:ids) OR personB IN (:ids))")
 fun removeRelationCandidateFacts(ids:List<String>)
 @Query("DELETE FROM profile_candidates WHERE id IN (SELECT candidateId FROM person_relation_events WHERE personA IN (:ids) OR personB IN (:ids))")
 fun removeRelationCandidates(ids:List<String>)
}
