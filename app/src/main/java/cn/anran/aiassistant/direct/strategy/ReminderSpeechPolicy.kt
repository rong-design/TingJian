package cn.anran.aiassistant.direct.strategy

/** Keep the complete reminder on screen. Never silently discard speech merely because it is too long. */
internal object ReminderSpeechPolicy {
 const val BRIEF="有一条对话提醒，请查看。"
 const val MAX_SPOKEN_CHARS=48
 private val emptyNotice=Regex("^(?:有一条(?:对话)?提醒(?:[,，。 ]*请查看)?|请查看(?:对话)?提醒)[。.!！]?$")
 /** An old result may only contain the screen detail. Retain a complete sentence, never a truncated number or negation. */
 fun spokenText(proposed:String?,detail:String):String {
  val phrase=proposed?.trim()
  if(phrase!=null&&phrase.length in 1..MAX_SPOKEN_CHARS&&phrase.none(Char::isISOControl)&&!emptyNotice.matches(phrase))return phrase
  val text=detail.trim()
  if(text.length in 1..MAX_SPOKEN_CHARS)return text
  val end=text.indexOfFirst{it in "。！？!?；;"}
  return if(end in 1 until MAX_SPOKEN_CHARS)text.substring(0,end+1)else BRIEF
 }
 fun channel(hasSelectedOutput:Boolean)=if(hasSelectedOutput)"PRIVATE_AUDIO" else "TEXT"
 fun failedBeforePlayback(reason:String?,error:String?):String {
  val codes=setOf(reason,error)
  return when {
   "SYSTEM_AUDIO_BLOCKED" in codes->"TEXT_SYSTEM_AUDIO_BLOCKED"
   "AUDIO_FOCUS_DENIED" in codes->"TEXT_AUDIO_FOCUS_DENIED"
   codes.any{it in setOf("REMINDER_ROUTE_SELECTION_CHANGED","OUTPUT_ROUTE_REFUSED","OUTPUT_ROUTE_NOT_CONFIRMED",
    "OUTPUT_ROUTE_LOST","OUTPUT_ROUTE_CHANGED")}->"TEXT_OUTPUT_ROUTE_UNVERIFIED"
   else->"TEXT_PRIVATE_OUTPUT_UNAVAILABLE"
  }
 }
 fun <T> render(text:String,tooLong:(Exception)->Boolean,authorized:()->Boolean={true},directTextLimit:Int=24,synthesize:(String)->T):Pair<T,Boolean>{
  require(text.isNotBlank())
  check(authorized())
  val phrase=if(text.length<=directTextLimit)text else BRIEF
  return try{synthesize(phrase) to (phrase==BRIEF)}catch(error:Exception){
   if(phrase==BRIEF||!tooLong(error))throw error
   check(authorized())
   synthesize(BRIEF) to true
  }
 }
}
