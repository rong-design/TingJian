package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.capture.GapPolicy
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Does not call AtomicFile.openRead, create directories, acknowledge or repair anything. */
object RuntimeJournalReview {
 fun inspect(root:File,generation:Long,recordingExists:(String)->Boolean):JSONObject {
  if(!root.exists())return JSONObject().put("lease","ABSENT").put("gap_files",0).put("invalid_gaps",0).put("dangling_gap_anchors",0).put("incomplete",false)
  if(!root.isDirectory||Files.isSymbolicLink(root.toPath()))return JSONObject().put("lease","ROOT_REFUSED").put("gap_files",0).put("invalid_gaps",0).put("dangling_gap_anchors",0).put("incomplete",true)
  fun objectAt(file:File):JSONObject {require(!Files.isSymbolicLink(file.toPath())&&file.isFile&&file.length() in 1..8192);val bytes=file.inputStream().use{stream->val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(1024);while(true){val n=stream.read(buffer);if(n<0)break;require(out.size()+n<=8192);out.write(buffer,0,n)};out.toByteArray()};return JSONObject(String(bytes,Charsets.UTF_8))}
  val lease=File(root,"lease.json")
  var leaseState=when{File(root,"lease.json.bak").exists()||File(root,"lease.json.new").exists()->"BACKUP_OR_WRITE_PENDING";!lease.exists()->"ABSENT";else->runCatching{
   val json=objectAt(lease);require(BackupManifest.keys(json)==setOf("format","id","generation","wall","elapsed","clock","recording","logical","samples","gapId")&&BackupManifest.integer(json,"format")==1L)
   for(key in listOf("id","clock"))BackupManifest.uuid(BackupManifest.text(json,key))
   for(key in listOf("wall","elapsed"))BackupManifest.integer(json,key)
   for(key in listOf("logical","gapId"))if(!json.isNull(key))BackupManifest.uuid(BackupManifest.text(json,key))
   val id=if(json.isNull("recording"))null else BackupManifest.uuid(BackupManifest.text(json,"recording"))
   require((id==null)==json.isNull("samples"));if(id!=null)BackupManifest.integer(json,"samples",0,cn.anran.aiassistant.direct.capture.WaveHeader.MAX_DATA/2)
   when{BackupManifest.integer(json,"generation")!=generation->"STALE_GENERATION";id!=null&&!recordingExists(id)->"DANGLING_RECORDING";else->"PRESENT"}
  }.getOrDefault("MALFORMED")}
  var gaps=0;var invalid=0;var dangling=0;var incomplete=false;var scanned=0
  try{Files.newDirectoryStream(root.toPath()).use{entries->val iterator=entries.iterator();while(iterator.hasNext()){
   val file=iterator.next().toFile();if(++scanned>300){incomplete=true;break}
   if(file.name.startsWith("gap-")&&file.name.endsWith(".json")){
    gaps++;runCatching{GapPolicy.parse(objectAt(file))}.onSuccess{gap->if(listOfNotNull(gap.beforeRecordingId,gap.afterRecordingId).any{!recordingExists(it)})dangling++}.onFailure{invalid++}
   }else if(file.name.startsWith("gap-")&&(file.name.endsWith(".bak")||file.name.endsWith(".new")))incomplete=true
  }}}catch(_:Exception){incomplete=true;leaseState="READ_ERROR"}
  return JSONObject().put("lease",leaseState).put("gap_files",gaps).put("invalid_gaps",invalid).put("dangling_gap_anchors",dangling).put("incomplete",incomplete)
 }
}
