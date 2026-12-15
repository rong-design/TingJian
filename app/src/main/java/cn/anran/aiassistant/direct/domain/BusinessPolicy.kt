package cn.anran.aiassistant.direct.domain

import java.text.Normalizer
import java.time.LocalDate

object PersonGraph {
 /** Edges preserve original identities/samples. Unlinking an edge restores provenance. */
 fun resolve(id:String,parents:Map<String,String?>):String{
  var at=id;val seen=mutableSetOf<String>()
  while(true){require(seen.add(at)&&seen.size<=128){"人物合并链循环或过深"};val parent=parents[at]?:return at;require(parent in parents){"合并目标不存在"};at=parent}
 }
 fun mayMerge(from:String,to:String,parents:Map<String,String?>):Boolean = runCatching{from!=to&&from in parents&&to in parents&&resolve(from,parents)==from&&resolve(to,parents)==to}.getOrDefault(false)
 fun members(id:String,parents:Map<String,String?>):Set<String>{val root=resolve(id,parents);return parents.keys.filter{resolve(it,parents)==root}.toSet()}
}
object TaskPolicy {
 fun validZoneTag(value:String)=value.length in 1..80&&value.matches(Regex("[A-Za-z0-9_+./:-]+"))&&!value.contains("..")&&!value.startsWith("/")
 val statuses=listOf("TODO","DOING","DONE")
 fun normalized(text:String)=Normalizer.normalize(text,Normalizer.Form.NFKC).trim().lowercase(java.util.Locale.ROOT).replace(Regex("\\s+")," ")
 fun validate(title:String,owner:String?,dueDate:String?,status:String,notes:String){
  require(title.isNotBlank()&&title.length<=300&&owner.orEmpty().length<=120&&notes.length<=4000&&status in statuses)
  if(dueDate!=null){require(dueDate.matches(Regex("\\d{4}-\\d{2}-\\d{2}")));LocalDate.parse(dueDate)}
 }
 fun literalDetailValid(value:String?,quote:String?,source:String,
  literalMatch:(text:String,quote:String)->Boolean={text,excerpt->excerpt in text}
 )=if(value==null)quote==null else value.isNotBlank()&&value.length<=100&&!quote.isNullOrBlank()&&literalMatch(source,quote)&&literalMatch(quote,value)
}
object SearchPolicy {
 fun like(text:String)="%"+text.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%"
}
