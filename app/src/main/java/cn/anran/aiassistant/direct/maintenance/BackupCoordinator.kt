package cn.anran.aiassistant.direct.maintenance

import cn.anran.aiassistant.direct.data.SavedConversationMindMap
import cn.anran.aiassistant.direct.domain.readDocument

import android.content.Context
import android.database.Cursor
import android.net.Uri
import cn.anran.aiassistant.direct.BuildConfig
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.SeedVoiceClips
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.*
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class BackupStatus(val busy:Boolean=false,val message:String="尚未导出完整备份",val verified:Boolean=false)
object BackupCoordinator {
 internal fun portablePreferences(values:Map<String,*>):JSONObject {
  val prefs=JSONObject()
  for(key in listOf("pre_roll_seconds","silence_ms","analysis_interval_ms","analysis_live","analysis_max_requests","summary_max_requests","rules_haptic","rules_private_audio","cloud_asr","cloud_ai","cloud_summary","cloud_voice","voice_backfill","cloud_storage","tos_scope_acknowledged"))values[key]?.let{prefs.put(key,it)}
  return prefs
 }
 private val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.IO)
 private val started=java.util.concurrent.atomic.AtomicBoolean(false)
 @Synchronized fun start(context:Context,uri:Uri,password:CharArray){
  if(!started.compareAndSet(false,true)){password.fill('\u0000');return}
  val owned=password.copyOf();password.fill('\u0000');state.value=BackupStatus(true,"正在准备加密导出")
  scope.launch{try{export(context.applicationContext,uri,owned)}catch(error:Exception){val needsReview=error.message in setOf("AUDIO_RECOVERY_PENDING","UNSEALED_RECORDING","SOURCE_AUDIO_MISSING_OR_CHANGED","AUDIO_HEADER_INVALID","UNREVIEWED_AUDIO_REQUIRES_RECOVERY","PRESERVED_SOURCE_CHANGED_REQUIRES_REVIEW","PRESERVED_AUDIO_MISSING_OR_CHANGED");state.value=BackupStatus(false,if(needsReview)"备份未完成：有未封口、缺失、未关联或待核对保全原音，请先在原音保全恢复中核对；原件保留"else "导出准备未完成，原数据保留")}finally{owned.fill('\u0000');started.set(false)}}
 }
 @Synchronized fun interrupted(context:Context){if(started.get())return;val prefs=context.getSharedPreferences("maintenance_private",0)
  if(prefs.getBoolean("export_pending",false)){state.value=BackupStatus(false,"上次导出未确认完成，外部文件可能不完整；本机原数据保留");prefs.edit().putBoolean("export_pending",false).commit()}
  File(context.cacheDir,"backup-stage").listFiles()?.filter{runCatching{UUID.fromString(it.name).toString()==it.name}.getOrDefault(false)}?.forEach{safeRemove(context,it)}
 }

 val state=MutableStateFlow(BackupStatus())
 private val supportedTables=listOf("recordings","utterances","transcript_revisions","cloud_jobs","cloud_usage","rule_alerts","analysis_runs","people","voice_groups","voice_samples","identity_assignments","identity_revisions","person_merges","task_candidates","user_tasks","task_revisions","session_metadata","task_ingestions","analysis_search","context_suggestions","logical_summary_jobs","logical_summary_requests","capture_gaps","voice_suggestions","audio_recoveries","capture_events","person_contexts","person_context_revisions","profile_candidates","profile_facts","profile_reviews","profile_ingestions","person_details","person_relations","person_birthdays","person_avatars","person_relation_events","person_relation_merges","task_progress_rules","task_progress_events","conversation_mind_maps","logical_history_state","meeting_assistant_turns","conversation_edits","meeting_bookmarks")
 private fun export(context:Context,uri:Uri,password:CharArray){
  require(password.size in 12..128)
  val pendingPrefs=context.getSharedPreferences("maintenance_private",0)
  if(CaptureStatus.state.value.mode!="OFF"||CaptureStatus.owner.get()!=null){state.value=BackupStatus(false,"请先停止采集并释放麦克风，再导出备份");password.fill('\u0000');return}
  check(pendingPrefs.edit().putBoolean("export_pending",true).commit())
  val app=context.applicationContext;val folder=File(app.cacheDir,"backup-stage/"+UUID.randomUUID()).apply{mkdirs()}
  var written=false
  try{
   state.value=BackupStatus(true,"正在等待已提交任务收尾；尚未开始导出")
   val drained=CountDownLatch(1);LocalStore.writes.execute{drained.countDown()};check(drained.await(10,TimeUnit.SECONDS)){"LOCAL_QUEUE_NOT_QUIET"}
   OperationGate.exclusive(beforeWait={OutputIsolation.broker.cancelAll("MAINTENANCE");cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.stop();DirectSpeech.get(app).disconnect();StrategyAnalysis.get(app).stop();CloudNetwork.cancelAll()}){
    check(CaptureStatus.state.value.mode=="OFF"&&CaptureStatus.owner.get()==null&&OutputIsolation.broker.awaitStopped());state.value=BackupStatus(true,"正在生成一致性快照；原音保持在本机")
    val store=LocalStore.get(app);val repo=StrategyRepository.get(app);val contract=JSONObject(app.assets.open("backup_room_schema_v1.json").bufferedReader().use{it.readText()})
    val tables=contract.getJSONArray("tables");check((0 until tables.length()).map{tables.getJSONObject(it).getString("name")}==supportedTables)
    val settings=app.getSharedPreferences("settings",0)
    val generation=settings.getLong("generation",0)
    require(store.recoveries().pending(generation).isEmpty()){ "AUDIO_RECOVERY_PENDING" }
    val sources=mutableListOf<BackupSource>();val entries=mutableListOf<BackupItem>();val rowCounts=JSONObject();val audio=mutableListOf<Pair<String,File>>()
    val cleared=linkedSetOf<String>()
    val audioRoot=File(app.filesDir,"audio")
    fun add(name:String,file:File){
     require(BackupPolicy.allowed(name)&&file.isFile&&!Files.isSymbolicLink(file.toPath())&&BackupPolicy.validSize(name,file.length()))
     sources+=BackupSource(name,file)
     entries+=BackupItem(name,file.length(),BackupArchive.hash(file))
    }
    store.runInTransaction{
     val database=store.openHelper.readableDatabase
     for(index in 0 until tables.length()){
      val table=tables.getJSONObject(index);val name=table.getString("name");val columns=table.getJSONArray("columns").let{array->(0 until array.length()).map{array.getString(it)}}
      val destination=BackupPolicy.child(folder,"tables/$name.ndjson").apply{parentFile!!.mkdirs()};var count=0
      val order=if(name=="recordings")" ORDER BY rowid"else ""
      destination.bufferedWriter().use{writer->database.query("SELECT * FROM $name$order").use{cursor->check(cursor.columnNames.toSet()==columns.toSet())
       while(cursor.moveToNext()){
        require(++count<=1000000);val row=JSONObject()
        for(column in columns){val at=cursor.getColumnIndexOrThrow(column);row.put(column,when(cursor.getType(at)){Cursor.FIELD_TYPE_NULL->JSONObject.NULL;Cursor.FIELD_TYPE_INTEGER->cursor.getLong(at);Cursor.FIELD_TYPE_FLOAT->cursor.getDouble(at);Cursor.FIELD_TYPE_STRING->cursor.getString(at);else->error("BLOB_NOT_ALLOWED")})}
        if(name=="recordings"){
         val id=row.getString("id");check(BackupPolicy.allowed("audio/$id.wav")&&!row.isNull("endedAt")){"UNSEALED_RECORDING"}
         val file=File(row.getString("path"))
         if(PortableAudio.omitted(audioRoot,file,id){AudioRetention.isCleared(store,generation,id)}){
          PortableAudio.requireClearedOwner(row.getString("endReason"),row.getLong("samples"),row.getLong("startedAt"),row.getLong("endedAt"))
          cleared+=id
         }else{
          check(file.isFile&&!Files.isSymbolicLink(file.toPath())&&file.canonicalFile.toPath().startsWith(audioRoot.canonicalFile.toPath())&&file.length()==44+Math.multiplyExact(row.getLong("samples"),2L)){"SOURCE_AUDIO_MISSING_OR_CHANGED"}
          val header=ByteArray(44);java.io.RandomAccessFile(file,"r").use{it.readFully(header)};check(header.contentEquals(WaveHeader.bytes(row.getLong("samples")*2))){"AUDIO_HEADER_INVALID"}
          audio+=id to file
         }
         row.put("path","audio/$id.wav")
        }
        PortableAudio.checkReference(cleared,name){key->row.opt(key) as? String}
        if(name=="conversation_mind_maps"){
         val logical=BackupManifest.text(row,"logicalId",36)
         val revision=BackupManifest.integer(row,"revision",1,Int.MAX_VALUE.toLong()-1).toInt()
         val map=SavedConversationMindMap(logical,revision,BackupManifest.integer(row,"updatedAt"),BackupManifest.text(row,"document",1024*1024))
         check(store.mindMaps().hasConversation(logical))
         map.readDocument()
        }
        val line=row.toString();require(line.toByteArray().size<=1024*1024);writer.write(line);writer.newLine()
       }
      }};rowCounts.put(name,count);add("tables/$name.ndjson",destination)
     }
     val details=File(folder,PortableDetails.FILE)
     if(PortableDetails.export(database,details,generation,cleared))add(PortableDetails.FILE,details)
    }
    SeedVoiceClips.export(app,store,generation,folder,::add)
    if(entries.any{it.name==BackupPolicy.PRESET_INDEX})require(rowCounts.getLong("people")>0)
    val strategy=File(folder,"strategy.json").apply{writeText(repo.json())};add("strategy.json",strategy)
    check(settings.getLong("generation",0)==generation)
    val preferences=portablePreferences(settings.all)
    add("preferences.json",File(folder,"preferences.json").apply{writeText(preferences.toString())})
    for((index,pair) in audio.withIndex()){
     state.value=BackupStatus(true,"正在校验原音 $index / ${audio.size}")
     add("audio/${pair.first}.wav",pair.second)
    }
    // Both live files and imported metadata remain the owners of their strategy after audio cleanup.
    for(id in audio.asSequence().map{it.first}+cleared.asSequence()){
     val snapshot=File(app.filesDir,"strategy-snapshots/$id.json")
     if(snapshot.exists()){
      check(snapshot.isFile&&!Files.isSymbolicLink(snapshot.toPath())&&snapshot.length()<=8*1024*1024)
      val raw=snapshot.readText()
      val portable=PortableDetails.portableStrategy(raw)
      add("snapshots/$id.json",if(raw==portable)snapshot else File(folder,"import-snapshot-$id.json").apply{writeText(portable)})
     }else store.maintenance().value(StrategySnapshotPolicy.importKey(id))?.let { saved ->
      requireNotNull(StrategySnapshotPolicy.fileCorpus(JSONObject(saved).getJSONArray("events"),0))
      add("snapshots/$id.json",File(folder,"import-snapshot-$id.json").apply{writeText(PortableDetails.portableStrategy(saved))})
     }
    }
    val receipts=mutableListOf<cn.anran.aiassistant.direct.data.AudioRecoveryReceipt>()
    run {
     store.openHelper.readableDatabase.query("SELECT * FROM audio_recoveries").use{cursor->while(cursor.moveToNext()){
      val values=(0 until cursor.columnCount).associate{index->cursor.getColumnName(index) to when(cursor.getType(index)){Cursor.FIELD_TYPE_NULL->null;Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)}}
      receipts+=cn.anran.aiassistant.direct.capture.AudioRecoveryPolicy.fromMap(values)
     }}
    }
    val preserved=mutableListOf<File>()
    for(receipt in receipts)if(receipt.mode in cn.anran.aiassistant.direct.capture.AudioRecoveryPolicy.copyModes&&receipt.copySha256!=null){val file=cn.anran.aiassistant.direct.capture.AudioRecoveries.preserved(app,receipt);preserved+=file;add("preserved/${receipt.id}.wav",file)}
    AudioBackupAudit.check(app,audio.map{it.second},receipts,preserved)
    BackupPolicy.entries(entries);val bytes=entries.sumOf{it.size};check(app.cacheDir.usableSpace>bytes+64L*1024*1024){"INSUFFICIENT_BACKUP_WORKSPACE"}
    val receiptPrefs=app.getSharedPreferences("maintenance_private",0);val namespace=receiptPrefs.getString("installation_namespace",null)?:UUID.randomUUID().toString().also{check(receiptPrefs.edit().putString("installation_namespace",it).commit())}
    val manifest=JSONObject().put("format","aiassistant-direct-backup").put("formatVersion",1).put("schemaVersion",contract.getInt("schemaVersion")).put("appVersion",BuildConfig.VERSION_NAME).put("contentVersion",repo.contentVersion).put("backupId",UUID.randomUUID().toString()).put("installationNamespace",namespace).put("generation",settings.getLong("generation",0)).put("createdAt",System.currentTimeMillis()).put("tables",rowCounts).put("cloudState","HISTORICAL_REFERENCES_ONLY_RESTORE_MUST_NOT_REPLAY").put("encryption","AIDB1-PBKDF2-SHA256-310000+WINZIP-AES256").put("credentialsIncluded",false).put("deletionFences",BackupManifest.mapJson(MaintenanceLedger.fences(app))).put("lineage",BackupManifest.mapJson(RestorePolicy.mergeFences(MaintenanceLedger.lineage(app),mapOf(namespace to settings.getLong("generation",0))))).put("externalReferences",MaintenanceLedger.refs(app)).put("entries",JSONArray(entries.map{JSONObject().put("name",it.name).put("size",it.size).put("sha256",it.sha256)}))
    val manifestFile=File(folder,BackupPolicy.MANIFEST).apply{writeText(manifest.toString())};require(manifestFile.length()<=BackupPolicy.MAX_MANIFEST);sources.add(0,BackupSource(BackupPolicy.MANIFEST,manifestFile))
    val encrypted=File(folder,"export.aidbackup");state.value=BackupStatus(true,"正在用口令加密备份")
    BackupArchive.create(encrypted,password,sources){done,total->state.value=BackupStatus(true,"正在加密 $done / $total 项")};state.value=BackupStatus(true,"正在解密回读校验临时备份")
    val recovered=BackupManifest.parse(BackupArchive.manifest(encrypted,password),supportedTables.toSet(),repo.contentVersion)
    check(recovered.id==manifest.getString("backupId")&&recovered.entries==entries)
    BackupArchive.verify(encrypted,password,recovered.entries,progress={done,total->state.value=BackupStatus(true,"正在解密核对 $done / $total 项")})
    state.value=BackupStatus(true,"正在写入选择的位置")
    app.contentResolver.openOutputStream(uri,"wt")!!.use{output->encrypted.inputStream().use{input->input.copyTo(output,65536)}};written=true
    state.value=BackupStatus(true,"正在回读核对已写入文件")
    val expected=BackupArchive.hash(encrypted);val digest=MessageDigest.getInstance("SHA-256");var read=0L
    app.contentResolver.openInputStream(uri)!!.use{input->val b=ByteArray(65536);while(true){val n=input.read(b);if(n<0)break;read+=n;check(read<=encrypted.length());digest.update(b,0,n)}}
    check(read==encrypted.length()&&digest.digest().joinToString(""){"%02x".format(it)}==expected){"DESTINATION_READBACK_FAILED"}
    val receipt=JSONObject().put("backupId",manifest.getString("backupId")).put("createdAt",manifest.getLong("createdAt")).put("sha256",expected).put("bytes",read).put("destinationReadbackVerified",true)
    check(BackupHistory.append(receiptPrefs,receipt))
    state.value=BackupStatus(false,"加密备份已保存，文件核验通过。",true)
   }
  }catch(_:Exception){state.value=BackupStatus(false,if(written)"文件已写入，但回读或收尾未确认；请保留文件，不能视作已校验备份"else "未完成导出，请先结束采集并检查原音、存储和文件授权；原数据保留")}
  finally{pendingPrefs.edit().putBoolean("export_pending",false).commit();password.fill('\u0000');safeRemove(app,folder);runCatching{CloudJobs.schedule(app);VoiceJobs.schedule(app)}}
 }
 private fun safeRemove(context:Context,folder:File){runCatching{val base=File(context.cacheDir,"backup-stage").canonicalFile;check(folder.canonicalFile.parentFile==base&&UUID.fromString(folder.name).toString()==folder.name);Files.walk(folder.toPath()).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}}}
}
