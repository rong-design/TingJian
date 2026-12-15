package cn.anran.aiassistant.direct.strategy

data class AnalysisSource(val id:String,val revision:Int,val text:String)
data class EvidenceCandidate(val text:String,val sourceId:String,val revision:Int,val quote:String)
object AnalysisPolicy {
 fun evidenceValid(item:EvidenceCandidate,sources:List<AnalysisSource>):Boolean = item.text.isNotBlank()&&item.text.length<=1200&&item.quote.isNotBlank()&&sources.any{it.id==item.sourceId&&it.revision==item.revision&&it.text.contains(item.quote)}
 fun current(original:List<AnalysisSource>,now:List<AnalysisSource>)=original.all{source->now.any{it.id==source.id&&it.revision==source.revision&&it.text==source.text}}
 /** Whole evidence turns are preserved; long individual turns are split by callers explicitly. */
 fun chunks(sources:List<AnalysisSource>,maxChars:Int=8000,maxTurns:Int=20):List<List<AnalysisSource>>{
  require(maxChars>0&&maxTurns>0);val result=mutableListOf<List<AnalysisSource>>();var chunk=mutableListOf<AnalysisSource>();var length=0
  for(source in sources){require(source.text.length<=maxChars){"单话轮过长，需先显式分片"};if(chunk.isNotEmpty()&&(length+source.text.length>maxChars||chunk.size>=maxTurns)){result+=chunk;chunk=mutableListOf();length=0};chunk+=source;length+=source.text.length}
  if(chunk.isNotEmpty())result+=chunk;return result
 }
}
