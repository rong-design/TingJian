package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.content.Intent
import android.net.Uri
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest

data class AudioRecoveryView(val busy:Boolean=false,val message:String="原件保留，恢复只生成核验副本；不自动上传或重建缺失声音",val recordingId:String?=null,val choices:List<String> = emptyList(),val preview:AudioRecoveryPreview?=null,val requiredSamples:Long=0,val backfill:RecoveryBackfillPreview?=null)
data class RecoveryStamp(val generation:Long,val epoch:Long)
data class RecoveryBackfillPreview(
 val receiptId:String,val recordingId:String,val copySha256:String,val stamp:RecoveryStamp,
 val ranges:List<SampleRange>,val reservedCount:Int,
)
object AudioRecoveryCoordinator {
 val state=MutableStateFlow(AudioRecoveryView())
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);private val started=AtomicBoolean()
 private val revision=java.util.concurrent.atomic.AtomicLong()
 fun stamp(context:Context)=RecoveryStamp(AudioRecoveries.generation(context),OperationGate.epoch.get())
 @Synchronized fun forget(){revision.incrementAndGet();state.value=AudioRecoveryView()}
 private suspend fun stop(context:Context){
  withContext(Dispatchers.Main){context.stopService(Intent(context,CaptureService::class.java))}
  withTimeout(15000){while(CaptureStatus.service.get()!=null||CaptureStatus.owner.get()!=null)delay(50)}
  OutputIsolation.broker.cancelAll("AUDIO_RECOVERY");cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.stop();LocalPlayback.stop();DirectSpeech.get(context).disconnect()
  check(OutputIsolation.broker.awaitStopped()&&cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.awaitStopped())
  CaptureStatus.state.value=CaptureView()
  val done=CountDownLatch(1);LocalStore.writes.execute{done.countDown()};check(done.await(10,TimeUnit.SECONDS))
 }
 private fun guard(context:Context){check(!MaintenanceLedger.pending(context)&&CaptureStatus.service.get()==null&&CaptureStatus.owner.get()==null&&OutputIsolation.broker.canCapture()&&CaptureStatus.state.value.mode=="OFF")}
 private fun work(context:Context,expected:RecoveryStamp=stamp(context),block:(Context)->AudioRecoveryView){
  if(!started.compareAndSet(false,true))return
  val app=context.applicationContext;val requestedRevision=revision.get();state.value=state.value.copy(busy=true,message="正在停止采集与输出并核对原件，请保留应用数据")
  scope.launch{try{
   require(stamp(app)==expected&&!OperationGate.busy&&!MaintenanceLedger.pending(app)){"DATA_SPACE_OR_MAINTENANCE_CHANGED"};stop(app)
   val result=OperationGate.exclusive{guard(app);require(stamp(app)==expected){"DATA_SPACE_CHANGED"};block(app)}
   synchronized(this@AudioRecoveryCoordinator){if(revision.get()==requestedRevision&&AudioRecoveries.generation(app)==expected.generation)state.value=result}
  }catch(error:Exception){val code=error.message?.takeIf{it.matches(Regex("[A-Z0-9_]{1,100}"))}?:"LOCAL_REVIEW_NOT_COMPLETED"
   val message=when(code){
    "RECOVERY_ASR_PLAN_CHANGED"->"待补区间已变化，请重新核对后提交。"
    "RECOVERY_VOICE_SAMPLE_REQUIRES_REVIEW"->"声纹专用录音请到人物页审核样本。"
    "CLOUD_ASR_AND_TEMPORARY_UPLOAD_CONSENT_REQUIRED"->"请在我的中开启云转写和临时云存储，再核对待补区间。"
    else->"操作未完成（$code）。原件已保留，可以重新核对或暂缓。"
   }
   synchronized(this@AudioRecoveryCoordinator){if(revision.get()==requestedRevision&&AudioRecoveries.generation(app)==expected.generation)state.value=AudioRecoveryView(message=message)}
  }finally{started.set(false)}}
 }
 fun sources(context:Context,id:String,expected:RecoveryStamp=stamp(context)){work(context,expected){app->val row=LocalStore.get(app).recordings().find(id)?:error("RECORDING_MISSING");AudioRecoveryView(message="请选择明确的原件；同名冲突不自动择大或覆盖",recordingId=id,choices=AudioRecoveries.candidates(app,row))}}
 fun prepare(context:Context,id:String?,relative:String,expected:RecoveryStamp=stamp(context)){work(context,expected){app->val preview=AudioRecoveries.preview(app,id,relative);AudioRecoveryView(message="仅完成原件哈希预检，尚未修复或改引用",recordingId=id,choices=listOf(relative),preview=preview,requiredSamples=id?.let{AudioRecoveries.referencedEnd(app,it)}?:0)}}
 fun confirm(context:Context,preview:AudioRecoveryPreview){work(context,RecoveryStamp(preview.generation,preview.epoch)){app->require(preview.generation==AudioRecoveries.generation(app)&&preview.epoch==OperationGate.epoch.get());val row=AudioRecoveries.recover(app,preview,if(preview.recording==null)"USER_ORPHAN"else "USER_REPAIR");DiagnosticsCoordinator.forget();AudioRecoveryView(message="保全副本与原件重建校验完成，已关联历史 ${row.id.take(8)}；未自动云识别，完整恢复链仍需核对")}}
 fun independent(context:Context,preview:AudioRecoveryPreview){work(context,RecoveryStamp(preview.generation,preview.epoch)){app->require(preview.generation==AudioRecoveries.generation(app)&&preview.epoch==OperationGate.epoch.get());val row=AudioRecoveries.recover(app,preview,"USER_INDEPENDENT");DiagnosticsCoordinator.forget();AudioRecoveryView(message="已另存独立历史 ${row.id.take(8)}，未修改原会话/原文范围；原问题记录仍需核对或明确暂缓，未自动上传")}}
 fun defer(context:Context,id:String,expected:RecoveryStamp=stamp(context)){work(context,expected){app->AudioRecoveries.defer(app,id);DiagnosticsCoordinator.forget();AudioRecoveryView(message="已保留原音、原文与未封口标记并暂缓此记录；这不是恢复成功。完整备份仍会阻止，损坏运行日志需另行隔离")}}
 fun quarantine(context:Context,expected:RecoveryStamp=stamp(context)){work(context,expected){app->RuntimeRecoveryActions.quarantine(app);DiagnosticsCoordinator.forget();AudioRecoveryView(message="运行日志原件已移至本机隔离区，开放Gap改为未知并保存原证据；不移植旧运行权限。未恢复的原音仍需单独核对")}}
 fun cancelAttempt(context:Context,id:String,expected:RecoveryStamp){work(context,expected){app->
  val store=LocalStore.get(app);val row=store.recoveries().find(id)?:error("RECOVERY_RECEIPT_MISSING");require(row.generation==AudioRecoveries.generation(app)&&row.mode in AudioRecoveryPolicy.copyModes&&row.state in setOf("PLANNED","COPY_VERIFIED"))
  row.recordingId?.let{store.recordings().find(it)}?.takeIf{it.endedAt==null}?.let{AudioRecoveries.defer(app,it.id)}
  store.recoveries().find(id)?.let{store.recoveries().update(it.copy(state="RESOLVED",error="CANCELLED_BY_USER_WITH_FILES_RETAINED",updatedAt=System.currentTimeMillis().coerceAtLeast(0)))}
  DiagnosticsCoordinator.forget();AudioRecoveryView(message="仅取消本次自动继续，原件/已存在副本均保留；未封口原记录已明确暂缓，不等于恢复成功。未知残留仍需核对")
 }}
 fun prepareBackfill(context:Context,receiptId:String,expected:RecoveryStamp){work(context,expected){app->
  val preview=buildBackfill(app,receiptId,false)
  val message=if(preview.ranges.isEmpty())"当前没有可以新增的尾段补转写。已有任务可在历史录音中查看。"else"请核对录音尾段和预计上传时长。"
  AudioRecoveryView(message=message,backfill=preview)
 }}
 fun backfill(context:Context,preview:RecoveryBackfillPreview){work(context,preview.stamp){app->
  val store=LocalStore.get(app)
  require(preview.ranges.isNotEmpty()&&buildBackfill(app,preview.receiptId,true)==preview){"RECOVERY_ASR_PLAN_CHANGED"}
  store.runInTransaction{
   require(stamp(app)==preview.stamp)
   val prefs=app.getSharedPreferences("settings",0)
   require(prefs.getBoolean("cloud_asr",false)&&prefs.getBoolean("cloud_storage",false)){"CLOUD_ASR_AND_TEMPORARY_UPLOAD_CONSENT_REQUIRED"}
   for(range in preview.ranges){
    val id=preview.recordingId
    val key="review-asr:${preview.stamp.generation}:$id:${preview.copySha256}:${range.start}:${range.end}"
    store.speech().enqueue(CloudJob(key,id,"BACKFILL_ASR",range.start,range.end,generation=preview.stamp.generation))
   }
  }
  CloudJobs.schedule(app)
  AudioRecoveryView(message="已排入 ${preview.ranges.size} 段待补原音。进度可在历史录音中查看。")
 }}
 private fun buildBackfill(app:Context,receiptId:String,verifyHash:Boolean):RecoveryBackfillPreview{
  val store=LocalStore.get(app);val stamp=stamp(app);val receipt=store.recoveries().find(receiptId)?:error("RECOVERY_RECEIPT_MISSING")
  val copyHash=receipt.copySha256
  require(receipt.state=="COMMITTED"&&receipt.generation==stamp.generation&&copyHash!=null){"RECOVERY_RECEIPT_NOT_CURRENT"}
  val id=receipt.targetRecordingId?:error("RECOVERY_TARGET_MISSING")
  val row=store.recordings().find(id)?:error("RECORDING_MISSING")
  val sourceReason=receipt.recordingId?.let{store.recordings().find(it)?.endReason}
  require(!row.endReason.startsWith("VOICE_SAMPLE")&&sourceReason?.startsWith("VOICE_SAMPLE")!=true){"RECOVERY_VOICE_SAMPLE_REQUIRES_REVIEW"}
  val prefs=app.getSharedPreferences("settings",0)
  require(prefs.getBoolean("cloud_asr",false)&&prefs.getBoolean("cloud_storage",false)){"CLOUD_ASR_AND_TEMPORARY_UPLOAD_CONSENT_REQUIRED"}
  require(row.endedAt!=null&&row.samples>0&&row.samples==receipt.samples){"RECOVERY_ASR_AUDIO_RANGE_CHANGED"}
  val file=java.io.File(row.path)
  require(cn.anran.aiassistant.direct.diagnostics.AudioInventory.inspect(AudioRecoveries.root(app),file).let{it.code=="STRUCTURE_VALID"&&it.samples==row.samples}){"RECOVERY_ASR_AUDIO_RANGE_CHANGED"}
  if(verifyHash)require(WavePreservation.verifyCopy(file,AudioRecoveryPolicy.image(receipt))==copyHash){"SOURCE_NO_LONGER_MATCHES_RECOVERY_RECEIPT"}
  val speech=store.speech()
  val plan=RecoveryBackfillPolicy.remaining(id,stamp.generation,row.samples,speech.settledRecoveryEnd(id)?:0,speech.recoveryJobs(id,stamp.generation))
  return RecoveryBackfillPreview(receiptId,id,copyHash,stamp,plan.ranges,plan.reservedCount)
 }
 fun exportOriginal(context:Context,uri:Uri,id:String,expected:RecoveryStamp){
  if(!started.compareAndSet(false,true))return
  val app=context.applicationContext;val generation=expected.generation;val epoch=expected.epoch;val requestedRevision=revision.get();state.value=state.value.copy(busy=true,message="正在导出保全原件字节，请核对外部文件")
  scope.launch{try{OperationGate.shared{
   check(!MaintenanceLedger.pending(app)&&generation==AudioRecoveries.generation(app)&&epoch==OperationGate.epoch.get())
   val receipt=LocalStore.get(app).recoveries().find(id)?:error("RECOVERY_RECEIPT_MISSING");require(receipt.generation==generation);val image=AudioRecoveryPolicy.image(receipt);val copy=AudioRecoveries.preserved(app,receipt)
   app.contentResolver.openOutputStream(uri,"wt")!!.use{WavePreservation.writeOriginal(copy,image,it)}
   val digest=MessageDigest.getInstance("SHA-256");var count=0L;app.contentResolver.openInputStream(uri)!!.use{input->val b=ByteArray(65536);while(true){val n=input.read(b);if(n<0)break;count+=n;require(count<=image.bytes);digest.update(b,0,n)}}
   require(count==image.bytes&&WavePreservation.hex(digest.digest())==image.sha256&&generation==AudioRecoveries.generation(app)&&epoch==OperationGate.epoch.get());synchronized(this@AudioRecoveryCoordinator){if(revision.get()==requestedRevision)state.value=AudioRecoveryView(message="保全原件已按原始头/PCM/尾字节导出并完整回读核对；外部文件含个人录音，不由本机全清删除")}
  }}catch(_:Exception){synchronized(this@AudioRecoveryCoordinator){if(revision.get()==requestedRevision&&AudioRecoveries.generation(app)==generation)state.value=AudioRecoveryView(message="原件导出未确认完成，外部文件可能不完整；本机原件/副本保留")}}finally{started.set(false)}}
 }
}
