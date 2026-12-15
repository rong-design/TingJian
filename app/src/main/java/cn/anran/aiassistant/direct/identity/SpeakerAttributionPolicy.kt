package cn.anran.aiassistant.direct.identity

import java.security.MessageDigest

data class SpeakerTurn(val id:String,val recording:String,val epoch:String,val start:Long,val end:Long,val tag:String?,val final:Boolean,val hidden:Boolean=false)
object SpeakerAttributionPolicy {
 const val MIN_SAMPLES=16000L
 fun conflict(turn:SpeakerTurn,other:SpeakerTurn)=turn.id!=other.id&&turn.recording==other.recording&&turn.epoch==other.epoch&&!other.hidden&&other.final&&other.end>other.start&&other.start<turn.end&&other.end>turn.start&&other.tag!=turn.tag
 fun rangeEligible(turn:SpeakerTurn,conflict:Boolean)=!turn.hidden&&turn.final&&turn.start>=0&&turn.end>turn.start&&turn.end-turn.start>=MIN_SAMPLES&&!conflict
 fun automatic(turn:SpeakerTurn,conflict:Boolean)=rangeEligible(turn,conflict)&&!turn.tag.isNullOrBlank()
 fun automatic(turn:SpeakerTurn,peers:List<SpeakerTurn>)=automatic(turn,peers.any{conflict(turn,it)})
 /** Numeric provider clusters are labels inside one epoch, never person identifiers. */
 fun anonymous(turn:SpeakerTurn,conflict:Boolean):String {
  if(!automatic(turn,conflict))return when{conflict->"匿名 · 发言重叠/归属不确定";!turn.final->"匿名 · 更新中";turn.end-turn.start<MIN_SAMPLES->"匿名 · 短语音归属不确定";else->"匿名 · 归属不确定"}
  val number=turn.tag?.toIntOrNull()?.takeIf{it in 0..9999&&it.toString()==turn.tag}?:return "匿名 · 归属不确定"
  var remaining=number+1;val letters=StringBuilder()
  while(remaining>0){remaining--;letters.append(('A'.code+remaining%26).toChar());remaining/=26}
  val scope=MessageDigest.getInstance("SHA-256").digest((turn.recording+"|"+turn.epoch).toByteArray()).take(4).joinToString(""){"%02x".format(it)}
  return "发言人 ${letters.reverse()} · 匿名片段 $scope"
 }
}
