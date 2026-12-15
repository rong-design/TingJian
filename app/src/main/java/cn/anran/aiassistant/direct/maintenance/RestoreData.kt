package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.SeedVoiceClips
import cn.anran.aiassistant.direct.domain.PersonGraph
import cn.anran.aiassistant.direct.domain.PersonFields
import cn.anran.aiassistant.direct.domain.TaskPolicy
import cn.anran.aiassistant.direct.data.PersonBirthday
import cn.anran.aiassistant.direct.domain.BirthdayPolicy
import cn.anran.aiassistant.direct.platform.ChineseBirthdayCalendar
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import org.json.*
import java.io.File
import java.io.RandomAccessFile
import java.time.ZoneId

data class RestorePrepared(val folder:File,val payload:BackupPayload,val generation:Long,val now:Long,val dataHash:String,val manifestHash:String)
object RestoreData {
 fun contract(context:Context)=JSONObject(context.assets.open("backup_room_schema_v1.json").bufferedReader().use{it.readText()})
 fun tables(context:Context)=contract(context).getJSONArray("tables").let{array->(0 until array.length()).map{array.getJSONObject(it)}}
 fun names(context:Context)=tables(context).map{it.getString("name")}.toSet()
 fun empty(context:Context):Boolean {
  val database=LocalStore.get(context).openHelper.readableDatabase
  return names(context).all{name->database.query("SELECT 1 FROM $name LIMIT 1").use{!it.moveToFirst()}} &&
   database.query("SELECT 1 FROM local_meta WHERE id GLOB 'portrait:*' OR id GLOB 'session-info:*' OR id GLOB 'project-v1:*' OR id GLOB 'memory-v1:*' OR id GLOB 'audio-cleared:*' OR id GLOB 'cloudtest-registration:*' OR id GLOB 'preset-clip:*' OR id GLOB 'preset-wave:*' LIMIT 1").use{!it.moveToFirst()}
 }
 fun validatePreferences(file:File):JSONObject {
  require(file.length()<=1024*1024);val json=JSONObject(file.readText());val allowed=RestorePolicy.disabledSettings+setOf("pre_roll_seconds","silence_ms","analysis_interval_ms","analysis_live","analysis_max_requests","summary_max_requests","tos_scope_acknowledged","identity_person_ids")
  require(BackupManifest.keys(json).all{it in allowed})
  for(key in RestorePolicy.disabledSettings+"tos_scope_acknowledged"+"analysis_live")if(json.has(key))require(json.get(key) is Boolean)
  for((key,range) in mapOf("pre_roll_seconds" to 0L..5L,"silence_ms" to 1000L..3600000L,"analysis_interval_ms" to 5000L..60000L,"analysis_max_requests" to 1L..1000L,"summary_max_requests" to 1L..500L))if(json.has(key))BackupManifest.integer(json,key,range.first,range.last)
  (if(json.has("identity_person_ids"))json.getJSONArray("identity_person_ids")else null)?.let{require(it.length()<=10000);for(i in 0 until it.length())BackupManifest.uuid(it.getString(i))};return json
 }
 fun prepare(context:Context,folder:File,payload:BackupPayload,generation:Long,now:Long,cancelled:()->Boolean={false}):RestorePrepared {
  val target=File(folder,"staged.sqlite");require(!target.exists());val groups=mutableMapOf<String,Map<String,Any?>>()
  var references=payload.externalReferences
  fun add(kind:String,values:Map<String,String?>){val item=CloudReferencePolicy.reference(kind,payload.id,values)?:return;require(references.length()<50000);references.put(item)}
  SQLiteDatabase.openOrCreateDatabase(target,null).use{database->database.disableWriteAheadLogging();database.rawQuery("PRAGMA journal_mode=DELETE",null).use{check(it.moveToFirst()&&it.getString(0).equals("delete",true))};database.beginTransaction()
   try{
    val details=if(payload.entries.any{it.name==PortableDetails.FILE})
     PortableDetails.stage(database,File(folder,PortableDetails.FILE),payload.generation,generation,cancelled) else null
    val cleared=details?.cleared.orEmpty()
    for(table in tables(context)){
     val name=table.getString("name");database.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",name));val fields=table.getJSONArray("fields");val columns=(0 until fields.length()).map{fields.getJSONObject(it).getString("name")}
     if(name !in payload.counts)continue // Legacy v7/v8 omit later business tables; create them empty.
     var count=0L;val statement=database.compileStatement("INSERT INTO $name ("+columns.joinToString(",")+") VALUES ("+columns.joinToString(","){"?"}+")")
     statement.use{compiled->BoundedLines.each(File(folder,"tables/$name.ndjson")){line->
      check(!cancelled()){ "RESTORE_CANCELLED" };require(++count<=1000000);val json=JSONObject(line);val original=BackupRows.decode(json,fields)
      fun text(key:String)=original[key] as? String
      PortableAudio.checkReference(cleared,name,::text)
      when(name){
       "voice_groups"->{require(groups.size<10000);groups[original.getValue("id") as String]=original;if(text("providerId")==null&&text("state") in setOf("CREATING","UNKNOWN","UNKNOWN_REPLACED_BY_USER"))add("GROUP_UNKNOWN",mapOf("groupAlias" to text("alias"),"voiceConfigId" to text("voiceConfigId")))}
       "voice_samples"->{val group=groups[text("groupId")];val shared=mapOf("voiceConfigId" to text("voiceConfigId"),"groupId" to (group?.get("providerId") as? String),"alias" to text("alias"));if(original["submitAt"]!=null||text("providerId")!=null)add("VOICE",shared+("providerId" to text("providerId")));val candidates=JSONArray(text("providerCandidates")?:"[]");require(candidates.length()<=50);for(i in 0 until candidates.length())add("VOICE",shared+("providerId" to candidates.getString(i)));if(text("objectKey")!=null)add("OBJECT",mapOf("objectKey" to text("objectKey"),"objectConfigId" to text("objectConfigId")))}
       "cloud_jobs"->{if(text("objectKey")!=null)add("OBJECT",mapOf("objectKey" to text("objectKey"),"objectConfigId" to text("configId")));if(text("requestId")!=null)add("FILE_REQUEST",mapOf("requestId" to text("requestId"),"objectConfigId" to text("configId")))}
      }
      val row=RestorePolicy.sanitize(name,original,generation,now,File(context.filesDir,"audio").absolutePath);compiled.clearBindings()
      columns.forEachIndexed{index,key->bind(compiled,index+1,row[key])};compiled.executeInsert()
     }};require(count==payload.counts.getValue(name))
    }
    if(details!=null)PortableDetails.checkOwners(database,generation,details,cancelled)
    check(!cancelled());audit(database,folder,payload,cleared);check(!cancelled())
    SeedVoiceClips.stage(database,folder,payload.entries.map{it.name}.toSet(),payload.generation,generation,cancelled)
    database.rawQuery("PRAGMA integrity_check",null).use{check(it.moveToFirst()&&it.getString(0)=="ok")}
    check(!cancelled());database.setTransactionSuccessful()
   }finally{database.endTransaction()}
  }
  val strategy=File(folder,"strategy.json");require(strategy.length()<=512*1024);val configuration=StrategyRepository.get(context).validateRestoreConfiguration(strategy.readText());configuration.getJSONObject("selection").put("smartScene",false).put("smartIndustry",false)
  File(folder,"restore-strategy.json").writeText(configuration.toString());validatePreferences(File(folder,"preferences.json"))
  references=CloudReferencePolicy.merge(JSONArray(),references);require(references.toString().toByteArray().size<=16*1024*1024);File(folder,"external-refs.json").writeText(references.toString())
  val prepared=RestorePrepared(folder,payload,generation,now,BackupArchive.hash(target),BackupArchive.hash(File(folder,BackupPolicy.MANIFEST)))
  File(folder,"prepared.json").writeText(JSONObject().put("generation",generation).put("now",now).put("sha256",prepared.dataHash).toString());return prepared
 }
 private fun bind(statement:android.database.sqlite.SQLiteStatement,index:Int,value:Any?){when(value){null->statement.bindNull(index);is String->statement.bindString(index,value);is Float->statement.bindDouble(index,value.toDouble());is Double->statement.bindDouble(index,value);is Number->statement.bindLong(index,value.toLong());else->error("UNSUPPORTED_VALUE")}}
 private fun audit(database:SQLiteDatabase,folder:File,payload:BackupPayload,cleared:Set<String>){
  fun zero(sql:String){database.rawQuery(sql,null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORE_REFERENCE_INVALID"}}}
  zero("SELECT COUNT(*) FROM meeting_bookmarks m LEFT JOIN recordings r ON r.id=m.recordingId WHERE r.id IS NULL OR COALESCE(NULLIF(r.logicalId,''),r.id)!=m.logicalId OR r.endReason LIKE 'VOICE_SAMPLE%' OR m.sample<0 OR m.sample>r.samples")
  database.rawQuery("SELECT logicalId,selected FROM meeting_bookmarks WHERE selected!='[]' ORDER BY logicalId,createdAt,id",null).use{cursor->
   var logical="";var words=emptyList<String>()
   while(cursor.moveToNext()){
    if(logical!=cursor.getString(0)){logical=cursor.getString(0);words=emptyList()}
    words=cn.anran.aiassistant.direct.capture.MeetingBookmarks.terms(cursor.getString(1)).fold(words,cn.anran.aiassistant.direct.strategy.SessionVocabulary::add)
   }
  }
  zero("SELECT COUNT(*) FROM conversation_edits e WHERE NOT EXISTS (SELECT 1 FROM recordings r WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=e.logicalId AND r.endReason NOT LIKE 'VOICE_SAMPLE%') OR (e.recordingId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM recordings r WHERE r.id=e.recordingId AND COALESCE(NULLIF(r.logicalId,''),r.id)=e.logicalId AND r.endReason NOT LIKE 'VOICE_SAMPLE%')) OR (e.utteranceId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM utterances u WHERE u.id=e.utteranceId AND u.recordingId=e.recordingId AND ((e.kind='TEXT' AND e.sourceRevision<u.revision) OR (e.kind='IDENTITY' AND e.sourceRevision<=u.revision))))")
  zero("SELECT COUNT(*) FROM utterances u LEFT JOIN recordings r ON r.id=u.recordingId WHERE r.id IS NULL OR u.startSample<0 OR u.endSample<u.startSample OR u.endSample>r.samples OR u.revision<1 OR u.final NOT IN (0,1) OR u.hidden NOT IN (0,1)")
  zero("SELECT COUNT(*) FROM voice_samples s LEFT JOIN people p ON p.id=s.personId LEFT JOIN recordings r ON r.id=s.recordingId WHERE p.id IS NULL OR (s.recordingId!='' AND (r.id IS NULL OR s.startSample<0 OR s.endSample<s.startSample OR s.endSample>r.samples)) OR (s.recordingId='' AND (s.startSample!=0 OR s.endSample!=0 OR s.state NOT IN ('RESTORED_REVIEW','DELETED') OR s.pcmHash!='' OR s.quality!='{}'))")
  database.rawQuery("SELECT id FROM voice_samples",null).use{cursor->while(cursor.moveToNext())BackupManifest.uuid(cursor.getString(0))}
  zero("SELECT COUNT(*) FROM people WHERE consentVersion<1 OR revision<1 OR deleted NOT IN (0,1)")
  zero("SELECT COUNT(*) FROM person_details d LEFT JOIN people p ON p.id=d.personId WHERE p.id IS NULL OR p.deleted!=0")
  zero("SELECT COUNT(*) FROM person_relations r LEFT JOIN people a ON a.id=r.personA LEFT JOIN people b ON b.id=r.personB WHERE a.id IS NULL OR b.id IS NULL OR a.deleted!=0 OR b.deleted!=0")
  zero("SELECT COUNT(*) FROM (SELECT 1 FROM person_relations GROUP BY personA,personB,bToA,aToB HAVING COUNT(*)>1)")
  zero("SELECT COUNT(*) FROM person_birthdays b LEFT JOIN people p ON p.id=b.personId LEFT JOIN person_details d ON d.personId=b.personId WHERE p.id IS NULL OR p.deleted!=0 OR d.birthDate IS NOT NULL")
  zero("SELECT COUNT(*) FROM person_avatars a LEFT JOIN people p ON p.id=a.personId WHERE p.id IS NULL OR p.deleted!=0")
  database.rawQuery("SELECT b.personId,b.calendar,b.year,b.month,b.day,b.leapMonth,d.observedOn FROM person_birthdays b JOIN person_details d ON d.personId=b.personId WHERE b.year IS NOT NULL AND d.observedOn IS NOT NULL",null).use{cursor->
   while(cursor.moveToNext()){
    val birthday=PersonBirthday(cursor.getString(0),cursor.getString(1),cursor.getInt(2),cursor.getInt(3),cursor.getInt(4),cursor.getInt(5)!=0)
    val birth=requireNotNull(BirthdayPolicy.birthDate(birthday,ChineseBirthdayCalendar::exactDate))
    require(!java.time.LocalDate.parse(cursor.getString(6)).isBefore(birth)){"RESTORE_OBSERVATION_PRECEDES_BIRTHDAY"}
   }
  }
  RestoreGapAudit.audit(database)
  RestoreCaptureEventAudit.audit(database)
  RestorePersonContextAudit.audit(database)
  RestoreProfileAudit.audit(database)
  RestoreTaskProgressAudit.audit(database)
  zero("SELECT COUNT(*) FROM conversation_mind_maps m WHERE NOT EXISTS (SELECT 1 FROM recordings r WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=m.logicalId AND r.endReason NOT LIKE 'VOICE_SAMPLE%')")
  zero("SELECT COUNT(*) FROM logical_history_state p WHERE NOT EXISTS (SELECT 1 FROM recordings r WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=p.logicalId)")
  zero("SELECT COUNT(*) FROM logical_history_state p WHERE p.autoTitle IS NOT NULL AND NOT EXISTS (SELECT 1 FROM logical_summary_jobs j JOIN logical_summary_requests q ON q.id=p.titleRequestId AND q.logicalId=j.logicalId AND q.kind='FINAL' WHERE j.id=p.titleJobId AND j.logicalId=p.logicalId AND j.finalRequestId=q.id)")
  zero("SELECT COUNT(*) FROM meeting_assistant_turns a LEFT JOIN recordings r ON r.id=a.recordingId LEFT JOIN utterances u ON u.id=a.sourceId WHERE r.id IS NULL OR COALESCE(NULLIF(r.logicalId,''),r.id)!=a.logicalId OR r.endReason LIKE 'VOICE_SAMPLE%' OR a.endSample>r.samples OR a.wakeEndSample>r.samples OR a.playbackUntil>r.samples OR u.id IS NULL OR u.recordingId!=a.recordingId OR u.epoch!=a.sourceEpoch OR u.revision<a.sourceRevision")
  RestoreVoiceSuggestionAudit.audit(database)
  RestoreAudioRecoveryAudit.audit(database,folder,payload)
  RestoreSummaryAudit.audit(database)
  database.rawQuery("SELECT name,notes,aliases,company,position,profession FROM people",null).use{cursor->while(cursor.moveToNext())PersonFields(cursor.getString(0),cursor.getString(1),cursor.getString(2),cursor.getString(3),cursor.getString(4),cursor.getString(5)).validate()}
  database.rawQuery("SELECT a.id,a.result,a.sources,a.recordingId,a.policy,COALESCE(NULLIF(r.logicalId,''),r.id) FROM analysis_runs a JOIN recordings r ON r.id=a.recordingId WHERE a.state='RESTORED_REVIEW'",null).use{cursor->while(cursor.moveToNext()){
   val sources=cursor.getString(2);val shaped=RestoredAnalysisPolicy.safe(cursor.getString(1),sources)
   val policy=runCatching{JSONObject(cursor.getString(4).ifBlank{"{}"})}.getOrNull()
   val current=shaped&&policy!=null&&RestoredAnalysisPolicy.current(sources){id->
    val origin=cn.anran.aiassistant.direct.strategy.LiveAnalysis.origin(policy,id)
    database.rawQuery("SELECT u.revision,COALESCE(u.overrideText,u.rawText),u.hidden,u.final,u.recordingId,u.startSample,r.startedAt,COALESCE(NULLIF(r.logicalId,''),r.id) FROM utterances u JOIN recordings r ON r.id=u.recordingId WHERE u.id=?",arrayOf(id)).use{row->
     if(!row.moveToFirst())null else{
      val sameSource=if(origin==null)row.getString(4)==cursor.getString(3) else row.getString(4)==origin.recording&&row.getLong(5)==origin.sample&&row.getLong(6)==origin.startedAt&&row.getString(7)==cursor.getString(5)
      RestoredSource(row.getLong(0),row.getString(1),row.getInt(2)==0&&row.getInt(3)==1&&sameSource)
     }
    }
   }
   if(!current)database.execSQL("UPDATE analysis_runs SET state=?,error=? WHERE id=?",arrayOf(if(shaped)"STALE"else "RESTORED_INVALID_HISTORY",if(shaped)"IMPORTED_SOURCE_CHANGED"else "IMPORTED_ANALYSIS_NOT_SAFE_TO_RENDER",cursor.getString(0)))
  }}
  val parents=mutableMapOf<String,String?>();database.rawQuery("SELECT id,mergedInto FROM people",null).use{cursor->while(cursor.moveToNext()){require(parents.size<10000);parents[cursor.getString(0)]=if(cursor.isNull(1))null else cursor.getString(1)}};parents.keys.forEach{PersonGraph.resolve(it,parents)}
  RestoreRelationMergeAudit.audit(database,parents)
  val audio=payload.entries.filter{it.name.startsWith("audio/")}.associateBy{it.name.removePrefix("audio/").removeSuffix(".wav")}
  val snapshots=payload.entries.filter{it.name.startsWith("snapshots/")}.associateBy{it.name.removePrefix("snapshots/").removeSuffix(".json")}
  val recordings=mutableSetOf<String>()
  database.rawQuery("SELECT id,samples,logicalId,endReason,startedAt,endedAt FROM recordings",null).use{cursor->while(cursor.moveToNext()){
   val id=BackupManifest.uuid(cursor.getString(0));val samples=cursor.getLong(1);val logical=cursor.getString(2);if(logical.isNotBlank())BackupManifest.uuid(logical);require(samples in 0..WaveHeader.MAX_DATA/2)
   recordings+=id
   if(id in cleared){
    PortableAudio.requireClearedOwner(cursor.getString(3),samples,cursor.getLong(4),cursor.getLong(5))
   }else{
    val entry=audio.getValue(id)
    require(entry.size==44+samples*2)
    val bytes=ByteArray(44)
    RandomAccessFile(File(folder,entry.name),"r").use{it.readFully(bytes)}
    require(bytes.contentEquals(WaveHeader.bytes(samples*2)))
   }
  }}
  PortableAudio.checkOwners(recordings,cleared,audio.keys,snapshots.keys)
  for(entry in snapshots.values){
   require(entry.size<=8*1024*1024)
   val raw=File(folder,entry.name).readText()
   require(PortableDetails.portableStrategy(raw)==raw){"RESTORE_NONPORTABLE_SNAPSHOT"}
  }
  database.rawQuery("SELECT title,owner,dueDate,status,notes,revision,zoneId FROM user_tasks",null).use{cursor->while(cursor.moveToNext()){TaskPolicy.validate(cursor.getString(0),if(cursor.isNull(1))null else cursor.getString(1),if(cursor.isNull(2))null else cursor.getString(2),cursor.getString(3),cursor.getString(4));require(cursor.getInt(5)>=1);require(TaskPolicy.validZoneTag(cursor.getString(6)))}}
  zero("SELECT COUNT(*) FROM task_candidates c LEFT JOIN utterances u ON u.id=c.sourceId WHERE u.id IS NULL OR c.sourceRevision<1")
  zero("SELECT COUNT(*) FROM identity_assignments i LEFT JOIN utterances u ON u.id=i.utteranceId LEFT JOIN people p ON p.id=i.personId WHERE u.id IS NULL OR (i.personId IS NOT NULL AND p.id IS NULL)")
 }
 fun commitRows(context:Context,folder:File,payloadTables:Set<String>){val store=LocalStore.get(context);SQLiteDatabase.openDatabase(File(folder,"staged.sqlite").path,null,SQLiteDatabase.OPEN_READONLY).use{source->
  for(table in tables(context)){val name=table.getString("name");if(name !in payloadTables)continue
   val columns=table.getJSONArray("columns").let{array->(0 until array.length()).map{array.getString(it)}}
   val order=if(name=="recordings")" ORDER BY rowid"else ""
   source.rawQuery("SELECT * FROM $name$order",null).use{cursor->while(cursor.moveToNext()){val values=columns.map{key->val index=cursor.getColumnIndexOrThrow(key);when(cursor.getType(index)){android.database.Cursor.FIELD_TYPE_NULL->null;android.database.Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);android.database.Cursor.FIELD_TYPE_FLOAT->cursor.getDouble(index);else->cursor.getString(index)}};store.openHelper.writableDatabase.execSQL("INSERT INTO $name ("+columns.joinToString(",")+") VALUES ("+columns.joinToString(","){"?"}+")",values.toTypedArray())}}
  }
  val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  PortableDetails.commit(source,store.openHelper.writableDatabase,generation)
  SeedVoiceClips.commit(source,store.openHelper.writableDatabase,generation)
 }}
}
