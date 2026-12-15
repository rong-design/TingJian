package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Coverage as SampleCoverage
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.identity.IdentityPolicy
import cn.anran.aiassistant.direct.identity.VoiceReference
import org.json.JSONArray

internal object FileBackfillEvidence {
 const val SUPERSEDED_SPLIT="BACKFILL_SUPERSEDED_SPLIT"
 private const val chineseNumerals="零〇○一二两兩三四五六七八九十百千万萬亿億兆壹贰貳叁參肆伍陆陸柒捌玖拾佰仟点點"
 fun timeRange(clip:SampleRange,startTime:Any?,endTime:Any?):SampleRange?=AsrSampleTimes.range(clip,startTime,endTime)

 fun protectedTurns(rows:List<Utterance>,assignments:Map<String,IdentityAssignment>,generation:Long):List<Utterance> =
  rows.filter{!it.hidden&&TranscriptReducer.hasAudioAnchor(it)&&(it.overrideText!=null||IdentityPolicy.manualAnchor(it,assignments[it.id],generation))}

 fun overlaps(row:Utterance,start:Long,end:Long):Boolean=
  !row.hidden&&TranscriptReducer.hasAudioAnchor(row)&&end>start&&row.startSample<end&&row.endSample>start

 private data class TimedWord(val range:SampleRange,val firstChar:Int,val endChar:Int)

 /** Prefer word-aligned playback only when every sentence, in order, reproduces the whole file result. */
 fun aggregateTurns(items:JSONArray?,clip:SampleRange,recording:String,epoch:String,aggregate:String):List<Utterance>{
  fun fallback()=listOf(Utterance("$epoch:aggregate",recording,epoch,clip.start,clip.end,aggregate,final=true))
  if(items==null||items.length() !in 1..10000)return fallback()
  val timed=wordsWithoutSentence(items,clip,recording,epoch){emptyList()}
  if(timed.size!=items.length())return fallback()
  val rows=ArrayList<Utterance>(timed.size)
  var cursor=0
  for((index,row) in timed.withIndex()){
   val sentence=items.getJSONObject(index)
   if(row.id.substringAfterLast(':')!=index.toString()||sentence.has("definite")&&sentence.opt("definite")!=true)return fallback()
   val start=cursor
   if(index==0)while(cursor<aggregate.length&&aggregate[cursor].isWhitespace())cursor++
   if(!aggregate.startsWith(row.rawText,cursor))return fallback()
   cursor+=row.rawText.length
   // A words-only sentence can omit its printed delimiter. Preserve it verbatim,
   // including the spaces before the next sentence, without absorbing numbers or signs.
   if(sentence.isNull("text")||(sentence.opt("text") as? String)?.isBlank()==true){
    if(aggregate.getOrNull(cursor)?.let{it in "，。！？!?；"}==true && aggregate.safeWordBoundary(cursor))cursor++
   }
   while(cursor<aggregate.length&&aggregate[cursor].isWhitespace())cursor++
   if(!aggregate.safeWordBoundary(cursor) ||
    (cursor in 1 until aggregate.length && aggregate[cursor-1] in chineseNumerals&&aggregate[cursor] in chineseNumerals))return fallback()
   rows+=row.copy(id="$epoch:timed-words:$index",rawText=aggregate.substring(start,cursor))
  }
  return if(cursor==aggregate.length)rows else fallback()
 }

 /** Word timing can fill an otherwise empty interval, but cannot replace a visible turn or identify its speaker. */
 fun wordsWithoutSentence(items:JSONArray?,clip:SampleRange,recording:String,epoch:String,existing:()->List<Utterance>):List<Utterance>{
  if(items==null||items.length() !in 1..10000)return emptyList()
  val occupied by lazy { Coverage(existing().filter{!it.hidden&&TranscriptReducer.hasAudioAnchor(it)}.map{SampleRange(it.startSample,it.endSample)}) }
  val recoveredEdges by lazy { AsrSampleTimes.recoveredSentenceEdges(clip,items,requireFinalFlag=false) }
  val candidates=buildList {
   for(i in 0 until items.length()){
    val item=items.optJSONObject(i)?:continue
    val formatted=item.opt("text") as? String
    if(!formatted.isNullOrBlank()){
     if(item.isNull("start_time")==item.isNull("end_time"))continue
     val range=recoveredEdges[i]?:continue
     if(!occupied.intersects(range.start,range.end)){
      add(Utterance("$epoch:uncovered:edge:$i",recording,epoch,range.start,range.end,formatted,final=true))
     }
     continue
    }
    val sentence=timeRange(clip,item.opt("start_time"),item.opt("end_time"))?:continue
    var first=-1L
    var last=sentence.start
    val text=asrWordText(item.optJSONArray("words")){word->
     val r=timeRange(clip,word.opt("start_time"),word.opt("end_time"))
     if(r==null||r.start<last||r.end>sentence.end)false else{
      if(first<0)first=r.start
      last=r.end
      true
     }
    }?:continue
    if(!occupied.intersects(first,last))add(Utterance("$epoch:uncovered:words:$i",recording,epoch,first,last,text,final=true))
   }
  }.sortedBy{it.startSample}
  var previousEnd=0L
  return candidates.filterIndexed{index,row->
   val independent=row.startSample>=previousEnd && (candidates.getOrNull(index+1)?.startSample?:Long.MAX_VALUE)>=row.endSample
   previousEnd=maxOf(previousEnd,row.endSample)
   independent
  }
 }

 /** Observed words can contradict an omission even if that sibling cannot be inserted as a turn. */
 fun wordsOutsideLocatedSentences(items:JSONArray?,clip:SampleRange,located:Set<Int>):Coverage{
  val ranges=buildList {
   for(i in 0 until (items?.length()?:0)){
    if(i in located)continue
    val words=items?.optJSONObject(i)?.optJSONArray("words")?:continue
    if(words.length()>4096)return Coverage(listOf(clip))
    for(j in 0 until words.length()){
     val word=words.optJSONObject(j)?:continue
     val text=word.opt("text") as? String?:continue
     if(text.all{it.isAsrSeparator()})continue
     timeRange(clip,word.opt("start_time"),word.opt("end_time"))?.let(::add)
    }
   }
  }
  return Coverage(ranges)
 }

 /** Recover only literal, fully timed words outside the protected and already visible audio. */
 fun uncoveredFragments(row:Utterance,clip:SampleRange,words:JSONArray?,blocked:List<SampleRange>):List<Utterance>{
  if(words==null||words.length() !in 1..4096||row.rawText.length>10000)return emptyList()
  val available=SampleCoverage.missing(SampleRange(row.startSample,row.endSample),blocked)
  if(available.isEmpty())return emptyList()
  val text=row.rawText
  val timed=ArrayList<TimedWord>(words.length())
  var cursor=0
  var previousEnd=row.startSample
  for(i in 0 until words.length()){
   val word=words.optJSONObject(i)?:return emptyList()
   val token=(word.opt("text") as? String)?.trim()?.takeIf{it.isNotEmpty()}?:return emptyList()
   val from=text.indexOf(token,cursor)
   if(from<0||!(cursor until from).all{text[it].isAsrSeparator()})return emptyList()
   val range=timeRange(clip,word.opt("start_time"),word.opt("end_time"))?:return emptyList()
   if(range.start<previousEnd||range.end>row.endSample)return emptyList()
   cursor=from+token.length
   previousEnd=range.end
   timed+=TimedWord(range,from,cursor)
  }
  if(!(cursor until text.length).all{text[it].isAsrSeparator()})return emptyList()
  var index=0
  return available.mapNotNull{gap->
   while(index<timed.size&&timed[index].range.start<gap.start)index++
   val firstIndex=index
   while(index<timed.size&&timed[index].range.end<=gap.end)index++
   if(firstIndex==index)return@mapNotNull null
   val first=timed[firstIndex]
   val last=timed[index-1]
   val start=first.range.start
   val end=last.range.end
   val endChar=if(index==timed.size)text.length else last.endChar
   if(!text.safeWordBoundary(first.firstChar)||!text.safeWordBoundary(endChar))return@mapNotNull null
   val fragment=text.substring(first.firstChar,endChar).trimEnd()
   if(fragment.all{it.isAsrSeparator()})return@mapNotNull null
   row.copy(id="${row.epoch}:uncovered:${row.id.substringAfterLast(':')}:$start:$end",
    startSample=start,endSample=end,rawText=fragment,sourceSpeaker=null)
  }
 }

 private fun String.safeWordBoundary(index:Int):Boolean{
  if(index==0||index==length)return true
  val left=this[index-1]
  val right=this[index]
  if(left.isLetterOrDigit()&&right.isLetterOrDigit()&&
   (left.code<128||right.code<128||left.isDigit()||right.isDigit()))return false
  if(right.isDigit()&&(left in "+-−－＋"||left in ".,．，:：/／"&&getOrNull(index-2)?.isDigit()==true))return false
  if(left.isDigit()&&(right in "+-−－＋%％‰°"||right in ".,．，:：/／"&&getOrNull(index+1)?.isDigit()==true))return false
  return true
 }

 private fun Char.isAsrSeparator()=isWhitespace()||when(category){
  CharCategory.CONNECTOR_PUNCTUATION,CharCategory.DASH_PUNCTUATION,
  CharCategory.START_PUNCTUATION,CharCategory.END_PUNCTUATION,CharCategory.INITIAL_QUOTE_PUNCTUATION,
  CharCategory.FINAL_QUOTE_PUNCTUATION,CharCategory.OTHER_PUNCTUATION->true
  else->false
 }

 /** File recognition can leave short pauses between the turns of an earlier merged sentence. */
 class SpeakerTurns(rows:List<Utterance>,roster:List<VoiceReference> = emptyList(),
                    personFor:(VoiceReference)->String? = {it.personId}){
  private val ordered=rows.sortedBy{it.startSample}
  private val seenLabels=rows.mapNotNullTo(mutableSetOf()){it.sourceSpeaker}
  private val peopleByLabel=roster.filter{it.alias in seenLabels||it.providerId in seenLabels}.flatMap{ref->
   val person=personFor(ref)
   listOf(ref.alias to person,ref.providerId to person)
  }.groupBy({it.first},{it.second}).mapValues{(_,people)->people.distinct().singleOrNull()}
  private val latestEnd=LongArray(ordered.size)
  init {
   var end=0L
   ordered.forEachIndexed{index,turn->
    end=maxOf(end,turn.endSample)
    latestEnd[index]=end
   }
  }

  fun reproduces(old:Utterance):Boolean{
   if(!old.final||old.hidden||old.overrideText!=null||!TranscriptReducer.hasAudioAnchor(old)||
    !old.id.startsWith("${old.epoch}:${old.startSample}:")||old.epoch.startsWith("backfill:"))return false
   return matches(old,keepLive=false)
  }

  /** A later split can replace a coarse file row once all the old words are accounted for. */
  fun replacesCoarseFile(old:Utterance,visible:(Utterance)->Boolean):Boolean{
   if(!old.fullFileSentence()||!old.final||old.hidden||old.overrideText!=null||!TranscriptReducer.hasAudioAnchor(old))return false
   val parts=threeOverlapping(firstOverlapping(old.startSample),old)?:return false
   val (first,middle,last)=parts
   if(!sameFileReply(old,parts)||middle.startSample<old.startSample||middle.endSample>old.endSample)return false
   val text=spoken(old.rawText)
   val firstLength=spoken(first.rawText).length
   if(firstLength !in 1 until text.length||text.any{it !in '一'..'鿿'}||
    (text[firstLength-1] in chineseNumerals&&text[firstLength] in chineseNumerals))return false
   return corroborates(first,text.substring(0,firstLength))&&spoken(last.rawText)==text.substring(firstLength)&&
    parts.all(visible)
  }

  /** Keep independently timed speech when the coarser result contains no additional words. */
  fun preservesEarlierTurns(file:Utterance,clip:SampleRange?=null,words:JSONArray?=null,
                            independentFileSentence:()->Boolean={false}):Boolean{
   if(!file.final||file.hidden||file.overrideText!=null||!TranscriptReducer.hasAudioAnchor(file)||
    !file.epoch.startsWith("backfill:")||!file.id.startsWith("${file.epoch}:"))return false
   return matches(file,keepLive=true) || (clip!=null && words!=null && omittedReply(file,clip,words,independentFileSentence))
  }

  fun onlyOverlap(row: Utterance): Utterance? {
   val index = firstOverlapping(row.startSample)
   val first = ordered.getOrNull(index) ?: return null
   return first.takeIf {
    it.startSample < row.endSample && ordered.getOrNull(index + 1)?.let { next -> next.startSample < row.endSample } != true
   }
  }

  fun hasOverlap(row: Utterance): Boolean =
   ordered.getOrNull(firstOverlapping(row.startSample))?.let { it.startSample < row.endSample } == true

  fun mixedTextForFile(file: Utterance, retainedEnglish: (Utterance) -> Boolean = { false }): String? {
   if (!TranscriptReducer.hasAudioAnchor(file) || !file.final || file.hidden || file.overrideText != null ||
       !file.epoch.startsWith("backfill:") || !file.id.startsWith("${file.epoch}:")) return null
   val live = onlyOverlap(file) ?: return null
   if (live.recordingId != file.recordingId || live.hidden || !live.final || live.overrideText != null ||
       !TranscriptReducer.hasAudioAnchor(live) || live.startSample - file.startSample !in 0L..3200L ||
       file.endSample - live.endSample !in 0L..3200L) return null
   val text = MixedLanguageFinal.retainEnglish(file.rawText, live.rawText) ?: return null
   if (live.epoch.startsWith("backfill:")) {
    if (live.startSample != file.startSample || live.endSample != file.endSample || !retainedEnglish(live)) return null
   } else if (!live.id.startsWith("${live.epoch}:${live.startSample}:")) return null
   return text
  }

  private fun firstOverlapping(start:Long):Int{
   var low=0
   var high=ordered.size
   while(low<high){
    val mid=low+(high-low)/2
    if(latestEnd[mid]<=start)low=mid+1 else high=mid
   }
   return low
  }

  /** A second pass can bridge an entire spoken reply without returning any words at its location. */
  private fun omittedReply(file:Utterance,clip:SampleRange,words:JSONArray,independentFileSentence:()->Boolean):Boolean{
   val start=firstOverlapping(file.startSample)
   val parts=threeOverlapping(start,file) ?: return false
   val (first,middle,last)=parts
   val olderFile=first.epoch.startsWith("backfill:")
   val independentReply=if(olderFile){
    sameFileReply(file,parts)
   }else{
    if(parts.any{!validReplyPart(it,file,first.epoch)||!it.id.startsWith("${it.epoch}:${it.startSample}:")})return false
    fun identity(turn:Utterance):Pair<Boolean,String>?{
     val label=turn.sourceSpeaker?:return null
     if(label in peopleByLabel)return peopleByLabel[label]?.let{true to it}
     return label.toIntOrNull()?.takeIf{it in 0..9999 && it.toString()==label}?.let{false to label}
    }
    val outer=identity(first)?:return false
    val inner=identity(middle)?:return false
    outer==identity(last)&&outer.first==inner.first&&outer!=inner&&timedReply(file,parts)
   }
   if(!independentReply)return false

   val left=StringBuilder()
   val right=StringBuilder()
   var previous=file.startSample
   if(words.length() !in 2..4096||file.rawText.length>10000)return false
   for(i in 0 until words.length()){
    val word=words.optJSONObject(i)?:return false
    val token=word.opt("text") as? String ?: return false
    if(token.isEmpty()||token.any{it !in '一'..'鿿'})return false
    val range=timeRange(clip,word.opt("start_time"),word.opt("end_time"))?:return false
    if(range.start<previous||range.end>file.endSample)return false
    previous=range.end
    when{
     range.end<=middle.startSample-960 && range.end<=first.endSample+3200 -> left.append(token)
     range.start>=middle.endSample+960 && range.start>=last.startSample-3200 -> right.append(token)
     else -> return false
    }
   }
   if(left.isEmpty()||right.isEmpty()||left.toString()+right.toString()!=spoken(file.rawText))return false
   return maxOf(left.length,right.length)>=3 && corroborates(first,left.toString()) && corroborates(last,right.toString()) &&
    (!olderFile || independentFileSentence())
  }

  private fun sameFileReply(coarse:Utterance,parts:List<Utterance>):Boolean{
   val (first,middle,last)=parts
   // Compare labels only inside one pass. This cannot assign an identity across passes.
   return parts.all{validReplyPart(it,coarse,first.epoch)&&it.fullFileSentence()}&&
    !first.sourceSpeaker.isNullOrBlank()&&first.sourceSpeaker==last.sourceSpeaker&&
    !middle.sourceSpeaker.isNullOrBlank()&&middle.sourceSpeaker!=first.sourceSpeaker&&
    middle.endSample-middle.startSample<32000L&&timedReply(coarse,parts)
  }

  private fun validReplyPart(turn:Utterance,coarse:Utterance,epoch:String):Boolean=
   turn.recordingId==coarse.recordingId&&turn.epoch==epoch&&epoch!=coarse.epoch&&
    turn.final&&!turn.hidden&&turn.overrideText==null&&TranscriptReducer.hasAudioAnchor(turn)

  private fun Utterance.fullFileSentence():Boolean{
   if(!epoch.startsWith("backfill:"))return false
   val number=id.removePrefix("$epoch:").toIntOrNull()
   return number!=null&&number>=0&&id=="$epoch:$number"
  }

  private fun timedReply(coarse:Utterance,parts:List<Utterance>):Boolean{
   val (first,middle,last)=parts
   val reply=spoken(middle.rawText)
   return first.startSample-coarse.startSample in -3200L..3200L&&last.endSample-coarse.endSample in -3200L..3200L&&
    middle.startSample-first.endSample in 0L..11200L&&last.startSample-middle.endSample in 0L..11200L&&
    middle.endSample-middle.startSample>=8000L&&reply.length>=2&&reply.all{it in '一'..'鿿'}&&
    reply.toSet().size>=2&&!spoken(coarse.rawText).contains(reply)
  }

  // Ignore only ASR commas or periods. Retain meaningful words, numbers and question marks.
  private fun spoken(text:String)=text.filterNot{it=='，'||it=='。'}

  private fun corroborates(turn:Utterance,tokens:String):Boolean{
   val earlier=spoken(turn.rawText)
   return earlier==tokens||turn.endSample-turn.startSample<=6400&&earlier.length==1&&tokens.length==1&&
    earlier[0] in "嗯呃额唔啊"&&tokens[0] in "嗯呃额唔啊"
  }

  private fun threeOverlapping(start:Int,file:Utterance):List<Utterance>?{
   val result=ArrayList<Utterance>(3)
   for(i in start until ordered.size){
    val turn=ordered[i]
    if(turn.startSample>=file.endSample)break
    if(turn.endSample<=file.startSample)continue
    if(result.size==3)return null
    result.add(turn)
   }
   return result.takeIf{it.size==3}
  }

  private fun matches(old:Utterance,keepLive:Boolean):Boolean{
   val low=firstOverlapping(old.startSample)
   var end=old.startSample
   var cursor=0
   var firstSpeaker:String?=null
   var firstEpoch:String?=null
   var changedSpeaker=false
   for(i in low until ordered.size){
    val turn=ordered[i]
    if(turn.startSample>=old.endSample)break
    if(turn.endSample<=old.startSample)continue
    val label=turn.sourceSpeaker?.takeIf{it.isNotBlank()}?:return false
    if(keepLive){
     if(turn.epoch.startsWith("backfill:")||!turn.id.startsWith("${turn.epoch}:${turn.startSample}:")||
      (firstEpoch!=null&&turn.epoch!=firstEpoch)||minOf(turn.endSample,old.endSample)-maxOf(turn.startSample,old.startSample)<8_000L)return false
     if(label !in peopleByLabel&&label.toIntOrNull()?.takeIf{it in 0..9999&&it.toString()==label}==null)return false
     firstEpoch=turn.epoch
    }
    val speaker=if(label in peopleByLabel)peopleByLabel[label]?.let{"person:$it"}?:return false else "local:$label"
    if(turn.recordingId!=old.recordingId||!turn.final||turn.hidden||turn.overrideText!=null||
     turn.rawText.isBlank()||!TranscriptReducer.hasAudioAnchor(turn))return false
    // 16 kHz PCM. A second provider pass can shift either outer edge slightly.
    val gap=turn.startSample-end
    if(firstSpeaker==null){
     if(gap !in -3200L..3200L)return false
    }else if(gap !in 0L..11200L)return false
    if(!old.rawText.safeWordBoundary(cursor)||!old.rawText.startsWith(turn.rawText,cursor))return false
    if(cursor>0&&old.rawText[cursor-1] in chineseNumerals&&old.rawText[cursor] in chineseNumerals)return false
    cursor+=turn.rawText.length
    if(firstSpeaker==null)firstSpeaker=speaker else if(firstSpeaker!=speaker)changedSpeaker=true
    end=turn.endSample
   }
   return changedSpeaker&&cursor==old.rawText.length&&old.endSample-end in -3200L..3200L
  }
 }

 class Coverage(ranges:List<SampleRange>){
  private val merged=buildList<SampleRange> {
   for(range in ranges.asSequence().filter{it.end>it.start}.sortedBy{it.start}){
    val last=lastOrNull()
    if(last!=null&&last.end>=range.start)set(lastIndex,SampleRange(last.start,maxOf(last.end,range.end)))
    else add(range)
   }
  }

  fun contains(start:Long,end:Long):Boolean {
   if(start<0||end<=start)return false
   val index=merged.binarySearchBy(start){it.start}
   val floor=if(index>=0)index else -index-2
   return floor>=0&&merged[floor].end>=end
  }
  fun intersects(start:Long,end:Long):Boolean {
   val at=merged.binarySearchBy(start){it.end}
   val next=if(at>=0)at+1 else -at-1
   return next<merged.size && merged[next].start<end
  }
 }
}
