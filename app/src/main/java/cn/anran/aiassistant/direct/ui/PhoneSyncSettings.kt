package cn.anran.aiassistant.direct.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.personChoiceLabel
import cn.anran.aiassistant.direct.phonesync.*
import kotlinx.coroutines.*

private val folderTypes=mapOf("MIXED" to "电话和应用通话混合目录")+callSources
private val SyncConfig.exclusions get()=blockedIds.size+blockedNumbers.size+blockedNames.size

@Composable internal fun PhoneSyncSettings(route:String,generation:Long,onOpen:(String)->Unit) {
    val context=LocalContext.current
    val app=context.applicationContext
    val scope=rememberCoroutineScope()
    val nav=LocalSettingsNav.current
    val draft=LocalSyncDraft.current
    val prefs=remember(app){app.getSharedPreferences("settings",0)}
    val revision=syncChanges(prefs,"phone_sync_v1")
    val cfg=remember(generation,revision){PhoneSync.config(app)}
    val cloud=remember(syncChanges(prefs,"cloud_storage"),syncChanges(prefs,"cloud_asr")){PhoneSync.cloud(app)}
    var status by remember{mutableStateOf<SyncStatus?>(null)}
    var readError by remember{mutableStateOf(false)}
    var dialog by remember{mutableStateOf("")}
    var kind by rememberSaveable{mutableStateOf("MIXED")}
    var originalId by rememberSaveable{mutableStateOf<String?>(null)}
    var selected by remember{mutableStateOf<SyncFolder?>(null)}
    var busy by remember{mutableStateOf(false)}
    var note by remember{mutableStateOf("")}
    var refresh by remember{mutableIntStateOf(0)}
    fun hasContacts()=app.checkSelfPermission(Manifest.permission.READ_CONTACTS)==PackageManager.PERMISSION_GRANTED
    var contactPermission by remember{mutableStateOf(hasContacts())}
    val close={dialog=""}
    fun update(block:()->SyncConfig){
        if(busy)return
        busy=true
        note=""
        scope.launch{
            try{
                withContext(Dispatchers.IO){
                    check(cfg.generation==generation)
                    block()
                    PhoneScan.refresh(app)
                }
                refresh++
            }catch(c:CancellationException){throw c}
            catch(_:Exception){note=if(route=="folderM")"目录没有保存。请核对文件夹用途和读取权限，再试一次。" else "设置没有保存，请重新打开这一页再试。"}
            finally{busy=false}
        }
    }
    fun save(next:SyncConfig){update{PhoneSync.save(app,next)}}
    val directory=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){result->
        val uri=result.data?.data
        if(result.resultCode==Activity.RESULT_OK && uri!=null){
            if(originalId!=null && cfg.folders.none{it.id==originalId && it.uri==uri.toString()})
                note="这不是原来的目录。要使用新目录，请选择「添加录音目录」。"
            else update{PhoneFolders.connect(app,cfg,uri,kind)}
        }
        originalId=null
    }
    val contacts=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){ok->
        contactPermission=ok && hasContacts()
        if(contactPermission)save(cfg.copy(contacts=true)) else note="没有通讯录权限。仍可根据听见人物和录音名称筛选，无法核对的号码需要你确认。"
    }
    fun pick(value:String,folder:SyncFolder?=null){
        kind=value
        originalId=folder?.id
        close()
        runCatching{directory.launch(PhoneFolders.picker(value))}.onFailure{note="无法选择文件夹，请确认系统的文件管理器可用。"}
    }
    LifecycleResumeEffect(Unit){
        contactPermission=hasContacts()
        refresh++
        onPauseOrDispose{}
    }
    if(route in setOf("syncM","folderM","logsM")){
        LaunchedEffect(cfg,refresh){
            while(isActive){
                try{
                    val current=PhoneScan.status(app)
                    if(PhoneSync.config(app)==cfg){status=current;readError=false}
                }catch(c:CancellationException){throw c}
                catch(_:Exception){readError=true}
                delay(if(route=="logsM")6000L else 20000L)
            }
        }
    }
    if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(note.isNotBlank())SettingHint(note,onClick={note=""})
    if(readError)SettingHint("暂时读不到同步记录","点此重新读取",Icons.Outlined.Refresh,true){refresh++}
    fun scan(){
        when{
            !cfg.enabled -> note="同步已暂停。开启后可以检查新增录音。"
            cfg.folders.isEmpty()->nav.open("folderM")
            else->runCatching{PhoneScan.now(app)}.fold(
                {note="已安排检查，可在同步记录中查看进度。";refresh++},
                {note="这次没有开始检查，请稍后再试。"})
        }
    }
    val data=status
    when(route){
        "syncM"->{
            val eyebrow=when{
                !cfg.enabled->"同步已暂停"
                cfg.folders.isEmpty()->"等待选择录音目录"
                !cloud->"等待语音授权"
                data==null->if(readError)"记录暂不可用" else "正在读取记录"
                data.lastScan<=0L->"等待首次检查"
                else->"最近检查 · "+syncTime(data.lastScan)
            }
            SettingHero(
                if(cfg.enabled && data!=null)"今天导入了 ${data.importedToday} 条" else "录音留在原处",
                when{
                    !cfg.enabled -> "仅同步新增录音"
                    cfg.folders.isEmpty() -> "只读取你指定的文件夹"
                    data==null -> "已有的对话会保留"
                    data.filteredToday>0 -> "另有 ${data.filteredToday} 条已过滤"
                    else -> "符合筛选条件的录音会自动导入"
                },eyebrow,JournalIcons["RefreshCw"],landscape=true)
            SettingsToggle("同步新增录音","",cfg.enabled,JournalIcons["RefreshCw"],!busy){
                if(it)dialog="enable" else save(cfg.copy(enabled=false))
            }
            if(cfg.enabled && !cloud)SettingHint("需要开启语音服务","请确认临时上传和云端转写权限",Icons.Outlined.Cloud,true){nav.open("speechM")}
            if(cfg.enabled && cfg.folders.isEmpty())SettingHint("选择录音目录","点此添加，用于查找新录音",Icons.Outlined.Folder){nav.open("folderM")}
            else if(!data?.errors.isNullOrEmpty())SettingHint("有目录暂时无法读取","查看原因并重新授权",JournalIcons["FolderLock"],true){nav.open("folderM")}
            val count=data?.rows?.size
            SettingRow("同步记录",if(count!=null&&count>0)"最近 $count 条" else if(data!=null)"暂无" else "",Icons.Outlined.History){nav.open("logsM")}
            SettingGroup("同步范围"){
                SettingRow("录音目录","${cfg.folders.size} 个目录",Icons.Outlined.Folder){nav.open("folderM")}
                SettingRow("来源与时长","${cfg.sources.size} 类已开启",JournalIcons["ListFilter"]){nav.open("sourceM")}
                SettingRow("不同步的联系人","${cfg.exclusions} 项",JournalIcons["UserRoundMinus"]){nav.open("blockM")}
            }
            SettingGroup("同步方式"){
                SettingsToggle("仅 Wi-Fi 上传","",cfg.wifi,Icons.Outlined.Wifi,!busy){save(cfg.copy(wifi=it))}
                SettingRow("同步历史录音",icon=Icons.Outlined.DateRange){nav.open("olderM")}
            }
            if(cfg.enabled)SettingButton("立即同步",Icons.Outlined.Refresh,enabled=!busy){scan()}
            else SettingNote("暂停后，已有对话和手机里的原始录音都会保留。")
            SettingRow("Google Sheets","转写文字与纪要",Icons.Outlined.TableChart){nav.open("sheetsM")}
        }
        "sourceM"->{
            PhoneFilters(cfg,busy,::save)
            SettingsToggle("辅助匹配手机通讯录","",cfg.contacts,JournalIcons["Contact"],!busy){
                if(it)dialog="contacts" else save(cfg.copy(contacts=false))
            }
            SettingNote("只在本机按完整号码核对姓名，不导入通讯录，也不读取通话记录。")
            if(cfg.contacts && !contactPermission){
                SettingHint("通讯录权限已关闭","点此重新授权。无法核对的号码会留待确认。",JournalIcons["Contact"],true){dialog="contacts"}
            }
            if(!contactPermission && (cfg.contacts || note.isNotBlank()))SettingRow("打开系统权限设置"){
                val intent=Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}"))
                runCatching{context.startActivity(intent)}.onFailure{note="请在手机设置中找到听见，允许访问通讯录。"}
            }
        }
        "folderM"->{
            SettingNote("只检查所选文件夹里的录音，不进入子目录，不移动、改名或删除手机原件。")
            if(cfg.folders.isEmpty())SettingHint("还没有录音目录","荣耀手机可选择 Sounds / CallRecord。",Icons.Outlined.Folder)
            cfg.folders.forEach{folder->
                val problem=data?.errors?.get(folder.id)
                SettingRow(PhoneFolders.label(folder),folderTypes[folder.kind].orEmpty(),Icons.Outlined.Folder,
                    detail=problem.orEmpty(),enabled=!busy){selected=folder;dialog="manage"}
            }
            SettingButton("添加录音目录",JournalIcons["FolderPlus"],enabled=!busy){dialog="directory"}
            SettingRow("了解目录权限",icon=Icons.Outlined.Info){dialog="help"}
        }
        "blockM"->PhoneExclusions(cfg,busy,::save)
        "olderM","checkM"->PhoneHistory(route,cfg)
        "logsM"->{
            SettingAction(Icons.Outlined.Refresh,"刷新同步记录"){refresh++;if(cfg.enabled)scan()}
            if(draft.queued){
                SettingHint("已安排历史补录","处理进度会显示在这里。",JournalIcons["CircleCheck"])
                DisposableEffect(Unit){onDispose{draft.queued=false}}
            }
            if(data!=null)PhoneRecords(data,cfg.enabled,onOpen){refresh++}
            else if(!readError)SettingNote("正在读取同步记录…")
            SettingRow("来源与时长","调整筛选规则",Icons.Outlined.Tune){nav.open("sourceM")}
        }
    }
    when(dialog){
        "enable"->SyncDialog("开启录音同步",close,"开启",{
            close()
            save(cfg.copy(enabled=true))
        }){
            Text("只检查你选择的文件夹。符合条件的新录音将临时上传并交给豆包转写，可能产生费用。旧录音需单独确认。")
            Text("转写文字、已有纪要和已确认人物的基础资料沿用 Google Sheets 的上传设置。")
        }
        "contacts"->SyncDialog("使用手机通讯录",close,"继续",{
            close()
            if(hasContacts())save(cfg.copy(contacts=true)) else contacts.launch(Manifest.permission.READ_CONTACTS)
        }){Text("只有听见人物中找不到号码时，才在本机核对通讯录中的姓名。拒绝后仍可同步录音。")}
        "directory"->SyncDialog("选择目录用途",close){
            SettingNote("如果电话、微信和 QQ 录音放在一起，请选择混合目录。其余选项适用于专用文件夹。")
            folderTypes.forEach{(id,label)->SettingRow(label){pick(id)}}
        }
        "manage"->selected?.let{folder->
            SyncDialog(PhoneFolders.label(folder),close){
                Text("移除目录会停止检查并释放读取权限。手机原件和已导入的对话都会保留。")
                SettingRow("重新授权此目录",detail="请重新选择原来的文件夹"){pick(folder.kind,folder)}
                SettingRow("移除目录",icon=JournalIcons["Trash2"]){
                    close()
                    save(cfg.copy(folders=cfg.folders-folder))
                }
            }
        }
        "help"->SyncDialog("目录权限",close){
            Text("听见只保留读取权限。目录被移动或权限失效时，请在这里重新选择。移除目录不会删除原件或已导入的对话。")
        }
    }
}

@Composable private fun PhoneFilters(cfg:SyncConfig,busy:Boolean,save:(SyncConfig)->Unit){
    var edit by remember{mutableStateOf<SyncDuration?>(null)}
    SettingGroup("录音来源"){
        callSources.forEach{(id,label)->
            SettingsToggle(if(id=="PHONE")"电话" else label,"",id in cfg.sources,!busy){
                save(cfg.copy(sources=if(it)cfg.sources+id else cfg.sources-id))
            }
        }
    }
    SettingGroup("最低时长"){
        SettingsToggle("按通话时长筛选","",cfg.timed,!busy){save(cfg.copy(timed=it))}
        SyncDuration.entries.forEach{rule->
            SettingRow(rule.title,rule.description(cfg),enabled=!busy){edit=rule}
        }
    }
    SettingNote("达到设定时长即可导入。录音机单独筛选。关闭通话时长筛选后，排除名单和「全部排除」仍然有效。")
    edit?.let{rule->
        val saved=rule.seconds(cfg)
        var input by remember(rule){mutableStateOf(saved.takeIf{it>0}?.toString().orEmpty())}
        fun set(seconds:Int){save(rule.update(cfg,seconds));edit=null}
        SyncDialog(rule.title,{edit=null},"使用此时长",{input.toIntOrNull()?.let{set(it)}},(input.toIntOrNull()?:0)>0){
            OutlinedTextField(input,{input=it.filter{ch->ch in '0'..'9'}.take(6)},Modifier.fillMaxWidth(),
                label={Text("最低时长（秒）")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
            if(!cfg.timed && rule!=SyncDuration.RECORDER)SettingNote("设置的秒数会在开启通话时长筛选后生效。")
            RadioOption("全部同步",saved==0){set(0)}
            RadioOption("全部排除",saved<0){set(-1)}
        }
    }
}

@Composable private fun PhoneExclusions(cfg:SyncConfig,busy:Boolean,save:(SyncConfig)->Unit){
    val app=LocalContext.current.applicationContext
    val all by remember(app){LocalStore.get(app).voices().people()}.collectAsStateWithLifecycle(initialValue=null)
    val people=remember(all){all.orEmpty().filter{!it.deleted && it.mergedInto==null}}
    val namesakes=remember(people){people.groupBy{it.name}}
    var picking by remember{mutableStateOf(false)}
    var text by remember{mutableStateOf("")}
    var error by remember{mutableStateOf("")}
    var remove by remember{mutableStateOf<String?>(null)}
    SettingNote("选中的联系人不参加自动同步和历史补录。手动导入不受影响。")
    if(all==null)LinearProgressIndicator(Modifier.fillMaxWidth())
    else{
        SettingRow("从听见人物中选择","${cfg.blockedIds.size} 人",JournalIcons["UserRoundMinus"],enabled=!busy){picking=true}
        val blocked=people.filter{it.id in cfg.blockedIds}
        blocked.forEach{person->
            SettingRow(personChoiceLabel(person,namesakes[person.name].orEmpty()),"已排除",JournalIcons["CircleCheck"],enabled=!busy){picking=true}
        }
        if(blocked.size<cfg.blockedIds.size)SettingNote("另有已合并或移除的人物，原有排除规则继续保留。")
        if(picking)PersonGridDialog(people,cfg.blockedIds,{picking=false},{ids->
            val next=ids+(cfg.blockedIds-people.map{it.id}.toSet())
            if(next!=cfg.blockedIds)save(cfg.copy(blockedIds=next))
            picking=false
        },multiple=true,title="不同步的联系人",allowEmpty=true)
    }
    SettingGroup("按号码或名称排除"){
        OutlinedTextField(text,{text=it.take(64);error=""},Modifier.fillMaxWidth(),label={Text("完整号码或录音中的联系人名称")},singleLine=true)
        if(error.isNotBlank())SettingNote(error)
        SettingButton("添加排除",Icons.Outlined.Add,enabled=text.isNotBlank()&&!busy){
            val number=CallRules.phone(text)
            val name=CallRules.norm(text)
            when{
                number in cfg.blockedNumbers||name in cfg.blockedNames -> error="这条规则已添加。"
                number!=null -> {save(cfg.copy(blockedNumbers=cfg.blockedNumbers+number));text=""}
                name.length>=2&&CallRules.named(name) -> {save(cfg.copy(blockedNames=cfg.blockedNames+name));text=""}
                else -> error="请填写完整号码或至少两个字的名称。"
            }
        }
        (cfg.blockedNumbers+cfg.blockedNames).forEach{item->
            SettingRow(item,"移除",enabled=!busy){remove=item}
        }
        SettingNote("号码须完整匹配。只要录音中的联系人名称包含所填文字，就会排除。")
    }
    remove?.let{item->SyncDialog("移除排除规则",{remove=null},"移除",{
        remove=null
        save(cfg.copy(blockedNumbers=cfg.blockedNumbers-item,blockedNames=cfg.blockedNames-item))
    }){Text("移除后，符合其他条件的「$item」录音将可以同步。")}}
}
