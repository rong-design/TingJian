package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*
import org.json.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID

object RuntimeRecoveryActions {
 private fun archive(context:Context,id:String)=File(context.filesDir,"runtime-quarantine/$id")
 fun quarantine(context:Context){
  require(OperationGate.owner);val store=LocalStore.get(context);val generation=AudioRecoveries.generation(context);val source=File(context.filesDir,"capture-runtime")
  val image=RuntimeQuarantine.inspect(source);val id=UUID.nameUUIDFromBytes("runtime-quarantine:$generation:${image.sha256}".toByteArray()).toString();val now=System.currentTimeMillis().coerceAtLeast(0)
  val existing=store.recoveries().find(id)
  val row=existing?:run{
   val gaps=store.gaps().openRows();require(gaps.size<=1000);gaps.forEach(GapPolicy::validate)
   val files=JSONArray(image.files.map{f->JSONObject().put("token",WavePreservation.hex(MessageDigest.getInstance("SHA-256").digest((id+":"+f.name).toByteArray()))).put("bytes",f.bytes).put("sha256",f.sha256)})
   AudioRecoveryReceipt(id,null,null,"capture-runtime",image.files.sumOf{it.bytes},0,image.sha256,"","",0,null,"QUARANTINE_RUNTIME","PLANNED",generation,"UNCONFIRMED",JSONObject().put("files",files).put("gaps",JSONArray(gaps.map(GapPolicy::json))).toString(),reviewedAt=now,createdAt=now,updatedAt=now).also{AudioRecoveryPolicy.validate(it);store.recoveries().add(it)}
  }
  require(row.mode=="QUARANTINE_RUNTIME"&&row.state=="PLANNED"&&row.reviewedAt!=null)
  OperationGate.epoch.incrementAndGet() // Old staged Gap callbacks must not re-enter the new runtime chain.
  RuntimeQuarantine.move(source,archive(context,id),image);finish(context,row)
 }
 private fun finish(context:Context,row:AudioRecoveryReceipt){
  val store=LocalStore.get(context);require(row.generation==AudioRecoveries.generation(context)&&row.reviewedAt!=null&&row.mode=="QUARANTINE_RUNTIME")
  val changed=mutableListOf<String>();val saved=JSONObject(row.evidence).getJSONArray("gaps")
  store.runInTransaction{
   for(i in 0 until saved.length()){
    val original=GapPolicy.parse(saved.getJSONObject(i));val gap=store.gaps().find(original.id)?:continue
    if(gap.revision!=original.revision||gap.state!="OPEN")continue
    val before=gap.beforeRecordingId?.let{store.recordings().find(it)}?.takeIf{it.logicalId.ifBlank{it.id}==gap.logicalId}
    val after=gap.afterRecordingId?.let{store.recordings().find(it)}?.takeIf{it.logicalId.ifBlank{it.id}==gap.logicalId}
    val logical=gap.logicalId?.takeIf{id->store.openHelper.readableDatabase.query("SELECT EXISTS(SELECT 1 FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?)",arrayOf(id)).use{it.moveToFirst();it.getInt(0)==1}}
    val repaired=gap.copy(logicalId=logical,beforeRecordingId=before?.id,beforeSample=before?.let{minOf(gap.beforeSample?:0,it.samples)},afterRecordingId=after?.id,afterSample=after?.let{minOf(gap.afterSample?:0,it.samples)},certainty="PROCESS_UNKNOWN",state="UNKNOWN",durationMs=null,startElapsed=null,endElapsed=null,clockId=null,revision=Math.addExact(gap.revision,1))
    GapPolicy.validate(repaired);store.gaps().put(repaired);changed.addAll(listOfNotNull(gap.beforeRecordingId,gap.afterRecordingId))
   }
   store.recoveries().update(row.copy(state="COMMITTED",updatedAt=System.currentTimeMillis().coerceAtLeast(0)))
  };changed.distinct().filter{store.recordings().find(it)!=null}.forEach{cn.anran.aiassistant.direct.summary.SummaryRepository.invalidate(context,it)}
 }
 /** Resume only a previously confirmed operation. Imported receipts are RESTORED_HISTORY and excluded. */
 fun reconcile(context:Context){
  val store=LocalStore.get(context);val rows=store.recoveries().pending(AudioRecoveries.generation(context));require(rows.size<=1000)
  for(row in rows.filter{it.mode=="QUARANTINE_RUNTIME"}){
   val source=File(context.filesDir,"capture-runtime");val saved=archive(context,row.id)
   if(saved.exists()){require(!source.exists()){ "QUARANTINE_BOTH_DIRECTORIES_REQUIRE_REVIEW" };require(RuntimeQuarantine.inspect(saved).sha256==row.sourceSha256);OperationGate.epoch.incrementAndGet();finish(context,row)}
  }
  for(row in rows.filter{it.mode in AudioRecoveryPolicy.copyModes&&it.reviewedAt!=null}){
   if(store.recoveries().find(row.id)?.state !in setOf("PLANNED","COPY_VERIFIED"))continue
   if(row.mode!="USER_INDEPENDENT"&&row.recordingId?.let{store.recordings().find(it)}?.let{AudioRecoveries.deferred(context,it)}==true)continue
   if(row.error!=null)continue
   runCatching{
    val planned=JSONObject(row.evidence)
    val preview=AudioRecoveries.preview(context,row.recordingId,row.sourceRelative!!).copy(operationId=row.id,independentId=BackupManifest.uuid(BackupManifest.text(planned,"intendedRecordingId")))
    require(preview.image==AudioRecoveryPolicy.image(row)){"PENDING_RECOVERY_SOURCE_CHANGED"}
    AudioRecoveries.recover(context,preview,row.mode)
   }.onFailure{store.recoveries().find(row.id)?.takeIf{it.state in setOf("PLANNED","COPY_VERIFIED")}?.let{store.recoveries().update(it.copy(error="RECOVERY_SOURCE_REQUIRES_REVIEW",updatedAt=System.currentTimeMillis().coerceAtLeast(0)))}}
  }
 }
}
