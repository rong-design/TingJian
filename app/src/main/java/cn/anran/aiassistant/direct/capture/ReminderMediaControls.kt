package cn.anran.aiassistant.direct.capture

import android.content.*
import android.media.session.*
import android.os.*
import android.view.KeyEvent
import cn.anran.aiassistant.direct.data.RuleAlert
import cn.anran.aiassistant.direct.maintenance.*
import cn.anran.aiassistant.direct.strategy.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID
import java.util.concurrent.atomic.*

data class MediaControlView(val phase:String="OFF",val message:String="媒体按键反馈默认关闭；设备支持情况待真机验证",val receivedAt:Long?=null)
object ReminderMediaControls {
 val state=MutableStateFlow(MediaControlView())
 private val active=AtomicReference<ReminderMediaControl?>();private val revision=AtomicLong();private val latest=AtomicReference<String?>();private val releaseFailed=AtomicBoolean()
 @Synchronized fun install(control:ReminderMediaControl):Long? {if(releaseFailed.get()){state.value=MediaControlView("RELEASE_UNCONFIRMED","此前媒体控制资源结束未确认，请完全退出应用后重试");return null};if(!active.compareAndSet(null,control))return null;latest.set(control.id);return revision.get()}
 @Synchronized fun publish(control:ReminderMediaControl,epoch:Long,view:MediaControlView){if(revision.get()==epoch&&latest.get()==control.id&&control.currentGeneration())state.value=view}
 fun ended(control:ReminderMediaControl,confirmed:Boolean){active.compareAndSet(control,null);if(!confirmed)releaseFailed.set(true)}
 fun key(event:KeyEvent)=active.get()?.key(event)==true
 fun stop(){active.get()?.close()}
 fun forget(){val previous=synchronized(this){revision.incrementAndGet();latest.set(null);state.value=MediaControlView();active.getAndSet(null)};previous?.close()}
}

/** Temporary session, without a receiver that could restart playback or capture. Contains no reminder metadata. */
class ReminderMediaControl(private val app:Context,private val alert:RuleAlert,private val lease:OutputLease,private val player:NativeOutputPlayer){
 val id=UUID.randomUUID().toString();private var lifecycle=-1L;private val mutex=Any()
 @Volatile private var session:MediaSession?=null;@Volatile private var closed=false
 @Volatile private var policy:MediaFeedbackPolicy?=null
 @Volatile private var releasedOkay=true
 private val authority=ReminderFeedback.intent(alert,"MEDIA_CONTROL")
 private val prefs=app.getSharedPreferences("settings",0)
 fun currentGeneration()=prefs.getLong("generation",0)==alert.generation
 private fun valid():Boolean {val capture=CaptureStatus.state.value;return !closed&&lease.granted&&lease.audible&&!lease.cancelled&&!lease.completion.isDone&&OperationGate.epoch.get()==authority.epoch&&!OperationGate.busy&&!MaintenanceLedger.pending(app)&&currentGeneration()&&prefs.getBoolean("reminder_media_feedback",false)&&StrategyRepository.get(app).revisions.value==alert.configRevision&&capture.mode=="OUTPUT_ISOLATED"&&capture.outputToken==lease.spec.id&&capture.logicalId==alert.logicalId}
 fun start(){
  if(!valid()||player.mediaFeedback{MediaFeedbackDecision.CONSUME}==MediaFeedbackDecision.IGNORE)return
  val installed=ReminderMediaControls.install(this)?:return;lifecycle=installed
  try{synchronized(mutex){
   check(valid());policy=MediaFeedbackPolicy(SystemClock.elapsedRealtime())
   val created=MediaSession(app,"PrivateReminderFeedback");session=created
   if(Build.VERSION.SDK_INT>=31)created.setMediaButtonBroadcastReceiver(null)else{@Suppress("DEPRECATION") created.setMediaButtonReceiver(null)}
   created.setCallback(object:MediaSession.Callback(){
    override fun onMediaButtonEvent(intent:Intent):Boolean {
     if(intent.action!=Intent.ACTION_MEDIA_BUTTON)return false
     val event=if(Build.VERSION.SDK_INT>=33)intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT,KeyEvent::class.java)else{@Suppress("DEPRECATION") intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)}
     return event?.let(::key)?:false
    }
    override fun onPause(){pause()}
    override fun onPlay(){pause()} // Feedback only while audible; never starts playback or capture.
   },Handler(Looper.getMainLooper()))
   created.setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE).setState(PlaybackState.STATE_PLAYING,0,1f).build())
   check(valid());created.isActive=true
   ReminderMediaControls.publish(this,lifecycle,MediaControlView("ARMED","媒体控制已注册；仅播报期间有效，本设备按键仍待验证"))
  }}catch(_:Exception){ReminderMediaControls.publish(this,lifecycle,MediaControlView("UNAVAILABLE","本次媒体控制未能注册；可使用屏幕反馈"));close()}
 }
 fun key(event:KeyEvent):Boolean {
  if(!valid())return false
  val decision=player.mediaFeedback{if(!valid())MediaFeedbackDecision.IGNORE else policy?.key(event.action,event.keyCode,event.repeatCount,event.eventTime,event.downTime,SystemClock.elapsedRealtime(),event.isCanceled)?:MediaFeedbackDecision.IGNORE}
  if(decision==MediaFeedbackDecision.FEEDBACK)accepted()
  else if(decision==MediaFeedbackDecision.CONSUME)ReminderMediaControls.publish(this,lifecycle,MediaControlView("EVENT_ONLY","已收到系统按键，尚未满足有效短按；未标记提醒，也不证明来自蓝牙硬件",System.currentTimeMillis()))
  return decision!=MediaFeedbackDecision.IGNORE
 }
 private fun pause(){
  if(!valid())return
  val decision=player.mediaFeedback{if(valid()&&policy?.pause(SystemClock.elapsedRealtime())==true)MediaFeedbackDecision.FEEDBACK else MediaFeedbackDecision.IGNORE}
  if(decision==MediaFeedbackDecision.FEEDBACK)accepted()
 }
 private fun accepted(){
  val received=System.currentTimeMillis();val intent=authority
  ReminderMediaControls.publish(this,lifecycle,MediaControlView("RECEIVED","已收到系统媒体控制，正在核对该提醒；这不证明事件来自蓝牙硬件",received))
  lease.cancel("USER_MEDIA_FEEDBACK");close()
  ReminderFeedback.submit(app,intent){changed->ReminderMediaControls.publish(this,lifecycle,if(!releasedOkay)MediaControlView("RELEASE_UNCONFIRMED","反馈已核对，但媒体控制资源结束未确认；请完全退出应用后重试",received)else MediaControlView(if(changed)"APPLIED"else "REJECTED",if(changed)"该提醒已标记无用；未修改规则或训练模型"else "提醒或数据状态已变化，未应用旧反馈",received))}
 }
 fun close(){synchronized(mutex){
  closed=true;policy?.close();policy=null
  val old=session;session=null
  if(old!=null){runCatching{old.isActive=false};runCatching{old.setCallback(null)};val released=runCatching{old.release()}.isSuccess;if(!released)releasedOkay=false;ReminderMediaControls.ended(this,released)
   if(released&&ReminderMediaControls.state.value.phase in setOf("ARMED","EVENT_ONLY","RECEIVED"))ReminderMediaControls.publish(this,lifecycle,MediaControlView("ENDED","本次媒体控制已释放；设备支持情况仍需真机验证",ReminderMediaControls.state.value.receivedAt))
   if(!released)ReminderMediaControls.publish(this,lifecycle,MediaControlView("RELEASE_UNCONFIRMED","媒体控制资源结束未确认；已禁止旧反馈，请完全退出应用后重试"))
  }else ReminderMediaControls.ended(this,true)
 }}
}
