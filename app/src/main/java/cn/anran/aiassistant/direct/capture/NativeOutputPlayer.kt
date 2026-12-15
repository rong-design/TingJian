package cn.anran.aiassistant.direct.capture

import android.app.NotificationManager
import android.content.Context
import android.media.*
import android.os.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Automated outputs require capture isolation. A user-started audition may share an active recording. */
class NativeOutputPlayer(private val context:Context,private val lease:OutputLease,private val onClosed:()->Unit={}){
 private class LostRoute(val notify:Boolean,reason:String):IllegalStateException(reason)
 private val manager=context.getSystemService(AudioManager::class.java)
 private val devices=AudioDeviceState.get(context)
 private var track:AudioTrack?=null
 private var focus:AudioFocusRequest?=null
 private var listener:AudioRouting.OnRoutingChangedListener?=null
 private val released=AtomicBoolean(true)
 @Volatile private var mediaRoute:(()->Boolean)?=null
 fun mediaFeedback(action:()->MediaFeedbackDecision):MediaFeedbackDecision=runCatching{lease.audio{if(lease.audible&&mediaRoute?.invoke()==true)action()else MediaFeedbackDecision.IGNORE}}.getOrDefault(MediaFeedbackDecision.IGNORE)
 fun close():Boolean {val confirmed=synchronized(lease){
  mediaRoute=null
  val output=track
  if(output!=null){runCatching{output.setVolume(0f)};runCatching{output.pause()};runCatching{output.flush()};listener?.let{runCatching{output.removeOnRoutingChangedListener(it)}}
   if(runCatching{output.release()}.isSuccess){track=null;released.set(true)}
 };focus?.let{runCatching{manager.abandonAudioFocusRequest(it)}};focus=null;released.get()
 };if(confirmed){onClosed();devices.stopped(lease.spec.id)};return confirmed}
 internal fun play(pcm:OutputPcm,privateOnly:Boolean,preparedRoute:PreparedOutputRoute,onAudioStarted:()->Unit={},cuePreview:Boolean=false,prepareAudition:(()->Unit)?=null,valid:()->Boolean){
  require(!cuePreview||privateOnly&&lease.spec.kind==OutputKind.AUDITION)
  playTrack(pcm,emptyList<OutputPcm>().iterator(),privateOnly,preparedRoute,{},onAudioStarted,valid,null,cuePreview,prepareAudition=prepareAudition)
 }
 internal fun playReply(first:OutputPcm,remaining:Iterator<OutputPcm>,route:PreparedOutputRoute,beforeAudible:()->Unit,onAudioStarted:()->Unit,
  valid:()->Boolean,meeting:MeetingReplyCapture?,preparePlayback:(()->Unit)?=null,verifyPhrase:(()->Unit)?=null,
  observeWhileWaiting:((()->Unit)->Unit)?=null){
  require(lease.spec.kind==OutputKind.WAKE_REPLY)
  playTrack(first,remaining,true,route,beforeAudible,onAudioStarted,valid,meeting,false,prepareAudition=preparePlayback,
   verifyPhrase=verifyPhrase,observeWhileWaiting=observeWhileWaiting)
 }
 internal fun playSample(bytes:ByteArray,route:PreparedOutputRoute,prepareAudition:()->Unit,onAudioStarted:()->Unit,valid:()->Boolean){
  require(lease.spec.kind==OutputKind.AUDITION&&bytes.size in 160000..960000&&bytes.size%2==0)
  val chunkBytes=WaveHeader.RATE*2*6
  val chunks=(bytes.indices step chunkBytes).asSequence().map{at->
   OutputPcm(WaveHeader.RATE,1,bytes.copyOfRange(at,minOf(at+chunkBytes,bytes.size)))
  }.iterator()
  playTrack(chunks.next(),chunks,true,route,{},onAudioStarted,valid,null,false,sampleMillis=bytes.size/32L,prepareAudition=prepareAudition)
 }
 private fun playTrack(pcm:OutputPcm,remaining:Iterator<OutputPcm>,privateOnly:Boolean,preparedRoute:PreparedOutputRoute,beforeAudible:()->Unit,onAudioStarted:()->Unit,
  valid:()->Boolean,meeting:MeetingReplyCapture?,cuePreview:Boolean,sampleMillis:Long=0,prepareAudition:(()->Unit)?=null,
  verifyPhrase:(()->Unit)?=null,observeWhileWaiting:((()->Unit)->Unit)?=null){
  require(lease.permission.get((lease.spec.expiresAt-SystemClock.elapsedRealtime()).coerceAtLeast(1),TimeUnit.MILLISECONDS))
  val expires=SystemClock.elapsedRealtime()+if(lease.spec.kind==OutputKind.WAKE_REPLY)OutputPolicy.WAKE_REPLY_WINDOW_MS else OutputPolicy.MAX_WINDOW_MS+sampleMillis
  val prepared=preparedRoute
  val target=prepared.device
  val targetEndpoint=AudioDeviceState.endpoint(target)
  val generation=lease.spec.generation
  val cue=lease.spec.kind==OutputKind.START_CUE||cuePreview
  val speech=privateOnly&&!cue
  fun allowed()=systemAllows(context,speech||cue)
  fun guard(){
   check(!lease.cancelled&&SystemClock.elapsedRealtime()<expires){"OUTPUT_NOT_CURRENT"}
   check(allowed()){"SYSTEM_AUDIO_BLOCKED"}
   check(devices.current(prepared,generation)&&valid()){"OUTPUT_NOT_CURRENT"}
  }
  guard()
  val attributes=AudioAttributes.Builder().setUsage(if(speech||cue)AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(if(speech)AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_SONIFICATION)
   .apply{if((cue||sampleMillis>0)&&Build.VERSION.SDK_INT>=29)setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)}.build()
  focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes).setOnAudioFocusChangeListener({change->if(change<0)lease.cancel("AUDIO_FOCUS_LOST")},Handler(Looper.getMainLooper())).build()
  check(manager.requestAudioFocus(focus!!)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED){"AUDIO_FOCUS_DENIED"}
  val channel=if(pcm.channels==1)AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
  val minimum=AudioTrack.getMinBufferSize(pcm.rate,channel,AudioFormat.ENCODING_PCM_16BIT);check(minimum>0)
  guard()
  // A concurrent close must not report success while native construction has no installed handle yet.
  lease.audio{released.set(false)}
  val created=try{
   AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(AudioFormat.Builder().setSampleRate(pcm.rate).setChannelMask(channel).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minimum,pcm.rate*pcm.frameBytes/5)).build()
  }catch(error:Throwable){synchronized(lease){released.set(true)};throw error}
  synchronized(lease){track=created}
  lease.onAbort{close()}
  val output=track?:error("OUTPUT_CANCELLED")
  check(output.state==AudioTrack.STATE_INITIALIZED)
  lease.audio {
   if (!output.setPreferredDevice(target)) {
    lease.cancel("OUTPUT_ROUTE_REFUSED")
    error("OUTPUT_ROUTE_REFUSED")
   }
  }
  var verified:Set<OutputEndpoint>?=null
  fun route()=runCatching{OutputRoutePolicy.snapshot(AudioDeviceState.routed(output).map(AudioDeviceState::endpoint),privateOnly,targetEndpoint,
   allowSpeaker=!cue&&prepared.preference==OutputRoutePolicy.SPEAKER)}.getOrNull()
  fun rejectRoute(reason:String):Nothing {
   val notify=devices.blockLostRoute(lease.spec.id,generation,prepared,verified?:setOfNotNull(targetEndpoint))
   lease.cancel(reason)
   throw LostRoute(notify,reason)
  }
  fun <T> checkedAudio(action:()->T):T=try{
   lease.audio(action)
  }catch(error:LostRoute){
   if(error.notify)ReminderHaptics.deviceChanged(context,generation)
   throw error
  }
  fun <T> withRoute(action:(Set<OutputEndpoint>)->T):T=checkedAudio{
   check(track===output&&!released.get())
   val actual=route()
   if(actual==null||actual!=verified||!devices.current(prepared,generation))rejectRoute("OUTPUT_ROUTE_LOST")
   action(actual)
  }
  lease.audio{check(output.setVolume(0f)==AudioTrack.SUCCESS);output.play()}
  val zeros=ByteArray(maxOf(pcm.frameBytes,pcm.rate*pcm.frameBytes/50))
  val routeBudget=if(privateOnly)OutputRoutePolicy.silentProbeMillis(target.type)else 500L
  val probeUntil=OutputPolicy.routeProbeUntil(lease.spec,expires,SystemClock.elapsedRealtime(),routeBudget)
  var primingFrames=0L
  var observed=lease.audio{route()}
  while(observed==null&&SystemClock.elapsedRealtime()<probeUntil){
   guard()
   val count=lease.audio{output.write(zeros,0,zeros.size,AudioTrack.WRITE_NON_BLOCKING)}
   check(count>=0&&count%pcm.frameBytes==0)
   primingFrames+=count/pcm.frameBytes
   Thread.sleep(20)
   observed=lease.audio{route()}
  }
  if(observed==null)checkedAudio{rejectRoute("OUTPUT_ROUTE_NOT_CONFIRMED")}
  guard()
  // Keep the same running track. Pausing makes its routing observation unavailable.
  lease.audio{
   verified=observed
   val routeListener=AudioRouting.OnRoutingChangedListener{
    // A notification can describe an intervening route change even when a fresh sample is back on the headset.
    runCatching{checkedAudio{if(track===output&&!released.get())rejectRoute("OUTPUT_ROUTE_CHANGED")}}
   }
   listener=routeListener
   output.addOnRoutingChangedListener(routeListener,Handler(Looper.getMainLooper()))
  }
  val startThreshold=withRoute{
   devices.observed(lease.spec.id,it,generation,prepared)
   if(Build.VERSION.SDK_INT>=31)output.startThresholdInFrames else output.bufferSizeInFrames
  }
  check(startThreshold>0)
  val timing=meeting?.timing
  val echo=meeting?.echo
  val streamedEcho=meeting?.streamedEcho?.takeIf{echo!=null}
  var announced=false
  var acceptedFrames=primingFrames
  val renderTimestamp=timing?.let{AudioTimestamp()}
  var lastRenderPoll:Long?=null
  fun pollClock(){
   if(timing==null||renderTimestamp==null||lease.cancelled)return
   val now=System.nanoTime()
   if(lastRenderPoll?.let{now-it<80_000_000}==true)return
   lastRenderPoll=now
   val underruns=runCatching{output.underrunCount}.getOrNull()
   val stamp=runCatching{
    if(output.getTimestamp(renderTimestamp))AudioFrameTime(renderTimestamp.framePosition and 0xffff_ffffL,renderTimestamp.nanoTime) else null
   }.getOrNull()
   timing.outputObservation(stamp,underruns,now)
  }
  fun observeProof(){
   if(streamedEcho==null)return
   guard()
   pollClock()
   val head=withRoute{output.playbackHeadPosition.toLong() and 0xffff_ffffL}
   if(head<=acceptedFrames)streamedEcho.rendered(head)
  }
  observeWhileWaiting?.invoke(::observeProof)
  fun write(bytes:ByteArray,offset:Int,size:Int,spoken:Boolean=true):Int{
   guard()
   val written=withRoute{output.write(bytes,offset,size,AudioTrack.WRITE_NON_BLOCKING)}
   check(written>=0&&written%pcm.frameBytes==0)
   if(written>0&&spoken&&!announced){announced=true;runCatching(onAudioStarted)}
   if(written>0&&timing!=null&&renderTimestamp!=null&&!lease.cancelled){
    val first=acceptedFrames
    acceptedFrames+=written/pcm.frameBytes
    echo?.written(bytes,offset,written,pcm.channels,pcm.rate,first)
    timing.written(pcm.rate,first,acceptedFrames,spoken)
    pollClock()
   }
   if(written==0)Thread.sleep(10)
   return written
  }
  fun padToStart(queued:Long):Long{
   val required=OutputPolicy.paddingFrames(startThreshold,queued)
   var sent=0L
   while(sent<required){
    val frames=minOf(zeros.size/pcm.frameBytes,(required-sent).toInt())
    sent+=write(zeros,0,frames*pcm.frameBytes,spoken=false)/pcm.frameBytes
   }
   return sent
  }
  if(privateOnly)mediaRoute={allowed()&&devices.current(prepared,generation)&&route()?.let{it==verified&&it.all{port->port.type in setOf(7,8,23,26)}}==true}
  guard()
  // A durable recording guard may require SQLite I/O. Keep the track silent and cancellation unblocked.
  if(prepareAudition!=null){prepareAudition();guard()}
  withRoute{
   beforeAudible()
   val volume=when{cue->ConversationCueAudio.GAIN;speech->0.5f;else->0.18f}
   check(output.setVolume(volume)==AudioTrack.SUCCESS)
   lease.markAudible()
  }
  var spokenFrames=0L
  var silenceFrames=0L
  var chunk=pcm
  while(true){
   var at=0
   try{
    // A prepared phrase may have waited for synthesis or for the preceding audio. Recheck its sources off the track lock.
    verifyPhrase?.invoke()
    check(chunk.rate==pcm.rate&&chunk.channels==pcm.channels)
    streamedEcho?.writing(acceptedFrames,acceptedFrames+chunk.frames)
    while(at<chunk.bytes.size){
     val written=write(chunk.bytes,at,minOf(zeros.size,chunk.bytes.size-at))
     at+=written
    }
    spokenFrames+=chunk.frames
   }finally{if(lease.spec.kind==OutputKind.WAKE_REPLY||sampleMillis>0)chunk.bytes.fill(0)}
   if(lease.spec.kind==OutputKind.WAKE_REPLY) silenceFrames+=padToStart(primingFrames+spokenFrames+silenceFrames)
   guard()
   observeProof()
   if(!remaining.hasNext())break
   chunk=remaining.next()
  }
  val writtenFrames=primingFrames+spokenFrames+silenceFrames
  val padded=padToStart(writtenFrames)
  // The head is a framework observation, not proof of the acoustic tail on Bluetooth/OEM hardware.
  while(true){
   guard()
   pollClock()
   if(withRoute{OutputPolicy.reachedEnd(output.playbackHeadPosition,writtenFrames+padded)}){
    observeProof()
    break
   }
   Thread.sleep(20)
  }
 }
 companion object {
  fun privateRoute(type:Int)=OutputRoutePolicy.privateType(type)
  fun genericRoute(type:Int)=OutputRoutePolicy.genericType(type)
  internal fun systemAllows(context:Context,privateOnly:Boolean):Boolean {
   if(privateOnly)return mediaBlockReason(context)==null
   val manager=context.getSystemService(AudioManager::class.java)
   if(manager.mode!=AudioManager.MODE_NORMAL)return false
   val notifications=context.getSystemService(NotificationManager::class.java)
   val filter=notifications.currentInterruptionFilter
   return filter==NotificationManager.INTERRUPTION_FILTER_ALL&&manager.ringerMode==AudioManager.RINGER_MODE_NORMAL&&manager.getStreamVolume(AudioManager.STREAM_SYSTEM)>0
  }
  internal fun mediaBlockReason(context:Context):String? {
   val manager=context.getSystemService(AudioManager::class.java)
   if(manager.mode!=AudioManager.MODE_NORMAL)return "系统通话或通信占用音频"
   val notifications=context.getSystemService(NotificationManager::class.java)
   val filter=notifications.currentInterruptionFilter
   val policy=if(filter==NotificationManager.INTERRUPTION_FILTER_PRIORITY&&Build.VERSION.SDK_INT>=28){
    runCatching{if(Build.VERSION.SDK_INT>=30)notifications.consolidatedNotificationPolicy else notifications.notificationPolicy}.getOrNull()
   }else null
   // On devices that restrict policy inspection, the effective media stream mute is authoritative.
   return OutputPolicy.mediaBlock(manager.getStreamVolume(AudioManager.STREAM_MUSIC),manager.isStreamMute(AudioManager.STREAM_MUSIC),
    filter==NotificationManager.INTERRUPTION_FILTER_NONE,policy?.let{it.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA != 0})
  }
 }
}
