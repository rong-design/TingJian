package cn.anran.aiassistant.direct.sheets

import android.content.Context
import android.util.AtomicFile
import androidx.work.*
import cn.anran.aiassistant.direct.publication.*
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object SheetsJobs{
 fun minutes(c:Context)=c.getSharedPreferences("settings",0).getInt("sheets_interval",0)
 fun setMinutes(c:Context,value:Int){
  require(value in setOf(0,10,30,60))
  check(c.getSharedPreferences("settings",0).edit().putInt("sheets_interval",value).commit())
  val grant=SheetsAccess(c).usable()?:return
  val status=c.getSharedPreferences("sheets_status",0)
  for(key in status.all.keys.filter{it.startsWith("pending:"+grant.getString("revision")+":")}){
   wake(c,key.substringAfter("pending:"+grant.getString("revision")+":"),grant.getLong("generation"),grant.getString("revision"))
  }
 }
 fun timer(c:Context,revision:String,logical:String,due:Long){
  val job=OneTimeWorkRequestBuilder<SheetsTimerWorker>().addTag("tingjian-sheets")
   .setInputData(workDataOf("revision" to revision,"logical" to logical,"due" to due))
   .setInitialDelay((due-System.currentTimeMillis()).coerceAtLeast(0),TimeUnit.MILLISECONDS).build()
  WorkManager.getInstance(c).enqueueUniqueWork("sheets-timer:$revision:$logical",ExistingWorkPolicy.REPLACE,job)
 }
 fun erase(context:Context,logical:String){
  SheetsQueue.erase(LocalStore.get(context),logical)
  val prefix=InboxContent.hash(logical)+"."
  File(context.noBackupFilesDir,"sheets-outbox").listFiles().orEmpty().filter{it.isFile&&it.name.startsWith(prefix)}.forEach{check(it.delete()||!it.exists())}
  val prefs=context.getSharedPreferences("sheets_status",0)
  val editor=prefs.edit()
  prefs.all.keys.filter{it.endsWith(":$logical")&&it.substringBefore(':') in setOf("pending","last-correction","confirmed-edit")}.forEach{editor.remove(it)}
  editor.remove(prefix).remove("verified:$prefix").remove("version:$prefix").remove("reported:$prefix").commit()
 }
 fun corrected(context:Context,logical:String,generation:Long)=OperationGate.shared{synchronized(SheetsAccess.mutations){
  val grant=SheetsAccess(context).usable()?:return@synchronized
  if(grant.getLong("generation")!=generation)return@synchronized
  val store=LocalStore.get(context)
  if(ConversationDeletion.deletedLogical(store,generation,logical))return@synchronized
  val revision=grant.getString("revision")
  val queue=SheetsQueue(store,generation,revision)
  if(!queue.admitted(logical,grant.getLong("authorized_at"))||queue.paused(logical))return@synchronized
  val state=context.getSharedPreferences("sheets_status",0)
  val due=state.getLong("last-correction:$revision:$logical",0)+TimeUnit.MINUTES.toMillis(minutes(context).toLong())
  val delayed=due>System.currentTimeMillis()
  val append=queue.mark(logical,if(delayed)due else 0L)
  state.edit().putLong("pending:$revision:$logical",due)
   .putLong("reported:"+InboxContent.hash(logical)+".",System.currentTimeMillis())
   .putString(InboxContent.hash(logical)+".",if(delayed)"更正待同步 · "+java.text.DateFormat.getTimeInstance().format(java.util.Date(due)) else "更正待同步").apply()
  if(delayed)timer(context,revision,logical,due) else enqueue(context,revision,logical,append)
  Unit
 }}
 fun wake(context:Context,logical:String,generation:Long,expectedRevision:String?=null):Operation?{
  return OperationGate.shared{synchronized(SheetsAccess.mutations){
  val grant=SheetsAccess(context).usable()?.takeIf{
   it.getLong("generation")==generation&&(expectedRevision==null||it.getString("revision")==expectedRevision)
  }?:return@synchronized null
  val store=LocalStore.get(context)
  if(ConversationDeletion.deletedLogical(store,generation,logical))return@synchronized null
  val revision=grant.getString("revision")
  val queue=SheetsQueue(store,generation,revision)
  if(!queue.admitted(logical,grant.getLong("authorized_at"))||queue.paused(logical))return@synchronized null
  val append=queue.mark(logical)
  enqueue(context,revision,logical,append)
  }}
 }
 internal fun enqueue(context:Context,revision:String,logical:String,append:Boolean=false):Operation{
  val job=OneTimeWorkRequestBuilder<SheetsUploadWorker>().addTag("tingjian-sheets")
   .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
   .setInputData(workDataOf("logical" to logical,"revision" to revision))
   .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,45,TimeUnit.SECONDS).build()
  // Coalesce queued events. The first change after a claim keeps one successor.
  val policy=if(append)ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
  return WorkManager.getInstance(context).enqueueUniqueWork("sheets:$revision:$logical",policy,job)
 }
 fun retryPending(context:Context,revision:String,logical:String){
  // An explicit retry can pass a sleeping WorkManager backoff without cancelling an in-flight write.
  val job=OneTimeWorkRequestBuilder<SheetsUploadWorker>().addTag("tingjian-sheets")
   .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
   .setInputData(workDataOf("logical" to logical,"revision" to revision,"retryPending" to true))
   .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,45,TimeUnit.SECONDS).build()
  WorkManager.getInstance(context).enqueueUniqueWork("sheets-retry:$revision:$logical",ExistingWorkPolicy.KEEP,job)
 }
 fun start(context:Context){
  val grant=runCatching{SheetsAccess(context).usable()}.getOrNull()?:return
  val manager=WorkManager.getInstance(context)
  manager.enqueueUniquePeriodicWork("sheets-scan",ExistingPeriodicWorkPolicy.KEEP,
   PeriodicWorkRequestBuilder<SheetsScanWorker>(15,TimeUnit.MINUTES).addTag("tingjian-sheets").build())
  manager.enqueueUniqueWork("sheets-scan-now:${grant.getString("revision")}",ExistingWorkPolicy.KEEP,
   OneTimeWorkRequestBuilder<SheetsScanWorker>().addTag("tingjian-sheets").build())
 }
}

class SheetsTimerWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 override suspend fun doWork()=withContext(Dispatchers.IO){
  val grant=SheetsAccess(applicationContext).usable()
  val logical=inputData.getString("logical")?:return@withContext Result.failure()
  if(grant!=null&&grant.getString("revision")==inputData.getString("revision")){
   val due=inputData.getLong("due",0L)
   val queue=SheetsQueue(LocalStore.get(applicationContext),grant.getLong("generation"),grant.getString("revision"))
   if(due==0L||queue.due(logical)==due)
    SheetsJobs.wake(applicationContext,logical,grant.getLong("generation"),grant.getString("revision"))
  }
  Result.success()
 }
}

class SheetsScanWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 override suspend fun doWork()=withContext(Dispatchers.IO){
  val app=applicationContext
  val grant=runCatching{SheetsAccess(app).usable()}.getOrNull()?:return@withContext Result.success()
  if(OperationGate.busy)return@withContext Result.retry()
  try{
   val store=LocalStore.get(app)
   val revision=grant.getString("revision")
   val generation=grant.getLong("generation")
   val queue=SheetsQueue(store,generation,revision)
   fun current()=!isStopped&&SheetsAccess(app).current(revision)
   val pending=OperationGate.shared{synchronized(SheetsAccess.mutations){
    if(current())queue.pending(System.currentTimeMillis()) else emptyList()
   }}
   for(logical in pending)if(current()&&!ConversationDeletion.deletedLogical(store,generation,logical))
    SheetsJobs.enqueue(app,revision,logical)
   if(current()){
    val after=queue.cursor("audit")
    val page=OperationGate.shared{store.openHelper.readableDatabase.query(
     """SELECT r.logical, r.started, info.value,
              EXISTS(SELECT 1 FROM conversation_edits e WHERE e.logicalId=r.logical AND e.generation=? AND e.createdAt>=?)
        FROM (SELECT COALESCE(NULLIF(logicalId,''),id) AS logical, MIN(startedAt) AS started
              FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)>? AND endReason NOT LIKE 'VOICE_SAMPLE%'
              GROUP BY logical HAVING COUNT(endedAt)=COUNT(*) ORDER BY logical LIMIT 8) r
        LEFT JOIN local_meta info ON info.id='session-info:'||r.logical ORDER BY r.logical""",
     arrayOf(grant.getLong("generation"),grant.getLong("authorized_at"),after)).use{cursor->buildList{
      while(cursor.moveToNext()) add(cursor.getString(0) to InboxEligibility.allows(cursor.getLong(1),cursor.getString(2),
       grant.getLong("authorized_at"),cursor.getInt(3)!=0))
     }}}
    for((logical,eligible) in page){
     if(!current())return@withContext Result.retry()
     if(eligible&&OperationGate.shared{queue.missing(logical)})
      SheetsJobs.wake(app,logical,generation,revision)
    }
    OperationGate.shared{synchronized(SheetsAccess.mutations){
     if(current())queue.advance("audit",page.lastOrNull()?.first.takeIf{page.size==SheetsQueue.BATCH})
    }}
   };Result.success()
  }catch(_:Exception){Result.retry()}
 }
}

// All conversations share one receipt lock per inbox. A busy writer is not a network failure.
// Suspend competing workers before reading their grant, so queued jobs use the current authorization.
private val uploadTurn=Mutex()
class SheetsUploadWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 override suspend fun doWork()=uploadTurn.withLock{
  val outcome=upload()
  if(!inputData.getBoolean("retryPending",false)||outcome!=Result.retry())return@withLock outcome
  // A manual attempt is one-shot. Leave ordinary backoff to the durable per-conversation job.
  if(!isStopped)SheetsJobs.enqueue(applicationContext,checkNotNull(inputData.getString("revision")),
   checkNotNull(inputData.getString("logical")))
  Result.success()
 }
 private suspend fun upload()=withContext(Dispatchers.IO){
  if(isStopped)return@withContext Result.retry()
  val app=applicationContext;val logical=inputData.getString("logical")?:return@withContext Result.failure()
  val revision=inputData.getString("revision")?:return@withContext Result.failure()
  val access=SheetsAccess(app)
  val authorized=synchronized(SheetsAccess.mutations){
   runCatching{access.usable()}.getOrNull()?.takeIf{it.getString("revision")==revision}
    ?.let{it to SheetsNetwork.permit()}
  }?:return@withContext Result.success()
  val (grant,permit)=authorized
  val generation=grant.getLong("generation");val store=LocalStore.get(app)
  if(ConversationDeletion.deletedLogical(store,generation,logical))return@withContext Result.success()
  val queue=SheetsQueue(store,generation,revision)
  if(!queue.admitted(logical,grant.getLong("authorized_at"))||queue.paused(logical))return@withContext Result.success()
  if(inputData.getBoolean("retryPending",false)&&!queue.readyForRetry(logical,System.currentTimeMillis()))
   return@withContext Result.success()
  fun phoneGate()=cn.anran.aiassistant.direct.phonesync.PhoneSync.blocked(app,store,logical,publishing=true)
  when(phoneGate()){
   "PHONE_PAUSED"->return@withContext Result.success()
   "PHONE_WIFI"->return@withContext Result.retry()
  }
  val lock=InboxLease.acquire(File(app.noBackupFilesDir,"sheets-locks"),grant.getString("spreadsheet"))?:return@withContext Result.retry()
  lock.use{
   val epoch=OperationGate.epoch.get()
   fun active()=!isStopped&&phoneGate()==null&&SheetsNetwork.allows(permit)&&OperationGate.epoch.get()==epoch&&
    access.current(revision)&&!ConversationDeletion.deletedLogical(store,generation,logical)
   fun statusKey(field:String)=SheetsAccess.statusKey(revision,field)
   val root=File(app.noBackupFilesDir,"sheets-outbox").apply{mkdirs()}
   val recordKey=InboxContent.hash(logical)+"."
   val file=AtomicFile(File(root,recordKey+InboxContent.hash(revision)+".json"))
   var previous:InboxSpoolEntry?=null
   val deadline=System.nanoTime()+420_000_000_000L
   fun budget()=System.nanoTime()<deadline
   val state=app.getSharedPreferences("sheets_status",0)
   val pendingKey="pending:$revision:$logical"
   val successKey="last-correction:$revision:$logical"
   val ackKey="confirmed-edit:$revision:$logical"
   var editSequence=0L
   var verifiedAt=0L
   var sourceClaim:String?=null
   var sourceStamp:String?=null
   fun persistState(change:()->Unit){
    try{OperationGate.shared{synchronized(SheetsAccess.mutations){if(active())change()}}}
    catch(_:MaintenanceBusy){/* Status is optional while maintenance suspends the worker. */}
   }
   fun pause()=persistState{
    val claim=sourceClaim
    val stamp=sourceStamp
    if(claim!=null&&stamp!=null)queue.pause(logical,claim,stamp)
   }
   fun status(text:String,verified:Int?=null,publication:String?=null)=persistState{
    val reported=System.currentTimeMillis()
    val editor=state.edit().putString(statusKey("latest"),text).putString(recordKey,text)
     .putLong(statusKey("updated"),reported).putLong("reported:$recordKey",reported)
    if(verified!=null)editor.putInt("verified:$recordKey",verified)
    if(publication!=null)editor.putString("version:$recordKey",publication)
    editor.commit()
   }
   fun save(value:InboxSpoolEntry,pending:Boolean=false){OperationGate.shared{synchronized(SheetsAccess.mutations){check(active())
    val retained=value.rememberVerifications(previous)
    val bytes=JSONObject().put("format",1).put("pending",pending).put("editSequence",editSequence).put("verifiedAt",verifiedAt).put("snapshot",retained.encode()).toString().toByteArray();try{
     val out=file.startWrite()
     try{out.write(bytes);file.finishWrite(out);previous=retained}catch(e:Exception){file.failWrite(out);throw e}
    }catch(e:IOException){throw IOException("SHEETS_LOCAL_RECEIPT",e)}finally{bytes.fill(0)}}}}
   try{
    if(!active())return@withContext Result.retry()
    val claim=OperationGate.shared{synchronized(SheetsAccess.mutations){
     if(active())queue.claim(logical)else null
    }}?:return@withContext Result.retry()
    sourceClaim=claim
    val stamp=OperationGate.shared{queue.stamp(logical)}
    sourceStamp=stamp
    fun complete(stamp:String?)=persistState{
     if(queue.settle(logical,claim,stamp))check(state.edit().remove(pendingKey).commit())
    }
    fun hold(due:Long,correction:Boolean)=persistState{
     if(queue.settle(logical,claim,null,due)){
      if(correction)check(state.edit().putLong(pendingKey,due).commit())
      SheetsJobs.timer(app,revision,logical,due)
     }
    }
    val raw=try{if(file.baseFile.exists()||File(file.baseFile.path+".bak").exists())JSONObject(String(file.readFully(),Charsets.UTF_8))else null}catch(e:IOException){throw IOException("SHEETS_LOCAL_RECEIPT",e)}
    previous=raw?.let{InboxSpoolEntry.decode(it.optJSONObject("snapshot")?:it)}
    editSequence=raw?.optLong("editSequence")?:0L
    verifiedAt=raw?.optLong("verifiedAt")?:0L
    fun acknowledge(){
     if(editSequence>state.getLong(ackKey,0)&&verifiedAt>0)persistState{
      check(state.edit().putLong(ackKey,editSequence).putLong(successKey,verifiedAt).commit())
     }
    }
    if(previous?.readBackPublished==true)acknowledge()
    // Prior builds had one global hold. Only carry it forward when its observation is within this existing grant.
    val legacyHold=if(state.getLong("updated",0)>=grant.getLong("authorized_at"))state.getLong("retry_after",0)else 0
    if(state.getLong(statusKey("retry_after"),legacyHold)>System.currentTimeMillis())return@withContext Result.retry()
    fun prepareCurrent():InboxSource.Preparation {
     val authorizedAt=grant.getLong("authorized_at")
     val checkpoint=previous?.let{InboxContent.Checkpoint(it.publication,generation,authorizedAt,it.readBackPublished,it.lastPublished)}
     return InboxSource.prepare(app,logical,generation,grant.getString("namespace"),authorizedAt,checkpoint)
    }
    var expectedKey:String?=null
    fun beforeWrite()=expectedKey!=null&&active()&&
     (prepareCurrent() as? InboxSource.Preparation.Ready)?.publication?.key==expectedKey
    val api=SheetsApi(grant.getJSONObject("credential"),grant.getString("spreadsheet"),{
     if(!budget())throw IOException("SHEETS_YIELD");active()
    },owner=logical,permit=permit,beforeWrite=::beforeWrite)
    // An uncertain old head is ONLY looked up. Absence never authorizes publishing stale local sources.
    if(raw?.optBoolean("pending",previous?.possiblyPublished==true)==true&&previous?.publication?.publishable==true){
     val old=previous!!;val head=SheetsPublish.group(InboxRow.manifest(old.publication,true),old.publication)
     val seen=api.read(head)
     if(seen.isNotEmpty()){
      check(seen==head.rows){"SHEETS_READBACK_CONFLICT"}
      val parts=old.publication.parts.map{SheetsPublish.group(InboxRow.from(old.publication,it,true),old.publication)}
      val observed=api.readMany(parts);check(parts.all{observed[it.key]==it.rows}){"SHEETS_PARTS_CHANGED"}
      verifiedAt=System.currentTimeMillis()
      save(old.copy(readBackPublished=true,possiblyPublished=false,verifiedPrefix=old.publication.parts.size))
      acknowledge()
      status("Google Sheets 已上传并核验",old.publication.parts.size,old.publication.key)
     }
    }
    editSequence=store.openHelper.readableDatabase.query("SELECT COALESCE(MAX(id),0) FROM conversation_edits WHERE logicalId=? AND generation=? AND createdAt>=?",arrayOf(logical,generation,grant.getLong("authorized_at"))).use{it.moveToFirst();it.getLong(0)}
    val prepared=prepareCurrent()
    val publication=(prepared as? InboxSource.Preparation.Ready)?.publication
    if(publication==null){
     status(when(prepared){InboxSource.Preparation.Waiting.CAPTURE->"等待会话结束";InboxSource.Preparation.Waiting.OUTSIDE_SCOPE->"未同步 · 仅上传连接后录制、导入或手动更正的会话";else->"等待转写完成"})
     when(prepared){
      InboxSource.Preparation.Waiting.OUTSIDE_SCOPE->complete(null)
      InboxSource.Preparation.Waiting.NO_TRANSCRIPT->complete(stamp)
      // A sealed automatic session can still reopen within the 180 s merge window.
      InboxSource.Preparation.Waiting.CAPTURE->hold(System.currentTimeMillis()+181_000L,false)
      else->Unit // Await final rows, with the durable marker as a fallback.
     }
     return@withContext Result.success()
    }
    if(!publication.publishable){save(InboxSpoolEntry(publication,false,false));status("等待纪要就绪");return@withContext Result.success()}
    if(previous?.takeIf{it.readBackPublished}?.publication?.key==publication.key){
     complete(stamp)
     status("Google Sheets 已上传并核验")
     return@withContext Result.success()
    }
    if(editSequence>state.getLong(ackKey,0)){
     val last=state.getLong(successKey,0L)
     val due=last+TimeUnit.MINUTES.toMillis(SheetsJobs.minutes(app).toLong())
     if(last>0&&due>System.currentTimeMillis()){
      status("更正待同步 · "+java.text.DateFormat.getTimeInstance().format(java.util.Date(due)))
      hold(due,true)
      return@withContext Result.success()
     }
    }
    verifiedAt=0L
    val frozen=InboxSpoolEntry(publication,false,false,0)
    save(frozen,true)
    expectedKey=publication.key
    status("正在核对 Google Sheets 上传状态");api.initialize()
    SheetsPublish.publish(frozen.publication,api,::active,::budget,beforeManifest=::beforeWrite){done,total->
     status("正在上传 Google Sheets · $done / $total",minOf(done,publication.parts.size))}
    verifiedAt=System.currentTimeMillis()
    save(frozen.copy(readBackPublished=true,possiblyPublished=false,verifiedPrefix=publication.parts.size));status("Google Sheets 已上传并核验",publication.parts.size,publication.key)
    acknowledge()
    val hasNewer=store.openHelper.readableDatabase.query("SELECT 1 FROM conversation_edits WHERE logicalId=? AND generation=? AND id>? LIMIT 1",arrayOf(logical,generation,editSequence)).use{it.moveToFirst()}
    if(hasNewer&&active())SheetsJobs.corrected(app,logical,generation) else complete(stamp)
    Result.success()
   }catch(_:MaintenanceBusy){
    Result.retry()
   }catch(e:SheetsProblem){
    if(!active())return@withContext Result.retry()
    status(sheetsFailureMessage(e).orEmpty()+if(e.retryable)"，稍后自动续传" else "")
    if(e.status==429||e.quota)persistState{state.edit().putLong(statusKey("retry_after"),System.currentTimeMillis()+e.retrySeconds*1000).commit()}
    if(!e.retryable)pause()
    if(e.retryable)Result.retry()else Result.failure()
   }catch(e:kotlinx.coroutines.CancellationException){throw e}
    catch(e:Exception){
     if(!active())return@withContext Result.retry()
     val retry=e is IOException && e !is FileNotFoundException
     if(!retry)pause()
     val reason=sheetsFailureMessage(e)?:"会话整理或上传核验失败，请检查同步设置"
     status(reason+if(retry && e.message!="SHEETS_SOURCE_CHANGED")"，稍后自动续传" else "")
     if(retry)Result.retry()else Result.failure()
    }
  }
 }
}
