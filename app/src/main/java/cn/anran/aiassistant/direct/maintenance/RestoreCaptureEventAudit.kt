package cn.anran.aiassistant.direct.maintenance

import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.capture.CaptureEventPolicy

object RestoreCaptureEventAudit {
 fun audit(database:SQLiteDatabase){
  // An event's counter describes observation time, not proof that every byte survived a crash.
  database.rawQuery("SELECT COUNT(*) FROM capture_events e LEFT JOIN recordings r ON r.id=e.recordingId WHERE e.anchor='ATTACHED' AND (r.id IS NULL OR e.logicalId!=COALESCE(NULLIF(r.logicalId,''),r.id))",null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_CAPTURE_EVENT_RELATION_INVALID"}}
  database.rawQuery("SELECT COUNT(*) FROM (SELECT runId,sequence FROM capture_events GROUP BY runId,sequence HAVING COUNT(*)>1)",null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_CAPTURE_EVENT_DUPLICATE_SEQUENCE"}}
  database.rawQuery("SELECT * FROM capture_events",null).use{cursor->while(cursor.moveToNext()){
   val values=(0 until cursor.columnCount).associate{index->cursor.getColumnName(index) to when(cursor.getType(index)){android.database.Cursor.FIELD_TYPE_NULL->null;android.database.Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)}}
   require(CaptureEventPolicy.fromMap(values).scope=="RESTORED_HISTORY")
  }}
 }
}
