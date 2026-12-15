package cn.anran.aiassistant.direct.maintenance
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Public envelope in ZIP comment; derived ZIP password never persisted. */
object BackupPassword {
 const val ITERATIONS=310000
 fun envelope():String {val salt=ByteArray(16);SecureRandom().nextBytes(salt);return "AIDB1:$ITERATIONS:"+Base64.getUrlEncoder().withoutPadding().encodeToString(salt)}
 fun derive(password:CharArray,envelope:String):CharArray {
  require(password.size in 12..128&&envelope.matches(Regex("AIDB1:310000:[A-Za-z0-9_-]{22}")))
  val salt=Base64.getUrlDecoder().decode(envelope.substringAfterLast(':'));require(salt.size==16)
  val spec=PBEKeySpec(password,salt,ITERATIONS,256)
  try{val bytes=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
   return try{val hex="0123456789abcdef";CharArray(bytes.size*2){index->val value=bytes[index/2].toInt()and 255;hex[if(index%2==0)value ushr 4 else value and 15]}}finally{bytes.fill(0)}
  }finally{spec.clearPassword();salt.fill(0)}
 }
}
