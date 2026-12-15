package cn.anran.aiassistant.direct.maintenance

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

object RestoreTaskProgressAudit {
 fun audit(database:SQLiteDatabase){
  fun zero(sql:String){
   database.rawQuery(sql,null).use{require(it.moveToFirst()&&it.getLong(0)==0L){"RESTORE_TASK_PROGRESS_INVALID"}}
  }
  zero("SELECT COUNT(*) FROM task_progress_rules p LEFT JOIN user_tasks t ON t.id=p.taskId WHERE t.id IS NULL OR p.armedAt IS NOT NULL OR p.generation!=t.generation")
  zero("SELECT COUNT(*) FROM task_progress_events p LEFT JOIN user_tasks t ON t.id=p.taskId LEFT JOIN task_progress_rules g ON g.taskId=p.taskId WHERE t.id IS NULL OR g.taskId IS NULL OR p.restored!=1 OR p.generation!=t.generation OR p.taskRevision>t.revision OR p.ruleRevision>g.revision")
  zero("SELECT COUNT(*) FROM (SELECT 1 FROM task_progress_events GROUP BY taskId,taskRevision HAVING COUNT(*)>1)")
  zero("SELECT COUNT(*) FROM (SELECT 1 FROM task_progress_events GROUP BY taskId,recordingId,audioStart,audioEnd HAVING COUNT(*)>1)")
  zero("SELECT COUNT(*) FROM (SELECT 1 FROM task_revisions WHERE actor='AUTO_PROGRESS' GROUP BY taskId,revision HAVING COUNT(*)>1)")
  zero("SELECT COUNT(*) FROM task_revisions v LEFT JOIN task_progress_events p ON p.taskId=v.taskId AND p.taskRevision=v.revision WHERE v.actor='AUTO_PROGRESS' AND p.id IS NULL")
  zero("SELECT COUNT(*) FROM task_progress_events p LEFT JOIN task_revisions v ON v.taskId=p.taskId AND v.revision=p.taskRevision AND v.actor='AUTO_PROGRESS' WHERE v.id IS NULL")
  database.rawQuery("SELECT p.id,p.taskId,p.taskRevision,p.toStatus,v.snapshot FROM task_progress_events p JOIN task_revisions v ON v.taskId=p.taskId AND v.revision=p.taskRevision AND v.actor='AUTO_PROGRESS'",null).use{cursor->
   while(cursor.moveToNext()){
    val raw=cursor.getString(4)
    require(raw.toByteArray(Charsets.UTF_8).size<=32768)
    val snapshot=JSONObject(raw)
    require(snapshot.get("progress_event_id")==cursor.getString(0)&&snapshot.get("id")==cursor.getString(1))
    require(BackupManifest.integer(snapshot,"revision",2,Int.MAX_VALUE.toLong()-1)==cursor.getLong(2))
    require(snapshot.get("status")==cursor.getString(3)&&snapshot.get("deleted")==false)
   }
  }
 }
}
