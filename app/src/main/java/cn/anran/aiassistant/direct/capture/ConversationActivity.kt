package cn.anran.aiassistant.direct.capture

/** Physical output/rotation boundaries do not end a logical dialogue. Isolation permits text only. */
object ConversationActivity {
 private val occupiedModes=setOf("PREPARING","ACTIVE","OUTPUT_ISOLATED","OUTPUT_STOPPING")
 fun occupiesCloudPriority(capture:CaptureView):Boolean =
  capture.mode in occupiedModes||(capture.inputRecovering&&capture.logicalId!=null)

 fun blocksNewSummary(capture:CaptureView):Boolean =
  occupiesCloudPriority(capture)||capture.mode=="ENROLLING"||capture.mode=="ENROLL_PREPARING"

 /** A reminder may wait for the output's own microphone reopening before requesting a new lease. */
 fun waitingForOutputResume(capture:CaptureView,logical:String?):Boolean =
  !logical.isNullOrBlank()&&capture.logicalId==logical&&!capture.outputToken.isNullOrBlank()&&
   !capture.outputSourceRecording.isNullOrBlank()&&!capture.inputRecovering&&
   (capture.mode=="OUTPUT_ISOLATED"||capture.mode=="PREPARING")

 fun acceptsReminder(capture:CaptureView,sourceRecording:String,sourceLogical:String?):Boolean =
  matches(capture.mode,capture.sessionId,capture.logicalId,sourceRecording,sourceLogical,includeIsolation=true)||
   (sourceRecording.isNotBlank()&&waitingForOutputResume(capture,sourceLogical))

 fun matches(mode:String,activeRecording:String?,activeLogical:String?,sourceRecording:String,sourceLogical:String?,includeIsolation:Boolean=false):Boolean {
  if(mode!="ACTIVE"&&!(includeIsolation&&mode=="OUTPUT_ISOLATED"))return false
  if(sourceRecording.isBlank())return false
  if(!activeLogical.isNullOrBlank()&&!sourceLogical.isNullOrBlank()&&activeLogical!=sourceLogical)return false
  return activeRecording==sourceRecording||(!activeLogical.isNullOrBlank()&&!sourceLogical.isNullOrBlank()&&activeLogical==sourceLogical)
 }
}
