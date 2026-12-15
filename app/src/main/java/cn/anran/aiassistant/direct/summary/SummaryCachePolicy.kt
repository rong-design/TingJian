package cn.anran.aiassistant.direct.summary
import cn.anran.aiassistant.direct.data.LogicalSummaryRequest
import org.json.JSONObject

data class SummaryCacheEvidence(val id:String,val provider:String,val state:String,val input:String,val output:String)
data class SummaryCacheDecision(val reuseId:String?=null,val output:String?=null,val previousUnknown:Boolean=false)
object SummaryCachePolicy {
 internal fun restore(request:LogicalSummaryRequest,cached:SummaryCacheDecision):LogicalSummaryRequest? =
  cached.output?.let{request.copy(state="COMPLETE",output=it,error="LOCAL_REUSE_OF_${cached.reuseId}")}

 /** When the first pending map misses the cache, later maps can still have valid local results. */
 internal fun recoverLaterMaps(requests:List<LogicalSummaryRequest>,firstId:String,
  lookup:(LogicalSummaryRequest)->SummaryCacheDecision):List<Pair<LogicalSummaryRequest,LogicalSummaryRequest>> =
  requests.mapNotNull{request->
   if(request.id==firstId||request.kind!="MAP"||request.state!="PREPARED")null
   else restore(request,lookup(request))?.let{request to it}
  }

 fun choose(logical:String,generation:Long,revision:Long,model:String,policy:String,input:JSONObject,candidates:List<SummaryCacheEvidence>):SummaryCacheDecision {
  val canonical=SummaryPolicy.encode(input)
  val same=candidates.filter{it.input==canonical&&it.id==SummaryPolicy.requestId(logical,generation,revision,it.provider,model,policy,input)}
  val complete=same.firstOrNull{it.state=="COMPLETE"&&runCatching{SummaryPolicy.validate(JSONObject(it.output),input)}.getOrDefault(false)}
  if(complete!=null)return SummaryCacheDecision(complete.id,complete.output)
  return SummaryCacheDecision(previousUnknown=same.any{it.state in setOf("UNKNOWN","SUBMITTING")})
 }
}
