package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import java.security.MessageDigest
import java.util.Base64

/** Access on the subtitle FIFO. Holds identifiers, sample coordinates, and digests instead of transcript text. */
internal class RealtimeCommitLedger {
 private data class Missed(val final:Boolean,val range:SampleRange?,val aggregateLength:Int?,val replayable:Boolean)
 private data class Receipt(val start:Long,val end:Long,val final:Boolean,val content:String,val speaker:String?)
 private val digest=MessageDigest.getInstance("SHA-256")
 private val priorReceipts=mutableMapOf<String,Receipt>()
 private val missed=mutableMapOf<String,Missed>()
 private var locatedFinalEnd:Long?=null
 val hasLocatedFinal:Boolean get()=locatedFinalEnd!=null

 val incomplete:Boolean get()=missed.isNotEmpty()
 fun canReplay(rows:List<Utterance>)=rows.any{row->missed[row.id]?.let{it.replayable&&(!it.final||row.final)}==true}

 private fun receipt(row:Utterance)=Receipt(row.startSample,row.endSample,row.final,
  Base64.getEncoder().encodeToString(digest.digest(row.rawText.toByteArray(Charsets.UTF_8))),row.sourceSpeaker)

 fun failed(rows:List<Utterance>,replayable:Boolean=true){
  for(row in rows){
   if(missed[row.id]?.final==true&&!row.final)continue
   val prior=priorReceipts[row.id]
   if(prior!=null){
    if(prior.final&&!row.final)continue
    if(prior==receipt(row)){
     missed.remove(row.id)
     continue
    }
   }
   val range=if(TranscriptReducer.hasAudioAnchor(row))SampleRange(row.startSample,row.endSample)else null
   val aggregateLength=row.rawText.length.takeIf{TranscriptReducer.provisionalAggregate(row)}
   missed[row.id]=Missed(row.final,range,aggregateLength,replayable)
  }
 }

 fun committed(rows:List<Utterance>,resolvedDraftIds:Set<String> = emptySet(),ignored:List<Utterance> = emptyList()){
  for(row in ignored)if(missed[row.id]?.final!=true||row.final)missed.remove(row.id)
  val newFinals=mutableListOf<SampleRange>()
  for(row in rows){
   if(priorReceipts[row.id]?.final!=true||row.final)priorReceipts[row.id]=receipt(row)
   if(missed[row.id]?.final!=true||row.final)missed.remove(row.id)
   if(row.final&&TranscriptReducer.hasAudioAnchor(row)){
    val range=SampleRange(row.startSample,row.endSample)
    newFinals+=range
    if(row.id==RealtimeTranscriptParser.locatedId(row.epoch,row.startSample,0)){
     val wordOnlyId=RealtimeTranscriptParser.wordOnlyId(row.epoch,row.startSample)
     if(missed[wordOnlyId]?.range==range)missed.remove(wordOnlyId)
    }
   }
  }
  newFinals.maxOfOrNull{it.end}?.let{locatedFinalEnd=maxOf(locatedFinalEnd?:0,it)}
  if(missed.isNotEmpty()){
   val aggregate=rows.singleOrNull()?.takeIf(TranscriptReducer::provisionalAggregate)
   missed.entries.removeAll{(id,entry)->
    if(entry.final)return@removeAll false
    if(id in resolvedDraftIds||entry.range?.let{Coverage.missing(it,newFinals).isEmpty()}==true)return@removeAll true
    val length=entry.aggregateLength?:return@removeAll false
    aggregate!=null&&length<aggregate.rawText.length&&
     RealtimeTranscriptParser.draftId(aggregate.epoch,aggregate.rawText.take(length),aggregate=true)==id
   }
  }
 }

 fun missingAudio(covered:List<SampleRange>):List<SampleRange>{
  val ranges=missed.values.filter{it.final}.mapNotNull{it.range}
  return Coverage.merge(ranges).flatMap{Coverage.missing(it,covered)}
 }

 fun unfinishedTail(input:SampleRange,observed:List<SampleRange>):List<SampleRange>{
  val settled=(locatedFinalEnd?:input.start).coerceIn(input.start,input.end)
  fun within(range:SampleRange,floor:Long):SampleRange?{
   val start=maxOf(range.start,floor)
   val stop=minOf(range.end,input.end)
   return if(stop>start)SampleRange(start,stop)else null
  }
  val knownFailures=missingAudio(emptyList()).mapNotNull{within(it,input.start)}
  val unconfirmedVoice=observed.mapNotNull{within(it,settled)}
  return Coverage.merge(knownFailures+unconfirmedVoice)
 }

 /** Preserve the whole unconfirmed suffix and only evidenced audio before the last durable final. */
 fun interruptedStream(input:SampleRange,observed:List<SampleRange>):List<SampleRange>{
  val settled=(locatedFinalEnd?:input.start).coerceIn(input.start,input.end)
  val evidenced=(observed+missingAudio(emptyList())).mapNotNull{range->
   val start=maxOf(range.start,input.start)
   val end=minOf(range.end,input.end)
   if(end>start)SampleRange(start,end)else null
  }
  val suffix=SampleRange(settled,input.end).takeIf{it.start<it.end}
  return Coverage.merge(evidenced+listOfNotNull(suffix))
 }
}

/** Only evidence needed for interrupted stream recovery. No per-frame disk writes. */
internal class RecentSpeechEvidence {
 private val voiced=ArrayDeque<SampleRange>()
 private var recognized:List<SampleRange> = emptyList()

 @Synchronized fun voice(range:SampleRange){
  val last=voiced.lastOrNull()
  if(last!=null&&last.end==range.start){
   voiced.removeLast()
   voiced.addLast(SampleRange(last.start,range.end))
  }else{
   if(voiced.size==128)voiced.removeFirst()
   voiced.addLast(range)
  }
 }

 @Synchronized fun result(rows:List<Utterance>){
  val located=rows.filter(TranscriptReducer::hasAudioAnchor).map{SampleRange(it.startSample,it.endSample)}
  if(located.isNotEmpty())recognized=Coverage.merge(recognized+located).takeLast(128)
 }

 @Synchronized fun ranges():List<SampleRange> = voiced.toList()+recognized
}

/** Caller supplies a local transaction. Derived work runs after this returns. */
internal fun <T:Any> commitRealtimeTranscript(retryable:(Exception)->Boolean,commit:()->T):Result<T>{
 return try{
  Result.success(commit())
 }catch(first:Exception){
  if(!retryable(first))return Result.failure(first)
  try{Result.success(commit())}catch(last:Exception){Result.failure(last)}
 }
}
