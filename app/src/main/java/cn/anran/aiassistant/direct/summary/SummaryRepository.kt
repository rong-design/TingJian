package cn.anran.aiassistant.direct.summary

import android.content.Context
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.sheets.LibraryUse
import cn.anran.aiassistant.direct.sheets.LibraryNotice
import cn.anran.aiassistant.direct.sheets.LibraryContext
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.security.ArkTextModels
import cn.anran.aiassistant.direct.security.ProviderVault
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.*
import cn.anran.aiassistant.direct.domain.TaskPolicy
import cn.anran.aiassistant.direct.domain.TaskEvidencePolicy
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.domain.ConversationChapterRepository
import cn.anran.aiassistant.direct.domain.ConversationMindMapRepository
import org.json.*

data class SummaryCatalog(val logical:String,val anchor:String,val hash:String,val coverage:JSONObject,val sources:List<SummarySource>,
 internal val historicalWallClockHash:String?=null)
object SummaryRepository {
 private var bootstrapped=false
 @Synchronized private fun namespace(context:Context):String{val prefs=context.getSharedPreferences("settings",0);return prefs.getString("summary_namespace",null)?:java.util.UUID.randomUUID().toString().also{check(prefs.edit().putString("summary_namespace",it).commit())}}
 @Synchronized fun bootstrap(context:Context){if(bootstrapped)return;val dao=LocalStore.get(context).summaries();dao.recoverRequests();dao.recoverJobs();bootstrapped=true}
 internal fun matchesConfiguration(job:LogicalSummaryJob,models:ArkTextModels)=
  models.permitsSummaryResume(job.model)&&SummaryPolicy.hash(models.key)==job.providerFingerprint
 internal fun matchesBoundHistoryPlan(captured:String,withoutHistory:JSONObject,grant:String):Boolean=runCatching{
  val old=JSONObject(captured)
  old.optString(LibraryContext.LOCAL_GRANT)==grant&&
   old.optString(LibraryContext.LOCAL_KEY).matches(Regex("[a-f0-9]{64}"))&&
   SummaryPolicy.encode(LibraryContext.publicPolicy(old))==SummaryPolicy.encode(withoutHistory)
 }.getOrDefault(false)
 fun catalog(context:Context,logical:String):SummaryCatalog{
  val store=LocalStore.get(context);val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  return store.runInTransaction<SummaryCatalog>{
   val rows=store.business().transcriptNow(logical)
   val assignments=store.business().historyAssignmentsNow(logical,generation).associateBy{it.utteranceId}
   val decisions=cn.anran.aiassistant.direct.identity.VoiceIdentity.historySpeakers(context,store,rows,assignments,emptySet(),generation)
   val speakers=cn.anran.aiassistant.direct.identity.readingSpeakers(decisions,store.voices().allPeople())
   val labels=rows.associate{it.id to ((speakers[it.id]?.label?:"未标注发言人") to it.epoch)}
   SummaryCatalogReader.read(logical,speakers=labels){sql,args->store.openHelper.readableDatabase.query(sql,args)}
  }
 }
 private fun mapInput(batch:List<SummarySource>)=JSONObject().put("stage","MAP").put("sources",SummaryPolicy.sources(batch))
 private fun mapKey(job:LogicalSummaryJob,input:JSONObject)=
  SummaryPolicy.requestId(job.logicalId,job.generation,job.configRevision,job.providerFingerprint,job.model,job.policy,input)
 private fun mapRequests(job:LogicalSummaryJob,batches:List<List<SummarySource>>):List<LogicalSummaryRequest> =
  batches.map{batch->
   val input=mapInput(batch)
   LogicalSummaryRequest(mapKey(job,input),job.logicalId,job.generation,job.configRevision,job.providerFingerprint,job.model,"MAP",SummaryPolicy.encode(input))
  }
 private fun initialMaps(dao:SummaryData,job:LogicalSummaryJob,sources:List<SummarySource>,remaining:Long):List<LogicalSummaryRequest>{
  val baseline=mapRequests(job,SummaryPolicy.batchesWithinBudget(sources,remaining))
  val previous=dao.latestCompatiblePlan(job.logicalId,job.generation,job.configRevision,job.providerFingerprint,job.model)
  val maps=previous?.let{runCatching{JSONObject(it.plan).getJSONArray("maps")}.getOrNull()}?:return baseline
  if(maps.length() !in 1..512)return baseline
  val completed=(0 until maps.length()).mapNotNull{index->
   val row=dao.request(maps.getString(index))?.takeIf{it.kind=="MAP"&&it.state=="COMPLETE"}?:return@mapNotNull null
   runCatching{
    val input=JSONObject(row.input)
    require(input.optString("stage")=="MAP"&&row.id==mapKey(job,input)&&SummaryPolicy.validate(JSONObject(row.output),input))
    SummaryPolicy.allowed(input)
   }.getOrNull()
  }
  if(completed.isEmpty())return baseline
  val aligned=mapRequests(job,SummaryPolicy.alignCompletedBatches(sources,remaining,completed))
  fun unfinished(rows:List<LogicalSummaryRequest>)=rows.count{dao.request(it.id)?.state!="COMPLETE"}
  return if(aligned.size<=512&&(baseline.size>512||unfinished(aligned)<unfinished(baseline)))aligned else baseline
 }
 internal fun compactUnstartedPlan(dao:SummaryData,job:LogicalSummaryJob,plan:JSONObject,sources:List<SummarySource>,remaining:Long):Boolean{
  val previous=plan.getJSONArray("requests")
  if(job.state!="WAITING_BUDGET"||plan.getInt("level")!=0||!(0 until previous.length()).all{
   dao.request(previous.getString(it))?.let{request->request.kind=="MAP"&&request.state=="PREPARED"&&request.attempts==0}==true
  })return false
  val compact=mapRequests(job,SummaryPolicy.batchesWithinBudget(sources,remaining))
  if(compact.size>512||compact.size>=previous.length())return false
  compact.forEach{dao.insert(it)}
  for(field in listOf("maps","requests","nodes"))plan.put(field,JSONArray(compact.map{it.id}))
  plan.remove("preflightPassed")
  return true
 }
 private fun importPolicy(context:Context,logical:String):String? {
  val store=LocalStore.get(context)
  val rows=store.business().conversationSegmentsNow(logical)
  if(rows.isEmpty()||rows.any{it.endReason!=cn.anran.aiassistant.direct.capture.AudioImportRepository.IMPORTED})return null
  // Long imports share one frozen snapshot. A missing or different snapshot must
  // never let one physical recording override a mixed conversation's policy.
  var shared:String?=null
  for(row in rows){
   val fileId=row.id
   val saved=store.maintenance().value(StrategySnapshotPolicy.importKey(fileId))?:run {
    if(!fileId.matches(Regex("[a-fA-F0-9-]{36}")))return null
    val file=java.io.File(context.filesDir,"strategy-snapshots/$fileId.json")
    if(!file.isFile)return null
    file.readText()
   }
   if(shared!=null&&shared!=saved)return null
   shared=saved
  }
  val json=JSONObject(requireNotNull(shared))
  return if(json.has("summaryPolicy"))json.getString("summaryPolicy") else null
 }
 internal fun policyCurrent(context:Context,logical:String,revision:Long):Boolean =
  (importPolicy(context,logical)?.let{JSONObject(it).getLong("config_revision")}?:StrategyRepository.get(context).revisions.value)==revision
 private fun policy(context:Context,logical:String):Pair<Long,String>{
  importPolicy(context,logical)?.let{policy->
   val saved=JSONObject(policy).put("local_scope",namespace(context))
   return saved.getLong("config_revision") to SummaryPolicy.encode(saved)
  }
  val repository=StrategyRepository.get(context);val config=JSONObject(repository.json());val revision=config.getLong("revision");val profiles=repository.profiles().associateBy{it.getString("id")};val snapshot=repository.ruleSnapshot();check(snapshot.revision==revision)
  val encoded=encodePolicy(context,config,profiles,snapshot,repository.contentVersion)
  check(repository.revisions.value==revision)
  return revision to encoded
 }
 internal fun encodePolicy(context:Context,config:JSONObject,profiles:Map<String,JSONObject>,snapshot:RuleStrategySnapshot,contentVersion:String,fileKeywords:List<String> = emptyList()):String {
  val ids=listOf(snapshot.context.mainScene)+snapshot.context.secondaryScenes+snapshot.context.industries.keys.sortedByDescending{snapshot.context.industries[it]?:0}
  val selected=JSONArray();var remaining=12000;var clipped=0
  for(id in ids.distinct()){val profile=profiles[id]?:continue;val analysis=JSONObject();for(key in listOf("summary","tasks","people")){val text=profile.getJSONObject("analysis").getString(key);analysis.put(key,text.take(600));if(text.length>600)clipped++}
   val focus=StrategyRepository.strings(profile.getJSONArray("focus"));val goal=profile.getString("goal");if(goal.length>600||focus.size>8||focus.any{it.length>200})clipped++
   val item=JSONObject().put("id",id).put("name",profile.getString("name")).put("goal",goal.take(600)).put("focus",JSONArray(focus.take(8).map{it.take(200)})).put("analysis",analysis)
   val size=SummaryPolicy.encode(item).length;if(size<=remaining){selected.put(item);remaining-=size}else clipped++
  }
  val resolved=RuleInheritance.resolve(snapshot.rules,snapshot.context);var ruleBudget=8000;val rules=JSONArray()
  for(rule in resolved.active.sortedByDescending{snapshot.context.rank(it)}.take(30)){val item=StrategyRepository.ruleJson(rule);val size=SummaryPolicy.encode(item).length;if(size<=ruleBudget){rules.put(item);ruleBudget-=size}}
  return SummaryPolicy.encode(JSONObject().put("contract",SummaryPolicy.CONTRACT).put("local_scope",namespace(context)).put("content_version",contentVersion).put("config_revision",snapshot.revision).put("profiles",selected).put("background",config.optString("background")).put("explicit_rules",rules).put("clipped_profiles",clipped).put("omitted_model_rules",resolved.active.size-rules.length()).apply {
   if(fileKeywords.isNotEmpty())put("file_vocabulary",JSONArray(fileKeywords))
  })
 }
 fun plan(context:Context,logical:String,automaticGeneration:Long?=null,expectedGeneration:Long?=null,
  restartFrom:LogicalSummaryJob?=null,features:Set<String> = setOf(PostMeetingSettings.MINUTES),
  sealToken:String?=null):LogicalSummaryJob=OperationGate.shared{
  bootstrap(context);val settings=context.getSharedPreferences("settings",0)
  val generation=settings.getLong("generation",0);val store=LocalStore.get(context)
  require(PostMeetingSettings.authorized(context,generation)){"SUMMARY_NOT_AUTHORIZED"}
  require(automaticGeneration==null||automaticGeneration==generation)
  require(expectedGeneration==null||expectedGeneration==generation)
  if(SummarySourceGate.waiting(context,store,logical,generation))throw SummarySourcesPending()
  // A second consumer can use the final already checked for this transcript, even if the
  // provider configuration was subsequently changed. Never replay an older failed request.
  if(automaticGeneration==null&&restartFrom==null){
   val saved=store.runInTransaction<LogicalSummaryJob?>{
    val previous=store.summaries().latestAnalysis(logical,generation)?:return@runInTransaction null
    if(previous.state!="COMPLETE"||!current(context,previous)||!policyCurrent(context,logical,previous.configRevision))
     return@runInTransaction null
    attach(context,store,previous,features,automatic=false)
   }
   if(saved!=null){
    if(PostMeetingSettings.MINUTES in features)wakePublication(context,saved)
    return@shared saved
   }
  }
  val models=ArkTextModels(ProviderVault(context).read())
  val model=models.summary
  val provider=SummaryPolicy.hash(models.key);val (revision,basePolicy)=policy(context,logical);var created:LogicalSummaryJob?=null
  val withoutHistory=restartFrom?.takeIf{SummarySubmission.canSkipWaitingHistory(it.state,it.error)}
  val historyGrant=if(withoutHistory==null)LibraryContext.grantRevision(context,LibraryUse.SUMMARY)else null
  val preview=if(historyGrant!=null)catalog(context,logical)else null
  val historyVisibility=LibraryAccess.visibility.value
  val history=preview?.let{LibraryContext.resolve(context,LibraryUse.SUMMARY,it.sources.map{source->source.text})}
  store.runInTransaction{
   val dao=store.summaries()
   val granted=if(automaticGeneration==null)features else{
    require(sealToken!=null&&SummarySourceJournal.pendingToken(store,logical,generation)==sealToken)
    require(PostMeetingSettings.isNew(context,logical,generation))
    features.intersect(SummarySourceJournal.selected(sealToken)).intersect(LogicalSummaries.autoFeatures(context))
   }
   require(granted.isNotEmpty()&&PostMeetingSelection.ALL.containsAll(granted))
   fun bind(job:LogicalSummaryJob){created=attach(context,store,job,granted,automaticGeneration!=null)}
   val waitingPlan=withoutHistory?.let{expected->
    check(automaticGeneration==null&&expected.logicalId==logical&&expected.generation==generation)
    val plan=JSONObject(expected.plan)
    val final=plan.optString("final").takeIf{it.isNotBlank()}?.let(dao::request)
    if(!JSONObject(expected.policy).has(LibraryContext.LOCAL_KEY)||
     !SummarySubmission.canReplaceWaitingHistory(expected,dao.job(expected.id),final))
     throw SummaryRetryUnavailable(SummaryRetryRefusal.STATE_CHANGED)
    plan
   }
   if(SummarySourceGate.waiting(context,store,logical,generation))throw SummarySourcesPending()
   val catalog=catalog(context,logical)
   val personContext=cn.anran.aiassistant.direct.domain.PersonContextRepository.snapshot(context,catalog.sources.map{cn.anran.aiassistant.direct.domain.PersonContextSource(it.recording,it.id,it.revision)})
   val captured=JSONObject(basePolicy).put("person_context",personContext.public).put("local_person_context",personContext.local)
   require(catalog.sources.isNotEmpty()){ "NO_FINAL_TRANSCRIPT" }
   val currentGrant=if(withoutHistory==null)LibraryContext.grantRevision(context,LibraryUse.SUMMARY)else null
   val historyForPlan=history?.takeIf{historyGrant!=null&&currentGrant==historyGrant&&catalog.hash==preview?.hash}?.let{
    if(it.notice!=null&&LibraryAccess.visibility.value!=historyVisibility)
     LibraryContext.Lookup.Unavailable(LibraryNotice.State.SNAPSHOT_CHANGED)
    else it
   }
   if(historyForPlan is LibraryContext.Lookup.Unavailable&&currentGrant!=null){
    val previouslyBound=store.summaries().boundHistoryPlans(logical,generation,revision,catalog.hash,provider,model)
     .firstOrNull{matchesBoundHistoryPlan(it.policy,captured,currentGrant)}
    if(previouslyBound!=null){
     bind(previouslyBound)
     return@runInTransaction
    }
   }
   val airtable=(historyForPlan as? LibraryContext.Lookup.Found)?.packet?.takeIf{it.active(context)}
   if(airtable!=null)
    captured.put(LibraryContext.LOCAL_KEY,airtable.fingerprint).put(LibraryContext.LOCAL_GRANT,airtable.revision)
   val policy=SummaryPolicy.encode(captured)
   if(automaticGeneration!=null){
    store.summaries().existingAutomaticPlan(logical,generation,revision,catalog.hash,policy)?.let{
     bind(it)
     return@runInTransaction
    }
   }
   require(models.key.isNotBlank())
   val scope=if(withoutHistory==null)"" else "|transcript-only:${withoutHistory.id}"
   val id=SummaryPolicy.hash("job|$logical|$generation|${catalog.hash}|$revision|$provider|$model|$policy$scope")
   val seed=LogicalSummaryJob(id,logical,catalog.anchor,generation,revision,provider,model,catalog.hash,policy,"")
   fun remainingBudget()=settings.getInt("summary_max_requests",SummaryPolicy.DEFAULT_REQUEST_LIMIT)
    .coerceIn(1,SummaryRequestBudget.MAX_LIMIT)-dao.attempts(logical,generation)
   store.summaries().job(id)?.let{stored->
    val existing=if(waitingPlan!=null&&withoutHistory!=null){
     val now=System.currentTimeMillis()
     dao.supersede(logical,id,now)
     stored.copy(createdAt=maxOf(now,withoutHistory.createdAt+1),updatedAt=now).also(dao::update)
    }else stored
    val plan=JSONObject(existing.plan)
    val fallback=restartFrom?.takeIf{automaticGeneration==null&&airtable?.active(context)==true&&
     it.state=="COMPLETE"&&existing.state=="SUPERSEDED"}
    if(fallback!=null){
     val final=plan.optString("final").takeIf{it.isNotBlank()}?.let(dao::request)
     if(SummarySubmission.canRestoreHistoryAfterFallback(fallback,dao.job(fallback.id),existing,final)){
      val now=System.currentTimeMillis()
      dao.supersede(logical,id,now)
      bind(existing.copy(state="QUEUED",error=null,createdAt=maxOf(now,fallback.createdAt+1),updatedAt=now).also(dao::update))
      return@runInTransaction
     }
    }
    if(automaticGeneration==null&&existing.state=="WAITING_BUDGET"&&compactUnstartedPlan(dao,existing,plan,catalog.sources,remainingBudget())){
     plan.remove("waitForAutomaticSources")
     bind(existing.copy(plan=SummaryPolicy.encode(plan),state="QUEUED",error=null,updatedAt=System.currentTimeMillis()).also(dao::update))
     return@runInTransaction
    }
    val canResume=automaticGeneration==null&&airtable?.active(context)==true&&existing.state=="STALE"&&
     SummarySubmission.baseError(existing.error)==SummarySubmission.AIRTABLE_CONTEXT_CHANGED&&
     plan.optString("final").takeIf{it.isNotBlank()}?.let{store.summaries().request(it)?.state}=="PREPARED"
    if(canResume){
     bind(existing.copy(state="QUEUED",error=null,updatedAt=System.currentTimeMillis()).also(store.summaries()::update))
    }else if(automaticGeneration==null&&plan.optBoolean("waitForAutomaticSources")){
     plan.remove("waitForAutomaticSources")
     bind(existing.copy(plan=SummaryPolicy.encode(plan),updatedAt=System.currentTimeMillis()).also(store.summaries()::update))
    }else bind(existing)
    return@runInTransaction
   }
   val maps=initialMaps(dao,seed,catalog.sources,remainingBudget())
   require(maps.size<=512)
   val approvedUnknown=restartFrom?.takeIf{automaticGeneration==null&&it.logicalId==logical&&it.generation==generation&&
    it.state=="UNKNOWN"}?.let{old->runCatching{
     val ids=JSONObject(old.plan).getJSONArray("requests")
     val requests=(0 until ids.length()).map{index->checkNotNull(dao.request(ids.getString(index)))}
     SummarySubmission.approvedUnconfirmedMap(old,dao.job(old.id),requests)
    }.getOrNull()
   }
   var appliedUnknown:LogicalSummaryRequest?=null
   maps.forEach{request->
    val inserted=dao.insert(request)
    if(inserted==-1L&&automaticGeneration==null){
     val old=dao.request(request.id)
     if(old!=null&&old==approvedUnknown){
      dao.update(old.copy(state="PREPARED",error=null,submittedAt=null))
      appliedUnknown=old
     }else old?.let(SummarySubmission::prepareRejectedMapForExplicitReplan)?.let(dao::update)
    }
   }
   val plan=JSONObject().put("coverage",catalog.coverage).put("maps",JSONArray(maps.map{it.id})).put("requests",JSONArray(maps.map{it.id})).put("nodes",JSONArray(maps.map{it.id})).put("level",0)
   if(waitingPlan!=null&&withoutHistory!=null){
    plan.put(SummarySubmission.WITHOUT_AIRTABLE,true).put(SummarySubmission.REPLACED_AIRTABLE_JOB,withoutHistory.id)
    if(SummarySubmission.samePlanExceptAirtable(withoutHistory,seed))
     SummaryRequestBudget.keepConfirmedLimit(waitingPlan,plan)
   }
   appliedUnknown?.let{SummarySubmission.confirmRetry(plan,it)}
   if(automaticGeneration!=null)plan.put("waitForAutomaticSources",true)
   val carried=withoutHistory?.let(PostMeetingSelection::of)?:PostMeetingSelection()
   carried.join(granted,automaticGeneration!=null).write(plan)
   if(currentGrant!=null&&(historyForPlan !is LibraryContext.Lookup.Found||airtable!=null))
    historyForPlan?.notice?.writeTo(plan,currentGrant)
   require(SummaryPolicy.encode(plan).length<=512*1024)
   val job=seed.copy(plan=SummaryPolicy.encode(plan));check(PostMeetingSettings.authorized(context,generation)&&policyCurrent(context,logical,revision))
   store.summaries().insert(job);store.summaries().supersede(logical,id,System.currentTimeMillis());created=job
  }
  val result=checkNotNull(created)
  if(result.state=="COMPLETE"&&PostMeetingSettings.MINUTES in features)wakePublication(context,result)
  result
 }

 private fun attach(context:Context,store:LocalStore,job:LogicalSummaryJob,features:Set<String>,automatic:Boolean):LogicalSummaryJob{
  check(store.inTransaction()&&PostMeetingSettings.authorized(context,job.generation))
  val plan=JSONObject(job.plan)
  val joined=PostMeetingSelection.of(job).join(features,automatic)
  val row=job.copy(plan=SummaryPolicy.encode(joined.write(plan)))
  require(row.plan.length<=512*1024)
  if(job.state=="COMPLETE"){
   val final=checkNotNull(job.finalRequestId?.let(store.summaries()::request))
   return publish(context,store,row,final)
  }
  if(row!=job)store.summaries().update(row)
  return row
 }
 private fun wakePublication(context:Context,job:LogicalSummaryJob){
  runCatching{cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(context,job.logicalId,job.generation)}
 }
 internal fun matchesSources(context:Context,job:LogicalSummaryJob,prepared:SummaryCatalog?=null):Boolean{
  if(JSONObject(job.plan).optJSONObject("coverage")?.has("speaker_hash")==true)
   return (prepared?:catalog(context,job.logicalId)).hash==job.inputHash
  val db=LocalStore.get(context).openHelper.readableDatabase
  if(db.query("SELECT 1 FROM conversation_edits WHERE logicalId=? AND generation=? AND kind='IDENTITY' AND createdAt>? LIMIT 1",arrayOf(job.logicalId,job.generation,job.createdAt)).use{it.moveToFirst()})return false
  return SummaryCatalogReader.read(job.logicalId,includeHistoricalWallClockHash=true){sql,args->db.query(sql,args)}.let{it.hash==job.inputHash||it.historicalWallClockHash==job.inputHash}
 }
 fun sourceCurrent(context:Context,job:LogicalSummaryJob):Boolean=runCatching{val settings=context.getSharedPreferences("settings",0);settings.getLong("generation",0)==job.generation&&matchesSources(context,job)}.getOrDefault(false)
 fun current(context:Context,job:LogicalSummaryJob):Boolean=runCatching{currentForDispatch(context,job)}.getOrDefault(false)
 internal fun currentForDispatch(context:Context,job:LogicalSummaryJob):Boolean=
  context.getSharedPreferences("settings",0).getLong("generation",0)==job.generation&&
   matchesSources(context,job)&&
   JSONObject(job.policy).let{
    cn.anran.aiassistant.direct.domain.PersonContextRepository.current(context,it)&&LibraryContext.current(context,it)
   }
 fun invalidate(context:Context,recording:String){
  val store=LocalStore.get(context);val row=store.recordings().find(recording)?:return
  val logical=row.logicalId.ifBlank{row.id};val versions=store.summaries().versions(logical)
  if(row.endedAt!=null)runCatching{
   val generation=cn.anran.aiassistant.direct.strategy.VocabularySources.generation(context)
   if(cn.anran.aiassistant.direct.project.ProjectIndex(store.maintenance(),generation).eligible(logical))
    cn.anran.aiassistant.direct.project.ProjectMatchWorker.schedule(context,logical,generation)
  }
  if(versions.isEmpty())return
  val snapshot=catalog(context,logical)
  for(version in versions){
   val job=store.summaries().job(version.id)?:continue
   if(!matchesSources(context,job,snapshot))store.runInTransaction{
    store.summaries().stale(version.id)
    cn.anran.aiassistant.direct.domain.ProfileRepository.reconcileInvalidatedRun(context,store,"logical:"+version.id)
   }
  }
 }
 fun citeCurrent(context:Context,cite:SummaryCitation):Boolean{
  val row=LocalStore.get(context).speech().row(cite.source.substringBefore("#part:"))?:return false
  return matchesSummaryCitation(cite,row)
 }
 fun complete(context:Context,job:LogicalSummaryJob,final:LogicalSummaryRequest){
  val store=LocalStore.get(context)
  val completed=store.runInTransaction<LogicalSummaryJob?>{
   val actual=store.summaries().job(job.id)?:return@runInTransaction null
   if(actual.state !in setOf("QUEUED","RUNNING","WAITING_ACTIVE")||
    JSONObject(actual.plan).optString("final")!=final.id)return@runInTransaction null
   publish(context,store,actual,final)
  }
  if(completed!=null&&PostMeetingSettings.MINUTES in PostMeetingSelection.of(completed).published)wakePublication(context,completed)
 }

 /** Hold the same transaction for selection, final evidence, and each newly requested local view. */
 private fun publish(context:Context,store:LocalStore,job:LogicalSummaryJob,final:LogicalSummaryRequest):LogicalSummaryJob{
  val dao=store.summaries()
  check(store.inTransaction()&&current(context,job)&&policyCurrent(context,job.logicalId,job.configRevision))
  check(final.logicalId==job.logicalId&&final.generation==job.generation&&final.configRevision==job.configRevision&&
   final.providerFingerprint==job.providerFingerprint&&final.model==job.model&&final.kind=="FINAL"&&dao.request(final.id)==final)
  val received=JSONObject(final.output)
  check(final.state=="COMPLETE"&&SummaryPolicy.validate(received,JSONObject(final.input))&&SummaryPolicy.current(received){citeCurrent(context,it)})
  val before=PostMeetingSelection.of(job)
  val enabled=if(before.automatic.isNotEmpty()&&PostMeetingSettings.isNew(context,job.logicalId,job.generation))
   LogicalSummaries.autoFeatures(context) else emptySet()
  val active=before.eligible(enabled)
  if(!PostMeetingSettings.authorized(context,job.generation)||active.isEmpty()){
   check(job.state!="COMPLETE")
   return job.copy(state="PAUSED",error="SUMMARY_AUTHORIZATION_OFF",updatedAt=System.currentTimeMillis()).also(dao::update)
  }
  val done=before.finish(enabled)
  val plan=done.write(JSONObject(job.plan)).put("partialAnalysis",SummaryPolicy.isPartial(received))
  val row=job.copy(plan=SummaryPolicy.encode(plan),state="COMPLETE",finalRequestId=final.id,error=null,updatedAt=System.currentTimeMillis())
  dao.update(row)
  val changed=done.published-before.published
  val output=SummaryClaimPolicy.curate(received)
  if(PostMeetingSettings.MINUTES in done.published&&changed.isNotEmpty()){
   val visible=PostMeetingSelection.minutesBody(row,output)
   val searchable=SummaryPolicy.fields.flatMap{field->val items=visible.getJSONArray(field);(0 until items.length()).map{items.getJSONObject(it).getString("text")}}.joinToString("\n")
   store.business().searchDocument(AnalysisSearch("logical:"+job.id,job.anchorId,searchable,job.generation))
  }
  if(PostMeetingSettings.CHAPTERS in active)ConversationChapterRepository.generate(context,job.logicalId,job.generation,row)
  if(PostMeetingSettings.MAP in active)ConversationMindMapRepository.generate(context,job.logicalId,job.generation,row)
  if(PostMeetingSettings.TASKS in changed)publishCandidates(context,store,row,output)
  return row
 }
 private fun publishCandidates(context:Context,store:LocalStore,job:LogicalSummaryJob,output:JSONObject){
  val tasks=output.getJSONArray("tasks");for(i in 0 until tasks.length()){val item=tasks.getJSONObject(i);val cite=SummaryPolicy.citation(item.getJSONArray("citations").getJSONObject(0));val source=cite.source.substringBefore("#part:")
   val row=store.speech().row(source)?:continue
   val title=item.getString("text")
   if(!TaskEvidencePolicy.eligible(row,cite.quote,title,item.optString("due_text").takeUnless { item.isNull("due_text") }))continue
   val id=SummaryPolicy.hash("$source|${cite.revision}|${TaskPolicy.normalized(title)}")
   fun detail(key:String)=if(item.isNull(key))null else item.getString(key)
   TaskRepository.retainCandidate(context,store,row,TaskCandidate(id,"logical:"+job.id,cite.recording,source,cite.revision,cite.quote,title,detail("owner_text"),detail("due_text"),job.generation))
  }
 }
}
