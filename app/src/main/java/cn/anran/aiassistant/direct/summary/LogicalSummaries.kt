package cn.anran.aiassistant.direct.summary

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.work.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.ConversationActivity
import cn.anran.aiassistant.direct.cloud.ArkTextDispatch
import cn.anran.aiassistant.direct.cloud.TextRequests
import cn.anran.aiassistant.direct.security.ArkTextModels
import cn.anran.aiassistant.direct.security.ProviderVault
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.*
import java.util.concurrent.TimeUnit

object LogicalSummaries {
 internal const val SCHEDULED_MESSAGE="已安排整理。"
 fun schedule(context:Context):Operation{val request=OneTimeWorkRequestBuilder<LogicalSummaryWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build();return WorkManager.getInstance(context).enqueueUniqueWork("direct-logical-summary",ExistingWorkPolicy.APPEND_OR_REPLACE,request)}
 fun wake(context:Context){val request=OneTimeWorkRequestBuilder<LogicalSummaryWakeWorker>().setInitialDelay(60,TimeUnit.SECONDS).build();WorkManager.getInstance(context).enqueueUniqueWork("direct-logical-summary-wake",ExistingWorkPolicy.REPLACE,request)}
 fun request(context:Context,logical:String,expectedGeneration:Long?=null,restartFrom:LogicalSummaryJob?=null,feature:String=PostMeetingSettings.MINUTES):String=runCatching{
  val job=SummaryRepository.plan(context,logical,expectedGeneration=expectedGeneration,restartFrom=restartFrom,features=setOf(feature))
  val state=OperationGate.shared{
   val store=LocalStore.get(context)
   val dao=store.summaries()
   store.runInTransaction<String>{
    check(PostMeetingSettings.authorized(context,job.generation))
    if(job.state=="PAUSED"&&job.error=="SUMMARY_AUTHORIZATION_OFF"&&dao.job(job.id)==job)dao.resume(job.id)
    checkNotNull(dao.job(job.id)).state
   }
  }
  when(state){
   "COMPLETE","RESTORED_HISTORY"->"已复用本次会话的分析结果。"
   "QUEUED","RUNNING","WAITING_ACTIVE"->{schedule(context);SCHEDULED_MESSAGE}
   else->"这次分析仍需处理，可按页面提示操作。"
  }
 }.getOrElse {
  if(it is SummarySourcesPending)return@getOrElse "转写尚未完成，请在转写完成后生成。"
  if(it is SummaryRetryUnavailable)throw it
  "未能开始整理。请先结束录音，并核对云端授权和模型配置。"
 }
 internal fun regenerate(context:Context,logical:String,generation:Long,expected:LogicalSummaryJob?,feature:String=PostMeetingSettings.MINUTES):String{
  require(feature in PostMeetingSelection.ALL)
  if(expected==null)return request(context,logical,generation,feature=feature)
  if(OperationGate.shared{SummarySourceGate.waiting(context,LocalStore.get(context),logical,generation)})
   return "转写尚未完成，请在转写完成后生成。"
  if(expected.logicalId!=logical||expected.generation!=generation)throw SummaryRetryUnavailable(SummaryRetryRefusal.STATE_CHANGED)
  return SummarySubmission.resumeOrReplan(
   resume={
    when{
     expected.state=="WAITING_BUDGET"->{
      val limit=SummaryRequestBudget.suggestedLimit(expected.error,JSONObject(expected.plan))
      if(limit==null&&!SummaryRequestBudget.needsLegacyRecheck(expected.error))
       throw SummaryRetryUnavailable(SummaryRetryRefusal.STATE_CHANGED)
      requeueBudget(context,expected,limit,feature)
      SCHEDULED_MESSAGE
     }
     SummarySubmission.canSkipWaitingHistory(expected.state,expected.error)->
      request(context,logical,generation,restartFrom=expected,feature=feature)
     SummarySubmission.canRetry(expected.state)->retry(context,expected,feature)
     else->request(context,logical,generation,restartFrom=expected,feature=feature)
    }
   },
   replan={request(context,logical,generation,restartFrom=expected,feature=feature)}
  )
 }
 internal fun scheduleAutomatic(context:Context,logical:String,generation:Long):Operation?{
  if(!automaticAllowed(context,generation))return null
  val work=OneTimeWorkRequestBuilder<LogicalSummaryAutoWorker>()
   .setInputData(workDataOf("logical" to logical,"generation" to generation))
   .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,15,TimeUnit.SECONDS).build()
  return WorkManager.getInstance(context).enqueueUniqueWork(automaticName(logical,generation),ExistingWorkPolicy.REPLACE,work)
 }
 internal fun refreshAfterFileResult(context:Context,logical:String,generation:Long,file:String){
  if(!automaticAllowed(context,generation))return
  val store=LocalStore.get(context)
  val rearmed=store.runInTransaction<Boolean>{SummarySourceJournal.rearmForFile(store,logical,generation,file)}
  if(rearmed)scheduleAutomatic(context,logical,generation)?.result?.get(5,TimeUnit.SECONDS)
 }
 internal fun resumeAutomatic(context:Context)=OperationGate.shared{
  val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  // The title is enabled by default even when none of the four analysis pages is enabled.
  TopicWorker.resumePending(context,generation)
  if(!automaticAllowed(context,generation))return@shared
  val store=LocalStore.get(context)
  var after=""
  while(true){
   val batch=SummarySourceJournal.pendingLogicals(store,generation,after)
   if(batch.isEmpty())break
   for(logical in batch)scheduleAutomatic(context,logical,generation)
   after=batch.last()
  }
 }
 internal fun autoFeatures(context:Context):Set<String> =
  PostMeetingSelection.ALL.filterTo(mutableSetOf()){PostMeetingSettings.auto(context,it)}
 internal fun automaticAllowed(context:Context,generation:Long):Boolean =
  PostMeetingSettings.authorized(context,generation)&&autoFeatures(context).isNotEmpty()
 private fun automaticName(logical:String,generation:Long)="direct-auto-summary:$generation:$logical"
 private fun checkResumeContext(context:Context,job:LogicalSummaryJob){
  if(!PostMeetingSettings.authorized(context,job.generation))throw SummaryRetryUnavailable(SummaryRetryRefusal.AUTHORIZATION_CHANGED)
  if(!SummaryRepository.currentForDispatch(context,job))throw SummaryRetryUnavailable(SummaryRetryRefusal.SOURCE_CHANGED)
  if(!SummaryRepository.policyCurrent(context,job.logicalId,job.configRevision))throw SummaryRetryUnavailable(SummaryRetryRefusal.RULES_CHANGED)
  if(!SummaryRepository.matchesConfiguration(job,ArkTextModels(ProviderVault(context).read())))
   throw SummaryRetryUnavailable(SummaryRetryRefusal.MODEL_CHANGED)
 }
 private fun requeueBudget(context:Context,expected:LogicalSummaryJob,confirmedLimit:Int?,feature:String)=OperationGate.shared{
  val store=LocalStore.get(context)
  val dao=store.summaries()
  store.runInTransaction {
   val job=dao.job(expected.id)
   if(job==null||!SummaryRequestBudget.matchesPausedJob(expected,job))throw SummaryRetryUnavailable(SummaryRetryRefusal.STATE_CHANGED)
   checkResumeContext(context,job)
   val plan=JSONObject(job.plan)
   PostMeetingSelection.of(job).join(setOf(feature),auto=false).write(plan)
   val used=dao.attempts(job.logicalId,job.generation)
   if(confirmedLimit==null){
    check(SummaryRequestBudget.needsLegacyRecheck(job.error))
    val sources=SummaryRepository.catalog(context,job.logicalId).sources
    val configured=context.getSharedPreferences("settings",0).getInt("summary_max_requests",SummaryPolicy.DEFAULT_REQUEST_LIMIT)
    SummaryRepository.compactUnstartedPlan(dao,job,plan,sources,SummaryRequestBudget.effectiveLimit(configured,plan)-used)
   }else{
    val pause=checkNotNull(SummaryRequestBudget.pause(job.error))
    check(SummaryRequestBudget.suggestedLimit(job.error,plan)==confirmedLimit&&used+pause.needed<=confirmedLimit)
    SummaryRequestBudget.confirm(plan,confirmedLimit)
   }
   dao.update(job.copy(state="QUEUED",plan=SummaryPolicy.encode(plan),error=null,updatedAt=System.currentTimeMillis()))
  }
  schedule(context)
 }
 private fun retry(context:Context,expected:LogicalSummaryJob,feature:String):String=OperationGate.shared{
  val store=LocalStore.get(context);val dao=store.summaries()
  store.runInTransaction{
   val job=dao.job(expected.id)
   if(job==null||!SummarySubmission.matchesRetry(expected,job))throw SummaryRetryUnavailable(SummaryRetryRefusal.STATE_CHANGED)
   checkResumeContext(context,job)
   val plan=JSONObject(job.plan)
   PostMeetingSelection.of(job).join(setOf(feature),auto=false).write(plan)
   val ids=plan.getJSONArray("requests")
   val requests=(0 until ids.length()).map{index->checkNotNull(dao.request(ids.getString(index))).also{
    check(it.logicalId==job.logicalId&&it.generation==job.generation)
   }}
   check(requests.none{it.state=="SUBMITTING"})
   val target=SummarySubmission.nextRetryRequest(job.error,requests)
   check(job.state!="UNKNOWN"||target!=null)
   val direct=SummaryFinalPlan.resumeMaps(plan,job.model,target,requests)
   SummarySubmission.confirmRetry(plan,if(direct)null else target)
   if(!direct&&target!=null&&target.state!="PREPARED")dao.update(target.copy(state="PREPARED",error=null,submittedAt=null))
   dao.update(job.copy(state="QUEUED",plan=SummaryPolicy.encode(plan),error=null,updatedAt=System.currentTimeMillis()))
  }
  schedule(context)
  SCHEDULED_MESSAGE
 }
}
class LogicalSummaryAutoWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){
 override suspend fun doWork():Result=withContext(Dispatchers.IO){
  val app=applicationContext
  val logical=inputData.getString("logical")?:return@withContext Result.success()
  val generation=inputData.getLong("generation",-1)
  if(isStopped||!LogicalSummaries.automaticAllowed(app,generation))return@withContext Result.success()
  if(MaintenanceLedger.pending(app)||ConversationActivity.blocksNewSummary(CaptureStatus.state.value))return@withContext Result.retry()
  try{
   val store=LocalStore.get(app)
   val token=SummarySourceJournal.pendingToken(store,logical,generation)?:return@withContext Result.success()
   val features=SummarySourceJournal.selected(token).intersect(LogicalSummaries.autoFeatures(app))
   if(features.isEmpty()||!PostMeetingSettings.isNew(app,logical,generation))return@withContext Result.success()
   val job=SummaryRepository.plan(app,logical,automaticGeneration=generation,features=features,sealToken=token)
   if(isStopped)return@withContext Result.success()
   if(job.state in setOf("QUEUED","RUNNING","WAITING_ACTIVE"))LogicalSummaries.schedule(app).result.get(5,TimeUnit.SECONDS)
   OperationGate.shared{store.runInTransaction{
    if(store.summaries().physicalSources(logical,generation).none{it.tail!=null})
     SummarySourceJournal.planned(store,logical,generation,token)
   }}
  }catch(_:SummarySourcesPending){return@withContext Result.retry()}
  catch(_:MaintenanceBusy){return@withContext Result.retry()}
  catch(_:SQLiteException){return@withContext Result.retry()}
  catch(_:java.util.concurrent.TimeoutException){return@withContext Result.retry()}
  catch(_:java.util.concurrent.ExecutionException){return@withContext Result.retry()}
  catch(_:IllegalArgumentException){return@withContext Result.success()}
  catch(_:IllegalStateException){return@withContext Result.success()}
  Result.success()
 }
}
class LogicalSummaryWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){
 override suspend fun doWork():Result=withContext(Dispatchers.IO){TextRequests.serial{
  if(MaintenanceLedger.pending(applicationContext)||!OperationGate.enter())return@serial Result.retry()
  try{step()}catch(_:Exception){if(!OperationGate.busy)runCatching{val dao=LocalStore.get(applicationContext).summaries();dao.next()?.let{dao.update(it.copy(state="NEEDS_REVIEW",error="LOCAL_SUMMARY_STATE_OR_STORAGE_UNCONFIRMED",updatedAt=System.currentTimeMillis()))}};Result.retry()}finally{OperationGate.leave()}
 }}
 private fun step():Result{
  val app=applicationContext;SummaryRepository.bootstrap(app);val store=LocalStore.get(app);val dao=store.summaries();var job=dao.next()?:return Result.success();val settings=app.getSharedPreferences("settings",0)
  val priorPlan=job.plan
  val processingStates=setOf("QUEUED","RUNNING","WAITING_ACTIVE")
  fun stop(state:String,code:String):Result{
   store.runInTransaction{dao.job(job.id)?.takeIf{it.state in processingStates&&(it.plan==priorPlan||it.plan==job.plan)}?.let{
    dao.update(it.copy(state=state,error=code,updatedAt=System.currentTimeMillis()))
   }}
   if(dao.next()!=null)LogicalSummaries.schedule(app)
   if(state in setOf("WAITING_BUDGET","WAITING_CONFIG","NEEDS_REVIEW","UNKNOWN","PAUSED"))
    runCatching{cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(app,job.logicalId,job.generation)}
   return Result.success()
  }
  val selection=PostMeetingSelection.of(job)
  fun phoneBlock()=if(selection.manual.isEmpty())cn.anran.aiassistant.direct.phonesync.PhoneSync.blocked(app,store,job.logicalId) else null
  fun authorized()=phoneBlock()==null && PostMeetingSettings.authorized(app,job.generation)&&
   (selection.manual.isNotEmpty()||selection.eligible(LogicalSummaries.autoFeatures(app)).isNotEmpty()&&
    PostMeetingSettings.isNew(app,job.logicalId,job.generation))
  fun captureBusy()=ConversationActivity.blocksNewSummary(CaptureStatus.state.value)
  val plan=JSONObject(job.plan)
  fun sourceWaitReason()=when{
   captureBusy()->SummarySubmission.CAPTURE_BUSY
   SummarySourceGate.waiting(app,store,job.logicalId,job.generation)->SummarySubmission.TRANSCRIPT_PENDING
   else->null
  }
  fun deferral()=when{
   isStopped->SummarySubmission.WORKER_STOPPED
   !authorized()->SummarySubmission.AUTHORIZATION_OFF
   else->sourceWaitReason()
  }
  fun deferUntilReady(reason:String){
   store.runInTransaction{dao.job(job.id)?.takeIf{it.state in processingStates&&(it.plan==priorPlan||it.plan==job.plan)}?.let{
    dao.update(it.copy(state="WAITING_ACTIVE",error=reason,updatedAt=System.currentTimeMillis()))
   }}
   LogicalSummaries.wake(app)
   if(SummarySubmission.baseError(reason) in setOf(SummarySubmission.TRANSCRIPT_PENDING,SummarySubmission.AIRTABLE_CONTEXT_PENDING)&&dao.anotherRunnable(job.id,job.generation))LogicalSummaries.schedule(app)
  }
  if(job.generation!=settings.getLong("generation",0))return stop("STALE","SUMMARY_GENERATION_CHANGED")
  if(phoneBlock()=="PHONE_WIFI"){
   deferUntilReady(SummarySubmission.TRANSCRIPT_PENDING)
   return Result.success()
  }
  if(!authorized())return stop("PAUSED","SUMMARY_AUTHORIZATION_OFF")
  sourceWaitReason()?.let{deferUntilReady(it);return Result.success()}
  if(!SummaryRepository.current(app,job))return stop("STALE","SOURCE_MEMBERSHIP_OR_PERSON_CONTEXT_CHANGED")
  if(!SummaryRepository.policyCurrent(app,job.logicalId,job.configRevision))return stop("STALE","STRATEGY_CHANGED")
  val permit=ArkTextDispatch.summary.permit()?:return Result.retry()
  val models=ArkTextModels(ProviderVault(app).read())
  if(!SummaryRepository.matchesConfiguration(job,models))return stop("WAITING_CONFIG",SummarySubmission.MODEL_CONFIGURATION_REQUIRED)
  val requestIds=plan.getJSONArray("requests").let{array->(0 until array.length()).map{array.getString(it)}}
  val requests=requestIds.map{dao.request(it)?:error("SUMMARY_REQUEST_MISSING")}
  requests.firstOrNull{it.state in setOf("UNKNOWN","ERROR") }?.let{return stop(if(it.state=="UNKNOWN")"UNKNOWN"else "NEEDS_REVIEW",it.error?:"REQUEST_REQUIRES_CONFIRMATION")}
  requests.firstOrNull{it.state=="SUBMITTING"}?.let{return stop("UNKNOWN","UNCONFIRMED_SUBMISSION_NO_AUTORETRY")}
  val pending=requests.firstOrNull{it.state=="PREPARED"}
  if(pending!=null){
   fun lookup(request:LogicalSummaryRequest):SummaryCacheDecision{
    val candidates=dao.reusable(job.logicalId,job.generation,job.configRevision,job.model,request.input,request.id)
     .map{SummaryCacheEvidence(it.id,it.providerFingerprint,it.state,it.input,it.output)}
    return SummaryCachePolicy.choose(job.logicalId,job.generation,job.configRevision,job.model,job.policy,JSONObject(request.input),candidates)
   }
   val cached=lookup(pending)
   SummaryCachePolicy.restore(pending,cached)?.let{restored->
    dao.update(restored);LogicalSummaries.schedule(app);return Result.success()
   }
   if(cached.previousUnknown&&!SummarySubmission.previousUnknownAcknowledged(plan,pending.id))
    return stop("UNKNOWN",SummarySubmission.PREVIOUS_UNCONFIRMED)
   fun requestLimit()=SummaryRequestBudget.effectiveLimit(settings.getInt("summary_max_requests",SummaryPolicy.DEFAULT_REQUEST_LIMIT),plan)
   val limit=requestLimit()
   val used=dao.attempts(job.logicalId,job.generation)
   if(!plan.optBoolean("preflightPassed",false)){
    val maps=plan.getJSONArray("maps");val missing=(0 until maps.length()).count{dao.request(maps.getString(it))?.state!="COMPLETE"}
    val minimum=missing+1 // At least the unsent maps and one final request; the hard cap is checked for every submission.
    if(used+minimum>limit){
     val recovered=SummaryCachePolicy.recoverLaterMaps(requests,pending.id,::lookup)
     if(recovered.isNotEmpty()){
      store.runInTransaction{
       if(dao.job(job.id)!=job||recovered.any{(original,_)->dao.request(original.id)!=original})return@runInTransaction
       for((_,completed) in recovered)dao.update(completed)
      }
      LogicalSummaries.schedule(app)
      return Result.success()
     }
     return stop("WAITING_BUDGET","SUMMARY_BUDGET:$used:$limit:$minimum")
    }
    plan.put("preflightPassed",true);job=job.copy(plan=SummaryPolicy.encode(plan))
   }
   if(used>=limit)return stop("WAITING_BUDGET","SUMMARY_BUDGET:$used:$limit:1")
   if(isStopped)return Result.retry()
   sourceWaitReason()?.let{deferUntilReady(it);return Result.success()}
   val evidence=runCatching{SummaryEvidence.prepare(app,job,pending)}.getOrNull()
   val outcome=SummaryCloud.invoke(app,pending,job.policy,models.key,permit,SummarySubmission.selectGroundedFinal(plan,pending),
    evidence=evidence,
    deferral={store.runInTransaction<String?>{
      deferral()?:SummarySubmission.SOURCE_CHANGED.takeUnless{
       SummaryRepository.currentForDispatch(app,job)&&SummaryRepository.policyCurrent(app,job.logicalId,job.configRevision)
      }
    }},
    persist={attempt->store.runInTransaction<String?>{
     val latest=dao.job(job.id)
     if(latest==null||latest.state !in processingStates||latest.plan!=priorPlan||dao.request(pending.id)!=pending)return@runInTransaction SummarySubmission.CHANGED
     deferral()?.let{return@runInTransaction it}
     val currentLimit=requestLimit()
     val attempts=dao.attempts(job.logicalId,job.generation)
     if(attempts>=currentLimit)return@runInTransaction "SUMMARY_BUDGET:$attempts:$currentLimit:1"
     dao.update(attempt);dao.update(latest.copy(plan=job.plan,state="RUNNING",error=null,updatedAt=System.currentTimeMillis()))
     null
    }})
   if(outcome.state=="PREPARED")store.runInTransaction{
    val staged=dao.request(pending.id)
    if(staged?.state=="SUBMITTING"&&staged.attempts==pending.attempts+1)dao.update(pending)
   }
   if(SummaryRequestBudget.pause(outcome.error)!=null)return stop("WAITING_BUDGET",requireNotNull(outcome.error))
   when(SummarySubmission.baseError(outcome.error)){
    SummarySubmission.CAPTURE_BUSY,SummarySubmission.TRANSCRIPT_PENDING,SummarySubmission.AIRTABLE_CONTEXT_PENDING->{deferUntilReady(requireNotNull(outcome.error));return Result.success()}
    SummarySubmission.WORKER_STOPPED,SummarySubmission.MAINTENANCE,SummarySubmission.LOCAL_STORAGE_PENDING->return Result.retry()
    SummarySubmission.CHANGED->{if(dao.next()!=null)LogicalSummaries.schedule(app);return Result.success()}
    SummarySubmission.SOURCE_CHANGED->return stop("STALE",SummarySubmission.SOURCE_CHANGED)
    SummarySubmission.AIRTABLE_CONTEXT_CHANGED->return stop("STALE",requireNotNull(outcome.error))
    SummarySubmission.MODEL_CONFIGURATION_REQUIRED->return stop("WAITING_CONFIG",SummarySubmission.MODEL_CONFIGURATION_REQUIRED)
   }
   // A maintenance writer waits for this lease; never writes results into another generation.
   if(settings.getLong("generation",0)==job.generation)store.runInTransaction{
    val latest=dao.job(job.id)?:return@runInTransaction
    val staged=dao.request(pending.id)?:return@runInTransaction
    if(outcome.state!="PREPARED"){
     if(staged.attempts!=outcome.attempts||staged.state !in setOf("PREPARED","SUBMITTING"))return@runInTransaction
     val consumers=PostMeetingSelection.of(latest)
     val stillAllowed=ArkTextDispatch.summary.allows(permit)&&PostMeetingSettings.authorized(app,latest.generation)&&
      (consumers.manual.isNotEmpty()||cn.anran.aiassistant.direct.phonesync.PhoneSync.blocked(app,store,latest.logicalId)==null)&&
      (consumers.manual.isNotEmpty()||consumers.eligible(LogicalSummaries.autoFeatures(app)).isNotEmpty()&&
       PostMeetingSettings.isNew(app,latest.logicalId,latest.generation))
     if(outcome.state=="COMPLETE"&&(!stillAllowed||latest.state !in processingStates||
       !SummaryRepository.current(app,latest)||!SummaryRepository.policyCurrent(app,latest.logicalId,latest.configRevision))){
      // The provider may have billed the attempt. Keep its receipt, not the revoked result.
      val code="SUMMARY_RESULT_DISCARDED_AFTER_CHANGE"
      dao.update(staged.copy(state="UNKNOWN",error=code))
      if(latest.state in processingStates)dao.update(latest.copy(state="UNKNOWN",error=code,updatedAt=System.currentTimeMillis()))
      return@runInTransaction
     }
     dao.update(outcome)
    }
    val finalPlan=runCatching{evidence?.attach(app,latest,outcome)}.getOrNull()?:latest.plan
    if(latest.state in processingStates)dao.update(latest.copy(plan=finalPlan,state=when(outcome.state){"COMPLETE"->"QUEUED";"UNKNOWN"->"UNKNOWN";"PREPARED"->"PAUSED";else->"NEEDS_REVIEW"},error=outcome.error,updatedAt=System.currentTimeMillis()))
   }
   if(outcome.state in setOf("UNKNOWN","ERROR","PREPARED"))
    runCatching{cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(app,job.logicalId,job.generation)}
   LogicalSummaries.schedule(app);return Result.success()
  }
  plan.optString("final").takeIf{it.isNotBlank()}?.let{id->val final=dao.request(id)?:error("FINAL_MISSING");if(final.state=="COMPLETE")SummaryRepository.complete(app,job,final);if(dao.next()!=null)LogicalSummaries.schedule(app);return Result.success()}
  val nodeIds=plan.getJSONArray("nodes").let{array->(0 until array.length()).map{array.getString(it)}}
  val nodes=nodeIds.map{id->val request=dao.request(id)?:error("NODE_MISSING");require(request.state=="COMPLETE");val output=JSONObject(request.output);require(SummaryPolicy.validate(output,JSONObject(request.input)));JSONObject().put("id",id).put("result",output)}
  val nextIds=mutableListOf<String>();val nextRequests=mutableListOf<LogicalSummaryRequest>()
  val final=SummaryFinalPlan.fits(job.model,nodes)
  for(group in if(final)listOf(nodes)else SummaryPolicy.groupNodes(nodes)){
   if(!final&&group.size==1){nextIds+=group.single().getString("id");continue}
   val kind=if(final)"FINAL"else "REDUCE";val input=JSONObject().put("stage",kind).put("nodes",JSONArray(group));val id=SummaryPolicy.requestId(job.logicalId,job.generation,job.configRevision,job.providerFingerprint,job.model,job.policy,input)
   var request=LogicalSummaryRequest(id,job.logicalId,job.generation,job.configRevision,job.providerFingerprint,job.model,kind,SummaryPolicy.encode(input))
   if(final&&group.all{node->SummaryPolicy.fields.all{node.getJSONObject("result").getJSONArray(it).length()==0}})request=request.copy(state="COMPLETE",output=SummaryPolicy.encode(SummaryPolicy.empty(partial=group.any{SummaryPolicy.isPartial(it.getJSONObject("result"))})))
   nextRequests+=request;if(id !in requestIds)plan.getJSONArray("requests").put(id);nextIds+=id
   if(final)plan.put("final",id)
  }
  if(!final)require(nextIds.size<nodeIds.size){"REDUCTION_MUST_CONVERGE"}
  plan.put("nodes",JSONArray(nextIds)).put("level",plan.getInt("level")+1)
  store.runInTransaction{
   val latest=dao.job(job.id)?:return@runInTransaction
   if(latest.state !in processingStates||latest.plan!=priorPlan)return@runInTransaction
   nextRequests.forEach{dao.insert(it)}
   dao.update(latest.copy(state="QUEUED",plan=SummaryPolicy.encode(plan),updatedAt=System.currentTimeMillis()))
  }
  LogicalSummaries.schedule(app)
  return Result.success()
 }
}
class LogicalSummaryWakeWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters){override suspend fun doWork():Result{LogicalSummaries.schedule(applicationContext);return Result.success()}}
