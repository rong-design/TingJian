package cn.anran.aiassistant.direct.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import cn.anran.aiassistant.direct.cloud.ArkTextDispatch
import cn.anran.aiassistant.direct.cloud.FileProviderConfiguration
import cn.anran.aiassistant.direct.cloud.WakeQuestionDispatch
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

class ProviderVault(context:Context){
 private val app=context.applicationContext
 private val settings=context.getSharedPreferences("settings",0)
 private val prefs=context.getSharedPreferences("provider_private",Context.MODE_PRIVATE)
 private val alias="aiassistant.direct.providers.v1"
 internal fun configurationStamp():String?=prefs.getString("sealed",null)
 private fun key(create:Boolean=true):SecretKey {
  val store=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
  (store.getKey(alias,null) as? SecretKey)?.let{return it}
  check(create){"PROVIDER_KEY_UNAVAILABLE"}
  return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{
   init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
  }.generateKey()
 }
 fun save(value:JSONObject,expectedGeneration:Long=settings.getLong("generation",0))=cn.anran.aiassistant.direct.maintenance.OperationGate.shared{saveHeld(value,expectedGeneration)}
 @Synchronized private fun saveHeld(value:JSONObject,expectedGeneration:Long){
  cn.anran.aiassistant.direct.maintenance.OperationGate.assertAvailable();check(settings.getLong("generation",0)==expectedGeneration)
  require(value.optString("speech_api_key").length<=4096&&value.optString("ark_api_key").length<=4096)
  require(ArkTextModels.validOverrides(value))
  for(field in listOf("voice_group_capacity","voice_match_capacity"))cn.anran.aiassistant.direct.identity.VoiceCapacityPolicy.configured(if(value.has(field))value.get(field)else null)
  val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.ENCRYPT_MODE,key())}
  val plaintext=value.toString().toByteArray()
  try{
   check(settings.getLong("generation",0)==expectedGeneration)
   val raw=JSONObject().put("iv",Base64.encodeToString(cipher.iv,Base64.NO_WRAP))
    .put("sealed",Base64.encodeToString(cipher.doFinal(plaintext),Base64.NO_WRAP))
   val current={runCatching(::read).getOrNull()}
   ArkTextDispatch.update(value,current){
    FileProviderConfiguration.update(value,current){
     WakeQuestionDispatch.app.configurationChange { check(prefs.edit().putString("sealed",raw.toString()).commit()) }
    }
   }
   cn.anran.aiassistant.direct.identity.StreamReviewJobs.reauthorized(app)
  }finally{plaintext.fill(0)}
 }
 @Synchronized fun read():JSONObject {
  val raw=prefs.getString("sealed",null)?:return JSONObject()
  val envelope=JSONObject(raw)
  val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.DECRYPT_MODE,key(create=false),GCMParameterSpec(128,Base64.decode(envelope.getString("iv"),Base64.NO_WRAP)))}
  val bytes=cipher.doFinal(Base64.decode(envelope.getString("sealed"),Base64.NO_WRAP))
  return try{JSONObject(String(bytes,Charsets.UTF_8))}finally{bytes.fill(0)}
 }
 fun import(bytes:ByteArray,password:CharArray,expectedGeneration:Long=settings.getLong("generation",0)):CredentialReceipt=try{cn.anran.aiassistant.direct.maintenance.OperationGate.shared{
  check(settings.getLong("generation",0)==expectedGeneration)
  CredentialImportFlow.execute(bytes,password,persist={saveHeld(it,expectedGeneration)},readBack={check(settings.getLong("generation",0)==expectedGeneration);read()})
 }}finally{password.fill('\u0000')}
 fun snapshot():CredentialSnapshot=runCatching{
  if(!prefs.contains("sealed"))return@runCatching CredentialSnapshot(CredentialStorage.EMPTY)
  val config=read()
  val models=ArkTextModels(config)
  CredentialSnapshot(CredentialStorage.READABLE,CredentialImportFlow.receipt(config),ArkTextModels.displayName(models.realtime),ArkTextModels.displayName(models.summary))
 }.getOrDefault(CredentialSnapshot(CredentialStorage.UNREADABLE))
 fun configured():Boolean=runCatching{read().optString("speech_api_key").isNotBlank()}.getOrDefault(false)
 fun clear()=cn.anran.aiassistant.direct.maintenance.OperationGate.shared{clearHeld()}
 @Synchronized private fun clearHeld()=ArkTextDispatch.update(null,{null}){
  FileProviderConfiguration.update(null){
   WakeQuestionDispatch.app.configurationChange { check(prefs.edit().clear().commit()) }
   val store=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
   if(store.containsAlias(alias))store.deleteEntry(alias)
  }
 }
}
