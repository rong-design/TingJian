package cn.anran.aiassistant.direct.ui

import android.content.SharedPreferences
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.phonesync.*
import cn.anran.aiassistant.direct.platform.*
import cn.anran.aiassistant.direct.sheets.*
import kotlinx.coroutines.*
import java.time.*
import java.time.format.DateTimeFormatter

// The file list is a transient approval, never saved to the activity bundle or shared across generations.
internal class SyncDraft {
    var range by mutableIntStateOf(7)
    var from by mutableStateOf(LocalDate.now().minusDays(6).toString())
    var until by mutableStateOf(LocalDate.now().toString())
    var preview by mutableStateOf<SyncPreview?>(null)
    var query by mutableStateOf("")
    var queued by mutableStateOf(false)
}
internal val LocalSyncDraft = staticCompositionLocalOf<SyncDraft> { error("Missing settings owner") }

@Composable internal fun SyncDrafts(generation:Long,content:@Composable ()->Unit) {
    val draft=remember(generation){SyncDraft()}
    CompositionLocalProvider(LocalSyncDraft provides draft,content=content)
}

@Composable internal fun SyncPages(route:String,generation:Long,onHistory:(String)->Unit) {
    key(generation,route){
        when(route){
            "taskcalM" -> BirthdayCalendarSettings(generation,taskCalendar=true)
            "birthM","birthdayListM" -> BirthdayNotificationSettings(generation,route=="birthdayListM")
            "sheetsM","jobsM","libsM","librarySearchM" -> SheetsSettings(route,generation,onHistory)
            "syncM","sourceM","blockM","folderM","logsM","olderM","checkM" -> PhoneSyncSettings(route,generation,onHistory)
        }
    }
}

@Composable internal fun syncBrief(route:String):String {
    val app=LocalContext.current.applicationContext
    return when(route) {
        "syncM" -> {
            val prefs=remember(app){app.getSharedPreferences("settings",0)}
            val cfg=remember(syncChanges(prefs,"phone_sync_v1")){PhoneSync.config(app)}
            val cloud=remember(syncChanges(prefs,"cloud_storage"),syncChanges(prefs,"cloud_asr")){PhoneSync.cloud(app)}
            when {
                !cfg.enabled -> "已暂停"
                cfg.folders.isEmpty() -> "待选目录"
                !cloud -> "待授权"
                else -> "已开启"
            }
        }
        "libsM","librarySearchM" -> {
            val p=remember(app){SheetsLibrary.prefs(app)}
            val selected=remember(syncChanges(p)){SheetsLibrary.selected(app)}
            "${selected.size} 个已选".takeIf{selected.isNotEmpty()} ?: "未选择"
        }
        "sheetsM" -> {
            val p=remember(app){app.getSharedPreferences("sheets_private",0)}
            val revision=syncChanges(p)
            var brief by remember(app,revision){mutableStateOf("")}
            LaunchedEffect(app,revision){
                brief=withContext(Dispatchers.IO){
                    runCatching{
                        val grant=SheetsAccess(app).libraryGrant()
                        when{
                            grant==null -> "待配置"
                            grant.optBoolean("enabled") -> "上传已开启"
                            else -> "上传已关闭"
                        }
                    }.getOrDefault("待检查")
                }
            }
            brief
        }
        "birthM" -> {
            val p=remember(app){app.getSharedPreferences("settings",0)}
            when(remember(syncChanges(p,"birthday_notification_enabled")){BirthdayNotifications.status(app)}){
                BirthdayNotifications.Status.OFF -> "已关闭"
                BirthdayNotifications.Status.READY -> "已开启"
                else -> "待授权"
            }
        }
        "taskcalM" -> {
            val p=remember(app){app.getSharedPreferences("task_calendar_private",0)}
            val revision=syncChanges(p)
            var brief by remember(app,revision){mutableStateOf("")}
            LaunchedEffect(app,revision){
                brief=withContext(Dispatchers.IO){
                    runCatching{TaskCalendarSync.view(app).run{
                        when{
                            cleanupPending -> "待处理"
                            paused -> "已暂停"
                            !active -> "未同步"
                            problem!=null -> "待检查"
                            count==null -> "等待同步"
                            else -> "已同步"
                        }
                    }}.getOrDefault("待检查")
                }
            }
            brief
        }
        else -> ""
    }
}

@Composable internal fun syncChanges(prefs:SharedPreferences,field:String?=null):Int{
    var revision by remember(prefs,field){mutableIntStateOf(0)}
    DisposableEffect(prefs,field){
        val listener=SharedPreferences.OnSharedPreferenceChangeListener{_,changed->
            if(field==null||changed==null||changed==field)revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }
    return revision
}

internal fun syncTime(ms:Long):String {
    if(ms<=0L)return "暂无记录"
    val date=Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val pattern=when{
        date.toLocalDate()==LocalDate.now() -> "HH:mm"
        date.year==LocalDate.now().year -> "M 月 d 日 HH:mm"
        else -> "yyyy 年 M 月 d 日 HH:mm"
    }
    return date.format(DateTimeFormatter.ofPattern(pattern))
}

@Composable internal fun SyncDialog(
    title:String,close:()->Unit,confirm:String="",onConfirm:(()->Unit)?=null,enabled:Boolean=true,
    body:@Composable ()->Unit,
) {
    AlertDialog(onDismissRequest=close,title={Text(title)},text={FormBody{body()}},
        confirmButton={TextButton(enabled=enabled,onClick=onConfirm?:close){
            Text(if(onConfirm==null)"知道了" else confirm)
        }},dismissButton={if(onConfirm!=null)TextButton(onClick=close){Text("取消")}})
}

@Composable internal fun SyncOption(
    title:String,choices:Map<Int,String>,current:Int,close:()->Unit,detail:String="",select:(Int)->Unit,
) {
    SyncDialog(title,close){
        if(detail.isNotEmpty())SettingNote(detail)
        choices.forEach{(value,label)->RadioOption(label,value==current){close();select(value)}}
    }
}
