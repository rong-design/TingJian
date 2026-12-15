package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.TaskProgressEvent
import cn.anran.aiassistant.direct.data.TaskProgressRule
import cn.anran.aiassistant.direct.data.TaskRevision
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

object TaskProgressRepository {
 private data class CapturePermit(val generation:Long,val preRoll:Long,val revisions:Map<String,Int>)
 // Recent opened files cover late final frames at rollover. These permits are never persisted or restored.
 private val captures=linkedMapOf<String,CapturePermit>()
 private val failure=MutableStateFlow<Long?>(null)
 val failureGeneration=failure.asStateFlow()

 fun setRule(context:Context,task:UserTask,seen:TaskProgressRule?,start:Boolean,complete:Boolean,enabled:Boolean,generation:Long){
  OperationGate.shared{
   val store=LocalStore.get(context)
   store.runInTransaction{
    check(context.getSharedPreferences("settings",0).getLong("generation",0)==generation){"数据空间已变化"}
    val current=store.business().task(task.id)
    require(current!=null&&current.revision==task.revision&&current.generation==generation&&!current.deleted){"任务已变化，请重新打开规则"}
    val old=store.taskProgress().rule(task.id)
    require(old==seen){"规则已变化，请重新打开"}
    if(enabled){
     require(start||complete){"请先选择允许的进度变更"}
     require(TaskProgressPolicy.validTitle(current.title)){"请先把任务标题改为可在一句话中完整读出的名称"}
     val title=TaskPolicy.normalized(current.title)
     require(TaskProgressPolicy.match(TaskProgressStatement(title,"DONE"),store.business().calendarTasks(generation))?.id==task.id){
      "存在相同标题的任务，请用不同标题区分"
     }
    }
    val rule=TaskProgressRule(task.id,generation,Math.addExact(old?.revision?:0,1),start,complete,
     if(enabled)System.currentTimeMillis()else null)
    TaskProgressPolicy.validate(rule)
    store.taskProgress().put(rule)
   }
  }
 }

 internal fun disableForManualChange(store:LocalStore,previous:UserTask?,next:UserTask){
  if(previous!=null&&(next.deleted||next.title!=previous.title||next.status!=previous.status))store.taskProgress().disarm(next.id)
 }

 fun recordingOpened(context:Context,id:String,openedAt:Long,preRoll:Long,generation:Long){
  runCatching{
   OperationGate.shared{
    if(context.getSharedPreferences("settings",0).getLong("generation",0)!=generation)return@shared
    val rules=LocalStore.get(context).taskProgress().armed(generation,openedAt)
    synchronized(captures){
     if(rules.isNotEmpty())captures[id]=CapturePermit(generation,preRoll,rules.associate{it.taskId to it.revision})
     while(captures.size>8)captures.remove(captures.keys.first())
    }
   }
  }.onFailure{failure.value=generation}
 }

 fun liveFinals(context:Context,recordingId:String,rows:List<Utterance>,generation:Long){
  if(rows.isEmpty())return
  val permit=synchronized(captures){captures[recordingId]}?.takeIf{it.generation==generation}?:return
  val ready=rows.mapNotNull{row->TaskProgressPolicy.statement(row.displayText)?.let{row to it}}
   .sortedBy{(row,_)->row.startSample}
  if(ready.isEmpty())return
  runCatching{
   OperationGate.shared{
    val prefs=context.getSharedPreferences("settings",0)
    val store=LocalStore.get(context)
    store.runInTransaction{
     if(prefs.getLong("generation",0)!=generation||!prefs.getBoolean("cloud_asr",false))return@runInTransaction
     val recording=store.recordings().find(recordingId)?:return@runInTransaction
     if(recording.endReason.startsWith("VOICE_SAMPLE"))return@runInTransaction
     val tasks=store.business().calendarTasks(generation).associateBy{it.id}.toMutableMap()
     for((seen,statement) in ready){
      val current=store.speech().row(seen.id)?:continue
      if(current!=seen||current.recordingId!=recordingId||current.overrideText!=null)continue
      if(recording.endedAt!=null&&current.endSample>recording.samples)continue
      if(!TaskProgressPolicy.sourceEligible(current.startSample,current.endSample,permit.preRoll,current.final&&!current.hidden,
        store.speech().speakerConflict(current.id)))continue
      val task=TaskProgressPolicy.match(statement,tasks.values)?:continue
      val expectedRule=permit.revisions[task.id]?:continue
      val rule=store.taskProgress().rule(task.id)?:continue
      if(rule.revision!=expectedRule||!TaskProgressPolicy.allowed(rule,task,statement.toStatus))continue
      // Re-check the per-use setting as well as the retained epoch before writing a durable revision.
      if(!prefs.getBoolean("cloud_asr",false)||prefs.getLong("generation",0)!=generation)break
      val next=task.copy(status=statement.toStatus,revision=Math.addExact(task.revision,1),updatedAt=maxOf(task.updatedAt,System.currentTimeMillis()))
      val event=TaskProgressEvent(UUID.randomUUID().toString(),task.id,generation,next.revision,rule.revision,
       recordingId,current.id,current.revision,current.startSample,current.endSample,current.displayText,task.status,next.status,next.updatedAt)
      TaskProgressPolicy.validate(event)
      if(store.taskProgress().add(event)==-1L)continue
      store.business().update(next)
      store.business().revision(TaskRevision(taskId=next.id,revision=next.revision,createdAt=event.createdAt,
       snapshot=TaskRepository.json(next).put("progress_event_id",event.id).toString(),actor="AUTO_PROGRESS"))
      tasks[next.id]=next
     }
    }
   }
  }.onSuccess{failure.compareAndSet(generation,null)}.onFailure{failure.value=generation}
 }
}
