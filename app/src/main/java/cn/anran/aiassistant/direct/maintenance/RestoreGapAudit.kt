package cn.anran.aiassistant.direct.maintenance
import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.capture.GapPolicy
import org.json.JSONObject

object RestoreGapAudit {
 fun audit(database:SQLiteDatabase){
  fun zero(sql:String){database.rawQuery(sql,null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_GAP_RELATION_INVALID"}}}
  zero("SELECT COUNT(*) FROM capture_gaps g LEFT JOIN recordings b ON b.id=g.beforeRecordingId LEFT JOIN recordings a ON a.id=g.afterRecordingId WHERE (g.beforeRecordingId IS NOT NULL AND (b.id IS NULL OR g.beforeSample<0 OR g.beforeSample>b.samples OR g.logicalId IS NULL OR g.logicalId!=COALESCE(NULLIF(b.logicalId,''),b.id))) OR (g.afterRecordingId IS NOT NULL AND (a.id IS NULL OR g.afterSample<0 OR g.afterSample>a.samples)) OR (g.logicalId IS NOT NULL AND NOT EXISTS(SELECT 1 FROM recordings r WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=g.logicalId))")
  database.rawQuery("SELECT * FROM capture_gaps",null).use{cursor->while(cursor.moveToNext()){
   val row=JSONObject();for(index in 0 until cursor.columnCount)row.put(cursor.getColumnName(index),when(cursor.getType(index)){android.database.Cursor.FIELD_TYPE_NULL->JSONObject.NULL;android.database.Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)})
   val gap=GapPolicy.parse(row);require(gap.state=="RESTORED_HISTORY")
  }}
 }
}
