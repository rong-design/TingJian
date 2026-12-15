package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.StreamVoiceReviewPolicy
import cn.anran.aiassistant.direct.identity.SpeakerOverlapIndex
import cn.anran.aiassistant.direct.maintenance.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.*
import java.util.concurrent.atomic.*

/** Explicitly reviewed, field-scoped background. No model candidate is promoted to a profile here. */
object PersonContextRepository {
 val changes=MutableStateFlow(0L);private val requests=AtomicLong();private val pending=AtomicBoolean();val status=MutableStateFlow("人物背景默认不发送；须逐人物审核字段")
 private fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 fun approve(context:Context,id:String,personRevision:Int,contextRevision:Int?,fields:Set<String>,allowCloud:Boolean,expectedGeneration:Long){OperationGate.shared{
  val store=LocalStore.get(context);store.runInTransaction{
   check(generation(context)==expectedGeneration);val person=store.voices().person(id)?:error("PERSON_MISSING");require(person.revision==personRevision&&!person.deleted&&person.mergedInto==null)
   val old=store.personContexts().find(id);require(old?.revision==contextRevision&&(old!=null||store.personContexts().count()<10000))
   val now=System.currentTimeMillis();val row=PersonContext(id,personRevision,PersonContextPolicy.select(person,fields),allowCloud,Math.addExact(old?.revision?:0,1),expectedGeneration,"ENABLED",now,old?.createdAt?:now,now)
   PersonContextPolicy.validate(row);store.personContexts().put(row);store.personContexts().revision(PersonContextRevision(personId=id,revision=row.revision,snapshot=PersonContextPolicy.json(row).toString(),actor="HUMAN_APPROVE_FIELDS",generation=expectedGeneration,createdAt=now))
  };changed(context)
 }}
 fun disable(context:Context,id:String,revision:Int,expectedGeneration:Long){OperationGate.shared{
  val store=LocalStore.get(context);store.runInTransaction{check(generation(context)==expectedGeneration);val old=store.personContexts().find(id)?:error("CONTEXT_MISSING");require(old.revision==revision&&old.generation==expectedGeneration)
   val row=old.copy(state="DISABLED",revision=Math.addExact(old.revision,1),updatedAt=System.currentTimeMillis());store.personContexts().put(row);store.personContexts().revision(PersonContextRevision(personId=id,revision=row.revision,snapshot=PersonContextPolicy.json(row).toString(),actor="HUMAN_DISABLE",generation=expectedGeneration,createdAt=row.updatedAt))
  };changed(context)
 }}
 /** Invoke inside the same person mutation transaction. Old approvals never revive after undo. */
 fun invalidate(store:LocalStore,ids:Collection<String>,now:Long=System.currentTimeMillis(),remove:Boolean=false){
  if(remove){val removed=ids.toList();store.profiles().removePeopleHistory(removed);store.profiles().removePeopleFacts(removed);store.profiles().removePeopleCandidates(removed);store.personContexts().remove(removed);store.personContexts().removeHistory(removed);store.personDetails().remove(removed);return}
  for(id in ids){val old=store.personContexts().find(id)?:continue;if(old.state!="ENABLED")continue
   val row=old.copy(state="STALE",revision=Math.addExact(old.revision,1),updatedAt=now);store.personContexts().put(row);store.personContexts().revision(PersonContextRevision(personId=id,revision=row.revision,snapshot=PersonContextPolicy.json(row).toString(),actor="PERSON_OR_MERGE_CHANGED",generation=row.generation,createdAt=now))
  }
 }
 fun snapshot(context:Context,sources:List<PersonContextSource>):PersonContextSnapshot {
  val store=LocalStore.get(context);val gen=generation(context);var result:PersonContextSnapshot?=null
  store.runInTransaction{
   val approvals=store.personContexts().all().associateBy{it.personId};require(approvals.size<=10000&&sources.size<=20000)
   if(approvals.values.none{it.state=="ENABLED"&&it.generation==gen}){result=PersonContextPolicy.compile(emptyList(),gen);return@runInTransaction}
   val people=store.voices().allPeople();val byId=people.associateBy{it.id};val ids=sources.map{it.id.substringBefore("#part:")}.distinct()
   val rows=ids.chunked(400).flatMap{store.speech().contextRows(it)}.associateBy{it.id};val assignments=ids.chunked(400).flatMap{store.voices().contextAssignments(it)}.associateBy{it.utteranceId}
   val roster=if(approvals.values.any{it.state=="ENABLED"&&it.allowCloudCandidate}&&assignments.values.any{PersonContextPolicy.basis(it)=="CLOUD_CANDIDATE"})VoiceIdentity.roster(context).associateBy{it.sampleId}else emptyMap()
   val cloudRows=rows.values.filter{StreamVoiceReviewPolicy.requiresLocalReview(assignments[it.id]?.source)&&assignments[it.id]?.sampleId in roster}
   val verified=VoiceIdentity.directlyVerifiedCloudTurns(context,store,cloudRows,gen)
   val overlap=SpeakerOverlapIndex.Lookup(store,gen)
   val bindings=sources.mapNotNull{source->val row=rows[source.id.substringBefore("#part:")]?:return@mapNotNull null;val identity=assignments[row.id]?:return@mapNotNull null
    if(row.recordingId!=source.recording||row.revision!=source.revision||row.hidden||!row.final||identity.audioStart!=row.startSample||identity.audioEnd!=row.endSample)return@mapNotNull null
    val original=byId[identity.personId]?.takeIf{!it.deleted}?:return@mapNotNull null
    if(!StreamVoiceReviewPolicy.verifiedName(identity.source,row.id,verified))return@mapNotNull null
    if(PersonContextPolicy.basis(identity)=="CLOUD_CANDIDATE"&&(overlap.withholds(row)||roster[identity.sampleId]?.personId!=original.id||!cn.anran.aiassistant.direct.identity.SpeakerAttribution.assignment(row,identity.source,store.speech().speakerConflict(row.id))))return@mapNotNull null
    val root=runCatching{PersonRepository.resolve(original.id,people)}.getOrNull()?:return@mapNotNull null;val person=byId[root]?:return@mapNotNull null;val approval=approvals[root]?:return@mapNotNull null
    PersonContextBinding(source,identity,person,approval)
   }
   result=PersonContextPolicy.compile(bindings,gen)
  };check(generation(context)==gen);return result!!
 }
 /** Only bindings actually sent in this immutable snapshot must remain valid; new approvals do not rewrite history. */
 fun current(context:Context,policy:JSONObject):Boolean=runCatching{
  if(!policy.has("local_person_context"))return !policy.has("person_context")
  val local=policy.getJSONObject("local_person_context");val public=policy.getJSONObject("person_context");val refs=local.getJSONArray("references");require(PersonContextPolicy.snapshotValid(public,local,generation(context)));if(refs.length()==0)return true
  val store=LocalStore.get(context);var valid=true;store.runInTransaction{
   val overlap=SpeakerOverlapIndex.Lookup(store,generation(context))
   val people=store.voices().allPeople();val byId=people.associateBy{it.id};val roster=if((0 until refs.length()).any{refs.getJSONObject(it).getString("identity_basis")=="CLOUD_CANDIDATE"})VoiceIdentity.roster(context).associateBy{it.sampleId}else emptyMap()
   val verifiedTurns by lazy {
    val ids=(0 until refs.length()).map{refs.getJSONObject(it).getString("source_id").substringBefore("#part:")}.distinct()
    val rows=ids.chunked(400).flatMap(store.speech()::contextRows)
    VoiceIdentity.directlyVerifiedCloudTurns(context,store,rows,generation(context))
   }
   for(i in 0 until refs.length()){
    val ref=refs.getJSONObject(i);val row=store.speech().row(ref.getString("source_id").substringBefore("#part:"));val identity=row?.let{store.voices().assignment(it.id)};val original=identity?.personId?.let{byId[it]};val person=byId[ref.getString("person_id")];val approval=person?.let{store.personContexts().find(it.id)}
    val root=original?.let{runCatching{PersonRepository.resolve(it.id,people)}.getOrNull()}
    val attributionCurrent=identity==null||PersonContextPolicy.basis(identity)!="CLOUD_CANDIDATE"||(row!=null&&!overlap.withholds(row)&&cn.anran.aiassistant.direct.identity.SpeakerAttribution.assignment(row,identity.source,store.speech().speakerConflict(row.id)))
    val verified=if(identity!=null&&row!=null&&StreamVoiceReviewPolicy.requiresLocalReview(identity.source))
     StreamVoiceReviewPolicy.verifiedName(identity.source,row.id,verifiedTurns)
     else true
    val ok=attributionCurrent&&verified&&PersonContextPolicy.matches(ref,row,identity,original,person,approval,root,generation(context),identity!=null&&roster[identity.sampleId]?.personId==original?.id)
    if(!ok){valid=false;break}
   }
  };valid
 }.getOrDefault(false)
 fun forget(){requests.incrementAndGet();changes.value=requests.get();status.value="人物背景默认不发送；导入内容须重新审核"}
 fun changed(context:Context){requests.incrementAndGet();changes.value=requests.get();schedule(context.applicationContext)}
 private data class Scan(val runs:String?="",val jobs:String?="")
 private fun schedule(app:Context,cursor:Scan=Scan()){
  if(!pending.compareAndSet(false,true))return
  val version=requests.get();val gen=generation(app);val epoch=OperationGate.epoch.get()
  LocalStore.observation{var more:Scan?=null;try{OperationGate.queued(epoch){if(generation(app)==gen&&!OperationGate.busy&&!MaintenanceLedger.pending(app))more=reconcile(app,cursor)}}catch(_:Exception){status.value="人物背景已变更，旧结果失效核对未完成；请保留本机数据"}finally{pending.set(false);if(requests.get()!=version)schedule(app)else more?.let{schedule(app,it)}}}
 }
 private fun reconcile(context:Context,cursor:Scan):Scan?{val store=LocalStore.get(context)
  val runs=cursor.runs?.let{store.analysis().contextRuns(it)}.orEmpty()
  for(run in runs)store.runInTransaction{if(!runCatching{current(context,JSONObject(run.policy))}.getOrDefault(false)){store.analysis().staleContext(run.id);store.reminders().staleRun(run.id);store.business().staleRunCandidates(run.id);ProfileRepository.reconcileInvalidatedRun(context,store,run.id)}}
  val jobs=cursor.jobs?.let{store.summaries().contextJobs(it)}.orEmpty()
  for(job in jobs)store.runInTransaction{if(!runCatching{current(context,JSONObject(job.policy))}.getOrDefault(false)){store.summaries().staleContext(job.id);store.business().staleRunCandidates("logical:"+job.id);ProfileRepository.reconcileInvalidatedRun(context,store,"logical:"+job.id)}}
  cn.anran.aiassistant.direct.strategy.ContextRecommendations.reconcile(context)
  val next=Scan(if(runs.size==100)runs.last().id else null,if(jobs.size==100)jobs.last().id else null)
  return if(next.runs==null&&next.jobs==null){status.value="已核对背景授权及旧分析状态；不自动重新调用模型";null}else{status.value="正在分批核对较早的背景分析，相关接受操作仍逐次复核";next}
 }
}
