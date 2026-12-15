package cn.anran.aiassistant.direct.platform

import android.content.Context
import androidx.work.*
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.BirthdayCalendarEntry
import cn.anran.aiassistant.direct.domain.BirthdayCalendarLink
import cn.anran.aiassistant.direct.domain.BirthdayCalendarPolicy
import cn.anran.aiassistant.direct.domain.BirthdayPolicy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

object BirthdayCalendarSync {
 private const val PERIODIC="direct-birthday-calendar"
 private const val REFRESH="direct-birthday-calendar-refresh"
 private val lock=Any()
 private val changes=MutableStateFlow(0L)
 val updates=changes.asStateFlow()
 val permissions get()=AndroidBirthdayCalendar.permissions
 fun permitted(context:Context)=AndroidBirthdayCalendar.permitted(context)
 fun choices(context:Context):List<BirthdayCalendarChoice> = if(permitted(context))AndroidBirthdayCalendar(context).choices()else emptyList()

 private fun prefs(context:Context)=context.getSharedPreferences("birthday_calendar_private",0)
 private fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 private fun load(context:Context):BirthdayCalendarLink?{
  val p=prefs(context)
  val token=p.getString("token",null)?:return null
  val calendar=BirthdayCalendarLink(p.getLong("calendar",-1),p.getString("accountTag",null).orEmpty(),token,p.getLong("generation",-1),p.getBoolean("enabled",false))
  BirthdayCalendarPolicy.validate(calendar)
  return calendar
 }

 data class View(val active:Boolean,val cleanupPending:Boolean,val count:Int?,val problem:String?,val label:String?=null,
                 val paused:Boolean=false,val checkedAt:Long=0L)
 fun view(context:Context):View=synchronized(lock){
  val link=load(context)?:return@synchronized View(false,false,null,null)
  val prefs=prefs(context)
  val active=link.enabled&&link.generation==generation(context)
  val problem=if(!permitted(context))"CALENDAR_PERMISSION"else prefs.getString("problem",null)
  View(active,!active,prefs.getInt("count",-1).takeIf{it>=0&&active},problem,prefs.getString("label",null).takeIf{active},
   checkedAt=prefs.getLong("checkedAt",0L).takeIf{active}?:0L)
 }

 fun enable(context:Context,choice:BirthdayCalendarChoice,expectedGeneration:Long)=OperationGate.shared{
  synchronized(lock){
   check(generation(context)==expectedGeneration){"数据空间已变化，请重新打开设置"}
   check(load(context)==null){"先关闭或清理原日历同步"}
   check(permitted(context)&&choices(context).any{it.id==choice.id&&it.accountTag==choice.accountTag}){"日历权限或选择已变化"}
   val link=BirthdayCalendarLink(choice.id,choice.accountTag,UUID.randomUUID().toString(),expectedGeneration,true)
   BirthdayCalendarPolicy.validate(link)
   check(prefs(context).edit().clear().putLong("calendar",link.calendarId).putString("accountTag",link.accountTag)
    .putString("token",link.ownerToken).putLong("generation",link.generation).putBoolean("enabled",true).putString("label",choice.label).commit())
   changes.value++
   scheduleHeld(context,link,false)
  }
 }

 fun disableAndRemove(context:Context,expectedGeneration:Long)=OperationGate.shared{
  synchronized(lock){
   check(generation(context)==expectedGeneration){"数据空间已变化，请重新打开设置"}
   val link=load(context)?:return@synchronized
   check(prefs(context).edit().putBoolean("enabled",false).remove("count").remove("label").remove("problem").commit())
   cancel(context)
   try{
    check(permitted(context)){"CALENDAR_PERMISSION"}
    AndroidBirthdayCalendar(context).clearOwned(link,BirthdayCalendarEventLedger(prefs(context)))
    check(prefs(context).edit().clear().commit())
   }catch(error:Exception){
    prefs(context).edit().putString("problem",reason(error)).apply()
    throw error
   }finally{changes.value++}
  }
 }

 /** Clear and restore revoke authority while retaining only enough data for an explicit later cleanup. */
 fun suspendForMaintenance(context:Context){
  check(OperationGate.owner)
  synchronized(lock){
   prefs(context).edit().putBoolean("enabled",false).remove("count").remove("label").remove("problem").commit()
   cancel(context)
   changes.value++
  }
 }

 fun request(context:Context,replaceRefresh:Boolean=false){
  if(OperationGate.busy||!prefs(context).getBoolean("enabled",false))return
  runCatching{OperationGate.shared{
   synchronized(lock){load(context)?.takeIf{it.enabled&&it.generation==generation(context)}?.let{scheduleHeld(context,it,replaceRefresh)}}
  }}
 }

 private fun cancel(context:Context){runCatching{
  val work=WorkManager.getInstance(context)
  work.cancelUniqueWork(PERIODIC);work.cancelUniqueWork(REFRESH)
 }}

 private fun scheduleHeld(context:Context,link:BirthdayCalendarLink,replaceRefresh:Boolean){
  if(!permitted(context))return
  val data=workDataOf("generation" to link.generation,"token" to link.ownerToken)
  val work=WorkManager.getInstance(context)
  work.enqueueUniquePeriodicWork(PERIODIC,ExistingPeriodicWorkPolicy.KEEP,
   PeriodicWorkRequestBuilder<BirthdayCalendarWorker>(12,TimeUnit.HOURS).setInputData(data).build())
  work.enqueueUniqueWork(REFRESH,if(replaceRefresh)ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,OneTimeWorkRequestBuilder<BirthdayCalendarWorker>().setInputData(data).build())
 }

 internal fun reconcile(context:Context,expectedGeneration:Long,token:String?,stop:()->Boolean)=OperationGate.shared{
  synchronized(lock){
   val link=load(context)?:return@synchronized
   if(!link.enabled||link.generation!=expectedGeneration||expectedGeneration!=generation(context)||link.ownerToken!=token||stop())return@synchronized
   try{
    check(permitted(context)){"CALENDAR_PERMISSION"}
    val store=LocalStore.get(context)
    val today=LocalDate.now()
    val desired=store.runInTransaction<List<BirthdayCalendarEntry>>{
     val people=store.voices().allPeople().filter{!it.deleted&&it.mergedInto==null}.associateBy{it.id}
     val birthdays=store.personBirthdays().activeRows()+store.personDetails().activeLegacyBirthdayRows().mapNotNull{BirthdayPolicy.legacy(it.personId,it.birthDate)}
     birthdays.mapNotNull{row->people[row.personId]?.let{BirthdayCalendarPolicy.entry(link,row,it.name,today,ChineseBirthdayCalendar::exactDate)}}
    }
    val count=AndroidBirthdayCalendar(context).publish(link,BirthdayCalendarEventLedger(prefs(context)),desired){!stop()&&!OperationGate.busy&&permitted(context)}
    prefs(context).edit().putInt("count",count).putLong("checkedAt",System.currentTimeMillis()).remove("problem").apply()
   }catch(error:Exception){
    prefs(context).edit().remove("count").putString("problem",reason(error)).apply()
   }finally{changes.value++}
  }
 }

 private fun reason(error:Exception)=when{
  error is SecurityException->"CALENDAR_PERMISSION"
  error.message in setOf("CALENDAR_PERMISSION","CALENDAR_TARGET_UNAVAILABLE","CALENDAR_REMINDERS_UNSUPPORTED","CALENDAR_CLEANUP_PENDING","CALENDAR_MARKER_CONFLICT")->error.message!!
  else->"CALENDAR_IO"
 }
}

class BirthdayCalendarWorker(context:Context,params:WorkerParameters):Worker(context,params){
 override fun doWork():Result=try{
  BirthdayCalendarSync.reconcile(applicationContext,inputData.getLong("generation",-1),inputData.getString("token")){isStopped}
  Result.success()
 }catch(_:MaintenanceBusy){if(runAttemptCount<3&&!isStopped)Result.retry()else Result.success()}
}
