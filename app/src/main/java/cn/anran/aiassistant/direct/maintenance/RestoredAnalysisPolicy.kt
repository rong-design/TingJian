package cn.anran.aiassistant.direct.maintenance
import org.json.*
import cn.anran.aiassistant.direct.strategy.LiveAnalysis
import cn.anran.aiassistant.direct.strategy.AnalysisSource
import cn.anran.aiassistant.direct.project.EvidenceEvents
/** Imported analysis remains reviewable history; only bounded, grounded shapes may be rendered. */
data class RestoredSource(val revision:Long,val text:String,val visible:Boolean)
object RestoredAnalysisPolicy {
 fun current(sources:String,lookup:(String)->RestoredSource?):Boolean=runCatching{
  val array=JSONArray(sources);require(array.length() in 1..20)
  (0 until array.length()).all{index->val item=array.getJSONObject(index);val id=BackupManifest.text(item,"id",512);val actual=lookup(id.substringBefore("#part:"))?:return@all false
   val expected=if(id.contains("#part:")){val part=id.substringAfter("#part:").toIntOrNull();if(part==null||part<0)null else actual.text.chunked(4000).getOrNull(part)}else actual.text
   actual.visible&&actual.revision==BackupManifest.integer(item,"revision")&&expected==BackupManifest.text(item,"text",4000)
  }
 }.getOrDefault(false)
 fun safe(result:String,sources:String):Boolean=runCatching{
  val input=JSONArray(sources);require(input.length() in 1..20);var chars=0
  val map=(0 until input.length()).associate{val row=input.getJSONObject(it);val id=BackupManifest.text(row,"id",512);val text=BackupManifest.text(row,"text",4000);chars+=text.length;id to (BackupManifest.integer(row,"revision",1,Int.MAX_VALUE.toLong()) to text)};require(chars<=8000&&map.size==input.length())
  val root=JSONObject(result);val fields=setOf("alerts","keypoints","summary","tasks","people","rule_candidates");require(BackupManifest.keys(root).containsAll(fields)&&BackupManifest.keys(root).all{it in fields||it=="context_candidates"||it==EvidenceEvents.KEY})
  if(root.has(EvidenceEvents.KEY)){
   val events=root.getJSONArray(EvidenceEvents.KEY)
   val refs=map.map{(id,value)->AnalysisSource(id,value.first.toInt(),value.second)}
   require(events.length() in 1..2&&EvidenceEvents.verified(events,refs,map.keys).length()==events.length())
  }
  for(field in fields){val array=root.getJSONArray(field);require(array.length()<=12);for(i in 0 until array.length()){
   val row=array.getJSONObject(i);val text=BackupManifest.text(row,"text",1200);require(text.isNotBlank());BackupManifest.text(row,"topic",80);require(BackupManifest.text(row,"level") in setOf("NORMAL","IMPORTANT","URGENT"))
   val source=map[BackupManifest.text(row,"source_id",512)]?:error("SOURCE_MISSING");require(BackupManifest.integer(row,"revision")==source.first);val quote=BackupManifest.text(row,"quote",4000);require(quote.isNotBlank()&&source.second.contains(quote))
   if(field=="keypoints"&&row.has("related_sources"))require(LiveAnalysis.evidence(row).all{reference->
    map[reference.sourceId]?.let{it.first==reference.revision.toLong()&&reference.quote in it.second}==true
   })
  }}
  root.optJSONArray("context_candidates")?.let{require(it.length()<=4)};true
 }.getOrDefault(false)
}
