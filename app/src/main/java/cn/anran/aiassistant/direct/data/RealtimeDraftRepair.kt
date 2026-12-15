package cn.anran.aiassistant.direct.data

import android.content.Context
import cn.anran.aiassistant.direct.maintenance.OperationGate

/** Repair old persisted drafts on access using already saved timed finals. */
internal object RealtimeDraftRepair {
 fun run(context:Context,logical:String,recording:String,generation:Long){
  OperationGate.shared{
   val settings=context.getSharedPreferences("settings",0)
   val store=LocalStore.get(context)
   if(settings.getLong("generation",0)!=generation)return@shared
   val speech=store.speech()
   fun matches(drafts:List<Utterance>):List<Pair<Utterance,Utterance>>{
    if(drafts.isEmpty())return emptyList()
    val finals=speech.timedFinalsForDraftRepair(recording,drafts.minOf{it.endSample},drafts.maxOf{it.endSample})
    return RealtimeDraftPolicy.confirmedDuplicates(drafts,finals)
   }
   val candidates=matches(speech.previousRealtimeDrafts(recording)).map{it.first}
   if(candidates.isEmpty())return@shared
   store.runInTransaction{
    if(settings.getLong("generation",0)!=generation)return@runInTransaction
    val segment=store.recordings().find(recording)?:return@runInTransaction
    if(segment.endedAt==null||segment.logicalId.ifEmpty{segment.id}!=logical)return@runInTransaction
    // A second, overlapping final may have arrived since the read-only check.
    for((row,target) in matches(candidates)){
     if(speech.row(row.id)!=row)continue
     if(store.voices().assignment(row.id)?.source=="HUMAN" || store.voices().assignment(target.id)?.source=="HUMAN")continue
     speech.hide(row.id)
     store.reminders().invalidateHidden(row.id)
    }
   }
  }
 }
}
