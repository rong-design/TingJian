package cn.anran.aiassistant.direct.maintenance

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.data.PersonRelation
import cn.anran.aiassistant.direct.domain.PersonRelationMergePolicy

object RestoreRelationMergeAudit {
 fun audit(database:SQLiteDatabase,parents:Map<String,String?>){
  fun zero(sql:String){
   database.rawQuery(sql,null).use{require(it.moveToFirst()&&it.getLong(0)==0L){"RESTORE_RELATION_MERGE_INVALID"}}
  }
  // Even closed records contain original endpoint data. Removed people cannot reappear in a snapshot.
  zero("SELECT COUNT(*) FROM person_relation_merges m LEFT JOIN people a ON a.id=m.scopeA AND a.deleted=0 LEFT JOIN people b ON b.id=m.scopeB AND b.deleted=0 LEFT JOIN people sa ON sa.id=m.sourceA AND sa.deleted=0 LEFT JOIN people sb ON sb.id=m.sourceB AND sb.deleted=0 LEFT JOIN people ta ON ta.id=m.targetA AND ta.deleted=0 LEFT JOIN people tb ON tb.id=m.targetB AND tb.deleted=0 WHERE a.id IS NULL OR b.id IS NULL OR sa.id IS NULL OR sb.id IS NULL OR ta.id IS NULL OR tb.id IS NULL")
  zero("SELECT COUNT(*) FROM person_relation_merges m LEFT JOIN person_relations s ON s.id=m.sourceRelationId LEFT JOIN person_relations t ON t.id=m.targetRelationId WHERE m.endedAt IS NULL AND (s.id IS NULL OR t.id IS NULL OR s.personA!=m.sourceA OR s.personB!=m.sourceB OR t.personA!=m.targetA OR t.personB!=m.targetB)")
  zero("SELECT COUNT(*) FROM (SELECT 1 FROM person_relation_merges WHERE endedAt IS NULL GROUP BY sourceRelationId HAVING COUNT(*)>1)")
  val live=mutableSetOf<String>()
  database.rawQuery("SELECT id FROM people WHERE deleted=0",null).use{cursor->while(cursor.moveToNext())live+=cursor.getString(0)}
  val roots=PersonRelationMergePolicy.roots(parents,live)
  fun current(id:String)=database.rawQuery(
   "SELECT id,personA,personB,bToA,aToB,revision,createdAt,updatedAt FROM person_relations WHERE id=?",arrayOf(id),
  ).use{cursor->
   if(!cursor.moveToFirst())null else PersonRelation(
    cursor.getString(0),cursor.getString(1),cursor.getString(2),cursor.getString(3),cursor.getString(4),
    cursor.getInt(5),cursor.getLong(6),cursor.getLong(7),
   )
  }
  val edges=mutableMapOf<String,String>()
  database.rawQuery("SELECT * FROM person_relation_merges WHERE endedAt IS NULL",null).use{cursor->
   while(cursor.moveToNext()){
    val fields=(0 until cursor.columnCount).associate{index->cursor.getColumnName(index) to when(cursor.getType(index)){
     Cursor.FIELD_TYPE_NULL->null
     Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index)
     else->cursor.getString(index)
    }}
    val row=PersonRelationMergePolicy.fromMap(fields)
    require(PersonRelationMergePolicy.scopeMatches(row,roots)&&PersonRelationMergePolicy.snapshotsMatch(
     row,current(row.sourceRelationId),current(row.targetRelationId),
    )){"RESTORE_RELATION_MERGE_CHANGED"}
    check(edges.put(row.sourceRelationId,row.targetRelationId)==null)
   }
  }
  require(PersonRelationMergePolicy.acyclic(edges)){"RESTORE_RELATION_MERGE_CYCLE"}
 }
}
