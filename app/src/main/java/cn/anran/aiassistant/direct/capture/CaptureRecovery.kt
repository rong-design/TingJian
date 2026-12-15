package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*
import java.io.File
import java.util.concurrent.CompletableFuture

data class CaptureRecoveryResult(val pending:CaptureGap?,val generation:Long)
object CaptureRecovery {
 private var future:CompletableFuture<CaptureRecoveryResult>?=null
 @Synchronized fun initialize(context:Context,force:Boolean=false):CompletableFuture<CaptureRecoveryResult>{
  if(force&&future?.isDone==true)future=null
  future?.takeUnless{it.isCompletedExceptionally}?.let{return it}
  val app=context.applicationContext
  return CompletableFuture.supplyAsync{OperationGate.shared{
   check(!MaintenanceLedger.pending(app)&&CaptureStatus.owner.get()==null&&OutputIsolation.broker.canCapture());val store=LocalStore.get(app);val generation=app.getSharedPreferences("settings",0).getLong("generation",0)
   ConversationDeletion.finishPending(app,store)
   AudioRetention.reconcile(store,generation)
   RuntimeRecoveryActions.reconcile(app)
   val lease=CaptureJournal.lease(app)?.takeIf{it.generation==generation&&it.logical?.let{logical->!ConversationDeletion.deletedLogical(store,generation,logical)}!=false&&it.recording?.let{recording->!ConversationDeletion.deletedRecording(store,generation,recording)}!=false}
   val allStaged=CaptureJournal.pending(app);val staged=allStaged.filterNot{ConversationDeletion.deletedGap(store,it.first)};var pending:CaptureGap?=null
   val acknowledgements=allStaged.toMutableList();val affected=mutableSetOf<String>()
   store.voices().recoverCapture()
   for(row in store.recordings().unfinished()){
    if(AudioRecoveries.deferred(app,row))continue
    AudioRecoveries.known(app,row,recordInterruption=lease?.recording!=row.id)
    affected+=row.id
   }
   store.runInTransaction{
    for((stagedGap,_) in staged){
     if(stagedGap.generation!=generation)continue
     var adjusted=stagedGap
     val anchors=listOfNotNull(stagedGap.beforeRecordingId,stagedGap.afterRecordingId).distinct()
     for(id in anchors){
      val record=store.recordings().find(id)
      if(record?.endedAt!=null && record.endReason.endsWith("RECOVERED_REVIEW"))
       adjusted=GapPolicy.recoveredBoundary(adjusted,id,record.samples)
     }
     val old=store.gaps().find(adjusted.id)
     if(old==null||old.revision<=stagedGap.revision)store.gaps().put(adjusted)
     affected.addAll(anchors)
    }
    val leasedGap=lease?.gapId?.let{store.gaps().find(it)}?.takeIf{it.generation==generation}
    pending=leasedGap?.takeIf{it.state=="OPEN"}
    // A terminal gap is staged before its lease is removed. A crash between those writes
    // must not turn the already observed failure into another open interruption.
    if(lease!=null&&pending==null&&!(leasedGap?.state=="ABANDONED"&&leasedGap.durationMs==null)){
     val row=lease.recording?.let{store.recordings().find(it)}
     val gap=GapPolicy.unknown("PROCESS_INTERRUPTED",generation,lease.moment.wall,row?.id,row?.logicalId?.ifBlank{row.id},row?.samples,lease.id)
     val old=store.gaps().find(gap.id)
     pending=if(old==null){val raw=CaptureJournal.stage(app,gap);acknowledgements.add(gap to raw);store.gaps().put(gap);gap}else old.takeIf{it.state=="OPEN"};row?.let{affected+=it.id}
    }
    val open=store.gaps().openRows();require(open.size<=1000){"CAPTURE_OPEN_GAP_CAPACITY"};open.forEach{GapStore.anchors(store,it);affected.addAll(listOfNotNull(it.beforeRecordingId,it.afterRecordingId))}
    for((gap,_) in staged)if(gap.generation==generation)store.gaps().find(gap.id)?.let{GapStore.anchors(store,it)}
    store.gaps().orphan(pending?.id.orEmpty(),generation)
   }
   affected.forEach{cn.anran.aiassistant.direct.summary.SummaryRepository.invalidate(app,it)}
   for((gap,raw) in acknowledgements)CaptureJournal.acknowledge(app,gap.id,raw)
   // Keep a pending gap through cold starts; imported history has no runtime lease.
   val remaining=pending
   if(remaining==null)CaptureJournal.clearLease(app)else CaptureJournal.lease(app,CaptureLease(java.util.UUID.randomUUID().toString(),generation,CaptureClock.now(),null,null,null,remaining.id))
   CaptureRecoveryResult(remaining,generation)
  }}.also{future=it}
 }
 /** Used by a new service in the same process, so current persisted runtime evidence wins. */
 fun pending(context:Context):CaptureGap? {
  val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  val id=CaptureJournal.lease(context)?.takeIf{it.generation==generation}?.gapId?:return null
  val staged=CaptureJournal.pending(context).map{it.first}.firstOrNull{it.id==id&&it.generation==generation}
  val stored=LocalStore.get(context).gaps().find(id)?.takeIf{it.generation==generation}
  return listOfNotNull(staged,stored).maxByOrNull{it.revision}?.takeIf{GapPolicy.mayReconcilePending(it,generation,id)}
 }
}
