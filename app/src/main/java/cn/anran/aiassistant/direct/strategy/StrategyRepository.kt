package cn.anran.aiassistant.direct.strategy

import cn.anran.aiassistant.direct.maintenance.OperationGate

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import android.util.AtomicFile

data class AsrStrategySnapshot(val revision:Long,val configuration:String,val compilation:AsrCompilation,val fileCompilation:AsrCompilation?=null)
data class RuleStrategySnapshot(val revision:Long,val context:StrategyContext,val rules:List<StrategyRule>)

/** Keep overrides in the graph while paused. A disabled override still protects its source. */
internal data class RuleSources(val personal:Boolean=true,val scenes:Boolean=true) {
 fun applyTo(rules:List<StrategyRule>) = if(personal && scenes)rules else rules.map { rule ->
  if((rule.layer==RuleLayer.USER&&!personal)||(rule.layer==RuleLayer.SCENE&&!scenes)) rule.copy(enabled=false)
  else rule
 }
 fun store(config:JSONObject) {
  config.put("usePersonalRules",personal).put("useSceneRules",scenes)
 }
 companion object {
  fun read(config:JSONObject)=RuleSources(
   if(config.has("usePersonalRules")) config.getBoolean("usePersonalRules") else true,
   if(config.has("useSceneRules")) config.getBoolean("useSceneRules") else true,
  )
 }
}

/** Builtin content is immutable; user overlays and their previous version are separate. */
class StrategyRepository private constructor(context:Context){
 private val prefs=context.getSharedPreferences("strategy",Context.MODE_PRIVATE)
 private val settings=context.getSharedPreferences("settings",Context.MODE_PRIVATE)
 private val builtin=JSONObject(context.assets.open("strategy_pack.json").bufferedReader().use{it.readText()})
 private val defaultConfig="""{"formatVersion":1,"revision":1,"profiles":{},"userRules":[],"selection":{"mainScene":"scene-general","secondaryScenes":[],"industries":[],"smartScene":true,"smartIndustry":true},"background":"","userTerms":[]}"""
 val contentVersion:String get()=builtin.getString("contentVersion")
 private var current=JSONObject(defaultConfig)
 private val mutableRevision=MutableStateFlow(current.optLong("revision",1))
 val revisions=mutableRevision.asStateFlow()
 val recoveryNotice=MutableStateFlow("")
 init{
  val saved=prefs.getString("current",null)
  if(saved!=null){runCatching{JSONObject(saved).also{validate(it)}}.onSuccess{current=it}.onFailure{
   val previous=runCatching{JSONObject(prefs.getString("previous",null)?:error("NO_PREVIOUS")).also{validate(it)}}.getOrNull()
   prefs.edit().putString("rejected_current",saved).commit()
   current=previous?:JSONObject(defaultConfig)
   current.put("revision",maxOf(current.getLong("revision"),settings.getLong("context_revision",1))+1)
   recoveryNotice.value=if(previous!=null)"当前配置损坏：本次使用上一版；原损坏内容保留，尚未覆盖。"else "配置不可读取：本次使用参考默认；损坏内容保留，请导入有效配置。"
  }}
  validate(current);mutableRevision.value=current.getLong("revision")
 }
 @Synchronized fun json():String=current.toString()
 @Synchronized internal fun configurationStatus()=StrategyConfigurationStatus(
  current.getLong("revision"),prefs.contains("current"),recoveryNotice.value.isNotEmpty(),
 )
 fun exportConfiguration():String=ProfileTermEditor.portableConfiguration(json())
 @Synchronized fun profiles():List<JSONObject> = profiles(current).map{JSONObject(it.toString())}
 private fun profiles(config:JSONObject):List<JSONObject>{
  val result=linkedMapOf<String,JSONObject>();val base=builtin.getJSONArray("profiles")
  for(i in 0 until base.length()){val value=base.getJSONObject(i);result[value.getString("id")]=value}
  val overrides=config.getJSONObject("profiles")
  for(id in overrides.keys()){result[id]=overrides.getJSONObject(id)}
  return result.values.toList()
 }
 @Synchronized fun selection():JSONObject=JSONObject(current.getJSONObject("selection").toString())
 @Synchronized fun context():StrategyContext=context(current)
 private fun context(config:JSONObject):StrategyContext{
  val selection=config.getJSONObject("selection");val map=profiles(config).associateBy{it.getString("id")};val industries=linkedMapOf<String,Int>()
  for(id in strings(selection.optJSONArray("industries"))){
   var at:String?=id;val chain=mutableListOf<String>()
   while(at!=null){require(at !in chain){"行业层级循环"};chain+=at;at=map[at]?.optString("parentId")?.takeIf{it.isNotBlank()&&it!="null"}}
   chain.reversed().forEachIndexed{depth,item->industries[item]=maxOf(industries[item]?:0,depth)}
  }
  return StrategyContext(selection.getString("mainScene"),strings(selection.optJSONArray("secondaryScenes")),industries)
 }
 @Synchronized fun rules():List<StrategyRule> = rules(current)
 @Synchronized internal fun ruleSources()=RuleSources.read(current)
 internal fun setRuleSources(sources:RuleSources,revision:Long)=update(revision){next->sources.store(next)}
 @Synchronized fun ruleSnapshot()=ruleSnapshot(current)
 private fun ruleSnapshot(config:JSONObject)=RuleStrategySnapshot(config.getLong("revision"),context(config),
  RuleSources.read(config).applyTo(rules(config)))
 private fun rules(config:JSONObject):List<StrategyRule>{
  val result=mutableListOf<StrategyRule>();val base=builtin.getJSONArray("rules");val custom=config.getJSONArray("userRules")
  for(array in listOf(base,custom))for(i in 0 until array.length())result+=parseRule(array.getJSONObject(i))
  return result
 }
 @Synchronized private fun update(expectedRevision:Long?=null,change:(JSONObject)->Unit){
  cn.anran.aiassistant.direct.maintenance.OperationGate.assertAvailable()
  if(expectedRevision!=null&&current.getLong("revision")!=expectedRevision)error("STRATEGY_REVISION_CHANGED")
  val next=JSONObject(current.toString());change(next);next.put("revision",current.getLong("revision")+1);require(next.toString().toByteArray().size<=MAX_STRATEGY_BYTES);validate(next)
  cn.anran.aiassistant.direct.cloud.VocabularyDispatch.change{
   check(prefs.edit().putString("previous",current.toString()).putString("current",next.toString()).commit())
   current=next;recoveryNotice.value="";settings.edit().putLong("context_revision",next.getLong("revision")).apply();mutableRevision.value=next.getLong("revision")
  }
 }
 @Synchronized internal fun changeSelection(change:(ContextSelection)->ContextSelection){
  val before=decodeSelection(current.getJSONObject("selection"))
  val after=change(before)
  if(after!=before)update{next->next.put("selection",encodeSelection(after))}
 }
 @Synchronized fun applyContext(expectedRevision:Long,expectedGeneration:Long,scene:String?,industries:List<String>):Long {
  check(settings.getLong("generation",0)==expectedGeneration){"数据空间已变化"}
  check(current.getLong("revision")==expectedRevision){"配置已变化"}
  val selection=previewContext(scene,industries)
  update{next->next.put("selection",selection)}
  return current.getLong("revision")
 }
 @Synchronized fun previewContext(scene:String?,industries:List<String>):JSONObject {
  val state=decodeSelection(current.getJSONObject("selection"))
  return encodeSelection(ContextPolicy.apply(state,scene,industries))
 }
 private fun decodeSelection(selected:JSONObject)=ContextSelection(selected.getString("mainScene"),
  strings(selected.optJSONArray("secondaryScenes")),strings(selected.optJSONArray("industries")),
  selected.getBoolean("smartScene"),selected.getBoolean("smartIndustry"))
 private fun encodeSelection(next:ContextSelection)=JSONObject().put("mainScene",next.main)
  .put("secondaryScenes",JSONArray(next.secondary)).put("industries",JSONArray(next.industries))
  .put("smartScene",next.smartScene).put("smartIndustry",next.smartIndustry)
 fun saveProfile(profile:JSONObject,expectedRevision:Long)=update(expectedRevision){next->next.getJSONObject("profiles").put(profile.getString("id"),JSONObject(profile.toString()).put("source","用户编辑").put("version",profile.optInt("version",0)+1))}
 fun saveRule(rule:StrategyRule,expectedRevision:Long?=null)=update(expectedRevision){next->
  require(rule.layer==RuleLayer.USER){"修改继承规则请保存为用户覆盖"};rule.validate()
  val list=next.getJSONArray("userRules");val replacement=JSONArray()
  for(i in 0 until list.length())if(list.getJSONObject(i).getString("id")!=rule.id)replacement.put(list.getJSONObject(i))
  replacement.put(ruleJson(rule));next.put("userRules",replacement)
 }
 internal fun setRuleEnabled(rule:StrategyRule,enabled:Boolean)=update{next->
  require(rule.layer==RuleLayer.USER&&rule.approval==Approval.APPROVED&&rule.enabled!=enabled)
  val entries=next.getJSONArray("userRules")
  val index=(0 until entries.length()).firstOrNull{parseRule(entries.getJSONObject(it))==rule}
  check(index!=null){"规则已变化"}
  entries.put(index,ruleJson(rule.copy(enabled=enabled,version=rule.version+1)))
 }
 fun removeUserRule(id:String,expectedRevision:Long)=update(expectedRevision){next->val list=next.getJSONArray("userRules");next.put("userRules",JSONArray((0 until list.length()).map{list.getJSONObject(it)}.filter{it.getString("id")!=id}))}
 fun saveBackground(text:String,terms:List<String>,expectedRevision:Long)=update(expectedRevision){next->next.put("background",text).put("userTerms",JSONArray(terms))}
 private fun readConfiguration(text:String):JSONObject {require(text.toByteArray().size<=MAX_STRATEGY_BYTES);return JSONObject(text).also{validate(it)}}
 internal fun importConfiguration(text:String,expectedRevision:Long){
  val imported=readConfiguration(text)
  ProfileTermEditor.validateImport(imported.getJSONObject("profiles"))
  applyConfiguration(imported,expectedRevision)
 }
 // Backup archives and local rollback may contain term encodings accepted by earlier releases.
 fun validateRestoreConfiguration(text:String):JSONObject=readConfiguration(text)
 fun restoreConfiguration(text:String)=applyConfiguration(readConfiguration(text))
 private fun applyConfiguration(imported:JSONObject,expectedRevision:Long?=null)=update(expectedRevision){next->
  for(key in listOf("profiles","userRules","selection","background","userTerms"))next.put(key,imported.get(key))
  RuleSources.read(imported).store(next)
 }
 fun rollback(expectedRevision:Long){val previous=prefs.getString("previous",null)?:error("尚无可回滚版本");applyConfiguration(readConfiguration(previous),expectedRevision)}
 @Synchronized fun clearForMaintenance(revision:Long){
  check(cn.anran.aiassistant.direct.maintenance.OperationGate.owner&&revision>0)
  val fresh=JSONObject(defaultConfig).put("revision",revision);validate(fresh)
  cn.anran.aiassistant.direct.cloud.VocabularyDispatch.change{
   check(prefs.edit().clear().putString("current",fresh.toString()).commit());current=fresh;recoveryNotice.value="";mutableRevision.value=revision
  }
 }
 @Synchronized fun asr(recentFinalNewestFirst:List<String> = emptyList(),target:AsrTarget=AsrTarget.REALTIME_TWO_PASS):AsrCompilation =
  compileAsr(current,recentFinalNewestFirst,target,emptyList())
 private fun compileAsr(config:JSONObject,recentFinalNewestFirst:List<String>,target:AsrTarget,temporary:List<String>):AsrCompilation{
  val context=context(config);val profiles=profiles(config);val byId=profiles.associateBy{it.getString("id")}
  val terms=mutableListOf<StrategyTerm>()
  for(word in strings(config.optJSONArray("userTerms")))terms+=StrategyTerm(word,100000)
  val ids=listOf(context.mainScene)+context.secondaryScenes+context.industries.keys
  for(id in ids.distinct()){
   val profile=byId[id]?:continue;val array=profile.getJSONArray("terms")
   for(i in 0 until array.length()){
    val term=array.getJSONObject(i)
    terms+=StrategyTerm(term.getString("word"),
     TermPriority.profile(profile.getString("kind"),id==context.mainScene,context.industries[id]?:0,config.getJSONObject("profiles").has(id),term.optInt("priority")),
     strings(term.optJSONArray("aliases")),term.optBoolean("asrEnabled",true))
   }
  }
  val names=context.industries.keys.mapNotNull{byId[it]?.optString("name")}.distinct()
  if(temporary.isNotEmpty()){
   val disabled=terms.filterNot{it.asrEnabled}.flatMap{listOf(it.word)+it.aliases}.map{LocalRuleEngine.normalize(it).trim()}.toSet()
   require(temporary.none{LocalRuleEngine.normalize(it).trim() in disabled}){"本次关键词中有已禁止发送的词或别名，请移除后导入"}
   terms.addAll(0,temporary.map{StrategyTerm(it,110000)})
  }
  val mainName=byId[context.mainScene]?.optString("name")?:""
  val background=listOf(config.optString("background"),if(context.mainScene!="scene-general")"场景：$mainName"else "",if(names.isNotEmpty())"领域："+names.joinToString("、")else "").filter{it.isNotBlank()}.joinToString("；")
  return AsrContextCompiler.compile(terms,background,recentFinalNewestFirst,target=target)
 }
 @Synchronized fun corpus(recentFinalNewestFirst:List<String> = emptyList()):JSONObject=corpus(asr(recentFinalNewestFirst))
 @Synchronized fun snapshot(recentFinalNewestFirst:List<String> = emptyList(),sessionTerms:List<String> = emptyList())=
  AsrStrategySnapshot(current.getLong("revision"),current.toString(),
   compileAsr(current,recentFinalNewestFirst,AsrTarget.REALTIME_TWO_PASS,sessionTerms),
   compileAsr(current,recentFinalNewestFirst,AsrTarget.FILE,sessionTerms))
 @Synchronized fun importedFileSnapshot():String = StrategySnapshotPolicy.forImport(
  current.getLong("revision"), corpus(asr(target=AsrTarget.FILE))
 ).toString()
 @Synchronized internal fun importDefaults():FileRecognitionSettings {
  val selected=decodeSelection(current.getJSONObject("selection"))
  return FileRecognitionSettings(selected.main,selected.secondary,selected.industries)
 }
 @Synchronized internal fun importedFileSnapshot(app:Context,draft:FileRecognitionSettings):String {
  val config=JSONObject(current.toString())
  val selected=decodeSelection(config.getJSONObject("selection")).copy(main=draft.main,secondary=draft.secondary,industries=draft.industries)
  config.put("selection",encodeSelection(selected))
  validate(config)
  val profilesById=profiles(config).associateBy{it.getString("id")}
  val keywords=draft.keywords.fold(emptyList<String>(),SessionVocabulary::add)
  val file=compileAsr(config,emptyList(),AsrTarget.FILE,keywords)
  require(keywords.all{it in file.words}){"本次关键词超过实际文件词表预算"}
  val revision=config.getLong("revision")
  val summary=cn.anran.aiassistant.direct.summary.SummaryRepository.encodePolicy(app,config,profilesById,
   ruleSnapshot(config),contentVersion,keywords)
  return StrategySnapshotPolicy.forImport(revision,corpus(file)).put("selection",config.getJSONObject("selection"))
   .put("selectionNames",JSONObject((listOf(selected.main)+selected.secondary+selected.industries).associateWith{profilesById.getValue(it).getString("name")}))
   .put("projectIds",JSONArray(draft.projectIds)).put("recordingType",draft.recordingType)
   .put("participants",JSONArray(cn.anran.aiassistant.direct.identity.SessionParticipants.selected(app,draft.participants))).put("formatVersion",2).put("keywords",JSONArray(keywords)).put("summaryPolicy",summary).toString()
 }
 private fun validate(config:JSONObject){
  RuleSources.read(config)
  require(config.getInt("formatVersion")==1&&config.getLong("revision")>=1)
  require(config.optString("background").length<=4000&&strings(config.optJSONArray("userTerms")).size<=5000)
  require(strings(config.optJSONArray("userTerms")).all{it.isNotBlank()&&it.length<=64})
  val overrides=config.getJSONObject("profiles");for(id in overrides.keys())require(id==overrides.getJSONObject(id).getString("id"))
  val profiles=profiles(config);require(profiles.size<=300)
  val map=profiles.associateBy{it.getString("id")};require(map.size==profiles.size)
  for(profile in profiles){
   require(profile.getString("kind") in setOf("SCENE","INDUSTRY")&&profile.getString("name").length in 1..40)
   require(profile.getString("goal").length<=2000&&profile.getJSONArray("terms").length()<=5000)
   require(strings(profile.getJSONArray("focus")).let{it.size<=30&&it.all{item->item.length<=500}})
   if(profile.has("pausedFocus"))require(strings(profile.getJSONArray("pausedFocus")).let{
    it.size<=30&&it.distinct().size==it.size&&it.all{item->item.isNotBlank()&&item.length<=500}
   })
   val terms=profile.getJSONArray("terms");for(i in 0 until terms.length()){
    val term=terms.getJSONObject(i);require(term.getString("word").let{it.isNotBlank()&&it.length<=64})
    require(term.optInt("priority") in -100..100);val aliases=strings(term.optJSONArray("aliases"));require(aliases.size<=20&&aliases.all{it.isNotBlank()&&it.length<=64})
    if(term.has("asrEnabled"))term.getBoolean("asrEnabled")
   }
   require(profile.getJSONObject("analysis").let{listOf("realtime","summary","tasks","people").all{key->it.has(key)&&it.getString(key).length<=2000}})
   if(profile.getString("id")=="scene-general")require(profile.getString("name")=="通用")
   var parent=profile.optString("parentId").takeUnless{it.isBlank()||it=="null"};val seen=mutableSetOf(profile.getString("id"))
   while(parent!=null){require(seen.add(parent)&&seen.size<=10){"行业父类循环或层级过深"};val next=map[parent]?:error("父类不存在");require(next.getString("kind")=="INDUSTRY");parent=next.optString("parentId").takeUnless{it.isBlank()||it=="null"}}
  }
  val selection=config.getJSONObject("selection");selection.getBoolean("smartScene");selection.getBoolean("smartIndustry");val main=selection.getString("mainScene");require(map[main]?.getString("kind")=="SCENE")
  val secondary=strings(selection.optJSONArray("secondaryScenes"));require(secondary.size<=2&&secondary.distinct().size==secondary.size&&main !in secondary&&secondary.all{map[it]?.getString("kind")=="SCENE"})
  val industries=strings(selection.optJSONArray("industries"));require(industries.distinct().size==industries.size&&industries.all{map[it]?.getString("kind")=="INDUSTRY"})
  val rules=rules(config);require(rules.size<=2000&&rules.map{it.id}.distinct().size==rules.size)
  val byRule=rules.associateBy{it.id};for(rule in rules){var at=rule;val seen=mutableSetOf(rule.id);while(at.overridesRuleId!=null){val parent=at.overridesRuleId!!;require(seen.add(parent)){"规则覆盖循环"};at=byRule[parent]?:error("被覆盖的规则不存在")}}
  rules.forEach{it.validate();if(it.scopeId.isNotBlank())require(map.containsKey(it.scopeId)){"规则作用域不存在"};if(it.layer==RuleLayer.SCENE)require(map[it.scopeId]?.getString("kind")=="SCENE");if(it.layer==RuleLayer.INDUSTRY)require(map[it.scopeId]?.getString("kind")=="INDUSTRY")}
  val custom=config.getJSONArray("userRules");for(i in 0 until custom.length())require(custom.getJSONObject(i).getString("layer")=="USER")
  context(config)
 }
 companion object {
  @Volatile private var instance:StrategyRepository?=null
  fun get(context:Context)=instance?:synchronized(this){instance?:StrategyRepository(context.applicationContext).also{instance=it}}
  fun strings(array:JSONArray?):List<String> = if(array==null)emptyList()else (0 until array.length()).map{array.getString(it)}
  fun parseRule(value:JSONObject)=StrategyRule(value.getString("id"),value.getString("name"),RuleLayer.valueOf(value.getString("layer")),value.optString("scopeId"),value.getString("topic"),strings(value.optJSONArray("any")),strings(value.optJSONArray("all")),strings(value.optJSONArray("exclude")),value.getString("message"),ReminderLevel.valueOf(value.optString("level","NORMAL")),ReminderChannel.valueOf(value.optString("channel","TEXT")),value.optInt("priority"),value.optBoolean("enabled",true),Approval.valueOf(value.optString("approval","APPROVED")),RuleEffect.valueOf(value.optString("effect","REMIND")),value.optString("overridesRuleId").takeUnless{it.isBlank()||it=="null"},value.optBoolean("requireFinal",true),value.optLong("cooldownMs",30000),value.optLong("ttlMs",90000),value.optInt("version",1),strings(value.optJSONArray("eventKeys")))
  fun ruleJson(rule:StrategyRule)=JSONObject().put("id",rule.id).put("name",rule.name).put("layer",rule.layer.name).put("scopeId",rule.scopeId).put("topic",rule.topic).put("any",JSONArray(rule.any)).put("all",JSONArray(rule.all)).put("exclude",JSONArray(rule.exclude)).put("message",rule.message).put("level",rule.level.name).put("channel",rule.channel.name).put("priority",rule.priority).put("enabled",rule.enabled).put("approval",rule.approval.name).put("effect",rule.effect.name).put("overridesRuleId",rule.overridesRuleId).put("requireFinal",rule.requireFinal).put("cooldownMs",rule.cooldownMs).put("ttlMs",rule.ttlMs).put("version",rule.version).put("eventKeys",JSONArray(rule.eventKeys))
  fun corpus(compiled:AsrCompilation):JSONObject{
   val context=JSONObject().put("hotwords",JSONArray(compiled.words.map{JSONObject().put("word",it)}))
   if(compiled.contextTexts.isNotEmpty())context.put("context_type","dialog_ctx").put("context_data",JSONArray(compiled.contextTexts.map{JSONObject().put("text",it)}))
   return JSONObject().put("context",context.toString())
  }
 }
}

object StrategySnapshots {
 fun write(context:Context,recording:String,epoch:String,origin:Long,snapshot:AsrStrategySnapshot,corpus:JSONObject)=OperationGate.shared{ synchronized(this){
  require(recording.matches(Regex("[a-fA-F0-9-]{36}")))
  if(cn.anran.aiassistant.direct.data.LocalStore.get(context).recordings().find(recording)==null)return@synchronized
  val folder=File(context.filesDir,"strategy-snapshots").apply{mkdirs()};val file=File(folder,"$recording.json")
  val root=if(file.exists())JSONObject(file.readText())else JSONObject().put("events",JSONArray())
  root.getJSONArray("events").put(JSONObject().put("epoch",epoch).put("origin",origin).put("revision",snapshot.revision).put("corpus",corpus).put("fileCorpus",snapshot.fileCompilation?.let{StrategyRepository.corpus(it)}?:corpus).put("configuration",JSONObject(snapshot.configuration)))
  val atomic=AtomicFile(file);val stream=atomic.startWrite()
  try{stream.write(root.toString().toByteArray());atomic.finishWrite(stream)}catch(error:Exception){atomic.failWrite(stream);throw error}
 }}
 @Synchronized fun corpus(context:Context,recording:String,at:Long):JSONObject?{
  require(recording.matches(Regex("[a-fA-F0-9-]{36}")))
  val file=File(context.filesDir,"strategy-snapshots/$recording.json")
  val saved=if(file.exists())file.readText() else cn.anran.aiassistant.direct.data.LocalStore.get(context)
   .maintenance().value(StrategySnapshotPolicy.importKey(recording)) ?: return null
  val events=JSONObject(saved).getJSONArray("events")
  // Old recordings retain their actual historical request, never today's settings.
  return StrategySnapshotPolicy.fileCorpus(events,at)
 }
}
