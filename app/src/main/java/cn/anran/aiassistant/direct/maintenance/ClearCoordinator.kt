package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.security.ProviderVault
import cn.anran.aiassistant.direct.strategy.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ClearStatus(val busy:Boolean=false,val pending:Boolean=false,val message:String="尚未执行全量清除",val uiEpoch:Long=0)
object ClearCoordinator {
 val state=MutableStateFlow(ClearStatus())
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val started=java.util.concurrent.atomic.AtomicBoolean(false)
 fun initialize(context:Context){try{if(MaintenanceLedger.clear(context)!=null){OperationGate.startupBarrier.set(true);state.value=state.value.copy(pending=true,message="正在续接已确认的全量清除");if(MaintenanceLedger.restore(context)==null)retry(context)else state.value=state.value.copy(message="存在冲突维护记录，采集保持关闭；请保留应用数据进行诊断")}}catch(_:Exception){OperationGate.startupBarrier.set(true);state.value=state.value.copy(pending=true,message="清除记录不可读取，采集保持关闭；请保留应用数据进行诊断")}}
 @Synchronized fun start(context:Context,cleanupCloud:Boolean,forgetKeys:Boolean){
  if(OperationGate.busy||MaintenanceLedger.pending(context)||RestoreCoordinator.state.value.let{it.busy||it.review!=null}||BackupCoordinator.state.value.busy||!started.compareAndSet(false,true))return
  val app=context.applicationContext;state.value=state.value.copy(busy=true,message="正在停止采集并保存最少云清理记录")
  scope.launch{try{stopCapture(app);drain();OperationGate.exclusive(beforeWait={quiesce(app)}){
   check(CaptureStatus.state.value.mode=="OFF"&&CaptureStatus.owner.get()==null&&!MaintenanceLedger.pending(app));check(PrivateReminderAudio.awaitStopped()&&OutputIsolation.broker.awaitStopped())
   val settings=app.getSharedPreferences("settings",0);val privatePrefs=app.getSharedPreferences("maintenance_private",0)
   val origin=privatePrefs.getString("installation_namespace",null)?:UUID.randomUUID().toString().also{check(privatePrefs.edit().putString("installation_namespace",it).commit())}
   val plan=ClearPolicy.plan(origin,settings.getLong("generation",0),MaintenanceLedger.lineage(app),MaintenanceLedger.fences(app))
   val id=UUID.randomUUID().toString();val now=System.currentTimeMillis();val references=ClearReferences.collect(app,id)
   // Preserve and validate all minimal references before any business deletion.
   if(cleanupCloud)CleanupLedger.authorize(app,references,now)else MaintenanceLedger.addRefs(app,references)
   val store=LocalStore.get(app);val priorRetention=MaintenanceLedger.read(app,"last-clear.json")?.let{JSONObject(it).optBoolean("providerRetentionUnverified",false)}?:false
   val retention=priorRetention||store.openHelper.readableDatabase.query("SELECT (SELECT COUNT(*) FROM analysis_runs)+(SELECT COUNT(*) FROM logical_summary_requests WHERE submittedAt IS NOT NULL)").use{it.moveToFirst();it.getLong(0)>0}
   val journal=JSONObject().put("id",id).put("previous",plan.previous).put("generation",plan.generation).put("fences",BackupManifest.mapJson(plan.fences)).put("forgetKeys",forgetKeys).put("cleanupCloud",cleanupCloud).put("createdAt",now).put("namespace",UUID.randomUUID().toString()).put("strategyRevision",Math.addExact(StrategyRepository.get(app).revisions.value,1)).put("providerRetentionUnverified",retention)
   MaintenanceLedger.clear(app,journal);OperationGate.startupBarrier.set(true);state.value=state.value.copy(pending=true);resumeHeld(app,journal)
  };complete(app)}catch(_:Exception){val pending=runCatching{MaintenanceLedger.clear(app)!=null}.getOrDefault(true);OperationGate.startupBarrier.set(pending);state.value=state.value.copy(busy=false,pending=pending,message=if(pending)"清除尚未收尾，采集保持关闭；检查空间后按同一记录重试"else "清除未完成，请核对维护状态和存储；已确认的云清理记录如已保存仍会保留")}finally{started.set(false)}}
 }
 @Synchronized fun retry(context:Context){if(!started.compareAndSet(false,true))return;val app=context.applicationContext;state.value=state.value.copy(busy=true,pending=true,message="正在续接全量清除")
  scope.launch{try{stopCapture(app);OperationGate.exclusive(beforeWait={quiesce(app)}){check(MaintenanceLedger.restore(app)==null);check(PrivateReminderAudio.awaitStopped()&&OutputIsolation.broker.awaitStopped());resumeHeld(app,MaintenanceLedger.clear(app)?:error("CLEAR_JOURNAL_MISSING"))};complete(app)}catch(_:Exception){OperationGate.startupBarrier.set(true);state.value=state.value.copy(busy=false,pending=true,message="清除收尾未完成；请检查可用空间，不要清除应用系统数据以免丢失云清理账本")}finally{started.set(false)}}
 }
 private fun resumeHeld(context:Context,journal:JSONObject){
  cn.anran.aiassistant.direct.identity.StreamAnonymousEvidence.clear()
  check(OperationGate.owner);require(BackupManifest.keys(journal)==setOf("id","previous","generation","fences","forgetKeys","cleanupCloud","createdAt","namespace","strategyRevision","providerRetentionUnverified"))
  BackupManifest.uuid(journal.getString("id"));BackupManifest.uuid(journal.getString("namespace"));val previous=BackupManifest.integer(journal,"previous");val target=BackupManifest.integer(journal,"generation");BackupManifest.integer(journal,"createdAt",1);val strategyRevision=BackupManifest.integer(journal,"strategyRevision",1)
  for(key in listOf("forgetKeys","cleanupCloud","providerRetentionUnverified"))require(journal.get(key) is Boolean)
  val settings=context.getSharedPreferences("settings",0);require(ClearPolicy.mayResume(settings.getLong("generation",0),previous,target));CleanupLedger.tasks(context)
  // Fences first: an interrupted clear must never reopen an older backup/upload generation.
  MaintenanceLedger.mergeFences(context,BackupManifest.longMap(journal.getJSONObject("fences")))
  cn.anran.aiassistant.direct.phonesync.PhoneSync.reset(context)
  check(settings.edit().clear().putLong("generation",target).putLong("diagnostic_since",System.currentTimeMillis()).putLong("context_revision",strategyRevision).putString("installation_namespace",journal.getString("namespace")).commit());OperationGate.epoch.incrementAndGet()
  cn.anran.aiassistant.direct.platform.BirthdayNotifications.cancelForMaintenance(context)
  cn.anran.aiassistant.direct.platform.BirthdayCalendarSync.suspendForMaintenance(context)
  cn.anran.aiassistant.direct.platform.TaskCalendarSync.suspendForMaintenance(context)
  state.value=state.value.copy(message="正在清除本机业务、原音、用户策略和缓存；最少清理账本保留")
  cn.anran.aiassistant.direct.identity.RegisteredVoiceTemplates.clear(LocalStore.get(context))
  cn.anran.aiassistant.direct.identity.LiveEnrollmentClips.clear(LocalStore.get(context))
  LocalStore.get(context).clearAllTables()
  cn.anran.aiassistant.direct.strategy.VocabularySources.selectNext(-1L,emptySet())
  cn.anran.aiassistant.direct.sheets.SheetsAccess(context).forget()
  for(name in listOf("audio","audio-import-publish","strategy-snapshots","restore-stage","capture-runtime","runtime-quarantine"))MaintenanceFiles.removeChild(context.filesDir,File(context.filesDir,name))
  context.cacheDir.listFiles().orEmpty().forEach{MaintenanceFiles.removeChild(context.cacheDir,it)}
  context.externalCacheDir?.let{base->base.listFiles().orEmpty().forEach{MaintenanceFiles.removeChild(base,it)}}
  StrategyRepository.get(context).clearForMaintenance(strategyRevision)
  if(journal.getBoolean("forgetKeys")){
   ProviderVault(context).clear()
  }
  val receipt=context.getSharedPreferences("maintenance_private",0);val origin=receipt.getString("installation_namespace",null)?:error("INSTALLATION_ORIGIN_MISSING");check(receipt.edit().clear().putString("installation_namespace",origin).commit())
  check(RestoreData.empty(context));LocalStore.get(context).maintenance().put(LocalMeta("last_clear_id",journal.getString("id")))
  MaintenanceLedger.finishClear(context,journal);OperationGate.startupBarrier.set(false)
 }
 private fun complete(context:Context){state.value=ClearStatus(message="本机业务清除完成；云清理独立显示，供应商保留记录/分组与物理擦除未确认；外部备份未删除",uiEpoch=state.value.uiEpoch+1);CleanupJobs.schedule(context)}
 private suspend fun stopCapture(context:Context){
  if(CaptureStatus.state.value.mode!="OFF")withContext(Dispatchers.Main){CaptureService.command(context,"STOP")}
  withTimeout(15000){while(CaptureStatus.state.value.mode!="OFF")delay(50)}
 }
 private fun drain(){val done=CountDownLatch(1);LocalStore.writes.execute{done.countDown()};check(done.await(10,TimeUnit.SECONDS))}
 private fun quiesce(context:Context){cn.anran.aiassistant.direct.export.ConversationExportSave.cancelForMaintenance();cn.anran.aiassistant.direct.domain.PersonContextRepository.forget();cn.anran.aiassistant.direct.capture.CaptureEventHealth.forget();cn.anran.aiassistant.direct.capture.ReminderMediaControls.forget();cn.anran.aiassistant.direct.capture.AudioDeviceState.get(context).forget();cn.anran.aiassistant.direct.capture.AudioRecoveryCoordinator.forget();cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator.forget();OutputIsolation.broker.cancelAll("MAINTENANCE");DirectSpeech.get(context).disconnect(resetMeasurement=true);StrategyAnalysis.get(context).stop();PrivateReminderAudio.stop();LocalPlayback.stop();context.getSystemService(android.os.Vibrator::class.java).cancel();CloudNetwork.cancelAll();cn.anran.aiassistant.direct.sheets.SheetsNetwork.cancel()}
}
