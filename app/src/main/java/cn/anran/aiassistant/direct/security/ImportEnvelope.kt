package cn.anran.aiassistant.direct.security

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Interoperable with the private Windows provisioning utility. No Android dependency. */
object ImportEnvelope {
 const val ITERATIONS=210000
 private val aad="AI_ASSISTANT_DIRECT_KEYS_V1".toByteArray(Charsets.US_ASCII)
 fun open(salt64:String,iv64:String,body64:String,password:CharArray,iterations:Int):ByteArray {
  require(iterations==ITERATIONS)
  val decoder=Base64.getDecoder();val salt=decoder.decode(salt64);val iv=decoder.decode(iv64);val body=decoder.decode(body64)
  require(salt.size==16&&iv.size==12&&body.size in 17..32768&&password.size in 12..128)
  val spec=PBEKeySpec(password,salt,iterations,256)
  val material=try{SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded}finally{spec.clearPassword()}
  try {
   val cipher=Cipher.getInstance("AES/GCM/NoPadding")
   cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(material,"AES"),GCMParameterSpec(128,iv));cipher.updateAAD(aad)
   return cipher.doFinal(body)
  }finally{material.fill(0)}
 }
}
