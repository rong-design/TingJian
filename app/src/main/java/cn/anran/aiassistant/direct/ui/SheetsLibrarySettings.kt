package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.sheets.*
import cn.anran.aiassistant.direct.strategy.VocabularySources
import kotlinx.coroutines.*
import java.util.UUID

@Composable internal fun SheetsLibrarySettings(route:String,generation:Long,grant:String){
    val app=LocalContext.current.applicationContext
    val nav=LocalSettingsNav.current
    val scope=rememberCoroutineScope()
    val prefs=remember(app){SheetsLibrary.prefs(app)}
    val revision=syncChanges(prefs)
    val visible by LibraryAccess.visibility.collectAsStateWithLifecycle()
    val chosen=remember(revision){SheetsLibrary.selected(app)}
    val available=remember(revision){SheetsLibrary.available(app)}
    var retry by remember{mutableIntStateOf(0)}
    var catalog by remember{mutableStateOf<Map<String,String>?>(null)}
    var snapshots by remember{mutableStateOf(emptyMap<String,SheetsLibrary.Snapshot>())}
    var readFailed by remember{mutableStateOf(false)}
    var notice by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    var dialog by remember{mutableStateOf("")}
    val close={dialog=""}
    LaunchedEffect(revision,visible,retry){
        try{
            val data=withContext(Dispatchers.IO){SheetsPreset.catalog(app) to SheetsLibrary.snapshots(app)}
            catalog=data.first
            snapshots=data.second
            readFailed=false
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){readFailed=true}
    }
    fun update(message:String="",block:()->Unit){
        if(busy)return
        busy=true;notice=""
        scope.launch{
            try{
                withContext(Dispatchers.IO){
                    OperationGate.shared{
                        check(VocabularySources.generation(app)==generation && SheetsAccess(app).libraryGrant()?.optString("revision")==grant)
                        block()
                    }
                }
                notice=message
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){notice="操作未完成。请核对当前选择和 Google Sheets 连接后重试。"}
            finally{busy=false}
        }
    }
    val books=catalog
    if(readFailed)SettingHint("无法读取资料库状态","点此重新读取",Icons.Outlined.Refresh,true){retry++}
    if(books==null){
        if(!readFailed)SettingNote("正在读取资料库目录…")
        return
    }
    if(route=="librarySearchM"){
        LibrarySearch(books,chosen.size,revision,visible)
        return
    }
    if(prefs.getStringSet("books",emptySet()).orEmpty().any{it !in books})
        SettingNote("部分旧资料库缺少可核验的工作表范围，已暂停使用。可用带目录的配置重新连接。")
    else if(books.isEmpty())SettingNote("当前连接没有资料库目录。表格上传仍可单独使用。")
    SettingAction(Icons.Outlined.Search,"查找资料"){nav.open("librarySearchM")}
    val checked=remember(revision,books){books.keys.associateWith{prefs.getLong("checked:$it",0L)}}
    val latest=available.mapNotNull{checked[it]}.maxOrNull()?:0L
    val loading=chosen.any{SheetsLibrary.loading(app,it)}
    SettingNote("已选资料库")
    Row(Modifier.fillMaxWidth().padding(bottom=12.dp),verticalAlignment=Alignment.Bottom){
        Text(chosen.intersect(books.keys).size.toString(),style=MaterialTheme.typography.displaySmall)
        Text(" / ${books.size}",Modifier.padding(bottom=4.dp),style=MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.width(12.dp))
        Text(when{
            loading->"正在刷新…"
            latest>0->"最近核对 "+syncTime(latest)
            chosen.isEmpty()->"按需选择"
            else->"等待核对"
        },Modifier.weight(1f).padding(bottom=4.dp),style=MaterialTheme.typography.bodySmall,
            textAlign=androidx.compose.ui.text.style.TextAlign.End,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if(books.isEmpty())SettingHint("还没有可选资料库","请检查 Google Sheets 连接。",Icons.Outlined.Info,true){nav.open("sheetsM")}
    if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(notice.isNotBlank())SettingNote(notice)
    books.forEach{(id,name)->
        val checkedAt=checked[id]?:0
        val error=prefs.getString("error:$id",null)
        val refreshing=SheetsLibrary.loading(app,id)
        val detail=when{
            id !in chosen->""
            id !in available->if(refreshing)"正在重新核对权限" else "已停用。请核对表格和共享权限，再刷新。"
            !refreshing && error.isNullOrBlank() && checkedAt>0 && id in snapshots->""
            else->libraryStatus(refreshing,error,snapshots[id]?.let{syncTime(it.synced)})
                .replace("保留上次快照","保留上次下载的资料")
        }
        key(id){SettingsToggle(name,detail,id in chosen,!busy){include->
            update{SheetsLibrary.select(app,id,include)}
        }}
    }
    SettingButton(if(loading)"正在刷新…" else "刷新已选资料库",Icons.Outlined.Refresh,
        enabled=chosen.isNotEmpty()&&!loading&&!busy){
        update("已安排刷新。网络恢复后会继续。"){
            chosen.intersect(SheetsLibrary.selected(app)).forEach{SheetsLibrary.schedule(app,it)}
        }
    }
    val settings=remember(app){app.getSharedPreferences("settings",0)}
    val settingChanges=syncChanges(settings)
    val speech=remember(settingChanges){VocabularySources.enabled(app,"library")}
    val master=remember(settingChanges){VocabularySources.enabled(app,"enabled")}
    val analysis=remember(revision){prefs.getBoolean("analysis",false)}
    fun setAnalysis(on:Boolean){
        update{
            LibraryAccess.change{
                check(prefs.edit().putBoolean("analysis",on).putString("revision",UUID.randomUUID().toString()).commit())
            }
        }
    }
    fun vocabulary(on:Boolean){update{VocabularySources.configure(app,generation,"library",on)}}
    SettingGroup("使用范围"){
        SettingsToggle("允许辅助文字分析","",analysis,!busy&&(analysis||available.isNotEmpty())){
            if(it)dialog="analysis" else setAnalysis(false)
        }
        SettingsToggle("允许辅助词语识别","",speech,!busy&&(speech||available.isNotEmpty())){
            if(it)dialog="speech" else vocabulary(false)
        }
        if(speech&&!master)SettingRow("词汇来源","语音辅助已关闭",JournalIcons["BookOpen"],
            detail="在个人词库打开语音辅助后，这项选择才会生效。"){nav.open("filterWordsM")}
        if(available.isEmpty())SettingNote("先选择资料库。没有可用的资料时，听见不会引用。")
        SettingNote("只查阅已选资料。取消选择会移除手机上的对应副本，原表保持不变。")
    }
    SettingGroup("连接与刷新"){
        if(chosen.isNotEmpty())SettingRow("各库刷新记录",icon=Icons.Outlined.History){dialog="history"}
        SettingNote("当前连接只能核对已选工作表的内容，无法查看云端回收站或文件版本。")
    }
    when(dialog){
        "analysis"->SyncDialog("允许辅助文字分析",close,"允许",{close();setAnalysis(true)}){
            Text("与本次对话相关的历史片段将交给已授权的分析服务。只从你选中的资料库查找。")
        }
        "speech"->SyncDialog("允许辅助词语识别",close,"允许",{close();vocabulary(true)}){
            Text("只把与本次人物或项目相关的名称、品牌和型号，随已授权的语音请求发给豆包。不会发送完整资料或个人备注。")
        }
        "history"->SyncDialog("各库刷新记录",close){
            books.filterKeys{it in chosen}.forEach{(id,name)->
                val last=checked[id]?:0L
                SettingRow(name,detail=when{
                    id !in available -> "已停用，请核对共享权限后刷新。"
                    else -> libraryStatus(SheetsLibrary.loading(app,id),prefs.getString("error:$id",null),snapshots[id]?.let{syncTime(it.synced)})+
                        if(last>0)" · 上次核对 "+syncTime(last) else ""
                })
            }
        }
    }
}

@Composable private fun LibrarySearch(catalog:Map<String,String>,count:Int,revision:Int,visibility:Long){
    val app=LocalContext.current.applicationContext
    val nav=LocalSettingsNav.current
    val draft=LocalSyncDraft.current
    val query=draft.query.trim()
    val available=remember(revision,visibility){SheetsLibrary.available(app).intersect(catalog.keys)}
    var result by remember(query,revision,visibility){mutableStateOf<List<LibraryHit>?>(null)}
    var detail by remember(query,revision,visibility){mutableStateOf<LibraryHit?>(null)}
    var error by remember(query,revision,visibility){mutableStateOf(false)}
    var retry by remember{mutableIntStateOf(0)}
    JournalSearch(draft.query,"搜索已选资料库"){draft.query=it}
    LaunchedEffect(query,revision,visibility,retry){
        if(query.isBlank()||available.isEmpty())return@LaunchedEffect
        delay(180)
        error=false
        try{
            val hits=withContext(Dispatchers.IO){SheetsLibrary.search(app,query)}
            if(visibility==LibraryAccess.visibility.value)result=hits.filter{it.base in available}
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){error=true}
    }
    SettingGroup("本机结果"){
        when{
            available.isEmpty()->SettingNote(if(count==0)"请先选择需要在手机上查阅的资料库。" else "所选资料库暂不可用，请重新核对访问权限。")
            query.isBlank()->SettingNote("输入名称或关键词，查找已下载的资料。")
            error->SettingHint("没能读取手机上的资料","点此重试",Icons.Outlined.Refresh,true){retry++}
            result==null->SettingNote("正在查找…")
            result.isNullOrEmpty()->SettingNote("没有匹配的资料。可以换个关键词，或刷新已选资料库。")
            else->result.orEmpty().forEach{hit->
                SettingRow(hit.title.ifBlank{"查看资料"},catalog[hit.base].orEmpty(),JournalIcons["FileText"]){
                    if(visibility==LibraryAccess.visibility.value&&hit.base in SheetsLibrary.available(app))detail=hit
                }
            }
        }
        if((result?.size?:0)>=30)SettingNote("已显示前 30 条结果，可以增加关键词缩小范围。")
    }
    SettingRow("离线资料库","$count 个已选",JournalIcons["Library"]){nav.open("libsM")}
    detail?.takeIf{it.base in available && visibility==LibraryAccess.visibility.value}?.let{hit->
        SyncDialog(hit.title.ifBlank{"资料详情"},{detail=null}){
            Text(hit.body)
            val source=catalog[hit.base].orEmpty()
            SettingNote(if(isNativeLibraryKey(hit.record))"来源 $source · Google 表格新增行" else "来源 $source · ${hit.table} · ${hit.record}")
            if(hit.syncedAt>0)SettingNote("上次下载 "+syncTime(hit.syncedAt))
        }
    }
}
