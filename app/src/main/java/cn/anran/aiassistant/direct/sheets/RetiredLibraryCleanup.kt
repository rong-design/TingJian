package cn.anran.aiassistant.direct.sheets

import android.content.Context
import androidx.work.WorkManager
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceFiles
import java.security.KeyStore

internal object RetiredLibraryCleanup{
 @Synchronized fun run(c:Context){
  val state=c.getSharedPreferences("provider_retirement",0)
  if(state.getBoolean("airtable",false))return
  val manager=WorkManager.getInstance(c)
  val workerTypes=listOf("ArchiveDelivery","ArchiveHistoricReceipt","ArchiveProjection","Attachment","AutoRefresh","InboxScan","Inbox","Sync")
  workerTypes.forEach{manager.cancelAllWorkByTag("cn.anran.aiassistant.direct.airtable.Airtable"+it+"Worker").result.get()}
  listOf("airtable_context_v1","airtable_inbox_backoff","airtable_inbox_namespaces","airtable_inbox_private","airtable_inbox_scan","airtable_private","airtable_sync_runtime","airtable_write_private").forEach{c.deleteSharedPreferences(it)}
  val keys=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
  listOf("read","write","inbox").map{"aiassistant.direct.airtable.$it.v1"}.filter(keys::containsAlias).forEach(keys::deleteEntry)
  val root=c.noBackupFilesDir
  listOf("airtable-files","airtable-inbox-spool","airtable-inbox-locks","airtable-mirror.db","airtable-mirror.db-wal","airtable-mirror.db-shm","airtable-mirror.db-journal").forEach{name->
   val child=root.resolve(name);if(child.exists())MaintenanceFiles.removeChild(root,child)
  }
  val db=LocalStore.get(c)
  db.runInTransaction{db.openHelper.writableDatabase.execSQL("DELETE FROM local_meta WHERE id GLOB 'airtable-*' OR id GLOB 'airtable:*'")}
  check(state.edit().putBoolean("airtable",true).commit())
 }
}
