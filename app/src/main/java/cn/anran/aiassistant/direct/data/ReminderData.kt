package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="rule_alerts")
data class RuleAlert(@PrimaryKey val id:String,val recordingId:String,val logicalId:String,val sourceId:String,val sourceRevision:Int,val topic:String,val text:String,val evidence:String,val level:String,val channel:String,val createdAt:Long,val expiresAt:Long,val state:String,val ruleId:String,val ruleVersion:Int,val configRevision:Long,val generation:Long,val feedback:String?=null,val deliveryStatus:String="TEXT")
@Dao interface ReminderData {
 @Query("UPDATE rule_alerts SET state='STALE' WHERE ruleId='AI_PROPOSAL' AND substr(id,1,length(:run)+1)=:run||':' AND state IN ('ACTIVE','PREVIEW')")fun staleRun(run:String)
 @Query("SELECT * FROM rule_alerts WHERE id=:id")fun find(id:String):RuleAlert?
 @Query("SELECT a.id FROM rule_alerts a JOIN utterances u ON u.id=a.sourceId AND u.recordingId=a.recordingId AND u.revision=a.sourceRevision WHERE a.id IN (:ids) AND a.state='ACTIVE' AND u.hidden=0 AND u.final=1")
 fun activeSpeechIds(ids:List<String>):List<String>
 @Query("UPDATE rule_alerts SET deliveryStatus=:status WHERE id=:id")fun delivery(id:String,status:String)
 @Query("SELECT * FROM rule_alerts ORDER BY createdAt DESC")fun observe():Flow<List<RuleAlert>>
 @Query("SELECT * FROM rule_alerts WHERE logicalId=:logical AND state IN ('ACTIVE','PREVIEW') ORDER BY createdAt DESC,id DESC")fun active(logical:String):Flow<List<RuleAlert>>
 @Query("SELECT COALESCE(MAX(a.rowid),0) FROM rule_alerts a JOIN recordings r ON r.id=a.recordingId WHERE CASE WHEN r.logicalId='' THEN r.id ELSE r.logicalId END=:logical")fun timelineSnapshot(logical:String):Long
 @Query("SELECT a.* FROM rule_alerts a JOIN recordings r ON r.id=a.recordingId WHERE CASE WHEN r.logicalId='' THEN r.id ELSE r.logicalId END=:logical AND a.rowid<=:snapshot ORDER BY a.createdAt,a.id")fun timeline(logical:String,snapshot:Long):Flow<List<RuleAlert>>
 @Query("SELECT a.* FROM rule_alerts a JOIN recordings r ON r.id=a.recordingId LEFT JOIN utterances u ON u.id=a.sourceId AND u.recordingId=a.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=:logical AND a.generation=:generation AND a.state IN ('ACTIVE','DISMISSED','STALE','RESTORED_REVIEW') AND (u.final=1 OR (u.id IS NULL AND a.sourceId NOT LIKE '%:draft%')) ORDER BY a.createdAt,a.id")
 fun historicalReminders(logical:String,generation:Long):Flow<List<RuleAlert>>
 @Query("SELECT * FROM rule_alerts WHERE logicalId=:logical AND topic=:topic AND level=:level AND generation=:generation AND state IN ('ACTIVE','DISMISSED') AND createdAt>=:since ORDER BY createdAt DESC,id DESC LIMIT 201")fun cooldownHistory(logical:String,topic:String,level:String,generation:Long,since:Long):List<RuleAlert>
 @Query("SELECT * FROM rule_alerts WHERE logicalId=:logicalId AND topic=:topic AND level=:level AND generation=:generation AND state IN ('ACTIVE','DISMISSED') ORDER BY createdAt DESC LIMIT 1")fun latest(logicalId:String,topic:String,level:String,generation:Long):RuleAlert?
 @Query("SELECT * FROM rule_alerts WHERE logicalId=:logical AND ruleId=:rule AND ruleVersion=:version AND configRevision=:config AND generation=:generation AND state IN ('ACTIVE','DISMISSED') ORDER BY createdAt DESC,rowid DESC LIMIT 1")
 fun latestRuleFact(logical:String,rule:String,version:Int,config:Long,generation:Long):RuleAlert?
 @Query("SELECT * FROM rule_alerts WHERE logicalId=:logical AND generation=:generation AND configRevision=:revision AND ruleId='AI_PROPOSAL' AND state IN ('ACTIVE','DISMISSED') ORDER BY createdAt DESC,rowid DESC LIMIT 40")
 fun semanticHistory(logical:String,generation:Long,revision:Long):List<RuleAlert>
 @Query("SELECT a.* FROM rule_alerts a JOIN recordings r ON r.id=a.recordingId JOIN utterances u ON u.id=a.sourceId AND u.recordingId=a.recordingId WHERE a.logicalId=:logical AND a.topic=:topic AND a.generation=:generation AND a.configRevision=:revision AND a.ruleId='AI_PROPOSAL' AND a.state IN ('ACTIVE','DISMISSED') ORDER BY r.startedAt DESC,r.id DESC,u.startSample DESC,a.sourceRevision DESC,a.rowid DESC LIMIT 1")
 fun latestSemantic(logical:String,topic:String,generation:Long,revision:Long):RuleAlert?
 @Query("UPDATE rule_alerts SET state='STALE' WHERE logicalId=:logical AND topic=:topic AND generation=:generation AND configRevision=:revision AND ruleId='AI_PROPOSAL' AND state='ACTIVE' AND id!=:keep")
 fun replaceSemantic(logical:String,topic:String,generation:Long,revision:Long,keep:String)
 @Insert(onConflict=OnConflictStrategy.IGNORE)fun insert(alert:RuleAlert):Long
 @Query("UPDATE rule_alerts SET state='STALE' WHERE recordingId=:recordingId AND NOT EXISTS (SELECT 1 FROM utterances WHERE utterances.id=rule_alerts.sourceId AND utterances.revision=rule_alerts.sourceRevision AND utterances.hidden=0)")fun reconcile(recordingId:String)
 @Query("UPDATE rule_alerts SET state='STALE' WHERE sourceId=:sourceId AND sourceRevision!=:revision")fun invalidate(sourceId:String,revision:Int)
 @Query("UPDATE rule_alerts SET state='STALE' WHERE sourceId=:sourceId")fun invalidateHidden(sourceId:String)
 @Query("UPDATE rule_alerts SET state='DISMISSED',feedback=:feedback WHERE id=:id AND sourceRevision=:revision AND configRevision=:configRevision AND generation=:generation AND expiresAt>:now AND ((:media=1 AND state='ACTIVE') OR (:media=0 AND state IN ('ACTIVE','PREVIEW'))) AND EXISTS(SELECT 1 FROM utterances u WHERE u.id=rule_alerts.sourceId AND u.recordingId=rule_alerts.recordingId AND u.revision=rule_alerts.sourceRevision AND u.hidden=0 AND (rule_alerts.state='PREVIEW' OR u.final=1))")fun dismissCurrent(id:String,revision:Int,configRevision:Long,generation:Long,now:Long,feedback:String,media:Boolean):Int
}
