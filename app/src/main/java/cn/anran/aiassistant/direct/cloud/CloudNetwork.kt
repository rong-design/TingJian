package cn.anran.aiassistant.direct.cloud
import cn.anran.aiassistant.direct.maintenance.OperationGate
import okhttp3.*
import okio.BufferedSink
/** Cancel existing calls and prevent another call from starting during maintenance. */
object CloudNetwork {
 private val clients=java.util.Collections.newSetFromMap(java.util.WeakHashMap<OkHttpClient,Boolean>())
 @Synchronized fun track(client:OkHttpClient):OkHttpClient{clients.add(client);return client}
 @Synchronized fun cancelAll(){clients.toList().forEach{it.dispatcher.cancelAll()}}
 const val MAINTENANCE_IN_PROGRESS="MAINTENANCE_IN_PROGRESS"
 const val CANCELLED_BEFORE_EXECUTE="CALL_CANCELLED_BEFORE_EXECUTE"
 // A 503 with Retry-After: 0 can trigger a follow-up even when connection retries are disabled.
 internal fun oneShot(body:RequestBody):RequestBody=object:RequestBody(){
  override fun contentType()=body.contentType()
  override fun contentLength()=body.contentLength()
  override fun isOneShot()=true
  override fun writeTo(sink:BufferedSink)=body.writeTo(sink)
 }
 fun execute(client:OkHttpClient,request:Request,beforeExecute:(Call)->Unit={}):Response {
  val call=client.newCall(request)
  if(OperationGate.busy&&!OperationGate.owner)throw ProviderFailure(MAINTENANCE_IN_PROGRESS)
  beforeExecute(call)
  if(call.isCanceled())throw ProviderFailure(CANCELLED_BEFORE_EXECUTE)
  return call.execute()
 }
}
