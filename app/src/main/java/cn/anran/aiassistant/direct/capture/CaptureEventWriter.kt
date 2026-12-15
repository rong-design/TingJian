package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.*

data class EventLogHealth(val omitted:Long=0,val pending:Int=0)
object CaptureEventHealth {
 val state=MutableStateFlow(EventLogHealth());private var pending=0;private var revision=0L
 @Synchronized fun version()=revision
 @Synchronized fun reserve(expected:Long,force:Boolean,last:Boolean):Boolean {if(expected!=revision)return false;if(pending>=if(last)145 else if(force)144 else 128){state.value=state.value.copy(omitted=state.value.omitted+1);return false};pending++;state.value=state.value.copy(pending=pending);return true}
 @Synchronized fun done(expected:Long,failed:Boolean){pending=(pending-1).coerceAtLeast(0);state.value=state.value.copy(pending=pending,omitted=state.value.omitted+if(expected==revision&&failed)1 else 0)}
 @Synchronized fun failure(expected:Long){if(expected==revision)state.value=state.value.copy(omitted=state.value.omitted+1)}
 @Synchronized fun forget(){revision++;state.value=EventLogHealth(pending=pending)}
}
/** Bounded diagnostic writes. Never waits for SQLite from the PCM thread. Audio remains authoritative. */
class CaptureEventWriter(private val app:Context,private val context:()->CaptureEventContext){
 private val generation=app.getSharedPreferences("settings",0).getLong("generation",0);private val epoch=OperationGate.epoch.get()
 private val run=UUID.randomUUID().toString();private val sequence=AtomicLong();private val omitted=AtomicLong();private val closed=AtomicBoolean();private val healthVersion=CaptureEventHealth.version()
 private val previous=mutableMapOf<String,String>()
 fun lifecycle(stage:String,reason:String="NONE",snapshot:CaptureEventContext?=null)=offer("LIFECYCLE",JSONObject().put("stage",stage).put("reason",CaptureEventPolicy.reason(reason)),snapshot,force=true)
 fun health(reason:String)=offer("HEALTH",JSONObject().put("reason",CaptureEventPolicy.reason(reason)),force=true)
 fun offer(kind:String,detail:JSONObject,snapshot:CaptureEventContext?=null,force:Boolean=false){
  var reserved=false
  try{
  val ctx=snapshot?:context()
  synchronized(this){
  if(closed.get()||CaptureEventHealth.version()!=healthVersion)return
  CaptureEventPolicy.detail(kind,detail);val raw=detail.toString();val dedup=if(kind=="STORAGE")detail.getString("status")else raw
  if((!force||kind=="HEALTH")&&previous[kind]==dedup)return
  if(!CaptureEventHealth.reserve(healthVersion,force,kind=="LIFECYCLE"&&detail.optString("stage")=="RUN_STOP")){omitted.incrementAndGet();return}
  reserved=true
  previous[kind]=dedup
  // Critical actions are rare and retain a slot even when noisy platform callbacks filled the normal cap.
  val seq=sequence.incrementAndGet();val at=CaptureClock.now();val missed=omitted.getAndSet(0)
  LocalStore.observation{var restoredLoss=0L
   try{OperationGate.queued(epoch){
    if(OperationGate.busy||MaintenanceLedger.pending(app)||app.getSharedPreferences("settings",0).getLong("generation",0)!=generation)return@queued
    val store=LocalStore.get(app)
    if(ctx.logical?.let{cn.anran.aiassistant.direct.maintenance.ConversationDeletion.deletedLogical(store,generation,it)}==true||ctx.recording?.let{cn.anran.aiassistant.direct.maintenance.ConversationDeletion.deletedRecording(store,generation,it)}==true)return@queued
    val record=ctx.recording?.let{store.recordings().find(it)}?.takeIf{it.logicalId.ifBlank{it.id}==ctx.logical}
    val attached=record!=null&&ctx.samples!=null;val row=CaptureEvent(UUID.randomUUID().toString(),generation,run,seq,at.clock,at.wall,at.elapsed,kind,CaptureEventPolicy.mode(ctx.mode),if(attached)record!!.id else null,if(attached)record!!.logicalId.ifBlank{record.id}else null,if(attached)ctx.samples else null,if(attached)"ATTACHED"else if(ctx.recording==null)"NONE"else "UNAVAILABLE",raw,missed)
    CaptureEventPolicy.validate(row);check(store.events().insert(row)!=-1L)
   }}catch(_:Exception){restoredLoss=missed+1;omitted.addAndGet(restoredLoss)}finally{CaptureEventHealth.done(healthVersion,restoredLoss>0)}
  }
  reserved=false
  }
  }catch(_:Exception){omitted.incrementAndGet();if(reserved)CaptureEventHealth.done(healthVersion,true)else CaptureEventHealth.failure(healthVersion)}
 }
 fun close(reason:String){val ctx=context();synchronized(this){if(closed.get())return;lifecycle("RUN_STOP",reason,ctx);closed.set(true)}}
}
