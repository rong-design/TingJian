package cn.anran.aiassistant.direct.maintenance

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

class MaintenanceBusy:IllegalStateException("MAINTENANCE_BUSY")
/** Synchronous operations only: a lease must be released on its acquiring thread. */
object OperationGate {
 private val lock=ReentrantReadWriteLock(true)
 private val pending=AtomicBoolean(false)
 val epoch=AtomicLong(0)
 val startupBarrier=AtomicBoolean(false)
 val busy:Boolean get()=pending.get()||startupBarrier.get()
 val owner:Boolean get()=lock.isWriteLockedByCurrentThread
 fun enter():Boolean {if(busy&&!owner)return false;lock.readLock().lock();if(busy&&!owner){lock.readLock().unlock();return false};return true}
 fun leave(){lock.readLock().unlock()}
 fun assertAvailable(){if(busy&&!owner)throw MaintenanceBusy()}
 fun <T> shared(block:()->T):T{if(!enter())throw MaintenanceBusy();try{return block()}finally{leave()}}
 /** Workers awaited by maintenance must never wait for its exclusive lock. */
 fun <T> tryShared(block:()->T):T? {
  val reader=lock.readLock()
  if(busy||!reader.tryLock())return null
  return try{if(busy)null else block()}finally{reader.unlock()}
 }
 fun queued(expectedEpoch:Long,block:()->Unit){lock.readLock().lock();try{if(epoch.get()==expectedEpoch&&(!startupBarrier.get()||owner))block()}finally{lock.readLock().unlock()}}
 /** Background maintenance must yield to work already in progress, never pause cloud submissions. */
 internal fun <T> tryExclusiveIdle(block:()->T):T? {
  val writer=lock.writeLock()
  if(busy||owner||!writer.tryLock())return null
  return try{if(busy)null else block()}finally{writer.unlock()}
 }
 fun <T> exclusive(beforeWait:()->Unit={},block:()->T):T {
  check(pending.compareAndSet(false,true)){"MAINTENANCE_BUSY"};var acquired=false
  try{beforeWait();acquired=lock.writeLock().tryLock(60,TimeUnit.SECONDS);check(acquired){"OPERATIONS_NOT_QUIESCENT"};return block()}
  finally{pending.set(false);if(acquired)lock.writeLock().unlock()}
 }
}
