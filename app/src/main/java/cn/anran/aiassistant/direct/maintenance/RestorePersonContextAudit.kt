package cn.anran.aiassistant.direct.maintenance

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.domain.PersonContextPolicy
import org.json.JSONObject

object RestorePersonContextAudit {
 fun audit(database:SQLiteDatabase){
  database.rawQuery("SELECT COUNT(*) FROM person_contexts c LEFT JOIN people p ON p.id=c.personId WHERE p.id IS NULL OR c.state!='RESTORED_REVIEW' OR c.allowCloudCandidate!=0 OR c.approvedAt IS NOT NULL",null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_PERSON_CONTEXT_INVALID"}}
  database.rawQuery("SELECT COUNT(*) FROM person_context_revisions h LEFT JOIN people p ON p.id=h.personId WHERE p.id IS NULL",null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_PERSON_CONTEXT_HISTORY_INVALID"}}
  for(table in listOf("person_contexts","person_context_revisions"))database.rawQuery("SELECT * FROM $table",null).use{cursor->while(cursor.moveToNext()){
   val row=(0 until cursor.columnCount).associate{index->cursor.getColumnName(index) to when(cursor.getType(index)){Cursor.FIELD_TYPE_NULL->null;Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)}}
   if(table=="person_contexts")PersonContextPolicy.fromMap(row)else{PersonContextPolicy.validateHistory(row);require((row["actor"] as String).startsWith("RESTORED_HISTORY|"));val snapshot=PersonContextPolicy.parse(JSONObject(row["snapshot"] as String));require(snapshot.state=="RESTORED_REVIEW"&&!snapshot.allowCloudCandidate&&snapshot.approvedAt==null)}
  }}
 }
}
