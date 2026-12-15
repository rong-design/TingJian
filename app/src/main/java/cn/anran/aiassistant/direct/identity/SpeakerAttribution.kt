package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.Utterance

object SpeakerAttribution {
 fun retainExactFinalSpeaker(previous:Utterance?,next:Utterance):Utterance{
  if(previous==null||!previous.final||previous.hidden||!next.final||!next.sourceSpeaker.isNullOrBlank())return next
  if(previous.id!=next.id||previous.recordingId!=next.recordingId||previous.epoch!=next.epoch||previous.startSample!=next.startSample||previous.endSample!=next.endSample)return next
  return next.copy(sourceSpeaker=previous.sourceSpeaker)
 }
 fun turn(row:Utterance)=SpeakerTurn(row.id,row.recordingId,row.epoch,row.startSample,row.endSample,row.sourceSpeaker,row.final,row.hidden)
 fun automatic(row:Utterance,conflict:Boolean)=SpeakerAttributionPolicy.automatic(turn(row),conflict)
 fun assignment(row:Utterance,source:String,conflict:Boolean)=if(source=="CLOUD_FILE")SpeakerAttributionPolicy.rangeEligible(turn(row),conflict)else automatic(row,conflict)
}
