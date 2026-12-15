package cn.anran.aiassistant.direct.capture

import org.json.JSONArray
import org.json.JSONObject

data class RememberedInput(val key:String,val label:String)
/** Priorities are local routing requests, never permission or proof of an actual microphone. */
object InputPriorityPolicy {
 private val pattern=Regex("(?:wired|usb|bluetooth):[0-9a-f]{64}")
 fun persistent(choice:InputChoice,endpoints:List<InputEndpoint>)=choice.key!="builtin"&&choice.key!=InputPolicy.SYSTEM&&endpoints.any{it.address.isNotBlank()&&InputPolicy.key(it)==choice.key}
 fun encode(rows:List<RememberedInput>):String {
  require(rows.size<=32&&rows.map{it.key}.distinct().size==rows.size)
  return JSONArray(rows.map{require(pattern.matches(it.key)&&it.label.isNotBlank()&&it.label.length<=160&&it.label.none(Char::isISOControl));JSONObject().put("key",it.key).put("label",it.label)}).toString()
 }
 fun decode(text:String):List<RememberedInput>{require(text.toByteArray(Charsets.UTF_8).size<=20000);val a=JSONArray(text);require(a.length()<=32);return (0 until a.length()).map{val o=a.getJSONObject(it);require(o.keys().asSequence().toSet()==setOf("key","label"));RememberedInput(o.getString("key"),o.getString("label"))}.also{encode(it)}}
 fun choose(preferred:String,priority:List<RememberedInput>,available:List<InputChoice>,rejected:Set<String> =emptySet()):String {
  val keys=available.map{it.key}.toSet()-rejected-InputPolicy.SYSTEM
  if(preferred!=InputPolicy.SYSTEM&&preferred in keys)return preferred
  return priority.firstOrNull{it.key in keys}?.key?:"builtin".also{require(it in keys){"PHONE_MIC_UNAVAILABLE"}}
 }
 fun promote(rows:List<RememberedInput>,choice:RememberedInput)=(listOf(choice)+rows.filter{it.key!=choice.key}).take(32).also{encode(it)}
 fun move(rows:List<RememberedInput>,key:String,delta:Int):List<RememberedInput>{require(delta in setOf(-1,1));val index=rows.indexOfFirst{it.key==key};require(index>=0);val target=(index+delta).coerceIn(0,rows.lastIndex);return rows.toMutableList().apply{add(target,removeAt(index))}}
}
