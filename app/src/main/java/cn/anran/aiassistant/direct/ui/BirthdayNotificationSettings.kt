package cn.anran.aiassistant.direct.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.BirthdayPolicy
import cn.anran.aiassistant.direct.identity.personChoiceLabel
import cn.anran.aiassistant.direct.platform.BirthdayNotifications
import cn.anran.aiassistant.direct.platform.BirthdayNotifications.Status
import cn.anran.aiassistant.direct.platform.ChineseBirthdayCalendar
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit

private data class UpcomingBirthday(val personId:String,val label:String,val date:LocalDate){
    val day:String get()="${date.monthValue} 月 ${date.dayOfMonth} 日"
}
private val birthdayHours=linkedMapOf(-1 to "随系统安排",9 to "上午 9:00",12 to "中午 12:00",18 to "晚上 6:00")
private val birthdayAdvance=linkedMapOf(0 to "当天",1 to "提前 1 天",3 to "提前 3 天",7 to "提前 7 天")

@Composable internal fun BirthdayNotificationSettings(generation:Long,listOnly:Boolean){
    val context=LocalContext.current
    val app=context.applicationContext
    val nav=LocalSettingsNav.current
    val scope=rememberCoroutineScope()
    val today by produceState(LocalDate.now()){
        while(isActive){delay(60_000);value=LocalDate.now()}
    }
    var retry by remember{mutableIntStateOf(0)}
    val upcoming by remember(app,generation,today,retry){
        val store=LocalStore.get(app)
        combine(store.voices().people(),store.personBirthdays().active(),store.personDetails().activeLegacyBirthdays()){people,current,legacy->
            val active=people.filter{!it.deleted&&it.mergedInto==null}
            val namesakes=active.groupBy{it.name}
            val byId=active.associateBy{it.id}
            val birthdays=current+legacy.mapNotNull{BirthdayPolicy.legacy(it.personId,it.birthDate)}
            val list=birthdays.distinctBy{it.personId}.mapNotNull{row->
                val person=byId[row.personId]?:return@mapNotNull null
                val date=BirthdayPolicy.upcoming(row,today,ChineseBirthdayCalendar::exactDate)?:return@mapNotNull null
                UpcomingBirthday(person.id,personChoiceLabel(person,namesakes[person.name].orEmpty()),date)
            }.sortedBy{it.date}
            Result.success(list)
        }.catch{emit(Result.failure(it))}.flowOn(Dispatchers.Default)
    }.collectAsStateWithLifecycle(initialValue=null)
    val entries=upcoming?.getOrNull()
    val first=entries?.firstOrNull()
    val failed=upcoming?.isFailure==true
    if(failed)SettingHint("无法读取近期生日","点此重新读取",Icons.Outlined.Refresh,true){retry++}
    if(listOnly){
        when{
            entries==null&&!failed->SettingNote("正在读取生日…")
            entries.isNullOrEmpty()&&!failed->SettingHint("未来一年暂无生日","在人物资料中添加生日，就能在这里看到。",Icons.Outlined.Cake){nav.people()}
            entries!=null->{
                var limit by remember{mutableIntStateOf(50)}
                entries.take(limit).groupBy{it.date.withDayOfMonth(1)}.forEach{(month,people)->
                    SettingGroup(if(month.year==today.year)"${month.monthValue} 月" else "${month.year} 年 ${month.monthValue} 月"){
                        people.forEach{person->SettingRow(person.label,person.day,Icons.Outlined.Cake){nav.person(person.personId)}}
                    }
                }
                if(entries.size>limit)SettingRow("查看更多"){limit+=50}
            }
        }
        return
    }
    val days=first?.let{ChronoUnit.DAYS.between(today,it.date)}
    SettingHero(
        when{
            first!=null->"${first.label} · ${first.day}"
            entries!=null->"未来一年暂无生日"
            failed->"生日暂时不可用"
            else->"正在读取生日…"
        },when(days){
            null->"根据人物资料中的生日提醒"
            0L->"就是今天"
            else->"还有 $days 天"
        },"下一个生日",Icons.Outlined.Cake,warm=true,landscape=true){nav.open("birthdayListM")}
    var status by remember{mutableStateOf(BirthdayNotifications.status(app))}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    var dialog by remember{mutableStateOf("")}
    val close={dialog=""}
    val prefs=remember(app){app.getSharedPreferences("settings",0)}
    val hour=remember(syncChanges(prefs,"birthday_notification_hour")){BirthdayNotifications.hour(app)}
    val daysAhead=remember(syncChanges(prefs,"birthday_new_advance")){BirthdayNotifications.advance(app)}
    fun refreshPermission(){
        val previous=status
        status=BirthdayNotifications.status(app)
        if(previous!=Status.READY&&status==Status.READY)scope.launch(Dispatchers.IO){BirthdayNotifications.schedule(app)}
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){refreshPermission()}
    LifecycleResumeEffect(Unit){
        refreshPermission()
        onPauseOrDispose{}
    }
    fun update(request:Boolean=false,block:()->Unit){
        busy=true;error=""
        scope.launch{
            try{
                withContext(Dispatchers.IO){block()}
                status=BirthdayNotifications.status(app)
                if(request&&Build.VERSION.SDK_INT>=33&&status==Status.PERMISSION_NEEDED)
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){error="未能完成设置，请重新打开生日提醒再试。";status=BirthdayNotifications.status(app)}
            finally{busy=false}
        }
    }
    SettingsToggle("生日时提醒我","",status!=Status.OFF,Icons.Outlined.Notifications,!busy){enabled->
        update(request=enabled){BirthdayNotifications.setEnabled(app,enabled,generation)}
    }
    if(status!=Status.READY&&status!=Status.OFF){
        val channel=status==Status.CHANNEL_BLOCKED
        SettingHint("需要通知权限",if(channel)"点此打开生日提醒通知。" else "请允许听见发送通知。仍可在人物页查看提醒。",
            Icons.Outlined.NotificationsOff,true){
            val intent=Intent(if(channel)Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName)
            if(channel)intent.putExtra(Settings.EXTRA_CHANNEL_ID,BirthdayNotifications.CHANNEL)
            runCatching{context.startActivity(intent)}.onFailure{error="请在手机设置中找到听见，打开通知权限。"}
        }
    }
    SettingRow("提前多久",birthdayAdvance[daysAhead].orEmpty(),JournalIcons["Clock3"],enabled=!busy){dialog="advance"}
    SettingRow("提醒时间",birthdayHours[hour].orEmpty(),JournalIcons["AlarmClock"],enabled=!busy){dialog="hour"}
    if(error.isNotEmpty())SettingNote(error)
    BirthdayCalendarSettings(generation,taskCalendar=false)
    SettingRow("近期生日",entries?.let{"${it.size} 人"}.orEmpty(),JournalIcons["UsersRound"]){nav.open("birthdayListM")}
    SettingNote("提前天数用于新添加的生日。已有生日保留各自设置，点进人物资料即可调整。")
    SettingNote("同一天的提醒会合并为一条静默通知，不显示姓名和日期。通知由系统安排，可能延迟。日历提醒由所选日历管理。")
    when(dialog){
        "advance"->SyncOption("提前提醒",birthdayAdvance,daysAhead,close,
            "仅设置新添加生日的默认提前量。当天提醒仍会保留，可以在人物资料中单独调整。"){
            value->update{BirthdayNotifications.setDefaults(app,generation,advance=value)}
        }
        "hour"->SyncOption("提醒时间",birthdayHours,hour,close,
            "选择时间后，听见会从每天这个时间起提醒。系统可能延迟送达，已发出的提醒当天不会重复。"){
            value->update{BirthdayNotifications.setDefaults(app,generation,hour=value)}
        }
    }
}
