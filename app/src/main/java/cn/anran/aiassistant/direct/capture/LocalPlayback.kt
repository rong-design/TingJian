package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.media.AudioRouting
import android.media.MediaPlayer
import android.media.MediaRouter
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream

data class PlaybackView(val label:String="",val playing:Boolean=false,val positionMs:Long=0,val durationMs:Long=0,val speed:Float=1f,val startMs:Long=0,val sourceId:String?=null,val timelineStartMs:Long?=null)

internal data class LocalPlaybackTicket(val interruption:Long,val requestId:Long,val routes:Set<Int>?,val legacyRoute:MediaRouter.RouteInfo?)
internal data class PlaybackFailure(val sourceId:String,val message:String)

/** User-initiated local audition. No cloud/TTS; recording must be paused or OFF. */
object LocalPlayback {
 val status=MutableStateFlow("未播放")
 val state=MutableStateFlow(PlaybackView())
 private val failure=MutableStateFlow<PlaybackFailure?>(null)
 internal val auditionFailure=failure.asStateFlow()
 private val interruption=MutableStateFlow(0L)
 val interruptions=interruption.asStateFlow()
 private var player:MediaPlayer?=null
 private var excerpt:WaveExcerpt?=null
 private var temporary:File?=null
 private var manager:AudioManager?=null
 private var focus:AudioFocusRequest?=null
 private val handler=Handler(Looper.getMainLooper())
 private var endAt=Long.MAX_VALUE
 private var startAt=0L
 private var seekPending=false
 private var ticket:LocalPlaybackTicket?=null
 private var onFinished:(()->Unit)?=null
 // Attach only to the exact player just started. A route change, error, replacing the
 // player or an explicit stop drops the callback and must never advance a playlist.
 @Synchronized internal fun afterExcerpt(request:LocalPlaybackTicket,action:()->Unit){
  check(ticket===request&&player!=null&&excerpt!=null)
  onFinished=action
 }
 @Synchronized internal fun stopExcerpt(request:LocalPlaybackTicket){
  if(ticket===request)stop()
 }
 private fun finished(){
  val advance=onFinished
  stop()
  advance?.invoke()
 }
 private var routeListener:AudioRouting.OnRoutingChangedListener?=null
 private var lastRoute:Int?=null
 private var newestRequest=0L
 private var playbackContext:Context?=null
 // Includes preparing, seeking and paused players. Never stop playback to reclaim space.
 @Synchronized internal fun idleForRetention()=player==null&&ticket==null&&excerpt==null
 @Synchronized internal fun removeWhenIdle(remove:()->Boolean)=idleForRetention()&&remove()
 private val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
  .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

 private fun outputDevices(manager:AudioManager):Set<Int>? = if(Build.VERSION.SDK_INT>=33)
  runCatching{manager.getAudioDevicesForAttributes(attributes).map{it.id}.toSet()}.getOrDefault(emptySet()) else null

 private fun selectedLegacyRoute(context:Context):MediaRouter.RouteInfo? =
  if(Build.VERSION.SDK_INT>=33)null else context.getSystemService(MediaRouter::class.java)?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)

 @Synchronized internal fun request(context:Context):LocalPlaybackTicket {
  stop()
  failure.value=null
  newestRequest++
  return LocalPlaybackTicket(interruption.value,newestRequest,outputDevices(context.getSystemService(AudioManager::class.java)),selectedLegacyRoute(context))
 }

 @Synchronized internal fun current(context:Context,request:LocalPlaybackTicket):Boolean =
  request.interruption==interruption.value&&request.requestId==newestRequest&&
   HistoryPlaybackPolicy.routeMatches(request.routes,outputDevices(context.getSystemService(AudioManager::class.java)))&&
   (Build.VERSION.SDK_INT>=33||request.legacyRoute!=null&&request.legacyRoute===selectedLegacyRoute(context))

 internal fun micQuiet():Boolean {
  val capture=CaptureStatus.state.value
  return HistoryPlaybackPolicy.quiet(capture.mode,capture.inputRecovering,CaptureStatus.owner.get()==null)
 }
 private fun stillAllowed(context:Context,request:LocalPlaybackTicket,manager:AudioManager)=
  current(context,request)&&
   manager.mode==AudioManager.MODE_NORMAL&&micQuiet()&&OutputIsolation.broker.canCapture()

 private fun routeStillAllowed(current:MediaPlayer):Boolean {
  if(Build.VERSION.SDK_INT<28)return true
  val observed=current.routedDevice?.id
  if(HistoryPlaybackPolicy.actualRouteChanged(lastRoute,observed,ticket?.routes)){
   fail("实际播放设备已变化，已停止播放，请重新选择", invalidate=true)
   return false
  }
  if(observed!=null)lastRoute=observed
  return true
 }

 private fun fail(message:String,invalidate:Boolean=false){
  val source=state.value.sourceId
  if(invalidate)interrupt() else stop()
  status.value=message
  if(source!=null)failure.value=PlaybackFailure(source,message)
 }

 private val tick=object:Runnable{override fun run(){synchronized(this@LocalPlayback){
  val current=player?:return
  runCatching{
   val playing=current.isPlaying
   if(playing&&!routeStillAllowed(current))return
   val position=current.currentPosition.toLong()
   if(position>=endAt){finished();return}
   state.value=state.value.copy(positionMs=position,playing=playing)
   handler.postDelayed(this,100)
  }.onFailure{fail("无法读取本机播放状态，请重试")}
 }}}
 @Synchronized internal fun play(context:Context,file:File,request:LocalPlaybackTicket,deleteAfter:Boolean=false,
  startMs:Long=0,endMs:Long?=null,label:String="本机音频",sourceId:String?=null,recordingRange:LongRange?=null,recordingSamples:Long=0,timelineStartSample:Long?=null){
  val audioManager=context.applicationContext.getSystemService(AudioManager::class.java)
  if(!stillAllowed(context,request,audioManager)){if(deleteAfter)file.delete();error("输出、采集或页面已变化，请重新播放")}
  stop();temporary=if(deleteAfter)file else null
  val next=MediaPlayer();player=next
  try{
   playbackContext=context.applicationContext;manager=audioManager;ticket=request
   focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes).setOnAudioFocusChangeListener({change->synchronized(this){if(change<0&&player===next)fail("系统音频被其他应用占用，请重新试听")}},handler).build()
   check(manager!!.requestAudioFocus(focus!!)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
   next.setAudioAttributes(attributes)
   if(recordingRange==null)FileInputStream(file).use{next.setDataSource(it.fd)} else{
    val slice=WaveExcerpt(file,recordingRange.first,Math.addExact(recordingRange.last,1L),recordingSamples)
    excerpt=slice
    next.setDataSource(object:android.media.MediaDataSource(){
     override fun getSize()=slice.bytes
     override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int)=slice.read(position,buffer,offset,size)
     override fun close()=slice.close()
    })
   }
   if(Build.VERSION.SDK_INT>=28){
    val listener=AudioRouting.OnRoutingChangedListener{synchronized(this){if(player===next&&next.isPlaying)routeStillAllowed(next)}}
    routeListener=listener
    next.addOnRoutingChangedListener(listener,handler)
   }
   next.setOnCompletionListener{synchronized(this){if(player===next)finished()}};next.setOnErrorListener{_,_,_->synchronized(this){if(player===next)fail("本机播放失败，请重新试听")};true};next.prepare()
   val duration=next.duration.toLong();endAt=(endMs?:duration).coerceAtMost(duration);require(startMs>=0&&startMs<endAt)
   startAt=startMs;state.value=PlaybackView(label,false,startMs,endAt,startMs=startMs,sourceId=sourceId,timelineStartMs=timelineStartSample?.div(16));status.value="正在定位本机音频"
   fun start(){synchronized(this){if(player!==next)return;if(!stillAllowed(context,request,audioManager)){fail("输出或采集已变化，请重新播放",invalidate=true);return};next.start();status.value="本机播放中";handler.removeCallbacks(tick);handler.post(tick)}}
   if(startMs>0){seekPending=true;next.setOnSeekCompleteListener{synchronized(this){if(player===next){seekPending=false;next.setOnSeekCompleteListener(null);start()}}};next.seekTo(startMs,MediaPlayer.SEEK_CLOSEST);handler.postDelayed({synchronized(this){if(player===next&&seekPending)fail("定位未完成，请重试")}},5000)}else start()
  }
  catch(error:Exception){stop();status.value="本机播放未完成";throw error}
 }
 @Synchronized fun togglePause(){val current=player?:return;if(seekPending)return;runCatching{if(current.isPlaying){current.pause();focus?.let{manager?.abandonAudioFocusRequest(it)};state.value=state.value.copy(playing=false)}else{val currentManager=checkNotNull(manager);check(stillAllowed(checkNotNull(playbackContext),checkNotNull(ticket),currentManager));check(currentManager.requestAudioFocus(focus!!)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED);current.start();if(!routeStillAllowed(current))return;state.value=state.value.copy(playing=true)}}.onFailure{status.value="播放状态或音频焦点已变化，请重新打开"}}
 @Synchronized fun seek(position:Long){val current=player?:return;if(seekPending)return;current.seekTo(position.coerceIn(startAt,endAt-1),MediaPlayer.SEEK_CLOSEST)}
 @Synchronized fun speed(value:Float){require(value in 0.5f..2f);val current=player?:return;if(seekPending)return;runCatching{val wasPlaying=current.isPlaying;current.playbackParams=current.playbackParams.setSpeed(value);if(!wasPlaying)current.pause();state.value=state.value.copy(speed=value)}.onFailure{status.value="该设备未能应用倍速，保持实际播放设置"}}
 @Synchronized fun clearOrphanAuditions(context:android.content.Context){File(context.cacheDir,"voice-audition").listFiles()?.filter{it.isFile&&it.extension=="wav"&&it!=temporary}?.forEach{it.delete()}}
 @Synchronized fun interrupt(){interruption.value++;stop()}
 @Synchronized fun stop(){onFinished=null;handler.removeCallbacks(tick);if(Build.VERSION.SDK_INT>=28)routeListener?.let{listener->runCatching{player?.removeOnRoutingChangedListener(listener)}};routeListener=null;ticket=null;lastRoute=null;playbackContext=null;runCatching{player?.stop()};runCatching{player?.release()};player=null;runCatching{excerpt?.close()};excerpt=null;seekPending=false;focus?.let{request->runCatching{manager?.abandonAudioFocusRequest(request)}};focus=null;manager=null;temporary?.delete();temporary=null;status.value="未播放";state.value=PlaybackView()}
}
