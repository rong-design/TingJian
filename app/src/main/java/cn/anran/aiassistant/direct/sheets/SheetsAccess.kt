package cn.anran.aiassistant.direct.sheets

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONObject
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

internal class SheetsAccess(context:Context){
 companion object{
  val mutations=Any()
  fun statusKey(revision:String,field:String)="grant:$revision:$field"
 }
 private val app=context.applicationContext
 private val prefs=context.getSharedPreferences("sheets_private",0)
 private val settings=context.getSharedPreferences("settings",0)
 private val alias="aiassistant.direct.sheets.v1"
 private fun key(create:Boolean):SecretKey{
  val store=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
  (store.getKey(alias,null)as?SecretKey)?.let{return it};check(create)
  return KeyGenerator.getInstance("AES","AndroidKeyStore").apply{init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
   .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())}.generateKey()
 }
 @Synchronized fun read():JSONObject?{
  val raw=prefs.getString("sealed",null)?:return null;val value=JSONObject(raw)
  val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,Base64.getDecoder().decode(value.getString("iv"))))}
  val bytes=cipher.doFinal(Base64.getDecoder().decode(value.getString("data")))
  return try{JSONObject(String(bytes,Charsets.UTF_8))}finally{bytes.fill(0)}
 }
 @Synchronized private fun save(value:JSONObject){
  val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.ENCRYPT_MODE,key(true))}
  val bytes=value.toString().toByteArray()
  try{val encrypted=cipher.doFinal(bytes);check(prefs.edit().putString("sealed",JSONObject()
   .put("iv",Base64.getEncoder().encodeToString(cipher.iv)).put("data",Base64.getEncoder().encodeToString(encrypted)).toString()).commit())}
  finally{bytes.fill(0)}
 }
 fun enable(credential:JSONObject,spreadsheet:String,title:String,expectedGeneration:Long,expectedEpoch:Long,catalog:org.json.JSONArray?=null)=OperationGate.shared{synchronized(mutations){
  val target=SheetsApi.id(spreadsheet)
  SheetsApi.validateCredential(credential);val gen=settings.getLong("generation",0)
  check(gen==expectedGeneration&&OperationGate.epoch.get()==expectedEpoch){"SHEETS_SETUP_EXPIRED"}
  check(read()==null){"SHEETS_ACCESS_CHANGED"}
  val value=JSONObject().put("credential",credential).put("spreadsheet",target).put("title",title)
   .put("namespace",UUID.randomUUID().toString()).put("revision",UUID.randomUUID().toString())
   .put("authorized_at",System.currentTimeMillis()).put("generation",gen).put("enabled",false).put("first_enable_pending",true)
  val directory=catalog?.let{SheetsPreset.parseCatalog(it,target)}
  val library=SheetsLibrary.prefs(app)
  check(library.getStringSet("books",emptySet()).isNullOrEmpty()){"SHEETS_ACCESS_CHANGED"}
  check(library.edit().putString("local_catalog",directory?.toString()).commit())
  save(value);SheetsNetwork.cancel();cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator.forget()
 }}
 fun setEnabled(enabled:Boolean,expectedRevision:String)=OperationGate.shared{synchronized(mutations){
  val value=checkNotNull(read());check(value.getLong("generation")==settings.getLong("generation",0))
  check(value.getString("revision")==expectedRevision){"SHEETS_ACCESS_CHANGED"}
  check(validTarget(value)){"SHEETS_ACCESS_CHANGED"}
  if(value.optBoolean("enabled")==enabled)return@synchronized
  if(enabled && value.optBoolean("first_enable_pending")){
   value.put("authorized_at",System.currentTimeMillis())
   value.remove("first_enable_pending")
  }
  save(value.put("enabled",enabled));cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator.forget()
  SheetsNetwork.cancel()
  if(enabled){
   SheetsQueue(cn.anran.aiassistant.direct.data.LocalStore.get(app),value.getLong("generation"),expectedRevision).resumeBlocked()
   SheetsJobs.start(app)
  }
 }}
 internal class LibrarySession(val credential:JSONObject,val target:String,val current:()->Boolean)
 fun librarySession(revision:String):LibrarySession?=synchronized(mutations){
  val grant=libraryGrant()?.takeIf{it.getString("revision")==revision}?:return@synchronized null
  val generation=grant.getLong("generation")
  val sealed=prefs.getString("sealed",null)?:return@synchronized null
  LibrarySession(grant.getJSONObject("credential"),grant.getString("spreadsheet")){
   settings.getLong("generation",0)==generation&&prefs.getString("sealed",null)==sealed
  }
 }
 // The encrypted, generation-bound record owns the target, including after an upgrade.
 private fun validTarget(value:JSONObject):Boolean{
  val raw=value.optString("spreadsheet")
  return runCatching{SheetsApi.id(raw)==raw}.getOrDefault(false)
 }
 fun libraryGrant():JSONObject?=read()?.takeIf{
  it.optLong("generation",-1)==settings.getLong("generation",0) && validTarget(it)
 }
 fun usable():JSONObject?=libraryGrant()?.takeIf{it.optBoolean("enabled",false)}
 fun current(revision:String):Boolean=!OperationGate.busy&&runCatching{usable()?.getString("revision")==revision}.getOrDefault(false)
 fun disconnect(expectedRevision:String)=OperationGate.shared{synchronized(mutations){
  check(read()?.getString("revision")==expectedRevision){"SHEETS_ACCESS_CHANGED"}
  val source=cn.anran.aiassistant.direct.strategy.VocabularySources
  source.configure(app,source.generation(app),"library",false)
  forget()
 }}
 fun forget()=synchronized(mutations){
  cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator.forget()
  cn.anran.aiassistant.direct.cloud.VocabularyDispatch.change{
   SheetsNetwork.cancel();check(prefs.edit().clear().commit());SheetsLibrary.clear(app)
  }
  WorkReset.clear(app)
  KeyStore.getInstance("AndroidKeyStore").apply{load(null);if(containsAlias(alias))deleteEntry(alias)}
 }
}

private object WorkReset{
 fun clear(context:Context){
  androidx.work.WorkManager.getInstance(context).cancelAllWorkByTag("tingjian-sheets")
  SheetsQueue.forget(cn.anran.aiassistant.direct.data.LocalStore.get(context))
  val root=java.io.File(context.noBackupFilesDir,"sheets-outbox")
  root.listFiles().orEmpty().filter{it.isFile}.forEach{check(it.delete()||!it.exists())}
  check(context.getSharedPreferences("sheets_status",0).edit().clear().commit())
 }
}
