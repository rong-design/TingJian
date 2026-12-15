package cn.anran.aiassistant.direct.domain

import android.content.Context
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.strategy.ContextRecommendations
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.platform.TaskCalendarSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.*
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Callable

internal data class TaskReviewSnapshot(val tasks:List<UserTask>,val candidates:List<TaskCandidate>)

object TaskRepository {
 internal fun observeForReview(context:Context)=LocalStore.get(context).let{store->
  store.invalidationTrackerFlow("user_tasks","task_candidates","utterances","recordings","analysis_runs","logical_summary_jobs")
   .conflate().map{
   val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
   store.runInTransaction(Callable{
    val current=mutableMapOf<String,Boolean>()
    val pending=store.business().pendingCandidatesNow(generation).filter{candidate->
     current.getOrPut(candidate.runId){contextEvidenceCurrent(context,candidate.runId)}
    }
    val tasks=store.business().tasksNow(generation)
    val sourceIds=pending.mapTo(mutableSetOf()){it.sourceId}
    for(task in tasks)if(task.status!="DONE"&&task.evidenceState=="VALID")task.sourceId?.let(sourceIds::add)
    val sources=mutableMapOf<String,Utterance>()
    for(batch in sourceIds.chunked(100))store.speech().contextRows(batch).associateByTo(sources){it.id}
    val amendments=TaskAmendments(store,sources::get)
    val candidates=pending.mapNotNull{amendments.visible(it,sources[it.sourceId])}
    TaskReviewSnapshot(tasks.map(amendments::display),candidates)
   })
  }.flowOn(Dispatchers.IO)
 }

 fun sync(context:Context,reviewProfileHistory:Boolean=true){
  val store=LocalStore.get(context);val gen=context.getSharedPreferences("settings",0).getLong("generation",0)
  // Existing outputs can be materialized without another model call.
  while(true){val batch=store.business().unmaterialized();if(batch.isEmpty())break
  for(run in batch){
   if(run.generation!=gen){store.runInTransaction{if(context.getSharedPreferences("settings",0).getLong("generation",0)==gen)store.business().ingested(TaskIngestion(run.id,run.generation))};continue}
   if(!PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"}))) {store.analysis().stale(run.id);store.business().staleRunCandidates(run.id);continue}
   val list=runCatching{JSONObject(run.result).optJSONArray("tasks")}.getOrNull()?:JSONArray()
   for(index in 0 until list.length()){
    val item=list.optJSONObject(index)?:continue;val source=item.optString("source_id").substringBefore("#part:");val row=store.speech().row(source)?:continue
    if(row.recordingId!=run.recordingId||row.revision!=item.optInt("revision"))continue
    val text=item.optString("text");if(text.isBlank()||text.length>1200)continue
    val quote=item.optString("quote");if(!TaskEvidencePolicy.eligible(row,quote,text,item.optString("due_text").takeUnless { item.isNull("due_text") }))continue
    val id=TosSigning.hash("$source|${row.revision}|${TaskPolicy.normalized(text)}".toByteArray())
    fun detail(key:String)=if(item.isNull(key))null else item.optString(key).takeIf{it.isNotBlank()}
    val owner=detail("owner_text");val due=detail("due_text")
    if(!TaskPolicy.literalDetailValid(owner,detail("owner_quote"),quote)||!TaskPolicy.literalDetailValid(due,detail("due_quote"),quote))continue
    store.runInTransaction {
     if(context.getSharedPreferences("settings",0).getLong("generation",0)==gen&&store.speech().row(source)==row&&
      store.analysis().find(run.id)?.state=="COMPLETE"&&PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"}))) {
      retainCandidate(context,store,row,TaskCandidate(id,run.id,row.recordingId,row.id,row.revision,quote,text,owner,due,gen))
     }
    }
   }
   ContextRecommendations.materialize(context,run)
   store.runInTransaction{if(context.getSharedPreferences("settings",0).getLong("generation",0)==gen){val body=runCatching{JSONObject(run.result)}.getOrNull();val texts=mutableListOf<String>();for(field in listOf("alerts","keypoints","summary","tasks","people","rule_candidates")){val array=body?.optJSONArray(field)?:continue;for(i in 0 until array.length()){val text=array.optJSONObject(i)?.optString("text").orEmpty();if(text.isNotBlank())texts+=text}};store.business().searchDocument(AnalysisSearch(run.id,run.recordingId,texts.joinToString("\n"),gen));store.business().ingested(TaskIngestion(run.id,gen))}}
  }
  if(context.getSharedPreferences("settings",0).getLong("generation",0)!=gen)break
  }
  reconcile(context)
  ContextRecommendations.reconcile(context)
  ProfileRepository.sync(context,reviewHistory=reviewProfileHistory)
 }
 // Both callers already hold a current-source transaction. Keep the older evidence row for audit.
 internal fun retainCandidate(context:Context,store:LocalStore,row:Utterance,candidate:TaskCandidate){
  val dao=store.business()
  val normalized=TaskPolicy.normalized(candidate.text)
  val equivalent=dao.sourceCandidates(row.id).filter {
   it.generation==candidate.generation&&TaskPolicy.normalized(it.text)==normalized
  }
  val sameRevision=equivalent.filter { it.sourceRevision==row.revision }
  if(sameRevision.any { previous->TaskEvidencePolicy.blocksAnotherCandidate(previous,row){contextEvidenceCurrent(context,it)} })return
  for(previous in sameRevision){
   if(previous.status=="PENDING")dao.stalePendingCandidate(previous.id,candidate.generation)
  }
  val proposedId=if(sameRevision.isEmpty())candidate.id else
   TosSigning.hash("${candidate.id}|explicit-evidence|${candidate.runId}|${candidate.quote}".toByteArray())
  val linked=equivalent.firstOrNull {
   it.status=="ACCEPTED"&&it.taskId?.let{taskId->dao.task(taskId)?.deleted==false}==true
  }
  dao.candidate(candidate.copy(id=proposedId,taskId=linked?.taskId))
 }
 fun reconcile(context:Context){val store=LocalStore.get(context)
  for(candidate in store.business().pendingCandidates()){
   store.runInTransaction {
    val row=store.speech().row(candidate.sourceId)
    if(!TaskEvidencePolicy.matches(candidate,row)||!contextEvidenceCurrent(context,candidate.runId))store.business().stalePendingCandidate(candidate.id,candidate.generation)
   }
  }
  for(task in store.business().sourcedTasks()){
   val row=task.sourceId?.let{store.speech().row(it)}
   if(row==null||row.hidden||row.revision!=task.sourceRevision||!row.displayText.contains(task.quote))store.business().evidence(task.id,"NEEDS_REVIEW")
  }
 }
 fun reject(context:Context,id:String,generation:Long){val store=LocalStore.get(context);store.runInTransaction{checkGeneration(context,generation);val item=store.business().candidate(id)?:return@runInTransaction;require(item.status=="PENDING");store.business().review(id,"REJECTED",null)}}
 fun accept(context:Context,candidateId:String,title:String,owner:String?,dueDate:String?,notes:String,expectedGeneration:Long,
  expectedTaskRevision:Int?=null,expectedTaskId:String?=null):String{
  TaskPolicy.validate(title,owner,dueDate,"TODO",notes);val store=LocalStore.get(context);var id=UUID.randomUUID().toString()
  store.runInTransaction{
   checkGeneration(context,expectedGeneration);val candidate=store.business().candidate(candidateId)?:error("候选不存在");require(candidate.status=="PENDING"&&candidate.generation==expectedGeneration);require(contextEvidenceCurrent(context,candidate.runId)){"背景授权或模型来源已变化，请重新审核"}
   val row=store.speech().row(candidate.sourceId)?:error("原话不存在")
   val visible=TaskAmendments(store).visible(candidate,row)
   require(visible!=null){"原话已变化、安排已调整或任务依据不足，请重新核对"}
   val previous=visible.taskId?.let{store.business().task(it)}?.takeIf{!it.deleted&&it.generation==expectedGeneration}
   require(previous?.id==expectedTaskId&&previous?.revision==expectedTaskRevision){"任务已变化，请重新打开审核"}
   id=previous?.id?:id
   val task=(previous?:UserTask(id,title.trim(),null,null,candidate.dueText,ZoneId.systemDefault().id,generation=expectedGeneration)).copy(title=title.trim(),owner=owner?.trim()?.takeIf{it.isNotEmpty()},dueDate=dueDate,dueText=candidate.dueText,notes=notes,recordingId=row.recordingId,sourceId=row.id,sourceRevision=row.revision,quote=candidate.quote,evidenceState="VALID",revision=(previous?.revision?:0)+1,updatedAt=System.currentTimeMillis())
   if(previous==null)store.business().task(task)else store.business().update(task)
   TaskProgressRepository.disableForManualChange(store,previous,task)
   store.business().revision(TaskRevision(taskId=id,revision=task.revision,snapshot=confirmedSnapshot(task,candidate.runId),actor=if(previous==null)"HUMAN_ACCEPT"else "HUMAN_RECONFIRM_SOURCE"));store.business().review(candidateId,"ACCEPTED",id)
  };TaskCalendarSync.request(context,replaceRefresh=true);return id
 }
 fun save(context:Context,existing:UserTask?,title:String,owner:String?,dueDate:String?,status:String,notes:String,generation:Long){
  TaskPolicy.validate(title,owner,dueDate,status,notes);val store=LocalStore.get(context)
  store.runInTransaction{
   checkGeneration(context,generation);val old=existing?.let{store.business().task(it.id)?:error("任务已不存在")};if(existing!=null)require(old?.revision==existing.revision&&old.deleted==false){"任务已变化，请重新打开"}
   val next=(old?:UserTask(UUID.randomUUID().toString(),title,null,null,null,ZoneId.systemDefault().id,generation=generation)).copy(title=title.trim(),owner=owner?.trim()?.takeIf{it.isNotBlank()},dueDate=dueDate,status=status,notes=notes,revision=(old?.revision?:0)+1,updatedAt=System.currentTimeMillis())
   if(old==null)store.business().task(next)else store.business().update(next)
   TaskProgressRepository.disableForManualChange(store,old,next)
   store.business().revision(TaskRevision(taskId=next.id,revision=next.revision,snapshot=json(next).toString(),actor="HUMAN_EDIT"))
  }
  TaskCalendarSync.request(context,replaceRefresh=true)
 }
 fun remove(context:Context,task:UserTask,generation:Long){val store=LocalStore.get(context);store.runInTransaction{checkGeneration(context,generation);val current=store.business().task(task.id)?:return@runInTransaction;require(current.revision==task.revision);val next=current.copy(deleted=true,revision=current.revision+1,updatedAt=System.currentTimeMillis());store.business().update(next);TaskProgressRepository.disableForManualChange(store,current,next);store.business().revision(TaskRevision(taskId=next.id,revision=next.revision,snapshot=json(next).toString(),actor="HUMAN_DELETE"))};TaskCalendarSync.request(context,replaceRefresh=true)}
 fun applyCalendar(context:Context,task:UserTask,fields:TaskCalendarValue,generation:Long){
  val due=fields.due.toString()
  TaskPolicy.validate(fields.title,task.owner,due,task.status,task.notes)
  val store=LocalStore.get(context)
  store.runInTransaction{
   checkGeneration(context,generation)
   val current=store.business().task(task.id)?:error("任务已移除")
   require(current.generation==generation&&current.revision==task.revision){"任务已变化，请重新核对"}
   val next=current.copy(title=fields.title,dueDate=due,deleted=false,revision=Math.addExact(current.revision,1),updatedAt=System.currentTimeMillis())
   store.business().update(next)
   TaskProgressRepository.disableForManualChange(store,current,next)
   store.business().revision(TaskRevision(taskId=next.id,revision=next.revision,snapshot=json(next).toString(),actor="SYSTEM_CALENDAR"))
  }
 }
 internal fun contextEvidenceCurrent(context:Context,id:String):Boolean=runCatching{val store=LocalStore.get(context);if(id.startsWith("logical:")){val job=store.summaries().job(id.removePrefix("logical:"))?:return false;job.state=="COMPLETE"&&PersonContextRepository.current(context,JSONObject(job.policy))}else{val run=store.analysis().find(id)?:return false;run.state=="COMPLETE"&&PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"}))}}.getOrDefault(false)
 private fun checkGeneration(context:Context,generation:Long){check(context.getSharedPreferences("settings",0).getLong("generation",0)==generation){"数据空间已变化"}}
 fun confirmedSnapshot(task:UserTask,run:String)=json(task).put("accepted_run_id",run).toString()
 fun json(task:UserTask)=JSONObject().put("id",task.id).put("title",task.title).put("owner",task.owner?:JSONObject.NULL).put("dueDate",task.dueDate?:JSONObject.NULL).put("dueText",task.dueText?:JSONObject.NULL).put("status",task.status).put("notes",task.notes).put("evidenceState",task.evidenceState).put("revision",task.revision).put("deleted",task.deleted).put("recordingId",task.recordingId?:JSONObject.NULL).put("sourceId",task.sourceId?:JSONObject.NULL).put("sourceRevision",task.sourceRevision?:JSONObject.NULL).put("quote",task.quote).put("generation",task.generation).put("zoneId",task.zoneId)
}
