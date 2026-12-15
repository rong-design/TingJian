package cn.anran.aiassistant.direct.strategy

import java.security.MessageDigest

data class CooldownEvidence(val quote:String,val configRevision:Long)
object UrgentEventPolicy {
 fun groups(lines:List<String>):List<List<String>> {
  require(lines.size<=20)
  val result=lines.map{line->line.split('|').map{LocalRuleEngine.normalize(it).trim()}.also{group->require(group.size in 1..8&&group.all{it.isNotBlank()&&it.length<=64}&&group.distinct().size==group.size)}}
  val aliases=result.flatten();require(aliases.distinct().size==aliases.size)
  return result
 }
 /** A topic gets one explicit highest-priority recipe. No model-invented event ID. */
 fun recipe(rules:List<StrategyRule>,context:StrategyContext,topic:String):List<List<String>> {
  val effective=RuleInheritance.resolve(rules,context);val key=RuleInheritance.topic(topic)
  if(key in effective.disabledTopics)return emptyList()
  val applicable=effective.active.filter{RuleInheritance.topic(it.topic)==key}
  val rank=applicable.maxOfOrNull{context.rank(it)}?:return emptyList();val top=applicable.filter{context.rank(it)==rank}
  if(top.any{it.level!=ReminderLevel.URGENT||it.effect!=RuleEffect.REMIND||it.eventKeys.isEmpty()})return emptyList()
  return top.map{groups(it.eventKeys)}.distinct().singleOrNull()?:emptyList()
 }
 private fun matches(text:String,alias:String):Boolean {
  fun ascii(c:Char)=c in 'a'..'z'||c in '0'..'9'||c=='_'
  fun numeric(c:Char)=c in '0'..'9'||c in "零〇一二三四五六七八九十百千万两"
  var at=text.indexOf(alias)
  while(at>=0){val before=text.getOrNull(at-1);val after=text.getOrNull(at+alias.length)
   val left=before==null||!((ascii(alias.first())&&ascii(before))||(numeric(alias.first())&&numeric(before)))
   val right=after==null||!(ascii(alias.last())&&ascii(after))
   if(left&&right)return true
   at=text.indexOf(alias,at+1)
  };return false
 }
 fun key(quote:String,recipe:List<List<String>>):String? {
  val text=LocalRuleEngine.normalize(quote);val matched=recipe.filter{group->group.any{matches(text,it)}}
  val group=matched.singleOrNull()?:return null
  return MessageDigest.getInstance("SHA-256").digest(group.sorted().joinToString("|").toByteArray()).joinToString(""){"%02x".format(it)}
 }
 /** Unknown/ambiguous evidence, changed config, or a bounded scan overflow never bypasses. */
 fun independent(level:String,quote:String,history:List<CooldownEvidence>,recipe:List<List<String>>,revision:Long):Boolean {
  if(level!="URGENT"||history.isEmpty()||history.size>200)return false
  val current=key(quote,recipe)?:return false
  return history.all{it.configRevision==revision&&key(it.quote,recipe)?.let{old->old!=current}==true}
 }
}
