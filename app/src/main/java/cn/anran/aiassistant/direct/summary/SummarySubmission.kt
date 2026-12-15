package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.sheets.LibraryNotice
import cn.anran.aiassistant.direct.sheets.LibraryContext
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.LogicalSummaryRequest
import org.json.JSONObject

internal enum class SummaryRetryRefusal(val canReplan:Boolean) {
 STATE_CHANGED(false), AUTHORIZATION_CHANGED(false), SOURCE_CHANGED(true), RULES_CHANGED(true), MODEL_CHANGED(true)
}

internal class SummaryRetryUnavailable(val reason:SummaryRetryRefusal):IllegalStateException(reason.name)

internal object SummarySubmission {
 const val WITHOUT_AIRTABLE="withoutAirtableForThisSummary"
 const val REPLACED_AIRTABLE_JOB="replacedAirtableJob"
 const val CAPTURE_BUSY="CAPTURE_BUSY_BEFORE_SUMMARY_SEND"
 const val TRANSCRIPT_PENDING="TRANSCRIPT_PENDING_BEFORE_SUMMARY_SEND"
 const val WORKER_STOPPED="SUMMARY_WORKER_STOPPED_BEFORE_SEND"
 const val CHANGED="SUMMARY_JOB_CHANGED_BEFORE_SEND"
 const val SOURCE_CHANGED="CONTEXT_OR_SOURCE_CHANGED_BEFORE_SEND"
 const val AIRTABLE_CONTEXT_PENDING="AIRTABLE_LOCAL_LOOKUP_PENDING_BEFORE_SEND"
 const val AIRTABLE_CONTEXT_CHANGED="AIRTABLE_CONTEXT_CHANGED_BEFORE_SEND"
 const val MODEL_CONFIGURATION_REQUIRED="ORIGINAL_MODEL_CONFIGURATION_REQUIRED"
 const val LOCAL_STORAGE_PENDING="SUMMARY_LOCAL_STORAGE_UNAVAILABLE_BEFORE_SEND"
 const val AUTHORIZATION_OFF="AUTHORIZATION_OFF_BEFORE_SEND"
 const val MAINTENANCE="SUMMARY_MAINTENANCE_BEFORE_SEND"
 const val PREVIOUS_UNCONFIRMED="PREVIOUS_CONFIG_SAME_INPUT_UNCONFIRMED"
 private const val CONFIRMED_RETRY="confirmedRetryRequest"

 fun canRetry(state:String)=state in setOf("UNKNOWN","NEEDS_REVIEW","PAUSED","WAITING_CONFIG")

 fun matchesRetry(expected:LogicalSummaryJob,current:LogicalSummaryJob?):Boolean =
  current==expected&&canRetry(expected.state)

 fun resumeOrReplan(resume:()->String,replan:()->String):String =
  try{resume()}catch(blocked:SummaryRetryUnavailable){
   if(blocked.reason.canReplan)replan() else throw blocked
  }

 fun nextRetryRequest(error:String?,requests:List<LogicalSummaryRequest>):LogicalSummaryRequest? =
  requests.firstOrNull{it.state in setOf("UNKNOWN","ERROR")}
   ?:if(error==PREVIOUS_UNCONFIRMED)requests.firstOrNull{it.state=="PREPARED"}else null

 fun confirmRetry(plan:JSONObject,request:LogicalSummaryRequest?){
  plan.remove("crossConfigRetryAcknowledged")
  plan.remove(CONFIRMED_RETRY)
  if(request!=null)plan.put(CONFIRMED_RETRY,request.id)
  if(request?.kind=="FINAL" && request.state=="ERROR" && request.error==SummaryOutputIssue.CITATION_FIELDS.code &&
   plan.optString("final")==request.id)plan.put("selectGroundedFinal",request.id)
 }

 fun selectGroundedFinal(plan:JSONObject,request:LogicalSummaryRequest):Boolean =
  request.kind=="FINAL" && request.state=="PREPARED" && request.attempts>0 &&
   previousUnknownAcknowledged(plan,request.id) && plan.optString("final")==request.id && plan.optString("selectGroundedFinal")==request.id

 fun previousUnknownAcknowledged(plan:JSONObject,requestId:String):Boolean =
  plan.optString(CONFIRMED_RETRY)==requestId

 fun prepareRejectedMapForExplicitReplan(request:LogicalSummaryRequest):LogicalSummaryRequest? =
  request.takeIf{it.kind=="MAP"&&it.state=="ERROR"&&
   (it.error in setOf(SummaryOutput.LEGACY_REJECTED,SummaryTransport.TRUNCATED_OUTPUT,SummaryTransport.OUTPUT_NOT_JSON)||
    SummaryOutputIssue.of(it.error)!=null)}
   ?.copy(state="PREPARED",error=null,submittedAt=null)

 fun approvedUnconfirmedMap(expected:LogicalSummaryJob,current:LogicalSummaryJob?,requests:List<LogicalSummaryRequest>):LogicalSummaryRequest? =
  if(expected.state=="UNKNOWN"&&matchesRetry(expected,current)&&requests.none{it.state=="SUBMITTING"})
   nextRetryRequest(expected.error,requests)?.takeIf{it.kind=="MAP"&&it.state=="UNKNOWN"&&
    it.logicalId==expected.logicalId&&it.generation==expected.generation}
  else null

 fun contextError(reason:LibraryNotice.State):String{
  require(!reason.result)
  val root=if(reason.retryable)AIRTABLE_CONTEXT_PENDING else AIRTABLE_CONTEXT_CHANGED
  return "$root:${reason.name}"
 }

 fun contextReason(error:String?):LibraryNotice.State? {
  val root=error?.substringBefore(':')?:return null
  if(root !in setOf(AIRTABLE_CONTEXT_PENDING,AIRTABLE_CONTEXT_CHANGED))return null
  val value=error.substringAfter(':',"")
  return LibraryNotice.State.entries.firstOrNull{
   it.name==value&&!it.result&&(root==AIRTABLE_CONTEXT_PENDING)==it.retryable
  }
 }

 fun baseError(error:String?):String? = if(contextReason(error)!=null)error?.substringBefore(':') else error

 fun canSkipWaitingHistory(state:String?,error:String?):Boolean =
  state=="WAITING_ACTIVE"&&contextReason(error)?.retryable==true

 fun canReplaceWaitingHistory(expected:LogicalSummaryJob,current:LogicalSummaryJob?,finalRequest:LogicalSummaryRequest?):Boolean =
  expected==current&&canSkipWaitingHistory(expected.state,expected.error)&&unsentFinal(expected,finalRequest)

 private fun unsentFinal(job:LogicalSummaryJob,request:LogicalSummaryRequest?):Boolean =
  request?.kind=="FINAL"&&request.state=="PREPARED"&&request.logicalId==job.logicalId&&request.generation==job.generation

 fun canRestoreHistoryAfterFallback(fallback:LogicalSummaryJob,current:LogicalSummaryJob?,original:LogicalSummaryJob,
  finalRequest:LogicalSummaryRequest?):Boolean =
  fallback==current&&fallback.state=="COMPLETE"&&fallback.logicalId==original.logicalId&&
   fallback.generation==original.generation&&original.state=="SUPERSEDED"&&unsentFinal(original,finalRequest)&&
   runCatching{JSONObject(fallback.plan).optString(REPLACED_AIRTABLE_JOB)==original.id}.getOrDefault(false)

 fun samePlanExceptAirtable(old:LogicalSummaryJob,replacement:LogicalSummaryJob):Boolean =
  old.logicalId==replacement.logicalId&&old.generation==replacement.generation&&old.inputHash==replacement.inputHash&&
   old.model==replacement.model&&old.providerFingerprint==replacement.providerFingerprint&&old.configRevision==replacement.configRevision&&
   runCatching{
    SummaryPolicy.encode(LibraryContext.publicPolicy(JSONObject(old.policy)))==
     SummaryPolicy.encode(LibraryContext.publicPolicy(JSONObject(replacement.policy)))
   }.getOrDefault(false)

 /** A local deferral keeps the original request and its attempt count. */
 fun stage(request:LogicalSummaryRequest,now:Long,persist:(LogicalSummaryRequest)->String?):LogicalSummaryRequest {
  require(request.state=="PREPARED")
  val attempt=request.copy(state="SUBMITTING",attempts=request.attempts+1,submittedAt=now,error=null)
  val reason=persist(attempt)
  return if(reason==null)attempt else request.copy(error=reason)
 }
}
