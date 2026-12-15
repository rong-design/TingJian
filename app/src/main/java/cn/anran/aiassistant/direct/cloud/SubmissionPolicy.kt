package cn.anran.aiassistant.direct.cloud

enum class SubmissionOutcome { ACCEPTED, REJECTED, UNKNOWN }
object SubmissionPolicy {
 fun pauseFile(state:String)=if(state=="SUBMITTING")"UNKNOWN_SUBMISSION"else state
 fun pauseVoice(state:String,submitted:Boolean,hasProviderId:Boolean)=if(submitted&&!hasProviderId)"UNKNOWN_SUBMISSION"else state
 fun classify(http:Int,code:String):SubmissionOutcome=when {
  http==200&&code=="20000000"->SubmissionOutcome.ACCEPTED
  http in setOf(400,401,403,404,413)->SubmissionOutcome.REJECTED
  else->SubmissionOutcome.UNKNOWN
 }
}
