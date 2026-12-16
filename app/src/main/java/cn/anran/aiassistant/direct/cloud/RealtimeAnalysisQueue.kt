package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.AnalysisRun
import cn.anran.aiassistant.direct.strategy.AnalysisSource
import okhttp3.Call

internal sealed interface AnalysisDispatch {
 data object Covered:AnalysisDispatch
 data class Unsent(val message:String,val retryFresh:Boolean=false):AnalysisDispatch
}

/** Events that arrive during a batch are remembered until that producer checks the queue again. */
internal class RealtimeAnalysisQueue {
 class Ticket(val recording:String,val generation:Long){
  internal var signaled=false
  internal var call:Call?=null
 }
 private val pending=mutableMapOf<String,Ticket>()

 @Synchronized fun offer(recording:String,generation:Long):Ticket?{
  val current=pending[recording]
  if(current!=null&&generation<current.generation)return null
  if(current?.generation==generation){current.signaled=true;return null}
  current?.call?.cancel()
  return Ticket(recording,generation).also{pending[recording]=it}
 }

 @Synchronized fun begin(ticket:Ticket):Boolean{
  if(pending[ticket.recording]!==ticket)return false
  ticket.signaled=false
  return true
 }

 @Synchronized fun next(ticket:Ticket,drain:Boolean):Boolean{
  if(pending[ticket.recording]!==ticket)return false
  if(drain||ticket.signaled)return true
  pending.remove(ticket.recording)
  return false
 }

 @Synchronized fun release(ticket:Ticket){if(pending[ticket.recording]===ticket)pending.remove(ticket.recording)}
 @Synchronized fun owns(ticket:Ticket):Boolean=pending[ticket.recording]===ticket
 @Synchronized fun register(ticket:Ticket,call:Call):Boolean{
  if(pending[ticket.recording]!==ticket)return false
  check(ticket.call==null)
  ticket.call=call
  return true
 }
 @Synchronized fun finish(ticket:Ticket,call:Call){if(ticket.call===call)ticket.call=null}
 @Synchronized fun clear(){pending.values.forEach{it.call?.cancel()};pending.clear()}
}

internal fun AnalysisRun.knownUnsent()=state=="CANCELLED_BEFORE_SEND"&&error=="DIALOGUE_SOURCE_OR_CONTEXT_CHANGED_NO_SUBMISSION"

internal fun AnalysisRun.realtimeLimitReached()=
 kind=="REALTIME"&&state=="ERROR"&&error==ArkFailurePolicy.USAGE_LIMIT

// The usage ledger may outlive the recording. Keep the reason without keeping response text.
private val arkHttpStatus=Regex("ARK_(HTTP_[1-5][0-9]{2})_NO_AUTORETRY")
internal fun AnalysisRun.requestUsageStatus():String=when{
 kind!="REALTIME"||state!="ERROR"->state
 realtimeLimitReached()->"USAGE_LIMIT"
 else->arkHttpStatus.matchEntire(error.orEmpty())?.groupValues?.get(1)?:state
}

internal class AnalysisSourceCoverage {
 private val attempted=mutableMapOf<String,Int>()
 fun record(sources:List<AnalysisSource>){
  sources.forEach{source->attempted.merge(source.id,source.revision,::maxOf)}
 }
 fun record(sources:List<AnalysisSource>,outcome:AnalysisDispatch){
  if(outcome==AnalysisDispatch.Covered)record(sources)
 }
 fun novel(sources:List<AnalysisSource>):List<AnalysisSource> = sources.filter{(attempted[it.id]?:Int.MIN_VALUE)<it.revision}
}
