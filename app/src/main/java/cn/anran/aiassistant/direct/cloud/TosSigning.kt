package cn.anran.aiassistant.direct.cloud

import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** TOS V4 follows the official ve-tos-python-sdk auth algorithm (Apache-2.0). */
object TosSigning {
 data class Signed(val url:String,val headers:Map<String,String>)
 fun hash(data:ByteArray)=MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)}
 private fun hmac(key:ByteArray,value:String)=Mac.getInstance("HmacSHA256").apply{init(SecretKeySpec(key,"HmacSHA256"))}.doFinal(value.toByteArray(Charsets.UTF_8))
 private fun encode(value:String)=URLEncoder.encode(value,"UTF-8").replace("+","%20").replace("%7E","~").replace("*","%2A")
 fun now():String=SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'",Locale.US).apply{timeZone=TimeZone.getTimeZone("UTC")}.format(Date())
 fun sign(ak:String,sk:String,region:String,bucket:String,method:String,path:String,bodyHash:String,query:Map<String,String> = emptyMap(),date:String=now(),expires:Int?=null):Signed {
  require(bucket.matches(Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]"))&&region.matches(Regex("[a-z0-9-]+")))
  require(date.matches(Regex("[0-9]{8}T[0-9]{6}Z")))
  require(path=="/"||path.matches(Regex("/ai-assistant-direct/[A-Za-z0-9_./-]+"))&&!path.contains(".."))
  val host="$bucket.tos-$region.volces.com";val scope="${date.take(8)}/$region/tos/request"
  val headers=sortedMapOf("host" to host);val params=query.toSortedMap()
  if(expires==null){headers["x-tos-date"]=date;headers["x-tos-content-sha256"]=bodyHash}else{
   require(expires in 1..900);params.putAll(mapOf("X-Tos-Algorithm" to "TOS4-HMAC-SHA256","X-Tos-Credential" to "$ak/$scope","X-Tos-Date" to date,"X-Tos-Expires" to expires.toString(),"X-Tos-SignedHeaders" to "host"))
  }
  val uri=path.split('/').joinToString("/"){encode(it)}
  var qs=params.entries.joinToString("&"){encode(it.key)+"="+encode(it.value)}
  val names=headers.keys.joinToString(";")
  val canonical=listOf(method,uri,qs,headers.entries.joinToString(""){it.key+":"+it.value+"\n"},names,headers["x-tos-content-sha256"]?:"UNSIGNED-PAYLOAD").joinToString("\n")
  var material=sk.toByteArray(Charsets.UTF_8)
  for(part in listOf(date.take(8),region,"tos","request"))material=hmac(material,part)
  val signature=hmac(material,listOf("TOS4-HMAC-SHA256",date,scope,hash(canonical.toByteArray())).joinToString("\n")).joinToString(""){"%02x".format(it)}
  material.fill(0)
  if(expires==null)headers["Authorization"]="TOS4-HMAC-SHA256 Credential=$ak/$scope, SignedHeaders=$names, Signature=$signature" else qs+="&X-Tos-Signature=$signature"
  return Signed("https://$host$uri"+if(qs.isBlank())"" else "?$qs",headers)
 }
}
