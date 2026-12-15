package cn.anran.aiassistant.direct.strategy

import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_STRATEGY_BYTES=512*1024

internal object ProfileTermEditor {
 private val escapes=Regex("""\\([\\|rn])""")

 fun display(terms:JSONArray):String=entries(terms).joinToString("\n",transform=::displayLine)

 private fun displayLine(term:JSONObject):String=
  (listOf(term.getString("word"))+StrategyRepository.strings(term.optJSONArray("aliases")))
   .joinToString(" | "){it.replace("\\","\\\\").replace("|","\\|").replace("\r","\\r").replace("\n","\\n")}

 fun save(original:JSONArray,text:String,bulkEnabled:Boolean?,newEnabled:Boolean):JSONArray {
  if(text==display(original)){
   val copy=JSONArray(original.toString())
   if(bulkEnabled!=null)entries(copy).forEach{it.put("asrEnabled",bulkEnabled)}
   return copy
  }
  val rows=entries(original)
  val lines=text.lineSequence().filter{it.isNotBlank()}.toList()
  val exact=rows.indices.groupBy{displayLine(rows[it])}.mapValues{ArrayDeque(it.value)}
  val matched=lines.map{exact[it]?.removeFirstOrNull()}
  val used=matched.filterNotNull().toSet()
  val available=rows.indices.filterNot{it in used}.groupBy{rows[it].getString("word")}.mapValues{ArrayDeque(it.value)}
  val edited=lines.mapIndexed{index,line->
   val originalIndex=matched[index]
   if(originalIndex!=null){
    val term=JSONObject(rows[originalIndex].toString())
    if(bulkEnabled!=null)term.put("asrEnabled",bulkEnabled)
    term
   }else{
    val parts=parse(line)
    val word=parts.firstOrNull().orEmpty()
    val saved=available[word]?.removeFirstOrNull()?.let{rows[it]}
    val term=saved?.let{JSONObject(it.toString())}?:JSONObject().put("word",word).put("priority",0)
    term.put("aliases",JSONArray(parts.drop(1)))
    term.put("asrEnabled",bulkEnabled?:saved?.optBoolean("asrEnabled",true)?:newEnabled)
   }
  }
  return JSONArray(edited)
 }

 private fun parse(line:String):List<String> {
  val parts=mutableListOf<String>()
  var start=0
  var index=0
  while(index<line.length){
   val char=line[index++]
   val next=line.getOrNull(index)
   when {
    char=='\\'&&next!=null&&next in "\\|rn"->index++
    char=='|'->{parts+=line.substring(start,index-1);start=index}
   }
  }
  parts+=line.substring(start)
  return parts.map{raw->
   escapes.replace(raw.trim()){match->when(val escaped=match.groupValues[1]){
    "r"->"\r"
    "n"->"\n"
    else->escaped
   }}
  }.filter{it.isNotBlank()}
 }

 fun validateImport(profiles:JSONObject){
  for(id in profiles.keys())for(term in entries(profiles.getJSONObject(id).getJSONArray("terms"))){
   require(term.get("word") is String)
   if(term.has("priority")){
    val value=(term.get("priority") as? Number)?.toDouble()
    require(value!=null&&value in -100.0..100.0&&value%1==0.0)
   }
   if(term.has("aliases")){
    val aliases=term.getJSONArray("aliases")
    require((0 until aliases.length()).all{aliases.get(it) is String})
   }
   if(term.has("asrEnabled"))require(term.get("asrEnabled") is Boolean)
  }
 }

 fun portableConfiguration(saved:String):String {
  val copy=JSONObject(saved)
  val profiles=copy.getJSONObject("profiles")
  for(id in profiles.keys())for(term in entries(profiles.getJSONObject(id).getJSONArray("terms"))){
   term.put("word",term.getString("word"))
   if(term.has("priority"))term.put("priority",term.optInt("priority"))
   if(term.has("aliases")){
    val aliases=StrategyRepository.strings(term.optJSONArray("aliases"))
    if(aliases.isEmpty())term.remove("aliases") else term.put("aliases",JSONArray(aliases))
   }
   if(term.has("asrEnabled"))term.put("asrEnabled",term.optBoolean("asrEnabled",true))
  }
  return copy.toString().also{require(it.toByteArray().size<=MAX_STRATEGY_BYTES){"策略配置超出可导入大小"}}
 }

 private fun entries(terms:JSONArray):List<JSONObject> = (0 until terms.length()).map{terms.getJSONObject(it)}
}
