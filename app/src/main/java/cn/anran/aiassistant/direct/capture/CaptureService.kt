package cn.anran.aiassistant.direct.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import cn.anran.aiassistant.direct.MainActivity
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.summary.TopicJournal
import cn.anran.aiassistant.direct.summary.TopicWorker
import cn.anran.aiassistant.direct.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.AssistantEchoTranscript
import cn.anran.aiassistant.direct.cloud.WakeQuestionSpeech
import cn.anran.aiassistant.direct.cloud.WakeQuestionDispatch
import cn.anran.aiassistant.direct.cloud.WakeAnswerCloud
import cn.anran.aiassistant.direct.cloud.WakeAnswerProtocol
import cn.anran.aiassistant.direct.cloud.WakeQuestionDestination
import cn.anran.aiassistant.direct.cloud.WakeSearchProtocol
import cn.anran.aiassistant.direct.cloud.WakeSearchState
import cn.anran.aiassistant.direct.strategy.WakeReplyAudio
import cn.anran.aiassistant.direct.strategy.WakeReplyAudioState
import cn.anran.aiassistant.direct.strategy.WakeReplySentences
import cn.anran.aiassistant.direct.security.ProviderVault
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import cn.anran.aiassistant.direct.strategy.StrategySnapshots

data class CaptureView(val mode:String="OFF",val sessionId:String?=null,val input:String="—",val error:String?=null,val capturedSamples:Long=0,val inputRequest:String="系统默认",val warning:String?=null,val logicalId:String?=null,val outputToken:String?=null,val outputSourceRecording:String?=null,val silenceMs:Long=SilenceSettingsPolicy.DEFAULT_MS,val automaticListening:Boolean=false,val automaticEnd:Boolean=false,val inputRecovering:Boolean=false,val receiving:Boolean=false,val inputLevel:Float=0f,val pausedConversation:Boolean=false,val pausedEndLogical:String?=null,val conversationSamples:Long=capturedSamples,val wakeReady:Boolean=false,val wakeUnavailable:Boolean=false,val waitingForInputRelease:Boolean=false)
object CaptureStatus {
 @Volatile var lastHumanSpeech=0L
 val owner=java.util.concurrent.atomic.AtomicReference<String?>(null)
 val service=java.util.concurrent.atomic.AtomicReference<String?>(null)
 val state=MutableStateFlow(CaptureView())
 internal val systemAudio=MutableStateFlow(SystemAudioState.OFF)
 internal val systemAudioCommandVersion=java.util.concurrent.atomic.AtomicLong(0)
 internal val localWake=MutableSharedFlow<LocalWakeObservation>(extraBufferCapacity=1)
 internal data class WakeDetection(val generation:Long,val at:Long)
 internal val lastWakeDetection=MutableStateFlow<WakeDetection?>(null)
 internal val localQuestion=MutableStateFlow<WakeQuestionView?>(null)
 internal val wakeListening=MutableStateFlow<Any?>(null)
 internal val localMeetingQuestion=MutableStateFlow<MeetingWakeQuestion?>(null)
 internal val discussionLogical=MutableStateFlow<String?>(null)
 internal val discussionSource=AtomicReference<((String,Long,List<Utterance>)->Unit)?>(null)
 internal val bookmarkAnchor=AtomicReference<((String)->BookmarkAnchor?)?>(null)
 internal data class InboxMergeWindow(val logical:String,val generation:Long,val expires:Long)
 internal val inboxMergeWindow=AtomicReference<InboxMergeWindow?>(null)
 internal fun inboxUnsettled(logical:String,generation:Long,now:Long):Boolean{
  val capture=state.value
  return capture.logicalId==logical||capture.pausedEndLogical==logical||
   inboxMergeWindow.get()?.let{it.logical==logical&&it.generation==generation&&now<=it.expires}==true
 }
}

/** Local disk is independent of the optional native cloud stream. */
class CaptureService:Service(){
 private val lock=Any()
 @Volatile private var running=false
 private var record:AudioRecord?=null
 private var auditionInput:SampleAuditionInput?=null
 @Volatile private var bluetoothInput:BluetoothInputRoute?=null
 private var callReturnWake:PowerManager.WakeLock?=null
 @Volatile private var releasedRecord:AudioRecord?=null
 private val inputRecovery=InputRecoveryPolicy()
 @Volatile private var callWait:CallRecovery?=null
 private var lastNotice:String?=null
 private val faultNoticeRecorded=java.util.concurrent.atomic.AtomicBoolean()
 @Volatile private var faultNoticeCleared=false
 @Volatile private var hadAudioForNotice=false
 private var guardEvent:String?=null
 private fun refreshGuard(){deadlines.post{runCatching{CaptureFailureNotifications.deliver(this)}}}
 private fun waitingNotice(){
  val gap=pendingGap?:return
  if(gap.reason !in setOf("CALL_OCCUPIED","SYSTEM_SILENCED","INPUT_SWITCH"))return
  val event=guardEvent?:gap.id.also{guardEvent=it}
  if(CaptureFailureNotifications.waiting(ownerId,gap,event))refreshGuard()
 }
 private var lastCallPoll=-1000L
 private var removeModeObserver:(()->Unit)?=null
 private var removeRecordingObserver:(()->Unit)?=null
 private var reader:Thread?=null
 private var wave:WaveFile?=null
 private val currentBookmark:(String)->BookmarkAnchor?={logical->synchronized(lock){
  val source=wave
  val recording=sessionId
  if(!running||destroyed||source==null||recording==null||logical!=logicalId||enrollment!=null||
   CaptureStatus.service.get()!=ownerId||CaptureStatus.state.value.mode!="ACTIVE")null
  else BookmarkAnchor.written(logical,recording,source,settings.getLong("generation",0))
 }}
 private var enrollmentTicket=0
 private var destroyed=false
 private var enrollment:cn.anran.aiassistant.direct.data.Person?=null
 private var enrollmentSample:String?=null
 private var enrollmentPreview:cn.anran.aiassistant.direct.identity.LocalVoiceCapture?=null
 private var sessionId:String?=null
 private var logicalId:String?=null
 private val conversationClock=ConversationSampleClock()
 private var resumeLogical:String?=null
 private var mergeCandidate:MergeCandidate?=null
  set(value){
   field=value
   // Retain the fence while a next recording is opening and its Room index is still queued.
   if(value!=null)CaptureStatus.inboxMergeWindow.set(CaptureStatus.InboxMergeWindow(value.logical,value.generation,value.elapsed+180000))
  }
 private data class MergeCandidate(val logical:String,val elapsed:Long,val generation:Long,val contextRevision:Long)
 private var policy=SessionPolicy()
 private val listeningIntent=ListeningIntent()
 private var roll=PreRoll()
 private var monitoringConsent:Any?=null
 private var recordingConsent:Any?=null
 private var wakeManualPreRoll:(()->ShortArray)?=null
 @Volatile private var wakeCaptureBoundary:(()->Unit)?=null
 private val wakeQuestionPermit=AtomicReference<WakeQuestionDispatch.Permit?>()
 private val pendingDiscussionAudio=AtomicReference<DiscussionAudioHandoff?>()
 private data class DiscussionStart(val audio:DiscussionAudioHandoff.Start,val recognized:WakeQuestionSpeech.Recognized)
 private val meetingWakeEpoch=LocalWakeEpoch()
 private var meetingWakeObserver:Job?=null
 private val attemptedMeetingQuestions=linkedSetOf<String>()
 @Volatile private var activeDiscussion:MeetingDiscussion?=null
 private var discussionOpeningObserver:Job?=null
 private val namedDiscussionSource:(String,Long,List<Utterance>)->Unit=::offerNamedDiscussion
 private var suppressUntil=0L
 private var resumeActive=false
 private var resumeTimeout=false
 private val ownerId=UUID.randomUUID().toString()
 private var leaseId=UUID.randomUUID().toString()
 private var recoveryReady=false
 private var deferredAction:Pair<Intent,Int>?=null
 @Volatile private var standbyStartToken:String?=null
 private var pendingGap:CaptureGap?=null
 private var lastAccepted:CaptureMoment?=null
 private var lastHeartbeat=0L
 private data class OutputContinuation(var mode:String,val logical:String,val recording:String,val samples:Long,val generation:Long,
  var endCue:ConversationCue.Ticket?=null)
 private var currentOutput:OutputLease?=null
 private var outputContinuation:OutputContinuation?=null
 private var outputWake:PowerManager.WakeLock?=null
 private var captureWake:PowerManager.WakeLock?=null
 private var inputRecoveryWake:Pair<Long,PowerManager.WakeLock>?=null
 @Volatile private var lastReadElapsed=0L
 private val deadlines=Handler(Looper.getMainLooper())
 private val deadlineTick=object:Runnable{override fun run(){
  if(destroyed)return
  try{if(recoveryReady){
   val now=SystemClock.elapsedRealtime()
   if((running||callWait!=null||outputContinuation!=null||inputRecovery.pending!=null)&&now-lastCallPoll>=500){
    lastCallPoll=now
    checkCallReturn(now)
   }
   if(lastNotice!=null){
    val notice=noticeLabel()
    if(notice!=lastNotice){
     lastNotice=notice
     runCatching{getSystemService(NotificationManager::class.java).notify(1,captureNotification(notice))}
    }
   }
   if(callWait==null)releaseCallReturnWake()
   if(running&&lastReadElapsed>0){
    val stalledFor=now-lastReadElapsed
    val timeout=if(bluetoothInput?.waitingForRead==true)8000L else 5000L
    if(stalledFor>=timeout){
     if(bluetoothInput?.interruptStalledRead()==true){runCatching{record?.stop()}}
     else if(bluetoothInput?.stalled!=true||stalledFor>=timeout+2000)throw CaptureFailure("CAPTURE_STALL_UNCERTAIN")
    }
   }
   var stopOutput=false
   synchronized(lock){if(enrollment==null&&shouldEndForSilence(now,logicalId?:outputContinuation?.logical?:callWait?.context?.logical)){
    val plan=outputContinuation
    if(plan?.mode=="ACTIVE"){
     CaptureStatus.systemAudioCommandVersion.incrementAndGet()
     if(listeningIntent.automatic)plan.endCue=ConversationCue.prepare(this@CaptureService,ownerId,plan.recording,ConversationCuePhase.END,plan.generation)
     plan.mode=listeningIntent.afterConversation();mergeCandidate=if(listeningIntent.automatic)MergeCandidate(plan.logical,now,plan.generation,settings.getLong("context_revision",0))else null;policy.clear()
     CaptureStatus.state.value=CaptureStatus.state.value.waitForEndedOutput(if(listeningIntent.automatic)"无人对话计时已结束；等待声音完全停止后恢复智能感知，未继续实时分析"else "本次对话已静默结束；等待声音完全停止后关闭采集，智能感知保持关闭")
     stopOutput=true
    }else if(wave!=null)finish("AUTO_SILENCE")
   }}
   if(stopOutput)cancelOutputs("HUMAN_SILENCE_DEADLINE")
  }}catch(e:Exception){interruptCapture(e)}
  if(!destroyed)deadlines.postDelayed(this,250)
 }}
 @Volatile private var interruption:String?=null
 private class CaptureFailure(val code:String,cause:Exception?=null):Exception(code,cause)
 @Volatile private var sealReviewRequired=false
 private class CaptureReadFailure(val result:Int):Exception("MIC_READ")
 private fun interruptionText(code:String)=when(code){
  "INPUT_UNAVAILABLE"->"所选麦克风未连接，请重新选择录音输入后开始"
  "INPUT_REJECTED","INPUT_ROUTE_MISMATCH"->"系统没有使用所选麦克风；已停止采集，请检查连接或选择系统默认"
  "CALL_OCCUPIED"->"录音中断。此次无法自动恢复，通话结束后请重新开启。"
  "SYSTEM_SILENCED"->"系统已静音本应用的采集，已封口保存；解除占用后请手动重新开始"
  "PERMISSION_LOST"->"麦克风权限已关闭，已停止采集；重新授权后请手动开始"
  "LOW_STORAGE"->"本机可用空间不足32 MiB，已停止采集；请先导出备份或释放空间"
  "AUDIO_SEAL_FAILED"->"采集已停止，原音需要核对。请释放空间后到我的—原音保全恢复，保留原始录音文件。"
  "AUDIO_INDEX_FAILED"->"原音已封口，历史记录未能保存。请到我的—原音保全恢复核对，保留原始录音文件。"
  "MIC_STOP_PENDING"->"上一录音线程或麦克风尚未确认释放，请稍后重试；仍失败时完全关闭应用再打开，不会同时启动第二路采集"
  "LOCAL_WAKE_MODEL_UNAVAILABLE"->"本地唤醒多次未成功，当前采集已停止。可直接开始对话，或关闭小听后重新开启智能感知。"
  "CAPTURE_STALL_UNCERTAIN"->"麦克风连续5秒没有返回完整采集帧，已停止录音与实时连接；请检查系统占用后手动重试"
  else->"录音中断，已保存可恢复部分；请检查麦克风、系统占用与存储后重试"
 }
 private val store by lazy {LocalStore.get(this)}
 private val speech by lazy {DirectSpeech.get(this)}
 private val settings by lazy {getSharedPreferences("settings",MODE_PRIVATE)}
 private val systemAudio by lazy {SystemPlaybackCapture(this){status->if(CaptureStatus.service.get()==ownerId)CaptureStatus.systemAudio.value=status}}
 private val wakeScopeEpoch=LocalWakeEpoch()
 private val capturePreferenceListener=SharedPreferences.OnSharedPreferenceChangeListener{prefs,key->
  if(key==null||key=="generation"||(key=="record_place"&&!prefs.getBoolean("record_place",false)))sessionLocation.close()
  if(key==SystemAudioMix.PREFERENCE&&!prefs.getBoolean(SystemAudioMix.PREFERENCE,false))synchronized(lock){systemAudio.close()}
  if(key==LocalWakeAccess.SETTING||key=="generation"||key=="cloud_asr"){
   wakeScopeEpoch.advance()
   revokeWakeQuestion()
   if(key=="generation"||!LocalWakeAccess.acceptsCapture(settings.getString(LocalWakeAccess.SETTING,null))||
    key=="cloud_asr"&&!settings.getBoolean("cloud_asr",false))closeAssistantDiscussion()
  }
  if((key==LocalWakeAccess.SETTING||key==LocalWakeAccess.STANDBY_REVISION||key=="generation")&&
     !standbyAuthorized()&&listeningIntent.wakeOnly)deadlines.post{withdrawStandby()}
  if(key==LocalWakeAccess.TEXT_SETTING||key==LocalWakeAccess.SEARCH_SETTING||key==LocalWakeAccess.HISTORY_SETTING||key=="cloud_ai"){
   if(key==LocalWakeAccess.TEXT_SETTING||key=="cloud_ai")activeDiscussion?.clearContext()
   revokeWakeQuestion()
  }
 }
 private fun standbyAuthorized(token:String?=standbyStartToken)=LocalWakeAccess.authorizesStandby(settings.all,token)
 private fun unattendedInputAllowed(prepareConversation:Boolean)=
  prepareConversation||!listeningIntent.wakeOnly||standbyAuthorized()
 private fun withdrawStandby(){
  if(destroyed||standbyAuthorized())return
  val stop=synchronized(lock){
   if(!listeningIntent.wakeOnly)return
   listeningIntent.stop()
   wave==null&&!resumeActive&&callWait?.context?.active!=true&&inputRecovery.pending?.context?.active!=true&&outputContinuation?.mode!="ACTIVE"
  }
  if(stop)try{stopCapture(null)}catch(failure:Exception){interruptCapture(failure)}
 }
 private val telemetry by lazy {CaptureTelemetry(this,{speech.defaultNetworkValidated()}){synchronized(lock){val state=CaptureStatus.state.value;val plan=outputContinuation;CaptureEventContext(state.mode,sessionId?:plan?.recording,logicalId?:plan?.logical,wave?.samples?:plan?.samples)}}}
 override fun onBind(intent:Intent?)=null
 override fun onCreate(){super.onCreate();CaptureStatus.service.set(ownerId);CaptureStatus.systemAudio.value=SystemAudioState.OFF;settings.registerOnSharedPreferenceChangeListener(capturePreferenceListener);getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("capture","智能感知与录音",NotificationManager.IMPORTANCE_LOW))
  CaptureStatus.bookmarkAnchor.set(currentBookmark)
  if(Build.VERSION.SDK_INT>=31)runCatching{observeAudioModes()}
  if(Build.VERSION.SDK_INT>=29)runCatching{observeRecordingRelease()}
  meetingWakeObserver=CoroutineScope(Dispatchers.IO).launch{CaptureStatus.localWake.collectLatest{observeMeetingWake(it)}}
  deadlines.post(deadlineTick)
  CaptureRecovery.initialize(this,force=true).whenCompleteAsync{_,failure->
   val restored=if(failure==null)runCatching{CaptureRecovery.pending(this)}else Result.failure(failure)
   Handler(mainLooper).post{
    if(destroyed)return@post
    if(restored.isFailure){
     deferredAction=null
     CaptureStatus.state.value=CaptureView("AUDIO_INTERRUPTED",error="录音恢复记录未能核对，未开始采集；请在我的—原音保全恢复中核对，保留本机数据")
     removeCaptureNotice();stopSelf()
    }
    else {
     recoveryReady=true;pendingGap=restored.getOrNull()
     val deferred=deferredAction;deferredAction=null
     if(deferred!=null){
      val recoveryView=CaptureStatus.state.value
      onStartCommand(deferred.first,0,deferred.second)
      CaptureStatus.state.compareAndSet(recoveryView,CaptureView())
     }
    }
   }
  }
 }
 private fun observeRecordingRelease(){
  val manager=getSystemService(AudioManager::class.java)
  val callback=object:AudioManager.AudioRecordingCallback(){
   override fun onRecordingConfigChanged(configs:MutableList<AudioRecordingConfiguration>){
    if(!destroyed&&recoveryReady&&callWait!=null&&!running){
     try{checkCallReturn(SystemClock.elapsedRealtime())}catch(error:Exception){interruptCapture(error)}
    }
   }
  }
  manager.registerAudioRecordingCallback(callback,deadlines)
  removeRecordingObserver={manager.unregisterAudioRecordingCallback(callback)}
 }
 @androidx.annotation.RequiresApi(31)
 private fun observeAudioModes(){
  val manager=getSystemService(AudioManager::class.java)
  val listener=AudioManager.OnModeChangedListener {
   if(!destroyed&&recoveryReady&&(running||callWait!=null||outputContinuation!=null||inputRecovery.pending!=null)){
    try{checkCallReturn(SystemClock.elapsedRealtime())}catch(e:Exception){interruptCapture(e)}
   }
  }
  manager.addOnModeChangedListener(mainExecutor,listener)
  removeModeObserver={manager.removeOnModeChangedListener(listener)}
 }
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
  if(intent==null){stopSelf();return START_NOT_STICKY}
  val startsCapture=intent.action in setOf("LISTEN","DIRECT","RESUME",WAKE_STANDBY_ACTION)||intent.action.orEmpty().startsWith("ENROLL:")
  val requestedStandbyToken=intent.getStringExtra(WAKE_STANDBY_TOKEN)
  if(intent.action==WAKE_STANDBY_ACTION&&!standbyAuthorized(requestedStandbyToken)){
   if(!running&&deferredAction==null&&!resumeActive&&!sealReviewRequired&&wave==null&&callWait==null&&
      inputRecovery.pending==null&&currentOutput==null&&outputContinuation==null&&CaptureStatus.state.value.mode in setOf("OFF","PREPARING")){
    removeCaptureNotice();stopSelf(startId)
   }
   return START_NOT_STICKY
  }
  val confirmed=intent.getStringExtra(CONFIRMED_END_OWNER)?.let{owner->
   if(owner!=ownerId||CaptureStatus.service.get()!=ownerId){
    if(!running&&lastNotice==null&&deferredAction==null&&CaptureStatus.state.value.mode=="OFF")stopSelf(startId)
    return START_NOT_STICKY
   }
   ConfirmedConversationEnd(owner,intent.getStringExtra(CONFIRMED_END_LOGICAL))
  }
  if(intent.action=="STOP" && intent.data!=null && intent.data?.schemeSpecificPart!=ownerId){
   if(!running && lastNotice==null && deferredAction==null && CaptureStatus.state.value.mode=="OFF")stopSelf(startId)
   return START_NOT_STICKY
  }
  if(callWait!=null&&intent.action !in setOf("STOP","PAUSE","END"))return START_NOT_STICKY
  if(inputRecovery.pending!=null&&startsCapture){CaptureStatus.state.update{it.copy(error="录音设备正在恢复，可暂停或结束；恢复后再开始新操作")};return START_NOT_STICKY}
  if(confirmed==null&&CaptureStatus.state.value.mode=="AUDIO_INTERRUPTED"&&!CaptureStatus.state.value.inputRecovering)listeningIntent.stop()
  if(CaptureStatus.state.value.mode=="STOPPING"&&startsCapture){CaptureStatus.state.update{it.copy(error="正在释放麦克风，请稍后再开始")};return START_NOT_STICKY}
  if(currentOutput!=null&&startsCapture){CaptureStatus.state.update{it.copy(error="声音正在结束，请稍后再开始采集")};return START_NOT_STICKY}
  if((cn.anran.aiassistant.direct.maintenance.OperationGate.busy||cn.anran.aiassistant.direct.maintenance.MaintenanceLedger.pending(this))&&startsCapture)return START_NOT_STICKY
  if(!recoveryReady&&startsCapture){deferredAction=Intent(intent) to startId;foreground();CaptureStatus.state.value=CaptureView("PREPARING",error="正在核对中断原音与采集记录");return START_NOT_STICKY}
  if(confirmed==null&&intent.action in setOf("END","PAUSE","STOP"))CaptureStatus.systemAudioCommandVersion.incrementAndGet()
  if(intent.action==SYSTEM_AUDIO_ACTION){
   val expectedOwner=intent.getStringExtra(SYSTEM_AUDIO_OWNER)
   if(expectedOwner==ownerId&&recoveryReady&&running&&currentOutput==null&&CaptureStatus.state.value.mode in setOf("ACTIVE","MONITORING"))attachSystemAudio(intent)
   else if(expectedOwner!=ownerId&&!running&&deferredAction==null&&CaptureStatus.state.value.mode=="OFF")stopSelf(startId)
   return START_NOT_STICKY
  }
  val faultTarget=commandNoticeTarget(intent.action)
  try {when(intent.action){
   "LISTEN","DIRECT"->{
    inputRecovery.cancel(freshGrant=true)
    runCatching{AudioDeviceState.get(this)}
    if(intent.action=="LISTEN")synchronized(lock){
     val wakeOnly=listeningIntent.wakeOnly
     listeningIntent.listen()
     if(wakeOnly&&CaptureStatus.state.value.mode=="WAKE_STANDBY"){
      wakeCaptureBoundary?.invoke();CaptureStatus.state.update{it.copy(mode="MONITORING")}
     }
    }
    foreground()
    if(!running){AudioDeviceState.bindTemporaryOutput(ownerId);resumeActive=false;resumeLogical=null;startAudio(prepareConversation=intent.action=="DIRECT")}
    if(intent.action=="DIRECT")synchronized(lock){begin(withPerson=intent.getStringExtra("with_person"))}
    CaptureStatus.state.update{it.copy(automaticListening=listeningIntent.automatic)}
   }
   WAKE_STANDBY_ACTION->{
    if(!running&&!resumeActive&&CaptureStatus.state.value.mode in setOf("OFF","PREPARING","AUDIO_INTERRUPTED","PAUSED")){
     standbyStartToken=requestedStandbyToken
     inputRecovery.cancel(freshGrant=true);listeningIntent.standby();foreground(projection=false)
     AudioDeviceState.bindTemporaryOutput(ownerId);startAudio()
    }
   }
   "END"->endConversation(confirmed)
   "PAUSE"->pauseCapture()
   "RESUME"->{inputRecovery.cancel(freshGrant=true);if(!resumeActive&&!listeningIntent.keepsMicrophone){completeSingleConversation()}else{foreground();startAudio(prepareConversation=resumeActive);if(resumeActive)synchronized(lock){begin(resumeLogical,timeoutEnabled=resumeTimeout)};resumeActive=false;resumeTimeout=false;resumeLogical=null}}
   "STOP"->stopCapture(confirmed)
   else->{val action=intent.action.orEmpty();if(action.startsWith("ENROLL:")){
    if(running||wave!=null||CaptureStatus.state.value.mode=="ENROLL_PREPARING"){CaptureStatus.state.update{it.copy(error="请先停止当前采集，再录制声纹样本")};return START_NOT_STICKY}
    listeningIntent.stop();foreground();val ticket=++enrollmentTicket;CaptureStatus.state.value=CaptureView("ENROLL_PREPARING");val personId=action.removePrefix("ENROLL:")
    val preview=cn.anran.aiassistant.direct.identity.LocalVoiceCapture.take(action)
    LocalStore.writes.execute{
     val person=store.voices().person(preview?.person?.id?:personId)
     Handler(mainLooper).post{
      if(destroyed||ticket!=enrollmentTicket)return@post
      if(person==null||person.deleted||person.mergedInto!=null||
       (if(preview!=null)person!=preview.person||!preview.valid(this) else person.revokedAt!=null||person.consentAt==null)){
       preview?.result?.completeExceptionally(IllegalStateException("PROFILE_CHANGED"))
       CaptureStatus.state.value=CaptureView(error="人物已变化或采样已取消");removeCaptureNotice();stopSelf()}
      else try{synchronized(lock){enrollment=person;enrollmentPreview=preview;enrollmentSample=if(preview==null)UUID.randomUUID().toString() else null;roll=PreRoll(0)};startAudio();synchronized(lock){begin()}}
      catch(_:Exception){val target=noticeTarget();runCatching{stopAudio()};enrollment=null;enrollmentSample=null;enrollmentPreview=null;preview?.result?.completeExceptionally(IllegalStateException("CAPTURE_FAILED"));setTerminalFailure(CaptureView(error="样本采集未能启动"),target);removeCaptureNotice();stopSelf()}
     }
    }
   }}
  }}catch(e:Exception){
   val reason=(e as? CaptureFailure)?.code?:"ERROR"
   val alert=CaptureFailureNoticePolicy.shouldAlert(reason,intent.action in setOf("END","PAUSE","STOP"))
   val blocked=CaptureFailureNoticePolicy.blockedStart(intent.action,reason,hadAudioForNotice)
   val target=if(blocked)if(intent.action=="DIRECT"||resumeActive)CaptureNoticeTarget.RECORDING else CaptureNoticeTarget.LISTENING
    else faultTarget.takeIf{alert}
   interruptCapture(e,target,blocked)
  }
  return START_NOT_STICKY
 }
 private fun commandNoticeTarget(action:String?):CaptureNoticeTarget?=when(action){
  "RESUME"->if(!hadAudioForNotice)null else if(resumeActive)CaptureNoticeTarget.RECORDING
   else if(listeningIntent.keepsMicrophone)CaptureNoticeTarget.LISTENING else null
  else->noticeTarget()
 }
 private fun noticeTarget():CaptureNoticeTarget?=synchronized(lock){
  val status=CaptureStatus.state.value
  val conversation=if(status.mode=="OUTPUT_STOPPING")outputContinuation?.mode=="ACTIVE" else status.logicalId!=null||wave!=null
  CaptureFailureNoticePolicy.target(status.mode,conversation,listeningIntent.keepsMicrophone||status.automaticListening,
   status.inputRecovering||callWait!=null,hadAudioForNotice)
 }
 private fun setTerminalFailure(view:CaptureView,target:CaptureNoticeTarget?,audioNeedsRecovery:Boolean=false,blockedStart:Boolean=false){
  CaptureStatus.state.value=view
  if(view.error==null||target==null||cn.anran.aiassistant.direct.maintenance.OperationGate.busy||!faultNoticeRecorded.compareAndSet(false,true))return
  faultNoticeCleared=false
  CaptureFailureNotifications.remember(ownerId,view,target,audioNeedsRecovery,settings.getLong("generation",0),
   guardEvent?:pendingGap?.id?:ownerId,blockedStart)
  refreshGuard()
 }
 private fun interruptCapture(e:Exception,target:CaptureNoticeTarget?=noticeTarget(),blockedStart:Boolean=false){
  synchronized(lock){running=false;callWait=null;inputRecovery.cancel();listeningIntent.stop();systemAudio.close()}
  val reason=(e as? CaptureFailure)?.code?:"ERROR"
  telemetry.health(reason)
  outputContinuation=null;cancelOutputs("CAPTURE_ERROR");releaseOutputWake()
  runCatching{stopAudio()}
  synchronized(lock){finishInterrupted(reason,target=target,blockedStart=blockedStart)}
  telemetry.close(reason);removeCaptureNotice();stopSelf()
 }
 private fun finishInterrupted(reason:String,inputRequest:String="系统默认",target:CaptureNoticeTarget?=noticeTarget(),blockedStart:Boolean=false){
  val gapReason=reason.takeIf{it in GapPolicy.reasons}?:"ERROR"
  runCatching{if(recoveryReady){
   if(blockedStart){
    // No microphone session began. This attempt must not keep a gap running until a future recording.
    val blocked=GapPolicy.unknown("START_OCCUPIED",settings.getLong("generation",0),CaptureClock.now().wall,null,null,null).copy(state="UNKNOWN")
    GapStore.persist(this,blocked)
    if(pendingGap==null)CaptureJournal.clearLease(this)
   }else openGap(gapReason)
  }}
  val unfinished=runCatching{finish(gapReason)}.isFailure
  roll.clear()
  val needsRecovery=unfinished||sealReviewRequired||reason in setOf("AUDIO_SEAL_FAILED","AUDIO_INDEX_FAILED")
  val statusCode=if(reason=="AUDIO_INDEX_FAILED")reason else if(needsRecovery)"AUDIO_SEAL_FAILED" else reason
  val text=if(blockedStart&&!needsRecovery)"通话占用麦克风，通话结束后请重新开启。" else interruptionText(statusCode)
  setTerminalFailure(CaptureView("AUDIO_INTERRUPTED",error=text,inputRequest=inputRequest,
   wakeUnavailable=statusCode=="LOCAL_WAKE_MODEL_UNAVAILABLE"),target,needsRecovery,blockedStart)
  sealTerminalGap()
 }
 /** Called under the capture lock only when this service is giving up, never during a retry. */
 private fun sealTerminalGap(){
  val gap=pendingGap?:return
  if(!recoveryReady||CaptureStatus.service.get()!=ownerId||gap.generation!=settings.getLong("generation",0))return
  runCatching{
   GapStore.persist(this,GapPolicy.terminal(gap,CaptureClock.now()))
   pendingGap=null
   if(CaptureFailureNotifications.close(ownerId,gap.id))refreshGuard()
   CaptureJournal.clearLease(this)
  }
 }
 private fun pauseCapture(){
  deferredAction=null
  telemetry.lifecycle("PAUSE_REQUESTED","PAUSE");cancelOutputs("USER_PAUSED");releaseOutputWake()
  val continuation=synchronized(lock){
   val recovery=callWait?.context?:inputRecovery.pending?.context
   callWait=null
   val saved=outputContinuation?:recovery?.takeIf{it.active}?.let{OutputContinuation("ACTIVE",it.logical!!,it.recording!!,it.samples!!,it.generation)}
   outputContinuation=null;resumeActive=saved?.mode=="ACTIVE"||sessionId!=null;resumeTimeout=policy.automaticEnd;resumeLogical=saved?.logical?:logicalId
   running=false;inputRecovery.cancel();systemAudio.close();saved
  }
  stopAudio()
  synchronized(lock){if(continuation!=null||pendingGap!=null){closeGap(false);openGap("PAUSED",continuation,CaptureClock.now())}else openGap("PAUSED");finish("PAUSED");roll.clear();policy.pause();CaptureStatus.state.value=CaptureView("PAUSED",automaticListening=listeningIntent.automatic,automaticEnd=resumeTimeout,pausedConversation=resumeActive,pausedEndLogical=resumeLogical.takeIf{resumeActive},conversationSamples=conversationClock.elapsed(resumeLogical.takeIf{resumeActive}))}
  telemetry.close("PAUSE")
 }
 private fun releaseInputRecoveryWake(id:Long?=null){val saved=synchronized(lock){val current=inputRecoveryWake;if(current==null||id!=null&&current.first!=id)null else current.also{inputRecoveryWake=null}};runCatching{saved?.second?.let{if(it.isHeld)it.release()}}}
 /** Called under the capture lock. A fresh start or an enrollment never gets a return ticket. */
 private fun holdForCall(confirmed:Boolean,recovering:InputRecoveryContext?=null):Boolean {
  if(callWait!=null)return true
  if(destroyed||sealReviewRequired||enrollment!=null)return false
  val generation=settings.getLong("generation",0)
  val output=outputContinuation
  val previous=recovering?:inputRecovery.pending?.context
  val context=previous?:when {
   wave!=null -> InputRecoveryContext(generation,logicalId,sessionId,wave!!.samples,listeningIntent.automatic,policy.automaticEnd,wakeStandby=listeningIntent.wakeOnly)
   output?.mode=="ACTIVE" -> InputRecoveryContext(output.generation,output.logical,output.recording,output.samples,listeningIntent.automatic,policy.automaticEnd,wakeStandby=listeningIntent.wakeOnly)
   listeningIntent.keepsMicrophone&&(CaptureStatus.state.value.mode in setOf("MONITORING","WAKE_STANDBY")||output?.mode in setOf("MONITORING","WAKE_STANDBY")) ->
    idleRecoveryContext(generation)
   else -> return false
  }
  if(context.generation!=generation)return false
  val reason=if(confirmed)"CALL_OCCUPIED" else "SYSTEM_SILENCED"
  val plan=CallRecovery(context,cn.anran.aiassistant.direct.maintenance.OperationGate.epoch.get(),SystemClock.elapsedRealtime(),confirmed)
  revokeWakeQuestion()
  running=false
  policy.pause()
  val anchor=context.recording?.let{OutputContinuation("ACTIVE",context.logical!!,it,context.samples!!,generation)}
  val transition=if(pendingGap!=null)CaptureClock.now() else null
  if(transition!=null)closeGap(false,moment=transition,keepGuard=true)
  openGap(reason,anchor,transition)
  finish(reason,preservePolicy=true)
  roll.clear();mergeCandidate=null;systemAudio.idle()
  inputRecovery.cancel();outputContinuation=null
  callWait=plan
  CaptureStatus.state.value=CaptureView("CALL_WAITING",waitingForInputRelease=plan.waitingForOtherApp,logicalId=context.logical,capturedSamples=context.samples?:0,
   automaticListening=context.automaticListening,automaticEnd=context.automaticEnd,conversationSamples=conversationClock.elapsed(context.logical))
  waitingNotice()
  telemetry.health(reason)
  return true
 }

 /** Runs on the existing foreground service. Nothing restarts a killed service or asks for a new permission. */
 private fun checkCallReturn(now:Long){
  val manager=getSystemService(AudioManager::class.java)
  val mode=manager.mode
  if(callWait==null&&callOccupiesInput(mode))synchronized(lock){holdForCall(true)}
  val plan=callWait?:return
  val gate=cn.anran.aiassistant.direct.maintenance.OperationGate
  if(gate.busy||plan.epoch!=gate.epoch.get()||plan.context.generation!=settings.getLong("generation",0))throw CaptureFailure("ERROR")
  if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)throw CaptureFailure("PERMISSION_LOST")
  if(running&&mode==AudioManager.MODE_NORMAL)return // A reopened input is waiting for its first confirmed frame.
  if(record!=null||reader!=null)stopAudio()
  if(currentOutput!=null){cancelOutputs("CALL_OCCUPIED");return}
  // The previous input and our playback capture have already been released.
  // When the platform reports a competing recorder, wait without opening another microphone.
  val otherRecorder=Build.VERSION.SDK_INT>=29 && mode==AudioManager.MODE_NORMAL &&
   runCatching { manager.activeRecordingConfigurations.any { !it.isClientSilenced && it.clientAudioSource!=MediaRecorder.AudioSource.REMOTE_SUBMIX } }.getOrDefault(false)
  val result=plan.observe(mode,now,otherRecorder)
  CaptureStatus.state.update{if(it.mode=="CALL_WAITING"&&it.waitingForInputRelease!=plan.waitingForOtherApp)
   it.copy(waitingForInputRelease=plan.waitingForOtherApp) else it}
  if(plan.nearProbe(now)&&callReturnWake?.isHeld!=true){
   callReturnWake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AiAssistant:CallReturn").apply{setReferenceCounted(false);acquire(6000)}
  }
  if(plan.witnessed)synchronized(lock){
   pendingGap?.takeIf{it.reason=="SYSTEM_SILENCED"}?.let{gap->
    val identified=gap.copy(reason="CALL_OCCUPIED",revision=gap.revision+1)
    GapStore.persist(this,identified);pendingGap=identified;waitingNotice()
   }
  }
  if(result!=CallReturn.RESUME)return
  gate.shared {
   if(callWait!==plan||destroyed||CaptureStatus.service.get()!=ownerId)return@shared
   if(getSystemService(AudioManager::class.java).mode!=AudioManager.MODE_NORMAL)return@shared
   if(plan.epoch!=gate.epoch.get()||plan.context.generation!=settings.getLong("generation",0)||sealReviewRequired)throw CaptureFailure("ERROR")
   interruption=null
   try{requireRecoveryEnvironment()}catch(error:CaptureFailure){
    if(error.code!="CALL_OCCUPIED")throw error
    plan.observe(AudioManager.MODE_IN_CALL,now);return@shared
   }
   check(CaptureStatus.owner.get()==null&&listeningIntent.automatic==plan.context.automaticListening&&standbyReturnAllowed(plan.context))
   plan.beginProbe()
   try{startAudio(keepPolicy=plan.context.active,prepareConversation=plan.context.active,rejectedInputs=plan.rejectedInputs,callReturn=plan)}
   catch(error:Exception){
    stopAudio()
    if(error is CaptureFailure&&error.code=="CALL_OCCUPIED"){plan.observe(AudioManager.MODE_IN_CALL,now);return@shared}
    val retry=error is IllegalStateException||error is CaptureFailure&&error.code in setOf("INPUT_UNAVAILABLE","INPUT_REJECTED")
    if(!retry||!plan.retryAfterRelease())throw error
   }
  }
 }
 // Hold the capture lock from checking the confirmation to making its first state change.
 private fun acceptConfirmedEnd(request:ConfirmedConversationEnd?):Boolean{
  if(request==null)return true
  val currentLogical=callWait?.context?.logical?:inputRecovery.pending?.context?.logical?:logicalId
   ?:outputContinuation?.takeIf{it.mode=="ACTIVE"}?.logical
   ?:resumeLogical.takeIf{resumeActive&&CaptureStatus.state.value.mode=="PAUSED"}
  if(!request.matches(CaptureStatus.service.get(),currentLogical))return false
  CaptureStatus.systemAudioCommandVersion.incrementAndGet()
  return true
 }
 private fun endConversation(request:ConfirmedConversationEnd?){
  val call=synchronized(lock){
   if(!acceptConfirmedEnd(request))return
   closeAssistantDiscussion()
   val parkedCall=callWait
   if(parkedCall!=null)running=false
   else if(inputRecovery.pending==null){
    cancelOutputs("USER_ENDED")
    val continuation=outputContinuation
    if(continuation!=null){
     continuation.mode=listeningIntent.afterConversation()
     if(listeningIntent.automatic)continuation.endCue=ConversationCue.prepare(this,ownerId,continuation.recording,ConversationCuePhase.END,continuation.generation)
     recordManualBarrier(continuation.recording,continuation.generation)
     policy.clear();mergeCandidate=null
     CaptureStatus.state.value=CaptureStatus.state.value.waitForEndedOutput(when{
      listeningIntent.automatic->"等待声音完全停止后恢复智能感知"
      listeningIntent.wakeOnly->"等待声音完全停止后恢复小听待命"
      else->"等待声音完全停止；本次结束后关闭麦克风"
     })
    }else finish("USER_ENDED")
    suppressUntil=SystemClock.elapsedRealtime()+10000
    return
   }
   parkedCall
  }
  if(call!=null)endDuringCall(call)else endDuringInputRecovery()
 }
 private fun stopCapture(request:ConfirmedConversationEnd?){
  val generation=settings.getLong("generation",0)
  var sealedConversation:String?=null
  synchronized(lock){
   if(!acceptConfirmedEnd(request))return
   if(wave==null&&enrollment==null)
    sealedConversation=callWait?.context?.logical?:inputRecovery.pending?.context?.logical?:
     outputContinuation?.logical?.takeUnless{it.isBlank()}?:resumeLogical.takeIf{resumeActive}
   closeAssistantDiscussion()
   running=false;callWait=null;inputRecovery.cancel();listeningIntent.stop();systemAudio.close()
  }
  telemetry.lifecycle("STOP_REQUESTED","STOP")
  outputContinuation=null;cancelOutputs("USER_STOPPED");releaseOutputWake();deferredAction=null;enrollmentTicket++
  stopAudio();releaseTemporaryOutput()
  synchronized(lock){
   finish("MONITOR_STOPPED")
   if(recoveryReady){closeGap(false);CaptureJournal.clearLease(this)}
   roll.clear();policy.clear();CaptureStatus.state.value=CaptureView()
  }
  sealedConversation?.let{logical->
   // A pause or an input interruption already sealed the WAV. Run behind that seal in the same FIFO.
   LocalStore.writes.execute{runCatching{TopicWorker.schedule(this,logical,generation,fromCapture=true)}}
   runCatching{cn.anran.aiassistant.direct.identity.WholeConversationSpeakers.schedule(this,logical,generation,automatic=true)}
  }
  telemetry.close("STOP");removeCaptureNotice();stopSelf()
 }
 private fun endDuringCall(plan:CallRecovery){
  stopAudio()
  val recording=plan.context.recording?:return
  recordManualBarrier(recording,plan.context.generation)
  synchronized(lock){
   val transition=CaptureClock.now()
   closeGap(false,moment=transition,keepGuard=listeningIntent.keepsMicrophone);policy.clear();mergeCandidate=null
   if(listeningIntent.keepsMicrophone){
    openGap(if(plan.witnessed)"CALL_OCCUPIED" else "SYSTEM_SILENCED",moment=transition)
    callWait=CallRecovery(idleRecoveryContext(plan.context.generation),
     plan.epoch,SystemClock.elapsedRealtime(),plan.witnessed)
    CaptureStatus.state.value=CaptureView("CALL_WAITING",waitingForInputRelease=callWait?.waitingForOtherApp==true,automaticListening=listeningIntent.automatic)
    waitingNotice()
   }else callWait=null
  }
  if(!listeningIntent.keepsMicrophone)completeSingleConversation()
 }
 private fun idleRecoveryContext(generation:Long,contextRevision:Long=0)=InputRecoveryContext(generation,
  automaticListening=listeningIntent.automatic,automaticEnd=false,contextRevision=contextRevision,wakeStandby=listeningIntent.wakeOnly)
 private fun standbyReturnAllowed(context:InputRecoveryContext)=context.active||
  (listeningIntent.wakeOnly==context.wakeStandby&&(!context.wakeStandby||standbyAuthorized()))
 private fun requireRecoveryEnvironment(){
  if(destroyed||CaptureStatus.service.get()!=ownerId||cn.anran.aiassistant.direct.maintenance.OperationGate.busy||cn.anran.aiassistant.direct.maintenance.MaintenanceLedger.pending(this))throw CaptureFailure("ERROR")
  if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)throw CaptureFailure("PERMISSION_LOST")
  if(callOccupiesInput(getSystemService(AudioManager::class.java).mode))throw CaptureFailure("CALL_OCCUPIED")
  if(filesDir.usableSpace<32L*1024*1024)throw CaptureFailure("LOW_STORAGE")
  interruption?.let{throw CaptureFailure(it)}
  if(currentOutput!=null||!OutputIsolation.broker.canCapture(ownerId))throw CaptureFailure("MIC_STOP_PENDING")
 }
 /** Main thread only. Stale tickets never grant a microphone or clear a newer state. */
 private fun continueInputRecovery(plan:InputRecoveryPlan,old:AudioRecord,endCue:ConversationCue.Ticket?=null){
  if(inputRecovery.pending?.id!=plan.id||destroyed)return
  try{
   if(settings.getLong("generation",0)!=plan.context.generation||listeningIntent.automatic!=plan.context.automaticListening||!standbyReturnAllowed(plan.context)||record!==old)throw CaptureFailure("ERROR")
   if(callOccupiesInput(getSystemService(AudioManager::class.java).mode)&&synchronized(lock){holdForCall(true)})return
   requireRecoveryEnvironment()
   when(inputRecovery.readiness(plan.id,settings.getLong("generation",0),SystemClock.elapsedRealtime(),reader?.isAlive==true,CaptureStatus.owner.get()!=null,!OutputIsolation.broker.canCapture(ownerId))){
    InputRecoveryReadiness.STALE->return
    InputRecoveryReadiness.EXPIRED->throw CaptureFailure("MIC_STOP_PENDING")
    InputRecoveryReadiness.WAIT->{Handler(mainLooper).postDelayed({continueInputRecovery(plan,old,endCue)},100);return}
    InputRecoveryReadiness.READY->Unit
   }
   if(releasedRecord!==old)throw CaptureFailure("MIC_STOP_PENDING")
   val current=inputRecovery.consume(plan.id)?:return
   val context=current.context;val expired=context.active&&shouldEndForSilence(SystemClock.elapsedRealtime(),context.logical);val active=context.active&&!expired
   val finishedCue=if(expired&&listeningIntent.automatic)
    ConversationCue.prepare(this,ownerId,checkNotNull(context.recording),ConversationCuePhase.END,context.generation)
   else endCue
   if(expired){
    CaptureStatus.systemAudioCommandVersion.incrementAndGet()
    mergeCandidate=if(listeningIntent.automatic)MergeCandidate(context.logical!!,SystemClock.elapsedRealtime(),context.generation,context.contextRevision)else null
    policy.clear()
   }
   reader=null;record=null;captureWake=null
   cn.anran.aiassistant.direct.maintenance.OperationGate.shared{
    requireRecoveryEnvironment();check(settings.getLong("generation",0)==context.generation)
    startAudio(keepPolicy=active,resumeGroup=if(active)context.logical else null,rejectedInputs=current.excluded)
    finishedCue?.let(ConversationCue::play)
   }
  }catch(e:Exception){
   val parked=e is CaptureFailure&&e.code=="CALL_OCCUPIED"&&synchronized(lock){holdForCall(true,plan.context)}
   if(!parked)interruptCapture(e)
  }finally{if(inputRecovery.pending?.wakeId!=plan.wakeId)releaseInputRecoveryWake(plan.wakeId)}
 }
 private fun endDuringInputRecovery(){
  val previous=inputRecovery.pending?:return
  previous.context.recording?.let{id->recordManualBarrier(id,previous.context.generation)}
  val next=synchronized(lock){policy.clear();mergeCandidate=null;suppressUntil=SystemClock.elapsedRealtime()+10000;inputRecovery.endConversation()}
  if(next==null){completeSingleConversation();return}
  synchronized(lock){
   val transition=CaptureClock.now()
   closeGap(false,moment=transition,keepGuard=true)
   openGap("INPUT_SWITCH",moment=transition)
   waitingNotice()
  }
  val endCue=previous.context.recording?.takeIf{next.context.automaticListening}
   ?.let{ConversationCue.prepare(this,ownerId,it,ConversationCuePhase.END,previous.context.generation)}
  CaptureStatus.state.value=CaptureStatus.state.value.copy(logicalId=null,automaticEnd=false,warning=
   if(listeningIntent.wakeOnly)"对话已结束；恢复小听待命"else "对话已结束；恢复先前已开启的智能感知")
  record?.let{continueInputRecovery(next,it,endCue)}?:interruptCapture(CaptureFailure("MIC_STOP_PENDING"))
 }
 @Suppress("DEPRECATION")
 private fun attachSystemAudio(intent:Intent){
  if(Build.VERSION.SDK_INT<29||!settings.getBoolean(SystemAudioMix.PREFERENCE,false)||enrollment!=null||
   cn.anran.aiassistant.direct.maintenance.OperationGate.busy||cn.anran.aiassistant.direct.maintenance.MaintenanceLedger.pending(this))return
  val grant=intent.getParcelableExtra<Intent>(SYSTEM_AUDIO_GRANT)?:return
  val generation=settings.getLong("generation",0)
  synchronized(lock){
   if(!running||systemAudio.authorized(generation)||intent.getLongExtra(SYSTEM_AUDIO_GENERATION,-1)!=generation||
    intent.getLongExtra(SYSTEM_AUDIO_EPOCH,-1)!=cn.anran.aiassistant.direct.maintenance.OperationGate.epoch.get()||
    !matchesSystemAudioRequest(intent.getLongExtra(SYSTEM_AUDIO_COMMAND_VERSION,-1),CaptureStatus.systemAudioCommandVersion.get(),
     intent.getStringExtra(SYSTEM_AUDIO_LOGICAL),logicalId))return
   try{foreground(projection=true);systemAudio.grant(grant,generation)}
   catch(_:Exception){systemAudio.close(SystemAudioState.UNAVAILABLE);runCatching{foreground(projection=false)}}
  }
 }
 private fun removeCaptureNotice(){
  lastNotice=null
  stopForeground(STOP_FOREGROUND_REMOVE)
 }
 private fun noticeLabel():String{
  val state=CaptureStatus.state.value
  callWait?.let{return if(it.waitingForOtherApp)INPUT_WAITING_MESSAGE else if(it.context.wakeStandby&&!it.context.active)"小听待命暂停，等待通话结束"else CALL_WAITING_MESSAGE}
  if(state.mode=="OFF")return "正在准备录音"
  return state.captureLabel()
 }
 private fun captureNotification(notice:String):Notification{
  val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  val action=Intent(this,CaptureService::class.java).setAction("STOP")
   .setData(android.net.Uri.fromParts("tingjian-capture",ownerId,null))
  val stop=PendingIntent.getService(this,1,action,PendingIntent.FLAG_IMMUTABLE)
  return NotificationCompat.Builder(this,"capture").setSmallIcon(R.drawable.ic_tingjian_notification).setContentTitle(getString(R.string.capture_notification_title,getString(R.string.app_name))).setContentText(notice).setContentIntent(open).setOngoing(true).setSilent(true).setOnlyAlertOnce(true).addAction(0,"停止采集",stop).build()
 }
 private val sessionLocation by lazy {SessionLocation(applicationContext)}
 private fun foreground(projection:Boolean=systemAudio.authorized(settings.getLong("generation",0))){
  val labels=noticeLabel()
  val notification=captureNotification(labels)
  if(Build.VERSION.SDK_INT>=29){
   val microphone=if(Build.VERSION.SDK_INT>=30)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
   val types=microphone or if(projection)ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
   sessionLocation.foreground=SessionLocation.wanted(this)&&runCatching{
    startForeground(1,notification,types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
   }.isSuccess
   if(!sessionLocation.foreground)startForeground(1,notification,types)
  }else {startForeground(1,notification);sessionLocation.foreground=true}
  lastNotice=labels
 }
 @SuppressLint("MissingPermission") private fun startAudio(keepPolicy:Boolean=false,resumeGroup:String?=null,rejectedInputs:Set<String> =emptySet(),prepareConversation:Boolean=resumeGroup!=null,callReturn:CallRecovery?=null){
  if(running)return
  if(!unattendedInputAllowed(prepareConversation)){withdrawStandby();return}
  if(sealReviewRequired)throw CaptureFailure("AUDIO_SEAL_FAILED")
  val continuingOwner=ownerId.takeIf{keepPolicy||callReturn!=null}
  check(OutputIsolation.broker.canCapture(continuingOwner)){ "OUTPUT_STILL_ACTIVE" }
  if(reader?.isAlive==true)throw CaptureFailure("MIC_STOP_PENDING")
  if(!OutputIsolation.broker.reserveCapture(continuingOwner){CaptureStatus.owner.compareAndSet(null,ownerId)})throw CaptureFailure("MIC_STOP_PENDING")
  val returningFromOutput=CaptureStatus.state.value.takeIf{keepPolicy&&resumeGroup!=null&&it.logicalId==resumeGroup&&it.mode=="OUTPUT_ISOLATED"&&it.outputToken!=null}
  if(prepareConversation&&callReturn==null)CaptureStatus.state.value=CaptureStatus.state.value.copy(mode="PREPARING")
  if(!keepPolicy)telemetry.close("RESUME")
  LocalPlayback.interrupt()
  if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)throw CaptureFailure("PERMISSION_LOST")
  val manager=getSystemService(AudioManager::class.java)
  if(callOccupiesInput(manager.mode))throw CaptureFailure("CALL_OCCUPIED")
  fun inputPriorities()=runCatching{InputPriorityPolicy.decode(settings.getString("audio_input_priorities","[]")?:"[]")}.getOrDefault(emptyList())
  fun inputPreference()=settings.getString("audio_input_key",InputPolicy.SYSTEM)?:InputPolicy.SYSTEM
  fun signature(inputs:List<InputEndpoint>)=inputPreference()+"|"+settings.getString("audio_input_priorities","[]")+"|"+inputs.sortedBy{it.id}.joinToString{it.id.toString()+":"+InputPolicy.key(it)}
  val rejected=rejectedInputs.toMutableSet()
  var desired=runCatching{InputPriorityPolicy.choose(inputPreference(),inputPriorities(),AudioInputs.choices(manager),rejected)}.getOrElse{throw CaptureFailure("INPUT_UNAVAILABLE")}
  var desiredLabel=AudioInputs.choices(manager).firstOrNull{it.key==desired}?.label?:"手机麦克风"
  val settings=getSharedPreferences("settings",MODE_PRIVATE)
  roll=PreRoll(if(enrollment!=null)0 else settings.getInt("pre_roll_seconds",2).coerceIn(0,5))
  wakeManualPreRoll=null
  wakeCaptureBoundary=null
  if(!keepPolicy)policy=SessionPolicy(SilenceSettingsPolicy.normalized(settings.getLong("silence_ms",120000)),automaticEnd=false)
  val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
  check(min>0)
  val bufferBytes=maxOf(min,8192)
  val audio=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(bufferBytes).build()
  record=audio;releasedRecord=null;interruption=null
  leaseId=UUID.randomUUID().toString();lastAccepted=null;lastHeartbeat=0;heartbeat(CaptureClock.now())
  check(audio.state==AudioRecord.STATE_INITIALIZED)
  val transport=BluetoothInputRoute(manager)
  bluetoothInput=transport
  fun select(key:String):Boolean {
   if(callOccupiesInput(manager.mode))throw CaptureFailure("CALL_OCCUPIED")
   val endpoint=AudioInputs.resolve(manager,key)?:return false
   return transport.request(key,endpoint)&&runCatching{audio.setPreferredDevice(endpoint)}.getOrDefault(false)
  }
  fun fallback(){
   if(desired=="builtin")throw CaptureFailure("INPUT_REJECTED")
   rejected+=desired;desired="builtin";desiredLabel="手机内置麦克风（外设不可用）"
   transport.close()
   if(!select(desired))throw CaptureFailure("INPUT_REJECTED")
  }
  if(!select(desired))fallback()
  val callback=if(Build.VERSION.SDK_INT>=29)object:AudioManager.AudioRecordingCallback(){override fun onRecordingConfigChanged(configs:MutableList<AudioRecordingConfiguration>){
   if(record===audio&&running&&configs.any{it.clientAudioSessionId==audio.audioSessionId&&it.isClientSilenced}){
    interruption="SYSTEM_SILENCED";runCatching{audio.stop()}
   }
  }}else null
  if(Build.VERSION.SDK_INT>=29&&callback!=null)audio.registerAudioRecordingCallback(ContextCompat.getMainExecutor(this),callback)
  var audioStartedAt=Long.MAX_VALUE
  fun startReader():Boolean{
   if(!unattendedInputAllowed(prepareConversation)){
    if(Build.VERSION.SDK_INT>=29&&callback!=null)runCatching{audio.unregisterAudioRecordingCallback(callback)}
    withdrawStandby();return false
   }
   audioStartedAt=SystemClock.elapsedRealtime();audio.startRecording();check(audio.recordingState==AudioRecord.RECORDSTATE_RECORDING)
   auditionInput=SampleAuditionInput(audioStartedAt)
   return true
  }
  try{
   try{if(!startReader())return}catch(e:IllegalStateException){
    if(!BluetoothMicPolicy.isBluetooth(desired))throw e
    fallback();if(!startReader())return
   }
  }catch(e:Exception){if(Build.VERSION.SDK_INT>=29&&callback!=null)runCatching{audio.unregisterAudioRecordingCallback(callback)};throw e}
  val wake=try{getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AiAssistant:LocalCapture").apply{setReferenceCounted(false);acquire(120000)}}catch(e:Exception){if(Build.VERSION.SDK_INT>=29&&callback!=null)runCatching{audio.unregisterAudioRecordingCallback(callback)};throw e}
  captureWake=wake
  lastReadElapsed=SystemClock.elapsedRealtime();running=true
  if(callReturn==null)CaptureStatus.state.value=CaptureView(if(listeningIntent.keepsMicrophone&&!prepareConversation)listeningIntent.afterConversation()else "PREPARING",input=InputPolicy.actualLabel(audio.routedDevice?.let(AudioInputs::endpoint)),inputRequest=desiredLabel,silenceMs=policy.silenceMs,automaticListening=listeningIntent.automatic,
   logicalId=returningFromOutput?.logicalId,outputToken=returningFromOutput?.outputToken,outputSourceRecording=returningFromOutput?.outputSourceRecording)
  telemetry.start();telemetry.input(desired,audio.routedDevice);telemetry.storage(filesDir.usableSpace)
  if(resumeGroup!=null)begin(resumeGroup,continuing=true)
  val rotationMinutes=RotationPolicy.minutes(settings.getInt("recording_rotation_minutes",RotationPolicy.DEFAULT_MINUTES))
  val wakeGeneration=settings.getLong("generation",0)
  reader=Thread({
   var vad:AndroidVad?=null;var ordinaryEvidence:AutomaticStartDetector?=null;val speechRetry=AutomaticSpeechRetry()
   var terminalReason:String?=null;var recoveryPlan:InputRecoveryPlan?=null
   var localWake:LocalWakeDetector?=null
   var retiredWake:LocalWakeDetector?=null
   var wakeBuffer:WakeQuestionCapture?=null
   val listeningToken=Any()
   var wakeVad:AndroidVad?=null
   var wakeQuestionJob:Job?=null
   val pendingWake=AtomicReference<PositionedWake?>()
   val unavailableWakeScope=java.util.concurrent.atomic.AtomicLong(-1L)
   val wakeLead=ArrayDeque<ShortArray>()
   var micThrough=0L
   var lastDetectorVoice:Long?=null
   var wakeLastOfferedThrough:Long?=null
   var wakeScope=-1L
   var wakePreferenceRevision:String?=null
   var wakeRequired=false
   var wakeQuietUntil=0L
   var wakeRetryAt=0L
   var wakeFailures=0
   var wakeHealthySince:Long?=null
   var wakeOutputMasked=false
   var wakeOutputOpaque=false
   val drainedWakeReply=AtomicReference<WakeReplyWindow?>()
   val wakeReplyDrain=WakeReplyDrain(bufferBytes/2,audioStartedAt){runCatching{audio.bufferSizeInFrames}.getOrDefault(0)}
   val auditionBufferFrames={runCatching{audio.bufferSizeInFrames.takeIf{it>0}?.let{maxOf(it,bufferBytes/2)}?:0}.getOrDefault(0)}
   fun noteWakeFailure(now:Long,retryMs:Long){
    recordWakeUnavailable();wakeHealthySince=null;wakeRetryAt=now+retryMs;wakeFailures++
    if(listeningIntent.cannotContinueWithoutWake(wave!=null,wakeFailures))throw CaptureFailure("LOCAL_WAKE_MODEL_UNAVAILABLE")
   }
   fun resetWakeDetector(){
    localWake?.discardPending()
    pendingWake.set(null)
    lastDetectorVoice=null
    wakeLastOfferedThrough=null
    wakeLead.forEach{it.fill(0)}
    wakeLead.clear()
   }
   fun resetMonitoring(){
    ordinaryEvidence?.close()
    ordinaryEvidence=null
    roll.clear()
   }
   fun evidenceFailed(now:Long){
    resetMonitoring()
    speechRetry.failed(now)
   }
   fun resetWakeAudio(cancelQuestion:Boolean=true){
    CaptureStatus.wakeListening.compareAndSet(listeningToken,null)
    if(cancelQuestion){
     revokeWakeQuestion()
     wakeQuestionJob?.cancel()
     wakeQuestionJob=null
    }
    resetWakeDetector()
    wakeBuffer?.close()
    if(wave==null)resetMonitoring()
   }
   val resetAtBoundary:()->Unit={resetWakeAudio()}
   fun reconcileWake(revision:Long,now:Long){
    if(revision==wakeScope&&(localWake!=null||!wakeRequired||now<wakeRetryAt||retiredWake?.finished==false))return
    val wakeSettings=settings.all
    val preferenceRevision=wakeSettings[LocalWakeAccess.STANDBY_REVISION] as? String
    val enabled=!cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled&&enrollment==null&&
     LocalWakeAccess.acceptsCapture(wakeSettings[LocalWakeAccess.SETTING] as? String)
    if(wakeRequired||enabled){resetWakeAudio();roll.clear()}
    wakeRequired=enabled
    if(revision!=wakeScope){wakeFailures=0;wakeHealthySince=null}
    wakeScope=revision
    wakePreferenceRevision=preferenceRevision
    localWake?.let{it.close();retiredWake=it}
    localWake=null
    runCatching{wakeVad?.close()}
    wakeVad=null
    wakeBuffer=null
    wakeManualPreRoll=if(enabled){{ShortArray(0)}}else null
    if(!enabled||retiredWake?.finished==false)return
    unavailableWakeScope.set(-1L)
    wakeVad=try{AndroidVad(40,60)}catch(_:LinkageError){null}catch(_:Exception){null}
    localWake=if(wakeVad!=null){
     wakeBuffer=WakeQuestionCapture(settings.getInt("pre_roll_seconds",2).coerceIn(0,5))
     fun whileWakeAllowed(action:()->Unit){
      wakeScopeEpoch.ifCurrent(revision){
       if(running&&CaptureStatus.service.get()==ownerId&&settings.getLong("generation",0)==wakeGeneration&&
          LocalWakeAccess.acceptsCapture(settings.getString(LocalWakeAccess.SETTING,null))&&
          WakeReplyAudio.exclusion(ownerId)?.permitsWakeDetection(drainedWakeReply.get())!=false&&
          !cn.anran.aiassistant.direct.maintenance.OperationGate.busy)action()
      }
     }
     LocalWakeDetector(openEngine={SherpaWakeWordEngine(assets)},onWake={match->whileWakeAllowed{
      if(LocalWakeAccess.authorizesIdleQuestion(settings.all,CaptureStatus.state.value.mode,standbyStartToken,preferenceRevision)&&
         pendingWake.compareAndSet(null,match)){
       if(match.firstToken!=null&&match.lastToken!=null)WakeQuestionDispatch.app.revoke(wakeQuestionPermit.getAndSet(null))
       CaptureStatus.lastWakeDetection.value=CaptureStatus.WakeDetection(wakeGeneration,System.currentTimeMillis())
      }
     }},onUnavailable={wakeScopeEpoch.ifCurrent(revision){unavailableWakeScope.set(revision)}},onMeetingWake={match,anchor->
      whileWakeAllowed{
       val current=CaptureStatus.state.value
       if(current.mode=="ACTIVE"&&current.logicalId==anchor.logical&&meetingWakeEpoch.version==anchor.captureRevision)
        CaptureStatus.lastWakeDetection.value=CaptureStatus.WakeDetection(wakeGeneration,System.currentTimeMillis())
       if(current.mode=="ACTIVE"&&current.logicalId==anchor.logical&&meetingWakeEpoch.version==anchor.captureRevision&&anchor.streamEpoch!=null)
        anchor.locate(match)?.let{
         WakeQuestionDispatch.app.revoke(wakeQuestionPermit.getAndSet(null))
         CaptureStatus.localWake.tryEmit(LocalWakeObservation(ownerId,wakeGeneration,revision,it,
          airtableVisibility=LibraryAccess.visibility.value))
        }
      }
     })
    }else null
    if(wakeVad==null)noteWakeFailure(now,20_000)
    wakeManualPreRoll=if(localWake!=null) {{
     val decoded=localWake?.decodedThrough?.get()?:-1
     if(wakeScope!=wakeScopeEpoch.version||unavailableWakeScope.get()==wakeScope)ShortArray(0)
     else wakeBuffer?.manualPreRoll(decoded,pendingWake.get())?:ShortArray(0)
    }}else {{ShortArray(0)}}
   }
   var lastInputTopology=emptySet<String>()
   var awaitingReturn=callReturn!=null
   try {
    vad=AndroidVad()
    wakeCaptureBoundary=resetAtBoundary
    val frame=ShortArray(320)
    data class InputClockRead(val reply:MeetingReplyCapture,val route:Long,val sample:AudioFrameTime?,val time:AudioFrameTime?,val continuity:Any)
    val captureTimestamp=AudioTimestamp()
    var inputFramesRead=0L
    var clockRoute=0L
    var timingReply:MeetingReplyCapture?=null
    var lastInputTimestampPoll:Long?=null
    val inputTimestamp=AtomicReference<InputClockRead?>()
    val maskedQuestionFrame=ShortArray(320)
    val started=SystemClock.elapsedRealtime();var lastHealth=started-1000;var lastWake=started;var lastView=0L;var observedRoute:Int?=audio.routedDevice?.id;var availableSpace=filesDir.usableSpace;var lastCheckpoint=started
    var routeSince=started;var settledAfter=started;var lastRouteCheck=started-250
    val initialInputs=AudioInputs.devices(manager).map(AudioInputs::endpoint);lastInputTopology=initialInputs.map{it.id.toString()+":"+InputPolicy.key(it)}.toSet()
    var inputSignature=signature(initialInputs);var requestedPreference=inputPreference() to inputPriorities();var switchPending=false
    fun resetInputClock(){clockRoute++;inputTimestamp.set(null);lastInputTimestampPoll=null}
    fun switching(now:Long){synchronized(lock){
     resetWakeAudio();systemAudio.idle();openGap("INPUT_SWITCH")
     if(hadAudioForNotice&&enrollment==null)waitingNotice()
     roll.clear();inputRecovery.discontinuity()
    };CaptureStatus.state.update{it.copy(receiving=false,inputLevel=0f)};resetInputClock();switchPending=true;routeSince=now;settledAfter=now+120}
    while(running){
     var count=0
     val frameConsent=speech.consent.epoch
     val readBegan=SystemClock.elapsedRealtime()
     while(running&&count<320){val got=audio.read(frame,count,320-count,AudioRecord.READ_BLOCKING);if(got<=0)throw CaptureReadFailure(got);count+=got}
     if(!running)break
     inputFramesRead+=count
     val now=SystemClock.elapsedRealtime()
     lastReadElapsed=now
     interruption?.let{throw CaptureFailure(it)}
     if(now-lastHealth>=1000){
      lastHealth=now
      availableSpace=filesDir.usableSpace;telemetry.storage(availableSpace)
      if(availableSpace<32L*1024*1024)throw CaptureFailure("LOW_STORAGE")
      if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)throw CaptureFailure("PERMISSION_LOST")
      if(callOccupiesInput(manager.mode))throw CaptureFailure("CALL_OCCUPIED")
      if(Build.VERSION.SDK_INT>=29&&audio.activeRecordingConfiguration?.isClientSilenced==true)throw CaptureFailure("SYSTEM_SILENCED")
     }
     if(now-lastWake>=60000){wake.acquire(120000);lastWake=now}
     if(now-lastCheckpoint>=300000){lastCheckpoint=now;telemetry.checkpoint((now-lastReadElapsed).coerceAtLeast(0),wake.isHeld)}
     if(now-lastRouteCheck>=250){
      lastRouteCheck=now;val inputs=AudioInputs.devices(manager).map(AudioInputs::endpoint);val choices=InputPolicy.choices(inputs)
      lastInputTopology=inputs.map{it.id.toString()+":"+InputPolicy.key(it)}.toSet()
      val nextSignature=signature(inputs)
      if(inputSignature!=nextSignature){
       val preference=inputPreference() to inputPriorities()
       if(preference!=requestedPreference)rejected.clear() else rejected.retainAll(choices.map{it.key}.toSet())
       requestedPreference=preference;inputSignature=nextSignature
      }
      val next=runCatching{InputPriorityPolicy.choose(inputPreference(),inputPriorities(),choices,rejected)}.getOrElse{throw CaptureFailure("INPUT_UNAVAILABLE")}
      if(next!=desired){
       if(enrollment!=null)throw CaptureFailure("INPUT_ROUTE_MISMATCH") // Never splice different inputs into one reviewed voice sample.
       switching(now);desired=next;desiredLabel=choices.firstOrNull{it.key==next}?.label?:"手机内置麦克风"
       if(!select(next)){rejected+=next;if(next=="builtin")throw CaptureFailure("INPUT_REJECTED");lastRouteCheck=now-250}
       CaptureStatus.state.update{it.copy(inputRequest=desiredLabel,warning="正在切换录音输入；未确认的帧不保存或送云，缺口将记录")}
       telemetry.input(desired,audio.routedDevice);continue
      }
     }
     val actual=audio.routedDevice
     if(actual?.id!=observedRoute){synchronized(lock){resetWakeAudio();roll.clear()};resetInputClock();observedRoute=actual?.id;telemetry.input(desired,actual)}
     if(actual?.let{InputPolicy.key(AudioInputs.endpoint(it))}!=desired){
      if(!switchPending){if(enrollment!=null&&(wave?.samples?:0)>0)throw CaptureFailure("INPUT_ROUTE_MISMATCH");switching(now);select(desired)}
      if(now-routeSince>=BluetoothMicPolicy.settleMillis(desired)){if(desired=="builtin")throw CaptureFailure("INPUT_ROUTE_MISMATCH");rejected+=desired;lastRouteCheck=now-250}
      if(now-lastView>=250){lastView=now;CaptureStatus.state.update{it.copy(input=InputPolicy.actualLabel(actual?.let(AudioInputs::endpoint)),warning="等待实际麦克风路由；逻辑对话保持，尚未保存或发送切换帧")}}
      continue
     }
     if(now<settledAfter)continue
     switchPending=false
     val possibleTiming=WakeReplyAudio.exclusion(ownerId)?.takeIf{it.through==Long.MAX_VALUE&&!it.releaseFailed}?.meeting
     val clockNow=if(possibleTiming!=null)System.nanoTime()else 0L
     if(possibleTiming!==timingReply){timingReply=possibleTiming;resetInputClock()}
     if(possibleTiming!=null&&lastInputTimestampPoll?.let{clockNow-it<80_000_000}!=true&&clockSampleInFlight.compareAndSet(false,true)){
      lastInputTimestampPoll=clockNow
      val requestedRoute=clockRoute
      CoroutineScope(Dispatchers.IO).launch{
       try{
        val window=WakeReplyAudio.exclusion(ownerId)
        if(!running||record!==audio||window==null||window.meeting!==possibleTiming||
           window.through!=Long.MAX_VALUE||window.releaseFailed)return@launch
        val read=runCatching{
         if(audio.getTimestamp(captureTimestamp,AudioTimestamp.TIMEBASE_MONOTONIC)==AudioRecord.SUCCESS)
          AudioFrameTime(captureTimestamp.framePosition,captureTimestamp.nanoTime).takeIf{it.freshAt(System.nanoTime())} else null
        }.getOrNull()
        val snapshot=inputTimestamp.get()
        val prior=snapshot?.takeIf{it.reply===possibleTiming&&it.route==requestedRoute}
        val time=read?.takeIf{prior?.sample?.let{previous->it.follows(previous,16_000)}==true}
        val continuity=if(prior?.time!=null&&time!=null)prior.continuity else Any()
        inputTimestamp.compareAndSet(snapshot,InputClockRead(possibleTiming,requestedRoute,read,time,continuity))
       }finally{clockSampleInFlight.set(false)}
      }
     }
     synchronized(lock){
      if(!running||sealReviewRequired)return@synchronized
      if(callOccupiesInput(manager.mode))throw CaptureFailure("CALL_OCCUPIED")
      if(availableSpace<32L*1024*1024)throw CaptureFailure("LOW_STORAGE")
      if(awaitingReturn){
       if(callReturn==null||callWait!==callReturn)return@synchronized
       val gate=cn.anran.aiassistant.direct.maintenance.OperationGate
       if(destroyed||gate.busy||callReturn.epoch!=gate.epoch.get()||callReturn.context.generation!=settings.getLong("generation",0))throw CaptureFailure("ERROR")
       if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)throw CaptureFailure("PERMISSION_LOST")
       if(manager.mode!=AudioManager.MODE_NORMAL)throw CaptureFailure("CALL_RETURN_BUSY")
       if(Build.VERSION.SDK_INT>=29){
        val config=audio.activeRecordingConfiguration
        if(config==null&&now-started<3000)return@synchronized
        if(config==null)throw CaptureFailure("INPUT_UNAVAILABLE")
        if(config.isClientSilenced)throw CaptureFailure("SYSTEM_SILENCED")
       }
       if(callReturn.context.active){policy.resume(now);begin(callReturn.context.logical,continuing=true)}
       else CaptureStatus.state.value=CaptureView(listeningIntent.afterConversation(),inputRequest=desiredLabel,automaticListening=listeningIntent.automatic)
       callWait=null;awaitingReturn=false
      }
      val acceptedAt=CaptureClock.now()
      micThrough+=frame.size
      // Wake detection receives the validated microphone frame before mixing system playback.
      var wakeSpeech=false
      var decodeWakeFrame=false
      val replyWindow=WakeReplyAudio.exclusion(ownerId)
      val meetingPlayback=replyWindow?.meeting
      if(replyWindow?.releaseFailed==true&&meetingPlayback==null)throw CaptureFailure("MIC_STOP_PENDING")
      val assistantOutput=wakeReplyDrain.excludes(replyWindow,now,frame.size)
      // Keep waking on the microphone while a private headset plays. Loudspeaker audio
      // remains masked so the assistant's own words cannot wake another question.
      val headsetWake=assistantOutput&&replyWindow?.permitsWakeInput()==true
      val opaqueReply=assistantOutput&&!headsetWake
      drainedWakeReply.set(replyWindow.takeUnless{assistantOutput})
      val excludeRecordingAudio=assistantOutput&&meetingPlayback==null
      val acknowledgement=assistantOutput&&replyWindow?.acknowledgement==true&&wave==null
      val speech=!excludeRecordingAudio&&vad.isSpeech(frame)
      val currentConsent=this@CaptureService.speech.consent.epoch
      if(wave==null && currentConsent!==monitoringConsent){
       resetMonitoring()
       monitoringConsent=currentConsent
      }
      val monitoring=frameConsent!=null && frameConsent===currentConsent &&
       wave==null && enrollment==null && listeningIntent.automatic &&
       !assistantOutput && currentOutput==null && now>=suppressUntil && !destroyed &&
       CaptureStatus.service.get()==ownerId && settings.getLong("generation",0)==wakeGeneration &&
       !cn.anran.aiassistant.direct.maintenance.OperationGate.busy
      if(!monitoring && ordinaryEvidence!=null)resetMonitoring()
      val confirmation=if(monitoring && speechRetry.canTry(now)){
       try{
        val detector=ordinaryEvidence?:AutomaticStartDetector.open(assets).also{ordinaryEvidence=it}
        detector.observe(frame,micThrough).also{speechRetry.healthy(now)}
       }catch(_:LinkageError){evidenceFailed(now);null}
       catch(_:Exception){evidenceFailed(now);null}
       catch(_:OutOfMemoryError){evidenceFailed(now);null}
      }else null
      if(wave==null)pendingDiscussionAudio.get()?.append(frame,micThrough,voiced=!assistantOutput&&speech)
      if(speech)CaptureStatus.lastHumanSpeech=now
      if(assistantOutput&&!wakeOutputMasked||opaqueReply&&!wakeOutputOpaque){
       if(acknowledgement)resetWakeDetector()else resetWakeAudio(cancelQuestion=false)
      }
      wakeOutputMasked=assistantOutput
      wakeOutputOpaque=opaqueReply
      if(excludeRecordingAudio&&wave!=null&&enrollment==null){
       openGap("LOCAL_OUTPUT",moment=acceptedAt)
       if(now-lastHeartbeat>=1000)heartbeat(acceptedAt)
       return@synchronized
      }
      val openWave=wave
      if(openWave!=null&&enrollment==null&&RotationPolicy.shouldRotate(openWave.samples,frame.size,rotationMinutes)){
       val group=logicalId!!;finish("ROTATED",preservePolicy=true)
       begin(group,continuing=true,precedingReply=meetingPlayback.takeIf{assistantOutput})
      }
      if((!assistantOutput||headsetWake)&&currentOutput==null&&!cn.anran.aiassistant.direct.maintenance.OperationGate.busy){
       reconcileWake(wakeScopeEpoch.version,now)
       localWake?.let{detector->
        wakeSpeech=try{wakeVad?.isSpeech(frame)==true}catch(_:LinkageError){unavailableWakeScope.set(wakeScope);false}catch(_:Exception){unavailableWakeScope.set(wakeScope);false}
        if(unavailableWakeScope.get()!=wakeScope){
         if(detector.ready&&now>=wakeQuietUntil){
          if(wakeLastOfferedThrough!=micThrough-frame.size){
           lastDetectorVoice=null
           wakeLead.forEach{it.fill(0)}
           wakeLead.clear()
          }
          val previous=lastDetectorVoice
          val phraseLead=if(wakeSpeech&&(previous==null||micThrough-frame.size-previous>=WakeQuestionCapture.NEW_PHRASE_QUIET))wakeLead.toList()else null
          if(wakeSpeech)lastDetectorVoice=micThrough
          val meeting=wave?.takeIf{enrollment==null}?.let{
           val recording=sessionId!!
           MeetingWakeAnchor(recording,logicalId!!,micThrough,it.samples+frame.size,meetingWakeEpoch.version,
            this@CaptureService.speech.wakeSourceEpoch(recording,it.samples))
          }
          decodeWakeFrame=detector.offer(frame,micThrough,phraseLead,meeting)
          if(!decodeWakeFrame)unavailableWakeScope.set(wakeScope)
          else{
           wakeLastOfferedThrough=micThrough
           wakeLead.addLast(frame.copyOf())
           if(wakeLead.size>8)wakeLead.removeFirst().fill(0)
          }
         }
        }
        if(unavailableWakeScope.get()==wakeScope){
         resetWakeAudio();detector.close();retiredWake=detector;localWake=null;wakeBuffer=null
         runCatching{wakeVad?.close()};wakeVad=null
         wakeQuietUntil=now+700;noteWakeFailure(now,2_000)
        }else if(detector.ready){
         val since=wakeHealthySince?:now.also{wakeHealthySince=it}
         if(now-since>=60_000)wakeFailures=0
        }
       }
      }
      if(wave!=null){
       // The UI may open a new WAV while AudioRecord.read is blocked across consent changes.
       if(this@CaptureService.speech.consent.predatesRecording(frameConsent,recordingConsent))return@synchronized
       CaptureStatus.wakeListening.compareAndSet(listeningToken,null)
       pendingWake.set(null)
       wakeBuffer?.close()
       wakeQuestionJob?.cancel()
       wakeQuestionJob=null
       val capturesSystemAudio=enrollment==null&&settings.getBoolean(SystemAudioMix.PREFERENCE,false)&&
        !cn.anran.aiassistant.direct.maintenance.OperationGate.busy&&systemAudio.authorized(settings.getLong("generation",0))
       val systemSpeech=capturesSystemAudio&&systemAudio.mix(frame)
       val at=wave!!.samples;wave!!.append(frame,frame.size)
       SampleAuditionExposure.written(this, wave!!, readBegan, frame.size, auditionBufferFrames)
       val playbackRecording=sessionId
       if(playbackRecording!=null&&enrollment==null&&assistantTailPrefix?.end==null){
        val group=checkNotNull(logicalId)
        val latest=WakeReplyAudio.exclusion(ownerId)
        val tailReply=AssistantTailPrefix.replyForFrame(group,playbackRecording,replyWindow,assistantOutput,latest){
         wakeReplyDrain.excludes(it,now,frame.size)
        }
        updateAssistantTail(group,playbackRecording,tailReply,at,acceptedAt)
       }
       if(assistantOutput&&playbackRecording!=null&&meetingPlayback?.track(logicalId,playbackRecording,at,wave!!.samples)==true){
        if(meetingPlayback===possibleTiming){
         val reading=inputTimestamp.get()?.takeIf{it.reply===meetingPlayback&&it.route==clockRoute}
         val continuity=reading?.continuity
         meetingPlayback.observeInput(playbackRecording,inputFramesRead-count,inputFramesRead,reading?.time,clockNow,
          allowReduction=false,inputCurrent={continuity!=null&&inputTimestamp.get()?.continuity===continuity},
          sampleStart=at)
        }
        activeDiscussion?.takeIf{it.applies(logicalId,wakeGeneration)}?.played(playbackRecording,wave!!.samples,at)
       }
       markFrameAccepted(acceptedAt,at)
       if(enrollment!=null){if(wave!!.samples>=15L*16000||enrollmentPreview?.result?.isActive==false){finish("VOICE_SAMPLE");running=false;CaptureJournal.clearLease(this);Handler(mainLooper).post{removeCaptureNotice();stopSelf()}}}
       else {this@CaptureService.speech.offer(frame,frame.size,at,speech||systemSpeech);if(speech)policy.speech(now);if(shouldEndForSilence(now,logicalId))finish("AUTO_SILENCE")}
      }
      else{
       markFrameAccepted(acceptedAt,null)
       if(enrollment==null&&listeningIntent.keepsMicrophone&&(!assistantOutput||acknowledgement||headsetWake)){
        val capture=wakeBuffer
        if(!wakeRequired){
         if(monitoring){
          roll.append(frame)
          if(confirmation!=null && ordinaryEvidence!=null && roll.retainsVote(micThrough-confirmation)){
           begin(automatic=true,confirmationLag=micThrough-confirmation)
          }
         }
        }else if(capture==null||(!decodeWakeFrame&&!acknowledgement)){
         resetMonitoring()
        }else{
         val qualified=confirmation!=null && ordinaryEvidence!=null && !capture.interceptsOrdinaryVoice
         val decoded=localWake?.decodedThrough?.get()?:-1
         val input=if(acknowledgement)maskedQuestionFrame else frame
         val decision=capture.accept(input,micThrough,wakeSpeech,pendingWake.getAndSet(null),qualified,decoded,
          raw=frame.takeIf{acknowledgement},allowOrdinaryStart=pendingDiscussionAudio.get()?.pending()!=true)
         if(capture.listeningForQuestion)CaptureStatus.wakeListening.compareAndSet(null,listeningToken)
         else CaptureStatus.wakeListening.compareAndSet(listeningToken,null)
         when(decision){
          WakeQuestionCapture.Decision.Waiting->if(capture.interceptsOrdinaryVoice)resetMonitoring()
          is WakeQuestionCapture.Decision.OpenConversation->begin(automatic=true,preparedAudio=decision.audio)
          is WakeQuestionCapture.Decision.Acknowledge->{
           wakeQuestionJob?.cancel()
           wakeQuestionJob=acknowledgeWake(decision.permit,wakeGeneration,wakeScope,wakePreferenceRevision)
          }
          is WakeQuestionCapture.Decision.Ask->{
           resetMonitoring()
           wakeQuestionJob?.cancel()
           val handoff=DiscussionAudioHandoff(decision.raw,decision.bridge,decision.through,decision.wakeStart,decision.wakeEnd)
           decision.raw.fill(0);decision.bridge.fill(0)
           pendingDiscussionAudio.getAndSet(handoff)?.close()
           wakeQuestionJob=recognizeWakeQuestion(decision.audio,wakeGeneration,wakeScope,wakePreferenceRevision,handoff)
          }
         }
        }
       }
      }
      if(now-lastHeartbeat>=1000)heartbeat(lastAccepted!!)
      if(now-lastView>=250&&running){
       lastView=now
       val peak=frame.maxOf{ kotlin.math.abs(it.toInt()) }/32768f
       val samples=wave?.samples?:0
       val elapsed=if(wave!=null)conversationClock.elapsed(logicalId,samples)else 0L
       val decoderReady=localWake?.ready==true
       CaptureStatus.state.update{it.copy(capturedSamples=samples,conversationSamples=elapsed,input=InputPolicy.actualLabel(audio.routedDevice?.let(AudioInputs::endpoint)),warning=when{availableSpace<128L*1024*1024->"本机可用空间少于128 MiB，请尽快封口导出；不会自动删除唯一录音";speechRetry.unavailable&&wave==null&&listeningIntent.automatic->"自动起录不可用，可手动开始对话";else->null},receiving=true,inputLevel=peak,wakeReady=decoderReady&&now>=wakeQuietUntil,wakeUnavailable=wakeRequired&&!decoderReady&&wakeFailures>0)}
      }
     }
     if(!running||sealReviewRequired)continue
     OutputIsolation.broker.claim(outputCapture(),ownerId)?.let{lease->Handler(mainLooper).post{beginOutput(lease)}}
    }
   }catch(e:Exception){synchronized(lock){if(running){
    val inputs=runCatching{AudioInputs.devices(manager).map(AudioInputs::endpoint)}.getOrNull()
    val topologyChanged=inputs!=null&&(inputs.map{it.id.toString()+":"+InputPolicy.key(it)}.toSet()!=lastInputTopology||inputs.none{InputPolicy.key(it)==desired})
    if(!awaitingReturn&&e is CaptureReadFailure&&interruption==null&&enrollment==null&&currentOutput==null){
     val safe=runCatching{requireRecoveryEnvironment();check(Build.VERSION.SDK_INT<29||!runCatching{audio.activeRecordingConfiguration?.isClientSilenced==true}.getOrDefault(false))}.isSuccess
     val context=if(wave!=null)InputRecoveryContext(settings.getLong("generation",0),logicalId,sessionId,wave?.samples,listeningIntent.automatic,policy.automaticEnd,settings.getLong("context_revision",0),wakeStandby=listeningIntent.wakeOnly)else if(listeningIntent.keepsMicrophone)idleRecoveryContext(settings.getLong("generation",0),settings.getLong("context_revision",0))else null
     context?.let{c->recoveryPlan=inputRecovery.reserve(SystemClock.elapsedRealtime(),c,e.result,topologyChanged,safe,false,desired,bluetoothRouteFailed=BluetoothMicPolicy.isBluetooth(desired))}
     if(recoveryPlan!=null){
      running=false
      val sealed=runCatching{
       val nextWake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AiAssistant:InputRecovery").apply{setReferenceCounted(false);acquire(InputRecoveryPolicy.RELEASE_WAIT_MS+1000)}
       releaseInputRecoveryWake();inputRecoveryWake=recoveryPlan!!.wakeId to nextWake
       openGap("INPUT_SWITCH");finish("INPUT_SWITCH",preservePolicy=true)
      }.isSuccess
      if(!sealed){inputRecovery.cancel();releaseInputRecoveryWake();recoveryPlan=null}else{
       roll.clear();telemetry.health("INPUT_SWITCH")
       waitingNotice()
       CaptureStatus.state.value=CaptureView("AUDIO_INTERRUPTED",input="设备恢复中，当前未采集",capturedSamples=recoveryPlan!!.context.samples?:0,inputRequest=desiredLabel,logicalId=recoveryPlan!!.context.logical,warning="录音对象失效，正在释放旧麦克风并尝试恢复；缺口已记录",automaticListening=listeningIntent.automatic,automaticEnd=policy.automaticEnd,inputRecovering=true,conversationSamples=conversationClock.elapsed(recoveryPlan!!.context.logical))
      }
     }
    }
    if(recoveryPlan==null){
     val reason=interruption?:(e as? CaptureFailure)?.code?:"CAPTURE_GAP"
     val observed=reason=="CALL_OCCUPIED"||runCatching{callOccupiesInput(manager.mode)}.getOrDefault(false)
     val wait=if(awaitingReturn&&callReturn!=null){
      running=false
      val transient=e is CaptureReadFailure||reason in setOf("SYSTEM_SILENCED","CALL_OCCUPIED","CALL_RETURN_BUSY","INPUT_UNAVAILABLE")
      if(observed)callReturn.observe(AudioManager.MODE_IN_CALL,SystemClock.elapsedRealtime())
      else if(e is CaptureReadFailure&&interruption==null){
       val safe=runCatching{manager.mode==AudioManager.MODE_NORMAL&&(Build.VERSION.SDK_INT<29||audio.activeRecordingConfiguration?.isClientSilenced!=true)}.getOrDefault(false)
       callReturn.rejectBluetoothRead(desired,e.result,safe)
      }
      val again=transient&&callWait===callReturn&&when {
       observed -> true
       reason=="SYSTEM_SILENCED" -> {callReturn.stillSilenced(SystemClock.elapsedRealtime());true}
       else -> callReturn.retryAfterRelease()
      }
      if(!again)callWait=null
      again
     }else runCatching{(reason=="SYSTEM_SILENCED"||reason=="CALL_OCCUPIED"||e is CaptureReadFailure&&observed)&&holdForCall(observed)}.getOrDefault(false)
     if(!wait){running=false;terminalReason=reason;telemetry.health(reason);finishInterrupted(reason,desiredLabel)}
    }
   }}}
   finally {if(wakeCaptureBoundary===resetAtBoundary)wakeCaptureBoundary=null;revokeWakeQuestion();localWake?.close();wakeBuffer?.close();wakeQuestionJob?.cancel();wakeLead.forEach{it.fill(0)};runCatching{wakeVad?.close()};runCatching{ordinaryEvidence?.close()};runCatching{vad?.close()};if(Build.VERSION.SDK_INT>=29&&callback!=null)runCatching{audio.unregisterAudioRecordingCallback(callback)};runCatching{audio.stop()};transport.close();val released=runCatching{audio.release()}.isSuccess;runCatching{if(wake.isHeld)wake.release()};if(released){releasedRecord=audio;telemetry.lifecycle("CAPTURE_STOPPED");CaptureStatus.owner.compareAndSet(ownerId,null)}else telemetry.health("MIC_RELEASE_UNCONFIRMED");recoveryPlan?.let{plan->Handler(mainLooper).post{continueInputRecovery(plan,audio)}};terminalReason?.let{reason->Handler(mainLooper).post{if(record===audio&&!running&&inputRecovery.pending==null){telemetry.close(reason);removeCaptureNotice();stopSelf()}}}}
  },"direct-pcm").apply{start()}
 }
 private fun recordWakeUnavailable(){
  if(CaptureStatus.service.get()==ownerId&&running)telemetry.health("LOCAL_WAKE_MODEL_UNAVAILABLE")
 }
 private fun offerNamedDiscussion(stream:String,generation:Long,rows:List<Utterance>){
  val view=CaptureStatus.state.value
  val discussion=activeDiscussion?.takeIf{it.applies(view.logicalId,generation)}?:return
  if(!running||view.mode!="ACTIVE"||CaptureStatus.service.get()!=ownerId)return
  val playback=WakeReplyAudio.exclusion(ownerId)
  if(playback?.meeting!=null&&(playback.releaseFailed||playback.through>=SystemClock.elapsedRealtime()))return
  val candidates=rows.filter{it.recordingId==view.sessionId&&it.epoch==stream&&it.final&&!it.hidden&&
   it.overrideText==null&&TranscriptReducer.hasAudioAnchor(it)&&discussion.outsidePlayback(it.recordingId,it.startSample)&&
   discussion.followsOpening(it.recordingId,it.startSample)}.mapNotNull{row->
    val named=DiscussionAddress.question(row.rawText)
    val continuation=if(named==null)discussion.continuationFor(row)else null
    val addressed=named?:continuation?.let{DiscussionAddress.followUp(row.rawText)}
    addressed?.let{Triple(row,it,continuation)}
   }
  // An unambiguous exit in the same ASR batch takes priority over starting another cloud response.
  val row=candidates.filter{(candidate,_)->candidates.none{(other,_)->candidate.id!=other.id&&
   candidate.startSample<other.endSample&&other.startSample<candidate.endSample}}
   .sortedWith(compareBy<Triple<Utterance,String,DiscussionContinuation?>>{!MeetingDiscussionWording.ends(it.second)}.thenBy{it.first.startSample})
   .firstOrNull()?:return
  val (candidate,_,continuation)=row
  val origin=if(continuation==null)MeetingQuestionOrigin.NAMED else MeetingQuestionOrigin.CONTEXTUAL
  val position=MeetingWakeAnchor.Position(candidate.recordingId,discussion.logical,candidate.startSample,candidate.endSample,
   meetingWakeEpoch.version,stream,origin)
  CaptureStatus.localWake.tryEmit(LocalWakeObservation(ownerId,generation,wakeScopeEpoch.version,position,discussion,
   original=AssistantSourceEvidence(candidate.recordingId,candidate.id,candidate.revision),continuation=continuation))
 }
 private fun shouldEndForSilence(now:Long,logical:String?):Boolean = policy.shouldEnd(now)&&
  activeDiscussion?.applies(logical,settings.getLong("generation",0))!=true

 private fun closeAssistantDiscussion(expected:MeetingDiscussion?=null,explicit:Boolean=false){
  synchronized(lock){
   if(expected!=null&&activeDiscussion!==expected)return
   val prior=activeDiscussion
   activeDiscussion=null
   if(CaptureStatus.service.get()==ownerId)CaptureStatus.discussionLogical.value=null
   CaptureStatus.discussionSource.compareAndSet(namedDiscussionSource,null)
   discussionOpeningObserver?.cancel();discussionOpeningObserver=null
   if(prior!=null&&explicit)policy.speech(SystemClock.elapsedRealtime())
   if(prior!=null&&expected!=null&&!explicit)revokeWakeQuestion()
  }
 }

 private fun watchDiscussionOpening(discussion:MeetingDiscussion,question:MeetingWakeQuestion,source:kotlinx.coroutines.flow.Flow<List<Utterance>>){
  discussionOpeningObserver?.cancel()
  discussionOpeningObserver=CoroutineScope(Dispatchers.IO).launch{
   try{
    source.combine(store.speech().observeSpeakerConflict(question.utterance)){rows,conflict->
     conflict||!MeetingWakeQuestionResolver.current(question,rows)
    }.first{it}
   }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){/* Unavailable opening evidence cannot keep indefinite recording enabled. */}
   closeAssistantDiscussion(discussion)
  }
 }

 private suspend fun observeMeetingWake(observation:LocalWakeObservation){
  val position=observation.position
  val stream=position.streamEpoch?:return
  val revision=observation.scopeRevision
  fun current()=running&&observation.captureOwner==ownerId&&CaptureStatus.service.get()==ownerId&&
   settings.getLong("generation",0)==observation.dataGeneration&&wakeScopeEpoch.version==revision&&meetingWakeEpoch.version==position.captureRevision&&
   LocalWakeAccess.acceptsCapture(settings.getString(LocalWakeAccess.SETTING,null))&&settings.getBoolean("cloud_asr",false)&&
   !cn.anran.aiassistant.direct.maintenance.OperationGate.busy&&
   CaptureStatus.state.value.let{it.mode=="ACTIVE"&&it.logicalId==position.logical&&
    (position.origin==MeetingQuestionOrigin.KEYWORD||it.sessionId==position.recording&&
     observation.discussion?.let{expected->activeDiscussion===expected&&expected.applies(position.logical,observation.dataGeneration)&&
      expected.followsOpening(position.recording,position.start)}==true)}
  if(!current())return
  val sourceStart=position.start-MeetingWakeQuestionResolver.LEADING_ALLOWED
  val sourceUntil=position.start+MeetingWakeQuestionResolver.TIMING_TOLERANCE
  val sourceEnd=position.end-MeetingWakeQuestionResolver.TIMING_TOLERANCE
  val turns=store.meetingAssistant()
  val source=turns.sources(position.recording,stream,sourceStart,sourceUntil,sourceEnd)
  var published:MeetingWakeQuestion?=null
  val listeningToken=Any()
  CaptureStatus.wakeListening.value=listeningToken
  try{
   val question=withTimeoutOrNull(8_000){source.mapNotNull{rows->
    if(current())MeetingWakeQuestionResolver.resolve(position,rows)?.takeIf{candidate->
     observation.original?.let{candidate.matchesSource(it)}?:true
    }else null
   }.first()}?:return
   if(DiscussionAddress.passingRemark(question.text))return
   wakeScopeEpoch.ifCurrent(revision){meetingWakeEpoch.ifCurrent(position.captureRevision){
    if(current()){CaptureStatus.localMeetingQuestion.value=question;published=question}
   }}
   if(published==null)return
   CaptureStatus.wakeListening.compareAndSet(listeningToken,null)
   fun rowsNow()=turns.sourcesNow(position.recording,stream,sourceStart,sourceUntil,sourceEnd)
   fun continuationValid():Boolean{
    val bridge=observation.continuation?:return true
    val row=store.speech().row(question.utterance)?:return false
    val previous=store.speech().row(bridge.previous.utterance)?:return false
    val receipt=turns.reply(previous.id)?:return false
    if(DiscussionContinuation.from(receipt,previous)!=bridge||!bridge.accepts(row)||store.speech().speakerConflict(previous.id))return false
    val intervening=store.speech().timedFinalsForDraftRepair(position.recording,bridge.playedThrough,question.startSample)
    return bridge.isUninterrupted(intervening,row)
   }
   val destination=WakeAnswerProtocol.destination(question.text)
   var discussion=activeDiscussion?.takeIf{it.applies(position.logical,observation.dataGeneration)}
   fun verified()=store.runInTransaction<Boolean>{
    MeetingWakeQuestionResolver.current(question,rowsNow())&&!store.speech().speakerConflict(question.utterance)
   }
   if(destination==WakeQuestionDestination.PRIVATE_HISTORY){
    showMeetingQuestion(question,observation,::current,::verified,source){
     showWakeHistory(WakeQuestionView(question.utterance,question.text,destination),observation.dataGeneration,
      question.text,observation.airtableVisibility,it)
    }
    return
   }
   val publicSearch=destination==WakeQuestionDestination.LIVE_SEARCH
   val searchAllowed=settings.getBoolean("cloud_ai",false)&&settings.getBoolean(LocalWakeAccess.TEXT_SETTING,false)&&
    settings.getBoolean(LocalWakeAccess.SEARCH_SETTING,false)
   if(publicSearch&&(!searchAllowed||WakeSearchProtocol.keyword(question.text)==null)){
    showMeetingQuestion(question,observation,::current,::verified,source){publish->
     val state=if(searchAllowed)WakeSearchState.NEEDS_KEYWORD else WakeSearchState.NEEDS_PERMISSION
     if(publish(WakeQuestionView(question.utterance,question.text,destination,search=state)){true})delay(5_000)
    }
    return
   }
   var modelQuestion=question.text.takeIf{destination==WakeQuestionDestination.DIRECT||publicSearch}
   if(destination==WakeQuestionDestination.DISCUSSION){
    if(!verified())return
    synchronized(lock){
     if(!current())return
     if(MeetingDiscussionWording.ends(question.text)){
      discussion?.let{
       closeAssistantDiscussion(it,explicit=true)
       if(it.standalone&&logicalId==it.logical)finish("USER_ENDED")
      }
     }else if(MeetingDiscussionWording.starts(question.text)){
      if(discussion==null){
       discussion=MeetingDiscussion(question,observation.dataGeneration).also{
        activeDiscussion=it;CaptureStatus.discussionLogical.value=it.logical
        CaptureStatus.discussionSource.set(namedDiscussionSource);watchDiscussionOpening(it,question,source)
       }
      }
      modelQuestion=MeetingDiscussionWording.firstTopic(question.text)
     }
    }
   }
   modelQuestion?.let{modelText->
    fun textAuthorized()=settings.getBoolean("cloud_ai",false)&&settings.getBoolean(LocalWakeAccess.TEXT_SETTING,false)
    if(!textAuthorized()){
     showMeetingQuestion(question,observation,::current,::verified,source){publish->
      if(publish(WakeQuestionView(question.utterance,question.text,destination,textConsentRequired=true)){!textAuthorized()})delay(8_000)
     }
     return
    }
    val focus=if(publicSearch)null else SessionFocusCommand.parse(modelText)
    if(focus!=null){
     if(current()&&verified()&&textAuthorized()&&CaptureStatus.localMeetingQuestion.value==question){
      val ok=cn.anran.aiassistant.direct.cloud.StrategyAnalysis.get(applicationContext).setSessionFocus(question.position.logical,focus)
      val notice=if(!ok)"本场关注未更新" else if(focus.isBlank())"已恢复自动关注" else "本场将重点关注"+focus
      showMeetingQuestion(question,observation,::current,::verified,source){publish->
       if(publish(WakeQuestionView(question.utterance,question.text,destination,answer=notice),::textAuthorized))delay(3500)
      }
     }
     return
    }
    try{
     answerMeetingQuestion(question,observation.dataGeneration,revision,{current()&&
      CaptureStatus.localMeetingQuestion.value==question},source,::rowsNow,modelText,discussion,
      ::continuationValid,observation.continuation?.previous)
    }catch(cancelled:CancellationException){throw cancelled}
    catch(error:Exception){
     if(publicSearch){
      showMeetingQuestion(question,observation,::current,::verified,source){publish->
       if(publish(WakeQuestionView(question.utterance,question.text,destination,failed=true,search=WakeSearchState.UNVERIFIED)){
         textAuthorized()&&settings.getBoolean(LocalWakeAccess.SEARCH_SETTING,false)
        })delay(5_000)
      }
     }else if(!turns.contains(question.utterance)){
      val explanation=if(error.message=="WAKE_MEETING_CONTEXT_UNAVAILABLE")"暂时没有可用于这次回答的同场发言。" else null
      showMeetingQuestion(question,observation,::current,::verified,source){publish->
       if(publish(WakeQuestionView(question.utterance,question.text,destination,answer=explanation,failed=true),::textAuthorized))delay(5_000)
      }
     }
    }
   }
   if(CaptureStatus.localMeetingQuestion.value==question)withTimeoutOrNull(12_000){
    source.combine(store.speech().observeSpeakerConflict(question.utterance)){rows,conflict->
     !current()||conflict||!MeetingWakeQuestionResolver.current(question,rows)
    }.first{it}
   }
  }catch(cancelled:CancellationException){throw cancelled}
  catch(_:Exception){/* Existing real-time transcription continues independently. */}
  finally{CaptureStatus.wakeListening.compareAndSet(listeningToken,null);published?.let{CaptureStatus.localMeetingQuestion.compareAndSet(it,null)}}
 }
 private suspend fun showMeetingQuestion(question:MeetingWakeQuestion,observation:LocalWakeObservation,bound:()->Boolean,
   verified:()->Boolean,
   source:kotlinx.coroutines.flow.Flow<List<Utterance>>,
   show:suspend ((WakeQuestionView,()->Boolean)->Boolean)->Unit)=coroutineScope{
  val dispatch=WakeQuestionDispatch.app
  fun clear(){CaptureStatus.localQuestion.update{if(it?.request==question.utterance)null else it}}
  var started:WakeQuestionDispatch.Permit?=null
  if(!bound()||!verified())return@coroutineScope
  wakeScopeEpoch.ifCurrent(observation.scopeRevision){meetingWakeEpoch.ifCurrent(question.position.captureRevision){
   if(bound())started=dispatch.begin(::clear).also(wakeQuestionPermit::set)
  }}
  val permit=started?:return@coroutineScope
  val guard=launch{
   source.combine(store.speech().observeSpeakerConflict(question.utterance)){rows,conflict->
    conflict||!MeetingWakeQuestionResolver.current(question,rows)
   }.first{it}
   dispatch.revoke(permit)
  }
  fun publish(view:WakeQuestionView,allowed:()->Boolean):Boolean =
   bound()&&verified()&&runCatching{dispatch.submit(permit,{bound()&&allowed()}){
    CaptureStatus.localQuestion.value=view.copy(logicalId=question.position.logical)
   }}.isSuccess
  try{show(::publish)}finally{
   guard.cancel()
   dispatch.revoke(permit)
   wakeQuestionPermit.compareAndSet(permit,null)
  }
 }
 private suspend fun answerMeetingQuestion(question:MeetingWakeQuestion,generation:Long,scopeRevision:Long,
   bound:()->Boolean,source:kotlinx.coroutines.flow.Flow<List<Utterance>>,rowsNow:()->List<Utterance>,
   modelText:String,discussion:MeetingDiscussion?,phaseValid:()->Boolean,
   expectedPrevious:AssistantSourceEvidence?)=coroutineScope{
  val destination=WakeAnswerProtocol.destination(modelText)
  val publicSearch=destination==WakeQuestionDestination.LIVE_SEARCH
  check(publicSearch||destination==WakeQuestionDestination.DIRECT)
  fun current()=bound()&&(discussion==null||activeDiscussion===discussion)&&
   settings.getBoolean("cloud_ai",false)&&settings.getBoolean(LocalWakeAccess.TEXT_SETTING,false)&&
   (!publicSearch||settings.getBoolean(LocalWakeAccess.SEARCH_SETTING,false))
  val dispatch=WakeQuestionDispatch.app
  val turns=store.meetingAssistant()
  if(!current()||turns.contains(question.utterance))return@coroutineScope
  val meetingRows=if(MeetingContextPolicy.requested(modelText)){
   check(!publicSearch&&discussion!=null){"WAKE_MEETING_CONTEXT_UNAVAILABLE"}
   val recording=question.position.recording
   val after=discussion.opening.takeIf{it.position.recording==recording}?.endSample?:0
   MeetingContextPolicy.select(question,store.speech().timedFinalsForDraftRepair(
    recording,maxOf(after,question.startSample-MeetingContextPolicy.LOOKBACK),question.startSample),after){row->
    discussion.excerptOutsidePlayback(recording,row.startSample,row.endSample)&&!store.speech().speakerConflict(row.id)
   }.also{check(it.isNotEmpty()){"WAKE_MEETING_CONTEXT_UNAVAILABLE"}}
  }else emptyList()
  val selectedContext=meetingRows.map(MeetingContextExcerpt::from)
  val sentences=if(publicSearch)null else WakeReplySentences()
  fun meetingSourcesCurrent()=selectedContext.all { excerpt->
   val row=store.speech().row(excerpt.evidence.utterance)
   row!=null&&MeetingContextPolicy.eligible(row,question.position.recording,question.position.streamEpoch,question.startSample)&&
    MeetingContextExcerpt.from(row)==excerpt&&!store.speech().speakerConflict(row.id)&&
    discussion?.excerptOutsidePlayback(row.recordingId,row.startSample,row.endSample)==true
  }
  var active:WakeQuestionDispatch.Permit?=null
  wakeScopeEpoch.ifCurrent(scopeRevision){meetingWakeEpoch.ifCurrent(question.position.captureRevision){
   if(current())active=dispatch.begin {
    sentences?.cancel()
    CaptureStatus.localQuestion.update { if(it?.request==question.utterance)null else it }
   }.also(wakeQuestionPermit::set)
  }}
  val permit=active?:return@coroutineScope
  fun sourceValidNow()=MeetingWakeQuestionResolver.current(question,rowsNow())&&
   !store.speech().speakerConflict(question.utterance)&&phaseValid()&&meetingSourcesCurrent()
  fun priorSourceCurrent(turn:MeetingAssistantTurn):Boolean{
   val from=turn.wakeStartSample-MeetingWakeQuestionResolver.LEADING_ALLOWED
   val until=turn.wakeStartSample+MeetingWakeQuestionResolver.TIMING_TOLERANCE
   val end=turn.wakeEndSample-MeetingWakeQuestionResolver.TIMING_TOLERANCE
   return turn.logicalId==question.position.logical&&
    MeetingWakeQuestionResolver.hasCurrentSource(turn,turns.sourcesNow(turn.recordingId,turn.sourceEpoch,from,until,end))&&
    !store.speech().speakerConflict(turn.sourceId)&&
    MeetingContextPolicy.current(turn,store.speech()::row,store.speech()::speakerConflict)&&
    turn.hasCurrentContinuation(turns::reply,store.speech()::row){start,finish->
     store.speech().timedFinalsForDraftRepair(turn.recordingId,start,finish)
    }
  }
  val inheritedGuard=MutableStateFlow<List<MeetingAssistantTurn>>(emptyList())
  val guard=launch{
   source.combine(store.speech().observeSpeakerConflict(question.utterance)){rows,conflict->
    !current()||conflict||!MeetingWakeQuestionResolver.current(question,rows)||!phaseValid()||!meetingSourcesCurrent()
   }.combine(inheritedGuard){invalid,prior->invalid||!prior.all(::priorSourceCurrent)}.first{it}
   CaptureStatus.localMeetingQuestion.compareAndSet(question,null)
  }
  guard.invokeOnCompletion{dispatch.revoke(permit)}
  try{
   if(!sourceValidNow())return@coroutineScope
   if(!attemptedMeetingQuestions.add(question.utterance))return@coroutineScope
   if(attemptedMeetingQuestions.size>64)attemptedMeetingQuestions.remove(attemptedMeetingQuestions.first())
   val vault=ProviderVault(applicationContext)
   val stamp=if(discussion==null)null else vault.configurationStamp()?:return@coroutineScope
   fun openingStillCurrent():Boolean{
    val opening=discussion?.opening?:return true
    val position=opening.position
    val stream=position.streamEpoch?:return false
    val from=position.start-MeetingWakeQuestionResolver.LEADING_ALLOWED
    val until=position.start+MeetingWakeQuestionResolver.TIMING_TOLERANCE
    val end=position.end-MeetingWakeQuestionResolver.TIMING_TOLERANCE
    return MeetingWakeQuestionResolver.current(opening,turns.sourcesNow(position.recording,stream,from,until,end))&&
     !store.speech().speakerConflict(opening.utterance)
   }
   val previous=if(publicSearch)null else stamp?.let{discussion!!.currentContext(it,::priorSourceCurrent)}
   if(expectedPrevious!=null&&previous.orEmpty().none{it.turn.sourceEvidence==expectedPrevious})return@coroutineScope
   val inheritedSources=previous.orEmpty().discussionSources()
   inheritedGuard.value=inheritedSources
   val id=UUID.randomUUID().toString()
   dispatch.answering(permit)
   fun checkAnswerSources(){
    check(sourceValidNow()&&openingStillCurrent()){"WAKE_QUESTION_SOURCE_CHANGED"}
    check(stamp==null||(vault.configurationStamp()==stamp&&inheritedSources.all(::priorSourceCurrent))){"WAKE_DISCUSSION_SOURCE_CHANGED"}
   }
   val streamEcho=sentences?.let{StreamedReplyEcho(question.position.recording,question.utterance)}
   val capture=MeetingReplyCapture(question.position.logical,question.position.recording,streamEcho)
   val playbackEpoch=cn.anran.aiassistant.direct.maintenance.OperationGate.epoch.get()
   streamEcho?.let{AssistantEchoTranscript.observeStream(it,generation,playbackEpoch)}
   fun canSpeak()=current()&&dispatch.owns(permit)&&CaptureStatus.state.value.sessionId==question.position.recording&&
    !cn.anran.aiassistant.direct.maintenance.OperationGate.busy
   val voice=sentences?.let{stream->
    async(Dispatchers.IO){
     try{
      WakeReplyAudio.playStream(applicationContext,ownerId,generation,stream,permit,::canSpeak,capture,question.position.recording,
       verifyPhrase={store.runInTransaction{checkAnswerSources()}}){}
     }finally{
      val range=capture.observed()
      if(range!=null&&streamEcho!=null&&capture.echo!=null){
       val app=applicationContext
       AssistantEchoTranscript.publishStream(app,streamEcho,question.position.logical,range,generation,playbackEpoch)
       deadlines.postDelayed({
        AssistantEchoTranscript.publishStream(app,streamEcho,question.position.logical,range,generation,playbackEpoch)
       },800)
      }
     }
    }
   }
   val reply=try{
    WakeAnswerCloud.answer(applicationContext,id,generation,modelText,destination,permit,::current,previous,
     meetingRows.map(Utterance::rawText),onSentence=sentences?.let{it::offer}){forward->
     store.runInTransaction{checkAnswerSources();forward()}
    }.also{sentences?.finish()}
   }catch(cancelled:CancellationException){throw cancelled}
   catch(error:Exception){
    sentences?.cancel()
    voice?.await()
    dispatch.answered(permit)
    val failure=WakeQuestionView(question.utterance,question.text,destination,logicalId=question.position.logical).failedAnswer(error)
    val shown=runCatching{
     store.runInTransaction{
      checkAnswerSources()
      dispatch.submit(permit,::current){CaptureStatus.localQuestion.value=failure}
     }
    }.isSuccess
    if(shown)delay(5_000)
    return@coroutineScope
   }
   val turn=question.replied(reply.text,System.currentTimeMillis(),inheritedSources.map{it.sourceEvidence},expectedPrevious?.utterance).copy(
    publicSources=WakeSearchProtocol.packReferences(reply.sources),searchedAt=reply.searchedAt,
    meetingContext=MeetingContextExcerpt.encode(selectedContext))
   var saved=false
   cn.anran.aiassistant.direct.maintenance.OperationGate.shared{
    store.runInTransaction{
     val recording=store.recordings().find(turn.recordingId)
     if(recording!=null&&!recording.endReason.startsWith("VOICE_SAMPLE")&&
       recording.logicalId.ifBlank{recording.id}==turn.logicalId&&
       sourceValidNow()&&openingStillCurrent()&&inheritedSources.all(::priorSourceCurrent)){
      saved=dispatch.commitAnswer(permit,::current){turns.insert(turn)!=-1L}
     }
    }
   }
   if(saved){
    if(stamp!=null&&!publicSearch&&current())discussion?.remember(stamp,DiscussionExchange(turn,modelText,inheritedSources))
    discussion?.setContinuation(null)
    var interruption:CancellationException?=null
    val delivery=try{
     voice?.await()?:if(store.runInTransaction<Boolean>{sourceValidNow()&&openingStillCurrent()&&inheritedSources.all(::priorSourceCurrent)})
      WakeReplyAudio.playMeeting(applicationContext,ownerId,generation,turn.answer,permit,::canSpeak,capture)
     else WakeReplyAudioState.TEXT_ONLY
    }catch(cancelled:CancellationException){
     interruption=cancelled
     dispatch.revoke(permit)
     if(capture.began())WakeReplyAudioState.INTERRUPTED else WakeReplyAudioState.TEXT_ONLY
    }
    val result=when(delivery){
     WakeReplyAudioState.COMPLETE->"SENT"
     WakeReplyAudioState.INTERRUPTED->"INTERRUPTED"
     else->"TEXT_ONLY"
    }
    val position=capture.observed()?.takeUnless{result=="TEXT_ONLY"}
    val clockCounts=capture.timing.counts()
    if(clockCounts.frames>0&&current())telemetry.assistantClock(clockCounts,
     CaptureEventContext("ACTIVE",turn.recordingId,turn.logicalId,position?.end))
    if(position==null&&capture.began()&&discussion!=null)synchronized(lock){
     if(sessionId==turn.recordingId)wave?.samples?.let{discussion.unlocatedPlayback(turn.recordingId,it)}
    }
    // A same-generation backup may briefly occupy the gate after the turn was saved.
    cn.anran.aiassistant.direct.maintenance.OperationGate.queued(playbackEpoch){
     if(settings.getLong("generation",0)==generation){
      fun complete()=turns.completeDelivery(turn.sourceId,turn.createdAt,result,position?.start,position?.end)
      val receipt=position?.takeIf{result=="SENT"&&capture.echo!=null}?.let{
       turn.copy(delivery=result,playbackFrom=it.start,playbackUntil=it.end)
      }
      val (completed,filteredEcho)=if(receipt==null)complete() to false else runCatching{
       store.runInTransaction<Pair<Int,Boolean>>{
        val updated=complete()
        updated to (updated==1&&AssistantEchoTranscript.persist(store,receipt,generation,capture.echoEvidence.snapshot()))
       }
      }.getOrElse{complete() to false}
      if(filteredEcho)AssistantEchoTranscript.changed(applicationContext,turn.recordingId)
      if(completed==1&&receipt!=null){
       val epoch=cn.anran.aiassistant.direct.maintenance.OperationGate.epoch.get()
       val app=applicationContext
       deadlines.postDelayed({
        AssistantEchoTranscript.publish(app,receipt,generation,epoch,capture.echoEvidence.snapshot())
       },800)
      }
      if(completed==1&&discussion!=null&&stamp!=null&&!publicSearch&&current()&&result=="SENT"&&position!=null){
       val row=store.speech().row(turn.sourceId)
       if(row!=null&&vault.configurationStamp()==stamp)
        discussion.setContinuation(DiscussionContinuation.from(turn.copy(delivery="SENT",playbackFrom=position.start,
         playbackUntil=position.end),row))
      }
     }
    }
    interruption?.let{throw it}
   }
  }finally{
   sentences?.cancel()
   guard.cancel()
   dispatch.revoke(permit)
   wakeQuestionPermit.compareAndSet(permit,null)
  }
 }
 private fun revokeWakeQuestion(){
  if(CaptureStatus.service.get()==ownerId)CaptureStatus.wakeListening.value=null
  pendingDiscussionAudio.getAndSet(null)?.close()
  WakeQuestionDispatch.app.revoke(wakeQuestionPermit.getAndSet(null))
  meetingWakeEpoch.advance{if(CaptureStatus.service.get()==ownerId)CaptureStatus.localMeetingQuestion.value=null}
 }
 private fun acknowledgeWake(presence:WakePresencePermit,generation:Long,scopeVersion:Long,preferenceRevision:String?):Job{
  val mode=CaptureStatus.state.value.mode
  val standbyToken=standbyStartToken
  val dispatch=WakeQuestionDispatch.app
  val permit=dispatch.begin().also(wakeQuestionPermit::set)
  fun current()=presence.allowed()&&dispatch.owns(permit)&&running&&CaptureStatus.service.get()==ownerId&&
   wakeScopeEpoch.version==scopeVersion&&settings.getLong("generation",0)==generation&&
   !cn.anran.aiassistant.direct.maintenance.OperationGate.busy&&CaptureStatus.state.value.mode==mode&&
   LocalWakeAccess.authorizesIdleQuestion(settings.all,mode,standbyToken,preferenceRevision)
  val job=CoroutineScope(Dispatchers.IO).launch{
   if(current())WakeReplyAudio.acknowledge(applicationContext,ownerId,generation,permit,::current)
  }
  job.invokeOnCompletion{dispatch.revoke(permit);wakeQuestionPermit.compareAndSet(permit,null)}
  return job
 }
 private fun recognizeWakeQuestion(pcm:ShortArray,generation:Long,scopeVersion:Long,preferenceRevision:String?,
                                   handoff:DiscussionAudioHandoff):Job{
  val mode=CaptureStatus.state.value.mode
  val standbyToken=standbyStartToken
  val id=UUID.randomUUID().toString()
  val initialAirtableVisibility=LibraryAccess.visibility.value
  val dispatch=WakeQuestionDispatch.app
  val sentences=WakeReplySentences()
  fun clearView(){CaptureStatus.localQuestion.update{if(it?.request==id)null else it}}
  val permit=dispatch.begin{sentences.cancel();clearView()}.also(wakeQuestionPermit::set)
  val gate=cn.anran.aiassistant.direct.maintenance.OperationGate
  val epoch=gate.epoch.get()
  fun current()=running&&CaptureStatus.service.get()==ownerId&&wakeScopeEpoch.version==scopeVersion&&
   settings.getLong("generation",0)==generation&&gate.epoch.get()==epoch&&!gate.busy&&
   settings.getBoolean("cloud_asr",false)&&CaptureStatus.state.value.mode==mode&&
   LocalWakeAccess.authorizesIdleQuestion(settings.all,mode,standbyToken,preferenceRevision)
  fun publish(view:WakeQuestionView,allowed:()->Boolean={true})=
   runCatching{dispatch.submit(permit,{current()&&allowed()}){CaptureStatus.localQuestion.value=view}}.isSuccess
  val job=CoroutineScope(Dispatchers.IO).launch{
   try{
    if(!publish(WakeQuestionView(id)))return@launch
    val recognized=WakeQuestionSpeech.recognize(applicationContext,id,generation,pcm,permit,::current)
    pcm.fill(0)
    if(recognized==null)return@launch
    val text=recognized.question
    if(DiscussionAddress.passingRemark(text))return@launch
    val destination=WakeAnswerProtocol.destination(text)
    if(destination==WakeQuestionDestination.DISCUSSION&&MeetingDiscussionWording.starts(text)){
     if(startStandaloneDiscussion(handoff,recognized){current()&&dispatch.owns(permit)})return@launch
     if(publish(WakeQuestionView(id,text,destination,failed=true)))delay(5_000)
     return@launch
    }
    pendingDiscussionAudio.compareAndSet(handoff,null)
    handoff.close()
    val ready=WakeQuestionView(id,text,destination)
    if(destination==WakeQuestionDestination.PRIVATE_HISTORY){
     showWakeHistory(ready,generation,text,initialAirtableVisibility,::publish)
     return@launch
    }
    val textApproved=settings.getBoolean("cloud_ai",false)&&settings.getBoolean(LocalWakeAccess.TEXT_SETTING,false)
    val publicSearch=destination==WakeQuestionDestination.LIVE_SEARCH
    val modelRequest=destination==WakeQuestionDestination.DIRECT||publicSearch
    val routeApproved=textApproved&&(!publicSearch||settings.getBoolean(LocalWakeAccess.SEARCH_SETTING,false))
    if(publicSearch&&(!routeApproved||WakeSearchProtocol.keyword(text)==null)){
     val outcome=if(routeApproved)WakeSearchState.NEEDS_KEYWORD else WakeSearchState.NEEDS_PERMISSION
     if(publish(ready.copy(search=outcome,textConsentRequired=!routeApproved)))delay(15_000)
    }else if(modelRequest&&routeApproved){
     if(!publish(ready))return@launch
     dispatch.answering(permit)
     fun canSpeak()=current()&&dispatch.owns(permit)&&settings.getBoolean("cloud_ai",false)&&
      settings.getBoolean(LocalWakeAccess.TEXT_SETTING,false)&&(!publicSearch||settings.getBoolean(LocalWakeAccess.SEARCH_SETTING,false))
     val voice=if(publicSearch)null else async(Dispatchers.IO){
      WakeReplyAudio.playStream(applicationContext,ownerId,generation,sentences,permit,::canSpeak){phase->
       runCatching{dispatch.submit(permit,::canSpeak){
        CaptureStatus.localQuestion.update{if(it?.request==id)it.copy(audio=phase)else it}
       }}
      }
     }
     val answer=try{
      WakeAnswerCloud.answer(applicationContext,id,generation,text,destination,permit,::current,
       onSentence=if(publicSearch)null else sentences::offer).also{sentences.finish()}
     }
     catch(cancelled:CancellationException){throw cancelled}
     catch(error:Exception){
      sentences.cancel()
      dispatch.answered(permit)
      if(publish(ready.failedAnswer(error),::canSpeak))delay(5_000)
      return@launch
     }
     val replied=ready.copy(answer=answer.text,searchSources=answer.sources,searchedAt=answer.searchedAt,
      search=WakeSearchState.AVAILABLE.takeIf{publicSearch})
     if(!publish(replied))return@launch
     val delivery=voice?.await()?:WakeReplyAudio.play(applicationContext,ownerId,generation,answer.text,permit,::canSpeak){phase->
      publish(replied.copy(audio=phase))
     }
     dispatch.answered(permit)
     if(publish(replied.copy(audio=delivery)))delay(15_000)
    }else if(publish(ready.copy(textConsentRequired=modelRequest&&!routeApproved)))delay(15_000)
   }catch(_:TimeoutCancellationException){
    dispatch.answered(permit)
    if(publish(WakeQuestionView(id,failed=true)))delay(5_000)
   }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){
    dispatch.answered(permit)
    if(publish(WakeQuestionView(id,failed=true)))delay(5_000)
   }finally{
    sentences.cancel()
    pendingDiscussionAudio.compareAndSet(handoff,null)
    handoff.close()
    clearView()
    dispatch.revoke(permit)
    wakeQuestionPermit.compareAndSet(permit,null)
   }
  }
  job.invokeOnCompletion{pcm.fill(0);pendingDiscussionAudio.compareAndSet(handoff,null);handoff.close()}
  return job
 }
 private fun startStandaloneDiscussion(handoff:DiscussionAudioHandoff,recognized:WakeQuestionSpeech.Recognized,
                                       permitted:()->Boolean):Boolean{
  try{
   synchronized(lock){
    if(!permitted()||wave!=null||enrollment!=null||!pendingDiscussionAudio.compareAndSet(handoff,null))return false
    val prepared=handoff.take()?:return false
    try{begin(timeoutEnabled=true,discussionStart=DiscussionStart(prepared,recognized))}
    finally{prepared.timeline.fill(0)}
    return true
   }
  }catch(error:Exception){
   deadlines.post{if(!destroyed&&running)interruptCapture(error)}
   throw error
  }
 }
 private suspend fun showWakeHistory(view:WakeQuestionView,generation:Long,text:String,initialAirtableVisibility:Long?,
                                     publish:(WakeQuestionView,()->Boolean)->Boolean){
  fun allowed()=settings.getBoolean(LocalWakeAccess.HISTORY_SETTING,false)
  if(!allowed()){
   if(publish(view.copy(history=WakeHistoryState.NEEDS_PERMISSION)){!allowed()})delay(15_000)
   return
  }
  val query=WakeLocalHistory.query(text)
  if(query==null){
   if(publish(view.copy(history=WakeHistoryState.NEEDS_KEYWORD),::allowed))delay(15_000)
   return
  }
  val base=view.copy(historyCollection=query.collection)
  fun result(sources:List<WakeHistorySource>)=base.copy(history=if(sources.isEmpty())WakeHistoryState.NO_MATCH else WakeHistoryState.FOUND,
   historySources=sources)
  try{
   when(query.collection){
    WakeHistoryCollection.CONVERSATIONS->{
     val matches=WakeLocalHistory.conversationResults(applicationContext,generation,query)
     val sources=matches.first()
     if(publish(result(sources),::allowed))withTimeoutOrNull(15_000){matches.first{it!=sources}}
    }
    WakeHistoryCollection.LIBRARY->{
     val visibility=initialAirtableVisibility
     if(visibility==null){
      if(publish(base.copy(history=WakeHistoryState.UNAVAILABLE,answer="请先用“小听小听”唤醒，再查询 Google Sheets 资料。"),::allowed))delay(5_000)
      return
     }
     if(LibraryAccess.visibility.value!=visibility)return
     val sources=WakeLocalHistory.airtableResults(applicationContext,generation,query,visibility)
     if(publish(result(sources)){allowed()&&LibraryAccess.visibility.value==visibility}){
      withTimeoutOrNull(15_000){LibraryAccess.visibility.first{it!=visibility}}
     }
    }
   }
  }catch(cancelled:CancellationException){throw cancelled}
  catch(error:Exception){
   if(publish(base.copy(history=WakeHistoryState.UNAVAILABLE,answer=WakeLocalHistory.failure(query.collection,error)),::allowed))delay(5_000)
  }
 }
 private var assistantTailPrefix:AssistantTailPrefix?=null

 private fun closeAssistantTail(tail:AssistantTailPrefix,end:Long):Boolean =
  (if(end==0L)store.events().removeEmptyAssistantTail(tail.id) else store.events().closeAssistantTail(tail.id,end))==1

 private fun queueAssistantTailClose(tail:AssistantTailPrefix,end:Long,attempt:Int=0){
  val event=tail.originalEvent()
  LocalStore.writes.execute{
   if(settings.getLong("generation",0)!=event.generation)return@execute
   val result=runCatching{store.runInTransaction<Boolean>{
    val row=store.recordings().find(tail.recording)?:return@runInTransaction false
    if(row.logicalId.ifBlank{row.id}!=event.logicalId||row.endedAt!=null)return@runInTransaction false
    store.events().insert(event)
    closeAssistantTail(tail,end)
   }}
   if(result.isSuccess){
    cn.anran.aiassistant.direct.identity.AssistantPlaybackProtection.tailIndexed(tail.recording,tail.id)
   }else if(result.exceptionOrNull() is android.database.sqlite.SQLiteException&&attempt<3){
    deadlines.postDelayed({queueAssistantTailClose(tail,end,attempt+1)},250L shl attempt)
   }
  }
 }

 private fun updateAssistantTail(group:String,part:String,reply:MeetingReplyCapture?,at:Long,moment:CaptureMoment){
  val tail=assistantTailPrefix
  if(tail==null&&reply!=null){
   val opened=AssistantTailPrefix(reply,part,group)
   assistantTailPrefix=opened
   val event=opened.open(settings.getLong("generation",0),moment)
   val protection=cn.anran.aiassistant.direct.identity.AssistantPlaybackProtection
   protection.openingTail(part,opened.id)
   LocalStore.writes.execute{
    if(settings.getLong("generation",0)==event.generation&&runCatching{store.runInTransaction<Boolean>{
     val row=store.recordings().find(part)?:return@runInTransaction false
     if(row.logicalId.ifBlank{row.id}!=group||row.endedAt!=null)return@runInTransaction false
     store.events().insert(event);true
    }}.getOrDefault(false))protection.tailIndexed(part,opened.id)
   }
  }else if(tail!=null&&tail.closeAtFirstCleanFrame(reply,reply!=null,at))queueAssistantTailClose(tail,at)
 }

 private fun begin(resumeGroup:String?=null,continuing:Boolean=false,automatic:Boolean=false,timeoutEnabled:Boolean=automatic,
                   preparedAudio:ShortArray?=null,discussionStart:DiscussionStart?=null,precedingReply:MeetingReplyCapture?=null,
                   confirmationLag:Long?=null,withPerson:String?=null){
  if(wave!=null)return
  if(sealReviewRequired)throw CaptureFailure("AUDIO_SEAL_FAILED")
  val consentAtStart=speech.consent.epoch
  if(automatic && (consentAtStart==null || monitoringConsent!==consentAtStart))return
  if(monitoringConsent!==consentAtStart)roll.clear()
  val pendingWakeDecision=pendingDiscussionAudio.get()?.pending()==true
  if(!continuing)revokeWakeQuestion()
  if(enrollment==null&&CaptureStatus.state.value.mode in setOf("MONITORING","WAKE_STANDBY"))CaptureStatus.state.value=CaptureStatus.state.value.copy(mode="PREPARING")
  check(running);if(filesDir.usableSpace<32L*1024*1024)throw CaptureFailure("LOW_STORAGE")
  val preview=enrollmentPreview
  val id=UUID.randomUUID().toString()
  val dir=(if(preview!=null)File(cacheDir,"voice-audition") else File(filesDir,"audio")).apply{mkdirs()}
  val file=File(dir,"$id.wav.part")
  val next=WaveFile(file,auditionInput)
  val buffered=discussionStart?.audio?.timeline?:if(enrollment!=null||continuing||listeningIntent.wakeOnly||pendingWakeDecision)ShortArray(0)
   else preparedAudio?:wakeManualPreRoll?.invoke()?:roll.take()
  if(!continuing)wakeCaptureBoundary?.invoke()
  roll.clear()
  val now=SystemClock.elapsedRealtime();val candidate=mergeCandidate.takeIf{enrollment==null&&discussionStart==null&&withPerson==null}
  val group=resumeGroup?:candidate?.takeIf{now>=it.elapsed&&now-it.elapsed<=180000&&it.generation==settings.getLong("generation",0)&&it.contextRevision==settings.getLong("context_revision",0)}?.logical?:id
  if(withPerson!=null)cn.anran.aiassistant.direct.identity.SessionParticipants.save(this,group,setOf(withPerson))
  conversationClock.open(group)
  recordingConsent=consentAtStart
  mergeCandidate=null;logicalId=group;wave=next;sessionId=id;if(!continuing){policy=SessionPolicy(SilenceSettingsPolicy.normalized(settings.getLong("silence_ms",120000)),automaticEnd=timeoutEnabled);policy.begin(now)}
  val openedAt=System.currentTimeMillis()
  val captureGeneration=settings.getLong("generation",0)
  val row=Recording(id,openedAt-buffered.size/16,null,file.absolutePath,endReason=if(enrollment!=null)"VOICE_SAMPLE_ACTIVE"else "ACTIVE",logicalId=group)
  val sampleAuditions=SampleAuditionExposure.openedPart(row,captureGeneration,next)
  val carriedReply=precedingReply?:WakeReplyAudio.exclusion(ownerId)?.takeIf{it.releaseFailed||now<it.through}?.meeting
  val tail=carriedReply?.takeIf{continuing&&enrollment==null&&it.crossesInto(group,id)}
   ?.let{AssistantTailPrefix(it,id,group)}
  assistantTailPrefix=tail
  val tailEvent=tail?.open(captureGeneration,CaptureClock.now())
  val person=enrollment;val sampleId=enrollmentSample
  val firstAsr=discussionStart?.let{start->
   Utterance("wake-discussion:$id:first",id,"wake-discussion:$id",0,start.audio.firstTextThrough.toLong(),start.recognized.raw,final=true)
  }
  // Bound the amount of queued catch-up audio. Older retained audio uses the normal sealed-file repair path.
  val asrOrigin=firstAsr?.let{maxOf(it.endSample,buffered.size.toLong()-32_000)}?:0L
  val prefixRepair=discussionStart?.audio?.repairBefore(asrOrigin).orEmpty()
  val firstQuestion=firstAsr?.let{utterance->
   val start=checkNotNull(discussionStart)
   val position=MeetingWakeAnchor.Position(id,group,start.audio.wakeStart,start.audio.wakeEnd,meetingWakeEpoch.version,utterance.epoch)
   MeetingWakeQuestion(position,start.recognized.question,utterance.id,utterance.revision,utterance.startSample,utterance.endSample)
  }
  val scopeVersion=wakeScopeEpoch.version
  val indexed=CompletableDeferred<Boolean>()
  val recordingIndexed=if(firstAsr==null)indexed else CompletableDeferred<Boolean>()
  val placeTicket=if(preview==null&&person==null&&group==id)sessionLocation.reserve() else null
  if(preview==null)writeRecordingIndex(captureGeneration,recordingIndexed,afterCommit={
   if(placeTicket!=null)sessionLocation.open(group,captureGeneration,placeTicket)
   if(person==null)cn.anran.aiassistant.direct.domain.TaskProgressRepository.recordingOpened(this,id,openedAt,buffered.size.toLong(),captureGeneration)
   runCatching{val snapshot=StrategyRepository.get(this).snapshot();StrategySnapshots.write(this,id,"recording-start",0,snapshot,StrategyRepository.corpus(snapshot.compilation))}
  }){
   store.recordings().insert(row)
   if(person==null&&group==id)cn.anran.aiassistant.direct.domain.SessionInfo.recorded(store,group,automatic,openedAt,context=this@CaptureService)
   if(person==null&&group!=id){
    TopicJournal(store.maintenance(),captureGeneration).remove(group)
    cn.anran.aiassistant.direct.project.ProjectIndex(store.maintenance(),captureGeneration).invalidateDerived(group)
   }
   sampleAuditions.forEach{it.insert(store)}
   if(tailEvent!=null)check(store.events().insert(tailEvent)!=-1L)
   if(person==null)store.business().invalidateAutomaticTitle(row.id)
   if(person!=null&&sampleId!=null)store.voices().add(VoiceSample(sampleId,person.id,id,0,0,"aid_"+sampleId.replace("-",""),captureGeneration,person.consentVersion,person.consentAt!!,state="CAPTURING"))
  }
  if(firstAsr!=null)heartbeat(CaptureClock.now())
  if(buffered.isNotEmpty())next.append(buffered,buffered.size,syncNow=firstAsr!=null)
  if(firstAsr!=null){
   val capturedThrough=next.samples
   writeRecordingIndex(captureGeneration,indexed,afterCommit={
    if(prefixRepair.isNotEmpty())runCatching{cn.anran.aiassistant.direct.cloud.CloudJobs.schedule(this)}
   }){
    val base=store.recordings().find(id)
    check(base!=null&&base.endedAt==null&&
     capturedThrough>=firstAsr.endSample&&prefixRepair.all{it.end<=capturedThrough})
    store.speech().put(firstAsr)
    store.speech().revision(TranscriptRevision(utteranceId=firstAsr.id,revision=firstAsr.revision,text=firstAsr.rawText,actor="CLOUD_ASR_WAKE"))
    for(repair in prefixRepair)store.speech().enqueue(CloudJob("wake-buffer:$id:${repair.start}",id,"BACKFILL_ASR",repair.start,repair.end,generation=captureGeneration))
   }
  }
  heartbeat(CaptureClock.now())
  // The retained PCM runs from zero through buffered.size. The next live frame starts at
  // next.samples. Classifier padding never enters the file or the transport.
  if(person==null){
   speech.start(id,asrOrigin,indexed,group,prefixSamples=(buffered.size-asrOrigin).coerceAtLeast(0).toInt(),capturedUnder=consentAtStart)
   if(asrOrigin==0L&&buffered.isNotEmpty()){
    try{speech.offer(buffered,buffered.size,0,isSpeech=false,confirmationLag=confirmationLag)}finally{buffered.fill(0)}
   }
   else if(asrOrigin<buffered.size&&discussionStart!=null){
    for((range,voiced) in discussionStart.audio.liveParts(asrOrigin)){
     val following=buffered.copyOfRange(range.start.toInt(),range.end.toInt())
     try{speech.offer(following,following.size,range.start,isSpeech=voiced)}finally{following.fill(0)}
    }
   }
  }
  CaptureStatus.state.value=CaptureStatus.state.value.copy(mode=if(person==null)"ACTIVE"else "ENROLLING",sessionId=id,error=null,logicalId=group,capturedSamples=next.samples,conversationSamples=conversationClock.elapsed(group,next.samples),silenceMs=policy.silenceMs,automaticEnd=policy.automaticEnd,automaticListening=listeningIntent.automatic,outputToken=null,outputSourceRecording=null)
  if(firstQuestion!=null){
   val discussion=MeetingDiscussion(firstQuestion,captureGeneration,standalone=true)
   activeDiscussion=discussion
   CaptureStatus.discussionLogical.value=discussion.logical
   CaptureStatus.discussionSource.set(namedDiscussionSource)
   CoroutineScope(Dispatchers.IO).launch{
    if(!indexed.await()){closeAssistantDiscussion(discussion);return@launch}
    val position=firstQuestion.position
    val source=store.meetingAssistant().sources(id,checkNotNull(position.streamEpoch),
     position.start-MeetingWakeQuestionResolver.LEADING_ALLOWED,position.start+MeetingWakeQuestionResolver.TIMING_TOLERANCE,
     position.end-MeetingWakeQuestionResolver.TIMING_TOLERANCE)
    val installed=synchronized(lock){
     if(activeDiscussion!==discussion||destroyed)false else{watchDiscussionOpening(discussion,firstQuestion,source);true}
    }
    if(installed){
     CaptureStatus.localWake.emit(LocalWakeObservation(ownerId,captureGeneration,scopeVersion,firstQuestion.position))
    }
   }
  }
  telemetry.lifecycle("FILE_OPENED",snapshot=CaptureEventContext(if(person==null)"ACTIVE"else "ENROLLING",id,group,next.samples))
  if(person==null&&listeningIntent.automatic&&!continuing&&resumeGroup==null)
   ConversationCue.offer(this,ownerId,id,ConversationCuePhase.START,captureGeneration)
 }
 private fun finish(reason:String,preservePolicy:Boolean=false){
  val current=wave?:return;val preview=enrollmentPreview;enrollmentPreview=null;val id=sessionId!!;val group=logicalId;val person=enrollment;val sampleId=enrollmentSample;enrollment=null;enrollmentSample=null
  sessionLocation.close()
  val tail=assistantTailPrefix;assistantTailPrefix=null
  if(!preservePolicy)wakeCaptureBoundary?.invoke()
  if(!preservePolicy&&reason!="PAUSED")activeDiscussion?.takeIf{it.logical==group}?.let{closeAssistantDiscussion(it,explicit=true)}
  val sealedNoticeTarget=noticeTarget()
  if(reason=="AUTO_SILENCE")CaptureStatus.systemAudioCommandVersion.incrementAndGet()
  if(reason!="ROTATED")systemAudio.idle()
  val sealedGeneration=settings.getLong("generation",0)
  speech.finish()
  val final=try{current.finish()}catch(failure:Exception){
   mergeCandidate=null
   sealReviewRequired=true
   runCatching{openGap("CAPTURE_GAP")}
   throw CaptureFailure("AUDIO_SEAL_FAILED",failure)
  }finally{wave=null;sessionId=null;logicalId=null}
  SampleAuditionExposure.sealed(this,current)
  val sealedElapsed=conversationClock.seal(current.samples)
  mergeCandidate=if(reason=="AUTO_SILENCE"&&listeningIntent.automatic)
   MergeCandidate(group?:id,SystemClock.elapsedRealtime(),settings.getLong("generation",0),settings.getLong("context_revision",0))else null
  val ended=System.currentTimeMillis()
  var automatic=false
  var tails=emptyMap<String,List<SampleRange>>()
  if(preview!=null){
   // No recording, speech task or consent changes until the reviewed draft is accepted.
   if(current.samples<80_000||reason !in setOf("VOICE_SAMPLE","USER_ENDED","MONITOR_STOPPED")||
      !preview.valid(this)||!preview.deliver(final,current.samples)){
    final.delete()
    preview.result.completeExceptionally(IllegalStateException("CAPTURE_INCOMPLETE"))
   }
  }else writeRecordingIndex(sealedGeneration,sealedNoticeTarget=sealedNoticeTarget,afterCommit={
   speech.releaseJournaledTails(id)
   if(tail!=null)cn.anran.aiassistant.direct.identity.AssistantPlaybackProtection.tailIndexed(id,tail.id)
   if(person!=null&&sampleId!=null){runCatching{VoiceIdentity.addFromRecording(this,person.id,id,0,current.samples,sampleId)}.onFailure{runCatching{store.voices().failCapture(sampleId,"样本不足5秒、授权变化或音频不可读取，请重新录制")}}}
   else {
    if(tails.isNotEmpty())runCatching{cn.anran.aiassistant.direct.cloud.TranscriptTailRecovery.schedule(this,id,sealedGeneration)}
    if(reason!="ROTATED"&&reason!="PAUSED")runCatching{TopicWorker.schedule(this,group?:id,sealedGeneration,fromCapture=true)}
    if(automatic)runCatching{cn.anran.aiassistant.direct.summary.LogicalSummaries.scheduleAutomatic(this,group?:id,sealedGeneration)}
    if(!preservePolicy)runCatching{cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(this,group?:id,sealedGeneration)}
    if(!preservePolicy&&reason in setOf("AUTO_SILENCE","USER_ENDED","MONITOR_STOPPED"))
     runCatching{cn.anran.aiassistant.direct.identity.WholeConversationSpeakers.schedule(this,group?:id,sealedGeneration,automatic=true)}
    runCatching{store.recordings().find(id)?.let{cn.anran.aiassistant.direct.identity.SpeakerOverlapIndex.schedule(this,it,sealedGeneration)}}
    runCatching{VoiceIdentity.ended(this,id)}
    runCatching{cn.anran.aiassistant.direct.identity.StreamReviewJobs.schedule(this,id,sealedGeneration,sealed=true)}
   }
   runCatching{cn.anran.aiassistant.direct.cloud.VoiceJobs.schedule(this)}
  }){
   val prior=store.recordings().find(id)
   check(prior!=null&&prior.endedAt==null){"AUDIO_INDEX_MISSING"}
   automatic=person==null&&cn.anran.aiassistant.direct.summary.LogicalSummaries.automaticAllowed(this,sealedGeneration)
   tails=if(person==null)speech.unfinishedTails(id) else emptyMap()
   store.recordings().finish(id,ended,final.absolutePath,current.samples,if(person!=null)"VOICE_SAMPLE_$reason"else reason)
   if(tail!=null){
    store.events().insert(tail.originalEvent())
    closeAssistantTail(tail,tail.end?:current.samples)
   }
   if(person==null){
    store.business().invalidateAutomaticTitle(id)
    if(reason!="ROTATED")TopicWorker.saveSeal(this,store,group?:id,id,sealedGeneration)
    cn.anran.aiassistant.direct.summary.SummarySourceJournal.saveSeal(store,group?:id,id,sealedGeneration,tails,automatic,cn.anran.aiassistant.direct.summary.LogicalSummaries.autoFeatures(this))
   }
  }
  telemetry.lifecycle("FILE_SEALED",reason,CaptureEventContext(CaptureStatus.state.value.mode,id,group?:id,current.samples))
  val stopSingle=person==null&&!preservePolicy&&!listeningIntent.keepsMicrophone&&reason in setOf("AUTO_SILENCE","USER_ENDED")
  if(!preservePolicy){policy.clear();roll.clear()};CaptureStatus.state.value=CaptureStatus.state.value.copy(mode=if(person==null){if(preservePolicy)"ACTIVE"else if(stopSingle)"STOPPING"else listeningIntent.afterConversation()}else "OFF",sessionId=null,logicalId=if(preservePolicy)group else null,capturedSamples=current.samples,conversationSamples=sealedElapsed,automaticListening=listeningIntent.automatic)
  if(running)heartbeat(CaptureClock.now())
  if(person==null&&!preservePolicy&&listeningIntent.automatic&&reason in setOf("AUTO_SILENCE","USER_ENDED"))
   ConversationCue.offer(this,ownerId,id,ConversationCuePhase.END,sealedGeneration)
  if(stopSingle){running=false;runCatching{record?.stop()};Handler(mainLooper).post{if(!destroyed&&CaptureStatus.state.value.mode=="STOPPING")try{completeSingleConversation()}catch(e:Exception){interruptCapture(e)}}}
 }
 private fun recordManualBarrier(id:String,generation:Long){
  val gate=cn.anran.aiassistant.direct.maintenance.OperationGate
  val epoch=gate.epoch.get()
  LocalStore.writes.execute{gate.queued(epoch){
   if(settings.getLong("generation",0)==generation){
    val logical=store.runInTransaction(Callable{
     if(store.recordings().manualBarrier(id)>0)store.business().invalidateAutomaticTitle(id)
     store.recordings().find(id)?.let{it.logicalId.ifBlank{id}}
    })
    logical?.let{
     runCatching{TopicWorker.schedule(this,it,generation,fromCapture=true)}
     runCatching{cn.anran.aiassistant.direct.identity.WholeConversationSpeakers.schedule(this,it,generation,automatic=true)}
    }
   }
  }}
 }
 private fun writeRecordingIndex(generation:Long,indexed:CompletableDeferred<Boolean>?=null,sealedNoticeTarget:CaptureNoticeTarget?=null,
  afterCommit:()->Unit,mutation:()->Unit){
  val gate=cn.anran.aiassistant.direct.maintenance.OperationGate
  val epoch=gate.epoch.get()
  LocalStore.observation{
   try{
    gate.queued(epoch){
     if(settings.getLong("generation",0)!=generation)return@queued
     try{store.runInTransaction{mutation()}}catch(failure:Exception){
      if(!sealReviewRequired){
       sealReviewRequired=true
       Handler(mainLooper).post{
        if(gate.epoch.get()!=epoch||settings.getLong("generation",0)!=generation)return@post
        val owner=CaptureStatus.service.get()
        val reason=if(indexed==null)"AUDIO_INDEX_FAILED" else "AUDIO_SEAL_FAILED"
        if(!destroyed&&owner==ownerId)interruptCapture(CaptureFailure(reason,failure),sealedNoticeTarget?:noticeTarget())
        else if(owner==null)setTerminalFailure(CaptureView("AUDIO_INTERRUPTED",error=interruptionText(reason)),sealedNoticeTarget,audioNeedsRecovery=true)
       }
      }
      return@queued
     }
     indexed?.complete(true)
     afterCommit()
    }
   }finally{indexed?.complete(false)}
  }
 }
 /** Runs on main after sealing; never joins the PCM reader while holding its lock. */
 private fun completeSingleConversation(){
  stopAudio();releaseTemporaryOutput()
  synchronized(lock){systemAudio.close();listeningIntent.stop();policy.clear();roll.clear();mergeCandidate=null;resumeActive=false;resumeLogical=null;if(recoveryReady){closeGap(false);CaptureJournal.clearLease(this)};CaptureStatus.state.value=CaptureView(warning="本次对话已结束；智能感知未开启")}
  telemetry.close("SINGLE_CONVERSATION_ENDED");removeCaptureNotice();stopSelf()
 }
 private fun heartbeat(moment:CaptureMoment){CaptureJournal.lease(this,CaptureLease(leaseId,settings.getLong("generation",0),moment,sessionId,logicalId,wave?.samples,pendingGap?.id));lastHeartbeat=moment.elapsed}
 private fun openGap(reason:String,anchor:OutputContinuation?=null,moment:CaptureMoment?=null){
  if(pendingGap!=null)return
  val gap=GapPolicy.open(reason,settings.getLong("generation",0),moment?:lastAccepted?:CaptureClock.now(),anchor?.recording?:sessionId,anchor?.logical?:logicalId,anchor?.samples?:wave?.samples)
  GapStore.persist(this,gap);pendingGap=gap;heartbeat(CaptureClock.now())
 }
 private fun markFrameAccepted(moment:CaptureMoment,frameStart:Long?){
  lastAccepted=moment
  closeGap(true,frameStart)
  inputRecovery.accepted(moment.elapsed)
  hadAudioForNotice=true
  if(!faultNoticeCleared){
   faultNoticeCleared=true
   if(CaptureFailureNotifications.recovered(ownerId)){
    faultNoticeRecorded.set(false)
    refreshGuard()
   }
  }
 }
 private fun closeGap(resumed:Boolean,afterSample:Long?=wave?.samples,moment:CaptureMoment?=null,keepGuard:Boolean=false){val gap=pendingGap?:return
  val continues=resumed&&GapPolicy.canResumeCapture(gap,logicalId)
  val closed=GapPolicy.close(gap,moment?:CaptureClock.now(),if(continues)sessionId else null,if(continues)afterSample else null,continues)
  GapStore.persist(this,closed);pendingGap=null;heartbeat(CaptureClock.now())
  if(!keepGuard){
   guardEvent=null
   if(CaptureFailureNotifications.close(ownerId,gap.id))refreshGuard()
  }
 }
 private fun stopAudio(){val wasRunning=running;val hadReader=reader!=null;synchronized(lock){revokeWakeQuestion();running=false;inputRecovery.cancel();systemAudio.idle()};releaseInputRecoveryWake();runCatching{record?.stop()};reader?.join(2000);runCatching{captureWake?.let{if(it.isHeld)it.release()}};captureWake=null;bluetoothInput?.close();bluetoothInput=null;if(reader?.isAlive==true)throw CaptureFailure("MIC_STOP_PENDING");reader=null;val old=record;if(old!=null&&releasedRecord!==old){if(!runCatching{old.release()}.isSuccess)throw CaptureFailure("MIC_STOP_PENDING");releasedRecord=old};record=null;CaptureStatus.owner.compareAndSet(ownerId,null);if(wasRunning&&!hadReader)telemetry.lifecycle("CAPTURE_STOPPED")}
 private fun outputCapture():OutputCapture {val state=CaptureStatus.state.value;return OutputCapture(state.mode,state.sessionId,settings.getLong("generation",0),StrategyRepository.get(this).revisions.value,SystemClock.elapsedRealtime(),CaptureStatus.lastHumanSpeech,null,capturedSamples=state.capturedSamples)}
 private fun cancelOutputs(reason:String){OutputIsolation.broker.cancelAll(reason);cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.stop()}
 private fun beginOutput(lease:OutputLease){
  if(destroyed||!running||wave==null||enrollment!=null||currentOutput!=null||shouldEndForSilence(SystemClock.elapsedRealtime(),logicalId)||cn.anran.aiassistant.direct.maintenance.OperationGate.busy){lease.cancel("CAPTURE_NO_LONGER_READY");return}
  when(OutputIsolation.broker.claimedReadiness(lease,outputCapture(),ownerId)){
   OutputReadiness.DROP->{lease.cancel("CAPTURE_NO_LONGER_READY");return}
   OutputReadiness.WAIT->{lease.cancel("CAPTURE_WINDOW_CLOSED_BEFORE_STOP");return}
   OutputReadiness.READY->Unit
  }
  val plan=OutputContinuation("ACTIVE",logicalId!!,sessionId!!,wave!!.samples,settings.getLong("generation",0))
  currentOutput=lease;outputContinuation=plan
  lease.completion.whenComplete{_,_->Handler(mainLooper).post{endOutput(lease)}}
  try{
   outputWake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AiAssistant:OutputIsolation").apply{setReferenceCounted(false);acquire(OutputPolicy.MAX_WINDOW_MS+4000)}
   stopAudio()
   synchronized(lock){val stoppedPlan=OutputContinuation("ACTIVE",logicalId!!,sessionId!!,wave!!.samples,plan.generation);outputContinuation=stoppedPlan;if(stoppedPlan.recording!=lease.spec.recording)lease.cancel("SOURCE_ROTATED_BEFORE_OUTPUT");openGap(lease.spec.reason);finish(lease.spec.reason,preservePolicy=true);roll.clear();CaptureStatus.state.value=CaptureStatus.state.value.copy(mode="OUTPUT_ISOLATED",input="声音输出中，麦克风已停止",outputToken=lease.spec.id,outputSourceRecording=stoppedPlan.recording,logicalId=stoppedPlan.logical,warning="播报结束后恢复录音；这段停采会记录为缺口")}
   telemetry.lifecycle("OUTPUT_STARTED",lease.spec.reason);OutputIsolation.broker.grant(lease,ownerId)
   Handler(mainLooper).postDelayed({if(currentOutput===lease&&!lease.completion.isDone){lease.cancel("OUTPUT_WINDOW_TIMEOUT");Handler(mainLooper).postDelayed({if(currentOutput===lease&&!lease.completion.isDone)outputFailure(lease)},2000)}},OutputPolicy.MAX_WINDOW_MS)
  }catch(_:Exception){outputContinuation=null;lease.cancel("CAPTURE_STOP_NOT_CONFIRMED");outputFailure(lease)}
 }
 private fun outputFailure(lease:OutputLease){
  if(currentOutput!==lease)return
  val target=noticeTarget()
  synchronized(lock){callWait=null;listeningIntent.stop()}
  outputContinuation=null;releaseOutputWake();runCatching{stopAudio()};setTerminalFailure(CaptureView("AUDIO_INTERRUPTED",error=if(sealReviewRequired)interruptionText("AUDIO_SEAL_FAILED") else "声音或采集结束未确认，未自动恢复麦克风；请完全关闭应用后再重试"),target,sealReviewRequired)
  removeCaptureNotice();stopSelf()
 }
 private fun endOutput(lease:OutputLease){
  if(destroyed||currentOutput!==lease)return
  if(!lease.stopConfirmed){outputFailure(lease);return}
  val tail=OutputIsolation.broker.remainingTail();if(tail>0){Handler(mainLooper).postDelayed({endOutput(lease)},tail);return}
  if(callOccupiesInput(getSystemService(AudioManager::class.java).mode)&&outputContinuation!=null){
   try{synchronized(lock){holdForCall(true)}}catch(e:Exception){interruptCapture(e);return}
  }
  telemetry.lifecycle("OUTPUT_ENDED");val plan=outputContinuation;outputContinuation=null;currentOutput=null
  if(plan==null){releaseOutputWake();CaptureStatus.state.update{it.copy(outputToken=null,outputSourceRecording=null)};return}
  if(plan.generation!=settings.getLong("generation",0)||cn.anran.aiassistant.direct.maintenance.OperationGate.busy){releaseOutputWake();CaptureStatus.state.value=CaptureView("AUDIO_INTERRUPTED",error="数据或维护状态已变化，未继续采集");return}
  try{
   val expired=shouldEndForSilence(SystemClock.elapsedRealtime(),plan.logical)
   val endCue=if(plan.mode=="ACTIVE"&&expired&&listeningIntent.automatic)
    ConversationCue.prepare(this,ownerId,plan.recording,ConversationCuePhase.END,plan.generation)
   else plan.endCue
   if(plan.mode=="ACTIVE"&&expired)CaptureStatus.systemAudioCommandVersion.incrementAndGet()
   val returnMode=listeningIntent.afterOutput(plan.mode,expired)
   if(returnMode=="OFF"){completeSingleConversation();return}
   val active=returnMode=="ACTIVE"
   if(plan.mode=="ACTIVE"&&expired){mergeCandidate=if(listeningIntent.automatic)MergeCandidate(plan.logical,SystemClock.elapsedRealtime(),plan.generation,settings.getLong("context_revision",0))else null;policy.clear()}
   startAudio(keepPolicy=active,resumeGroup=if(active)plan.logical else null)
   if(active)cn.anran.aiassistant.direct.cloud.StrategyAnalysis.get(this).changed(plan.recording)
   else if(returnMode=="MONITORING")endCue?.let(ConversationCue::play)
  }catch(_:Exception){val target=noticeTarget();runCatching{stopAudio()};setTerminalFailure(CaptureView("AUDIO_INTERRUPTED",error="声音已停止，但录音未能恢复；请检查权限、输入设备和系统占用后手动开始"),target);removeCaptureNotice();stopSelf()}finally{releaseOutputWake()}
 }
 private fun releaseOutputWake(){runCatching{outputWake?.let{if(it.isHeld)it.release()}};outputWake=null}
 private fun releaseCallReturnWake(){runCatching{callReturnWake?.let{if(it.isHeld)it.release()}};callReturnWake=null}
 private fun releaseTemporaryOutput(){runCatching{AudioDeviceState.releaseTemporaryOutput(ownerId)}}
 override fun onDestroy(){
  sessionLocation.destroy()
  CaptureStatus.bookmarkAnchor.compareAndSet(currentBookmark,null)
  val faultTarget=noticeTarget()
  destroyed=true;deadlines.removeCallbacks(deadlineTick);meetingWakeObserver?.cancel();meetingWakeObserver=null;closeAssistantDiscussion()
  releaseCallReturnWake()
  removeModeObserver?.let{runCatching(it)};removeModeObserver=null
  removeRecordingObserver?.let{runCatching(it)};removeRecordingObserver=null
  settings.unregisterOnSharedPreferenceChangeListener(capturePreferenceListener)
  synchronized(lock){callWait=null;systemAudio.close()}
  outputContinuation=null;cancelOutputs("SERVICE_DESTROYED");releaseOutputWake()
  deferredAction=null;enrollmentTicket++
  val interrupted=running||wave!=null
  val stopped=runCatching{stopAudio()}
  synchronized(lock){
   if(CaptureStatus.service.get()==ownerId){
    val mode=CaptureStatus.state.value.mode
    if(interrupted||mode !in setOf("OFF","AUDIO_INTERRUPTED")){
     listeningIntent.stop()
     val reason=if(stopped.isSuccess)"SERVICE_STOPPED" else "MIC_STOP_PENDING"
     finishInterrupted(reason,target=faultTarget)
    }
    if(!running&&callWait==null&&inputRecovery.pending==null)sealTerminalGap()
   }
   roll.clear()
  }
  releaseTemporaryOutput()
  telemetry.close("SERVICE_DESTROYED");CaptureStatus.service.compareAndSet(ownerId,null);super.onDestroy()
 }
 companion object {
  private val clockSampleInFlight=AtomicBoolean(false)
  internal const val WAKE_STANDBY_ACTION="WAKE_STANDBY"
  private const val WAKE_STANDBY_TOKEN="wake_standby_token"
  internal const val SYSTEM_AUDIO_ACTION="ADD_SYSTEM_AUDIO"
  private const val SYSTEM_AUDIO_GRANT="system_audio_grant"
  private const val SYSTEM_AUDIO_GENERATION="system_audio_generation"
  private const val SYSTEM_AUDIO_OWNER="system_audio_owner"
  private const val SYSTEM_AUDIO_EPOCH="system_audio_epoch"
  private const val SYSTEM_AUDIO_COMMAND_VERSION="system_audio_command_version"
  private const val SYSTEM_AUDIO_LOGICAL="system_audio_logical"
  private const val CONFIRMED_END_OWNER="confirmed_end_owner"
  private const val CONFIRMED_END_LOGICAL="confirmed_end_logical"
  internal fun command(context:Context,action:String,confirmed:ConfirmedConversationEnd?=null,standbyToken:String?=null,participant:String?=null){
   val intent=Intent(context,CaptureService::class.java).setAction(action)
   if(action=="DIRECT"&&participant!=null)intent.putExtra("with_person",participant)
   if(confirmed!=null)intent.putExtra(CONFIRMED_END_OWNER,confirmed.owner).putExtra(CONFIRMED_END_LOGICAL,confirmed.logicalId)
   if(standbyToken!=null)intent.putExtra(WAKE_STANDBY_TOKEN,standbyToken)
   if(cn.anran.aiassistant.direct.platform.CapturePrivacy.requiresMicrophone(action))ContextCompat.startForegroundService(context,intent)else context.startService(intent)
  }
  internal fun addSystemAudio(context:Context,grant:Intent,owner:String,generation:Long,epoch:Long,commandVersion:Long,logicalId:String?){
   val intent=Intent(context,CaptureService::class.java).setAction(SYSTEM_AUDIO_ACTION)
    .putExtra(SYSTEM_AUDIO_GRANT,grant).putExtra(SYSTEM_AUDIO_OWNER,owner)
    .putExtra(SYSTEM_AUDIO_GENERATION,generation).putExtra(SYSTEM_AUDIO_EPOCH,epoch)
    .putExtra(SYSTEM_AUDIO_COMMAND_VERSION,commandVersion).putExtra(SYSTEM_AUDIO_LOGICAL,logicalId)
   context.startService(intent)
  }
 }
}
