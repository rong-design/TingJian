package cn.anran.aiassistant.direct.summary
import org.json.*
import cn.anran.aiassistant.direct.capture.GapCatalog
object SummaryCatalogReader {
 fun read(logical:String,includeHistoricalWallClockHash:Boolean=false,speakers:Map<String,Pair<String,String>> = emptyMap(),includeCloudFinals:Boolean=speakers.isNotEmpty(),query:(String,Array<String>)->android.database.Cursor):SummaryCatalog {
  val segments=JSONArray();var anchor=""
  // Match history and export. A wall-clock correction during a call can reverse the segment timestamps.
  query("SELECT id,startedAt,endedAt,samples,endReason FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=? AND endReason NOT LIKE 'VOICE_SAMPLE%' ORDER BY rowid",arrayOf(logical)).use{cursor->while(cursor.moveToNext()){
   require(!cursor.isNull(2)){"LOGICAL_SESSION_STILL_RECORDING"};if(anchor.isBlank())anchor=cursor.getString(0)
   require(segments.length()<1000);segments.put(JSONObject().put("id",cursor.getString(0)).put("startedAt",cursor.getLong(1)).put("endedAt",cursor.getLong(2)).put("samples",cursor.getLong(3)).put("endReason",cursor.getString(4)))
  }};require(anchor.isNotBlank())
  val sources=mutableListOf<SummarySource>();var chars=0L;var drafts=0
  // A recovered fragment is exact audio text, but may lack the condition or negation before it.
  query("SELECT u.recordingId,u.id,u.revision,COALESCE(u.overrideText,u.rawText),CASE WHEN u.final=1 AND (${if(includeCloudFinals)1 else 0}=1 OR (u.startSample>=0 AND u.endSample>u.startSample AND u.endSample<=r.samples)) AND u.id!=(u.epoch||':draft') AND instr(u.id,u.epoch||':draft:')!=1 THEN 1 ELSE 0 END AS final FROM utterances u JOIN recordings r ON r.id=u.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND u.hidden=0 AND instr(u.id,u.epoch||':uncovered:')!=1 AND r.endReason NOT LIKE 'VOICE_SAMPLE%' ORDER BY r.rowid,u.startSample,u.id",arrayOf(logical)).use{cursor->while(cursor.moveToNext()){
   if(cursor.getInt(4)==0){drafts++;continue};val text=cursor.getString(3);if(text.isBlank())continue;chars+=text.length;require(chars<=2000000&&sources.size<20000){"SUMMARY_SOURCE_CAPACITY_REQUIRES_NEW_SESSION"};val label=speakers[cursor.getString(1)];sources+=SummaryPolicy.split(cursor.getString(0),cursor.getString(1),cursor.getInt(2),text).map{it.copy(speaker=label?.first,speakerEpoch=label?.second)}
  }}
  val pending=query("SELECT COUNT(*) FROM cloud_jobs j JOIN recordings r ON r.id=j.recordingId WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND j.kind='BACKFILL_ASR' AND j.state NOT IN ('SUCCEEDED','FINISHED_WITH_ERROR','CANCELLED','SPLIT','RESTORED_HISTORY')",arrayOf(logical)).use{it.moveToFirst();it.getInt(0)}
  val gaps=GapCatalog.read(logical,query)
  val rawHash=fingerprint(segments,sources.map{it.copy(speaker=null,speakerEpoch=null)},gaps)
  val speakerHash=if(speakers.isEmpty())null else SummaryPolicy.hash(SummaryPolicy.encode(JSONArray(sources.map{JSONArray().put(it.recording).put(it.id).put(it.speaker).put(it.speakerEpoch)})))
  val hash=speakerHash?.let{SummaryPolicy.hash(rawHash+"|speakers:"+it)}?:rawHash
  val legacy=if(includeHistoricalWallClockHash)historicalFingerprint(segments,sources,gaps)else null
  return SummaryCatalog(logical,anchor,hash,JSONObject().put("speaker_hash",speakerHash).put("segments",segments).put("source_parts",sources.size).put("text_chars",chars).put("drafts_excluded",drafts).put("pending_asr_at_snapshot",pending).put("capture_gaps",gaps).put("capture_notice",GapCatalog.notice(gaps)),sources,legacy)
 }

 internal fun fingerprint(segments:JSONArray,sources:List<SummarySource>,gaps:JSONArray):String =
  SummaryPolicy.hash(SummaryPolicy.encode(segments)+"|"+SummaryPolicy.encode(SummaryPolicy.sources(sources))+
   (if(gaps.length()==0)""else "|capture-gaps:"+SummaryPolicy.encode(GapCatalog.fingerprint(gaps))))

 /** Completed backups may have hashed the same sealed sources in wall-clock order. */
 internal fun historicalFingerprint(segments:JSONArray,sources:List<SummarySource>,gaps:JSONArray):String {
  val ordered=(0 until segments.length()).map(segments::getJSONObject)
   .sortedWith(compareBy({it.getLong("startedAt")},{it.getString("id")}))
  val indexes=ordered.mapIndexed{index,recording->recording.getString("id") to index}.toMap()
  return fingerprint(JSONArray(ordered),sources.sortedBy{indexes.getValue(it.recording)},gaps)
 }
}
