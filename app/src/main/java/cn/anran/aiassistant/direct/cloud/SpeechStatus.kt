package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.identity.VoiceReference

internal fun needsParticipantRefresh(person:String,selected:Set<String>,eligible:Set<String>,
                                     active:List<VoiceReference>,pending:Boolean):Boolean =
 !pending && person in selected && eligible.isNotEmpty() && active.none { it.sampleId in eligible }

data class SpeechStrategy(
 val recordingId:String,
 val generation:Long,
 val revision:Long,
 val requestedHotwords:Int,
 val voiceSamples:Set<String> = emptySet(),
)

data class SpeechStatus(
 val label:String="云识别未启用",
 val epoch:String?=null,
 val connectedAt:Long?=null,
 val connectMs:Long?=null,
 val error:String?=null,
 val confirmedStrategy:SpeechStrategy?=null,
) {
 internal fun withStreamState(streamEpoch:String,label:String,error:String?=null,strategy:SpeechStrategy?=null):SpeechStatus =
  if(epoch==streamEpoch)copy(label=label,error=error,confirmedStrategy=strategy)else this

 internal fun strategyFor(recordingId:String?,generation:Long):SpeechStrategy? =
  confirmedStrategy?.takeIf{it.recordingId==recordingId&&it.generation==generation}

 internal fun confirmedVoiceSamples(recordingId:String?,generation:Long):Set<String> =
  strategyFor(recordingId,generation)?.voiceSamples.orEmpty()
}
