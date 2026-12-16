package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.CloudUsageBudget
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class RestoreStatus(val busy:Boolean=false,val pending:Boolean=false,val review:RestorePrepared?=null,val message:String="尚未导入备份",val uiEpoch:Long=0)
object RestoreCoordinator {
 val state=MutableStateFlow(RestoreStatus())
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val cancelRequested=java.util.concurrent.atomic.AtomicBoolean(false)
 @Volatile private var currentInput:java.io.InputStream?=null
 private val started=java.util.concurrent.atomic.AtomicBoolean(false)
 fun initialize(context:Context){
  if(runCatching{MaintenanceLedger.clear(context)!=null}.getOrDefault(true))return
  try{if(MaintenanceLedger.restore(context)!=null){OperationGate.startupBarrier.set(true);state.value=state.value.copy(pending=true,message="正在续接已确认的恢复");retry(context)}else if(!started.get()&&state.value.review==null){val orphans=File(context.filesDir,"restore-stage").listFiles().orEmpty().toList();scope.launch{orphans.forEach{folder->if(runCatching{BackupManifest.uuid(folder.name)}.isSuccess)removeStage(context,folder)}}}}catch(_:Exception){OperationGate.startupBarrier.set(true);state.value=state.value.copy(pending=true,message="恢复记录不可读取，采集保持关闭，请保留现有数据并重试")}
 }
 @Synchronized fun start(context:Context,uri:Uri,password:CharArray){
  if(OperationGate.busy||ClearCoordinator.state.value.let{it.busy||it.pending}||state.value.pending||state.value.review!=null||BackupCoordinator.state.value.busy||!started.compareAndSet(false,true)){password.fill('\u0000');return}
  cancelRequested.set(false);val owned=password.copyOf();password.fill('\u0000');state.value=state.value.copy(busy=true,message="正在校验导入文件，尚未改动业务数据")
  scope.launch{var folder:File?=null;var ready=false
   try{
    require(CaptureStatus.state.value.mode=="OFF");drain()
    OperationGate.exclusive(beforeWait={stop(context)}){
     requireEmpty(context);folder=File(context.filesDir,"restore-stage/"+UUID.randomUUID()).apply{check(mkdirs())};val directory=folder!!;val archive=File(directory,"incoming.aidbackup")
     context.contentResolver.openInputStream(uri)!!.use{input->currentInput=input;java.io.FileOutputStream(archive).use{output->val buffer=ByteArray(65536);var total=0L;while(true){check(!cancelRequested.get());val n=input.read(buffer);if(n<0)break;total+=n;require(total<=BackupPolicy.MAX_TOTAL+64L*1024*1024&&context.filesDir.usableSpace>32L*1024*1024);output.write(buffer,0,n)};output.fd.sync()}}
     val repo=StrategyRepository.get(context);val raw=BackupArchive.manifest(archive,owned);val payload=BackupManifest.parse(raw,RestoreData.names(context),repo.contentVersion);checkFences(context,payload)
     require(context.filesDir.usableSpace>BackupPolicy.restoreWorkspace(payload.entries))
     File(directory,"manifest.json").writeBytes(raw)
     BackupArchive.verify(archive,owned,payload.entries,directory){done,total->check(!cancelRequested.get());state.value=state.value.copy(message="正在隔离解密并核对 $done / $total 项")}
     val currentGeneration=context.getSharedPreferences("settings",0).getLong("generation",0);require(currentGeneration>=0);val generation=Math.addExact(currentGeneration,1);state.value=state.value.copy(message="正在预检表字段、原音和数据引用")
     val prepared=RestoreData.prepare(context,directory,payload,generation,System.currentTimeMillis()){cancelRequested.get()};
     for(file in directory.walkTopDown().filter{it.isFile}){check(!cancelRequested.get());java.io.FileOutputStream(file,true).use{it.fd.sync()}}
     check(!cancelRequested.get())
     ready=true;state.value=state.value.copy(busy=false,review=prepared,message="预检通过，确认后才提交；原备份文件不修改")
    }
   }catch(_:Exception){state.value=state.value.copy(busy=false,message="预检未通过：请核对口令、备份版本、完整性、空数据空间和存储；未导入业务数据")}
   finally{currentInput=null;owned.fill('\u0000');if(!ready)folder?.let{removeStage(context,it)};started.set(false)}
  }
 }
 fun cancelPrepare(){if(state.value.pending||!state.value.busy)return;cancelRequested.set(true);state.value=state.value.copy(message="正在取消预检，等待文件提供者结束读取");val input=currentInput;scope.launch{runCatching{input?.close()}}}
 @Synchronized fun cancelReview(context:Context){if(started.get())return;val review=state.value.review?:return;removeStage(context,review.folder);state.value=state.value.copy(review=null,message="已取消预检结果；原备份和本机原数据保留")}
 @Synchronized fun confirm(context:Context){val review=state.value.review?:return;if(!started.compareAndSet(false,true))return;state.value=state.value.copy(busy=true,message="正在提交已确认恢复")
  scope.launch{try{OperationGate.exclusive(beforeWait={stop(context)}){
   requireEmpty(context);require(context.getSharedPreferences("settings",0).getLong("generation",0)==review.generation-1);checkFences(context,review.payload)
   require(BackupArchive.hash(File(review.folder,BackupPolicy.MANIFEST))==review.manifestHash)
   requireClipWorkspace(context,review.payload)
   val stagedRefs=CloudReferencePolicy.merge(MaintenanceLedger.refs(context),JSONArray(File(review.folder,"external-refs.json").readText()));require(stagedRefs.toString().toByteArray().size<=16*1024*1024)
   val journal=JSONObject().put("id",review.folder.name).put("backupId",review.payload.id).put("generation",review.generation).put("now",review.now).put("dataHash",review.dataHash).put("strategyHash",BackupArchive.hash(File(review.folder,"restore-strategy.json"))).put("refsHash",BackupArchive.hash(File(review.folder,"external-refs.json"))).put("newObjectNamespace",UUID.randomUUID().toString())
   journal.put("manifestHash",review.manifestHash)
   MaintenanceLedger.restore(context,journal);OperationGate.startupBarrier.set(true);state.value=state.value.copy(pending=true,review=null);resumeHeld(context,journal)
  };completeUi()}catch(_:Exception){val pending=runCatching{MaintenanceLedger.restore(context)!=null}.getOrDefault(true);OperationGate.startupBarrier.set(pending);state.value=state.value.copy(busy=false,pending=pending,review=if(pending)null else review,message="恢复尚未完成；请检查空间和数据状态后重试，未自动覆盖原业务")}finally{started.set(false)}}
 }
 @Synchronized fun retry(context:Context){if(!started.compareAndSet(false,true))return;state.value=state.value.copy(busy=true,pending=true,message="正在核对恢复提交记录")
  scope.launch{try{OperationGate.exclusive(beforeWait={stop(context)}){val journal=MaintenanceLedger.restore(context)?:error("RESTORE_JOURNAL_MISSING");resumeHeld(context,journal)};completeUi()}catch(_:Exception){OperationGate.startupBarrier.set(true);state.value=state.value.copy(busy=false,pending=true,message="恢复收尾未完成，采集保持关闭；请检查可用空间并重试，不要移除原备份")}finally{started.set(false)}}
 }
 private fun resumeHeld(context:Context,journal:JSONObject){
  cn.anran.aiassistant.direct.identity.StreamAnonymousEvidence.clear()
  require(OperationGate.owner);val id=BackupManifest.uuid(journal.getString("id"));val folder=File(context.filesDir,"restore-stage/$id");require(folder.isDirectory&&!Files.isSymbolicLink(folder.toPath()))
  val manifest=File(folder,BackupPolicy.MANIFEST)
  if(journal.has("manifestHash"))require(BackupArchive.hash(manifest)==journal.getString("manifestHash"))
  val payload=BackupManifest.parse(manifest.readBytes(),RestoreData.names(context),StrategyRepository.get(context).contentVersion);require(payload.id==journal.getString("backupId"));checkFences(context,payload)
  // Legacy journals were created before intentional audio omissions could pass preflight.
  if(!journal.has("manifestHash"))require(payload.entries.none{it.name==BackupPolicy.PRESET_INDEX}&&payload.entries.count{it.name.startsWith("audio/")}.toLong()==payload.counts.getValue("recordings"))
  require(BackupArchive.hash(File(folder,"staged.sqlite"))==journal.getString("dataHash")&&BackupArchive.hash(File(folder,"restore-strategy.json"))==journal.getString("strategyHash")&&BackupArchive.hash(File(folder,"external-refs.json"))==journal.getString("refsHash"))
  val generation=journal.getLong("generation");val settings=context.getSharedPreferences("settings",0);require(settings.getLong("generation",0) in (generation-1)..generation)
  val store=LocalStore.get(context);val committed=store.maintenance().value("restore_committed_id")==id;require(RestoreCommitPolicy.allowed(settings.getLong("generation",0),generation,committed,RestoreData.empty(context)))
  if(!committed)requireClipWorkspace(context,payload)
  state.value=state.value.copy(busy=true,pending=true,message="正在安装已核对原音；中断后按同一提交续接")
  cn.anran.aiassistant.direct.phonesync.PhoneSync.reset(context)
  val edit=settings.edit().putLong("generation",generation).putLong("diagnostic_since",System.currentTimeMillis()).remove("diagnostic_last_exception").putString("installation_namespace",journal.getString("newObjectNamespace")).putString("summary_namespace",journal.getString("newObjectNamespace")).remove("audio_input_key").remove("audio_output_key").remove("audio_output_confirmed").remove("identity_person_ids").remove("identity_excluded_person_ids").remove("voice_stream_rejected_config").putBoolean("tos_scope_acknowledged",false)
  edit.remove("audio_output_default").remove("audio_output_default_headset").remove("audio_output_remembered").remove("audio_input_priorities").remove(cn.anran.aiassistant.direct.capture.SystemAudioMix.PREFERENCE)
  edit.remove("audio_retention_days").remove("audio_retention_generation")
  edit.remove(CloudUsageBudget.AUDIO_LIMIT).remove(CloudUsageBudget.TEXT_LIMIT)
   .remove(CloudUsageBudget.AUDIO_NOTICED_DAY).remove(CloudUsageBudget.TEXT_NOTICED_DAY)
  edit.putString(cn.anran.aiassistant.direct.capture.LocalWakeAccess.SETTING,cn.anran.aiassistant.direct.capture.LocalWakeAccess.OFF)
  edit.remove(cn.anran.aiassistant.direct.capture.LocalWakeAccess.STANDBY_REVISION)
   .remove(cn.anran.aiassistant.direct.capture.LocalWakeAccess.TEXT_SETTING)
   .remove(cn.anran.aiassistant.direct.capture.LocalWakeAccess.SEARCH_SETTING)
   .remove(cn.anran.aiassistant.direct.capture.LocalWakeAccess.HISTORY_SETTING)
  cn.anran.aiassistant.direct.platform.BirthdayNotifications.removeSettings(edit)
  for(key in RestorePolicy.disabledSettings)edit.putBoolean(key,false)
  settings.all.keys.filter{it.startsWith("vocab:")}.forEach{edit.remove(it)}
  cn.anran.aiassistant.direct.strategy.VocabularySources.selectNext(-1L,emptySet())
  val preferences=RestoreData.validatePreferences(File(folder,"preferences.json"));if(preferences.has("analysis_live"))edit.putBoolean("analysis_live",preferences.getBoolean("analysis_live"));for(key in listOf("pre_roll_seconds","analysis_max_requests","summary_max_requests"))if(preferences.has(key))edit.putInt(key,preferences.getInt(key));for(key in listOf("silence_ms","analysis_interval_ms"))if(preferences.has(key))edit.putLong(key,preferences.getLong(key));check(edit.commit());OperationGate.epoch.incrementAndGet()
  runCatching{AudioRetention.schedule(context)}
  cn.anran.aiassistant.direct.identity.RegisteredVoiceTemplates.clear(store)
  cn.anran.aiassistant.direct.identity.LiveEnrollmentClips.clear(store)
  cn.anran.aiassistant.direct.sheets.SheetsAccess(context).forget()
  cn.anran.aiassistant.direct.platform.BirthdayNotifications.cancelForMaintenance(context)
  cn.anran.aiassistant.direct.platform.BirthdayCalendarSync.suspendForMaintenance(context)
  cn.anran.aiassistant.direct.platform.TaskCalendarSync.suspendForMaintenance(context)
  installFiles(context,folder,payload)
  if(!committed)store.runInTransaction{check(RestoreData.empty(context));RestoreData.commitRows(context,folder,payload.counts.keys);store.maintenance().put(LocalMeta("restore_committed_id",id))}
  val repo=StrategyRepository.get(context);val configuration=File(folder,"restore-strategy.json").readText();repo.validateRestoreConfiguration(configuration)
  if(JsonCanonical.configuration(JSONObject(repo.json()))!=JsonCanonical.configuration(JSONObject(configuration)))repo.restoreConfiguration(configuration)
  check(settings.edit().putLong("context_revision",repo.revisions.value).commit())
  MaintenanceLedger.mergeFences(context,payload.fences);MaintenanceLedger.mergeLineage(context,RestorePolicy.mergeFences(payload.lineage,mapOf(payload.origin to payload.generation)));MaintenanceLedger.addRefs(context,JSONArray(File(folder,"external-refs.json").readText()))
  store.maintenance().put(LocalMeta("last_restore",JSONObject().put("backupId",payload.id).put("origin",payload.origin).put("generation",generation).put("completedAt",System.currentTimeMillis()).toString()))
  cn.anran.aiassistant.direct.identity.CloudTestSeed.markRestored(context)
  MaintenanceLedger.clearRestore(context);check(MaintenanceLedger.restore(context)==null);OperationGate.startupBarrier.set(false)
  removeStage(context,folder)
 }
 private fun completeUi(){state.value=RestoreStatus(message="恢复提交完成；云处理关闭，声纹需重新授权审核，旧任务和提醒未自动重放",uiEpoch=state.value.uiEpoch+1)}
 private fun requireClipWorkspace(context:Context,payload:BackupPayload){
  if(payload.entries.any{it.name==BackupPolicy.PRESET_INDEX})
   require(context.filesDir.usableSpace>BackupPolicy.restoreWorkspace(payload.entries,prepared=true))
 }
 private fun installFiles(context:Context,folder:File,payload:BackupPayload){
  for((prefix,directory) in listOf("audio/" to "audio","preserved/" to "audio/recovered","snapshots/" to "strategy-snapshots")){
   val entries=payload.entries.filter{it.name.startsWith(prefix)}
   val target=File(context.filesDir,directory)
   RestoreDirectories.prepare(target,prefix,entries.map{it.name.removePrefix(prefix)},payload.entries.any{it.name.startsWith("preserved/")})
   for(entry in entries){val destination=File(target,entry.name.removePrefix(prefix));if(destination.exists()){require(destination.isFile&&!Files.isSymbolicLink(destination.toPath())&&destination.length()==entry.size&&BackupArchive.hash(destination)==entry.sha256);continue}
    val source=BackupPolicy.child(folder,entry.name);require(source.isFile&&!Files.isSymbolicLink(source.toPath())&&source.length()==entry.size&&BackupArchive.hash(source)==entry.sha256)
    check(source.renameTo(destination)){"RESTORE_FILE_INSTALL_FAILED"};require(BackupArchive.hash(destination)==entry.sha256)
   }
  }
 }
 private fun checkFences(context:Context,payload:BackupPayload){val merged=RestorePolicy.mergeFences(MaintenanceLedger.fences(context),payload.fences);require(!RestorePolicy.blocked(payload.origin,payload.generation,merged)){"BACKUP_BEFORE_DELETION_FENCE"};RestorePolicy.mergeFences(MaintenanceLedger.lineage(context),RestorePolicy.mergeFences(payload.lineage,mapOf(payload.origin to payload.generation)))}
 private fun requireEmpty(context:Context){
  require(CaptureStatus.state.value.mode=="OFF"&&CaptureStatus.owner.get()==null&&OutputIsolation.broker.awaitStopped()&&RestoreData.empty(context))
  val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  require(LocalStore.get(context).maintenance().value("audio-import:confirmed")==null)
  require(AudioImportBatch.list(context,generation).none{batch->batch.files.any{it.status.pending}})
  for(name in listOf("audio","strategy-snapshots","audio-import-publish")){
   val folder=File(context.filesDir,name)
   require(!Files.isSymbolicLink(folder.toPath())&&(!folder.exists()||folder.listFiles()?.isEmpty()==true))
  }
 }
 private fun stop(context:Context){cn.anran.aiassistant.direct.export.ConversationExportSave.cancelForMaintenance();cn.anran.aiassistant.direct.domain.PersonContextRepository.forget();cn.anran.aiassistant.direct.capture.CaptureEventHealth.forget();cn.anran.aiassistant.direct.capture.ReminderMediaControls.forget();cn.anran.aiassistant.direct.capture.AudioDeviceState.get(context).forget();cn.anran.aiassistant.direct.capture.AudioRecoveryCoordinator.forget();cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator.forget();OutputIsolation.broker.cancelAll("MAINTENANCE");cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.stop();DirectSpeech.get(context).disconnect(resetMeasurement=true);StrategyAnalysis.get(context).stop();CloudNetwork.cancelAll();cn.anran.aiassistant.direct.sheets.SheetsNetwork.cancel();LocalPlayback.stop()}
 private fun drain(){val done=CountDownLatch(1);LocalStore.writes.execute{done.countDown()};check(done.await(10,TimeUnit.SECONDS))}
 private fun removeStage(context:Context,folder:File){runCatching{val base=File(context.filesDir,"restore-stage").canonicalFile;check(folder.canonicalFile.parentFile==base&&BackupManifest.uuid(folder.name)==folder.name);Files.walk(folder.toPath()).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}}}
}
