package cn.anran.aiassistant.direct.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.MainActivity
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.BirthdayNotificationPolicy
import cn.anran.aiassistant.direct.domain.BirthdayPolicy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.time.Duration
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

object BirthdayNotifications {
 enum class Status { OFF, PERMISSION_NEEDED, APP_BLOCKED, CHANNEL_BLOCKED, READY }
 const val OPEN_ACTION="cn.anran.aiassistant.direct.OPEN_BIRTHDAYS"
 const val CHANNEL="birthdays"
 private const val ID=4217
 private const val ENABLED="birthday_notification_enabled"
 private const val SENT_DAYS="birthday_notification_days"
 private const val PERIODIC="direct-birthday-notices"
 private const val REFRESH="direct-birthday-notices-refresh"
 private const val TIMED="direct-birthday-notices-timed"
 private const val HOUR="birthday_notification_hour"
 private const val ADVANCE="birthday_new_advance"
 private val lock=Any()

 private fun settings(context:Context)=context.getSharedPreferences("settings",0)
 private fun manager(context:Context)=context.getSystemService(NotificationManager::class.java)

 private fun availability(context:Context):Status=when{
  Build.VERSION.SDK_INT>=33&&ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED->Status.PERMISSION_NEEDED
  !manager(context).areNotificationsEnabled()->Status.APP_BLOCKED
  manager(context).getNotificationChannel(CHANNEL)?.importance==NotificationManager.IMPORTANCE_NONE->Status.CHANNEL_BLOCKED
  else->Status.READY
 }

 fun status(context:Context)=if(settings(context).getBoolean(ENABLED,false))availability(context) else Status.OFF

 fun hour(context:Context)=settings(context).getInt(HOUR,-1).takeIf{it in BirthdayNotificationPolicy.alertHours}?:-1
 fun advance(context:Context)=settings(context).getInt(ADVANCE,1).takeIf{it in BirthdayNotificationPolicy.advanceDays}?:1
 fun setDefaults(context:Context,generation:Long,hour:Int?=null,advance:Int?=null)=OperationGate.shared{
  synchronized(lock){
   val p=settings(context)
   check(generation==p.getLong("generation",0))
   require((hour==null)!=(advance==null))
   if(hour!=null){
    require(hour in BirthdayNotificationPolicy.alertHours)
    check(p.edit().putInt(HOUR,hour).commit())
    if(p.getBoolean(ENABLED,false))scheduleHeld(context,true)
   }else{
    val days=requireNotNull(advance)
    require(days in BirthdayNotificationPolicy.advanceDays)
    check(p.edit().putInt(ADVANCE,days).commit())
   }
  }
 }

 fun setEnabled(context:Context,enabled:Boolean,generation:Long)=OperationGate.shared{
  synchronized(lock){
   val prefs=settings(context)
   check(prefs.getLong("generation",0)==generation){"数据空间已变化，请重新打开设置"}
   check(prefs.edit().putBoolean(ENABLED,enabled).commit())
   if(enabled)scheduleHeld(context,true)else cancelHeld(context)
  }
 }

 fun schedule(context:Context,replaceRefresh:Boolean=false){
  if(OperationGate.busy||!settings(context).getBoolean(ENABLED,false))return
  runCatching{OperationGate.shared{synchronized(lock){scheduleHeld(context,replaceRefresh)}}}
 }

 private fun scheduleHeld(context:Context,replaceRefresh:Boolean){
  if(status(context)!=Status.READY)return
  val input=workDataOf("generation" to settings(context).getLong("generation",0))
  val work=WorkManager.getInstance(context)
  val periodic=PeriodicWorkRequestBuilder<BirthdayNotificationWorker>(4,TimeUnit.HOURS).setInputData(input).build()
  work.enqueueUniquePeriodicWork(PERIODIC,ExistingPeriodicWorkPolicy.KEEP,periodic)
  // Keep the existing four-hour sweep after clock changes or delayed work.
  // Both workers pass through the same local-hour, generation and sent-day checks.
  val delay=BirthdayNotificationPolicy.nextDelay(ZonedDateTime.now(),hour(context))
  if(delay==null)work.cancelUniqueWork(TIMED) else{
   val timed=PeriodicWorkRequestBuilder<BirthdayNotificationWorker>(24,TimeUnit.HOURS).setInputData(input)
    .setInitialDelay(delay,TimeUnit.MILLISECONDS).build()
   work.enqueueUniquePeriodicWork(TIMED,if(replaceRefresh)ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,timed)
  }
  val refresh=OneTimeWorkRequestBuilder<BirthdayNotificationWorker>().setInputData(input).build()
  work.enqueueUniqueWork(REFRESH,if(replaceRefresh)ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,refresh)
 }

 fun removeSettings(editor:SharedPreferences.Editor){editor.remove(ENABLED).remove(SENT_DAYS).remove(HOUR).remove(ADVANCE)}

 fun cancelForMaintenance(context:Context){
  check(OperationGate.owner)
  synchronized(lock){cancelHeld(context)}
 }

 private fun cancelHeld(context:Context){
  runCatching{manager(context).cancel(ID)}
  runCatching{
   val work=WorkManager.getInstance(context)
   work.cancelUniqueWork(REFRESH)
   work.cancelUniqueWork(PERIODIC)
   work.cancelUniqueWork(TIMED)
  }
 }

 @SuppressLint("MissingPermission") // Checked again just before reserving and posting this day's notice.
 internal fun checkDue(context:Context,generation:Long,stopped:()->Boolean)=OperationGate.shared{
  synchronized(lock){
   val prefs=settings(context)
   if(stopped()||prefs.getLong("generation",0)!=generation)return@synchronized
   val notifications=manager(context)
   if(status(context)!=Status.READY){notifications.cancel(ID);return@synchronized}
   val store=LocalStore.get(context)
   store.runInTransaction{
    val now=ZonedDateTime.now()
    if(!BirthdayNotificationPolicy.reached(hour(context),now))return@runInTransaction
    val today=now.toLocalDate()
    val active=store.personBirthdays().activeRows()+store.personDetails().activeLegacyBirthdayRows().mapNotNull{
     BirthdayPolicy.legacy(it.personId,it.birthDate)
    }
    val due=active.any{BirthdayPolicy.matchingDates(it,today,ChineseBirthdayCalendar::exactDate).isNotEmpty()}
    if(stopped()||ZonedDateTime.now().toLocalDate()!=today)return@runInTransaction
    val previous=prefs.getString(SENT_DAYS,null)
    val days=BirthdayNotificationPolicy.decode(previous)
    val day=today.toEpochDay()
    val ready=status(context)==Status.READY
    when(BirthdayNotificationPolicy.decision(prefs.getLong("generation",0)==generation,prefs.getBoolean(ENABLED,false),ready,due,day,days)){
     BirthdayNotificationPolicy.Decision.IGNORE,BirthdayNotificationPolicy.Decision.KEEP->Unit
     BirthdayNotificationPolicy.Decision.DISMISS->notifications.cancel(ID)
     BirthdayNotificationPolicy.Decision.POST->{
      notifications.createNotificationChannel(NotificationChannel(CHANNEL,"生日提醒",NotificationManager.IMPORTANCE_LOW))
      if(status(context)!=Status.READY||stopped())return@runInTransaction
      val open=Intent(context,MainActivity::class.java).setAction(OPEN_ACTION)
       .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      val pending=PendingIntent.getActivity(context,ID,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
      val timeout=Duration.between(now,today.plusDays(1).atStartOfDay(now.zone)).toMillis().coerceAtLeast(1)
      val notification=Notification.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_tingjian_notification)
       .setContentTitle("生日提醒").setContentText("今天有生日提醒，打开人物查看")
       .setContentIntent(pending).setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
       .setOnlyAlertOnce(true).setTimeoutAfter(timeout).build()
      check(prefs.edit().putString(SENT_DAYS,BirthdayNotificationPolicy.record(days,day)).commit())
      try{notifications.notify(ID,notification)}catch(error:RuntimeException){
       prefs.edit().putString(SENT_DAYS,previous).commit()
       throw error
      }
     }
    }
   }
  }
 }
}

class BirthdayNotificationWorker(context:Context,params:WorkerParameters):Worker(context,params){
 override fun doWork():Result=try{
  BirthdayNotifications.checkDue(applicationContext,inputData.getLong("generation",-1)){isStopped}
  Result.success()
 }catch(_:Exception){if(runAttemptCount<3&&!isStopped)Result.retry()else Result.success()}
}
