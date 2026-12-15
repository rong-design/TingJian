package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.diagnostics.AudioInventory
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

data class AudioRecoveryPreview(val recording:Recording?,val relative:String,val image:WaveSourceImage,val generation:Long,val epoch:Long,val operationId:String=UUID.randomUUID().toString(),val independentId:String=UUID.randomUUID().toString())
object AudioRecoveries {
 fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 fun root(context:Context)=File(context.filesDir,"audio")
 fun target(context:Context,id:String):File {BackupManifest.uuid(id);return File(root(context),"recovered/$id.wav")}
 fun preserved(context:Context,row:AudioRecoveryReceipt):File {
  AudioRecoveryPolicy.validate(row);require(row.mode in AudioRecoveryPolicy.copyModes&&row.copySha256!=null)
  val candidates=listOfNotNull(target(context,row.id),row.targetRecordingId?.let{LocalStore.get(context).recordings().find(it)?.path?.let(::File)})
  return candidates.firstOrNull{file->AudioInventory.inside(root(context),file)&&runCatching{WavePreservation.verifyCopy(file,AudioRecoveryPolicy.image(row))==row.copySha256}.getOrDefault(false)}?:error("PRESERVED_AUDIO_MISSING_OR_CHANGED")
 }
 fun referencedEnd(context:Context,id:String):Long {
  val store=LocalStore.get(context);val db=store.openHelper.readableDatabase
  return db.query("SELECT MAX(n) FROM (SELECT endSample AS n FROM utterances WHERE recordingId=? UNION ALL SELECT endSample AS n FROM voice_samples WHERE recordingId=? UNION ALL SELECT endSample AS n FROM cloud_jobs WHERE recordingId=? UNION ALL SELECT sourceEnd AS n FROM voice_suggestions WHERE recordingId=?)",arrayOf(id,id,id,id)).use{it.moveToFirst();if(it.isNull(0))0 else it.getLong(0)}
 }
 fun candidates(context:Context,row:Recording):List<String> {
  val base=root(context);val files=mutableListOf(File(row.path))
  if(row.path.endsWith(".part"))files+=File(row.path.removeSuffix(".part"))
  files+=File(base,"${row.id}.wav.part");files+=File(base,"${row.id}.wav")
  LocalStore.get(context).recoveries().forRecording(row.id,generation(context)).filter{it.mode in AudioRecoveryPolicy.copyModes&&it.sourceRelative!=null}.forEach{files+=File(base,it.sourceRelative!!)}
  return files.filter{AudioInventory.inside(base,it)&&it.isFile}.map{base.canonicalFile.toPath().relativize(it.canonicalFile.toPath()).toString().replace('\\','/')}.filter(AudioRecoveryPolicy::sourceRelative).distinct()
 }
 fun preview(context:Context,recording:String?,relative:String):AudioRecoveryPreview {
  require(AudioRecoveryPolicy.sourceRelative(relative));val store=LocalStore.get(context);val row=recording?.let{store.recordings().find(it)?:error("RECORDING_MISSING")}
  require(!cn.anran.aiassistant.direct.maintenance.ConversationDeletion.deletedAudio(store,generation(context),relative)){"CONVERSATION_SOURCE_DELETED"}
  if(row!=null)require(relative in candidates(context,row)){"SOURCE_NOT_ASSOCIATED_WITH_RECORD"}
  else{AudioRecoveryPolicy.orphanId(relative);require(store.openHelper.readableDatabase.query("SELECT COUNT(*) FROM recordings WHERE path=?",arrayOf(File(root(context),relative).absolutePath)).use{it.moveToFirst();it.getLong(0)==0L})}
  return AudioRecoveryPreview(row,relative,WavePreservation.inspect(root(context),File(root(context),relative)),generation(context),cn.anran.aiassistant.direct.maintenance.OperationGate.epoch.get())
 }
 /** Caller holds an operation lease; copies are durable before the atomic Room reference update. */
 fun recover(context:Context,preview:AudioRecoveryPreview,mode:String,recordInterruption:Boolean=false):Recording {
  val store=LocalStore.get(context);require(mode in AudioRecoveryPolicy.copyModes&&generation(context)==preview.generation)
  require(!cn.anran.aiassistant.direct.maintenance.ConversationDeletion.deletedAudio(store,preview.generation,preview.relative)){"CONVERSATION_SOURCE_DELETED"}
  val fresh=preview.recording?.let{store.recordings().find(it.id)?:error("RECORDING_MISSING")}
  require(fresh==preview.recording){"RECORDING_CHANGED_SINCE_REVIEW"}
  val source=File(root(context),preview.relative)
  // Re-inspection pins file contents, size and mtime to the reviewed source; a stale dialog cannot repair another image.
  require(WavePreservation.inspect(root(context),source)==preview.image){"SOURCE_CHANGED_SINCE_REVIEW"}
  if(mode=="USER_ORPHAN")store.recoveries().sourceMatch(preview.relative,preview.image.sha256,preview.generation)?.let{old->val record=old.targetRecordingId?.let{store.recordings().find(it)};if(record!=null){preserved(context,old);store.recoveries().resolveDuplicate(preview.relative,preview.image.sha256,preview.generation,old.id,System.currentTimeMillis().coerceAtLeast(0));return record}}
  if(mode=="AUTO_KNOWN")require(fresh!=null&&fresh.endedAt==null&&fresh.samples<=preview.image.samples)
  if(fresh!=null&&mode!="USER_INDEPENDENT"){
   require(referencedEnd(context,fresh.id)<=preview.image.samples){"SAVED_AUDIO_SHORTER_THAN_REFERENCED_RANGE"}
   val original=File(fresh.path)
   if(original.canonicalFile!=source.canonicalFile){
    val selectedHash=WavePreservation.canonicalHash(source,preview.image)
    val proof=store.recoveries().forRecording(fresh.id,preview.generation).firstOrNull{it.targetRecordingId==fresh.id&&target(context,it.id).canonicalFile==original.canonicalFile}?.copySha256
    if(original.exists()){
     val originalImage=runCatching{WavePreservation.inspect(root(context),original)}.getOrNull()
     val matches=originalImage?.let{WavePreservation.canonicalHash(original,it)==selectedHash}?: (proof==selectedHash)
     require(matches){"DIFFERENT_AUDIO_USE_INDEPENDENT_IMPORT"}
    }else if(referencedEnd(context,fresh.id)>0){
     require((fresh.path.endsWith(".part")&&File(fresh.path.removeSuffix(".part")).canonicalFile==source.canonicalFile)||proof==selectedHash){"UNPROVEN_AUDIO_USE_INDEPENDENT_IMPORT"}
    }
   }
  }
  val id=if(mode=="AUTO_KNOWN")UUID.nameUUIDFromBytes("audio-copy:${preview.generation}:$mode:${fresh?.id.orEmpty()}:${preview.relative}:${preview.image.sha256}".toByteArray(Charsets.UTF_8)).toString()else preview.operationId
  BackupManifest.uuid(id)
  val now=System.currentTimeMillis().coerceAtLeast(0)
  val independent=mode=="USER_INDEPENDENT"||(mode=="USER_ORPHAN"&&store.recordings().find(AudioRecoveryPolicy.orphanId(preview.relative))!=null)
  val intended=if(independent)preview.independentId else fresh?.id?:AudioRecoveryPolicy.orphanId(preview.relative)
  val logical=if(independent)intended else fresh?.logicalId?.ifBlank{fresh.id}?:runtimeLogical(context,intended)?:intended
  val ended=if(independent)preview.image.modifiedAt else fresh?.endedAt?:maxOf(fresh?.startedAt?:0,preview.image.modifiedAt)
  val started=if(independent)(ended-preview.image.samples/16).coerceAtLeast(0)else fresh?.startedAt?: (ended-preview.image.samples/16).coerceAtLeast(0)
  val evidence=JSONObject().put("priorSamples",fresh?.samples?:JSONObject.NULL).put("priorEndedAt",fresh?.endedAt?:JSONObject.NULL).put("intendedRecordingId",intended).put("logicalId",logical).put("startedAt",started).put("endedAt",ended)
  if(fresh!=null)evidence.put("priorPathHash",pathHash(fresh.path))
  var receipt=store.recoveries().find(id)?:AudioRecoveryReceipt(id,fresh?.id,null,preview.relative,preview.image.bytes,preview.image.modifiedAt,preview.image.sha256,preview.image.headerHex,preview.image.tailHex,preview.image.samples,null,mode,"PLANNED",preview.generation,if(!independent&&fresh?.endedAt!=null)"KNOWN_RECORD_WALL"else "FILE_MTIME_ESTIMATE",evidence.toString(),reviewedAt=if(mode=="AUTO_KNOWN")null else now,createdAt=now,updatedAt=now).also{AudioRecoveryPolicy.validate(it);store.recoveries().add(it)}
  require(receipt.generation==preview.generation&&receipt.mode==mode&&receipt.state in setOf("PLANNED","COPY_VERIFIED","COMMITTED"))
  if(receipt.state=="COMMITTED"){require(WavePreservation.verifyCopy(target(context,id),preview.image)==receipt.copySha256);return store.recordings().find(receipt.targetRecordingId!!)?:error("COMMITTED_RECORD_MISSING")}
  val planned=JSONObject(receipt.evidence)
  if(fresh!=null)require(BackupManifest.integer(planned,"priorSamples")==fresh.samples&&(if(fresh.endedAt==null)planned.isNull("priorEndedAt")else BackupManifest.integer(planned,"priorEndedAt")==fresh.endedAt)&&BackupManifest.text(planned,"priorPathHash")==pathHash(fresh.path)&&(independent||(BackupManifest.text(planned,"logicalId")==fresh.logicalId.ifBlank{fresh.id}&&BackupManifest.integer(planned,"startedAt")==fresh.startedAt))){"RECORDING_CHANGED_AFTER_PLANNING"}
  val plannedEnded=BackupManifest.integer(planned,"endedAt");val plannedStarted=BackupManifest.integer(planned,"startedAt");val plannedLogical=BackupManifest.uuid(BackupManifest.text(planned,"logicalId"))
  val copied=WavePreservation.copy(root(context),source,preview.image,target(context,id))
  val inheritedTails=if(independent&&fresh!=null&&preview.image.samples>0){
   val tails=store.events().assistantTails(fresh.id,fresh.logicalId.ifBlank{fresh.id},preview.generation)
   val samePcm=tails.isNotEmpty()&&runCatching{
    val original=File(fresh.path)
    when{
     original.canonicalFile==source.canonicalFile->true
     original.isFile->WavePreservation.canonicalHash(original,WavePreservation.inspect(root(context),original))==copied.copySha256
     fresh.path.endsWith(".part")&&File(fresh.path.removeSuffix(".part")).canonicalFile==source.canonicalFile->true
     else->store.recoveries().forRecording(fresh.id,preview.generation).any{
      it.state=="COMMITTED"&&it.targetRecordingId==fresh.id&&it.copySha256==copied.copySha256&&
       target(context,it.id).canonicalFile==original.canonicalFile
     }
    }
   }.getOrDefault(false)
   if(samePcm)tails else emptyList()
  }else emptyList()
  receipt=receipt.copy(state="COPY_VERIFIED",copySha256=copied.copySha256,updatedAt=now);AudioRecoveryPolicy.validate(receipt);store.recoveries().update(receipt)
  var result:Recording?=null
  store.runInTransaction{
   require(generation(context)==receipt.generation)
   if(fresh!=null&&!independent){
    require(store.recordings().find(fresh.id)==fresh&&referencedEnd(context,fresh.id)<=receipt.samples)
    // Legacy standalone enrollment could be interrupted before its recording reason was saved.
    val dedicated=fresh.endReason.startsWith("VOICE_SAMPLE")||store.voices().hasInterruptedEnrollment(fresh.id)
    store.recordings().finish(fresh.id,plannedEnded,copied.file.absolutePath,receipt.samples,
     if(dedicated)"VOICE_SAMPLE_RECOVERED_REVIEW"else "RECOVERED_REVIEW")
   }
   else{
    require(store.recordings().find(intended)==null)
    if(inheritedTails.isNotEmpty())require(store.recordings().find(requireNotNull(fresh).id)==fresh)
    store.recordings().insert(Recording(intended,plannedStarted,plannedEnded,copied.file.absolutePath,receipt.samples,"ORPHAN_RECOVERED_TIME_ESTIMATE",plannedLogical))
    for(tail in inheritedTails){
     val tailId=UUID.randomUUID().toString()
     val inherited=tail.copy(id=tailId,runId=tailId,sequence=1,recordingId=intended,logicalId=plannedLogical,
      samples=requireNotNull(tail.samples).coerceAtMost(receipt.samples),scope="RESTORED_HISTORY")
     CaptureEventPolicy.validate(inherited)
     check(store.events().insert(inherited)!=-1L)
    }
   }
   store.business().invalidateAutomaticTitle(intended)
   cn.anran.aiassistant.direct.project.invalidateProjectSources(store,intended,receipt.generation)
   store.recoveries().update(receipt.copy(state="COMMITTED",targetRecordingId=intended,error=null,updatedAt=System.currentTimeMillis().coerceAtLeast(0)))
   if(fresh!=null&&!independent)store.voices().recoverRecording(fresh.id)
   if(!independent){store.recoveries().resolveDeferred(intended,receipt.generation,System.currentTimeMillis().coerceAtLeast(0));store.recoveries().supersede(intended,receipt.generation,id,System.currentTimeMillis().coerceAtLeast(0))}
   if(receipt.samples>0)store.speech().enqueue(CloudJob("recovery:$intended",intended,"REVIEW_RECOVERY",0,receipt.samples,state="NEEDS_REVIEW",generation=receipt.generation))
   if(mode=="AUTO_KNOWN"){
    val anchored=store.gaps().anchored(intended)
    require(anchored.size<=1000)
    for(gap in anchored){
     val adjusted=GapPolicy.recoveredBoundary(gap,intended,receipt.samples)
     if(adjusted!=gap)store.gaps().put(adjusted)
    }
   }
   if(recordInterruption){
    check(mode=="AUTO_KNOWN")
    val gap=GapPolicy.unknown("PROCESS_INTERRUPTED",receipt.generation,plannedEnded,intended,plannedLogical,receipt.samples,id)
    store.gaps().put(gap)
   }
   result=store.recordings().find(intended)
  }
  cn.anran.aiassistant.direct.summary.SummaryRepository.invalidate(context,intended)
  val recovered=checkNotNull(result)
  if(!recovered.endReason.startsWith("VOICE_SAMPLE"))runCatching{
   cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(context,recovered.logicalId.ifBlank{recovered.id},receipt.generation)
  }
  return recovered
 }
 fun known(context:Context,row:Recording,recordInterruption:Boolean):Recording {
  val direct=File(row.path);val sibling=if(row.path.endsWith(".part"))File(row.path.removeSuffix(".part"))else null
  require(!(direct.exists()&&sibling?.exists()==true)){"AUDIO_SOURCE_COLLISION_REQUIRES_REVIEW"}
  val source=if(direct.isFile)direct else sibling?.takeIf{it.isFile}?:error("AUDIO_SOURCE_MISSING_NEEDS_REVIEW")
  require(AudioInventory.inside(root(context),source))
  val relative=root(context).canonicalFile.toPath().relativize(source.canonicalFile.toPath()).toString().replace('\\','/')
  return recover(context,preview(context,row.id,relative),"AUTO_KNOWN",recordInterruption)
 }
 fun deferred(context:Context,row:Recording)=row.endReason.endsWith("RECOVERY_DEFERRED")&&LocalStore.get(context).recoveries().forRecording(row.id,generation(context)).any{it.mode=="DEFER_RECORDING"&&it.state=="DEFERRED"}
 fun defer(context:Context,id:String){
  val store=LocalStore.get(context);val row=store.recordings().find(id)?:error("RECORDING_MISSING");require(row.endedAt==null)
  val gen=generation(context);val now=System.currentTimeMillis().coerceAtLeast(0);val receiptId=UUID.nameUUIDFromBytes("audio-defer:$gen:$id".toByteArray()).toString()
  val receipt=AudioRecoveryReceipt(receiptId,id,null,null,0,0,"","","",0,null,"DEFER_RECORDING","DEFERRED",gen,"UNCONFIRMED",JSONObject().put("priorSamples",row.samples).put("priorEndedAt",JSONObject.NULL).toString(),reviewedAt=now,createdAt=now,updatedAt=now)
  AudioRecoveryPolicy.validate(receipt);store.runInTransaction{require(store.recordings().find(id)==row&&generation(context)==gen);store.recoveries().add(receipt);store.recoveries().supersede(id,gen,receiptId,now);store.recordings().recoveryDeferred(id);store.business().invalidateAutomaticTitle(id)}
 }
 private fun pathHash(value:String)=WavePreservation.hex(java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
 private fun runtimeLogical(context:Context,id:String):String? {
  // Read-only context; no AtomicFile repair and no unvalidated relationship guessing.
  val file=File(context.filesDir,"capture-runtime/lease.json")
  return runCatching{require(!java.nio.file.Files.isSymbolicLink(file.toPath())&&file.length() in 1..8192);val lease=CaptureJournal.decodeLease(JSONObject(file.readText()));require(lease.generation==generation(context)&&lease.recording==id);lease.logical}.getOrNull()
 }
}
