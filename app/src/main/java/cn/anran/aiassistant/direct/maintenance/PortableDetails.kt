package cn.anran.aiassistant.direct.maintenance

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.anran.aiassistant.direct.project.Project
import cn.anran.aiassistant.direct.project.ProjectDecision
import cn.anran.aiassistant.direct.strategy.VocabularySources
import cn.anran.aiassistant.direct.strategy.WordBook
import org.json.JSONObject
import java.io.File

/** Optional encrypted entry. Never copy arbitrary metadata keys or their raw JSON. */
internal object PortableDetails {
 const val FILE="details.ndjson"
 const val MAX_BYTES=64L*1024*1024
 private const val MAX_ROWS=500000 // Also includes many-to-many links, still subject to MAX_BYTES.
 private const val MAX_LINE=96*1024 // Two lists of up to 200 escaped terms plus the envelope.
 private val digest=Regex("[0-9a-f]{64}")

 // Use the same owner selection for the live snapshot and the isolated restore database.
 // Keep merged people's own notes for undo. Never reassign notes to a different person.
 private const val OWNERS="""SELECT m.id,m.value,'PERSON' FROM people p
 JOIN local_meta m ON m.id='portrait:'||p.id WHERE p.deleted=0
 UNION ALL
 SELECT m.id,m.value,CASE WHEN r.endReason='IMPORTED_AUDIO' THEN 'IMPORT' ELSE 'LIVE' END
 FROM recordings r JOIN local_meta m ON m.id='session-info:'||COALESCE(NULLIF(r.logicalId,''),r.id)
 GROUP BY m.id HAVING COUNT(r.endedAt)=COUNT(*) AND SUM(r.endReason LIKE 'VOICE_SAMPLE%')=0
 AND MIN(r.endReason='IMPORTED_AUDIO')=MAX(r.endReason='IMPORTED_AUDIO')"""

 // No JSON1 dependency. A project owner must be a real record in this generation.
 // People retain their own decisions even when merged. A logical recording need
 // not have a session-info row (users can select an older conversation by hand).
 private const val PROJECT_OWNERS="""WITH scope(prefix) AS (SELECT ?),
 items AS (
   SELECT m.id AS id,m.value AS value,s.prefix AS prefix,substr(m.id,length(s.prefix)+1) AS suffix
   FROM scope s JOIN local_meta m ON m.id>=s.prefix AND m.id<substr(s.prefix,1,length(s.prefix)-1)||';'
 )
 SELECT id,value FROM items WHERE suffix='dictionary' OR suffix GLOB 'record:*'
 UNION ALL
 SELECT i.id,i.value FROM items i
 JOIN local_meta p ON p.id=i.prefix||'record:'||substr(i.suffix,instr(i.suffix,':')+1,36)
 WHERE i.suffix GLOB 'prefs:*'
 OR (i.suffix GLOB 'person:*' AND substr(i.suffix,-36) IN (SELECT id FROM people WHERE deleted=0))
 OR (i.suffix GLOB 'session:*' AND substr(i.suffix,-36) IN (
   SELECT COALESCE(NULLIF(logicalId,''),id) FROM recordings GROUP BY COALESCE(NULLIF(logicalId,''),id)
   HAVING COUNT(endedAt)=COUNT(*) AND SUM(endReason LIKE 'VOICE_SAMPLE%')=0
 ))"""

 private fun prefix(generation:Long)="project-v1:$generation:"

 // Per-request approval is not portable. Only the explicit decisions in details.ndjson
 // may associate a restored session with a project, including after a user removed it.
 internal fun portableStrategy(raw:String):String {
  val data=JSONObject(raw)
  if(!data.has("approvedVocabulary")&&!data.has("projectIds"))return raw
  data.remove("approvedVocabulary")
  data.remove("projectIds")
  return data.toString()
 }

 /** Project facts and automatic eligibility remain local to the original installation. */
 internal fun projectData(key:String,value:JSONObject,origin:Long,target:Long,strict:Boolean):Pair<String,String>? {
  require(origin>=0 && target>=0 && key.startsWith(prefix(origin)))
  val parts=key.removePrefix(prefix(origin)).split(':')
  val kind=parts.first()
  val pid=if(kind=="dictionary")null else BackupManifest.uuid(requireNotNull(parts.getOrNull(1)))
  val newKey=prefix(target)+parts.joinToString(":")
  val encoded=when(kind){
   "record"->{
    require(parts.size==2 && BackupManifest.keys(value)==setOf("name","description","code","archived","createdAt","updatedAt","revision"))
    Project(checkNotNull(pid),BackupManifest.text(value,"name",120),BackupManifest.text(value,"description",2000),
     BackupManifest.text(value,"code",80),value.get("archived") as Boolean,
     BackupManifest.integer(value,"createdAt",0,253402300799999L),BackupManifest.integer(value,"updatedAt",0,253402300799999L),
     BackupManifest.integer(value,"revision",1,Long.MAX_VALUE-1))
    value.toString()
   }
   "prefs","dictionary"->{
    require(newKey==VocabularySources.bookKey(target,pid))
    val book=WordBook.decode(value.toString())
    require(book.disabled.size==value.getJSONArray("disabled").length())
    book.encode()
   }
   "person","session"->{
    require(parts.size==3)
    BackupManifest.uuid(parts[2])
    val decision=ProjectDecision.valueOf(BackupManifest.text(value,"decision",16))
    if(decision!=ProjectDecision.MANUAL && decision!=ProjectDecision.EXCLUDED){
     require(!strict)
     return null
    }
    require(BackupManifest.keys(value)==setOf("decision","updatedAt"))
    BackupManifest.integer(value,"updatedAt",0,253402300799999L)
    value.toString()
   }
   else->error("RESTORE_PROJECT_KIND_INVALID")
  }
  return newKey to encoded
 }

 fun project(key:String,value:JSONObject,owner:String,strict:Boolean):JSONObject? {
  val result=JSONObject()
  if(owner=="PERSON"){
   require(key.startsWith("portrait:"))
   BackupManifest.uuid(key.removePrefix("portrait:"))
   val text=BackupManifest.text(value,"text",200)
   require(text.isNotBlank() && text==text.trim() && '\u0000' !in text)
   result.put("text",text)
   if(value.has("snapshot")){
    val snapshot=BackupManifest.text(value,"snapshot",64)
    require(digest.matches(snapshot))
    result.put("snapshot",snapshot)
   }
  }else{
   require(key.startsWith("session-info:"))
   BackupManifest.uuid(key.removePrefix("session-info:"))
   val source=BackupManifest.text(value,"source",8)
   val added=BackupManifest.integer(value,"addedAt",0,253402300799999L)
   // Old conversations edited only for a local place have no actual added time.
   if(!strict && added==0L && source in setOf("IMPORT","UNKNOWN"))return null
   require(added>0 && (owner=="IMPORT" && source=="IMPORT" || owner=="LIVE" && source in setOf("MANUAL","AUTO")))
   // History's SQLite prefix filter depends on this key order even on API 26.
   result.put("source",source).put("addedAt",added)
   if(source=="IMPORT"){
    if(value.has("mediaOrigin")){
     val media=value.getString("mediaOrigin")
     require(media in cn.anran.aiassistant.direct.phonesync.callSources)
     result.put("mediaOrigin",media)
    }
    // A restored backup never conveys permission to access a directory or publish a call.
    for(flag in listOf("autoSync","syncHistory","estimated"))if(value.optBoolean(flag))result.put(flag,true)
   }
  }
  if(strict)require(BackupManifest.keys(value)==BackupManifest.keys(result))
  return result
 }

 fun export(db:SupportSQLiteDatabase,file:File,generation:Long,cleared:Set<String>):Boolean {
  require(generation>=0)
  var count=0
  var written=0L
  file.bufferedWriter().use{writer->
   fun write(id:String,value:JSONObject){
    require(++count<=MAX_ROWS)
    val line=JSONObject().put("id",id).put("generation",generation).put("value",value).toString()
    require(line.length<=MAX_LINE)
    written+=line.toByteArray().size+1
    require(written<=MAX_BYTES)
    writer.write(line)
    writer.write("\n")
   }
   db.query(OWNERS).use{cursor->
    while(cursor.moveToNext()){
     val id=cursor.getString(0)
     val value=project(id,JSONObject(cursor.getString(1)),cursor.getString(2),false)?:continue
     write(id,value)
    }
   }
   db.query(PROJECT_OWNERS,arrayOf(prefix(generation))).use{cursor->
    while(cursor.moveToNext()){
     val (id,data)=projectData(cursor.getString(0),JSONObject(cursor.getString(1)),generation,generation,false)?:continue
     write(id,JSONObject(data))
    }
   }
   MemoryArchive.export(db,generation,::write)
   // The exporter selected only verified missing WAVs. Never copy pending or orphan metadata.
   for(id in cleared)write(AudioRetention.key(generation,BackupManifest.uuid(id)),JSONObject().put("cleared",true))
  }
  require(file.length()<=MAX_BYTES)
  return count>0
 }

 fun decode(line:String,generation:Long,target:Long=generation):Pair<String,String> {
  require(line.length<=MAX_LINE)
  val row=JSONObject(line)
  require(BackupManifest.keys(row)==setOf("id","generation","value"))
  require(BackupManifest.integer(row,"generation")==generation)
  val id=BackupManifest.text(row,"id",128)
  val value=row.getJSONObject("value")
  if(id.startsWith("project-v1:"))return requireNotNull(projectData(id,value,generation,target,true))
  if(id.startsWith(cn.anran.aiassistant.direct.domain.MemoryCodec.ROOT))return MemoryArchive.decode(id,value,generation,target)
  require(line.length<=4096)
  if(id.startsWith("audio-cleared:")){
   val recording=BackupManifest.uuid(id.substringAfterLast(':'))
   require(generation>=0 && target>=0 && id==AudioRetention.key(generation,recording))
   require(BackupManifest.keys(value)==setOf("cleared") && value.get("cleared")==true)
   return AudioRetention.key(target,recording) to AudioRetention.CLEARED
  }
  val owner=when{
   id.startsWith("portrait:")->"PERSON"
   value.optString("source")=="IMPORT"->"IMPORT"
   else->"LIVE"
  }
  return id to requireNotNull(project(id,value,owner,true)).toString()
 }

 data class Staged(val cleared:Set<String>,val ownerCount:Int)

 fun stage(db:SQLiteDatabase,file:File,origin:Long,target:Long,cancelled:()->Boolean):Staged {
  require(target>0 && file.length() in 1L..MAX_BYTES)
  db.execSQL("CREATE TABLE portable_details(id TEXT PRIMARY KEY NOT NULL,value TEXT NOT NULL,generation INTEGER NOT NULL)")
  var count=0
  val cleared=mutableSetOf<String>()
  BoundedLines.each(file){line->
   check(!cancelled())
   require(++count<=MAX_ROWS)
   val (id,value)=decode(line,origin,target)
   if(id.startsWith("audio-cleared:"))require(cleared.add(id.substringAfterLast(':')))
   db.execSQL("INSERT INTO portable_details VALUES(?,?,?)",arrayOf(id,value,target))
  }
  require(count>0)
  return Staged(cleared,count-cleared.size)
 }

 // Receipt owners are matched one-to-one with missing files in RestoreData.audit.
 fun checkOwners(db:SQLiteDatabase,target:Long,staged:Staged,cancelled:()->Boolean){
  var count=staged.ownerCount
  db.rawQuery(OWNERS.replace("local_meta","portable_details"),null).use{cursor->
   while(cursor.moveToNext()){
    check(!cancelled())
    project(cursor.getString(0),JSONObject(cursor.getString(1)),cursor.getString(2),true)
    count--
   }
  }
  db.rawQuery(PROJECT_OWNERS.replace("local_meta","portable_details"),arrayOf(prefix(target))).use{cursor->
   while(cursor.moveToNext()){
    check(!cancelled())
    count--
   }
  }
  count-=MemoryArchive.audit(db,target,cancelled)
  require(count==0){"RESTORE_REFERENCE_INVALID"}
 }

 // The staged database is hash-bound to the restore journal. Legacy stages have no such table.
 fun commit(source:SQLiteDatabase,destination:SupportSQLiteDatabase,generation:Long){
  if(!source.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='portable_details'",null).use{it.moveToFirst()})return
  source.rawQuery("SELECT id,value,generation FROM portable_details",null).use{cursor->
   while(cursor.moveToNext()){
    check(generation>0 && cursor.getLong(2)==generation)
    destination.execSQL("INSERT INTO local_meta(id,value) VALUES(?,?)",arrayOf(cursor.getString(0),cursor.getString(1)))
   }
  }
 }
}
