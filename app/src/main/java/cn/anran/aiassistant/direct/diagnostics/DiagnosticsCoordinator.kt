package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.identity.WholeConversationSpeakers

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import cn.anran.aiassistant.direct.BuildConfig
import cn.anran.aiassistant.direct.sheets.*
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class DiagnosticSnapshot(val generation:Long,val epoch:Long,val revision:Long,val createdAt:Long,val audio:AudioAudit,
 val aliasSalt:String,val json:String,val airtableVisibility:Long,val voiceConversation:String?,val archive:DiagnosticArchive?=null) {
 val exportBytes:Long get()=archive?.size ?: json.toByteArray().size.toLong()
}
data class DiagnosticView(val busy:Boolean=false,val message:String="尚未检查；检查不联网、不修复或删除原音",val snapshot:DiagnosticSnapshot?=null)
object DiagnosticsCoordinator {
 val state=MutableStateFlow(DiagnosticView())
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val started=AtomicBoolean()
 private val revision=java.util.concurrent.atomic.AtomicLong()
 @Synchronized fun forget(){revision.incrementAndGet();state.value.snapshot?.archive?.discard();state.value=DiagnosticView()}
 fun current(context:Context,snapshot:DiagnosticSnapshot)=snapshot.revision==revision.get()&&
  snapshot.generation==context.getSharedPreferences("settings",0).getLong("generation",0)&&
  snapshot.epoch==OperationGate.epoch.get()&&snapshot.airtableVisibility==LibraryAccess.visibility.value
 fun scan(context:Context,includeAudio:Boolean=true,voiceConversation:String?=null){
  if(!started.compareAndSet(false,true))return
  val app=context.applicationContext
  val requestRevision=synchronized(this) {
   val next=revision.incrementAndGet()
   state.value.snapshot?.archive?.discard()
   state.value=DiagnosticView(busy=true,message="正在本机整理脱敏诊断，不会启动云请求")
   next
  }
  scope.launch{try{
   val snapshot=if(includeAudio)OperationGate.shared{
    check(!MaintenanceLedger.pending(app)&&CaptureStatus.state.value.mode=="OFF"&&CaptureStatus.owner.get()==null&&OutputIsolation.broker.canCapture());buildSnapshot(app,true,requestRevision,voiceConversation)
   }else OperationGate.shared{check(!MaintenanceLedger.pending(app));buildSnapshot(app,false,requestRevision,null)}
   synchronized(this@DiagnosticsCoordinator){if(current(app,snapshot)){
    state.value=DiagnosticView(false,if(includeAudio)"只读检查完成；结构可读不等于录音完整，未修复或删除原音"else "当前流快照已生成，未检查原音或运行日志；可预览导出",snapshot)
   }else{
    snapshot.archive?.discard()
    if(revision.get()==requestRevision)state.value=DiagnosticView(message="授权或数据空间已变化，请重新检查")
   }}
  }catch(_:Exception){synchronized(this@DiagnosticsCoordinator){
   if(revision.get()==requestRevision)state.value=DiagnosticView(message="检查未完成，请确认采集已停止、维护已结束且存储空间充足后重试。原数据保留")
  }}
   finally{started.set(false)}
  }
 }
 private fun buildSnapshot(app:Context,includeAudio:Boolean,requestRevision:Long,voiceConversation:String?):DiagnosticSnapshot {
    val visibility=LibraryAccess.visibility.value
    val store=LocalStore.get(app);val database=store.openHelper.readableDatabase
    val audit=if(includeAudio){val refs=mutableListOf<AudioReference>()
     val prefix=cn.anran.aiassistant.direct.maintenance.AudioRetention.key(AudioRecoveries.generation(app),"")
     database.query("""SELECT r.id,r.path,r.samples,r.endedAt FROM recordings r
       WHERE NOT EXISTS (SELECT 1 FROM local_meta m WHERE m.id=?||r.id AND m.value=?)
       ORDER BY r.startedAt DESC,r.id LIMIT 5001""",arrayOf(prefix,cn.anran.aiassistant.direct.maintenance.AudioRetention.CLEARED)).use{c->
       while(c.moveToNext())refs+=AudioReference(c.getString(0),c.getString(1),c.getLong(2),!c.isNull(3))}
     val retained=mutableMapOf<String,MutableSet<Long>>();var recoveryCount=0
     database.query("SELECT id,sourceRelative,sourceBytes,samples,mode,copySha256 FROM audio_recoveries WHERE generation=? LIMIT 5001",arrayOf(AudioRecoveries.generation(app))).use{c->while(c.moveToNext()){
      recoveryCount++;if(c.getString(4) !in cn.anran.aiassistant.direct.capture.AudioRecoveryPolicy.copyModes||c.isNull(5))continue
      if(!c.isNull(1))retained.getOrPut(c.getString(1)){mutableSetOf()}.add(c.getLong(2))
      retained.getOrPut("recovered/${c.getString(0)}.wav"){mutableSetOf()}.add(44+c.getLong(3)*2)
     }}
     AudioInventory.scan(File(app.filesDir,"audio"),refs,refs.size<=AudioInventory.LIMIT&&recoveryCount<=5000,retained)

    }else AudioAudit(emptyList(),0,0,true,false)
    val generation=app.getSharedPreferences("settings",0).getLong("generation",0);val epoch=OperationGate.epoch.get()
    val queues=JSONObject()
    for(table in listOf("cloud_jobs","analysis_runs","voice_samples","voice_suggestions","logical_summary_jobs")){
     val grouped=mutableMapOf<String,Long>()
     database.query("SELECT state,COUNT(*) FROM $table GROUP BY state").use{c->while(c.moveToNext()){val key=DiagnosticPolicy.stateBucket(c.getString(0));grouped[key]=(grouped[key]?:0)+c.getLong(1)}}
     queues.put(table,JSONObject(grouped))
    }
    val runtime=if(includeAudio)RuntimeJournalReview.inspect(File(app.filesDir,"capture-runtime"),generation){store.recordings().find(it)!=null}else JSONObject().put("lease","NOT_INSPECTED_LIVE").put("gap_files",0).put("invalid_gaps",0).put("dangling_gap_anchors",0).put("incomplete",true)
    val salt=UUID.randomUUID().toString()
    val now=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
    val voice=runCatching{VoiceDiagnostics.snapshot(app,store,generation,salt,includeAudio,voiceConversation)}
     .getOrElse{JSONObject().put("scope","UNAVAILABLE")}
    val summary=if(includeAudio&&voiceConversation!=null)
     runCatching{SelectedSummaryDiagnostics.snapshot(store,voiceConversation,generation)}
      .getOrElse{SelectedSummaryDiagnostics.scope("UNAVAILABLE")}
    else SelectedSummaryDiagnostics.scope("NOT_SELECTED")
    val reminderDelivery=if(includeAudio&&voiceConversation!=null)
     runCatching{SelectedReminderDiagnostics.snapshot(store,voiceConversation,generation)}
      .getOrElse{SelectedReminderDiagnostics.scope("UNAVAILABLE")}
    else SelectedReminderDiagnostics.scope("NOT_SELECTED")
    val speakerMerge=if(includeAudio&&voiceConversation!=null)
     runCatching{WholeConversationSpeakers.diagnostic(store,voiceConversation,generation)}.getOrNull()
    else null
    val metricsStamp=LibraryAnalysisMetrics.Scope(epoch,visibility)
    val report=JSONObject().put("format","aiassistant-direct-diagnostic").put("version",19).put("diagnostic_scope",when{!includeAudio->"LIVE";voiceConversation!=null->"SESSION";else->"ALL"}).put("app_version",BuildConfig.VERSION_NAME).put("created_at",now)
     .put("scope","READ_ONLY_SNAPSHOT_NOT_ACOUSTIC_OR_FUNCTIONAL_ACCEPTANCE").put("capture_mode",DiagnosticPolicy.captureMode(CaptureStatus.state.value.mode)).put("audio",DiagnosticPolicy.audio(audit,salt)).put("runtime_journal",runtime)
     .put("queues",queues).put("connection",DiagnosticPolicy.connection(DirectSpeech.get(app).measurement.value,elapsed,generation)).put("stream",DirectSpeech.get(app).diagnostic(elapsed))
     .put("voice_identity",voice)
     .put("process",ProcessDiagnostics.snapshot(app))
     .put("conversation_deletion",ConversationDeletion.diagnosticCode())
     .put("file_queue",runCatching{FileQueueDiagnostics.snapshot(app,store,generation)}.getOrElse{JSONObject().put("unavailable",true)})
     .put("audio_import",runCatching{AudioImportWork.diagnostics(app,generation)}.getOrDefault("UNAVAILABLE"))
     .put("asr_vocabulary",cn.anran.aiassistant.direct.cloud.HintDiagnostics.snapshot(generation))
     .put("airtable_analysis",LibraryAnalysisMetrics.recent.snapshot(metricsStamp,salt))
     .put("selected_summary",summary)
     .put("selected_title", if(includeAudio && voiceConversation!=null) {
      val state=store.maintenance().value("topic-attempt:"+voiceConversation)?.substringBefore(':')
      state?.takeIf{it in setOf("SENT","COMPLETE","FAILED","STALE")}?:"NO_STATUS"
     } else "NOT_SELECTED")
     .put("selected_reminder_delivery",reminderDelivery)
     .put("selected_speaker_merge",speakerMerge ?: JSONObject.NULL)
    fun valid()=revision.get()==requestRevision&&epoch==OperationGate.epoch.get()&&!OperationGate.busy&&
     visibility==LibraryAccess.visibility.value&&CaptureStatus.state.value.mode=="OFF"&&CaptureStatus.owner.get()==null
    val archive=if(includeAudio&&voiceConversation==null){
     DiagnosticArchive.create(app.cacheDir,report,::valid){emit->
      val db=AppDatabaseLogs.write(store,generation,salt,emit)
      val ops=OperationalLogs.write(app,store,generation,salt,emit)
      val work=BackgroundLog.collect(app)
      val sheets=SheetDiagnostics.snapshot(app,store,generation,salt,null,work,emit)
      report.put("google_sheets",sheets)
      val background=work.write(app,emit)
      val incomplete=listOf(db,ops,background,sheets).any{it.optBoolean("unavailable")} ||
       report.getJSONObject("file_queue").optBoolean("unavailable") || report.optString("audio_import")=="UNAVAILABLE" ||
       voice.optString("scope")=="UNAVAILABLE"
      JSONObject().put("database",db).put("operations",ops).put("background",background)
       .put("retention","LOCAL_RETAINED_ONLY").put("unavailable",incomplete)
       .put("truncated",sheets.optBoolean("truncated"))
     }
    }else{
     if(includeAudio)report.put("google_sheets",SheetDiagnostics.snapshot(app,store,generation,salt,voiceConversation,BackgroundLog.collect(app,voiceConversation)){_,_->})
     null
    }
    return DiagnosticSnapshot(generation,epoch,requestRevision,now,audit,salt,archive?.summary ?: report.toString(2),
     metricsStamp.visibility,voiceConversation,archive).also{check(archive!=null||it.exportBytes<=2*1024*1024)}
 }
 fun export(context:Context,uri:Uri,snapshot:DiagnosticSnapshot){
  if(!started.compareAndSet(false,true))return
  val app=context.applicationContext;state.value=state.value.copy(busy=true,message="正在保存你已预览的脱敏诊断；不会上传")
  scope.launch{try{OperationGate.shared{
   fun valid()=state.value.snapshot===snapshot&&current(app,snapshot)&&!OperationGate.busy
   check(valid()&&!MaintenanceLedger.pending(app))
   val archive=snapshot.archive
   if(archive!=null){
    app.contentResolver.openOutputStream(uri,"wt")!!.use{archive.copyTo(it,::valid)}
    app.contentResolver.openInputStream(uri)!!.use{archive.verify(it,::valid)}
   }else{
   val bytes=snapshot.json.toByteArray(Charsets.UTF_8);check(bytes.size<=2*1024*1024)
   app.contentResolver.openOutputStream(uri,"wt")!!.use{output->
    DiagnosticPolicy.writeCurrent(output,bytes){current(app,snapshot)}
   }
   val digest=MessageDigest.getInstance("SHA-256");var count=0
   app.contentResolver.openInputStream(uri)!!.use{input->val buffer=ByteArray(4096);while(true){val n=input.read(buffer);if(n<0)break;count+=n;require(count<=bytes.size);digest.update(buffer,0,n)}}
   check(count==bytes.size&&digest.digest().contentEquals(MessageDigest.getInstance("SHA-256").digest(bytes)))
   }
   check(valid());state.value=state.value.copy(busy=false,message="脱敏诊断已保存并完整回读；仅你选择的位置，不含原音/原文/Key")
  }}catch(_:Exception){state.value=state.value.copy(busy=false,message="诊断未确认保存完成；外部文件可能不完整，请重新选择位置")}
   finally{started.set(false)}
  }
 }
}
