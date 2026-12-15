package cn.anran.aiassistant.direct.cloud

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.diagnostics.StreamObservationPolicy
import cn.anran.aiassistant.direct.diagnostics.StreamWriteObservation
import cn.anran.aiassistant.direct.diagnostics.VoiceDiagnostics
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ProviderVault
import cn.anran.aiassistant.direct.strategy.LocalReminders
import cn.anran.aiassistant.direct.identity.SessionParticipants
import cn.anran.aiassistant.direct.identity.LiveSampleSession
import cn.anran.aiassistant.direct.identity.IdentityPolicy
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.VoiceReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.selects.select
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One native provider socket per stream epoch; audio disk writes never await networking. */
class DirectSpeech private constructor(private val context:Context){
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE)
 private val store=LocalStore.get(context)
 private val vault=ProviderVault(context)
 private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).connectTimeout(12,TimeUnit.SECONDS).readTimeout(0,TimeUnit.SECONDS).writeTimeout(10,TimeUnit.SECONDS).pingInterval(20,TimeUnit.SECONDS).build()
 val state=MutableStateFlow(SpeechStatus())
 val measurement=MutableStateFlow<cn.anran.aiassistant.direct.diagnostics.ConnectionMeasure?>(null)
 private val localWriteWarning="本机字幕暂未保存，原音已保留"
 private data class Frame(val start:Long,val bytes:ByteArray,val queuedAt:Long=SystemClock.elapsedRealtime())
 private class Run(val participants:Set<String>,val recording:String,val origin:Long,val generation:Long,val maintenanceEpoch:Long,val voicePermit:Long?,val recordingIndexed:Deferred<Boolean>,val opening:StreamOpening,
  val logical:String,val confirmedInput:ConfirmedStreamInput){
  var frozen:cn.anran.aiassistant.direct.strategy.VocabularySnapshot?=null
  var hints=AsrHints.NONE
  @Volatile var withoutHints=false
  var route=HintDiagnostics.Route.REALTIME
  fun hintStage(stage:HintDiagnostics.Stage)=HintDiagnostics.record(generation,route,stage,frozen,hints,SystemClock.elapsedRealtime()-created)
  val id=UUID.randomUUID().toString();val frames=Channel<Frame>(StreamOpening.FRAME_CAPACITY);val queueSamples=AtomicLong()
  @Volatile var queueWindowMs=opening.connectingWindowMs
  val submittedSamples=AtomicLong()
  val createEventId=DoubaoRealtime.eventId()
  val closeEventId=DoubaoRealtime.eventId()
  val rejected=Channel<HintRejection>(Channel.BUFFERED)
  val namedProgress=DoubaoNamedStream.Progress()
  val ready=CompletableDeferred<Unit>();val ended=CompletableDeferred<Unit>()
  val created=SystemClock.elapsedRealtime()
  @Volatile var lastDequeueWait:Long?=null
  @Volatile var lastDequeueAt:Long?=null
  @Volatile var lastSendAt:Long?=null
  @Volatile var lastResponseAt:Long?=null
  @Volatile var lastWrite:StreamWriteObservation?=null
  @Volatile var lastUiAt:Long?=null
  @Volatile var lastResultAt:Long?=null
  @Volatile var lastResultAudioLag:Long?=null
  @Volatile var socket:WebSocket?=null
  @Volatile var failed=false
  @Volatile var finishing=false
  @Volatile var providerComplete=false
  @Volatile var settlementStalled=false
  @Volatile var stalledRanges:List<SampleRange> = emptyList()
  @Volatile var initialized=false
  @Volatile var anonymousFallback=false
  var rejectedReason=""
  var finalSent=false
  @Volatile var producedEnd=origin
  @Volatile var roster:List<VoiceReference> = emptyList()
  val bounds=mutableMapOf<String,DoubaoRealtime.Bounds>()
  val finishedItems=mutableSetOf<String>()
  val openDrafts=mutableSetOf<String>() // Owned by LocalStore.writes.
  val commits=RealtimeCommitLedger()
  val tailEvidence=RecentSpeechEvidence()

 }
 private val runs=java.util.concurrent.ConcurrentHashMap<String,Run>()
 private val pendingTranscripts=java.util.concurrent.ConcurrentHashMap<String,Run>()
 private data class OfflineRange(val job:CloudJob,val epoch:Long)
 private val pendingOffline=java.util.concurrent.ConcurrentHashMap<String,OfflineRange>()
 @Volatile private var active:Run?=null
 private var desired:String?=null
 private var confirmedInput=ConfirmedStreamInput()
 private var logicalId:String?=null
 private var pendingParticipants=false
 private var quietSamples=0L
 @Synchronized internal fun participantsChanged(logical:String?){
  if(desired!=null&&logical==logicalId){
   pendingParticipants=true
   quietSamples=0
   state.value=state.value.copy(label="识别人员已更新，等待下一次停顿生效")
  }
 }
 /** Do not break an utterance or open a stream here. Reuse the manual roster's quiet cut. */
 @Synchronized internal fun participantReady(session:LiveSampleSession,person:String,samples:Set<String>){
  val run=active?:return
  if(desired==null||generation!=session.generation||logicalId!=session.logical||!session.current(context)||
   run.failed||run.finishing||!valid(run)||voiceScope.changing||!prefs.getBoolean("cloud_voice",false)||
   !prefs.getBoolean("cloud_asr",false))return
  val selected=SessionParticipants.selected(context,SessionParticipants.extras(context,session.logical))
  if(needsParticipantRefresh(person,selected,samples,run.roster,pendingParticipants))participantsChanged(session.logical)
 }
 private var generation=0L
 private val reconnect=SpeechReconnectPolicy()
 private var fallbackReason=""
 private var namesUnavailable=false
 private val voiceScope=VoiceStreamScope()
 private var gapStart:Long?=null
 private var gapEnd=0L
 private fun currentGeneration()=prefs.getLong("generation",0)
 private fun valid(run:Run)=currentGeneration()==run.generation&&OperationGate.epoch.get()==run.maintenanceEpoch
 internal fun pendingTranscriptRecordings(includeStalled:Boolean=true):Set<String>{
  val pending=mutableSetOf<String>()
  for(gap in pendingOffline.values)if(valid(gap))pending+=gap.job.recordingId
  for(run in pendingTranscripts.values){
   if(!valid(run))pendingTranscripts.remove(run.id,run)
   else if(includeStalled||!run.settlementStalled)pending+=run.recording
  }
  return pending
 }
 private fun valid(gap:OfflineRange)=currentGeneration()==gap.job.generation&&OperationGate.epoch.get()==gap.epoch
 private fun recoveryRanges(run:Run):List<SampleRange>{
  val input=SampleRange(run.origin,run.producedEnd)
  val observed=run.tailEvidence.ranges()
  return if(run.failed)run.commits.interruptedStream(input,observed)else run.commits.unfinishedTail(input,observed)
 }
 internal fun unfinishedTails(recording:String):Map<String,List<SampleRange>> = buildMap{
  for(run in pendingTranscripts.values){
   if(run.recording!=recording||!valid(run)||run.producedEnd<=run.origin)continue
   val ranges=if(run.settlementStalled)run.stalledRanges else recoveryRanges(run)
   if(ranges.isNotEmpty())put(run.id,ranges)
  }
  for(gap in pendingOffline.values){
   val job=gap.job
   if(!valid(gap))pendingOffline.remove(job.id,gap)
   else if(job.recordingId==recording)put(job.id,listOf(SampleRange(job.startSample,job.endSample)))
  }
 }

 internal fun releaseJournaledTails(recording:String){
  for(run in pendingTranscripts.values){
   if(run.recording==recording&&run.settlementStalled)pendingTranscripts.remove(run.id,run)
  }
  for(gap in pendingOffline.values)if(gap.job.recordingId==recording)pendingOffline.remove(gap.job.id,gap)
 }

 internal fun stalledTails(recording:String):Map<String,List<SampleRange>> = pendingTranscripts.values
  .filter{it.recording==recording&&valid(it)&&it.settlementStalled&&it.stalledRanges.isNotEmpty()}
  .associate{it.id to it.stalledRanges}

 internal fun stalledRecordings():Set<String> = pendingTranscripts.values
  .filter{valid(it)&&it.settlementStalled&&it.stalledRanges.isNotEmpty()}
  .mapTo(mutableSetOf()){it.recording}

 internal fun releaseRecoveredStreams(recording:String,streams:Set<String>){
  for(id in streams)pendingTranscripts[id]?.takeIf{it.recording==recording&&it.settlementStalled}
   ?.let{pendingTranscripts.remove(id,it)}
 }

 private fun rememberSealedTail(run:Run,ranges:List<SampleRange>):Boolean=runCatching{
  store.runInTransaction<Boolean>{
   if(!valid(run)||store.recordings().find(run.recording)?.endedAt==null)return@runInTransaction false
   cn.anran.aiassistant.direct.summary.SummarySourceJournal.rememberFailedTail(store,run.recording,run.generation,run.id,ranges)
   true
  }
 }.getOrDefault(false)

 private fun settleRun(run:Run,settled:Boolean){
  if(settled||!valid(run)){
   pendingTranscripts.remove(run.id,run)
   // Sealing can race the last provider result. Notify only after the transcript
   // barrier is gone and never dispatch a worker for each live turn or draft.
   if(settled&&valid(run))runCatching{
    store.recordings().find(run.recording)?.takeIf{it.endedAt!=null&&!it.endReason.startsWith("VOICE_SAMPLE")}?.let{
     cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(context,it.logicalId.ifBlank{it.id},run.generation)
    }
   }
   return
  }
  run.stalledRanges=recoveryRanges(run)
  run.settlementStalled=true
  val recorded=run.stalledRanges.isEmpty()||rememberSealedTail(run,run.stalledRanges)
  if(recorded)
   pendingTranscripts.remove(run.id,run)
  runCatching{TranscriptTailRecovery.schedule(context,run.recording,run.generation,preserveLocalEvidence=!recorded)}
 }

 private var recordingIndexed:Deferred<Boolean>?=null
 internal val consent = StreamConsent()

 /** Serialize the cut with packet dispatch. Preferences notify other components outside
  * this monitor, since capture takes its own lock before calling start/offer. */
 fun setCloudRecognition(enabled:Boolean){
  synchronized(this){
   consent.beginChange()
   disconnect()
  }
  try{
   WakeQuestionDispatch.app.configurationChange { Unit }
   prefs.edit().putBoolean("cloud_asr",enabled).apply()
  }finally{synchronized(this){consent.endChange()}}
 }

 @Synchronized fun start(recording:String,offset:Long,indexed:Deferred<Boolean>,logical:String=recording,
  prefixSamples:Int=0,capturedUnder:Any?=consent.epoch){
  finish();reconnect.reset();namesUnavailable=false
  logicalId=logical;SessionParticipants.begin(context,logical);pendingParticipants=false;quietSamples=0
  if(!consent.allows(capturedUnder,prefs.getBoolean("cloud_asr",false))){state.value=SpeechStatus("本地录音 · 云识别未启用");return}
  desired=recording;generation=currentGeneration();recordingIndexed=indexed
  confirmedInput=ConfirmedStreamInput()
  if(voiceScope.changing)state.value=SpeechStatus("声纹授权正在更新 · 本机继续")else create(recording,offset,prefixSamples)
 }
 @Synchronized fun defaultNetworkValidated(){
  if(desired!=null&&generation==currentGeneration())reconnect.networkValidated()
 }
 internal fun wakeSourceEpoch(recording:String,frameStart:Long):String?=active?.takeIf{
  it.recording==recording&&it.origin<=frameStart&&it.producedEnd>=frameStart&&!it.failed&&valid(it)
 }?.id
 @Synchronized private fun create(recording:String,offset:Long,prefixSamples:Int=0){
  val permit=voiceScope.permit(prefs.getBoolean("cloud_voice",false))
  flushGap();val run=Run(SessionParticipants.selected(context,SessionParticipants.extras(context,logicalId)),recording,offset,generation,OperationGate.epoch.get(),permit,checkNotNull(recordingIndexed),StreamOpening(prefixSamples),checkNotNull(logicalId),confirmedInput)
  run.anonymousFallback=permit!=null&&namesUnavailable;run.rejectedReason=if(run.anonymousFallback)fallbackReason else ""
  pendingTranscripts[run.id]=run
  active=run;runs[run.id]=run
  state.value=SpeechStatus("正在连接语音云",run.id)
  scope.launch{connect(run)}
 }
 @Synchronized internal fun offer(pcm:ShortArray,count:Int,start:Long,isSpeech:Boolean,confirmationLag:Long?=null){
  val recording=desired?:return
  if(!prefs.getBoolean("cloud_asr",false)||currentGeneration()!=generation){disconnect();return}
  if(pendingParticipants&&!voiceScope.changing){
   quietSamples=if(isSpeech)0 else quietSamples+count
   if(active==null||quietSamples>=4800){
    active?.let(::sealStream);active=null;namesUnavailable=false;pendingParticipants=false;quietSamples=0
   }
  }
  if(active==null){
   if(voiceScope.changing||!reconnect.canRetry(SystemClock.elapsedRealtime())){if(gapStart==null)gapStart=start;gapEnd=start+count;return}
   create(recording,start)
  }
  val run=active?:return
  if(run.failed)return
  // Capture has already appended this entire range to the local WAV.
  run.producedEnd=start+count
  if(isSpeech)run.tailEvidence.voice(SampleRange(start,run.producedEnd))
  StreamOpening.encode(pcm,count,start,confirmationLag){position,bytes,confirmed->
   val samples=bytes.size/2L
   if(confirmed)run.tailEvidence.voice(SampleRange(position,position+samples))
   if(run.queueSamples.addAndGet(samples)>run.queueWindowMs*16||!run.frames.trySend(Frame(position,bytes)).isSuccess){
    run.queueSamples.addAndGet(-samples)
    fail(run,"实时队列积压，旧音频待补处理",true)
    return
   }
  }
 }
 @Synchronized fun finish(){
  flushGap();desired=null;recordingIndexed=null;val run=active;active=null
  if(run!=null){sealStream(run);state.value=state.value.withStreamState(run.id,"正在收取终稿")}
 }
 private fun sealStream(run:Run){
  run.finishing=true;run.frames.close()
  scope.launch{delay(run.opening.closeTimeoutMs);synchronized(this@DirectSpeech){if(runs[run.id]===run&&!run.providerComplete&&!run.failed){
   stopRun(run,"FINAL_WAIT_ENDED")
   if(valid(run))state.value=state.value.withStreamState(run.id,"对话已结束 · 未确认尾部待核对")
  }}}
 }
 @Synchronized fun refreshVoice(){
  if(voiceScope.changing)return
  namesUnavailable=false
  val run=active?:return;sealStream(run);active=null
  desired?.let{create(it,run.producedEnd)}
 }
 // Removing a private preset is local-only. Never cancel an unrelated active stream or file request.
 internal fun removeIdlePreset(mutation:()->Unit):Boolean {
  synchronized(this){
   if(desired!=null || voiceScope.changing || runs.values.any{!it.failed && !it.providerComplete} ||
       !FileVoiceScope.shared.beginIfIdle())return false
   voiceScope.beginChange()
  }
  try{
   mutation()
   return true
  }finally{
   synchronized(this){voiceScope.endChange()}
   FileVoiceScope.shared.endChange()
  }
 }
 /** Close old voice transports before applying a restrictive preference or database change. */
 fun <T> changeVoiceScope(mutation:()->T):T {
  FileVoiceScope.shared.beginChange()
  try{
   cn.anran.aiassistant.direct.identity.StreamAnonymousEvidence.clear()
   synchronized(this){
    voiceScope.beginChange()
    namesUnavailable=false
    for(run in runs.values){
     if(voiceScope.allows(run.voicePermit))continue
     if(active===run){
      active=null
      if(gapStart==null){gapStart=run.producedEnd;gapEnd=run.producedEnd}
      state.value=SpeechStatus("声纹授权正在更新 · 本机继续")
     }
     stopRun(run,"VOICE_SCOPE_CHANGED")
    }
   }
   try{return mutation()}finally{synchronized(this){voiceScope.endChange()}}
  }finally{
   FileVoiceScope.shared.endChange()
   // Permission changes and pending work are durable. Startup also wakes the worker.
   runCatching{CloudJobs.schedule(context)}
  }
 }
 @Synchronized fun retryVoice(){
  if(voiceScope.changing||desired==null||!prefs.getBoolean("cloud_asr",false))return
  if(active==null)reconnect.reset()
  refreshVoice()
 }
 @Synchronized fun disconnect(resetMeasurement:Boolean=false){
  if(resetMeasurement)measurement.value=null
  finish()
  runs.values.forEach{stopRun(it,"STREAM_DISCONNECTED")}
  runs.clear();state.value=SpeechStatus(label="云识别已停止")
 }
 @Synchronized private fun flushGap(){
  val start=gapStart;val recording=desired
  if(start!=null&&recording!=null&&gapEnd>start)enqueueOffline(recording,start,gapEnd)
  gapStart=null;gapEnd=0
 }
 private fun enqueueOffline(recording:String,start:Long,end:Long){
  val job=CloudJob("offline:$recording:$start",recording,"BACKFILL_ASR",start,end,generation=generation)
  val gap=OfflineRange(job,OperationGate.epoch.get())
  pendingOffline[job.id]=gap
  LocalStore.writes.execute{
   if(!valid(gap)){pendingOffline.remove(job.id,gap);return@execute}
   val saved=runCatching{store.runInTransaction<Boolean>{
    if(!valid(gap)||!recordingAvailable(recording,job.generation))return@runInTransaction false
    store.speech().enqueue(job)
    true
   }}
   if(saved.isSuccess){
    pendingOffline.remove(job.id,gap)
    if(saved.getOrNull()==true)runCatching{CloudJobs.schedule(context)}
   }
  }
 }
 private fun markMissing(run:Run){
  LocalStore.writes.execute{
   var settled=false
   try{
    if(!valid(run)||run.providerComplete)return@execute
    runCatching{hideOpenDrafts(run)}
    val ranges=recoveryRanges(run)
    rememberSealedTail(run,ranges)
    val registered=registerAudioRecovery(run){covered->ranges.flatMap{Coverage.missing(it,covered)}}
    settled=registered!=null
    if(registered==null)synchronized(this){
     if(state.value.epoch==run.id&&valid(run)){
      val current=state.value
      val warning="本机补转写登记未完成，原音已保留"
      state.value=current.copy(error=current.error?.let{"$it。$warning"}?:warning)
     }
    }
   }finally{settleRun(run,settled)}
  }
 }
 private fun stopRun(run:Run,reason:String){
  if(run.failed||run.providerComplete)return
  run.failed=true
  run.frames.cancel();run.socket?.cancel()
  run.ready.completeExceptionally(IllegalStateException(reason))
  run.ended.completeExceptionally(IllegalStateException(reason))
  markMissing(run)
 }
 @Synchronized private fun fail(run:Run,message:String,retry:Boolean){
  if(run.failed||run.providerComplete)return
  stopRun(run,"STREAM_FAILED")
  val wasActive=active===run
  if(wasActive){active=null;reconnect.failed(SystemClock.elapsedRealtime(),retry);if(gapStart==null){gapStart=run.producedEnd;gapEnd=run.producedEnd}}
  if(state.value.epoch==run.id){
   val exhausted=wasActive&&retry&&reconnect.exhausted
   val label=when{exhausted->"语音连接多次失败 · 本机继续";retry->"语音连接中断 · 本机继续";else->"语音配置或服务拒绝"}
   state.value=state.value.withStreamState(run.id,label,error=if(exhausted)"$message。等待网络恢复，或结束后重新开始对话。"else message)
  }
 }
 @Synchronized private fun sendPacket(run:Run,socket:WebSocket,last:Boolean=false,audioSamples:Int=0,enqueue:()->Boolean):Boolean {
  if(!prefs.getBoolean("cloud_asr",false)||run.socket!==socket||run.failed||!valid(run)||!voiceScope.allows(run.voicePermit))return false
  check(enqueue())
  if(audioSamples>0){
   run.submittedSamples.addAndGet(audioSamples.toLong())
   run.lastSendAt=SystemClock.elapsedRealtime()
  }
  if(last)run.finalSent=true
  return true
 }
 private suspend fun connect(run:Run){
  try{
   val indexed=select<Boolean>{
    run.recordingIndexed.onAwait{it}
    run.ended.onAwait{false}
   }
   if(!indexed){
    fail(run,"本机录音索引未确认，语音云未连接",false)
    return
   }
   if(run.failed||!valid(run))return
   val cfg=vault.read();val key=cfg.optString("speech_api_key")
   if(key.isBlank()){fail(run,"语音配置尚未就绪。请在我的—模型与分项授权中完成导入，看到成功提示后重新开始对话。",false);return}
   if(run.failed||!valid(run))return
   val request=Request.Builder().url(DoubaoRealtime.url).header("X-Api-Key",key).build()
   if(run.voicePermit!=null&&!run.anonymousFallback)run.roster=VoiceIdentity.roster(context,cfg,participants=run.participants)
   run.frozen=VocabularyDispatch.realtime(context,run.logical,run.generation,run.participants)
   var named=run.roster.isNotEmpty()
   var socket:WebSocket?=null
   withTimeout(15000){
    // No audio is drained until an initialization succeeds. Each optional feature can
    // be removed at most once, and a vocabulary rejection never removes the roster.
    while(true){
     val transport=if(named)request.newBuilder().url(DoubaoNamedStream.url)
      .header("X-Api-Resource-Id","volc.seedasr.sauc.duration")
      .header("X-Api-Request-Id",if(run.withoutHints)UUID.randomUUID().toString() else run.id).build() else request
     socket=openTransport(run,transport,named)
     if(socket==null)return@withTimeout
     val rejected=select<HintRejection>{
      run.ready.onAwait{HintRejection.NONE}
      run.rejected.onReceive{it}
     }
     when(rejected){
      HintRejection.NONE->break
      HintRejection.ROSTER->{named=false;run.roster=emptyList()}
      HintRejection.VOCABULARY->check(run.withoutHints)
     }
    }
   }
   val streamingSocket=socket?:return
   var sequence=2
   val packets=StreamPackets(run.origin)
   var nextAudioAt=SystemClock.elapsedRealtime()
   suspend fun send(pcm:ByteArray?):Boolean{
    if(pcm==null)return true
    delay((nextAudioAt-SystemClock.elapsedRealtime()).coerceAtLeast(0))
    check(streamingSocket.queueSize()<=160000)
    val sentAt=SystemClock.elapsedRealtime()
    if(!sendPacket(run,streamingSocket,audioSamples=pcm.size/2){
     if(named)streamingSocket.send(SpeechProtocol.audio(pcm,sequence++).toByteString())
     else streamingSocket.send(DoubaoRealtime.audio(pcm))
    })return false
    // Keep the sample clock through small scheduling delays and avoid rushing a long backlog.
    nextAudioAt=StreamOpening.nextPacketAt(nextAudioAt,sentAt,pcm.size)
    val submitted=run.submittedSamples.get()
    if(submitted%16000<pcm.size/2)usage(run,"STREAMING_ESTIMATE")
    return true
   }
   for(frame in run.frames){
    run.queueSamples.addAndGet(-frame.bytes.size/2L)
    if(run.failed||!valid(run))return
    val dequeued=SystemClock.elapsedRealtime();run.lastDequeueWait=dequeued-frame.queuedAt;run.lastDequeueAt=dequeued
    check(dequeued-frame.queuedAt<=run.queueWindowMs)
    if(!send(packets.append(frame.start,frame.bytes)))return
   }
   if(run.failed||!valid(run)||!voiceScope.allows(run.voicePermit))return
   if(!send(packets.finish())||!sendPacket(run,streamingSocket,last=true){
    if(named)streamingSocket.send(SpeechProtocol.audio(byteArrayOf(),sequence,true).toByteString())
    else streamingSocket.send(DoubaoRealtime.event("session.close",run.closeEventId).toString())
   })return
   withTimeout(8000){run.ended.await()};streamingSocket.close(1000,"")
  }catch(error:Exception){if(!run.failed)fail(run,
   if(error is TimeoutCancellationException&&!run.initialized)"语音云初始化超时，本机继续录音" else "语音链路未完成，缺口待补处理",true)}
  finally {
   usage(run,if(run.providerComplete)"COMPLETED_ESTIMATE"else "UNKNOWN_DELIVERY_ESTIMATE")
   run.frames.cancel();if(!run.providerComplete)run.socket?.cancel()
   synchronized(this){
    if(valid(run)&&!run.failed&&!run.providerComplete)stopRun(run,"STREAM_ENDED_BEFORE_LOCAL_SETTLEMENT")
    if(!valid(run))pendingTranscripts.remove(run.id,run)
    runs.remove(run.id)
    if(active===run){
     active=null
     val status=state.value
     state.value=status.withStreamState(run.id,status.label,status.error)
    }
   }
  }
 }
 @Synchronized private fun openTransport(run:Run,request:Request,named:Boolean):WebSocket? {
   if(!prefs.getBoolean("cloud_asr",false)||run.failed||!valid(run)||!voiceScope.allows(run.voicePermit))return null
   val dialStarted=SystemClock.elapsedRealtime()
   val socket=client.newWebSocket(request,object:WebSocketListener(){
    override fun onOpen(webSocket:WebSocket,response:Response){
     try {

      val grant=if(run.withoutHints) VocabularyDispatch.none else VocabularyDispatch.approve(context,run.frozen)
      val stillSelected=grant.hints.empty ||
       SessionParticipants.selected(context,SessionParticipants.extras(context,run.logical))==run.participants
      if(!sendPacket(run,webSocket){
       run.route=if(named)HintDiagnostics.Route.NAMED else HintDiagnostics.Route.REALTIME
       VocabularyDispatch.send(if(stillSelected)grant else VocabularyDispatch.none){hints->
        run.hints=hints
        run.hintStage(HintDiagnostics.Stage.PREPARED)
        val sent=if(named)webSocket.send(DoubaoNamedStream.initial(run.roster.map{it.providerId}.distinct(),hints).toByteString())
         else webSocket.send(DoubaoRealtime.create(run.createEventId,hints))
        if(sent)run.hintStage(HintDiagnostics.Stage.SENT)
        sent
       }
      })return
      val openedWall=System.currentTimeMillis()
      val openedElapsed=SystemClock.elapsedRealtime()
      synchronized(this@DirectSpeech){
       if(state.value.epoch!=run.id||run.socket!==webSocket||run.initialized||run.failed||!valid(run))return
       val measured=cn.anran.aiassistant.direct.diagnostics.ConnectionMeasure(openedElapsed-dialStarted,openedWall,openedElapsed,run.generation)
       measurement.value=measured
       state.value=SpeechStatus(if(run.finishing)"正在收取终稿" else "正在等待语音云初始化",run.id,openedWall,measured.durationMs)
      }
     }catch(_:Exception){synchronized(this@DirectSpeech){if(run.socket===webSocket)fail(run,"语音初始化发送失败，本机继续录音",true)}}
    }

    override fun onMessage(webSocket:WebSocket,text:String){
     try {
      synchronized(this@DirectSpeech){
       if(run.socket!==webSocket||run.failed||run.providerComplete||!valid(run)||!voiceScope.allows(run.voicePermit))return
       check(!named)
       val event=JSONObject(text)
       run.lastResponseAt=SystemClock.elapsedRealtime()
       when(event.getString("type")){
        "session.created"->initializeFromResponse(run)
        "input_audio_buffer.speech_started","input_audio_buffer.speech_stopped"->{
         val item=DoubaoRealtime.item(event)
         val previous=run.bounds[item]?:DoubaoRealtime.Bounds()
         run.bounds[item]=if(event.has("audio_start_ms"))previous.copy(startMs=event.getDouble("audio_start_ms"))
          else previous.copy(endMs=event.getDouble("audio_end_ms"))
        }
        DoubaoRealtime.partial,DoubaoRealtime.completed->{
         check(run.initialized)
         val sent=run.submittedSamples.get().coerceAtMost(run.producedEnd-run.origin)
         acceptEvent(run,event,SampleRange(run.origin,run.origin+sent))
        }
        "session.closed"->completeProvider(run)
        "session.failed","error"->{
         val error=event.optJSONObject("error")
         if(HintRejection.realtime(error,run.createEventId)&&retryWithoutHints(run,webSocket))return
         val isServer=error?.optString("type")=="server_error"
         val code=error?.optString("code")?.takeIf{it.matches(Regex("[a-zA-Z0-9_-]{1,64}"))}
         val upstream=error?.optString("event_id")
         val stage=when {
          upstream==run.createEventId||!run.initialized->"创建会话"
          upstream==run.closeEventId->"会话收尾"
          !run.finalSent||upstream?.startsWith("evt_")==true->"上传音频"
          else->"结束前的请求"
         }
         val detail=listOfNotNull(stage,code,DoubaoRealtime.rejectedField(error)).joinToString(" · ","（","）")
         val transient=isServer||(event.optString("type")=="error"&&run.initialized&&stage=="上传音频")
         fail(run,if(isServer)"语音服务暂不可用"+detail else "语音服务拒绝请求"+detail,transient)
        }
       }
      }
     }catch(_:Exception){synchronized(this@DirectSpeech){if(run.socket===webSocket)fail(run,"语音响应格式异常，原音已保留",false)}}
    }

    override fun onMessage(webSocket:WebSocket,bytes:ByteString){
     synchronized(this@DirectSpeech){
      if(run.socket!==webSocket||run.failed||run.providerComplete||!valid(run)||!voiceScope.allows(run.voicePermit))return
      try {
       check(named)
       run.lastResponseAt=SystemClock.elapsedRealtime()
       val response=SpeechProtocol.parse(bytes.toByteArray())
       val payload=if(response.providerCode==null)JSONObject(String(response.json,Charsets.UTF_8)) else JSONObject()
       val code=SpeechProtocol.failureCode(response,payload)
       if(code!=null){
        if(code==45000001L&&!run.initialized){
         val field=if(response.providerCode!=null)response.rejection else HintRejection.parse(payload.toString())
         if(field==HintRejection.VOCABULARY&&retryWithoutHints(run,webSocket))return
         if(field==HintRejection.ROSTER&&run.roster.isNotEmpty()){
          retryWithoutNames(run,webSocket,"实名名单初始化被拒（$code）")
          return
         }
        }
        val decision=SpeechFailurePolicy.provider(code,!run.initialized,run.roster.isNotEmpty(),hasHints=!run.hints.empty||run.withoutHints)
        if(decision.recovery==SpeechRecovery.TRY_ANONYMOUS)retryWithoutNames(run,webSocket,"实名名单初始化被拒（$code）")
        else fail(run,decision.message,decision.recovery==SpeechRecovery.RETRY)
        return
       }
       if(!response.last)initializeFromResponse(run)
       val sent=SampleRange(run.origin,run.origin+run.submittedSamples.get())
       DoubaoNamedStream.rows(payload,run.recording,run.id,sent,response.last&&run.finalSent,run.namedProgress)?.let { update ->
        val draftId=DoubaoRealtime.draftId(run.id,"native")
        if(update.finals.isNotEmpty()||update.draft==null)persistProviderRows(run,update.finals,true,draftId)
        if(update.draft!=null){
         run.bounds[draftId]=DoubaoRealtime.Bounds(update.pendingStartMs?:0.0)
         persistProviderRows(run,listOf(update.draft),false,draftId)
        }else run.bounds.remove(draftId)
       }
       if(response.last)completeProvider(run)
      } catch(_:Exception){fail(run,"双向语音响应格式异常，原音已保留",false)}
     }
    }
    override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){
     synchronized(this@DirectSpeech){
      if(run.socket!==webSocket||run.failed||run.providerComplete||!valid(run)||!voiceScope.allows(run.voicePermit))return
      if(named&&!run.initialized&&response?.code==403){retryWithoutNames(run,webSocket,"实名连接未获授权（HTTP 403）");return}
      val decision=SpeechFailurePolicy.transport(response?.code)
      fail(run,decision.message,decision.recovery==SpeechRecovery.RETRY)
     }
    }
    override fun onClosed(webSocket:WebSocket,code:Int,reason:String){
     synchronized(this@DirectSpeech){
      if(run.socket===webSocket&&!run.providerComplete&&!run.failed)fail(run,"语音流提前结束，未确认部分待补处理",true)
     }
    }
   })
   run.socket=socket
   return socket
 }
 private fun retryWithoutHints(run:Run,socket:WebSocket):Boolean{
  if(!HintRejection.canRetry(!run.hints.empty,run.initialized,run.submittedSamples.get(),run.withoutHints))return false
  run.hintStage(HintDiagnostics.Stage.REJECTED)
  run.withoutHints=true
  run.socket=null
  socket.cancel()
  run.hints=AsrHints.NONE
  run.hintStage(HintDiagnostics.Stage.WITHOUT_HINTS)
  state.value=state.value.withStreamState(run.id,"语音云拒绝词库提示，正在按原名单重试")
  check(run.rejected.trySend(HintRejection.VOCABULARY).isSuccess)
  return true
 }
 private fun retryWithoutNames(run:Run,socket:WebSocket,reason:String){
  run.rejectedReason=reason
  if(active===run){namesUnavailable=true;fallbackReason=reason}
  run.anonymousFallback=true
  run.socket=null
  socket.cancel()
  state.value=state.value.withStreamState(run.id,"${run.rejectedReason} · 正在连接按编号转写")
  check(run.rejected.trySend(HintRejection.ROSTER).isSuccess)
 }
 private fun initializeFromResponse(run:Run){
  if(run.initialized)return
  run.initialized=true
  run.hintStage(HintDiagnostics.Stage.ACCEPTED)
  run.queueWindowMs=run.opening.streamingWindowMs(SystemClock.elapsedRealtime()-run.created)
  runCatching{VoiceDiagnostics.recordStreamAcknowledgement(context,run.recording,run.generation,run.id,run.origin,run.roster.size)}
  val strategy=if(run.finishing)null else SpeechStrategy(run.recording,run.generation,run.frozen?.owner?.revision?:0L,
   run.hints.count,run.roster.mapTo(mutableSetOf()){it.sampleId})
  state.value=state.value.withStreamState(run.id,when{run.finishing->"正在收取终稿";run.anonymousFallback->"${run.rejectedReason}，已继续按发言人编号转写，可在会后修改";run.roster.isNotEmpty()->"云端转写中 · 已提交实名声纹";else->"云端转写中 · 无可用实名声纹，保留云端编号"},strategy=strategy)
  run.ready.complete(Unit)
 }

 private fun completeProvider(run:Run){
  if(!run.finalSent){
   fail(run,"语音流提前结束，未确认部分待补处理",true)
   return
  }
  run.providerComplete=true
  val end=run.origin+(run.submittedSamples.get().coerceAtMost(run.producedEnd-run.origin))
  val pendingRange=run.bounds.values.mapNotNull{it.startMs}
   .minOrNull()?.let{start->(run.origin+(start*16).toLong()).coerceIn(run.origin,end)}
   ?.takeIf{it<end}?.let{SampleRange(it,end)}
  if(state.value.epoch==run.id)state.value=state.value.copy(label="语音云已收尾 · 正在保存字幕",confirmedStrategy=null)
  LocalStore.writes.execute{
   var settled=false
   try{
    runCatching{hideOpenDrafts(run)}
    settled=completeLocalTranscript(run,pendingRange)
   }finally{settleRun(run,settled)}
  }
  run.ended.complete(Unit)
 }

 private fun usage(run:Run,status:String){val seconds=run.submittedSamples.get()/16000.0;LocalStore.writes.execute{if(valid(run))store.speech().usage(CloudUsage("stream:${run.id}","volc_asr","realtime_audio",seconds,"submitted_audio_seconds_estimate",status))}}
 private fun completeLocalTranscript(run:Run,pendingRange:SampleRange?):Boolean{
  if(!valid(run))return false
  val hasUnfinished=run.commits.incomplete||pendingRange!=null
  val registered=registerAudioRecovery(run,if(hasUnfinished) { covered ->
   Coverage.merge(run.commits.missingAudio(covered)+
    pendingRange?.let{Coverage.missing(it,covered)}.orEmpty())
  } else null)
  // Only a closed and locally settled provider stream can extend the retention receipt.
  // Runs can close in reverse order when the voice roster changes. Never infer delivery
  // from the send queue, the last spoken word, or a transient in-memory pending flag.
  if(registered!=null && !hasUnfinished && valid(run))runCatching{
   val prefix=run.confirmedInput.advance(run.origin,run.producedEnd,run.submittedSamples.get(),
    run.finalSent && run.providerComplete && !run.failed) ?: return@runCatching
   store.runInTransaction {
    if(valid(run)&&recordingAvailable(run.recording,run.generation)){
     val key=cn.anran.aiassistant.direct.maintenance.AudioRetention.inputKey(run.generation,run.recording)
     store.maintenance().put(LocalMeta(key,prefix.toString()))
    }
   }
  }
  val label=when{
   registered==null->"字幕收尾未确认 · 原音已保留"
   !hasUnfinished->if(run.commits.hasLocatedFinal)"终稿已保存" else "语音流已结束 · 无已定位终稿"
   else->when(registered){
    true->"部分字幕未保存 · 对应范围有补转写记录"
    false->"部分字幕未保存 · 原音已保留"
   }
  }
  synchronized(this){if(valid(run))state.value=state.value.withStreamState(run.id,label)}
  return registered!=null
 }
 /** Returns whether uncovered audio has a recovery record; null means registration could not be verified. */
 private fun registerAudioRecovery(run:Run,remaining:((List<SampleRange>)->List<SampleRange>)?):Boolean?{
  val registered=runCatching{
   store.runInTransaction<Boolean>{
    if(!valid(run)||!recordingAvailable(run.recording,run.generation))return@runInTransaction false
    val dao=store.speech()
     val missing=remaining?.invoke(dao.locatedCoverage(run.recording)).orEmpty()
     cn.anran.aiassistant.direct.summary.SummarySourceJournal.settleTail(store,run.recording,run.generation,run.id)
    if(missing.isEmpty())return@runInTransaction false
    val existing=dao.recoveryJobs(run.recording,run.generation)
    check(existing.size<=1000)
    val reserved=existing.filter{it.startSample>=0&&it.startSample<it.endSample}.map{SampleRange(it.startSample,it.endSample)}
    val parts=missing.flatMap{Coverage.missing(it,reserved)}
    check(existing.size+parts.size<=1000)
    for(part in parts){
     val job=CloudJob("stream-recovery:${run.id}:${part.start}:${part.end}",run.recording,"BACKFILL_ASR",part.start,part.end,generation=run.generation)
     dao.enqueue(job)
    }
    true
   }
  }.getOrNull()
  if(registered==true)runCatching{CloudJobs.schedule(context)}
  return registered
 }
 private fun recordingAvailable(recording:String,generation:Long)=
  cn.anran.aiassistant.direct.maintenance.ConversationDeletion.mayWriteRecording(store,generation,recording)
 private fun acceptEvent(run:Run,event:JSONObject,submitted:SampleRange){
  val item=DoubaoRealtime.item(event)
  if(item in run.finishedItems)return
  val final=event.getString("type")==DoubaoRealtime.completed
  val rows=DoubaoRealtime.rows(event,run.recording,run.id,item,run.bounds[item]?:DoubaoRealtime.Bounds(),submitted)
  val draft=DoubaoRealtime.draftId(run.id,item)
  if(final){
   run.finishedItems.add(item)
   run.bounds.remove(item)
  }
  if(rows.isEmpty()&&!final)return
  persistProviderRows(run,rows,final,draft)
 }
 private fun persistProviderRows(run:Run,rows:List<Utterance>,final:Boolean,draft:String){
  val queuedAt=SystemClock.elapsedRealtime()
  LocalStore.writes.execute{
   if(!valid(run)||!voiceScope.allows(run.voicePermit))return@execute
   val startedAt=SystemClock.elapsedRealtime()
   val result=commitRealtimeTranscript({it is SQLiteException&&valid(run)}){
    store.runInTransaction<List<Utterance>>{
     if(!valid(run)||!voiceScope.allows(run.voicePermit)||!recordingAvailable(run.recording,run.generation))
      return@runInTransaction emptyList()
     val dao=store.speech()
     if(final&&dao.row(draft)!=null)dao.hide(draft)
     rows.mapNotNull { incoming ->
      val prior=dao.row(incoming.id)
      val row=if(prior?.final==true&&incoming.final&&(prior.startSample!=incoming.startSample||prior.endSample!=incoming.endSample))
       IdentityPolicy.keepReviewedAudio(prior,incoming,store.voices().assignment(prior.id),run.generation) else incoming
      if(prior?.rawText==row.rawText&&prior.startSample==row.startSample&&prior.endSample==row.endSample&&
       prior.sourceSpeaker==row.sourceSpeaker&&(row.final||!prior.hidden))return@mapNotNull null
      val saved=row.copy(overrideText=prior?.overrideText,revision=(prior?.revision?:0)+1)
      dao.put(saved)
      dao.revision(TranscriptRevision(utteranceId=saved.id,revision=saved.revision,text=saved.rawText,actor="CLOUD_ASR"))
      saved
     }.also { saved ->
      if(final&&saved.isNotEmpty()){
       VoiceIdentity.applyProviderLabels(context,store,saved,run.roster,run.generation,"CLOUD_STREAM")
       store.business().invalidateAutomaticTitle(run.recording)
       cn.anran.aiassistant.direct.project.invalidateProjectSources(store,run.recording,run.generation)
      }
     }
    }
   }
   val changed=result.getOrNull()
   if(changed==null){
    run.commits.failed(rows)
    if(state.value.epoch==run.id)state.value=state.value.copy(error=localWriteWarning)
    return@execute
   }
   if(final){
    run.openDrafts.remove(draft)
    run.commits.committed(rows,setOf(draft))
    rows.filter(TranscriptReducer::hasAudioAnchor).maxOfOrNull{it.endSample}?.let{
     run.lastResultAudioLag=(run.producedEnd-it).coerceAtLeast(0)/16
     run.lastResultAt=SystemClock.elapsedRealtime()
     synchronized(this){if(active===run)reconnect.audioConfirmed(it-run.origin)}
    }
   }else run.openDrafts.add(draft)
   if(changed.isNotEmpty()){
    run.lastWrite=StreamObservationPolicy.write(queuedAt,startedAt,SystemClock.elapsedRealtime())
    runCatching{publishTranscript(run,changed,final)}
   }
  }
 }

 private fun hideOpenDrafts(run:Run){
  if(run.openDrafts.isEmpty())return
  store.runInTransaction{
   if(valid(run)&&recordingAvailable(run.recording,run.generation))
    run.openDrafts.forEach(store.speech()::hide)
  }
  run.openDrafts.clear()
 }

 private fun publishTranscript(run:Run,rows:List<Utterance>,final:Boolean){
  LocalReminders.process(context,rows,run.generation)
  if(!final)return
  cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
  store.business().reconcileCandidates(run.recording)
  store.business().reconcileTasks(run.recording)
  cn.anran.aiassistant.direct.domain.TaskProgressRepository.liveFinals(context,run.recording,rows,run.generation)
  cn.anran.aiassistant.direct.capture.CaptureStatus.discussionSource.get()?.invoke(run.id,run.generation,rows)
  StrategyAnalysis.get(context).invalidate(run.recording)
  StrategyAnalysis.get(context).changed(run.recording)
 }
 fun noteUiPresented(epoch:String){runs[epoch]?.takeIf{valid(it)}?.let{it.lastUiAt=SystemClock.elapsedRealtime()}}
 @Synchronized fun diagnostic(now:Long):JSONObject {
  val run=active?.takeIf{valid(it)&&!it.failed}
  val write=run?.lastWrite
  fun age(value:Long?):Any=StreamObservationPolicy.age(value,now)?:JSONObject.NULL
  fun recent(value:Long?,at:Long?):Any=StreamObservationPolicy.recent(value,at,now)?:JSONObject.NULL
  return JSONObject().put("active",run!=null).put("queued_audio_ms",(run?.queueSamples?.get()?:0).coerceAtLeast(0)/16)
   .put("acknowledged_voice_sample_count",run?.takeIf{it.initialized}?.roster?.size?:JSONObject.NULL)
   .put("websocket_queued_bytes",run?.socket?.queueSize()?:0).put("last_dequeue_wait_ms",recent(run?.lastDequeueWait,run?.lastDequeueAt))
   .put("last_result_audio_lag_ms",recent(run?.lastResultAudioLag,run?.lastResultAt)).put("send_age_ms",age(run?.lastSendAt))
   .put("response_age_ms",age(run?.lastResponseAt)).put("persist_age_ms",age(write?.committedAt)).put("ui_age_ms",age(run?.lastUiAt))
   .put("last_write_queue_wait_ms",recent(write?.queuedMs,write?.committedAt))
   .put("last_write_transaction_ms",recent(write?.writeMs,write?.committedAt))
 }
 fun edit(expected:Utterance,text:String,generation:Long) {
  require(text.isNotBlank()&&text.length<=10000)
  OperationGate.shared {
   store.runInTransaction(java.util.concurrent.Callable {
    check(currentGeneration()==generation)
    val old=store.speech().row(expected.id)?:error("原话不存在")
    check(old.final&&!old.hidden&&old.revision==expected.revision)
    val next=old.copy(overrideText=text,revision=old.revision+1)
    if (old.displayText != text) {
     val recording=checkNotNull(store.recordings().find(old.recordingId))
     store.edits().insert(cn.anran.aiassistant.direct.data.ConversationEdit(logicalId=recording.logicalId.ifBlank{recording.id},
      generation=generation,kind="TEXT",recordingId=recording.id,utteranceId=old.id,sourceRevision=old.revision,
      beforeValue=old.displayText,afterValue=text))
    }
    store.speech().put(next)
    if(old.final)store.business().invalidateAutomaticTitle(old.recordingId)
    cn.anran.aiassistant.direct.project.invalidateProjectSources(store,old.recordingId,generation)
    store.suggestions().invalidateSource(old.id,"SOURCE_TEXT_CHANGED",System.currentTimeMillis())
    store.reminders().invalidate(old.id,next.revision)
    store.business().staleCandidate(old.id,next.revision)
    store.business().staleTasks(old.id,next.revision)
    store.speech().revision(TranscriptRevision(utteranceId=old.id,revision=next.revision,text=text,actor="HUMAN"))
    LocalReminders.process(context,listOf(next),generation,historical=true)
   })
  }
  StrategyAnalysis.get(context).invalidate(expected.recordingId)
  if(expected.final)runCatching{
   store.recordings().find(expected.recordingId)?.let{
    cn.anran.aiassistant.direct.sheets.SheetsJobs.corrected(context,it.logicalId.ifBlank{it.id},generation)
   }
  }

 }
 companion object {@Volatile private var instance:DirectSpeech?=null;fun get(context:Context)=instance?:synchronized(this){instance?:DirectSpeech(context.applicationContext).also{instance=it}}}
}
