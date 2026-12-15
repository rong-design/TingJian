package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Runtime-only crash evidence. Never included in portable backups or used as a cloud task. */
object CaptureClock {val id:String=UUID.randomUUID().toString();fun now()=CaptureMoment(System.currentTimeMillis().coerceAtLeast(0),SystemClock.elapsedRealtime(),id)}
data class CaptureLease(val id:String,val generation:Long,val moment:CaptureMoment,val recording:String?,val logical:String?,val samples:Long?,val gapId:String?)
object CaptureJournal {
 private fun directory(context:Context)=File(context.filesDir,"capture-runtime").apply{check(!Files.isSymbolicLink(toPath()));check(isDirectory||mkdirs())}
 private fun write(file:File,text:String){val bytes=text.toByteArray(Charsets.UTF_8);require(bytes.size<=8192);for(target in listOf(file,File(file.path+".bak"),File(file.path+".new")))check(!Files.isSymbolicLink(target.toPath()));val atomic=AtomicFile(file);val stream=atomic.startWrite();try{stream.write(bytes);atomic.finishWrite(stream);check(atomic.openRead().use{it.readBytesLimited(8192)}.contentEquals(bytes)){"CAPTURE_JOURNAL_READBACK_FAILED"}}catch(e:Exception){atomic.failWrite(stream);throw e}}
 private fun read(file:File):String?{for(target in listOf(file,File(file.path+".bak"),File(file.path+".new")))check(!Files.isSymbolicLink(target.toPath()));val atomic=AtomicFile(file);if(!file.exists()&&!File(file.path+".bak").exists())return null;return atomic.openRead().use{val bytes=it.readBytesLimited(8192);String(bytes,Charsets.UTF_8)}}
 private fun java.io.InputStream.readBytesLimited(limit:Int):ByteArray{val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(1024);while(true){val n=read(buffer);if(n<0)break;require(out.size()+n<=limit);out.write(buffer,0,n)};return out.toByteArray()}
 @Synchronized fun lease(context:Context,value:CaptureLease){
  BackupManifest.uuid(value.id);BackupManifest.uuid(value.moment.clock);require(value.generation>=0&&value.moment.wall>=0&&value.moment.elapsed>=0)
  for(id in listOfNotNull(value.recording,value.logical,value.gapId))BackupManifest.uuid(id)
  require((value.recording==null)==(value.samples==null));require(value.samples==null||value.samples in 0..WaveHeader.MAX_DATA/2)
  write(File(directory(context),"lease.json"),JSONObject().put("format",1).put("id",value.id).put("generation",value.generation).put("wall",value.moment.wall).put("elapsed",value.moment.elapsed).put("clock",value.moment.clock).put("recording",value.recording?:JSONObject.NULL).put("logical",value.logical?:JSONObject.NULL).put("samples",value.samples?:JSONObject.NULL).put("gapId",value.gapId?:JSONObject.NULL).toString())
 }
 @Synchronized fun lease(context:Context):CaptureLease? {
  val j=read(File(directory(context),"lease.json"))?.let(::JSONObject)?:return null
  return decodeLease(j)
 }
 fun decodeLease(j:JSONObject):CaptureLease {
  require(BackupManifest.keys(j)==setOf("format","id","generation","wall","elapsed","clock","recording","logical","samples","gapId")&&BackupManifest.integer(j,"format")==1L)
  fun id(k:String)=BackupManifest.uuid(BackupManifest.text(j,k))
  fun optional(k:String)=if(j.isNull(k))null else id(k)
  val result=CaptureLease(id("id"),BackupManifest.integer(j,"generation"),CaptureMoment(BackupManifest.integer(j,"wall"),BackupManifest.integer(j,"elapsed"),id("clock")),optional("recording"),optional("logical"),if(j.isNull("samples"))null else BackupManifest.integer(j,"samples",0,WaveHeader.MAX_DATA/2),optional("gapId"))
  require((result.recording==null)==(result.samples==null));return result
 }
 @Synchronized fun clearLease(context:Context){AtomicFile(File(directory(context),"lease.json")).delete()}
 @Synchronized fun stage(context:Context,gap:CaptureGap):String {
  GapPolicy.validate(gap);val dir=directory(context);require(dir.listFiles().orEmpty().count{it.name.startsWith("gap-")}<=256){"CAPTURE_JOURNAL_BACKLOG"}
  val raw=GapPolicy.json(gap).toString();write(File(dir,"gap-${gap.id}.json"),raw);return raw
 }
 @Synchronized fun pending(context:Context):List<Pair<CaptureGap,String>> {
  val files=directory(context).listFiles().orEmpty();require(files.size<=1024)
  val names=files.map{it.name.removeSuffix(".bak").removeSuffix(".new")}.filter{it.startsWith("gap-")}.distinct()
  require(names.size<=256)
  return names.map{require(it.matches(Regex("gap-[0-9a-f-]{36}\\.json")));val raw=read(File(directory(context),it))?:error("GAP_JOURNAL_UNREADABLE");val gap=GapPolicy.parse(JSONObject(raw));require(it=="gap-${gap.id}.json");gap to raw}
 }
 @Synchronized fun acknowledge(context:Context,id:String,expected:String){BackupManifest.uuid(id);val file=File(directory(context),"gap-$id.json");if(read(file)==expected)AtomicFile(file).delete()}
}

object GapStore {
 fun anchors(store:LocalStore,gap:CaptureGap)=GapPolicy.anchors(gap){id->store.recordings().find(id)?.let{SavedCaptureBoundary(it.logicalId.ifBlank{it.id},it.samples,it.endedAt!=null)}}
 /** Stage before enqueue; older acknowledgements may not delete a newer close record. */
 @Synchronized fun persist(context:Context,gap:CaptureGap){
  val app=context.applicationContext;val raw=CaptureJournal.stage(app,gap)
  LocalStore.writes.execute{
   if(app.getSharedPreferences("settings",0).getLong("generation",0)!=gap.generation)return@execute
   val store=LocalStore.get(app);store.runInTransaction{if(cn.anran.aiassistant.direct.maintenance.ConversationDeletion.deletedGap(store,gap))return@runInTransaction;anchors(store,gap);val previous=store.gaps().find(gap.id);if(previous==null||previous.revision<=gap.revision)store.gaps().put(gap)}
   for(id in listOfNotNull(gap.beforeRecordingId,gap.afterRecordingId).distinct())cn.anran.aiassistant.direct.summary.SummaryRepository.invalidate(app,id)
   CaptureJournal.acknowledge(app,gap.id,raw)
  }
 }
}
