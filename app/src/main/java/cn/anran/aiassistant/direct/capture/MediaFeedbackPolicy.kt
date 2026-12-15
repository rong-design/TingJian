package cn.anran.aiassistant.direct.capture

enum class MediaFeedbackDecision { IGNORE, CONSUME, FEEDBACK }
/** Only one short press or explicit pause per currently audible reminder. Android key codes are ABI. */
class MediaFeedbackPolicy(private val started:Long){
 private var down:Pair<Int,Long>?=null;private var used=false;private var closed=false
 private fun current(now:Long)=!closed&&!used&&started>=0&&now>=started&&now-started<6000
 @Synchronized fun close(){closed=true;down=null}
 @Synchronized fun key(action:Int,code:Int,repeat:Int,eventAt:Long,downAt:Long,now:Long,canceled:Boolean=false):MediaFeedbackDecision {
  if(!current(now)||code !in setOf(79,85,126,127)||eventAt<started||eventAt>now||now-eventAt>1000||downAt<started||downAt>eventAt)return MediaFeedbackDecision.IGNORE
  if(canceled||repeat!=0){down=null;return MediaFeedbackDecision.CONSUME}
  if(action==0){if(eventAt==downAt)down=code to downAt;return MediaFeedbackDecision.CONSUME}
  if(action!=1)return MediaFeedbackDecision.IGNORE
  val press=down;down=null
  if(press!=(code to downAt)||eventAt-downAt>750)return MediaFeedbackDecision.CONSUME
  used=true;return MediaFeedbackDecision.FEEDBACK
 }
 @Synchronized fun pause(now:Long):Boolean {if(!current(now))return false;used=true;down=null;return true}
}
