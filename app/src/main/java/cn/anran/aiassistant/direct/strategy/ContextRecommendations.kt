package cn.anran.aiassistant.direct.strategy

import android.content.Context
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.*
import org.json.*

/** Explicit human approval; the model never writes selection or rules. */
object ContextRecommendations {
 private fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 @Synchronized fun materialize(context:Context,run:AnalysisRun){
  if(run.kind!="REALTIME"||run.state!="COMPLETE"||run.generation!=generation(context)||!cn.anran.aiassistant.direct.domain.PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"})))return
  val repo=StrategyRepository.get(context);if(repo.revisions.value!=run.configRevision)return
  val list=runCatching{JSONObject(run.result).optJSONArray("context_candidates")}.getOrNull()?:return
  val selection=repo.selection();val store=LocalStore.get(context)
  for(index in 0 until list.length()){
   val item=list.getJSONObject(index);val kind=item.getString("kind");val profile=item.getString("profile_id")
   if(kind=="SCENE"&&(selection.getString("mainScene")==profile||!selection.getBoolean("smartScene")))continue
   if(kind=="INDUSTRY"&&(profile in StrategyRepository.strings(selection.optJSONArray("industries"))||!selection.getBoolean("smartIndustry")))continue
   val source=item.getString("source_id").substringBefore("#part:");val row=store.speech().row(source)?:continue
   if(row.hidden||row.revision!=item.getInt("revision")||!row.displayText.contains(item.getString("quote")))continue
   val candidate=ContextSuggestion(TosSigning.hash("${run.id}|$kind|$profile".toByteArray()),run.id,run.recordingId,kind,profile,source,row.revision,item.getString("quote"),item.getString("reason"),run.configRevision,run.generation)
   store.runInTransaction{if(generation(context)==run.generation&&repo.revisions.value==run.configRevision&&store.analysis().find(run.id)?.state=="COMPLETE"&&cn.anran.aiassistant.direct.domain.PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"})))store.contexts().insert(candidate)}
  }
 }
 @Synchronized fun reconcile(context:Context){val repo=StrategyRepository.get(context);val store=LocalStore.get(context)
  for(item in store.contexts().interrupted()){
   val current=repo.selection();val target=runCatching{JSONObject(item.targetSelection)}.getOrNull()
   val state=ContextPolicy.interruptedState(item.generation==generation(context),repo.revisions.value,item.configRevision,target!=null&&same(current,target));val confirmed=state=="APPLIED"
   store.contexts().update(item.copy(status=state,appliedRevision=if(confirmed)repo.revisions.value else null))
  }
  store.contexts().reconcile(generation(context),repo.revisions.value)
 }
 private fun same(left:JSONObject,right:JSONObject)=listOf("mainScene","smartScene","smartIndustry").all{left.optString(it)==right.optString(it)}&&listOf("secondaryScenes","industries").all{StrategyRepository.strings(left.optJSONArray(it))==StrategyRepository.strings(right.optJSONArray(it))}
 @Synchronized fun reject(context:Context,ids:List<String>){val store=LocalStore.get(context);store.runInTransaction{for(id in ids){val item=store.contexts().find(id)?:continue;if(item.generation==generation(context)&&item.status in setOf("PENDING","UNKNOWN_APPLY"))store.contexts().update(item.copy(status="REJECTED"))}}}
 @Synchronized fun apply(context:Context,ids:List<String>){
  require(ids.isNotEmpty());val store=LocalStore.get(context);val repo=StrategyRepository.get(context);val gen=generation(context);val revision=repo.revisions.value
  val selected=ids.distinct().map{store.contexts().find(it)?:error("候选已不存在")};require(selected.map{it.runId}.distinct().size==1)
  val scenes=selected.filter{it.kind=="SCENE"};val industries=selected.filter{it.kind=="INDUSTRY"}.map{it.profileId};require(scenes.size<=1&&industries.size<=3)
  val target=repo.previewContext(scenes.firstOrNull()?.profileId,industries)
  store.runInTransaction{for(item in selected){
   val actual=store.contexts().find(item.id)?:error("候选已不存在");val row=store.speech().row(item.sourceId);val run=store.analysis().find(item.runId)
   require(actual.status=="PENDING"&&item.generation==gen&&generation(context)==gen&&item.configRevision==revision&&repo.revisions.value==revision&&run?.state=="COMPLETE"&&cn.anran.aiassistant.direct.domain.PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"}))&&row!=null&&!row.hidden&&row.revision==item.sourceRevision&&row.displayText.contains(item.quote))
   store.contexts().update(item.copy(status="APPLYING",targetSelection=target.toString()))
  }}
  // Preferences and Room are separate stores. Journal first; an interrupted result is never auto-applied again.
  val applied=repo.applyContext(revision,gen,scenes.firstOrNull()?.profileId,industries)
  store.runInTransaction{if(generation(context)==gen)for(item in selected)store.contexts().update(item.copy(status="APPLIED",appliedRevision=applied,targetSelection=target.toString()))}
  store.contexts().reconcile(gen,applied)
 }
}
