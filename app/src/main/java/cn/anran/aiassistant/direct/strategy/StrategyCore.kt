package cn.anran.aiassistant.direct.strategy

import org.json.JSONObject
import java.text.Normalizer

enum class RuleLayer(val order:Int){GENERAL(0),INDUSTRY(1),SCENE(2),USER(3)}
enum class ReminderLevel { NORMAL, IMPORTANT, URGENT }
enum class ReminderChannel { TEXT, HAPTIC, PRIVATE_AUDIO }
enum class RuleEffect { REMIND, SUPPRESS }
enum class Approval { BUILTIN_REFERENCE, APPROVED, PENDING, REJECTED }
data class StrategyRule(
 val id:String,val name:String,val layer:RuleLayer,val scopeId:String="",val topic:String,
 val any:List<String> = emptyList(),val all:List<String> = emptyList(),val exclude:List<String> = emptyList(),
 val message:String,val level:ReminderLevel=ReminderLevel.NORMAL,val channel:ReminderChannel=ReminderChannel.TEXT,
 val priority:Int=0,val enabled:Boolean=true,val approval:Approval=Approval.APPROVED,
 val effect:RuleEffect=RuleEffect.REMIND,val overridesRuleId:String?=null,val requireFinal:Boolean=true,
 val cooldownMs:Long=30000,val ttlMs:Long=90000,val version:Int=1,val eventKeys:List<String> = emptyList()
){
 fun validate(){
  require(id.isNotBlank()&&id.length<=128&&name.isNotBlank()&&name.length<=80&&topic.isNotBlank()&&topic.length<=80&&message.isNotBlank()&&message.length<=1200&&scopeId.length<=128)
  require(priority in -100..100&&version>=1&&cooldownMs in 0..3600000&&ttlMs in 1000..3600000)
  require(any.isNotEmpty()||all.isNotEmpty());require(any.size+all.size+exclude.size<=60)
  require((any+all+exclude).all{it.isNotBlank()&&it.length<=64})
  require(overridesRuleId!=id)
  UrgentEventPolicy.groups(eventKeys)
 }
}
data class StrategyContext(val mainScene:String,val secondaryScenes:List<String> = emptyList(),val industries:Map<String,Int> = emptyMap()){
 init{require(secondaryScenes.size<=2&&secondaryScenes.distinct().size==secondaryScenes.size&&mainScene !in secondaryScenes)}
 fun applies(rule:StrategyRule)=when(rule.layer){
  RuleLayer.GENERAL->true
  RuleLayer.SCENE->rule.scopeId==mainScene||rule.scopeId in secondaryScenes
  RuleLayer.INDUSTRY->rule.scopeId in industries
  RuleLayer.USER->rule.scopeId.isBlank()||rule.scopeId==mainScene||rule.scopeId in secondaryScenes||rule.scopeId in industries
 }
 fun rank(rule:StrategyRule):Int{
  val specificity=when(rule.layer){RuleLayer.SCENE->if(rule.scopeId==mainScene)20 else 10;RuleLayer.INDUSTRY->industries[rule.scopeId]?:0;RuleLayer.USER->if(rule.scopeId.isBlank())0 else 1;else->0}
  return rule.layer.order*100000+specificity*1000+rule.priority
 }
}
data class SourceText(val id:String,val text:String,val revision:Int,val final:Boolean,val historical:Boolean=false)
data class RuleMatch(val rule:StrategyRule,val source:SourceText,val evidence:String)
data class RuleConflict(val topic:String,val ruleIds:List<String>)
data class RuleEvaluation(val reminders:List<RuleMatch>,val suppressed:List<RuleMatch>,val conflicts:List<RuleConflict>,val excludedByCondition:List<String>,val shadowed:List<RuleMatch> = emptyList())

data class EffectiveRules(val active:List<StrategyRule>,val maskedIds:Set<String>,val disabledTopics:Set<String>)
/** One resolution for deterministic execution and model context. Pending rules never mask. */
object RuleInheritance {
 fun topic(value:String)=LocalRuleEngine.normalize(value).trim()
 fun resolve(rules:List<StrategyRule>,context:StrategyContext):EffectiveRules {
  val applicable=rules.filter{it.approval in setOf(Approval.APPROVED,Approval.BUILTIN_REFERENCE)&&context.applies(it)}
  val masked=applicable.filter{it.layer==RuleLayer.USER}.mapNotNull{it.overridesRuleId}.toSet()
  val byId=rules.associateBy{it.id}
  val disabled=applicable.filter{it.layer==RuleLayer.USER&&!it.enabled&&it.overridesRuleId!=null&&it.id !in masked}.flatMap{rule->
   // An edited topic must not revive the original disabled topic in AI output.
   val topics=mutableSetOf(topic(rule.topic));val seen=mutableSetOf(rule.id);var at=rule.overridesRuleId
   while(at!=null&&seen.add(at)){val parent=byId[at]?:break;topics+=topic(parent.topic);at=parent.overridesRuleId};topics
  }.toSet()
  return EffectiveRules(applicable.filter{it.enabled&&it.id !in masked},masked,disabled)
 }
}

object LocalRuleEngine {
 fun normalize(value:String)=Normalizer.normalize(value,Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT).replace(Regex("\\s+")," ")
 fun evaluate(rules:List<StrategyRule>,context:StrategyContext,source:SourceText):RuleEvaluation{
  require(source.text.length<=100000&&source.revision>0);require(rules.size<=2000)
  val active=RuleInheritance.resolve(rules,context).active
  val clauses=source.text.split(Regex("[，,。！？!?；;\\n]" )).map{it.trim()}.filter{it.isNotBlank()}
  val matches=mutableListOf<RuleMatch>();val excluded=mutableListOf<String>()
  for(rule in active){
   if(!source.final&&rule.requireFinal)continue
   rule.validate()
   val evidence=clauses.firstOrNull{clause->
    val text=normalize(clause)
    val any=rule.any.isEmpty()||rule.any.any{text.contains(normalize(it))}
    val all=rule.all.all{text.contains(normalize(it))}
    any&&all&&rule.exclude.none{text.contains(normalize(it))}
   }
   if(evidence!=null)matches+=RuleMatch(rule,source,evidence)else excluded+=rule.id
  }
  val reminders=mutableListOf<RuleMatch>();val suppressed=mutableListOf<RuleMatch>();val conflicts=mutableListOf<RuleConflict>();val shadowed=mutableListOf<RuleMatch>()
  for((topic,group) in matches.groupBy{RuleInheritance.topic(it.rule.topic)}){
   val rank=group.maxOf{context.rank(it.rule)};val top=group.filter{context.rank(it.rule)==rank}
   shadowed+=group.filter{context.rank(it.rule)<rank}
   val alternatives=top.map{listOf(it.rule.effect,it.rule.message,it.rule.level,it.rule.channel)}.distinct()
   if(alternatives.size>1){conflicts+=RuleConflict(topic,top.map{it.rule.id});continue}
   val chosen=top.minBy{it.rule.id}
   if(chosen.rule.effect==RuleEffect.SUPPRESS)suppressed+=chosen else reminders+=chosen
  }
  return RuleEvaluation(reminders.sortedByDescending{it.rule.level.ordinal},suppressed,conflicts,excluded,shadowed)
 }
}

enum class DeliveryDecision { DROP, HISTORY_ONLY, PREVIEW_ONLY, TEXT_ONLY, HAPTIC, PRIVATE_AUDIO }
data class DeliveryConditions(val nowElapsed:Long,val createdElapsed:Long,val lastShownElapsed:Long?=null,val sourceRevisionCurrent:Boolean=true,val generationCurrent:Boolean=true,val safePrivateRoute:Boolean=false,val audioFocus:Boolean=false,val systemAllowsSound:Boolean=false,val userSpeaking:Boolean=false,val urgentMayInterrupt:Boolean=false,val privateAudioEnabled:Boolean=false,val independentUrgentEvent:Boolean=false)
object ReminderDelivery {
 fun decide(match:RuleMatch,conditions:DeliveryConditions):DeliveryDecision {
  val rule=match.rule
  if(!conditions.generationCurrent||!conditions.sourceRevisionCurrent||conditions.nowElapsed<conditions.createdElapsed||conditions.nowElapsed-conditions.createdElapsed>=rule.ttlMs)return DeliveryDecision.DROP
  if(match.source.historical)return DeliveryDecision.HISTORY_ONLY
  if(!match.source.final)return DeliveryDecision.PREVIEW_ONLY
  if(conditions.lastShownElapsed?.let{conditions.nowElapsed>=it&&conditions.nowElapsed-it<rule.cooldownMs}==true&&!(rule.level==ReminderLevel.URGENT&&conditions.independentUrgentEvent))return DeliveryDecision.DROP
  if(rule.channel==ReminderChannel.HAPTIC)return DeliveryDecision.HAPTIC
  val maySpeak=!conditions.userSpeaking||(rule.level==ReminderLevel.URGENT&&conditions.urgentMayInterrupt)
  if(rule.channel==ReminderChannel.PRIVATE_AUDIO&&conditions.privateAudioEnabled&&conditions.safePrivateRoute&&conditions.audioFocus&&conditions.systemAllowsSound&&maySpeak)return DeliveryDecision.PRIVATE_AUDIO
  return DeliveryDecision.TEXT_ONLY
 }
}

data class StrategyTerm(val word:String,val localPriority:Int=0,val aliases:List<String> = emptyList(),val asrEnabled:Boolean=true)
enum class AsrTarget { REALTIME_TWO_PASS, FILE }
data class AsrCompilation(val words:List<String>,val preferredFirstPass:List<String>,val contextTexts:List<String>,val omittedWords:List<String>,val warnings:List<String>,val target:AsrTarget=AsrTarget.REALTIME_TWO_PASS,val disabledWords:List<String> = emptyList())
object TermPriority {
 fun profile(kind:String,mainScene:Boolean,depth:Int,userEdited:Boolean,priority:Int):Int {
  require(kind in setOf("SCENE","INDUSTRY")&&depth in 0..9&&priority in -100..100)
  return (if(userEdited)50000 else 0)+(if(kind=="SCENE")if(mainScene)30000 else 20000 else 10000+depth*1000)+priority
 }
}
object AsrContextCompiler {
 private const val REALTIME_WORD_WIRE_BYTES=32*1024
 private data class RankedWord(val value:String,val priority:Int,val enabled:Boolean,val canonical:Boolean,val position:Int)

 private fun resolve(terms:List<StrategyTerm>):List<RankedWord>{
  val resolved=linkedMapOf<String,RankedWord>()
  val precedence=compareByDescending<RankedWord>{it.priority}.thenBy{it.enabled}.thenByDescending{it.canonical}
  var position=0
  for(term in terms){
   (listOf(term.word)+term.aliases).forEachIndexed{index,word->
    val clean=word.trim()
    if(clean.isBlank()||clean.length>64)return@forEachIndexed
    val key=LocalRuleEngine.normalize(clean).trim()
    val candidate=RankedWord(clean,term.localPriority,term.asrEnabled,index==0,position++)
    val previous=resolved[key]
    if(previous==null||precedence.compare(candidate,previous)<0)resolved[key]=candidate
   }
  }
  return resolved.values.sortedWith(compareByDescending<RankedWord>{it.canonical}.thenByDescending{it.priority}.thenBy{it.position})
 }

 /** Byte budgets are conservative local planning bounds, not a vendor tokenizer. */
 fun compile(orderedTerms:List<StrategyTerm>,background:String,recentFinalNewestFirst:List<String>,maxWords:Int=200,target:AsrTarget=AsrTarget.REALTIME_TWO_PASS):AsrCompilation {
  require(maxWords in 1..5000)
  val resolved=resolve(orderedTerms)
  val selected=mutableListOf<String>()
  val omitted=mutableListOf<String>()
  val disabled=resolved.filterNot{it.enabled}.map{it.value}
  var remainingWire=REALTIME_WORD_WIRE_BYTES
  for(term in resolved){
   if(!term.enabled)continue
   // context is serialized into a JSON string, so escaped characters are counted twice.
   val bytes=if(target==AsrTarget.REALTIME_TWO_PASS)JSONObject.quote(JSONObject.quote(term.value)).toByteArray().size+24 else 0
   if(selected.size>=maxWords||bytes>remainingWire)omitted+=term.value
   else{selected+=term.value;remainingWire-=bytes}
  }
  var fastBytes=0;val fast=selected.takeWhile{word->(fastBytes+word.toByteArray().size<=80).also{if(it)fastBytes+=word.toByteArray().size}}
  // Endpoint-specific local byte budgets; neither is a provider token count.
  val budget=if(target==AsrTarget.FILE)400 else 600
  val reservedBackground=if(background.isNotBlank())minOf(200,budget/2)else 0
  val contexts=mutableListOf<String>();var remaining=budget-reservedBackground
  fun add(value:String,limit:Int=200){
   if(value.isBlank()||remaining<=0)return
   val out=StringBuilder();var used=0
   for(point in value.codePoints().toArray()){val text=String(Character.toChars(point));val bytes=text.toByteArray().size;if(used+bytes>minOf(remaining,limit))break;out.append(text);used+=bytes}
   if(out.isNotEmpty()){contexts+=out.toString();remaining-=used}
  }
  // Reserve useful domain background while serializing actual newest turns first.
  recentFinalNewestFirst.take(2).forEach{add(it)};if(background.isNotBlank()){remaining=reservedBackground;add(background)}
  val warnings=mutableListOf("本机UTF-8字节预算不是官方token计数，也不保证云端全部采用")
  if(target==AsrTarget.REALTIME_TWO_PASS)warnings+="实时首遍热词与上下文共享100 tokens截断；此处前缀只表示排序，非首遍生效清单。二遍另按其接口限制处理"
  else warnings+="文件接口上下文上限500 tokens；与通用最佳实践的800 tokens不可互换。最多200词是本版选词上限，非厂商容量"
  if(omitted.isNotEmpty())warnings+="部分热词超出本机数量或请求体预算，已保留在配置中"
  if(target==AsrTarget.REALTIME_TWO_PASS&&fast.size<selected.size)warnings+="靠后热词主要供二遍参考，首遍可能被厂商截断"
  if(contexts.joinToString("").length<(recentFinalNewestFirst.take(2)+background).joinToString("").length)warnings+="背景/历史已按本机保守预算裁剪"
  return AsrCompilation(selected,fast,contexts,omitted,warnings,target,disabled)
 }
}
