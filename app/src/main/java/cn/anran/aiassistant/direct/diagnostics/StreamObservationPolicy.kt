package cn.anran.aiassistant.direct.diagnostics

internal data class StreamWriteObservation(val committedAt:Long,val queuedMs:Long,val writeMs:Long)

object StreamObservationPolicy {
 fun age(at:Long?,now:Long):Long?=at?.takeIf{it>=0&&now>=it}?.let{now-it}
 fun recent(value:Long?,at:Long?,now:Long):Long?=value?.takeIf{it>=0&&age(at,now)?.let{age->age<5000}==true}
 internal fun write(queuedAt:Long,startedAt:Long,committedAt:Long):StreamWriteObservation?{
  val queue=age(queuedAt,startedAt)?:return null
  val transaction=age(startedAt,committedAt)?:return null
  return StreamWriteObservation(committedAt,queue,transaction)
 }
}
