package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONObject
import java.util.UUID

data class CaptureMoment(val wall:Long,val elapsed:Long,val clock:String)
data class SavedCaptureBoundary(val logical:String,val samples:Long,val closed:Boolean)
object GapPolicy {
 internal const val IMPORTED_GAP="IMPORTED_TIMELINE_GAP"
 val reasons=setOf("PAUSED","SYSTEM_SILENCED","CALL_OCCUPIED","PERMISSION_LOST","LOW_STORAGE","MIC_STOP_PENDING","CAPTURE_GAP","ERROR","INPUT_UNAVAILABLE","INPUT_REJECTED","INPUT_ROUTE_MISMATCH","INPUT_SWITCH","PROCESS_INTERRUPTED","SERVICE_STOPPED","OUTPUT_CUE","LOCAL_OUTPUT","CAPTURE_STALL_UNCERTAIN",IMPORTED_GAP,"START_OCCUPIED")
 val states=setOf("OPEN","RESUMED","ABANDONED","UNKNOWN","RESTORED_HISTORY")
 val certainties=setOf("OBSERVED_BOUNDARIES","PROCESS_UNKNOWN","CLOCK_UNCERTAIN")
 fun imported(recording:String,start:Long,end:Long,generation:Long,observedAt:Long):CaptureGap {
  require(end>start)
  // These are file playback positions. No device capture times can be inferred.
  return CaptureGap(id=UUID.randomUUID().toString(),logicalId=recording,beforeRecordingId=recording,afterRecordingId=recording,
   beforeSample=start,afterSample=end,reason=IMPORTED_GAP,startedAt=observedAt,endedAt=observedAt,
   durationMs=null,startElapsed=null,endElapsed=null,clockId=null,certainty="OBSERVED_BOUNDARIES",
   state="RESUMED",generation=generation,revision=1,createdAt=observedAt).also(::validate)
 }
 fun open(reason:String,generation:Long,moment:CaptureMoment,before:String?,logical:String?,samples:Long?):CaptureGap {
  require(reason in reasons)
  return CaptureGap(UUID.randomUUID().toString(),logical,before,null,samples,null,reason,moment.wall,null,null,moment.elapsed,null,moment.clock,"OBSERVED_BOUNDARIES","OPEN",generation,1,moment.wall).also(::validate)
 }
 fun canResumeCapture(gap:CaptureGap,logical:String?)=gap.reason!="CALL_OCCUPIED"||gap.logicalId==null||gap.logicalId==logical
 /** The service stopped observing the failure. A later microphone open is not its recovery. */
 fun terminal(gap:CaptureGap,moment:CaptureMoment):CaptureGap {
  require(gap.state=="OPEN")
  return gap.copy(state="ABANDONED",endedAt=moment.wall,durationMs=null,endElapsed=null,
   certainty=if(gap.clockId==moment.clock)"CLOCK_UNCERTAIN" else "PROCESS_UNKNOWN",
   revision=Math.addExact(gap.revision,1)).also(::validate)
 }
 fun close(gap:CaptureGap,moment:CaptureMoment,after:String?,sample:Long?,resumed:Boolean=true):CaptureGap {
  require(gap.state=="OPEN")
  val comparable=gap.certainty=="OBSERVED_BOUNDARIES"&&gap.clockId==moment.clock&&gap.startElapsed!=null&&moment.elapsed>=gap.startElapsed
  return gap.copy(afterRecordingId=after,afterSample=if(after!=null)sample else null,endedAt=moment.wall,
   endElapsed=if(comparable)moment.elapsed else null,durationMs=if(comparable)moment.elapsed-gap.startElapsed!! else null,
   certainty=if(comparable)"OBSERVED_BOUNDARIES"else if(gap.clockId!=moment.clock)"PROCESS_UNKNOWN"else "CLOCK_UNCERTAIN",
   state=if(resumed)"RESUMED"else "ABANDONED",revision=Math.addExact(gap.revision,1)).also(::validate)
 }
 fun unknown(reason:String,generation:Long,wall:Long,before:String?,logical:String?,samples:Long?,id:String=UUID.randomUUID().toString())=
  CaptureGap(id,logical,before,null,samples,null,reason,wall,null,null,null,null,null,"PROCESS_UNKNOWN","OPEN",generation,1,wall).also(::validate)
 fun recoveredBoundary(gap:CaptureGap,recording:String,samples:Long):CaptureGap {
  require(samples in 0..WaveHeader.MAX_DATA/2)
  val before=if(gap.beforeRecordingId==recording)gap.beforeSample?.coerceAtMost(samples)else gap.beforeSample
  val after=if(gap.afterRecordingId==recording)gap.afterSample?.coerceAtMost(samples)else gap.afterSample
  if(before==gap.beforeSample&&after==gap.afterSample)return gap
  return gap.copy(beforeSample=before,afterSample=after,certainty="PROCESS_UNKNOWN",durationMs=null,endElapsed=null,revision=Math.addExact(gap.revision,1)).also(::validate)
 }
 fun validate(gap:CaptureGap){
  for(id in listOf(gap.id)+listOfNotNull(gap.logicalId,gap.beforeRecordingId,gap.afterRecordingId,gap.clockId))BackupManifest.uuid(id)
  require(gap.reason in reasons&&gap.state in states&&gap.certainty in certainties&&gap.generation>=0&&gap.revision>=1&&gap.createdAt>=0&&gap.startedAt>=0)
  require(gap.endedAt==null||gap.endedAt>=0)
  require((gap.beforeRecordingId==null)==(gap.beforeSample==null));require((gap.afterRecordingId==null)==(gap.afterSample==null))
  require(listOfNotNull(gap.beforeSample,gap.afterSample).all{it in 0..WaveHeader.MAX_DATA/2})
  require(gap.startElapsed==null||gap.startElapsed>=0);require(gap.endElapsed==null||gap.endElapsed>=0)
  if(gap.state=="OPEN")require(gap.endedAt==null&&gap.durationMs==null&&gap.endElapsed==null&&gap.afterRecordingId==null)
  if(gap.state in setOf("RESUMED","ABANDONED"))require(gap.endedAt!=null)
  if(gap.durationMs!=null){require(gap.certainty=="OBSERVED_BOUNDARIES"&&gap.clockId!=null&&gap.startElapsed!=null&&gap.endElapsed!=null&&gap.endElapsed>=gap.startElapsed);require(gap.durationMs==gap.endElapsed-gap.startElapsed)}
  if(gap.certainty!="OBSERVED_BOUNDARIES")require(gap.durationMs==null&&gap.endElapsed==null)
 }
 fun json(g:CaptureGap)=JSONObject().put("id",g.id).put("logicalId",g.logicalId?:JSONObject.NULL).put("beforeRecordingId",g.beforeRecordingId?:JSONObject.NULL).put("afterRecordingId",g.afterRecordingId?:JSONObject.NULL).put("beforeSample",g.beforeSample?:JSONObject.NULL).put("afterSample",g.afterSample?:JSONObject.NULL).put("reason",g.reason).put("startedAt",g.startedAt).put("endedAt",g.endedAt?:JSONObject.NULL).put("durationMs",g.durationMs?:JSONObject.NULL).put("startElapsed",g.startElapsed?:JSONObject.NULL).put("endElapsed",g.endElapsed?:JSONObject.NULL).put("clockId",g.clockId?:JSONObject.NULL).put("certainty",g.certainty).put("state",g.state).put("generation",g.generation).put("revision",g.revision).put("createdAt",g.createdAt)
 fun fromMap(values:Map<String,Any?>):CaptureGap=parse(JSONObject().also{j->values.forEach{(key,value)->j.put(key,value?:JSONObject.NULL)}})
 fun mayReconcilePending(gap:CaptureGap,generation:Long,leaseId:String?)=leaseId==gap.id&&gap.generation==generation&&gap.state=="OPEN"
 fun anchors(gap:CaptureGap,lookup:(String)->SavedCaptureBoundary?){
  gap.beforeRecordingId?.let{id->val source=lookup(id)?:error("CAPTURE_ANCHOR_NEEDS_REVIEW");require(gap.logicalId==source.logical);if(source.closed)require(gap.beforeSample!!<=source.samples)}
  gap.afterRecordingId?.let{id->val source=lookup(id)?:error("CAPTURE_ANCHOR_NEEDS_REVIEW");if(source.closed)require(gap.afterSample!!<=source.samples)}
 }
 fun parse(j:JSONObject):CaptureGap {
  val keys=setOf("id","logicalId","beforeRecordingId","afterRecordingId","beforeSample","afterSample","reason","startedAt","endedAt","durationMs","startElapsed","endElapsed","clockId","certainty","state","generation","revision","createdAt")
  require(BackupManifest.keys(j)==keys)
  fun s(key:String)=BackupManifest.text(j,key,100)
  fun ns(key:String)=if(j.isNull(key))null else s(key)
  fun n(key:String)=BackupManifest.integer(j,key)
  fun nn(key:String)=if(j.isNull(key))null else n(key)
  return CaptureGap(s("id"),ns("logicalId"),ns("beforeRecordingId"),ns("afterRecordingId"),nn("beforeSample"),nn("afterSample"),s("reason"),n("startedAt"),nn("endedAt"),nn("durationMs"),nn("startElapsed"),nn("endElapsed"),ns("clockId"),s("certainty"),s("state"),n("generation"),BackupManifest.integer(j,"revision",1,Int.MAX_VALUE.toLong()).toInt(),n("createdAt")).also(::validate)
 }
 fun describe(g:CaptureGap):String {
  if(g.reason=="START_OCCUPIED")return "通话占用麦克风 · 未能开始采集 · 时长未确认"
  if(g.reason==IMPORTED_GAP&&g.beforeSample!=null&&g.afterSample!=null)
   return "原文件音轨缺帧 · 播放时间 "+g.beforeSample/16+"–"+g.afterSample/16+" 毫秒 · 此处以静音保留原位置"
  val cause=when(g.reason){"PAUSED"->"主动暂停";"SYSTEM_SILENCED"->"系统静音采集";"CALL_OCCUPIED"->"通话/通信占用";"PERMISSION_LOST"->"麦克风权限失去";"INPUT_ROUTE_MISMATCH"->"录音输入失配";"INPUT_SWITCH"->"录音输入切换，未保存未确认路由帧";"LOW_STORAGE"->"本机存储不足";"PROCESS_INTERRUPTED"->"运行中断/重启";"OUTPUT_CUE","LOCAL_OUTPUT"->"本机音频输出隔离";else->"采集中断"}
  val interval=g.durationMs?.let{"观测区间 ${it/1000.0} 秒"}?:"时长未确认"
  val state=when(g.state){"OPEN"->"尚未恢复";"RESUMED"->"采集已恢复";"ABANDONED"->"已结束，未恢复采集";"RESTORED_HISTORY"->"导入历史";else->"结束边界未确认"}
  return "$cause · $interval · $state；不是可补造的录音内容"
 }
}
