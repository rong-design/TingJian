package cn.anran.aiassistant.direct.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.work.*
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.domain.BirthdayCalendarLink
import cn.anran.aiassistant.direct.domain.BirthdayCalendarPolicy
import cn.anran.aiassistant.direct.domain.TaskCalendarPolicy
import cn.anran.aiassistant.direct.domain.TaskCalendarPolicy.Decision
import cn.anran.aiassistant.direct.domain.TaskCalendarPolicy.Resolution
import cn.anran.aiassistant.direct.domain.TaskCalendarValue
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object TaskCalendarSync {
 private const val PERIODIC="direct-task-calendar"
 private const val REFRESH="direct-task-calendar-refresh"
 private val lock=Any()
 private val changes=MutableStateFlow(0L)
 val updates=changes.asStateFlow()
 private val conflicts=MutableStateFlow(emptyList<Conflict>())
 val reviews=conflicts.asStateFlow()

 data class Conflict(val task:UserTask,val event:AndroidBirthdayCalendar.Owned?,val remote:TaskCalendarValue?,val base:TaskCalendarValue?,val token:String)

 private fun prefs(context:Context)=context.getSharedPreferences("task_calendar_private",0)
 private fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 private fun load(context:Context):BirthdayCalendarLink?{
  val p=prefs(context)
  val token=p.getString("token",null)?:return null
  return BirthdayCalendarLink(p.getLong("calendar",-1),p.getString("accountTag",null).orEmpty(),token,p.getLong("generation",-1),p.getBoolean("enabled",false),"task")
   .also(BirthdayCalendarPolicy::validate)
 }
 fun view(context:Context):BirthdayCalendarSync.View=synchronized(lock){
  val link=load(context)?:return@synchronized BirthdayCalendarSync.View(false,false,null,null)
  val p=prefs(context)
  val active=link.enabled&&link.generation==generation(context)
  val problem=if(!AndroidBirthdayCalendar.permitted(context))"CALENDAR_PERMISSION"else p.getString("problem",null)
  val paused=!link.enabled&&link.generation==generation(context)&&p.getBoolean("paused",false)
  BirthdayCalendarSync.View(active,!active&&!paused,p.getInt("count",-1).takeIf{it>=0&&(active||paused)},problem,
   p.getString("label",null).takeIf{active||paused},paused,p.getLong("checkedAt",0L).takeIf{active||paused}?:0L)
 }

 fun reminder(context:Context):Int {
  val settings=context.getSharedPreferences("settings",0)
  return settings.getInt("task_alert_minutes",-1).takeIf{
   settings.getLong("task_alert_generation",-1)==generation(context)&&it in TaskCalendarPolicy.reminderChoices
  }?:-1
 }

 fun setReminder(context:Context,expectedGeneration:Long,minutes:Int)=OperationGate.shared{
  synchronized(lock){
   require(minutes in TaskCalendarPolicy.reminderChoices && expectedGeneration==generation(context))
   check(context.getSharedPreferences("settings",0).edit().putLong("task_alert_generation",expectedGeneration)
    .putInt("task_alert_minutes",minutes).commit())
   changes.value++
  }
 }

 // Pausing retains this link and its conflict baseline. Cleanup, restore and clear must
 // invalidate the resume flag before releasing the calendar worker lock.
 fun setPaused(context:Context,expectedGeneration:Long,paused:Boolean)=OperationGate.shared{
  synchronized(lock){
   val link=checkNotNull(load(context))
   val p=prefs(context)
   check(link.generation==expectedGeneration&&generation(context)==expectedGeneration)
   if(paused)check(link.enabled) else{
    check(!link.enabled&&p.getBoolean("paused",false)&&AndroidBirthdayCalendar.permitted(context))
    AndroidBirthdayCalendar(context).ensureTarget(link)
   }
   check(p.edit().putBoolean("enabled",!paused).putBoolean("paused",paused).remove("problem").commit())
   changes.value++
   if(paused){
    conflicts.value=emptyList()
    runCatching{WorkManager.getInstance(context).also{it.cancelUniqueWork(PERIODIC);it.cancelUniqueWork(REFRESH)}}
   }else enqueue(context,link.copy(enabled=true),true)
  }
 }

 fun enable(context:Context,choice:BirthdayCalendarChoice,expectedGeneration:Long)=OperationGate.shared{
  synchronized(lock){
   check(generation(context)==expectedGeneration&&load(context)==null){"先关闭或清理原日历同步"}
   check(AndroidBirthdayCalendar.permitted(context)&&AndroidBirthdayCalendar(context).choices().any{it.id==choice.id&&it.accountTag==choice.accountTag}){"日历权限或选择已变化"}
   val token=UUID.randomUUID().toString()
   check(prefs(context).edit().clear().putLong("calendar",choice.id).putString("accountTag",choice.accountTag).putString("token",token)
    .putLong("generation",expectedGeneration).putBoolean("enabled",true).putString("label",choice.label).commit())
   changes.value++
   enqueue(context,requireNotNull(load(context)),false)
  }
 }

 private fun deactivate(context:Context){
  val p=prefs(context)
  val edit=p.edit().putBoolean("enabled",false).remove("paused").remove("checkedAt").remove("count").remove("label").remove("problem")
  p.all.keys.filter{it.startsWith("base:")||it.startsWith("skip:")}.forEach(edit::remove)
  check(edit.commit())
  conflicts.value=emptyList()
  runCatching{WorkManager.getInstance(context).also{it.cancelUniqueWork(PERIODIC);it.cancelUniqueWork(REFRESH)}}
 }

 fun disableAndRemove(context:Context,expectedGeneration:Long)=OperationGate.shared{
  synchronized(lock){
   check(generation(context)==expectedGeneration)
   val link=load(context)?:return@synchronized
   try{
    deactivate(context)
    check(AndroidBirthdayCalendar.permitted(context)){"CALENDAR_PERMISSION"}
    AndroidBirthdayCalendar(context).clearOwned(link,BirthdayCalendarEventLedger(prefs(context)))
    check(prefs(context).edit().clear().commit())
   }catch(error:Exception){
    prefs(context).edit().putString("problem",reason(error)).apply()
    throw error
   }finally{changes.value++}
  }
 }

 fun suspendForMaintenance(context:Context){
  check(OperationGate.owner)
  synchronized(lock){deactivate(context);changes.value++}
 }

 fun request(context:Context,replaceRefresh:Boolean=false){
  if(OperationGate.busy||!prefs(context).getBoolean("enabled",false))return
  runCatching{OperationGate.shared{synchronized(lock){load(context)?.takeIf{it.enabled&&it.generation==generation(context)}?.let{enqueue(context,it,replaceRefresh)}}}}
 }

 private fun enqueue(context:Context,link:BirthdayCalendarLink,replaceRefresh:Boolean){
  if(!AndroidBirthdayCalendar.permitted(context))return
  val data=workDataOf("generation" to link.generation,"token" to link.ownerToken)
  val work=WorkManager.getInstance(context)
  work.enqueueUniquePeriodicWork(PERIODIC,ExistingPeriodicWorkPolicy.KEEP,PeriodicWorkRequestBuilder<TaskCalendarWorker>(12,TimeUnit.HOURS).setInputData(data).build())
  work.enqueueUniqueWork(REFRESH,if(replaceRefresh)ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,OneTimeWorkRequestBuilder<TaskCalendarWorker>().setInputData(data).build())
 }

 private fun baseline(p:SharedPreferences,taskId:String):TaskCalendarValue?=p.getString("base:$taskId",null)?.let{
  val value=JSONObject(it)
  TaskCalendarValue(value.getString("title"),LocalDate.parse(value.getString("due")))
 }
 private fun rememberBaseline(p:SharedPreferences,taskId:String,value:TaskCalendarValue?){
  if(baseline(p,taskId)==value)return
  val edit=p.edit()
  if(value==null)edit.remove("base:$taskId")else edit.putString("base:$taskId",JSONObject().put("title",value.title).put("due",value.due.toString()).toString())
  check(edit.commit())
 }
 private fun project(event:AndroidBirthdayCalendar.Owned?)=event?.let{TaskCalendarPolicy.fromEvent(it.title,it.start,it.end,it.allDay,it.zone,it.recurrence)}

 fun reconcile(context:Context,expectedGeneration:Long,token:String?,stop:()->Boolean)=OperationGate.shared{
  synchronized(lock){
   val link=load(context)?:return@synchronized
   if(!link.enabled||link.generation!=expectedGeneration||expectedGeneration!=generation(context)||token!=link.ownerToken||stop())return@synchronized
   val p=prefs(context)
   try{
    check(AndroidBirthdayCalendar.permitted(context)){"CALENDAR_PERMISSION"}
    val adapter=AndroidBirthdayCalendar(context)
    adapter.ensureTarget(link)
    val ledger=BirthdayCalendarEventLedger(p)
    val remote=adapter.verifiedRows(link,ledger)
    val store=LocalStore.get(context)
    val issues=mutableListOf<Conflict>()
    var count=0
    for(task in store.business().calendarTasks(expectedGeneration)){
     if(stop()||OperationGate.busy)return@synchronized
     if(p.getBoolean("skip:${task.id}",false))continue
     val marker=link.marker(task.id)
     val event=remote[marker]
     val local=TaskCalendarPolicy.fromTask(task)
     val date=project(event)
     val base=baseline(p,task.id)
     val action=TaskCalendarPolicy.decide(base,local,date,event!=null&&date==null)
     when(action){
      Decision.AGREED->rememberBaseline(p,task.id,local)
      Decision.PUSH->store.runInTransaction{
       check(store.business().task(task.id)?.revision==task.revision){"TASK_CHANGED"}
       adapter.changeTask(link,ledger,marker,event,local,reminder(context))
       rememberBaseline(p,task.id,local)
      }
      Decision.PULL->{val accepted=requireNotNull(date);TaskRepository.applyCalendar(context,task,accepted,expectedGeneration);rememberBaseline(p,task.id,accepted)}
      Decision.CONFLICT->issues+=Conflict(task,event,date,base,link.ownerToken)
     }
     if(action!=Decision.CONFLICT&&(local!=null||date!=null))count++
    }
    conflicts.value=issues
    p.edit().putInt("count",count).putLong("checkedAt",System.currentTimeMillis()).remove("problem").apply()
   }catch(error:Exception){p.edit().remove("count").putString("problem",reason(error)).apply()}
   finally{changes.value++}
  }
 }

 fun resolve(context:Context,review:Conflict,resolution:Resolution)=OperationGate.shared{
  synchronized(lock){
   val link=load(context)?:error("同步已关闭")
   require(link.enabled&&link.generation==generation(context)&&link.ownerToken==review.token)
   val p=prefs(context)
   val store=LocalStore.get(context)
   val adapter=AndroidBirthdayCalendar(context)
   check(AndroidBirthdayCalendar.permitted(context)){"CALENDAR_PERMISSION"}
   adapter.ensureTarget(link)
   val ledger=BirthdayCalendarEventLedger(p)
   val marker=link.marker(review.task.id)
   val event=adapter.verifiedRows(link,ledger)[marker]
   require(event==review.event&&baseline(p,review.task.id)==review.base){"日历事件已变化，请重新核对"}
   if(resolution==Resolution.USE_CALENDAR){
    val accepted=requireNotNull(project(event))
    TaskRepository.applyCalendar(context,review.task,accepted,link.generation)
    rememberBaseline(p,review.task.id,accepted)
   }else store.runInTransaction{
    val current=store.business().task(review.task.id)?:error("任务已不存在")
    require(current.generation==link.generation&&current.revision==review.task.revision){"任务已变化，请重新核对"}
    if(resolution==Resolution.USE_APP){
     val local=TaskCalendarPolicy.fromTask(current)
     adapter.changeTask(link,ledger,marker,event,local,reminder(context))
     rememberBaseline(p,current.id,local)
    }else{
     require(event==null)
     check(p.edit().putBoolean("skip:${current.id}",true).remove("base:${current.id}").commit())
    }
   }
   conflicts.value=conflicts.value.filterNot{it.task.id==review.task.id}
   changes.value++
   enqueue(context,link,true)
  }
 }

 private fun reason(error:Exception)=when{
  error is SecurityException->"CALENDAR_PERMISSION"
  error.message in setOf("CALENDAR_PERMISSION","CALENDAR_TARGET_UNAVAILABLE","CALENDAR_MARKER_CONFLICT","CALENDAR_CLEANUP_PENDING","CALENDAR_REMINDERS_UNSUPPORTED")->error.message!!
  else->"CALENDAR_IO"
 }
}

class TaskCalendarWorker(context:Context,params:WorkerParameters):Worker(context,params){
 override fun doWork():Result=try{
  TaskCalendarSync.reconcile(applicationContext,inputData.getLong("generation",-1),inputData.getString("token")){isStopped}
  Result.success()
 }catch(_:MaintenanceBusy){if(runAttemptCount<3&&!isStopped)Result.retry()else Result.success()}
}
