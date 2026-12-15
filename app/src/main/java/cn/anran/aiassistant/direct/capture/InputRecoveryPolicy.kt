package cn.anran.aiassistant.direct.capture

data class InputRecoveryContext(val generation:Long,val logical:String?=null,val recording:String?=null,val samples:Long?=null,val automaticListening:Boolean,val automaticEnd:Boolean,val contextRevision:Long=0,val wakeStandby:Boolean=false){
 val active get()=recording!=null
 init{require(generation>=0&&contextRevision>=0);require((recording==null)==(logical==null)&&(recording==null)==(samples==null));require(samples==null||samples>=0);require(active||automaticListening||wakeStandby);require(!automaticEnd||active&&automaticListening);require(!automaticListening||!wakeStandby)}
}
data class InputRecoveryPlan(val id:Long,val context:InputRecoveryContext,val created:Long,val expires:Long,val excluded:Set<String>,val wakeId:Long=id)
enum class InputRecoveryReadiness{STALE,EXPIRED,WAIT,READY}

/** Runtime-only grants. A policy decision never stands in for Android releasing/starting a microphone. */
class InputRecoveryPolicy {
 companion object{const val MAX_ATTEMPTS=2;const val RELEASE_WAIT_MS=5000L;const val STABLE_RESET_MS=60000L}
 private var serial=0L;private var attempts=0;private var stableSince:Long?=null;private var excluded=emptySet<String>()
 @Volatile var pending:InputRecoveryPlan?=null;private set
 @Synchronized fun reserve(now:Long,context:InputRecoveryContext,readCode:Int,topologyChanged:Boolean,safe:Boolean,enrolling:Boolean,failedInput:String,bluetoothRouteFailed:Boolean=false):InputRecoveryPlan?{
  if(now<0||!safe||enrolling||pending!=null||attempts>=MAX_ATTEMPTS)return null
  val bluetoothFailure=bluetoothRouteFailed&&BluetoothMicPolicy.isBluetooth(failedInput)&&readCode in setOf(-1,-3,0)
  if(readCode!=-6&&!(readCode in setOf(-1,-3)&&topologyChanged)&&!bluetoothFailure)return null
  attempts++;stableSince=null
  if(failedInput!="builtin"&&failedInput!=InputPolicy.SYSTEM)excluded=excluded+failedInput
  return InputRecoveryPlan(++serial,context,now,Math.addExact(now,RELEASE_WAIT_MS),excluded.toSet()).also{pending=it}
 }
 @Synchronized fun readiness(id:Long,generation:Long,now:Long,readerAlive:Boolean,microphoneOwned:Boolean,outputBusy:Boolean):InputRecoveryReadiness {
  val plan=pending?.takeIf{it.id==id&&it.context.generation==generation}?:return InputRecoveryReadiness.STALE
  if(now<plan.created||now>=plan.expires)return InputRecoveryReadiness.EXPIRED
  return if(readerAlive||microphoneOwned||outputBusy)InputRecoveryReadiness.WAIT else InputRecoveryReadiness.READY
 }
 @Synchronized fun consume(id:Long):InputRecoveryPlan?=pending?.takeIf{it.id==id}?.also{pending=null;stableSince=null}
 @Synchronized fun endConversation():InputRecoveryPlan?{
  val old=pending?:return null
  if(!old.context.automaticListening&&!old.context.wakeStandby){cancel();return null}
  return old.copy(id=++serial,context=InputRecoveryContext(old.context.generation,automaticListening=old.context.automaticListening,
   automaticEnd=false,wakeStandby=old.context.wakeStandby)).also{pending=it}
 }
 @Synchronized fun cancel(freshGrant:Boolean=false){pending=null;serial++;stableSince=null;if(freshGrant){attempts=0;excluded=emptySet()}}
 @Synchronized fun discontinuity(){stableSince=null}
 @Synchronized fun accepted(now:Long){
  if(pending!=null)return
  val since=stableSince
  if(since==null||now<since){stableSince=now;return}
  if(now-since>=STABLE_RESET_MS){attempts=0;excluded=emptySet();stableSince=now}
 }
}
