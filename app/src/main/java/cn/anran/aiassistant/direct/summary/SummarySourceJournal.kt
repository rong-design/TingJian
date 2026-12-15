package cn.anran.aiassistant.direct.summary

import android.content.Context
import cn.anran.aiassistant.direct.cloud.TranscriptTailRecovery
import cn.anran.aiassistant.direct.data.*
import org.json.JSONArray
import org.json.JSONObject

/** Operational records excluded from encrypted business backups. */
internal object SummarySourceJournal {
 private fun intentPrefix(generation:Long)="summary-intent:$generation:"
 private fun intentKey(logical:String,generation:Long)=intentPrefix(generation)+logical
 private fun tailKey(recording:String,generation:Long)="summary-tail:$generation:$recording"
 internal fun removeConversation(store:LocalStore,logical:String,recordings:List<String>,generation:Long){
  TopicJournal(store.maintenance(),generation).remove(logical)
  store.maintenance().remove(intentKey(logical,generation))
  recordings.forEach{store.maintenance().remove(tailKey(it,generation))}
 }
 private fun encodedRanges(parts:List<SampleRange>)=JSONArray(parts.map{range->JSONArray(listOf(range.start,range.end))})

 fun saveSeal(store:LocalStore,logical:String,recording:String,generation:Long,tails:Map<String,List<SampleRange>>,automatic:Boolean,features:Set<String>){
  if(tails.isNotEmpty()){
   val ranges=JSONObject()
   for((stream,parts) in tails)ranges.put(stream,encodedRanges(parts))
   store.maintenance().put(LocalMeta(tailKey(recording,generation),ranges.toString()))
  }
  if(automatic&&features.isNotEmpty())store.maintenance().put(LocalMeta(intentKey(logical,generation),intent("recording:$recording",features)))
 }

 fun rememberFailedTail(store:LocalStore,recording:String,generation:Long,stream:String,parts:List<SampleRange>){
  if(parts.isEmpty())return
  val key=tailKey(recording,generation)
  val ranges=store.maintenance().value(key)?.let(::JSONObject)?:JSONObject()
  ranges.put(stream,encodedRanges(parts))
  store.maintenance().put(LocalMeta(key,ranges.toString()))
 }

 fun settleTail(store:LocalStore,recording:String,generation:Long,stream:String){
  val key=tailKey(recording,generation)
  val ranges=store.maintenance().value(key)?.let(::JSONObject)?:return
  ranges.remove(stream)
  if(ranges.length()==0)store.maintenance().remove(key)
  else store.maintenance().put(LocalMeta(key,ranges.toString()))
 }

 fun pendingToken(store:LocalStore,logical:String,generation:Long)=
  store.maintenance().value(intentKey(logical,generation))?.takeIf{it.startsWith("pending:")}

 internal fun intent(source:String,features:Set<String>):String{
  require(features.isNotEmpty()&&PostMeetingSelection.ALL.containsAll(features))
  return "pending:$source|"+features.sorted().joinToString(",")
 }
 internal fun selected(token:String?)=PostMeetingSelection.ALL.intersect(
  token?.substringAfterLast('|',"")?.split(',')?.toSet().orEmpty()
 )

 fun rearmForFile(store:LocalStore,logical:String,generation:Long,file:String):Boolean{
  val key=intentKey(logical,generation)
  val current=store.maintenance().value(key)?:return false
  val features=selected(current)
  if(features.isEmpty())return false
  val token=intent("file:$file",features)
  if(current=="planned:"+token.removePrefix("pending:"))return false
  store.maintenance().put(LocalMeta(key,token))
  return true
 }

 fun planned(store:LocalStore,logical:String,generation:Long,token:String){
  val key=intentKey(logical,generation)
  if(store.maintenance().value(key)==token)store.maintenance().put(LocalMeta(key,"planned:"+token.removePrefix("pending:")))
 }

 fun pendingLogicals(store:LocalStore,generation:Long,after:String):List<String>{
  val prefix=intentPrefix(generation)
  return store.maintenance().pendingOperationalIntents(prefix,"summary-intent:$generation;",prefix+after).map{it.removePrefix(prefix)}
 }

 internal fun uncovered(tails:List<SampleRange>,covered:List<SampleRange>,samples:Long):List<SampleRange>?{
  if(tails.any{it.end>samples||it.end<=it.start})return null
  return Coverage.merge(tails).flatMap{Coverage.missing(it,covered)}
 }

 fun pendingRecordings(store:LocalStore,generation:Long,after:String):List<String>{
  val prefix="summary-tail:$generation:"
  return store.maintenance().operationalKeys(prefix,"summary-tail:$generation;",prefix+after).map{it.removePrefix(prefix)}
 }

 fun recoverRecordingTail(context:Context,store:LocalStore,recording:String,generation:Long,stalled:Map<String,List<SampleRange>>,canRegister:Boolean):Set<String> =
  store.runInTransaction<Set<String>>{
   if(context.getSharedPreferences("settings",0).getLong("generation",0)!=generation)return@runInTransaction emptySet()
   val source=store.summaries().physicalSource(recording,generation)?:return@runInTransaction emptySet()
   if(source.endedAt==null)return@runInTransaction emptySet()
   for((stream,parts) in stalled)rememberFailedTail(store,recording,generation,stream,parts)
   val checkpointed=stalled.keys
   if(!canRegister||!TranscriptTailRecovery.allowed(context,generation))return@runInTransaction checkpointed
   val tails=store.maintenance().value(tailKey(recording,generation))?.let(::JSONObject)?:return@runInTransaction checkpointed
   val speech=store.speech()
   val jobs=speech.recoveryJobs(source.id,generation)
   if(jobs.size>1000)return@runInTransaction checkpointed
   val covered=speech.locatedCoverage(source.id)+jobs.filter{
    !it.state.startsWith("RESTORED")&&it.startSample>=0&&it.endSample>it.startSample
   }.map{SampleRange(it.startSample,it.endSample)}
   val tailRanges=tails.keys().asSequence().flatMap{stream->
    val ranges=tails.getJSONArray(stream)
    (0 until ranges.length()).asSequence().map{index->
     val range=ranges.getJSONArray(index)
     SampleRange(range.getLong(0),range.getLong(1))
    }
   }.toList()
   val missing=uncovered(tailRanges,covered,source.samples)?:return@runInTransaction checkpointed
   if(jobs.size+missing.size>1000)return@runInTransaction checkpointed
   if(!TranscriptTailRecovery.allowed(context,generation))return@runInTransaction checkpointed
   for(range in missing){
    val id="summary-tail:$generation:${source.id}:${range.start}:${range.end}"
    speech.enqueue(CloudJob(id,source.id,"BACKFILL_ASR",range.start,range.end,generation=generation))
   }
   store.maintenance().remove(tailKey(source.id,generation))
   checkpointed
  }
}
