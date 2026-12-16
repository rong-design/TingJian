package cn.anran.aiassistant.direct.sheets

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.work.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.cloud.VocabularyDispatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class LibraryHit(val base:String,val table:String,val record:String,val title:String,val body:String,val syncedAt:Long)
internal data class LibraryAddress(val base:String,val table:String,val record:String)

internal class LibraryDb(private val context:Context):SQLiteOpenHelper(context,"sheets-library.db",null,3){
 override fun onCreate(db:SQLiteDatabase){
  createRefreshTables(db)
  db.execSQL("CREATE TABLE entries(book TEXT,tab TEXT,id TEXT,title TEXT,body TEXT,synced INTEGER,names TEXT,PRIMARY KEY(book,tab,id))")
 }
 override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int){
  require(old in 1..2&&new==3)
  if(old==1){
  createRefreshTables(db)
  val prefs=SheetsLibrary.prefs(context)
  for(book in SheetsLibrary.selected(context)){
   val synced=prefs.getLong("synced:$book",0L)
   if(synced>0)db.execSQL("INSERT INTO snapshots VALUES(?,?,?)",arrayOf(book,UUID.randomUUID().toString(),synced))
  }
  }
  db.execSQL("ALTER TABLE entries ADD COLUMN names TEXT")
  if(old==2)db.execSQL("ALTER TABLE staging ADD COLUMN names TEXT")
 }
 private fun createRefreshTables(db:SQLiteDatabase){
  db.execSQL("CREATE TABLE snapshots(book TEXT PRIMARY KEY,revision TEXT NOT NULL,synced INTEGER NOT NULL)")
  db.execSQL("CREATE TABLE staging(book TEXT,tab TEXT,id TEXT,title TEXT,body TEXT,synced INTEGER,names TEXT,PRIMARY KEY(book,tab,id))")
 }
}

/** Restrict even older on-device snapshots before sorting or limiting a query. */
internal class LibraryScope(val tabs:Map<String,Set<String>>){
 private val entries=tabs.filterValues{it.isNotEmpty()}.toSortedMap()
 val where=if(entries.isEmpty())"0" else entries.values.joinToString(" OR ","(",")"){allowed->
  "(book=? AND tab IN ("+allowed.joinToString(","){"?"}+"))"
 }
 val args=entries.flatMap{(book,allowed)->listOf(book)+allowed.sorted()}
}

private fun <T> mutate(action:()->T):T=LibraryAccess.change{VocabularyDispatch.change(action)}
internal object SheetsLibrary{
 fun scope(c:Context,books:Set<String>)=LibraryScope(books.associateWith{
  if(prefs(c).getBoolean("unavailable:$it",false))emptySet() else SheetsPreset.allowedTabs(c,it)
 })
 private val process=UUID.randomUUID().toString()
 fun newAttempt()="$process:${UUID.randomUUID()}"
 fun loading(c:Context,id:String)=prefs(c).getString("loading:$id",null)?.startsWith("$process:")==true
 fun prefs(c:Context)=c.getSharedPreferences("sheets_library",0)
 fun selected(c:Context)=prefs(c).getStringSet("books",emptySet()).orEmpty().filterTo(mutableSetOf()){SheetsPreset.authorized(c,it)}
 fun available(c:Context)=selected(c).filterNot{prefs(c).getBoolean("unavailable:$it",false)}.toSet()
 @Synchronized private fun migrateDirectory(c:Context) = SheetsPreset.migrate(c)
 internal fun unavailable(c:Context,id:String,reason:String)=mutate{
  check(prefs(c).edit().putBoolean("unavailable:$id",true).putString("error:$id",reason)
   .remove("checked:$id").remove("title:$id").remove("tables:$id").remove("synced:$id")
   .putString("revision",UUID.randomUUID().toString()).commit())
  discardBook(c,id)
 }
 private fun token(c:Context,id:String)=prefs(c).getString("token:$id",null)
 private fun discardBook(c:Context,id:String){
  LibraryDb(c).use{helper->
   val db=helper.writableDatabase
   db.beginTransaction()
   try{
    for(table in listOf("entries","staging","snapshots"))db.delete(table,"book=?",arrayOf(id))
    db.setTransactionSuccessful()
   }finally{db.endTransaction()}
  }
 }
 @Synchronized fun select(c:Context,id:String,include:Boolean){
  require(id in SheetsPreset.catalog(c))
  val chosen=selected(c)
  if((id in chosen)==include)return
  // A killed deselection may have persisted revocation before deleting its old snapshot.
  // Finish that cleanup before making this new selection visible to readers.
  val p=prefs(c)
  mutate{
   if(include)discardBook(c,id)
   val next=if(include)chosen+id else chosen-id
   val revision=UUID.randomUUID().toString()
   check(p.edit().putStringSet("books",next).putString("revision",revision).putString("token:$id",revision).remove("error:$id").remove("blocked:$id").remove("loading:$id").remove("trace:$id").commit())
  }
  if(include){startRefresh(c);schedule(c,id)} else{
   WorkManager.getInstance(c).cancelUniqueWork("sheets-library:$id")
   discardBook(c,id)
   p.edit().remove("synced:$id").remove("checked:$id").remove("title:$id").remove("unavailable:$id").apply()
  }
 }
 data class Snapshot(val revision:String,val synced:Long)
 fun snapshots(c:Context):Map<String,Snapshot> = LibraryDb(c).use{helper->
  helper.readableDatabase.rawQuery("SELECT book,revision,synced FROM snapshots ORDER BY book",null).use{rows->
   buildMap{while(rows.moveToNext())put(rows.getString(0),Snapshot(rows.getString(1),rows.getLong(2)))}
  }
 }
 fun startRefresh(c:Context){
  if(selected(c).isEmpty())return
  WorkManager.getInstance(c).enqueueUniquePeriodicWork("sheets-library-refresh",ExistingPeriodicWorkPolicy.KEEP,
   PeriodicWorkRequestBuilder<SheetsLibraryScanWorker>(6,TimeUnit.HOURS).addTag("tingjian-sheets")
    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
 }
 fun schedule(c:Context,id:String,replace:Boolean=true){
  val access=SheetsAccess(c).libraryGrant()?:run{
   if(replace)error("SHEETS_ACCESS_CHANGED")
   return
  }
  if(replace)prefs(c).edit().remove("blocked:$id").remove("error:$id").apply()
  val job=OneTimeWorkRequestBuilder<SheetsLibraryWorker>().addTag("tingjian-sheets")
   .setInputData(workDataOf("book" to id,"token" to token(c,id),"grant" to access.getString("revision")))
   .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
   .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
  WorkManager.getInstance(c).enqueueUniqueWork("sheets-library:$id",if(replace)ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,job)
 }
 // Re-open only previously blocked, selected books with a now-supported layout.
 fun recoverLegacyRefresh(c:Context){
  migrateDirectory(c)
  val p=prefs(c)
  val affected=selected(c).filter{!p.contains("checked:$it")||
   recoverableLegacyLibraryError(p.getString("error:$it",null))}
  if(affected.isNotEmpty()&&SheetsAccess(c).libraryGrant()!=null){
   startRefresh(c)
   affected.forEach{schedule(c,it,replace=false)}
  }
 }
 fun refreshDue(c:Context){
  val cutoff=System.currentTimeMillis()-TimeUnit.HOURS.toMillis(6)
  val snapshots=snapshots(c)
  selected(c).filter{prefs(c).getLong("checked:$it",snapshots[it]?.synced?:0)<cutoff}.forEach{schedule(c,it,replace=false)}
 }
 fun search(c:Context,term:String,limit:Int=30):List<LibraryHit>{
  val books=selected(c);if(books.isEmpty()||term.isBlank())return emptyList()
  val scope=scope(c,books)
  return LibraryDb(c).use{db->db.readableDatabase.rawQuery(
   "SELECT book,tab,id,title,body,synced FROM entries WHERE ${scope.where} AND (instr(title,?)>0 OR instr(body,?)>0) ORDER BY title,book,tab,id LIMIT ?",
   (scope.args+listOf(term,term,limit.toString())).toTypedArray()).use{rows->buildList{
    while(rows.moveToNext())add(LibraryHit(rows.getString(0),rows.getString(1),rows.getString(2),rows.getString(3),rows.getString(4),rows.getLong(5)))
   }}}
 }
 @Synchronized fun clear(c:Context)=mutate{
  check(prefs(c).edit().clear().commit());c.deleteDatabase("sheets-library.db")
 }
}

class SheetsLibraryScanWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 override suspend fun doWork()=withContext(Dispatchers.IO){SheetsLibrary.refreshDue(applicationContext);Result.success()}
}

class SheetsLibraryWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
 override suspend fun doWork()=withContext(Dispatchers.IO){
  val c=applicationContext;val id=inputData.getString("book")?:return@withContext Result.failure()
  val token=inputData.getString("token")?:return@withContext Result.success()
  val revision=inputData.getString("grant")?:return@withContext Result.success()
  val p=SheetsLibrary.prefs(c)
  val (session,permit)=synchronized(SheetsAccess.mutations){
   val session=SheetsAccess(c).librarySession(revision)?:return@withContext Result.success()
   session to SheetsNetwork.permit()
  }
  val attempt=SheetsLibrary.newAttempt()
  val epoch=OperationGate.epoch.get()
  fun selected()=!isStopped && id in SheetsLibrary.selected(c) && p.getString("token:$id",null)==token
  fun authorized()=session.current() && SheetsNetwork.allows(permit)
  fun owned()=selected() && p.getString("loading:$id",null)==attempt
  var interrupted=false
  fun active():Boolean{
   if(OperationGate.busy||OperationGate.epoch.get()!=epoch)interrupted=true
   return !interrupted&&owned()&&authorized()
  }
  if(!selected())return@withContext Result.success()
  if(OperationGate.busy||!authorized())return@withContext Result.retry()
  val trace=SheetAttempt(runAttemptCount+1,false).apply{stage=SheetStage.LIBRARY}
  fun finish(outcome:SheetOutcome,failure:Exception?=null){
   runCatching{
    if(owned() && authorized())p.edit().putString("trace:$id",trace.standalone(outcome,failure)).apply()
   }
  }
  try{
   synchronized(SheetsLibrary){
    if(!selected())return@withContext Result.success()
    if(!authorized())return@withContext Result.retry()
    check(p.edit().putString("loading:$id",attempt).remove("error:$id").commit())
    LibraryDb(c).use{it.writableDatabase.delete("staging","book=?",arrayOf(id))}
   }
   val api=SheetsApi(session.credential,id,::active,permit=permit,lowPriority=true)
   api.trace=trace::network
   val now=System.currentTimeMillis()
   // Old versions discovered extra tabs by header and persisted them in tables:$id.
   // That history must not expand the configured scope or invalidate a refresh.
   val expected=SheetsPreset.expectedTabs(c,id)
   val previous=if(p.getBoolean("unavailable:$id",false))null else SheetsLibrary.snapshots(c)[id]?.revision
   val stage:(LibraryPage,LibraryRowIds)->LibraryStructure?={page,ids->
    synchronized(SheetsLibrary){
     check(active())
     LibraryDb(c).use{helper->
      val db=helper.writableDatabase
      db.beginTransaction()
      try{
       val conflict=db.compileStatement("INSERT OR IGNORE INTO staging VALUES(?,?,?,?,?,?,?)").use{stmt->
        page.recordsWithPayload(ids){rid,title,body,names->
         listOf(id,page.tab,rid,title,body).forEachIndexed{ix,v->stmt.bindString(ix+1,v)}
         stmt.bindLong(6,now)
         stmt.bindString(7,names)
         stmt.executeInsert()!=-1L
        }
       }
       db.setTransactionSuccessful()
       conflict
      }finally{db.endTransaction()}
     }
    }
   }
   val result=try{try{
    LibraryBatch.grid(id,expected,previous,{api.libraryGrid(expected)},stage)
   }catch(large:LargeLibrary){
    synchronized(SheetsLibrary){
     check(active())
     LibraryDb(c).use{it.writableDatabase.delete("staging","book=?",arrayOf(id))}
    }
    LibraryBatch.refresh(id,expected,previous,api::metadata,{pages->
     pages.map{page->LibraryBatch.paged(page){part->
      api.libraryGrid(setOf(part.tab),part).also{if(it.getString("spreadsheetId")!=id)throw LibraryChanged()}
     }}
    },stage)
   }}catch(problem:SheetsProblem){
    // A deleted sheetId may be returned as a 400. Confirm loss before dropping a snapshot.
    if(problem.status==400&&!problem.authorization){
     val current=api.metadata().optJSONArray("sheets")?:throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
     val ids=(0 until current.length()).map{current.getJSONObject(it).getJSONObject("properties").getInt("sheetId").toString()}
     if(!ids.containsAll(expected))throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
    }
    throw problem
   }
   synchronized(SheetsAccess.mutations){synchronized(SheetsLibrary){
    check(active())
    if(result.unchanged){
     check(p.edit().putString("title:$id",result.title).putLong("checked:$id",now)
      .remove("error:$id").remove("blocked:$id").commit())
     finish(SheetOutcome.NO_CHANGE)
     return@withContext Result.success()
    }
    mutate{
    LibraryDb(c).use{helper->val db=helper.writableDatabase;db.beginTransaction()
     try{
      db.delete("entries","book=?",arrayOf(id))
      db.execSQL("INSERT INTO entries SELECT * FROM staging WHERE book=?",arrayOf(id))
      db.delete("staging","book=?",arrayOf(id))
      db.execSQL("INSERT OR REPLACE INTO snapshots VALUES(?,?,?)",arrayOf(id,result.revision,now))
      check(active());db.setTransactionSuccessful()
     }finally{db.endTransaction()}
    }
    check(p.edit().putString("title:$id",result.title).putLong("checked:$id",now).remove("unavailable:$id").putStringSet("tables:$id",expected).putString("revision",UUID.randomUUID().toString()).putLong("synced:$id",now).remove("error:$id").remove("blocked:$id").commit())
   }
   finish(SheetOutcome.VERIFIED)
   }}
   Result.success()
  }catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
  catch(e:Exception){
   synchronized(SheetsLibrary){
    if(!owned())return@withContext Result.success()
    // A changed connection must be opened afresh on the retry, never reused by this attempt.
    if(interrupted||OperationGate.busy||!authorized())return@withContext Result.retry()
    if(invalidatesLibrary(e)){
     finish(SheetOutcome.REJECTED,e)
     SheetsLibrary.unavailable(c,id,"资料库已移除、工作表缺失或失去访问权限，已停用")
     return@withContext Result.failure()
    }
    val retry=when(e){
     is LargeLibrary->false
     is SheetsProblem->e.retryable
     is java.io.IOException,is SQLiteDatabaseLockedException->true
     else->false
    }
    finish(if(retry)SheetOutcome.RETRY else SheetOutcome.FAILURE,e)
    val reason=when(e){
     is LargeLibrary->"资料内容过大，请分拆长文本后重试"
     is LibraryChanged->"刷新期间工作表内容或结构发生变化"
     is LibraryStructure->e.description
     is SQLiteFullException->"手机存储空间不足，请释放空间"
     is SQLiteDatabaseLockedException->"离线资料库正在被占用"
     is SQLiteException->"本机离线资料库读写失败"
     is org.json.JSONException->"资料库目录或 Google 返回的数据格式不完整"
     is NoSuchElementException->"请重新核对资料库目录和工作表"
     else->sheetsFailureMessage(e)?:"离线资料刷新未完成"
    }
    p.edit().putString("error:$id",reason+if(retry && p.contains("synced:$id"))"，保留上次快照，稍后重试" else if(retry)"，稍后重试" else "，检查后可手动刷新").putBoolean("blocked:$id",!retry).apply()
    if(retry)Result.retry()else Result.failure()
   }
  }finally{
   synchronized(SheetsLibrary){
    if(p.getString("loading:$id",null)==attempt){
     try{
      LibraryDb(c).use{it.writableDatabase.delete("staging","book=?",arrayOf(id))}
     }catch(_:SQLiteException){
      // Preserve the original result. The next attempt clears this book before staging any rows.
     }finally{p.edit().remove("loading:$id").apply()}
    }
   }
  }
 }
}
