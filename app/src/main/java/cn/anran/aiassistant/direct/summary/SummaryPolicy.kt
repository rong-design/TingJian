package cn.anran.aiassistant.direct.summary
import cn.anran.aiassistant.direct.sheets.LibraryContext

import cn.anran.aiassistant.direct.domain.TaskPolicy
import cn.anran.aiassistant.direct.maintenance.JsonCanonical
import org.json.*
import java.security.MessageDigest

data class SummarySource(val recording:String,val id:String,val revision:Int,val text:String,val speaker:String?=null,val speakerEpoch:String?=null){
 fun json()=JSONObject().put("recording_id",recording).put("source_id",id).put("revision",revision).put("text",text).put("speaker",speaker).put("speaker_epoch",speakerEpoch)
}
data class SummaryCitation(val recording:String,val source:String,val revision:Int,val quote:String){fun json()=JSONObject().put("recording_id",recording).put("source_id",source).put("revision",revision).put("quote",quote)}
object SummaryPolicy {
 val fields=listOf("summary","decisions","open_questions","tasks","people")
 const val CONTRACT="logical-summary-v1"
 const val DEFAULT_REQUEST_LIMIT=40
 const val STANDARD_MAP_TURNS=20
 const val MAX_MAP_TURNS=48
 internal const val MAX_ITEMS_PER_FIELD=6
 internal const val PARTIAL="partial_evidence"
 internal fun resultLengthLimit(final:Boolean)=if(final)12000 else 4000
 internal fun resultItemLimit(final:Boolean)=if(final)24 else 12
 fun hash(text:String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
 fun encode(value:Any)=JsonCanonical.encode(value)
 fun sources(rows:List<SummarySource>)=JSONArray(rows.map{it.json()})
 private fun text(value:JSONObject,key:String,max:Int):String{val raw=value.get(key);require(raw is String&&raw.isNotBlank()&&raw.length<=max);return raw}
 private fun revision(value:JSONObject):Int{val raw=value.get("revision");require(raw is Int||raw is Long);return (raw as Number).toLong().also{require(it in 1..Int.MAX_VALUE)}.toInt()}
 fun parts(text:String):List<String>{val out=mutableListOf<String>();var start=0;while(start<text.length){var end=minOf(start+4000,text.length);if(end<text.length&&Character.isHighSurrogate(text[end-1])&&Character.isLowSurrogate(text[end]))end--;out+=text.substring(start,end);start=end};return out}
 fun split(recording:String,id:String,revision:Int,text:String):List<SummarySource>{require(revision>0);return if(text.length<=4000)listOf(SummarySource(recording,id,revision,text))else parts(text).mapIndexed{i,part->SummarySource(recording,"$id#part:$i",revision,part)}}
 @JvmOverloads fun chunks(sources:List<SummarySource>,maxTurns:Int=STANDARD_MAP_TURNS):List<List<SummarySource>>{val out=mutableListOf<List<SummarySource>>();var batch=mutableListOf<SummarySource>();var size=0
  require(maxTurns in STANDARD_MAP_TURNS..MAX_MAP_TURNS)
  for(source in sources){require(source.text.length<=4000);if(batch.isNotEmpty()&&(size+source.text.length>8000||batch.size>=maxTurns)){out+=batch;batch=mutableListOf();size=0};batch+=source;size+=source.text.length};if(batch.isNotEmpty())out+=batch;return out
 }
 fun batchesWithinBudget(sources:List<SummarySource>,remaining:Long):List<List<SummarySource>>{
  val standard=chunks(sources)
  return if(standard.size.toLong()*2>remaining)chunks(sources,MAX_MAP_TURNS)else standard
 }
 internal fun alignCompletedBatches(
  sources:List<SummarySource>,remaining:Long,completed:List<List<SummarySource>>
 ):List<List<SummarySource>>{
  val byFirst=completed.filter{it.isNotEmpty()}.associateBy{it.first()}
  val maxTurns=if(chunks(sources).size.toLong()*2>remaining)MAX_MAP_TURNS else STANDARD_MAP_TURNS
  val result=mutableListOf<List<SummarySource>>()
  var gapStart=0
  var index=0
  while(index<sources.size){
   val match=byFirst[sources[index]]
   val end=index+(match?.size?:0)
   if(match!=null&&end<=sources.size&&sources.subList(index,end)==match){
    result+=chunks(sources.subList(gapStart,index),maxTurns)
    result+=match
    index=end
    gapStart=end
   }else index++
  }
  result+=chunks(sources.subList(gapStart,sources.size),maxTurns)
  return result
 }
 fun citation(value:JSONObject):SummaryCitation{require(value.keys().asSequence().toSet()==setOf("recording_id","source_id","revision","quote"));return SummaryCitation(text(value,"recording_id",128),text(value,"source_id",512),revision(value),text(value,"quote",200))}
 fun citations(result:JSONObject):List<SummaryCitation> = fields.flatMap{field->val items=result.getJSONArray(field);(0 until items.length()).flatMap{i->val cites=items.getJSONObject(i).getJSONArray("citations");(0 until cites.length()).map{citation(cites.getJSONObject(it))}}}
 fun allowed(input:JSONObject):List<SummarySource>{
  val stage=text(input,"stage",16);require(stage in setOf("MAP","REDUCE","FINAL"))
  if(stage=="MAP"){require(input.keys().asSequence().toSet()==setOf("stage","sources"));val array=input.getJSONArray("sources");require(array.length() in 1..MAX_MAP_TURNS);return (0 until array.length()).map{val row=array.getJSONObject(it);val required=setOf("recording_id","source_id","revision","text");val keys=row.keys().asSequence().toSet()
   require(keys==required||keys==required+setOf("speaker","speaker_epoch"))
   SummarySource(text(row,"recording_id",128),text(row,"source_id",512),revision(row),text(row,"text",4000),
    if(row.has("speaker"))text(row,"speaker",512)else null,if(row.has("speaker_epoch"))text(row,"speaker_epoch",512)else null)}.also{require(it.sumOf{source->source.text.length}<=8000)}}
  require(input.keys().asSequence().toSet()==setOf("stage","nodes"));val nodes=input.getJSONArray("nodes");require(nodes.length() in 1..512);return (0 until nodes.length()).flatMap{val node=nodes.getJSONObject(it);require(node.keys().asSequence().toSet()==setOf("id","result"));text(node,"id",128);citations(node.getJSONObject("result"))}.map{SummarySource(it.recording,it.source,it.revision,it.quote)}
 }
 fun validate(result:JSONObject,input:JSONObject):Boolean=validationIssue(result,input)==null
 internal fun validationIssue(result:JSONObject,input:JSONObject,
  literalMatch:(text:String,quote:String)->Boolean={text,quote->quote in text},
  knownSources:List<SummarySource>?=null
 ):SummaryOutputIssue?{
  var issue=SummaryOutputIssue.FIELDS
  return try{
  val final=input.getString("stage")=="FINAL"
  val keys=result.keys().asSequence().toSet()-PARTIAL
  require(!result.has(PARTIAL)||isPartial(result))
  require(keys==fields.toSet()||(final&&keys==fields.toSet()+"title"&&(result.isNull("title")||result.opt("title") is String)))
  issue=SummaryOutputIssue.SIZE
  require(encode(result).length<=resultLengthLimit(final))
  issue=SummaryOutputIssue.INPUT
  val allowed=knownSources?:allowed(input);var count=0
  for(field in fields){
   issue=SummaryOutputIssue.FIELDS
   val items=result.getJSONArray(field)
   issue=SummaryOutputIssue.SIZE
   require(items.length()<=MAX_ITEMS_PER_FIELD);count+=items.length()
   for(i in 0 until items.length()){
    issue=SummaryOutputIssue.FIELDS
    val item=items.getJSONObject(i);require(item.keys().asSequence().toSet()==setOf("text","citations")+if(field=="tasks")setOf("owner_text","owner_quote","due_text","due_quote")else emptySet());text(item,"text",800)
    issue=SummaryOutputIssue.CITATION_FIELDS
    val array=item.getJSONArray("citations");require(array.length() in 1..if(field=="tasks")1 else 3);val cites=(0 until array.length()).map{citation(array.getJSONObject(it))};require(cites.distinct().size==cites.size)
    for(cite in cites){
     issue=SummaryOutputIssue.CITATION_SOURCE
     val sources=allowed.filter{it.recording==cite.recording&&it.id==cite.source&&it.revision==cite.revision}
     require(sources.isNotEmpty())
     issue=SummaryOutputIssue.CITATION_QUOTE
     require(sources.any{literalMatch(it.text,cite.quote)})
    }
    if(field=="tasks"){
     issue=SummaryOutputIssue.TASK_DETAIL
     val source=cites.single().quote
     fun detail(key:String):String?=if(item.isNull(key))null else text(item,key,200)
     require(TaskPolicy.literalDetailValid(detail("owner_text"),detail("owner_quote"),source,literalMatch)&&
      TaskPolicy.literalDetailValid(detail("due_text"),detail("due_quote"),source,literalMatch))
    }
   }
  }
  issue=SummaryOutputIssue.SIZE
  require(count<=resultItemLimit(final))
  null
  }catch(_:Exception){issue}
 }
 fun isPartial(result:JSONObject)=result.opt(PARTIAL)==true
 @JvmOverloads fun empty(partial:Boolean=false)=JSONObject().also{root->
  fields.forEach{root.put(it,JSONArray())}
  if(partial)root.put(PARTIAL,true)
 }
 fun current(result:JSONObject,lookup:(SummaryCitation)->Boolean)=runCatching{citations(result).all{lookup(it)}}.getOrDefault(false)
 /** Every non-final reduction group merges >=2 bounded nodes, apart from a carried tail. */
 fun groupNodes(nodes:List<JSONObject>):List<List<JSONObject>>{val groups=mutableListOf<List<JSONObject>>();var batch=mutableListOf<JSONObject>();var size=0
  for(node in nodes){val n=encode(node).length;require(n<=4500);if(batch.isNotEmpty()&&(size+n>12000||batch.size>=6)){groups+=batch;batch=mutableListOf();size=0};batch+=node;size+=n};if(batch.isNotEmpty())groups+=batch;return groups
 }
 fun requestId(logical:String,generation:Long,revision:Long,provider:String,model:String,policy:String,input:JSONObject):String {
  val candidate=runCatching{JSONObject(policy)}.getOrNull()
  val applicable=if(input.optString("stage")!="FINAL"&&candidate?.has(LibraryContext.LOCAL_KEY)==true)
   encode(LibraryContext.publicPolicy(candidate)) else policy
  val scoped=if(candidate?.has("person_context")==true)cn.anran.aiassistant.direct.domain.PersonContextPolicy.forSources(applicable,allowed(input).map{cn.anran.aiassistant.direct.domain.PersonContextSource(it.recording,it.id,it.revision)})else applicable
  return hash(listOf(CONTRACT,logical,generation,revision,provider,model,scoped,encode(input)).joinToString("|"))
 }
}
