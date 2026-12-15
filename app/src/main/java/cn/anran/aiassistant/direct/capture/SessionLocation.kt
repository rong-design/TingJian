package cn.anran.aiassistant.direct.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.*
import android.os.*
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicLong

/** Reserve before the asynchronous recording insert. Its callback cannot reopen a closed window. */
internal class LocationWindow {
 private val epoch=AtomicLong()
 data class Ticket(val id:Long,val revision:Long,val maintenance:Long)
 fun reserve()=Ticket(epoch.incrementAndGet(),SystemPlaces.version(),OperationGate.epoch.get())
 fun current(ticket:Ticket)=ticket.id==epoch.get() && ticket.revision==SystemPlaces.version() &&
  ticket.maintenance==OperationGate.epoch.get()
 fun close(){epoch.incrementAndGet()}
}

/** One foreground subscription, from opening a conversation to sealing it. No monitoring track. */
internal class SessionLocation(private val app:Context){
 private val main=Handler(Looper.getMainLooper())
 private val manager by lazy{app.getSystemService(LocationManager::class.java)}
 private val io=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private var listener:LocationListener?=null
 private val window=LocationWindow()
 private val prefs=app.getSharedPreferences("settings",0)
 @Volatile var foreground=false
 fun reserve()=if(foreground && prefs.getBoolean("record_place",false))window.reserve() else null
 fun open(logical:String,generation:Long,ticket:LocationWindow.Ticket){
  main.post{if(window.current(ticket))subscribe(logical,generation,ticket)}
 }
 private fun detach(){
  listener?.let{runCatching{manager?.removeUpdates(it)}}
  listener=null
 }
 @SuppressLint("MissingPermission")
 private fun subscribe(logical:String,generation:Long,ticket:LocationWindow.Ticket){
  detach()
  val service=manager?:return
  fun permitted()=ticket.revision==SystemPlaces.version() && ticket.maintenance==OperationGate.epoch.get() &&
   prefs.getLong("generation",0)==generation && wanted(app)
  fun valid()=window.current(ticket)&&foreground&&permitted()
  if(!valid())return
  val receiver=object:LocationListener{
   override fun onLocationChanged(location:Location){
    if(listener!==this)return
    if(!valid()){detach();return}
    if(!location.hasAccuracy()||!acceptable((SystemClock.elapsedRealtimeNanos()-location.elapsedRealtimeNanos)/1000000,location.accuracy))return
    val cell=SessionInfo.cell(location.latitude,location.longitude)
    val accuracy=location.accuracy
    io.launch{
     try {
      if(!SessionInfo.locate(app,logical,generation,cell,accuracy,::valid))return@launch
      // Coalesce a cached network fix and a more accurate first GPS fix. A saved cell
      // remains eligible after sealing, but subsequent fixes cannot cross sessions.
      delay(650)
      val label=SystemPlaces.lookup(app,generation,cell){
       permitted()&&SessionInfo.pendingPlace(app,logical,generation,cell)
      }?:return@launch
      SessionInfo.resolved(app,logical,generation,cell,label,::permitted)
     }catch(cancel:CancellationException){throw cancel}
     catch(_:Exception){ /* Location is optional. Never log a provider response. */ }
    }
   }
   @Deprecated("legacy") override fun onStatusChanged(provider:String?,status:Int,extras:Bundle?)=Unit
   override fun onProviderEnabled(provider:String)=Unit
   override fun onProviderDisabled(provider:String)=Unit
  }
  listener=receiver
  for(provider in listOf(LocationManager.NETWORK_PROVIDER,LocationManager.GPS_PROVIDER)){
   runCatching{
    if(valid()&&service.isProviderEnabled(provider)){
     service.getLastKnownLocation(provider)?.let(receiver::onLocationChanged)
     service.requestLocationUpdates(provider,300000L,50f,receiver,Looper.getMainLooper())
    }
   }
  }
  // A single place is sufficient. Release GPS even when a provider never reports.
  main.postDelayed({if(listener===receiver)detach()},45000)
 }
 fun close(){window.close();main.post{detach()}}
 fun destroy(){close();io.cancel()}
 companion object{
  fun acceptable(ageMs:Long,accuracy:Float)=ageMs in 0..120000L&&accuracy in 0f..200f
  fun allowed(app:Context)=app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED||
    app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED
  fun wanted(app:Context)=app.getSharedPreferences("settings",0).getBoolean("record_place",false)&&allowed(app)
 }
}
