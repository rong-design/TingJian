package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.CaptureEvent
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONObject

data class CaptureEventContext(val mode:String,val recording:String?=null,val logical:String?=null,val samples:Long?=null)
object CaptureEventPolicy {
 val kinds=setOf("LIFECYCLE","DEVICE","INPUT","NETWORK","POWER","STORAGE","HEALTH","CHECKPOINT","OBSERVER_ERROR","ASSISTANT_AUDIO_CLOCK",AssistantTailPrefix.KIND,MeetingEchoEvidence.KIND)+SampleAuditionExposure.startKinds+SampleAuditionExposure.endKinds
 val modes=setOf("OFF","MONITORING","WAKE_STANDBY","ACTIVE","OUTPUT_ISOLATED","OUTPUT_STOPPING","PAUSED","PREPARING","ENROLLING","ENROLL_PREPARING","CALL_WAITING","AUDIO_INTERRUPTED","UNKNOWN")
 val stages=setOf("RUN_START","RUN_STOP","CAPTURE_STARTED","CAPTURE_STOPPED","FILE_OPENED","FILE_SEALED","PAUSE_REQUESTED","STOP_REQUESTED","OUTPUT_STARTED","OUTPUT_ENDED")
 val reasons=GapPolicy.reasons+setOf("NONE","OTHER","MIC_RELEASE_UNCONFIRMED","LOCAL_WAKE_MODEL_UNAVAILABLE","LISTEN","DIRECT","RESUME","PAUSE","STOP","USER_ENDED","AUTO_SILENCE","MONITOR_STOPPED","ROTATED","VOICE_SAMPLE","AUDIO_OUTPUT","SERVICE_DESTROYED")
 fun reason(value:String)=value.takeIf{it in reasons}?:"OTHER"
 fun mode(value:String)=value.takeIf{it in modes}?:"UNKNOWN"
 fun storage(bytes:Long)=when{bytes<0->"UNKNOWN";bytes<32L*1024*1024->"CRITICAL";bytes<128L*1024*1024->"LOW";else->"NORMAL"}
 fun battery(level:Int,scale:Int):Int?=if(level>=0&&scale>0&&level<=scale)(level.toLong()*100/scale).toInt()else null
 fun detail(kind:String,value:JSONObject){
  require(kind in kinds&&value.toString().toByteArray(Charsets.UTF_8).size<=4096)
  fun exact(vararg names:String){require(BackupManifest.keys(value)==names.toSet())}
  fun text(key:String,allowed:Set<String>){require(BackupManifest.text(value,key) in allowed)}
  fun boolean(key:String){require(value.isNull(key)||value.get(key) is Boolean)}
  when(kind){
   "LIFECYCLE"->{exact("stage","reason");text("stage",stages);text("reason",reasons)}
   "DEVICE"->{exact("added_inputs","removed_inputs","added_outputs","removed_outputs");for(key in BackupManifest.keys(value))BackupManifest.integer(value,key,0,4096)}
   "INPUT"->{exact("requested","actual_type","matched");text("requested",setOf("SYSTEM","BUILTIN","WIRED","USB","BLUETOOTH","UNKNOWN"));if(!value.isNull("actual_type"))BackupManifest.integer(value,"actual_type",0,64);boolean("matched");if(value.getString("requested")=="SYSTEM"||value.isNull("actual_type"))require(value.isNull("matched"))}
   "NETWORK"->{exact("state","transports","internet","validated","metered");text("state",setOf("AVAILABLE","NONE","LOST","UNKNOWN"));val types=value.getJSONArray("transports");require(types.length()<=6);val names=(0 until types.length()).map{types.getString(it)};require(names.distinct()==names&&names.all{it in setOf("WIFI","CELLULAR","ETHERNET","VPN","BLUETOOTH","OTHER")});for(key in listOf("internet","validated","metered"))boolean(key)}
   "POWER"->{exact("level","charging","power_save","device_idle");if(!value.isNull("level"))BackupManifest.integer(value,"level",0,100);for(key in listOf("charging","power_save","device_idle"))boolean(key)}
   "STORAGE"->{exact("status","available_mib");text("status",setOf("NORMAL","LOW","CRITICAL","UNKNOWN"));val mib=if(value.isNull("available_mib"))null else BackupManifest.integer(value,"available_mib",0,1000000000);require(when(value.getString("status")){"NORMAL"->mib!=null&&mib>=128;"LOW"->mib!=null&&mib in 32..127;"CRITICAL"->mib!=null&&mib<32;else->mib==null})}
   "HEALTH"->{exact("reason");text("reason",reasons)}
   "ASSISTANT_AUDIO_CLOCK"->{
    val fields=arrayOf("during_reply","outside_reply","missing_input_clock","missing_output_clock")
    exact(*fields)
    require(fields.sumOf{BackupManifest.integer(value,it,0,MeetingPlaybackTiming.MAX_FRAMES.toLong())} in 1..MeetingPlaybackTiming.MAX_FRAMES)
   }
   AssistantTailPrefix.KIND,SampleAuditionExposure.START,SampleAuditionExposure.END,SampleAuditionExposure.STREAM_START,SampleAuditionExposure.STREAM_END->exact()
   MeetingEchoEvidence.KIND->MeetingEchoEvidence.decode(value)
   "CHECKPOINT"->{exact("frame_age_ms","wake_held");if(!value.isNull("frame_age_ms"))BackupManifest.integer(value,"frame_age_ms");boolean("wake_held")}
   "OBSERVER_ERROR"->{exact("component");text("component",setOf("NETWORK","POWER","DEVICE","STORAGE","CHECKPOINT","UNKNOWN"))}
  }
 }
 fun validate(row:CaptureEvent){
  for(id in listOfNotNull(row.id,row.runId,row.clockId,row.recordingId,row.logicalId))BackupManifest.uuid(id)
  require(row.generation>=0&&row.sequence>=1&&row.observedAt>=0&&row.elapsedAt>=0&&row.omittedBefore>=0&&row.mode in modes&&row.scope in setOf("LIVE","RESTORED_HISTORY"))
  require(row.anchor in setOf("NONE","ATTACHED","UNAVAILABLE"));require(if(row.anchor=="ATTACHED")row.recordingId!=null&&row.logicalId!=null&&row.samples!=null else row.recordingId==null&&row.logicalId==null&&row.samples==null)
  if(row.kind==AssistantTailPrefix.KIND)require(row.anchor=="ATTACHED"&&row.mode=="ACTIVE")
  if(row.kind in SampleAuditionExposure.startKinds||row.kind in SampleAuditionExposure.endKinds)require(row.anchor=="ATTACHED"&&row.mode=="ACTIVE"&&
   row.sequence==(if(row.kind in SampleAuditionExposure.startKinds)1L else 2L))
  if(row.kind==MeetingEchoEvidence.KIND)require(row.anchor=="ATTACHED"&&row.mode=="ACTIVE"&&
   row.samples==MeetingEchoEvidence.decode(JSONObject(row.detail)).second.last().end)
  require(row.samples==null||row.samples in 0..WaveHeader.MAX_DATA/2);detail(row.kind,JSONObject(row.detail))
 }
 fun fromMap(row:Map<String,Any?>):CaptureEvent {
  fun s(k:String)=row[k] as String
  fun n(k:String):Long {val v=row[k];require(v is Int||v is Long);return (v as Number).toLong()}
  return CaptureEvent(s("id"),n("generation"),s("runId"),n("sequence"),s("clockId"),n("observedAt"),n("elapsedAt"),s("kind"),s("mode"),row["recordingId"] as String?,row["logicalId"] as String?,if(row["samples"]==null)null else n("samples"),s("anchor"),s("detail"),n("omittedBefore"),s("scope")).also(::validate)
 }
}

/** Late loss for the previous default network must not overwrite the newer default. Tokens are never exported. */
class DefaultNetworkOrder<T> {
 private var current:T?=null
 private var validated=false
 @Synchronized fun available(token:T){if(current!=token){current=token;validated=false}}
 @Synchronized fun accepts(token:T)=current==token
 @Synchronized fun validationRestored(token:T,value:Boolean):Boolean{
  if(current!=token)return false
  val restored=value&&!validated
  validated=value
  return restored
 }
 @Synchronized fun lost(token:T):Boolean {if(current!=token)return false;current=null;validated=false;return true}
}
