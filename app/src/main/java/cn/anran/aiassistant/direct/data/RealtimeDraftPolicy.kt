package cn.anran.aiassistant.direct.data

import java.text.Normalizer
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** An unlocated draft's stored sample is how much audio had been sent when it arrived. */
internal object RealtimeDraftPolicy {
 const val UPDATE_SAMPLES=48_000L
 const val FINAL_GRACE_SAMPLES=32_000L
 private const val chineseNumbers="零〇一二两三四五六七八九十百千万亿兆壹贰叁肆伍陆柒捌玖拾佰仟"
 private const val numericSeparators=".,/:-~点"
 private val simpleCount=Regex("[一二两三四五六七八九1-9]个")
 private const val negations="不没无未非勿莫别禁拒撤"
 private val rolesAndDirections=Regex("甲方|乙方|丙方|丁方|买方|卖方|我方|对方|供方|需方|收款|付款|支付|收入|支出|收取|付出|发货|退货|退款|提前|推迟|增加|减少|上调|下调|上升|下降|同意|反对|批准|驳回|正数|负数|负责")
 private val protectedTerms=Regex("[a-z0-9${chineseNumbers}+%‰.,/点:~\\-]+|取消|[不没无未非勿莫别禁拒撤正负]|${rolesAndDirections.pattern}")
 private fun numeric(char:Char)=char.isDigit()||char in chineseNumbers
 private val literalNotation=Regex("[\\p{IsLatin}\\p{Sc}\\p{Sm}\\p{So}*^＝＃#²³]")
 private val measureUnit=Regex("人民币|美元|欧元|日元|元|千克|公斤|毫克|克|毫升|升|千米|公里|厘米|毫米|米|小时|分钟|秒|吨|斤|亩|件|份|个")

 // Case, word boundaries and punctuation can identify different English terms (e.g. C and C++).
 private fun preservesNotation(draft:String,settled:String):Boolean {
  if(!literalNotation.containsMatchIn(draft) && !literalNotation.containsMatchIn(settled))return true
  if(!settled.startsWith(draft))return false
  val next=settled.getOrNull(draft.length)?:return true
  val last=draft.lastOrNull()?:return false
  fun identifier(c:Char)=c.isDigit() || literalNotation.matches(c.toString()) || c in "_+#./-"
  return !identifier(last) || !identifier(next)
 }

 private fun streamDraft(row:Utterance)=row.id.startsWith("${row.epoch}:draft:")||row.id=="${row.epoch}:draft"

 // Retain the provider's distinction without assigning a person to unlocated words.
 fun speakerDraftPrefix(epoch:String,label:String):String {
  val hash=MessageDigest.getInstance("SHA-256").digest("$epoch\u0000$label".toByteArray(Charsets.UTF_8))
  return "$epoch:draft:speaker:"+Base64.getUrlEncoder().withoutPadding().encodeToString(hash)+":"
 }

 private fun agreesWithSpeaker(draft:Utterance,other:Utterance):Boolean {
  if(draft.sourceSpeaker!=null && draft.sourceSpeaker!=other.sourceSpeaker)return false
  val prefix="${draft.epoch}:draft:speaker:"
  if(!draft.id.startsWith(prefix))return true
  if(other.id.startsWith(prefix))return draft.id.substringBeforeLast(':')==other.id.substringBeforeLast(':')
  return other.sourceSpeaker?.let{draft.id.startsWith(speakerDraftPrefix(draft.epoch,it))}==true
 }

 /** The preceding packet may already have saved another speaker or an edited final at this point. */
 fun canRetireAtArrival(draft:Utterance,incoming:List<Utterance>,stored:List<Utterance>,humanSpeaker:(String)->Boolean):Boolean {
  if(incoming.any{it.final && it.recordingId==draft.recordingId && it.epoch==draft.epoch &&
    draft.endSample>=it.startSample && draft.endSample-it.endSample<=FINAL_GRACE_SAMPLES && humanSpeaker(it.id)})return false
  val covering=stored.filter{it.final && !it.hidden && TranscriptReducer.hasAudioAnchor(it) &&
   it.recordingId==draft.recordingId && draft.endSample in it.startSample..it.endSample}
  if(covering.isEmpty())return true
  val known=covering.singleOrNull()?:return false
  return known.overrideText==null && agreesWithSpeaker(draft,known) && incoming.any{
   it.final && it.id==known.id && it.epoch==draft.epoch && TranscriptReducer.hasAudioAnchor(it) &&
    draft.endSample in it.startSample..it.endSample}
 }

 fun compatibleBoundedText(draft:String,settled:String):Boolean {
  if(!preservesNotation(draft,settled))return false
  val before=normalized(draft)
  val after=normalized(settled)
  return before.isNotEmpty() && before.length<=after.length && matchesPrefix(before,after)
 }

 fun updated(previous:Utterance,next:Utterance):Boolean {
  if(!streamDraft(previous)||!streamDraft(next)||next.endSample<previous.endSample||
   next.endSample-previous.endSample>UPDATE_SAMPLES||!agreesWithSpeaker(previous,next)||
   !preservesNotation(previous.rawText,next.rawText))return false
  val aggregate=TranscriptReducer.provisionalAggregate(previous)
  if(aggregate&&!TranscriptReducer.provisionalAggregate(next))return false
  val stated=normalized(previous.rawText)
  val update=normalized(next.rawText)
  return stated.isNotEmpty()&&update.length>=stated.length&&matchesPrefix(stated,update,allowFuzzy=false)
 }

 fun resolved(previous:Utterance,final:Utterance,allowReadAhead:Boolean):Boolean {
  if(!streamDraft(previous)||previous.endSample<final.startSample||
   previous.endSample-final.endSample>(if(allowReadAhead)FINAL_GRACE_SAMPLES else 0L)||
   !agreesWithSpeaker(previous,final) ||
   final.overrideText!=null || !preservesNotation(previous.rawText,final.rawText))return false
  val stated=normalized(previous.rawText)
  val settled=normalized(final.rawText)
  if(stated.isEmpty()||stated.length>settled.length)return false
  // An aggregate can span multiple turns. One shorter or approximate final cannot settle it.
  if(TranscriptReducer.provisionalAggregate(previous))return previous.rawText==final.rawText
  if(previous.endSample>final.endSample)return previous.rawText==final.rawText
  return matchesPrefix(stated,settled,allowFuzzy=false)
 }

 // Visit each interval edge once. Hundreds of overlapping finals should be cheap to reject.
 private fun uniqueFinalAtDrafts(drafts:List<Utterance>,finals:List<Utterance>):List<Pair<Utterance,Utterance>> {
  val settled=finals.filter{it.final && !it.hidden && TranscriptReducer.hasAudioAnchor(it)}.groupBy{it.recordingId}
  return buildList{
   for((recording,rows) in drafts.groupBy{it.recordingId}){
    val turns=settled[recording]?:continue
    val ends=turns.sortedByDescending{it.endSample}
    val starts=turns.sortedByDescending{it.startSample}
    val active=linkedSetOf<Utterance>()
    var end=0
    var start=0
    for(row in rows.sortedByDescending{it.endSample}){
     while(end<ends.size && ends[end].endSample>=row.endSample)active.add(ends[end++])
     while(start<starts.size && starts[start].startSample>row.endSample)active.remove(starts[start++])
     active.singleOrNull()?.takeIf{it.epoch==row.epoch}?.let{add(row to it)}
    }
   }
  }
 }

 fun confirmedDuplicates(drafts:List<Utterance>,finals:List<Utterance>):List<Pair<Utterance,Utterance>> {
  val pending=drafts.filter{streamDraft(it)&&!it.final&&!it.hidden&&it.overrideText==null}
  return uniqueFinalAtDrafts(pending,finals).asReversed().filter{(row,final)->resolved(row,final,allowReadAhead=false)}
 }

 /** Only collapses rows for reading. A later overlapping turn or a manual edit restores the row. */
 fun forReading(rows:List<Utterance>,finals:List<Utterance>,protected:Set<String>):List<Utterance> {
  val candidates=rows.filter{!it.final && !it.hidden && it.overrideText==null && it.id !in protected &&
   streamDraft(it) && !TranscriptReducer.provisionalAggregate(it) && it.rawText.length in 32..512}
  if(candidates.isEmpty())return rows
  val shown=rows.filter{it.final}.associateBy{it.id}
  val collapsed=mutableSetOf<String>()
  var longer:Utterance?=null
  var longerFinal:String?=null
  for((draft,target) in uniqueFinalAtDrafts(candidates,finals)){
    if(shown[target.id]!=target || draft.endSample==target.startSample || draft.endSample==target.endSample ||
     target.overrideText!=null || target.id in protected ||
     !agreesWithSpeaker(draft,target))continue
    if(!preservesNotation(draft.rawText,target.rawText))continue
    val corroborated=longer?.let{later -> longerFinal==target.id && later.endSample-draft.endSample in 1..UPDATE_SAMPLES &&
     later.rawText.length>draft.rawText.length && later.rawText.startsWith(draft.rawText)}==true
    val longMatch=sameLongPassage(draft.rawText,target.rawText,corroborated)
    if(longMatch || sameCountedPrefix(normalized(draft.rawText),normalized(target.rawText)))collapsed+=draft.id
    if(longMatch && !corroborated){longer=draft;longerFinal=target.id}
  }
  return if(collapsed.isEmpty())rows else rows.filterNot{it.id in collapsed}
 }

 private fun sameLongPassage(draft:String,final:String,corroborated:Boolean):Boolean{
  fun words(text:String):String{
   val original=normalized(text)
   return simpleCount.replace(original){ count ->
    val char=count.value.first()
    if(char.isDigit() || count.range.first>0 && numeric(original[count.range.first-1]))count.value
    else (if(char=='两')2 else "零一二三四五六七八九".indexOf(char)).toString()+"个"
   }
  }
  val before=words(draft)
  val minimum=if(corroborated)32 else 48
  if(before.length !in minimum..384)return false
  val after=words(final)
  val lead=before.take(8)
  if(!after.startsWith(lead) || after.indexOf(lead,1)>=0)return false
  val budget=if(before.length<48)2 else (before.length/7).coerceAtMost(8)
  val region=after.take(before.length+budget)
  if(region.length<before.length-budget)return false
  val endAnchor=before.takeLast(9).windowed(4).any{region.takeLast(16).contains(it)}
  if(!endAnchor || before.drop(before.length/3).windowed(12,3).none{region.indexOf(it)>=8 && after.indexOf(it)==after.lastIndexOf(it)})return false
  // Protect numbers, operators, English words, and changes to negation and its object.
  fun facts(text:String)=buildList{
   for(match in protectedTerms.findAll(text)){
    val negation=match.value=="取消" || match.value.first() in negations
    val unit=if(numeric(match.value.last()))measureUnit.matchAt(text,match.range.last+1)?.value.orEmpty() else ""
    add(if(negation)text.substring(match.range.first,minOf(text.length,match.range.last+3))else match.value+unit)
   }
  }
  val protected=facts(before)
  fun compatible(size:Int):Boolean{
   val prefix=region.take(size)
   val next=after.getOrNull(size)
   val dividesNumber=numeric(prefix.last()) && next!=null && (numeric(next)||next in numericSeparators||next in "%‰")
   return !dividesNumber && facts(prefix)==protected && editCost(before,prefix,budget,allowPrefix=false)<=budget
  }
  val sizes=maxOf(minimum,before.length-budget)..region.length
  if(before.length in sizes && compatible(before.length))return true
  return sizes.any{it!=before.length && compatible(it)}
 }

 private fun normalized(value:String):String {
  val text=Normalizer.normalize(value,Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace('−','-')
  return buildString{
   text.forEachIndexed{index,char->
    val leftNumber=text.getOrNull(index-1)?.let(::numeric)==true
    val rightNumber=text.getOrNull(index+1)?.let(::numeric)==true
    if(char.isLetterOrDigit()||char in numericSeparators&&leftNumber&&rightNumber||
     (char=='-'||char=='+')&&rightNumber||(char=='%'||char=='‰')&&leftNumber)append(char)
   }
  }
 }

 // Compare a spoken single-digit count with its formatted spelling. The complete count
 // and classifier are kept fixed; only surrounding words can have transcription revisions.
 private fun sameCountedPrefix(stated:String,updated:String):Boolean{
  if(stated.length<16 || stated.take(8)!=updated.take(8))return false
  val budget=(stated.length/5).coerceAtMost(5)
  val lookahead=updated.take(stated.length+budget)
  val left=simpleCount.find(stated)?:return false
  val right=simpleCount.find(lookahead)?:return false
  fun digit(count:String)=when(val value=count.first()){
   '两'->2
   in '1'..'9'->value.digitToInt()
   else->"零一二三四五六七八九".indexOf(value)
  }
  if(digit(left.value)!=digit(right.value))return false
  if(rolesAndDirections.findAll(stated).map{it.value}.toList()!=rolesAndDirections.findAll(lookahead).map{it.value}.toList())return false
  // Require surrounding text, including the tail of the draft, to identify the utterance.
  // Leave financial, negative and multi-number statements for exact comparison.
  val before=stated.substring(0,left.range.first)
  val after=stated.substring(left.range.last+1)
  val finalBefore=lookahead.substring(0,right.range.first)
  val finalAfter=lookahead.substring(right.range.last+1)
  if(before.length<8 || after.length<2 || !finalAfter.contains(after.takeLast(2)) ||
   listOf(before,after,finalBefore,finalAfter).any{
    it.any{c->numeric(c)||c in "+-%‰点正负不没无未非勿莫别禁拒撤" } || "取消" in it
   })return false
  val leftCost=editCost(before,finalBefore,budget,allowPrefix=false)
  if(leftCost>budget)return false
  val remaining=minOf(budget-leftCost,maxOf(1,after.length/5))
  return editCost(after,finalAfter,remaining,allowPrefix=true)<=remaining
 }

 private fun matchesPrefix(stated:String,updated:String,allowFuzzy:Boolean=true):Boolean {
  if(stated.isEmpty()||updated.isEmpty())return false
  if(updated.startsWith(stated)){
   val next=updated.getOrNull(stated.length)
   return !numeric(stated.last())||next==null||!(numeric(next)||next in numericSeparators||next=='%'||next=='‰')
  }
  if(!allowFuzzy||stated.length<6)return false
  val budget=(stated.length/5).coerceAtMost(5)
  if(updated.length<stated.length-budget)return false
  // Edit distance against the beginning of the newer sentence, within a narrow band.
  val width=minOf(updated.length,stated.length+budget)
  val compared=updated.take(width)
  if(stated.any{numeric(it)||it in negations} || compared.any{numeric(it)||it in negations} ||
   rolesAndDirections.findAll(stated).map{it.value}.toList()!=rolesAndDirections.findAll(compared).map{it.value}.toList() ||
   "取消" in stated || "取消" in compared)return false
  return editCost(stated,updated,budget,allowPrefix=true)<=budget
 }

 private fun editCost(stated:String,updated:String,budget:Int,allowPrefix:Boolean):Int{
  val unavailable=budget+1
  if(updated.length<stated.length-budget||!allowPrefix&&updated.length>stated.length+budget)return unavailable
  val width=minOf(updated.length,stated.length+budget)
  var last=IntArray(width+1){minOf(it,unavailable)}
  var row=IntArray(width+1){unavailable}
  for(index in 1..stated.length){
   val left=maxOf(1,index-budget)
   val right=minOf(width,index+budget)
   row[left-1]=if(left==1)minOf(index,unavailable)else unavailable
   for(column in left..right){
    row[column]=minOf(last[column]+1,row[column-1]+1,
     last[column-1]+if(stated[index-1]==updated[column-1])0 else 1)
   }
   if(right<width)row[right+1]=unavailable
   val saved=last
   last=row
   row=saved
  }
  return if(allowPrefix)((stated.length-budget).coerceAtLeast(0)..width).minOf{last[it]} else last[width]
 }
}
