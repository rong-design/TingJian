package cn.anran.aiassistant.direct.strategy

/** Classification is an evidence-linked proposal, never an authority or identity inference. */
data class ContextCandidate(val kind:String,val profileId:String,val sourceId:String,val revision:Int,val quote:String,val reason:String)
data class ContextSelection(val main:String,val secondary:List<String>,val industries:List<String>,val smartScene:Boolean,val smartIndustry:Boolean)
object ContextPolicy {
 fun interruptedState(sameGeneration:Boolean,currentRevision:Long,baseRevision:Long,targetMatches:Boolean)=if(sameGeneration&&currentRevision==baseRevision+1&&targetMatches)"APPLIED"else "UNKNOWN_APPLY"
 fun apply(selection:ContextSelection,scene:String?,industries:List<String>):ContextSelection {
  require(scene==null||selection.smartScene);require(industries.isEmpty()||selection.smartIndustry)
  require(industries.size<=3)
  return selection.copy(main=scene?:selection.main,secondary=selection.secondary.filter{it!=(scene?:selection.main)},industries=(selection.industries+industries).distinct())
 }
 fun valid(item:ContextCandidate,catalog:Map<String,String>,sources:List<AnalysisSource>,sceneEnabled:Boolean,industryEnabled:Boolean):Boolean {
  if(item.kind !in setOf("SCENE","INDUSTRY")||catalog[item.profileId]!=item.kind)return false
  if((item.kind=="SCENE"&&!sceneEnabled)||(item.kind=="INDUSTRY"&&!industryEnabled))return false
  if(item.reason.isBlank()||item.reason.length>400||item.quote.isBlank()||item.quote.length>500)return false
  return sources.any{it.id==item.sourceId&&it.revision==item.revision&&it.text.contains(item.quote)}
 }
 fun catalogLimit(items:List<Pair<String,String>>,budget:Int=8000):Pair<List<Pair<String,String>>,Int>{
  var remaining=budget;val selected=mutableListOf<Pair<String,String>>()
  for(item in items){if(selected.size>=80)break;val cost=item.first.length+item.second.length+20;if(cost<=remaining){selected+=item;remaining-=cost}}
  return selected to (items.size-selected.size)
 }
}
