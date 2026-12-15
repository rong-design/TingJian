package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance

internal enum class HistoryPlayStage { WAIT_CONSENT, CHECK_SOURCE, WAIT_PAUSE, READY }

internal object HistoryPlaybackPolicy {
 fun quiet(mode:String,recovering:Boolean,micReleased:Boolean)=micReleased&&!recovering&&mode in setOf("OFF","PAUSED","AUDIO_INTERRUPTED")

 fun request(mode:String,recovering:Boolean,micReleased:Boolean):HistoryPlayStage? = when {
  mode.startsWith("ENROLL")||mode=="PREPARING" -> null
  quiet(mode,recovering,micReleased) -> HistoryPlayStage.READY
  else -> HistoryPlayStage.WAIT_CONSENT
 }

 fun canStart(stage:HistoryPlayStage,mode:String,recovering:Boolean,micReleased:Boolean):Boolean = when(stage) {
  HistoryPlayStage.WAIT_CONSENT, HistoryPlayStage.CHECK_SOURCE -> false
  HistoryPlayStage.WAIT_PAUSE -> micReleased&&!recovering&&mode=="PAUSED"
  HistoryPlayStage.READY -> quiet(mode,recovering,micReleased)
 }

 fun sourceStillPlayable(expected:Utterance,current:Utterance?,recordingId:String,start:Long,end:Long)=
  current==expected&&!expected.hidden&&expected.recordingId==recordingId&&TranscriptReducer.hasAudioAnchor(expected)&&
   start>=expected.startSample&&end>start&&end<=expected.endSample

 fun routeMatches(expected:Set<Int>?,current:Set<Int>?)=
  expected==current&&(expected==null||expected.size==1)
 fun actualRouteChanged(previous:Int?,current:Int?,expected:Set<Int>?)=
  if(previous!=null)previous!=current else current!=null&&expected!=null&&current !in expected
}
