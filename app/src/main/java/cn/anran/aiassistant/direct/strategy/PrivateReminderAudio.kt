package cn.anran.aiassistant.direct.strategy

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.*
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*

/** Offline synthesis first; audible output requires a granted, capture-free lease. */
object PrivateReminderAudio {
 private class AwaitingReadiness:Exception()
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val epoch=java.util.concurrent.atomic.AtomicLong(0)
 private data class Request(val app:Context,val alert:RuleAlert,val route:PreparedOutputRoute,
  val authorized:()->Boolean,val spokenText:String?,val urgentRule:Boolean,val epoch:Long,
  val prepared:Pair<OutputPcm,Boolean>?=null)
 private val pending=ReminderSpeechQueue<Request>()
 private var runner:Job?=null
 @Volatile private var finished=java.util.concurrent.CountDownLatch(0)
 fun stop(){synchronized(pending){epoch.incrementAndGet();pending.clear();runner?.cancel()};ReminderMediaControls.stop();OutputIsolation.broker.cancelAll("PRIVATE_AUDIO_STOPPED",OutputKind.PRIVATE_REMINDER)}
 fun awaitStopped():Boolean=finished.await(15,java.util.concurrent.TimeUnit.SECONDS)
 internal fun offer(context:Context,alert:RuleAlert,route:PreparedOutputRoute?,authorizationCurrent:()->Boolean={true},
                    spokenText:String?=null,urgentRule:Boolean=false){
  val app=context.applicationContext
  if(route==null){delivery(app,alert,"TEXT_NO_OUTPUT_ROUTE");return}
  if(!runCatching { NativeOutputPlayer.systemAllows(app,true) }.getOrDefault(false)){
   delivery(app,alert,"TEXT_SYSTEM_AUDIO_BLOCKED");return
  }
  synchronized(pending){
   val entry=Request(app,alert,route,authorizationCurrent,spokenText,urgentRule,epoch.get())
   queueLocked(entry)
   if(runner==null)startLocked()
  }
 }
 private fun queueLocked(entry:Request){
  val alert=entry.alert
  val priority=when{entry.urgentRule->100;alert.level=="URGENT"->90;alert.level=="IMPORTANT"->70;else->50}
  pending.add(ReminderSpeechQueue.Offer(alert.id,alert.expiresAt,priority,entry.urgentRule,entry))?.value?.let{
   delivery(it.app,it.alert,"TEXT_BUSY")
  }
 }
 private fun startLocked(){
  val done=java.util.concurrent.CountDownLatch(1)
  finished=done
  val job=scope.launch(start=CoroutineStart.LAZY){
   var lastCheck=-1000L
   var canVerifySources=false
   while(isActive){
    val at=SystemClock.elapsedRealtime()
    if(at-lastCheck>=1000){
     lastCheck=at
     val queued=synchronized(pending){pending.snapshot()}
     if(queued.isEmpty())return@launch
     val active=readCurrentSources{
      LocalStore.get(queued.first().value.app).reminders().activeSpeechIds(queued.map{it.id}).toSet()
     }
     canVerifySources=active!=null
     synchronized(pending){pending.withdrawAfterCheck(queued,active)}.forEach{offer->
      delivery(offer.value.app,offer.value.alert,"TEXT_PRIVATE_OUTPUT_UNAVAILABLE")
     }
    }
    val next=synchronized(pending){
     if(pending.isEmpty)return@launch
     val now=System.currentTimeMillis()
     val expire:(ReminderSpeechQueue.Offer<Request>)->Unit={delivery(it.value.app,it.value.alert,"TEXT_EXPIRED")}
     if(!canVerifySources){pending.expire(now,expire);null}
     else (pending.take(now,SystemClock.elapsedRealtime()-CaptureStatus.lastHumanSpeech,expire)
      ?:pending.takeForPreparation{it.prepared!=null})?.value
    }
    if(next==null)delay(200)else play(next)
   }
  }
  runner=job
  job.invokeOnCompletion{synchronized(pending){runner=null;if(!pending.isEmpty)startLocked()};done.countDown()}
  job.start()
 }
 private suspend fun play(request:Request){
  val (app,alert,route,authorizationCurrent,spokenText,urgentRule,acceptedEpoch)=request
  val job=currentCoroutineContext()
  var lease:OutputLease?=null;var player:NativeOutputPlayer?=null;var media:ReminderMediaControl?=null
  var prepared=request.prepared
  var retryBeforeGrant=false
  var yieldToUrgent=false
  var waitingForReadiness=false
  fun sourceCurrent():Boolean?{
   if(!authorizationCurrent()||epoch.get()!=acceptedEpoch||System.currentTimeMillis()>=alert.expiresAt)return false
   val settings=app.getSharedPreferences("settings",0)
   if(settings.getLong("generation",0)!=alert.generation)return false
   return readCurrentSources{
    if(StrategyRepository.get(app).revisions.value!=alert.configRevision)return@readCurrentSources false
    val store=LocalStore.get(app)
    val source=store.speech().row(alert.sourceId)
    source?.revision==alert.sourceRevision&&source.recordingId==alert.recordingId&&!source.hidden&&source.final&&
     store.reminders().find(alert.id)?.state=="ACTIVE"
   }
  }
  fun canPrepare():Boolean {
   check(NativeOutputPlayer.systemAllows(app,true)){"SYSTEM_AUDIO_BLOCKED"}
   return sourceCurrent()?:throw AwaitingReadiness()
  }
  fun checkBeforeLease(devices:AudioDeviceState){
   if(ConversationActivity.waitingForOutputResume(CaptureStatus.state.value,alert.logicalId))throw AwaitingReadiness()
   check(canPrepare())
   check(devices.current(route,alert.generation)){"REMINDER_ROUTE_SELECTION_CHANGED"}
   val capture=CaptureStatus.state.value
   if(ConversationActivity.waitingForOutputResume(capture,alert.logicalId))throw AwaitingReadiness()
   check(ConversationActivity.matches(capture.mode,capture.sessionId,capture.logicalId,alert.recordingId,alert.logicalId))
  }
   try{
    fun valid():Boolean{
     val capture=CaptureStatus.state.value
     val sameCapture=if(lease?.granted==true)capture.mode=="OUTPUT_ISOLATED"&&capture.outputToken==lease!!.spec.id&&capture.outputSourceRecording==lease!!.spec.recording&&capture.logicalId==alert.logicalId else ConversationActivity.matches(capture.mode,capture.sessionId,capture.logicalId,alert.recordingId,alert.logicalId)
     return sameCapture&&sourceCurrent()==true
    }
    val devices=AudioDeviceState.get(app)
    checkBeforeLease(devices)
    check(alert.text.isNotBlank())
    val text=if(alert.ruleId=="AI_PROPOSAL") ReminderSpeechPolicy.spokenText(spokenText,alert.text) else alert.text
    val rendered=request.prepared ?: ReminderSpeechPolicy.render(text,{it is OfflineChineseSpeech.PhraseTooLong},::canPrepare,180){phrase->
     if(phrase==ReminderSpeechPolicy.BRIEF)OfflineChineseSpeech.reminderBrief(app.assets) else OfflineChineseSpeech.synthesize(app.assets,phrase){
      val now=System.currentTimeMillis()
      yieldToUrgent=!urgentRule&&synchronized(pending){pending.hasUrgent(now)}
      !yieldToUrgent&&job.isActive&&authorizationCurrent()&&epoch.get()==acceptedEpoch&&now<alert.expiresAt&&devices.current(route,alert.generation)
     }
    }
    val pcm=rendered.first
    prepared=rendered
    checkBeforeLease(devices)
    val at=SystemClock.elapsedRealtime();val remaining=minOf(5000L,alert.expiresAt-System.currentTimeMillis());check(remaining>0)
    val spec=OutputSpec(kind=OutputKind.PRIVATE_REMINDER,recording=CaptureStatus.state.value.sessionId?:error("NO_ACTIVE_PHYSICAL_SOURCE"),generation=alert.generation,configRevision=alert.configRevision,requestedAt=at,expiresAt=at+remaining,priority=when(alert.level){"URGENT"->90;"IMPORTANT"->70;else->50},explicitHighPriority=urgentRule)
    val urgentWaiting=!urgentRule&&synchronized(pending){pending.hasUrgent(System.currentTimeMillis())}
    if(!urgentWaiting && at-CaptureStatus.lastHumanSpeech>=spec.quietMs && OutputIsolation.broker.quiet())lease=OutputIsolation.broker.offer(spec)
    if(lease==null){
     // Speech or another verified output may have started while synthesizing. Keep the same short PCM.
     synchronized(pending){if(epoch.get()==acceptedEpoch && job.isActive)queueLocked(request.copy(prepared=rendered))}
     delay(200)
     return
    }
    player=NativeOutputPlayer(app,lease!!)
    if(app.getSharedPreferences("settings",0).getBoolean("reminder_media_feedback",false))media=ReminderMediaControl(app,alert,lease!!,player!!)
    player!!.play(pcm,true,preparedRoute=route,onAudioStarted={media?.start()},valid=::valid)
    delivery(app,alert,if(rendered.second)"PRIVATE_AUDIO_BRIEF_ATTEMPTED_ISOLATED"else "PRIVATE_AUDIO_ATTEMPTED_ISOLATED")
   }catch(error:Exception){
    val attempt=lease
    val failure=attempt?.failure
    waitingForReadiness=error is AwaitingReadiness&&attempt==null
    retryBeforeGrant=(waitingForReadiness||yieldToUrgent)&&attempt==null
    if(attempt!=null)synchronized(attempt){
     retryBeforeGrant=!attempt.granted&&!attempt.audible&&
      (attempt.failure=="CAPTURE_WINDOW_CLOSED_BEFORE_STOP" || attempt.claimedBy==null&&
       (error is java.util.concurrent.TimeoutException || attempt.failure in setOf("SOURCE_CONTEXT_OR_DEADLINE_CHANGED","PREEMPTED_BEFORE_CAPTURE_STOP")))
     attempt.cancel("PRIVATE_OUTPUT_NOT_COMPLETED")
    }
    if(!retryBeforeGrant)delivery(app,alert,if(attempt?.audible==true)"TEXT_PRIVATE_OUTPUT_INTERRUPTED"
     else ReminderSpeechPolicy.failedBeforePlayback(failure,error.message))
   }
   catch(_:LinkageError){delivery(app,alert,"TEXT_PRIVATE_OUTPUT_UNAVAILABLE")}
   finally{
    media?.close()
    val stopped=player?.close()?:true
    lease?.complete(stopped)
    if(retryBeforeGrant && stopped && job.isActive && authorizationCurrent() &&
       System.currentTimeMillis()<alert.expiresAt && AudioDeviceState.get(app).current(route,alert.generation)){
     synchronized(pending){if(epoch.get()==acceptedEpoch)queueLocked(request.copy(prepared=prepared))}
    }
   }
   if(waitingForReadiness)delay(200)
 }
 private fun <T> readCurrentSources(action:()->T):T?=try{
  OperationGate.tryShared(action)
 }catch(_:SQLiteException){null}

 private fun delivery(app:Context,alert:RuleAlert,status:String){LocalStore.writes.execute{
  try{
   if(app.getSharedPreferences("settings",0).getLong("generation",0)==alert.generation)
    LocalStore.get(app).reminders().delivery(alert.id,status)
  }catch(_:SQLiteException){ /* Playback must not be retried for an accounting write. */ }
 }}
}
