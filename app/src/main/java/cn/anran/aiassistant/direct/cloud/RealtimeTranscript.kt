package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.RealtimeDraftPolicy
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal object AsrSampleTimes {
 private const val SAMPLES_PER_MS=16L

 fun range(clip:SampleRange,startTime:Any?,endTime:Any?):SampleRange?{
  val startMs=millis(startTime)?:return null
  val endMs=millis(endTime)?:return null
  val duration=clip.end-clip.start
  if(duration==0L||startMs<0||endMs<=startMs)return null
  val lastMs=(duration-1)/SAMPLES_PER_MS+1
  if(endMs>lastMs)return null
  val start=clip.start+startMs*SAMPLES_PER_MS
  val end=if(endMs==lastMs)clip.end else clip.start+endMs*SAMPLES_PER_MS
  return SampleRange(start,end)
 }

 // A live draft can report an end just beyond the audio already sent. Keep its exact start
 // and display only the submitted prefix.
 fun boundedDraft(clip:SampleRange,startTime:Any?,endTime:Any?):SampleRange?{
  val duration=clip.end-clip.start
  val endMs=millis(endTime)?:return null
  if(duration<=0||endMs<=0||endMs-duration/SAMPLES_PER_MS !in 1L..2L)return null
  return range(clip,startTime,(duration-1)/SAMPLES_PER_MS+1)
 }

 // A terminal stream receipt sometimes places the sentence end 1 ms past the last
 // submitted sample. Anchor only through its last independently timed, aligned word.
 fun terminalWordRange(clip:SampleRange,item:JSONObject,text:String):SampleRange?{
  val duration=clip.end-clip.start
  if(duration<=0 || duration%SAMPLES_PER_MS!=0L || millis(item.opt("end_time"))!=duration/SAMPLES_PER_MS+1)return null
  val words=item.optJSONArray("words")?:return null
  val span=completeWordRange(clip,null,null,text,words)?:return null
  val last=words.getJSONObject(words.length()-1)
  if(last.getString("text").none(Char::isLetterOrDigit))return null
  val sentence=range(clip,item.opt("start_time"),last.opt("end_time"))?:return null
  // Keep the provider's start only for a short lead-in; a final word far from
  // the end of the stream is insufficient corroboration of this terminal turn.
  if(span.start-sentence.start !in 0L..200*SAMPLES_PER_MS || clip.end-span.end>30*SAMPLES_PER_MS)return null
  return sentence
 }

 // The service can resend several finished turns together. Recover a missing edge only
 // when each turn has its own evidence and their ranges do not cross in provider order.
 fun recoveredSentenceEdges(clip:SampleRange,items:JSONArray,requireFinalFlag:Boolean):Map<Int,SampleRange>{
  val recovered=mutableMapOf<Int,SampleRange>()
  var previousEnd=clip.start
  for(i in 0 until items.length()){
   val item=items.optJSONObject(i)?:return emptyMap()
   if((requireFinalFlag || item.has("definite")) && item.opt("definite")!=true)return emptyMap()
   val text=(item.opt("text") as? String)?.takeIf{it.isNotBlank() && it.length<=10000}?:return emptyMap()
   val start=item.opt("start_time")
   val end=item.opt("end_time")
   var range=AsrSampleTimes.range(clip,start,end)
   if(range==null){
    if(item.isNull("start_time")==item.isNull("end_time"))return emptyMap()
    range=completeWordRange(clip,start,end,text,item.optJSONArray("words"))?:return emptyMap()
    recovered[i]=range
   }
   if(range.start<previousEnd)return emptyMap()
   previousEnd=range.end
  }
  return recovered
 }

 // Retain the one supplied sentence boundary and require exact, fully timed word coverage at that edge.
 private fun completeWordRange(clip:SampleRange,startTime:Any?,endTime:Any?,text:String,words:JSONArray?):SampleRange?{
  if(words==null||words.length() !in 1..4096)return null
  var previousEnd=clip.start
  var cursor=0
  var firstRange:SampleRange?=null
  for(i in 0 until words.length()){
   val word=words.optJSONObject(i)?:return null
   val token=word.opt("text") as? String?:return null
   if(token.isBlank()){
    // The file recognizer can return a literal layout space with -1/-1 instead of an audio interval.
    val next=words.optJSONObject(i+1)?.opt("text") as? String
    if(token!=" "||firstRange==null||next.isNullOrBlank()||text.getOrNull(cursor)!=' '||
     !text.startsWith(next,cursor+1)||next.first().isWhitespace()||
     millis(word.opt("start_time"))!=-1L||millis(word.opt("end_time"))!=-1L)return null
    cursor++
    continue
   }
   while(cursor<text.length&&text[cursor].isWhitespace())cursor++
   // Formatted Chinese sentences may have punctuation that the timed words omit.
   // A fullwidth comma can also separate a Han word from an ASCII letter token.
   // Keep punctuation inside identifiers, amounts and grouped numbers literal.
   if(cursor in 1 until text.length && text[cursor] in "，。！？；、" &&
    text[cursor-1] in '\u3400'..'\u9fff' && (token.first() in '\u3400'..'\u9fff' ||
     text[cursor]=='，' && token.all{it.isAsciiWordLetter()} && standaloneLatinWord(text,cursor+1))){
    cursor++
    while(cursor<text.length&&text[cursor].isWhitespace())cursor++
   }
   if(!text.startsWith(token,cursor))return null
   cursor+=token.length
   val lastTime=word.opt("end_time")
   val range=AsrSampleTimes.range(clip,word.opt("start_time"),lastTime)?:return null
   if(range.start<previousEnd)return null
   if(i==0){
    firstRange=range
    if(startTime!=null && startTime!=JSONObject.NULL && AsrSampleTimes.range(clip,startTime,lastTime)?.start!=range.start)return null
   }
   previousEnd=range.end
  }
  if(text.substring(cursor).any{!it.isWhitespace()&&it !in "。！？!?，,."})return null
  val first=firstRange?:return null
  if(endTime!=null && endTime!=JSONObject.NULL &&
   AsrSampleTimes.range(clip,words.getJSONObject(0).opt("start_time"),endTime)?.end!=previousEnd)return null
  return SampleRange(first.start,previousEnd)
 }

 private fun Char.isAsciiWordLetter()=this in 'A'..'Z'||this in 'a'..'z'
 private fun standaloneLatinWord(text:String,start:Int):Boolean{
  var end=start
  while(end<text.length && text[end].isAsciiWordLetter())end++
  val next=text.getOrNull(end)?:return end>start
  return end>start && (next.isWhitespace()||next in '\u3400'..'\u9fff'||next in "，。！？；、")
 }

 private fun millis(value:Any?):Long?=when(value){
  is Int->value.toLong()
  is Long->value
  else->null
 }
}

internal data class RealtimeTranscript(
 val rows:List<Utterance>,val latestLocatedEnd:Long?,val resolvedAggregateTexts:Set<String> = emptySet(),
 val wordOnlyFinalIds:Set<String> = emptySet(),val boundedDraftOnly:Boolean=false,
 val rangeFromWordsIds:Set<String> = emptySet(),
 private val packetArrival:Long?=null,
 val terminalWordId:String?=null,
) {
 // Before word alignment, this text would have been saved as an untimed draft. If
 // another stored turn occupies the recovered range, keep distinct words in that form.
 fun conflictingWords(row:Utterance,prior:Map<String,Utterance>,human:(String)->Boolean,finals:()->List<Utterance>):Utterance? {
  val arrival=packetArrival?:return null
  if(row.id !in rangeFromWordsIds)return null
  val existing=listOfNotNull(prior[row.id],companionId(row)?.let(prior::get))
  fun sameSpeechSource(other:Utterance)=other.epoch==row.epoch && other.sourceSpeaker==row.sourceSpeaker
  if(existing.any { it.hidden || (sameSpeechSource(it) &&
       (it.rawText==row.rawText || it.displayText==row.rawText) &&
       (it.final || it.overrideText!=null || human(it.id))) })return null
  if(finals().any { it.startSample<row.endSample && it.endSample>row.startSample &&
    sameSpeechSource(it) &&
    (it.rawText==row.rawText || it.displayText==row.rawText) })return null
  val id=RealtimeTranscriptParser.unlocatedId(row.epoch,row.rawText,row.sourceSpeaker)
  val legacy=RealtimeTranscriptParser.draftId(row.epoch,row.rawText)
  if(listOfNotNull(prior[id],prior[legacy]).any{it.hidden || it.overrideText!=null || human(it.id)})return null
  return Utterance(id,row.recordingId,row.epoch,arrival,arrival,row.rawText)
 }
 fun companionId(row:Utterance):String? = when {
  boundedDraftOnly -> RealtimeTranscriptParser.locatedId(row.epoch,row.startSample,0)
  row.id in wordOnlyFinalIds -> RealtimeTranscriptParser.locatedId(row.epoch,row.startSample,0)
  row.id==RealtimeTranscriptParser.locatedId(row.epoch,row.startSample,0) ->
   RealtimeTranscriptParser.wordOnlyId(row.epoch,row.startSample)
  else -> null
 }

 fun rowToWrite(row:Utterance,prior:Map<String,Utterance>,hasHumanSpeaker:(String)->Boolean = {false}):Utterance? {
  if(boundedDraftOnly && prior[row.id]?.let{it.hidden || it.final || it.overrideText!=null || hasHumanSpeaker(it.id)}==true)return null
  val companion=companionId(row)?.let(prior::get)
  if(row.id in rangeFromWordsIds && listOfNotNull(prior[row.id],companion).any{
    it.final||it.hidden||it.overrideText!=null||hasHumanSpeaker(it.id)
   })return null
  if(row.id==terminalWordId && prior[row.id]?.let{
    !TranscriptReducer.sameBoundedTurn(it,row) || !RealtimeDraftPolicy.compatibleBoundedText(it.rawText,row.rawText)
   }==true)return null
  if(boundedDraftOnly){
   if(companion!=null && !companion.hidden && TranscriptReducer.sameBoundedTurn(row,companion))return null
   return row
  }
  if(row.id in wordOnlyFinalIds){
   if(prior[row.id]!=null || companion?.final==true || companion?.overrideText!=null ||
    companion?.let{hasHumanSpeaker(it.id)}==true)return null
  }else if(companion?.final==true && !companion.hidden){
   if(!row.final && row.endSample<=companion.endSample)return null
   val existingExactFinal=prior[row.id]?.let{it.final && it.endSample==row.endSample}==true
   if(row.final && row.endSample==companion.endSample && !existingExactFinal){
    return row.copy(id=companion.id)
   }
  }
  return row
 }
}

internal object RealtimeTranscriptParser {
 fun speakerLabel(item:JSONObject):String?{
  val details=item.optJSONObject("additions")?:return null
  fun valid(label: Any?): String? = when(label){
   is String->label.takeIf{it.length in 1..128&&it.isNotBlank()&&it.none(Char::isISOControl)}
   is Int,is Long->label.toString()
   else->null
  }
  return valid(details.opt("speaker_id")) ?: valid(details.opt("speaker"))
 }

 fun locatedId(epoch:String,start:Long,count:Int)="$epoch:$start:$count"
 fun wordOnlyId(epoch:String,start:Long)="$epoch:$start:words"

 /** Missing coordinates cannot distinguish repeated occurrences. Keep distinct raw texts and their edits. */
 fun draftId(epoch:String,text:String,aggregate:Boolean=false):String{
  val hash=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
  return "$epoch:draft:${if (aggregate) "aggregate:" else ""}$hash"
 }

 fun unlocatedId(epoch:String,text:String,speaker:String?):String{
  val plain=draftId(epoch,text)
  return if(speaker==null)plain else RealtimeDraftPolicy.speakerDraftPrefix(epoch,speaker)+plain.substringAfterLast(':')
 }

 @JvmOverloads fun parse(recording:String,epoch:String,submitted:SampleRange,payload:JSONObject,
           mixed:MixedLanguageFinal?=null,confirmedEnd:Boolean=false):RealtimeTranscript{
  val data=when(val result=payload.opt("result")){
   is JSONObject->result
   is JSONArray->result.optJSONObject(0)
   else->null
  }?:run{mixed?.reconcile(null);return RealtimeTranscript(emptyList(),null)}
  val utterances=data.optJSONArray("utterances")
  val singleTerminal=confirmedEnd && utterances?.length()==1 && (payload.optJSONArray("result")?.length()?:1)==1
  require((utterances?.length()?:0)<=4096)
  val located=mutableListOf<Utterance>()
  val unlocated=linkedSetOf<Pair<String,String?>>()
  val startCounts=mutableMapOf<Long,Int>()
  val wordOnlyFinalIds=mutableSetOf<String>()
  var boundedDraftOnly=false
  var recoveredTerminal=false
  val rangeFromWordsIds=mutableSetOf<String>()
  val recoveredRanges by lazy { AsrSampleTimes.recoveredSentenceEdges(submitted,requireNotNull(utterances),requireFinalFlag=true) }
  val sharedStarts by lazy {
   val seen=mutableSetOf<Long>()
   buildSet {
    if(utterances!=null)for(i in 0 until utterances.length()){
     val item=utterances.optJSONObject(i)?:continue
     val range=AsrSampleTimes.range(submitted,item.opt("start_time"),item.opt("end_time"))?:continue
     if(!seen.add(range.start))add(range.start)
    }
   }
  }
  if(utterances!=null) for(i in 0 until utterances.length()){
   val item=utterances.optJSONObject(i)?:continue
   val final=item.opt("definite")==true
   val startTime=item.opt("start_time")
   val endTime=item.opt("end_time")
   val exact=AsrSampleTimes.range(submitted,startTime,endTime)
   val fullText=(item.opt("text") as? String)?.takeUnless{it.isBlank()}
   require((fullText?.length?:0)<=10000)
   val range=exact ?:if(final && item.isNull("start_time")!=item.isNull("end_time") && fullText!=null){
    recoveredRanges[i]
   }else if(singleTerminal && final && fullText!=null){
    AsrSampleTimes.terminalWordRange(submitted,item,fullText)?.also{recoveredTerminal=true}
   }else if(utterances.length()==1 && item.opt("definite")==false && fullText!=null){
    AsrSampleTimes.boundedDraft(submitted,startTime,endTime)?.also{boundedDraftOnly=true}
   }else null
   val text=fullText ?:if(final&&range!=null&&range.start !in sharedStarts){
    asrWordText(item.optJSONArray("words"))?:continue
   }else continue
   if(range==null){
    unlocated+=text to speakerLabel(item)
    continue
   }
   val count=startCounts.getOrDefault(range.start,0)
   startCounts[range.start]=count+1
   val speaker=speakerLabel(item)
   val id=when {
    boundedDraftOnly -> "$epoch:bounded:${range.start}:${draftId(epoch,speaker?.let{"speaker:$it"}?:"text:$text").substringAfterLast(':')}"
    fullText==null -> wordOnlyId(epoch,range.start)
    else -> locatedId(epoch,range.start,count)
   }
   if(fullText==null)wordOnlyFinalIds+=id
   if(exact==null && final)rangeFromWordsIds+=id
   located+=Utterance(id,recording,epoch,range.start,range.end,text,
    sourceSpeaker=speaker,final=final)
  }
  val latest=if(boundedDraftOnly)null else located.maxOfOrNull{it.endSample}
  val resolvedAggregateTexts=if(located.size>1&&unlocated.isEmpty()&&located.all{it.final}&&located.sumOf{it.rawText.length}+located.size-1<=100000){
   val ordered=located.sortedBy{it.startSample}
   setOf(ordered.joinToString(""){it.rawText},ordered.joinToString(" "){it.rawText})
  }else emptySet()
  if(located.isEmpty()&&unlocated.isEmpty()){
   val aggregate=data.opt("text") as? String
   if(!aggregate.isNullOrBlank()){
    require(aggregate.length<=100000)
    located+=Utterance(draftId(epoch,aggregate,aggregate=true),recording,epoch,submitted.end,submitted.end,aggregate)
   }
  }
  for((text,speaker) in unlocated)located+=Utterance(unlocatedId(epoch,text,speaker),recording,epoch,submitted.end,submitted.end,text)
  if(mixed!=null){
   // The provider can repeat completed turns before the current sentence. Never use a
   // neighbouring turn's text as evidence for the last one.
   val current=located.isNotEmpty() && located.size==utterances?.length() && unlocated.isEmpty() &&
    !boundedDraftOnly && wordOnlyFinalIds.isEmpty() && rangeFromWordsIds.isEmpty() &&
    (1 until located.size).all { i -> located[i-1].final && located[i-1].endSample<=located[i].startSample }
   if(!current)mixed.reconcile(null)
   for(i in located.indices){
    val row=located[i]
    if(current && i==located.lastIndex) located[i]=mixed.reconcile(row) ?: row
    else if(!boundedDraftOnly && row.final && row.id !in wordOnlyFinalIds && row.id !in rangeFromWordsIds) located[i]=mixed.replay(row)
   }
  }
  return RealtimeTranscript(located,latest,resolvedAggregateTexts,wordOnlyFinalIds,boundedDraftOnly,rangeFromWordsIds,
   submitted.end.takeIf{recoveredTerminal || rangeFromWordsIds.isNotEmpty() && (utterances?.length()?:0)>1},
   if(recoveredTerminal)located.single().id else null)
 }
}
