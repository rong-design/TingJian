package cn.anran.aiassistant.direct.cloud
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock
/** Acquire before OperationGate: one text HTTP request across realtime and summary pipelines. */
object TextRequests {
 private val lock=ReentrantLock(true)
 fun <T> serial(block:()->T):T=lock.withLock{block()}
 /** Check after waiting for the shared model slot, not before joining its queue. */
 fun <T> serialIf(allowed:()->Boolean,block:()->T):T?=lock.withLock{if(allowed())block()else null}
 /** An explicit spoken question should not wait behind an entire summary. */
 fun <T> trySerial(timeoutMs:Long,block:()->T):T?{
  if(!lock.tryLock(timeoutMs,TimeUnit.MILLISECONDS))return null
  return try{block()}finally{lock.unlock()}
 }
}
