package cn.anran.aiassistant.direct.capture

import java.util.UUID

enum class OutputKind { START_CUE, PRIVATE_REMINDER, AUDITION, WAKE_REPLY }
data class OutputSpec(val id:String=UUID.randomUUID().toString(),val kind:OutputKind,val recording:String,val generation:Long,val configRevision:Long,val requestedAt:Long,val expiresAt:Long,val priority:Int,val explicitHighPriority:Boolean=false){
 init{require(recording.isNotBlank()&&generation>=0&&configRevision>=1&&requestedAt>=0&&expiresAt>requestedAt&&expiresAt-requestedAt<=8000&&priority in 0..100)}
 val quietMs:Long get()=if(kind==OutputKind.START_CUE)400 else OutputPolicy.speechPauseMs(kind==OutputKind.PRIVATE_REMINDER&&explicitHighPriority)
 val reason:String get()=if(kind==OutputKind.START_CUE) "OUTPUT_CUE" else "LOCAL_OUTPUT"
}
data class OutputCapture(val mode:String,val recording:String?,val generation:Long,val configRevision:Long,val now:Long,val lastHuman:Long,val lastOutputEnded:Long?,
 val capturedSamples:Long=0,val previousIsolatedRecording:String?=null)
enum class OutputReadiness { READY, WAIT, DROP }
object OutputPolicy {
 const val MAX_WINDOW_MS=10000L
 internal const val WAKE_REPLY_WINDOW_MS=45_000L
 const val TAIL_MS=250L
 const val MIN_CAPTURE_MS=3000L
 internal fun speechPauseMs(explicitHighPriority:Boolean)=if(explicitHighPriority)350L else 1200L
 internal fun mediaBlock(volume:Int,muted:Boolean,totalSilence:Boolean,priorityAllowsMedia:Boolean?):String? = when{
  totalSilence||priorityAllowsMedia==false->"勿扰禁止媒体声音"
  volume<=0->"媒体音量为零"
  muted->"媒体已静音"
  else->null
 }
 internal fun mediaAllowed(volume:Int,muted:Boolean,totalSilence:Boolean,priorityAllowsMedia:Boolean?) =
  mediaBlock(volume,muted,totalSilence,priorityAllowsMedia)==null
 fun readiness(spec:OutputSpec,state:OutputCapture):OutputReadiness {
  if(spec.kind==OutputKind.AUDITION||spec.kind==OutputKind.WAKE_REPLY)return OutputReadiness.DROP
  if(state.now<spec.requestedAt||state.now>=spec.expiresAt||state.mode!="ACTIVE"||state.recording!=spec.recording||state.generation!=spec.generation||state.configRevision!=spec.configRevision)return OutputReadiness.DROP
  if(state.lastHuman>state.now)return OutputReadiness.DROP
  if(state.now-state.lastHuman<spec.quietMs)return OutputReadiness.WAIT
  if(state.lastOutputEnded?.let{state.now<it||state.now-it<MIN_CAPTURE_MS}==true)return OutputReadiness.WAIT
  if(spec.kind==OutputKind.PRIVATE_REMINDER&&state.previousIsolatedRecording!=null&&
   (state.recording==state.previousIsolatedRecording||state.capturedSamples<MIN_CAPTURE_MS*WaveHeader.RATE/1000))return OutputReadiness.WAIT
  return OutputReadiness.READY
 }
 fun continueConversation(sameGeneration:Boolean,userMode:String,expiredHumanSilence:Boolean)=sameGeneration&&userMode=="ACTIVE"&&!expiredHumanSilence
 /** A granted reminder has already passed the capture-stop deadline. Its source is checked while probing. */
 internal fun routeProbeUntil(spec:OutputSpec,windowEnd:Long,now:Long,probeMillis:Long):Long {
  val routeLimit=minOf(windowEnd,now+probeMillis)
  return if(spec.kind==OutputKind.PRIVATE_REMINDER)routeLimit else minOf(routeLimit,spec.expiresAt)
 }
 fun paddingFrames(startThreshold:Int,queuedFrames:Long)=(startThreshold-queuedFrames).coerceAtLeast(0).toInt()
 fun reachedEnd(playbackHead:Int,writtenFrames:Long)=
  (playbackHead.toLong() and 0xffffffffL)>=writtenFrames
}
