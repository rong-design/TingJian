package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.strategy.AnalysisSource
import cn.anran.aiassistant.direct.summary.SummaryClaimPolicy
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import org.json.*

/** Adapts already-paid-for results; subject remains unclaimed even when a speaker is known. */
object ProfileProposals {
 fun realtime(result:JSONObject,recording:String,sources:List<AnalysisSource>):List<ProfileProposal>{
  require(sources.size<=20000&&sources.map{it.id}.toSet().size==sources.size)
  val people=result.getJSONArray("people");require(people.length()<=6)
  return (0 until people.length()).map{i->val item=people.getJSONObject(i)
   val text=item.get("text");val id=item.get("source_id");val quote=item.get("quote");val revision=item.get("revision")
   require(text is String&&id is String&&quote is String&&(revision is Int||revision is Long))
   val version=(revision as Number).toLong();require(version in 1L until Int.MAX_VALUE.toLong())
   val source=sources.singleOrNull{it.id==id&&it.revision==version.toInt()}?:error("PROFILE_SOURCE_AMBIGUOUS_OR_MISSING")
   require(source.text.contains(quote))
   ProfileProposal(text,listOf(ProfileEvidence(id,recording,version.toInt(),quote))).also{ProfileCandidatePolicy.validate(it)}
  }.distinctBy{ProfileCandidatePolicy.duplicateKey(it)}
 }
 fun summary(result:JSONObject):List<ProfileProposal>{
  val people=result.getJSONArray("people");require(people.length()<=6)
  val proposals=(0 until people.length()).map{i->val item=people.getJSONObject(i);val text=item.get("text");require(text is String)
   val citations=item.getJSONArray("citations");require(citations.length() in 1..3)
   ProfileProposal(text,(0 until citations.length()).map{j->SummaryPolicy.citation(citations.getJSONObject(j)).let{ProfileEvidence(it.source,it.recording,it.revision,it.quote)}}).also{ProfileCandidatePolicy.validate(it)}
  }
  return SummaryClaimPolicy.itemIndices("people",people).map(proposals::get).distinctBy{ProfileCandidatePolicy.duplicateKey(it)}
 }
}
