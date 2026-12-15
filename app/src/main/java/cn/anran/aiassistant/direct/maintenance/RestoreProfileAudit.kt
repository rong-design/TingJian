package cn.anran.aiassistant.direct.maintenance

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.domain.ProfileRecordPolicy
import cn.anran.aiassistant.direct.domain.PersonRelationReviewPolicy

object RestoreProfileAudit {
 fun audit(database:SQLiteDatabase){
  fun zero(sql:String){database.rawQuery(sql,null).use{require(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_PROFILE_REFERENCES_INVALID"}}}
  zero("SELECT COUNT(*) FROM profile_candidates c LEFT JOIN people p ON p.id=c.subjectId WHERE c.state NOT IN ('RESTORED_REVIEW','REJECTED','SOURCE_DELETED') OR c.acceptedFactId IS NOT NULL OR (c.subjectId IS NOT NULL AND p.id IS NULL)")
  zero("SELECT COUNT(*) FROM profile_facts f LEFT JOIN profile_candidates c ON c.id=f.candidateId LEFT JOIN people p ON p.id=f.personId WHERE c.id IS NULL OR p.id IS NULL OR f.evidenceState NOT IN ('RESTORED_REVIEW','SOURCE_DELETED') OR (f.evidenceState='SOURCE_DELETED')!=(c.state='SOURCE_DELETED') OR f.generation!=c.generation")
  zero("SELECT COUNT(*) FROM profile_reviews h LEFT JOIN profile_candidates c ON c.id=h.candidateId LEFT JOIN people p ON p.id=h.personId LEFT JOIN profile_facts f ON f.id=h.factId WHERE c.id IS NULL OR h.actor!='RESTORED_HISTORY' OR (h.personId IS NOT NULL AND p.id IS NULL) OR (h.factId IS NOT NULL AND f.id IS NULL)")
  zero("SELECT COUNT(*) FROM person_relation_events e LEFT JOIN people a ON a.id=e.personA LEFT JOIN people b ON b.id=e.personB LEFT JOIN person_relations r ON r.id=e.relationId WHERE a.id IS NULL OR b.id IS NULL OR a.deleted!=0 OR b.deleted!=0 OR (r.id IS NOT NULL AND (r.personA!=e.personA OR r.personB!=e.personB))")
  zero("SELECT COUNT(*) FROM person_relation_events e LEFT JOIN profile_candidates c ON c.id=e.candidateId LEFT JOIN profile_facts f ON f.id=e.factId WHERE e.candidateId IS NOT NULL AND (c.id IS NULL OR c.state NOT IN ('RESTORED_REVIEW','SOURCE_DELETED') OR f.id IS NULL OR f.deleted!=0 OR f.candidateId!=c.id OR c.subjectId IS NULL OR c.subjectId!=f.personId OR f.personId NOT IN (e.personA,e.personB) OR f.fieldKey!='relation' OR f.value!=e.afterSnapshot)")
  zero("SELECT COUNT(*) FROM profile_facts f LEFT JOIN person_relation_events e ON e.factId=f.id WHERE f.fieldKey='relation' AND e.id IS NULL")
  zero("SELECT COUNT(*) FROM (SELECT 1 FROM person_relation_events WHERE candidateId IS NOT NULL GROUP BY candidateId HAVING COUNT(*)>1)")
  for(table in listOf("profile_candidates","profile_facts","profile_reviews","person_relation_events"))database.rawQuery("SELECT * FROM $table",null).use{cursor->while(cursor.moveToNext()){
   val row=(0 until cursor.columnCount).associate{index->cursor.getColumnName(index) to when(cursor.getType(index)){Cursor.FIELD_TYPE_NULL->null;Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)}}
   BackupManifest.uuid(row.getValue("id") as String)
   when(table){
    "profile_candidates"->ProfileRecordPolicy.fromMap(row)
    "profile_facts"->ProfileRecordPolicy.factFromMap(row)
    "profile_reviews"->ProfileRecordPolicy.reviewFromMap(row)
    else->PersonRelationReviewPolicy.fromMap(row)
   }
  }}
 }
}
