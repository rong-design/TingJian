package cn.anran.aiassistant.direct.strategy

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Select the recorded sample-bound policy, never current user settings on retry. */
object StrategySnapshotPolicy {
 fun importKey(recording:String)="import-asr-snapshot:$recording"
 internal fun ids(snapshot:JSONObject,key:String):Set<String>{
  val array=snapshot.optJSONArray(key)?:return emptySet()
  return (0 until array.length()).mapNotNullTo(linkedSetOf()){(array.opt(it) as? String)?.takeIf(String::isNotBlank)}
 }
 fun forImport(revision:Long,corpus:JSONObject):JSONObject {
  val event=JSONObject().put("origin",0).put("epoch","import").put("revision",revision).put("fileCorpus",corpus)
  return JSONObject().put("events",JSONArray().put(event))
 }
 fun fileCorpus(events:JSONArray,at:Long):JSONObject? {
  require(at>=0)
  val event=(0 until events.length()).map{events.getJSONObject(it)}.filter{it.getLong("origin")<=at}.sortedBy{it.getLong("origin")}.lastOrNull()?:return null
  if(!event.has("fileCorpus"))return event.getJSONObject("corpus")
  val corpus=event.getJSONObject("fileCorpus")
  val serializedContext=corpus.get("context") as String
  require('\u0000' !in serializedContext)
  val tokens=JSONTokener(serializedContext)
  val context=tokens.nextValue() as JSONObject
  while(tokens.more())require(tokens.next() in " \t\r\n")
  val hotwords=context.getJSONArray("hotwords")
  require((0 until hotwords.length()).all{hotwords.getJSONObject(it).get("word") is String})
  if(context.has("context_type")||context.has("context_data")){
   require(context.opt("context_type")=="dialog_ctx")
   val data=context.getJSONArray("context_data")
   require((0 until data.length()).all{data.getJSONObject(it).get("text") is String})
  }
  return JSONObject(corpus.toString()).put("context",context.toString())
 }
}
