package cn.anran.aiassistant.direct.cloud

import okhttp3.*
import org.json.JSONArray
import java.io.IOException
import okio.BufferedSink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class ProviderFailure(val code:String,val uncertain:Boolean=false):Exception(code)

// Object-store transport failures only. Never infer that a billable ASR submission is safe to repeat.
internal fun checkStorageTransport(code:Int){
 if(code==408||code==429||code in 500..599)throw IOException("TOS_HTTP_$code")
}
interface TemporaryObjectPort {
 fun upload(key:String,file:File,requirePermission:()->Unit)
 fun downloadUrl(key:String):String
 fun deleteAndVerify(key:String):Boolean
}
class TemporaryObjects(private val cfg:JSONObject,private val scopeAcknowledged:Boolean, private val app:android.content.Context?=null):TemporaryObjectPort {
 private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).connectTimeout(12,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS).writeTimeout(45,TimeUnit.SECONDS).build().also{CloudNetwork.track(it)}
 private val bucket=cfg.optString("tos_bucket",cfg.optString("reference_bucket"))
 private val region=cfg.optString("tos_region")
 private fun signed(method:String,path:String,hash:String=TosSigning.hash(byteArrayOf()),query:Map<String,String> = emptyMap(),expires:Int?=null):TosSigning.Signed {
  if(!scopeAcknowledged)throw ProviderFailure("TOS_SCOPE_CONFIRMATION_REQUIRED")
  if(cfg.optString("tos_ak").isBlank()||cfg.optString("tos_sk").isBlank()||bucket.isBlank()||region.isBlank())throw ProviderFailure("TOS_NOT_CONFIGURED")
  return TosSigning.sign(cfg.getString("tos_ak"),cfg.getString("tos_sk"),region,bucket,method,path,hash,query,expires=expires)
 }
 private fun request(method:String,path:String,query:Map<String,String> = emptyMap()):Pair<Int,ByteArray>{
  val signed=signed(method,path,query=query);val builder=Request.Builder().url(signed.url)
  signed.headers.forEach{(key,value)->builder.header(key,value)}
  return CloudNetwork.execute(client,builder.method(method,null).build()).use{response->
   val body=response.body?.byteStream()?.use{stream->val bytes=stream.readBytesBounded(2*1024*1024);bytes}?:byteArrayOf()
   response.code to body
  }
 }
 private fun ensurePrivate(){
  val (aclStatus,aclBody)=request("GET","/",mapOf("acl" to ""))
  checkStorageTransport(aclStatus)
  TosPrivacyPolicy.requirePrivateAcl(aclStatus,aclBody)
  val (policyStatus,policyBody)=request("GET","/",mapOf("policy" to ""))
  checkStorageTransport(policyStatus)
  TosPrivacyPolicy.requirePrivatePolicy(policyStatus,policyBody)
 }
 override fun upload(key:String,file:File,requirePermission:()->Unit)=upload(key,file,null,requirePermission=requirePermission)
 internal fun upload(key:String,file:File,voicePermit:Long?,automaticVoicePermit:Long?=null,configurationPermit:Long?=null,
  stagePut:()->Unit={},rollbackUnsentPut:()->Unit={},importVoice:ImportVoiceDispatch.Lease?=null,logical:String?=null,
  uploaded:(UploadedAudio)->Unit={},chunkCheck:(()->Unit)?=null,requirePermission:()->Unit){
  FileProviderConfiguration.dispatch.serialUpload(configurationPermit){registerConfiguration->
  FileVoiceScope.automatic.serialUpload(automaticVoicePermit){registerAutomatic->
   FileVoiceScope.shared.serialUpload(voicePermit){register->
   (importVoice?.scope?:FileVoiceScope.automatic).serialUpload(importVoice?.permit){registerImport->
   val path=TosPrivacyPolicy.objectPath(key)
   requirePermission()
   ensurePrivate()
   val hash=audioHash(file)
   val multipartOwner=MultipartAudio.forImport(logical,file.length())
   if(multipartOwner!=null && app!=null){
    stagePut()
    val upload=multipart(key,chunkCheck?:requirePermission){call->
     requirePermission()
     register(call);registerAutomatic(call);registerImport(call);registerConfiguration(call)
    }
    try {
     val tag=upload.upload(file,hash){bytes->UploadProgress.update(multipartOwner,bytes,file.length())}
     uploaded(UploadedAudio(hash,file.length(),tag))
    }
    finally { UploadProgress.clear(multipartOwner) }
   }else{
   val signed=signed("PUT",path,hash);val request=Request.Builder().url(signed.url);signed.headers.forEach{(k,v)->request.header(k,v)}
   val put=request.put(if(logical==null)file.asRequestBody("audio/wav".toMediaType()) else progressBody(file.readBytes(),beforeWrite=chunkCheck?:requirePermission){bytes->UploadProgress.update(logical,bytes,file.length())}).build()
   var staged=false
   try{
    CloudNetwork.execute(client,put){call->
     requirePermission()
     register(call);registerAutomatic(call);registerImport(call);registerConfiguration(call)
     stagePut()
     staged=true
    }.use{
     checkStorageTransport(it.code)
     if(it.code!=200)throw ProviderFailure("TOS_PUT_HTTP_${it.code}")
     uploaded(UploadedAudio(hash,file.length(),it.header("ETag")?.trim('"')))
    }
   }catch(failure:ProviderFailure){
    if(staged&&failure.code==CloudNetwork.CANCELLED_BEFORE_EXECUTE)rollbackUnsentPut()
    throw failure
   }finally{if(logical!=null)UploadProgress.clear(logical)}
   }
   }
  }
  }
  }
 }
 private fun audioHash(file:File):String{
  val digest=MessageDigest.getInstance("SHA-256")
  file.inputStream().use{input->
   val buffer=ByteArray(65536)
   while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}
  }
  return digest.digest().joinToString(""){"%02x".format(it)}
 }

 /** Read-only checks. A missing object can restart the normal upload path. A transport
  * error cannot establish absence, so leave the original task and receipt in place. */
 internal fun reusable(key:String,file:File,expected:UploadedAudio,configurationPermit:Long,requirePermission:()->Unit):Boolean =
  FileProviderConfiguration.dispatch.serialUpload(configurationPermit){register->
   requirePermission()
   if(file.length()!=expected.bytes||audioHash(file)!=expected.sha256)throw ProviderFailure("AUDIO_CONTENT_CHANGED")
   requirePermission()
   ensurePrivate()
   val auth=signed("HEAD",TosPrivacyPolicy.objectPath(key))
   val request=Request.Builder().url(auth.url).head()
   auth.headers.forEach{(k,v)->request.header(k,v)}
   CloudNetwork.execute(client,request.build()){call->requirePermission();register(call)}.use{
    if(it.code==404)return@use false
    checkStorageTransport(it.code)
    if(it.code!=200)throw ProviderFailure("TOS_VERIFY_HTTP_${it.code}")
    expected.matches(it.header("Content-Length")?.toLongOrNull(),it.header("ETag")?.trim('"'))
   }
  }
 private fun progressBody(content:ByteArray,json:Boolean=false, beforeWrite:()->Unit={}, report:(Long)->Unit)=object:RequestBody(){
  override fun contentType()=(if(json)"application/json" else "audio/wav").toMediaType()
  override fun contentLength()=content.size.toLong()
  override fun isOneShot()=true
  override fun writeTo(sink:BufferedSink){
   var offset=0
   while(offset<content.size){
    beforeWrite()
    val count=minOf(65536,content.size-offset)
    sink.write(content,offset,count)
    offset+=count
    report(offset.toLong())
   }
  }
 }

 private fun multipart(key:String, beforeWrite:()->Unit={}, authorize:(Call)->Unit):MultipartAudio {
  val path=TosPrivacyPolicy.objectPath(key)
  // Kept outside the business database: outstanding cleanup can outlive a local reset.
  val journal=checkNotNull(app).getSharedPreferences("private-tos-resume",0)
  val scope=TosSigning.hash((configId(cfg)+":"+key).toByteArray())
  val transport=object:PartServer{
   override var entityTag:String?=null
   private fun send(method:String, params:Map<String,String>, bytes:ByteArray=byteArrayOf(),
                    report:(Long)->Unit={}):Pair<String?,ByteArray>{
    val signed=signed(method,path,TosSigning.hash(bytes),params)
    val req=Request.Builder().url(signed.url)
    signed.headers.forEach{(k,v)->req.header(k,v)}
    val body=when(method){
     "POST","PUT"->progressBody(bytes,method=="POST"&&bytes.isNotEmpty(),beforeWrite,report)
     else->null
    }
    val request=req.method(method,body)
    if(method=="POST"&&bytes.isNotEmpty())request.header("Content-Type","application/json")
    CloudNetwork.execute(client,request.build(),authorize).use{response->
     val code=response.code
     if(code==404&&method=="DELETE")return null to byteArrayOf()
     if(code==404)throw ProviderFailure("TOS_UPLOAD_EXPIRED")
     checkStorageTransport(code)
     if(method=="DELETE"&&code!=204)throw IOException("TOS_ABORT_UNCONFIRMED")
     if(!response.isSuccessful)throw ProviderFailure("TOS_MULTIPART_HTTP_$code")
     val payload=response.body?.byteStream()?.readBytesBounded(65536)?:byteArrayOf()
     return response.header("ETag")?.trim('"') to payload
    }
   }
   override fun initiate():String {
    val result=JSONObject(String(send("POST",mapOf("uploads" to "")).second,Charsets.UTF_8))
    return result.optString("UploadId").ifBlank{result.getString("UploadID")}.also{require(it.isNotBlank())}
   }
   override fun upload(uploadId:String,number:Int,bytes:ByteArray,onWrite:(Long)->Unit):String=
    send("PUT",mapOf("uploadId" to uploadId,"partNumber" to number.toString()),bytes,onWrite).first.orEmpty()
   override fun complete(uploadId:String,parts:JSONArray){
    val payload=JSONObject().put("Parts",parts).toString().toByteArray()
    val reply=send("POST",mapOf("uploadId" to uploadId),payload).second
    if(reply.isEmpty()||JSONObject(String(reply,Charsets.UTF_8)).optString("ETag").isBlank())throw IOException("TOS_COMPLETE_UNVERIFIED")
   }
   override fun abort(uploadId:String){send("DELETE",mapOf("uploadId" to uploadId))}
   override fun length():Long?{
    val auth=signed("HEAD",path)
    val request=Request.Builder().url(auth.url).head()
    auth.headers.forEach{(k,v)->request.header(k,v)}
    CloudNetwork.execute(client,request.build(),authorize).use{
     if(it.code==404)return null
     if(!it.isSuccessful)throw IOException("TOS_VERIFY_HTTP_"+it.code)
     entityTag=it.header("ETag")?.trim('"')
     return it.header("Content-Length")?.toLongOrNull()
    }
   }
  }
  return MultipartAudio(transport,{journal.getString(scope,null)},{value->
   if(!journal.edit().putString(scope,value).commit())throw IOException("CHECKPOINT_WRITE_FAILED")
  })
 }
 override fun downloadUrl(key:String)=signed("GET",TosPrivacyPolicy.objectPath(key),expires=900).url
 override fun deleteAndVerify(key:String):Boolean {
  val path=TosPrivacyPolicy.objectPath(key)
  if(app!=null)multipart(key){}.cancel()
  fun checked(status:Int):Int{if(status in setOf(401,403,429)||status>=500)throw ProviderFailure("TOS_CLEANUP_HTTP_$status");return status}
  val (status,_)=request("DELETE",path);return checked(status) in setOf(204,404)&&checked(request("HEAD",path).first)==404
 }
 companion object {fun configId(cfg:JSONObject)=TosSigning.hash(listOf(cfg.optString("speech_api_key"),cfg.optString("tos_ak"),cfg.optString("tos_bucket",cfg.optString("reference_bucket")),cfg.optString("tos_region")).joinToString("\n").toByteArray())}
}

fun java.io.InputStream.readBytesBounded(limit:Int):ByteArray {
 val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
 while(true){val n=read(buffer);if(n<0)break;if(output.size()+n>limit)throw ProviderFailure("RESPONSE_TOO_LARGE");output.write(buffer,0,n)}
 return output.toByteArray()
}
