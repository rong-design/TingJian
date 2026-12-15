package cn.anran.aiassistant.direct.maintenance
import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.summary.*
import org.json.*

object RestoreSummaryAudit {
 fun audit(database:SQLiteDatabase){
  fun zero(sql:String){database.rawQuery(sql,null).use{check(it.moveToFirst()&&it.getLong(0)==0L)}}
  zero("SELECT COUNT(*) FROM logical_summary_jobs j LEFT JOIN recordings r ON r.id=j.anchorId WHERE r.id IS NULL OR COALESCE(NULLIF(r.logicalId,''),r.id)!=j.logicalId OR j.configRevision<1 OR j.generation<0")
  zero("SELECT COUNT(*) FROM logical_summary_requests q WHERE q.attempts<0 OR q.attempts>1000000 OR q.configRevision<1 OR q.generation<0 OR NOT EXISTS(SELECT 1 FROM recordings r WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=q.logicalId)")
  fun current(cite:SummaryCitation):Boolean=database.rawQuery("SELECT recordingId,revision,COALESCE(overrideText,rawText),hidden,final FROM utterances WHERE id=?",arrayOf(cite.source.substringBefore("#part:"))).use{row->
   if(!row.moveToFirst()||row.getString(0)!=cite.recording||row.getInt(1)!=cite.revision||row.getInt(3)!=0||row.getInt(4)!=1)return@use false
   val text=if(cite.source.contains("#part:")){val part=cite.source.substringAfter("#part:").toIntOrNull()?:return@use false;SummaryPolicy.parts(row.getString(2)).getOrNull(part)?:return@use false}else row.getString(2);text.contains(cite.quote)
  }
  database.rawQuery("SELECT id,input,output,logicalId,kind FROM logical_summary_requests WHERE state='RESTORED_HISTORY'",null).use{cursor->while(cursor.moveToNext()){
   val valid=runCatching{val raw=cursor.getString(1);val kind=cursor.getString(4)
    require(raw.length<=if(kind=="FINAL")SummaryFinalPlan.MAX_INPUT_CHARS else 30000)
    val input=JSONObject(raw);val output=JSONObject(cursor.getString(2));input.getString("stage")==kind&&SummaryPolicy.validate(output,input)&&SummaryPolicy.current(output){cite->current(cite)&&database.rawQuery("SELECT COALESCE(NULLIF(logicalId,''),id) FROM recordings WHERE id=?",arrayOf(cite.recording)).use{it.moveToFirst()&&it.getString(0)==cursor.getString(3)}}}.getOrDefault(false)
   if(!valid)database.execSQL("UPDATE logical_summary_requests SET state='RESTORED_INVALID_HISTORY',error='IMPORTED_SUMMARY_EVIDENCE_INVALID' WHERE id=?",arrayOf(cursor.getString(0)))
  }}
  database.rawQuery("SELECT id,logicalId,inputHash,finalRequestId,plan FROM logical_summary_jobs WHERE state='RESTORED_HISTORY'",null).use{cursor->while(cursor.moveToNext()){
   val valid=runCatching{
    val logical=cursor.getString(1)
    val expected=cursor.getString(2)
    val speakerHash=JSONObject(cursor.getString(4)).optJSONObject("coverage")?.optString("speaker_hash")?.takeIf{it.matches(Regex("[a-f0-9]{64}"))}
    val catalog=SummaryCatalogReader.read(logical,includeHistoricalWallClockHash=true,includeCloudFinals=speakerHash!=null){sql,args->database.rawQuery(sql,args)}
    (if(speakerHash==null)catalog.hash==expected||catalog.historicalWallClockHash==expected else SummaryPolicy.hash(catalog.hash+"|speakers:"+speakerHash)==expected)&&database.rawQuery(
     "SELECT state FROM logical_summary_requests WHERE id=? AND logicalId=?",arrayOf(cursor.getString(3),logical)
    ).use{it.moveToFirst()&&it.getString(0)=="RESTORED_HISTORY"}
   }.getOrDefault(false)
   if(!valid)database.execSQL("UPDATE logical_summary_jobs SET state='RESTORED_INVALID_HISTORY',error='IMPORTED_SUMMARY_COVERAGE_INVALID' WHERE id=?",arrayOf(cursor.getString(0)))
  }}
  database.rawQuery("SELECT p.logicalId,p.autoTitle,q.output FROM logical_history_state p JOIN logical_summary_jobs j ON j.id=p.titleJobId AND j.logicalId=p.logicalId AND j.finalRequestId=p.titleRequestId JOIN logical_summary_requests q ON q.id=p.titleRequestId AND q.logicalId=p.logicalId WHERE p.autoTitle IS NOT NULL AND j.state='RESTORED_HISTORY' AND q.state='RESTORED_HISTORY' AND q.kind='FINAL'",null).use{cursor->while(cursor.moveToNext()){
   val title=HistoryTitlePolicy.generated(JSONObject(cursor.getString(2)))
   if(title==null) database.execSQL("UPDATE logical_history_state SET autoTitle=NULL,titleJobId=NULL,titleRequestId=NULL WHERE logicalId=?",arrayOf(cursor.getString(0)))
   else if(title!=cursor.getString(1)) database.execSQL("UPDATE logical_history_state SET autoTitle=? WHERE logicalId=?",arrayOf(title,cursor.getString(0)))
  }}
 }
}
