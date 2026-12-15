package cn.anran.aiassistant.direct.cloud

import okhttp3.Call

/** Tracks prepared HTTP calls so voice consent changes can cancel them before execution. */
internal class FileVoiceScope(private val revokedCode:String=FileJobResume.PERMISSION_CHANGED) {
 private var version=0L
 private var changes=0
 private val calls=mutableSetOf<Call>()

 @Synchronized fun permit():Long?=version.takeIf{changes==0}
 @Synchronized fun allows(permit:Long):Boolean=changes==0&&permit==version
 @Synchronized fun register(permit:Long,call:Call){
  if(!allows(permit))throw ProviderFailure(revokedCode)
  calls.add(call)
 }
 @Synchronized fun finish(call:Call){calls.remove(call)}
 @Synchronized internal fun beginIfIdle():Boolean {
  if(changes!=0 || calls.isNotEmpty())return false
  version=Math.addExact(version,1)
  changes++
  return true
 }
 @Synchronized fun beginChange(){version=Math.addExact(version,1);changes++;calls.forEach{it.cancel()}}
 @Synchronized fun endChange(){check(changes>0);changes--}

 fun <T> use(permit:Long?,execute:((Call)->Unit)->T):T{
  val registered=mutableListOf<Call>()
  try{return execute{call->if(permit!=null){register(permit,call);registered.add(call)}}}
  finally{registered.forEach(::finish)}
 }

 // Strictly sequential transport. The previous response is closed before the next call.
 // Do not retain completed OkHttp calls and their 8 MiB request bodies until the last part.
 fun <T> serialUpload(permit:Long?,execute:((Call)->Unit)->T):T{
  if(permit==null)return execute{}
  fun checkScope(){if(!allows(permit))throw ProviderFailure(revokedCode)}
  checkScope()
  var active:Call?=null
  try{
   val result=execute{call->
    active?.let(::finish)
    register(permit,call)
    active=call
   }
   checkScope()
   return result
  }catch(failure:Exception){checkScope();throw failure}
  finally{active?.let(::finish)}
 }

 fun <T> upload(permit:Long?,execute:((Call)->Unit)->T):T{
  fun checkScope(){if(permit!=null&&!allows(permit))throw ProviderFailure(revokedCode)}
  checkScope()
  val result=try{use(permit,execute)}catch(failure:Exception){checkScope();throw failure}
  checkScope()
  return result
 }

 companion object{
  val shared=FileVoiceScope()
  val automatic=FileVoiceScope(FileJobResume.AUTOMATIC_VOICE_OFF)
 }
}

/** A recording lease pairs the captured permit with the same scope used by a local pause. */
internal object ImportVoiceDispatch {
 private data class Active(val scope:FileVoiceScope, var references:Int)
 private val active=mutableMapOf<Pair<Long,String>,Active>()

 class Lease internal constructor(val scope:FileVoiceScope,private val release:()->Unit):AutoCloseable {
  val permit=scope.permit()
  fun allows()=permit?.let(scope::allows)==true
  override fun close()=release()
 }

 fun acquire(recording:String,generation:Long):Lease {
  val key=generation to recording
  val scope=synchronized(active){
   active.getOrPut(key){Active(FileVoiceScope(FileJobResume.AUTOMATIC_VOICE_OFF),0)}
    .also{it.references++}.scope
  }
  return Lease(scope){
   synchronized(active){
    val entry=active.getValue(key)
    if(--entry.references==0)active.remove(key)
   }
  }
 }

 fun <T> revoke(recording:String,generation:Long,change:()->T):T=acquire(recording,generation).use{lease->
  lease.scope.beginChange()
  try{change()}finally{lease.scope.endChange()}
 }
}
