package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.identity.SpeakerAttributionPolicy

/** Keeps the existing physical time base and the existing maximum duration per request. */
internal object IdentityFilePlanning {
 fun clips(recording:SampleRange,targets:List<SampleRange>,existing:List<SampleRange>):List<SampleRange> {
  val originalTargets=targets.mapNotNull{intersection(recording,it)}
  val needed=Coverage.merge(originalTargets)
  if(needed.isEmpty())return emptyList()
  val available=Coverage.missing(recording,Coverage.merge(existing))
  return buildList {
   val minimum=SpeakerAttributionPolicy.MIN_SAMPLES
   val maximum=FileJobResume.MAX_CLIP_SAMPLES
   for(gap in available){
    var active:SampleRange?=null
    for(hit in needed.mapNotNull{intersection(gap,it)}){
     if(hit.end-hit.start<minimum)continue
     var start=hit.start
     while(start<hit.end){
      var end=start+minOf(hit.end-start,maximum)
      // Reserve enough of a long turn for the last independently usable file.
      if(end<hit.end&&hit.end-end<minimum)end=hit.end-minimum
      if(end<hit.end){
       // A merged coverage interval can hide a short, distinct original speaker turn at the cut.
       while(true){
        val moved=originalTargets.filter{it.start>=start+minimum&&it.start<end&&it.end>end&&
         it.end<=gap.end&&it.end-it.start<=maximum}.minOfOrNull{it.start}?:break
        end=moved
       }
      }
      val earlier=active
      if(earlier!=null&&end-earlier.start<=maximum)active=SampleRange(earlier.start,end)
      else{
       if(earlier!=null)add(earlier)
       active=SampleRange(start,end)
      }
      start=end
     }
    }
    active?.let{add(it)}
   }
  }
 }

 private fun intersection(a:SampleRange,b:SampleRange):SampleRange? {
  val start=maxOf(a.start,b.start)
  val end=minOf(a.end,b.end)
  return if(start<end)SampleRange(start,end)else null
 }
}
