package cn.anran.aiassistant.direct.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.anran.aiassistant.direct.maintenance.OperationGate
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.SessionLocation
import cn.anran.aiassistant.direct.capture.SystemPlaces
import cn.anran.aiassistant.direct.domain.PlaceNames
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.SessionInfo
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.*
import java.time.format.DateTimeFormatter


private data class PlaceEntry(val cell:String,val name:String,val source:String?=null)

private fun readPlaceAliases(prefs:android.content.SharedPreferences,generation:Long):List<PlaceEntry> {
    val prefix="place:$generation:"
    if(prefs.getLong("generation",0)!=generation)return emptyList()
    return prefs.all.mapNotNull{(key,name)->
        if(!key.startsWith(prefix)||name !is String||name.isBlank())return@mapNotNull null
        val cell=key.removePrefix(prefix)
        if(PlaceNames.coordinates(cell)!=null)PlaceEntry(cell,name) else null
    }.sortedWith(compareBy<PlaceEntry>{it.name}.thenBy{it.cell})
}

@Composable internal fun SessionLocationSettings(standalone:Boolean=false){
    val app=LocalContext.current.applicationContext
    val prefs=conversationPreferences("record_place","place:")
    val generation=prefs.getLong("generation",0)
    if(standalone)SettingHero("记得在哪里聊过","只记录新对话的位置","位置记录",JournalIcons["MapPin"],warm=true,landscape=true)
    RecordLocationSwitch(explainBeforeEnabling=false)
    val automatic=conversationPreferences(SystemPlaces.AUTOMATIC).getBoolean(SystemPlaces.AUTOMATIC,true)
    SettingsToggle("系统识别地名",if(SessionLocation.wanted(app))"" else "记录位置后生效",
        automatic,Icons.Outlined.Map){ on->
        if(!OperationGate.busy&&prefs.getLong("generation",0)==generation){
            prefs.edit().putBoolean(SystemPlaces.AUTOMATIC,on).apply()
            SystemPlaces.invalidate()
        }
    }
    if(standalone){
        val nav=LocalSettingsNav.current
        val aliases=readPlaceAliases(prefs,generation)
        SettingRow("常用地点",if(aliases.isEmpty())"未添加" else "${aliases.size} 处",Icons.Outlined.BookmarkBorder){nav.open("mapsM")}
    }else{
        var showPlaces by remember{mutableStateOf(false)}
        SettingRow("常用地点",if(showPlaces)"收起" else "管理",Icons.Outlined.BookmarkBorder){showPlaces=!showPlaces}
        if(showPlaces)SavedPlaces(generation)
    }
    SettingNote("对话开始时短暂定位，优先使用你记住的地名。系统地名服务可能联网解析大致坐标。也可以在对话信息中手动标注。导入文件不会添加当前位置。")
}

@Composable internal fun RecordLocationSwitch(explainBeforeEnabling:Boolean=true){
    val context=LocalContext.current
    val prefs=conversationPreferences("record_place")
    val g=prefs.getLong("generation",0)
    var requested by rememberSaveable{mutableStateOf<Long?>(null)}
    var confirm by remember(g){mutableStateOf(false)}
    var denied by remember(g){mutableStateOf(false)}
    var error by remember(g){mutableStateOf(false)}
    var permission by remember(g){mutableStateOf(SessionLocation.allowed(context))}
    LifecycleResumeEffect(context,g){
        permission=SessionLocation.allowed(context)
        if(permission)denied=false
        onPauseOrDispose{}
    }
    fun change(value:Boolean){
        error=OperationGate.busy||prefs.getLong("generation",0)!=g
        if(error)return
        prefs.edit().putBoolean("record_place",value).apply()
        if(!value)SystemPlaces.invalidate()
    }
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){
        val current=requested
        requested=null
        if(current==g){
            permission=SessionLocation.allowed(context)
            denied=!permission
            change(permission)
        }
    }
    val enabled=prefs.getBoolean("record_place",false)
    fun enable(){
        permission=SessionLocation.allowed(context)
        if(!permission){
            requested=g
            request.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,Manifest.permission.ACCESS_FINE_LOCATION))
        }else{denied=false;change(true)}
    }
    SettingsToggle("记录对话位置","",enabled&&permission,JournalIcons["MapPin"],
        enabled=requested==null){value->
        when{
            !value->{denied=false;change(false)}
            explainBeforeEnabling->confirm=true
            else->enable()
        }
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("记录新对话的位置？")},
        text={DialogText("新对话开始时短暂定位，导入文件和待机时不定位。系统地名服务可能联网解析大致坐标，可在更多设置里关闭。")},
        confirmButton={TextButton(onClick={confirm=false;enable()}){Text("开启")}},
        dismissButton={TextButton(onClick={confirm=false}){Text("取消")}})
    if(denied||enabled&&!permission)SettingHint("未获得位置权限","点这里前往系统设置。录音和转写可以继续使用。",Icons.Outlined.LocationOff,warm=true){
        error=runCatching{context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}")))}.isFailure
    }
    if(error)SettingNote("设置未完成，请稍后重新打开此页。")
}

private fun existingPlaces(db:LocalStore):List<PlaceEntry> {
    // Only names from previously recorded locations. Opening the picker must never start location or a geocoder.
    val sql="""SELECT m.id,m.value FROM local_meta m JOIN recordings r
        ON m.id='session-info:'||COALESCE(NULLIF(r.logicalId,''),r.id)
        WHERE r.endedAt IS NOT NULL AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND instr(m.value,'"cell"')>0
        GROUP BY m.id ORDER BY MIN(r.startedAt) DESC LIMIT 60"""
    return db.openHelper.readableDatabase.query(sql).use{cursor->
        buildList {
            while(cursor.moveToNext()){
                val row=runCatching{JSONObject(cursor.getString(1))}.getOrNull()?:continue
                if(row.optString("source") !in setOf("MANUAL","AUTO"))continue
                val cell=row.optString("cell")
                if(PlaceNames.coordinates(cell)!=null)add(PlaceEntry(cell,row.optString("place").ifBlank{cell},cursor.getString(0)))
            }
        }.distinctBy{it.cell}
    }
}

@Composable internal fun SavedPlaces(generation:Long){
    val app=LocalContext.current.applicationContext
    val prefs=conversationPreferences("place:")
    val aliases=readPlaceAliases(prefs,generation)
    val writes=rememberProjectWrites("places-$generation")
    var editing by remember(generation){mutableStateOf<PlaceEntry?>(null)}
    var choose by remember(generation){mutableStateOf(false)}
    var forget by remember(generation){mutableStateOf<List<PlaceEntry>?>(null)}
    var notice by remember(generation){mutableStateOf("")}
    fun save(entries:List<PlaceEntry>,label:String?=null){
        writes.save({
            OperationGate.shared{
                check(prefs.getLong("generation",0)==generation)
                val edit=prefs.edit()
                for(entry in entries){
                    val key="place:$generation:${entry.cell}"
                    if(entry.source==null)check(prefs.getString(key,null)==entry.name)
                    else{
                        val raw=checkNotNull(LocalStore.get(app).maintenance().value(entry.source))
                        check(!prefs.contains(key)&&JSONObject(raw).optString("cell")==entry.cell)
                    }
                    if(label==null)edit.remove(key) else edit.putString(key,label.trim())
                }
                check(edit.commit())
                SystemPlaces.invalidate()
            }
        }){
            notice=if(label==null)"已忘记地点。已有对话的位置保持不变。" else "已保存，新对话会优先使用这个名称。"
            editing=null;forget=null
        }
    }
    SettingGroup("我的标注"){
        if(aliases.isEmpty())SettingNote("还没有常用地点。可以从已有对话的位置中添加。")
        aliases.forEach{entry->
            SettingRow(entry.name,"编辑",Icons.Outlined.Place,detail=if(aliases.count{it.name==entry.name}>1)entry.cell else "",enabled=!writes.busy){editing=entry}
        }
        SettingRow("添加地点",icon=Icons.Outlined.Add,enabled=!writes.busy){choose=true}
        if(aliases.isNotEmpty())SettingRow("忘记全部地点",icon=Icons.Outlined.DeleteOutline,enabled=!writes.busy){forget=aliases}
    }
    if(writes.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(writes.error)SettingNote("这次未能保存，请核对当前地点后重试。")
    else if(notice.isNotBlank())SettingNote(notice)
    if(choose)WorkbenchBottomPanel("从已记录的位置添加",onClose={choose=false}){
        var attempt by remember{mutableIntStateOf(0)}
        var result by remember(generation,attempt){mutableStateOf<Result<List<PlaceEntry>>?>(null)}
        LaunchedEffect(generation,attempt){
            result=withContext(Dispatchers.IO){runCatching{OperationGate.shared{
                check(generation==prefs.getLong("generation",0))
                existingPlaces(LocalStore.get(app)).also{check(generation==prefs.getLong("generation",0))}
            }}}
        }
        val candidates=result?.getOrNull()?.filter{entry->aliases.none{it.cell==entry.cell}}.orEmpty()
        when{
            result==null->SettingNote("正在查找已记录的位置…")
            result?.isFailure==true->SettingHint("暂时无法读取地点","点这里重试",warm=true){attempt++}
            candidates.isEmpty()->SettingNote("最近没有可添加的位置。也可以在历史的对话信息中标注地点并勾选记住名称。")
            else->{
                SettingNote("从最近 60 场记录过位置的对话中选择。不会获取当前位置。")
                candidates.forEach{entry->SettingRow(entry.name,icon=Icons.Outlined.Place,
                    detail=entry.cell.takeUnless{it==entry.name}.orEmpty()){choose=false;editing=entry}}
            }
        }
    }
    editing?.let{entry->
        var draft by remember(entry){mutableStateOf(entry.name.takeUnless{it==entry.cell}.orEmpty())}
        AlertDialog(onDismissRequest={if(!writes.busy)editing=null},title={Text(if(entry.source==null)"编辑地点" else "添加地点")},text={
            FormBody {
                SettingNote("大致坐标 · ${entry.cell}")
                OutlinedTextField(draft,{draft=it.take(48)},Modifier.fillMaxWidth(),label={Text("地点名称")},enabled=!writes.busy,singleLine=true)
                if(entry.source==null)TextButton(enabled=!writes.busy,onClick={editing=null;forget=listOf(entry)}){Text("忘记此地点")}
                if(writes.error)Text("地点可能已更新，请关闭后重新选择。",color=MaterialTheme.colorScheme.error)
            }
        },confirmButton={TextButton(enabled=!writes.busy&&draft.isNotBlank()&&draft.trim()!=entry.cell,onClick={save(listOf(entry),draft)}){Text("保存")}},
            dismissButton={TextButton(enabled=!writes.busy,onClick={editing=null}){Text("取消")}})
    }
    forget?.let{entries->
        AlertDialog(onDismissRequest={if(!writes.busy)forget=null},title={Text("忘记选中的 ${entries.size} 处地点？")},
            text={DialogText(if(writes.error)"无法移除，请返回列表重新核对。" else "以后不再自动填入这些名称，已有对话的位置保持不变。")},
            confirmButton={TextButton(enabled=!writes.busy,onClick={save(entries)}){Text("忘记")}},
            dismissButton={TextButton(enabled=!writes.busy,onClick={forget=null}){Text("取消")}})
    }
}

@Composable internal fun EditSessionDialog(logical:String,generation:Long,onDismiss:()->Unit){
 val context=LocalContext.current
 val app=context.applicationContext
 val scope=rememberCoroutineScope()
 var draft by remember(logical,generation){mutableStateOf<SessionInfo.Draft?>(null)}
 var error by remember{mutableStateOf("")}
 var busy by remember{mutableStateOf(false)}
 val zone=remember{ZoneId.systemDefault()}
 var time by remember{mutableStateOf(ZonedDateTime.now(zone))}
 var label by remember{mutableStateOf("")}
 var savePlace by remember{mutableStateOf(false)}
 var cell by remember{mutableStateOf("")}
 var looking by remember{mutableStateOf(false)}
 var suggestion by remember{mutableStateOf("")}
 var notice by remember{mutableStateOf("")}
 LaunchedEffect(logical,generation){
  runCatching{
   val loaded=withContext(Dispatchers.IO){SessionInfo.read(LocalStore.get(app),logical)}
   check(loaded.rows.isNotEmpty()&&loaded.rows.all{it.endedAt!=null})
   time=Instant.ofEpochMilli(loaded.rows.first().startedAt).atZone(zone)
   label=SessionInfo.place(loaded.raw)
   cell=loaded.raw?.let{JSONObject(it)}?.takeIf{
    it.optString("source") in setOf("AUTO","MANUAL")
   }?.optString("cell")?.takeIf{PlaceNames.coordinates(it)!=null}.orEmpty()
   draft=loaded
  }.onFailure{error="请在对话结束后再编辑。"}
 }
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text("对话时间与位置")},text={
  Column(Modifier.verticalScroll(rememberScrollState())){
   if(draft!=null){
    Text("开始时间",style=MaterialTheme.typography.labelMedium)
    Row{
     TextButton(onClick={DatePickerDialog(context,{_,y,m,d->time=time.with(LocalDate.of(y,m+1,d))},time.year,time.monthValue-1,time.dayOfMonth).show()}){Text(time.format(DateTimeFormatter.ofPattern("yyyy年M月d日")))}
     TextButton(onClick={TimePickerDialog(context,{_,h,m->time=time.withHour(h).withMinute(m).withSecond(0).withNano(0)},time.hour,time.minute,true).show()}){Text(time.format(DateTimeFormatter.ofPattern("HH:mm")))}
    }
    Text("原音、对话时长和逐句时间轴保持不变。",style=MaterialTheme.typography.bodySmall)
    OutlinedTextField(label={Text("简略位置")},value=label,onValueChange={
     label=it.take(48);if(label.isBlank())savePlace=false
    },enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth(),placeholder={Text("例如 公司、客户工厂")})
    if(cell.isNotEmpty()){
     if(label.isNotBlank() && label.trim()!=cell)Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
      Checkbox(savePlace,{savePlace=it},enabled=!busy);Text("以后在这里使用此名称")
     }
     if(label.isBlank())Text("保存后会清除此会话的位置和坐标。",style=MaterialTheme.typography.bodySmall)
     if(suggestion.isEmpty()){
      TextButton(enabled=!busy&&!looking,onClick={
       looking=true;notice=""
       scope.launch{
        try{
         val found=withContext(Dispatchers.IO){
          SystemPlaces.lookup(app,generation,cell,manual=true){
           val raw=LocalStore.get(app).maintenance().value(SessionInfo.key(logical))
           raw!=null && JSONObject(raw).optString("cell")==cell
          }
         }
         if(found==null)notice="系统未返回地名，可直接填写。"
         else if(found==label)notice="与当前名称一致。"
         else suggestion=found
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){notice="系统暂时不可用，可直接填写。"}
        finally{looking=false}
       }
      }){Text(if(looking)"正在查询地名…" else "用已记录的坐标查询地名")}
      Text("系统可能联网查询，不会获取当前位置。",style=MaterialTheme.typography.bodySmall)
     }else{
      Text("系统建议 · "+suggestion)
      TextButton(enabled=!busy,onClick={label=suggestion;suggestion="";savePlace=false}){Text("使用这个地名")}
     }
     if(notice.isNotBlank())Text(notice,style=MaterialTheme.typography.bodySmall)
    }
   }
   if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  }
 },confirmButton={
  TextButton(enabled=draft!=null&&!busy,onClick={
   val old=draft?:return@TextButton
   busy=true
   scope.launch{
    runCatching{withContext(Dispatchers.IO){SessionInfo.save(app,generation,logical,old,time.toInstant().toEpochMilli(),label,savePlace && label.trim()!=cell)}}
     .onSuccess{onDismiss()}.onFailure{error="对话已变化或暂时无法保存，请重新打开。"}
    busy=false
   }
  }){Text("保存")}
 },dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}
