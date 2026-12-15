package cn.anran.aiassistant.direct.capture

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One cancel/audio mutex: cancellation cannot be followed by a later unmute/write. */
class OutputLease internal constructor(val spec:OutputSpec,internal val auditionCaptureOwner:String?=null,private val finished:(OutputLease)->Unit){
 val permission=CompletableFuture<Boolean>()
 val completion=CompletableFuture<Boolean>()
 @Volatile var claimedBy:String?=null;internal set
 @Volatile var granted=false;private set
 @Volatile var cancelled=false;private set
 @Volatile var audible=false;private set
 @Volatile var stopConfirmed=false;private set
 @Volatile var releaseUnconfirmed=false;private set
 @Volatile var failure:String?=null;private set
 private var abort:(()->Unit)?=null
 private var finishing=false
 @Synchronized internal fun grant():Boolean {if(cancelled||completion.isDone)return false;granted=true;permission.complete(true);return true}
 @Synchronized fun cancel(reason:String){if(completion.isDone)return;cancelled=true;failure=reason;permission.complete(false);runCatching{abort?.invoke()}}
 @Synchronized fun onAbort(action:()->Unit){abort=action;if(cancelled)action()}
 @Synchronized fun <T> audio(action:()->T):T {check(granted&&!cancelled&&!finishing&&!completion.isDone){"OUTPUT_CANCELLED"};return action()}
 @Synchronized fun markAudible(){check(granted&&!cancelled&&!completion.isDone);audible=true}
 fun complete(confirmed:Boolean){val changed=synchronized(this){if(finishing||completion.isDone)false else{finishing=true;stopConfirmed=confirmed;releaseUnconfirmed=!confirmed;permission.complete(false);true}};if(changed){finished(this);completion.complete(confirmed)}}
 internal fun confirmLateRelease(){
  val changed=synchronized(this){
   if(!releaseUnconfirmed||stopConfirmed)false else{releaseUnconfirmed=false;stopConfirmed=true;true}
  }
  if(changed)finished(this)
 }
}

/** Pure scheduler. Platform caller must release capture before granting the lease. */
class OutputBroker(private val now:()->Long){
 private var current:OutputLease?=null
 private val leases=linkedSetOf<OutputLease>()
 private var holdUntil=0L
 private var tailCaptureOwner:String?=null
 private var lastEnded:Long?=null
 private var previousIsolatedRecording:String?=null
 private fun readiness(lease:OutputLease,state:OutputCapture)=OutputPolicy.readiness(lease.spec,
  state.copy(lastOutputEnded=lastEnded,previousIsolatedRecording=previousIsolatedRecording))
 fun offer(spec:OutputSpec):OutputLease? {
  require(spec.kind!=OutputKind.AUDITION&&spec.kind!=OutputKind.WAKE_REPLY)
  var preempt:OutputLease?=null
  val result=synchronized(this){
   val old=current
   if(old!=null){if(old.claimedBy!=null||old.granted||old.spec.priority>=spec.priority)return null;preempt=old}
   OutputLease(spec,finished=::finished).also{current=it;leases.add(it)}
  };preempt?.cancel("PREEMPTED_BEFORE_CAPTURE_STOP");return result
 }
 fun audition(spec:OutputSpec,captureOwner:String?=null,canAudition:()->Boolean):OutputLease?{
  require(spec.kind==OutputKind.AUDITION)
  return sharedVoice(spec,captureOwner,canAudition)
 }
 internal fun wakeReply(spec:OutputSpec,captureOwner:String,current:()->Boolean):OutputLease?{
  require(spec.kind==OutputKind.WAKE_REPLY&&captureOwner.isNotBlank())
  return sharedVoice(spec,captureOwner,current)
 }
 internal fun conversationCue(spec:OutputSpec,captureOwner:String,current:()->Boolean):OutputLease?{
  require(spec.kind==OutputKind.START_CUE&&captureOwner.isNotBlank())
  return sharedVoice(spec,captureOwner,current)
 }
 @Synchronized private fun sharedVoice(spec:OutputSpec,captureOwner:String?,eligible:()->Boolean):OutputLease?{
  if(current!=null||!quiet()||!eligible()||now()>=spec.expiresAt)return null
  return OutputLease(spec,captureOwner,::finished).also{lease->
   current=lease;leases.add(lease);lease.claimedBy=spec.id;check(lease.grant())
  }
 }
 @Synchronized fun reserveCapture(continuingOwner:String?=null,reserveOwner:()->Boolean)=canCapture(continuingOwner)&&reserveOwner()
 @Synchronized fun claim(state:OutputCapture,owner:String):OutputLease? {
  val lease=current?:return null;if(lease.claimedBy!=null)return null
  when(readiness(lease,state)){
   OutputReadiness.DROP->{lease.cancel("SOURCE_CONTEXT_OR_DEADLINE_CHANGED");return null}
   OutputReadiness.WAIT->return null
   OutputReadiness.READY->{lease.claimedBy=owner;return lease}
  }
 }
 @Synchronized internal fun claimedReadiness(lease:OutputLease,state:OutputCapture,owner:String)=
  if(current===lease&&lease.claimedBy==owner&&!lease.cancelled)readiness(lease,state)else OutputReadiness.DROP
 fun ready(lease:OutputLease,state:OutputCapture,owner:String)=claimedReadiness(lease,state,owner)==OutputReadiness.READY
 @Synchronized fun grant(lease:OutputLease,owner:String):Boolean {
  if(current!==lease||lease.claimedBy!=owner||now()>=lease.spec.expiresAt){lease.cancel("EXPIRED_BEFORE_GRANT");return false};return lease.grant()
 }
 @Synchronized private fun finished(lease:OutputLease){
  if(!lease.stopConfirmed||!leases.remove(lease))return
  if(current===lease)current=null
  val at=now()
  if(lease.granted){
   lastEnded=at
   if(lease.spec.kind==OutputKind.PRIVATE_REMINDER)previousIsolatedRecording=lease.spec.recording
  }
  if(lease.audible){
   holdUntil=maxOf(holdUntil,at+OutputPolicy.TAIL_MS)
   tailCaptureOwner=lease.auditionCaptureOwner
  }
 }
 @Synchronized fun canCapture(continuingOwner:String?=null)=leases.none{
  it.granted&&!it.stopConfirmed&&(it.releaseUnconfirmed||continuingOwner==null||it.auditionCaptureOwner!=continuingOwner)
 }&&(now()>=holdUntil||continuingOwner!=null&&continuingOwner==tailCaptureOwner)
 @Synchronized fun remainingTail()=(holdUntil-now()).coerceAtLeast(0)
 @Synchronized fun quiet()=leases.isEmpty()&&now()>=holdUntil
 fun cancelAll(reason:String,kind:OutputKind?=null){val snapshot=synchronized(this){leases.filter{kind==null||it.spec.kind==kind}};snapshot.forEach{it.cancel(reason)}}
 fun awaitStopped(timeoutMs:Long=15000):Boolean {
  val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
  val snapshot=synchronized(this){leases.toList()}
  for(lease in snapshot){val left=deadline-System.nanoTime();if(left<=0)return false;if(runCatching{lease.completion.get(left,TimeUnit.NANOSECONDS)}.getOrDefault(false)!=true)return false}
  while(remainingTail()>0){val left=deadline-System.nanoTime();if(left<=0)return false;Thread.sleep(minOf(20,remainingTail()))};return quiet()
 }
}
