package cn.anran.aiassistant.direct.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.platform.BirthdayCalendarChoice
import cn.anran.aiassistant.direct.platform.BirthdayCalendarSync
import cn.anran.aiassistant.direct.platform.TaskCalendarSync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map

private val taskAlerts=linkedMapOf(-1 to "不添加提醒",0 to "准时",15 to "提前 15 分钟",60 to "提前 1 小时",1440 to "提前 1 天")

private fun calendarProblem(problem:String)=when(problem){
    "CALENDAR_PERMISSION"->"听见没有日历权限。请授权后再同步或移除日程。"
    "CALENDAR_TARGET_UNAVAILABLE"->"原日历不可用或不允许写入，请核对日历账号。"
    "CALENDAR_REMINDERS_UNSUPPORTED"->"所选日历不支持当前提醒方式，请调整提醒后重试。"
    "CALENDAR_MARKER_CONFLICT"->"发现重复或无法确认来源的日程，请先在系统日历里核对。"
    else->"这次未完成，请核对日历和权限后重试。"
}

@Composable internal fun BirthdayCalendarSettings(generation:Long,taskCalendar:Boolean){
    val context=LocalContext.current
    val app=context.applicationContext
    val nav=LocalSettingsNav.current
    val scope=rememberCoroutineScope()
    var state by remember{mutableStateOf<BirthdayCalendarSync.View?>(null)}
    var choices by remember{mutableStateOf<List<BirthdayCalendarChoice>?>(null)}
    var selected by remember{mutableStateOf<BirthdayCalendarChoice?>(null)}
    var dialog by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    var permissionBlocked by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    var note by remember{mutableStateOf("")}
    var refresh by remember{mutableIntStateOf(0)}
    val updates by (if(taskCalendar)TaskCalendarSync.updates else BirthdayCalendarSync.updates).collectAsStateWithLifecycle()
    val reviews by TaskCalendarSync.reviews.collectAsStateWithLifecycle()
    val item=if(taskCalendar)"任务" else "生日"
    val close={if(!busy){dialog="";choices=null;selected=null}}
    val active=state?.active==true
    val paused=state?.paused==true
    val cleanup=state?.cleanupPending==true
    val permissionMissing=(active||cleanup||paused)&&!BirthdayCalendarSync.permitted(app)
    val consent=if(taskCalendar)"将双向同步任务标题和已确认的截止日。" else "将写入已设置提醒的人物姓名和换算后的生日日期。"
    val warning="所选日历账号可能把日程同步到其他设备。"
    fun perform(message:String="",operation:()->Unit){
        if(busy)return
        busy=true;error="";note=""
        scope.launch{
            try{
                withContext(Dispatchers.IO){operation()}
                note=message
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){error="操作未完成，请核对日历和权限后再试。"}
            finally{
                busy=false
                close()
                refresh++
            }
        }
    }
    fun requestSync(){
        perform("已请求检查，请稍后查看同步记录。"){
            if(taskCalendar)TaskCalendarSync.request(app,replaceRefresh=true)
            else BirthdayCalendarSync.request(app,replaceRefresh=true)
        }
    }
    fun loadChoices(){
        busy=true;error=""
        scope.launch{
            try{
                choices=withContext(Dispatchers.IO){BirthdayCalendarSync.choices(app)}
                selected=null
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){error="无法读取日历，请核对权限后重试。"}
            finally{busy=false}
        }
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){
        permissionBlocked=!BirthdayCalendarSync.permitted(context)
        if(!permissionBlocked){
            error=""
            when{
                paused->dialog="resume"
                active->requestSync()
                cleanup->refresh++
                else->loadChoices()
            }
        }
    }
    fun enable(){
        when{
            !BirthdayCalendarSync.permitted(app)->dialog="permission"
            paused->dialog="resume"
            else->loadChoices()
        }
    }
    LaunchedEffect(updates,refresh){
        try{
            state=withContext(Dispatchers.IO){
                if(taskCalendar)TaskCalendarSync.view(app) else BirthdayCalendarSync.view(app)
            }
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){state=null;error="暂时无法读取日历设置，点此重新读取。"}
    }
    LifecycleResumeEffect(Unit){
        if(BirthdayCalendarSync.permitted(app))permissionBlocked=false
        refresh++
        onPauseOrDispose{}
    }
    if(taskCalendar)SettingHero("为约定留好时间","仅同步已确认的任务","任务日历",JournalIcons["CalendarCheck"],warm=true,landscape=true)
    SettingsToggle("写入系统日历",when{
        state==null->if(error.isEmpty())"正在读取…" else "暂不可用"
        paused->"已暂停，保留原日程"
        cleanup->"已关闭，原日程待移除"
        else->""
    },active,JournalIcons["CalendarPlus"],!busy&&state!=null&&!cleanup){enabled->
        if(enabled)enable() else dialog=if(taskCalendar)"pause" else "remove"
    }
    if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(taskCalendar){
        val reminder=remember(updates,refresh){TaskCalendarSync.reminder(app)}
        val unfinished by remember(app,generation){
            LocalStore.get(app).business().tasks().map{tasks->tasks.count{it.generation==generation&&!it.deleted&&it.status!="DONE"}}
        }.collectAsStateWithLifecycle(initialValue=null)
        SettingRow("默认提醒",taskAlerts[reminder].orEmpty(),JournalIcons["Clock3"],enabled=!busy){dialog="default"}
        SettingRow("查看已确认任务",unfinished?.let{"$it 项未完成"}.orEmpty(),JournalIcons["ListChecks"]){nav.open("tasks")}
    }
    val view=state
    val outcome=when{
        cleanup->"待移除"
        paused->"已暂停"
        permissionMissing||view?.problem!=null->"待检查"
        !active->"暂无"
        taskCalendar&&reviews.isNotEmpty()->"${reviews.size} 项待核对"
        view?.count!=null->"已同步 ${view.count} 项"
        else->"等待同步"
    }
    if(taskCalendar||active||cleanup)SettingRow("日历同步记录",outcome,Icons.Outlined.History,enabled=!busy){dialog="log"}
    if(error.isNotBlank())SettingHint("日历设置未完成",error,Icons.Outlined.Info,true){error="";refresh++}
    if(note.isNotBlank())SettingNote(note)
    if(permissionMissing||permissionBlocked){
        SettingHint("需要日历权限",calendarProblem("CALENDAR_PERMISSION"),Icons.Outlined.CalendarMonth,true){dialog="permission"}
        SettingRow("打开系统应用设置"){
            val intent=Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}"))
            runCatching{context.startActivity(intent)}.onFailure{error="请在手机设置里找到听见，打开日历权限。"}
        }
    }else if(view?.problem!=null&&view.problem!="CALENDAR_PERMISSION"){
        SettingHint("请检查日历",calendarProblem(view.problem),Icons.Outlined.Info,true){dialog="log"}
    }
    if(cleanup||paused){
        SettingRow(if(cleanup)"重试移除日程" else "移除已写入的日程",icon=JournalIcons["CalendarDays"],enabled=!busy){dialog="remove"}
    }
    if(taskCalendar){
        SettingNote("仅双向同步标题和已确认的截止日。暂停后不再添加日程，已写入的日程可以单独移除。")
        if(reviews.isNotEmpty())SettingRow("核对日历冲突","${reviews.size} 项",JournalIcons["CalendarDays"]){nav.open("tasks")}
    }
    choices?.let{options->
        SyncDialog("选择${item}日历",close,"开启同步",{
            selected?.let{choice->perform{
                if(taskCalendar)TaskCalendarSync.enable(app,choice,generation) else BirthdayCalendarSync.enable(app,choice,generation)
            }}
        },!busy&&selected!=null){
            Text(consent+warning)
            if(options.isEmpty())Text("没有可写的日历，请先在系统日历中检查账号。")
            options.forEach{choice->RadioOption(choice.label,selected==choice,enabled=!busy){selected=choice}}
        }
    }
    when(dialog){
        "permission"->SyncDialog("允许访问系统日历",close,"继续",{
            close();permission.launch(BirthdayCalendarSync.permissions)
        }){
            Text(if(cleanup)"需要读取和写入权限，才能核对并移除听见以前写入的日程。" else "需要读取和写入权限，才能核对日程并处理变更。$consent$warning")
        }
        "default"->SyncOption("默认提醒",taskAlerts,TaskCalendarSync.reminder(app),close,
            "只影响新写入的日程，保留原有提醒。任务为全天日程，提前量从截止日零点算起。"){
            minutes->perform{TaskCalendarSync.setReminder(app,generation,minutes)}
        }
        "pause"->SyncDialog("暂停任务同步",close,"暂停并保留",{
            perform{TaskCalendarSync.setPaused(app,generation,true)}
        },!busy){
            Text("暂停后，日历和任务都保留，双方的更改不再同步。")
            SettingRow("关闭并移除日程",icon=JournalIcons["CalendarDays"],enabled=!busy){dialog="remove"}
        }
        "resume"->SyncDialog("继续同步到原日历",close,"继续同步",{
            perform{TaskCalendarSync.setPaused(app,generation,false)}
        },!busy){
            Text(view?.label.orEmpty())
            Text("恢复后，听见会核对暂停期间的变更。$consent$warning")
        }
        "remove"->SyncDialog("关闭同步并移除日程",close,"关闭并移除",{
            perform{
                if(taskCalendar)TaskCalendarSync.disableAndRemove(app,generation) else BirthdayCalendarSync.disableAndRemove(app,generation)
            }
        },!busy){
            Text("将移除听见写入所选日历的${item}日程。"+if(taskCalendar)"本机任务及修订记录会保留。" else "人物资料和应用内提醒会保留。")
        }
        "log"->SyncDialog("日历同步记录",close){
            Text(outcome)
            view?.label?.let{Text(it)}
            if(view!=null && view.checkedAt>0)Text("最近核对 "+syncTime(view.checkedAt))
            if(!active&&!paused&&!cleanup)SettingNote("选择日历并开启同步后，这里会显示最近的核对结果。")
            if(permissionMissing)SettingRow("授予日历权限"){dialog="permission"}
            else if(active)SettingRow("立即检查同步",icon=Icons.Outlined.Refresh,enabled=!busy){close();requestSync()}
            if(active||paused||cleanup)SettingRow("关闭并移除日程",icon=JournalIcons["CalendarDays"],enabled=!busy){dialog="remove"}
        }
    }
}
