package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONObject
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.publication.InboxContent
import cn.anran.aiassistant.direct.sheets.*
import kotlinx.coroutines.*

private data class Connection(val title:String,val target:String,val revision:String,val enabled:Boolean,val first:Boolean)
private val delays=linkedMapOf(0 to "立即",10 to "10 分钟",30 to "30 分钟",60 to "60 分钟")
private const val uploaded="Google Sheets 已上传并核验"
private const val uploadPrivacy="只将授权范围内的转写、已有纪要和已确认人物的基础资料写入会话收件箱。不会上传录音、电话号码、画像、备注或私人留言。离线资料另行选择。"

@Composable internal fun SheetsSettings(route:String,generation:Long,onHistory:(String)->Unit){
    val app=LocalContext.current.applicationContext
    val nav=LocalSettingsNav.current
    val scope=rememberCoroutineScope()
    val access=remember(app){SheetsAccess(app)}
    val p=remember(app){app.getSharedPreferences("sheets_private",0)}
    val revision=syncChanges(p)
    var reload by remember{mutableIntStateOf(0)}
    var loaded by remember{mutableStateOf(false)}
    var current by remember{mutableStateOf<Connection?>(null)}
    var dialog by remember{mutableStateOf("")}
    var error by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    var checking by remember{mutableStateOf(false)}
    var probe by remember(revision){mutableStateOf("")}
    val close={dialog=""}
    LaunchedEffect(reload,revision){
        try{
            current=withContext(Dispatchers.IO){
                access.libraryGrant()?.takeIf{it.optLong("generation")==generation}
                    ?.let{Connection(it.optString("title"),it.getString("spreadsheet"),it.getString("revision"),it.optBoolean("enabled"),it.optBoolean("first_enable_pending"))}
            }
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){current=null;error="未能读取连接，请再试一次。"}
        finally{loaded=true}
    }
    fun save(block:()->Unit){
        if(busy)return
        busy=true
        error=""
        scope.launch{
            try{
                withContext(Dispatchers.IO){
                    OperationGate.shared{
                        check(app.getSharedPreferences("settings",0).getLong("generation",0)==generation)
                        block()
                    }
                }
                reload++
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){error="没能保存这次设置，请检查连接后再试。"}
            finally{busy=false}
        }
    }
    val grant=current
    if(busy||!loaded)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(error.isNotEmpty())SettingHint("设置暂不可用",error,Icons.Outlined.Info,true){error="";reload++}
    if(!loaded)return
    if(grant==null){
        var target by remember(generation){mutableStateOf("")}
        var chosen by remember(generation){mutableStateOf<android.net.Uri?>(null)}
        val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->chosen=uri}
        SettingHint("连接自己的 Google 表格","将收件箱表格共享给服务账号并授予编辑权限。选择该账号的 JSON 文件，凭据只在本机加密保存。连接后上传默认关闭。",JournalIcons["CloudOff"])
        OutlinedTextField(target,{target=it.take(1024)},Modifier.fillMaxWidth(),singleLine=true,
            label={Text("收件箱表格链接或 ID")},enabled=!busy)
        SettingButton(if(chosen==null)"选择服务账号 JSON" else "已选文件，重新选择",JournalIcons["FolderInput"],enabled=!busy){
            pick.launch(arrayOf("application/json","text/plain","application/octet-stream"))
        }
        val id=runCatching{SheetsApi.id(target)}.getOrNull()
        val uri=chosen
        SettingButton("保存连接",Icons.Outlined.Check,enabled=!busy&&id!=null&&uri!=null){
            if(uri!=null&&id!=null){
                val epoch=OperationGate.epoch.get()
                save{
                    require(uri.scheme=="content")
                    val bytes=ByteArray(131073)
                    try{
                        val config=app.contentResolver.openInputStream(uri)!!.use{stream->
                            var size=0
                            while(size<bytes.size){
                                val n=stream.read(bytes,size,bytes.size-size)
                                if(n<0)break
                                require(n>0)
                                size+=n
                            }
                            require(size in 1 until bytes.size)
                            JSONObject(String(bytes,0,size,Charsets.UTF_8))
                        }
                        SheetsPreset.requireTarget(config,id)
                        val credential=config.optJSONObject("credential")?:config
                        val fields=listOf("type","private_key","client_email")
                        val clean=JSONObject()
                        for(field in fields)clean.put(field,credential.getString(field))
                        access.enable(clean,id,"听见 · 会话收件箱",generation,epoch,config.optJSONArray("catalog"))
                    }finally{bytes.fill(0)}
                }
            }
        }
        return
    }
    if(route=="libsM"||route=="librarySearchM"){
        SheetsLibrarySettings(route,generation,grant.revision)
        return
    }
    val state=remember(app){app.getSharedPreferences("sheets_status",0)}
    val updated=syncChanges(state)
    val latest=remember(updated,grant){state.getString(SheetsAccess.statusKey(grant.revision,"latest"),null)}
    val time=remember(updated,grant){state.getLong(SheetsAccess.statusKey(grant.revision,"updated"),0)}
    val prefs=remember(app){app.getSharedPreferences("settings",0)}
    val minutes=remember(syncChanges(prefs,"sheets_interval")){SheetsJobs.minutes(app)}
    val pending by remember(app,generation,grant.revision){
        SheetsQueue(LocalStore.get(app),generation,grant.revision).outstandingCount()
    }.collectAsState(initial=-1)
    if(route=="jobsM"){
        SheetsLog(grant,generation,updated,pending,onHistory)
        SettingRow("同步哪些资料",icon=Icons.Outlined.Info){dialog="privacy"}
    }else{
        val libraries=remember(syncChanges(SheetsLibrary.prefs(app))){SheetsLibrary.selected(app)}
        val success=latest==uploaded && pending==0
        SettingAction(Icons.Outlined.Info,"同步范围"){dialog="privacy"}
        SettingHint(when{
            !grant.enabled->"上传已关闭"
            pending>0->"还有 $pending 场对话未同步"
            success->"最近一次同步已核验"
            latest==null->"对话上传已开启"
            else->"最近一次同步"
        },when{
            !grant.enabled->"仍可使用离线资料"
            pending>0->"查看上传记录，了解进度或暂停原因"
            latest==null->"暂无上传记录"
            else->listOf(if(latest==uploaded)"已核对收件箱中的内容" else sheetMessage(latest),syncTime(time)).joinToString(" · ")
        },if(!grant.enabled)JournalIcons["CloudOff"] else if(success)Icons.Outlined.CheckCircleOutline else Icons.Outlined.CloudUpload){nav.open("jobsM")}
        SettingGroup("对话同步"){
            SettingsToggle("上传转写与已有纪要","",grant.enabled,Icons.Outlined.CloudUpload,!busy){
                if(it)dialog="enable" else save{access.setEnabled(false,grant.revision)}
            }
            SettingRow("更正后同步",delays[minutes].orEmpty(),JournalIcons["Clock3"],enabled=!busy){dialog="delay"}
            SettingRow("上传记录",if(time>0)syncTime(time) else "暂无",Icons.Outlined.History){nav.open("jobsM")}
        }
        SettingGroup("在手机上查阅"){
            SettingRow("离线资料库","${libraries.size} 个已选",JournalIcons["Library"]){nav.open("libsM")}
            SettingRow("查找离线资料",icon=Icons.Outlined.Search){nav.open("librarySearchM")}
        }
        SettingButton(if(checking)"正在检查连接…" else "检查连接",Icons.Outlined.Refresh,enabled=!checking&&!busy){
            checking=true;probe=""
            scope.launch{
                try{
                    probe=withContext(Dispatchers.IO){
                        val permit=SheetsNetwork.permit()
                        val session=access.librarySession(grant.revision)?:return@withContext "连接有变化，请重新打开设置。"
                        val job=currentCoroutineContext().job
                        val trace=SheetAttempt(1,true).apply{stage=SheetStage.PROBE}
                        fun finish(e:Exception?){
                            runCatching{synchronized(SheetsAccess.mutations){
                                if(session.current() && SheetsNetwork.allows(permit)){
                                    val value=trace.standalone(if(e==null)SheetOutcome.VERIFIED else SheetOutcome.FAILURE,e)
                                    app.getSharedPreferences("sheets_status",0).edit()
                                        .putString(SheetsAccess.statusKey(grant.revision,"probe"),value).apply()
                                }
                            }}
                        }
                        val result=try{SheetsApi(session.credential,session.target,
                            {job.isActive && session.current() && SheetsNetwork.allows(permit)},permit=permit)
                            .also{it.trace=trace::network}.checkConnection().also{finish(null)}
                        }catch(e:Exception){finish(e);throw e}
                        if(session.current()&&SheetsNetwork.allows(permit))result else "连接有变化，请重新检查。"
                    }
                }catch(cancel:CancellationException){throw cancel}
                catch(e:Exception){probe=sheetsFailureMessage(e)?:"无法核对收件箱，请稍后重试。"}
                finally{checking=false}
            }
        }
        if(probe.isNotBlank())SettingNote(probe)
        SettingButton("断开表格连接",JournalIcons["CloudOff"],enabled=!busy&&!checking){dialog="disconnect"}
        SettingNote("只同步文字与已确认人物的基础资料，不上传录音、电话、画像和私人留言。")
    }
    when(dialog){
        "disconnect"->SyncDialog("断开表格连接",close,"断开",{
            close();save{access.disconnect(grant.revision)}
        }){
            Text("将清除本机表格凭据、上传回执和离线资料库缓存。手机里的对话和云端表格不会删除。重新连接只同步新授权范围内的内容。")
        }
        "privacy"->SyncDialog("同步哪些资料",close){
            Text(grant.title.ifBlank{"听见 · 会话收件箱"})
            Text(grant.target)
            Text("只同步授权后录制、导入或手动更正的对话。自动同步的手机录音还需符合对应授权。")
            Text(uploadPrivacy)
            Text("检查连接只读取收件箱，不会创建工作表或上传对话。")
        }
        "enable"->SyncDialog("允许上传对话文字",close,"开启上传",{
            close();save{access.setEnabled(true,grant.revision)}
        }){
            Text("请核对收件箱表格 ID")
            Text(grant.target)
            Text(if(grant.first)"只上传本次开启后录制、导入或手动更正的对话。" else "将继续同步本次授权后录制、导入或手动更正的对话，包括符合条件的待上传内容。")
            Text(uploadPrivacy)
        }
        "delay"->SyncOption("更正后的同步间隔",delays,minutes,close,"连续更正同一场对话时，按这个最短间隔同步。"){
            save{SheetsJobs.setMinutes(app,it)}
        }
    }
}

private data class Delivery(val logical:String,val title:String,val message:String,val time:Long,val ready:Boolean)

@Composable private fun SheetsLog(grant:Connection,generation:Long,revision:Int,queueCount:Int,onHistory:(String)->Unit){
    val app=LocalContext.current.applicationContext
    var records by remember(grant.revision){mutableStateOf<List<Delivery>?>(null)}
    var failed by remember{mutableStateOf(false)}
    var retry by remember{mutableIntStateOf(0)}
    // A verified receipt may arrive before Room settles its queue entry. Observe both changes.
    LaunchedEffect(grant,generation,revision,retry,queueCount){
        try{
            // Coalesce progress events during a long multipart upload.
            if(records!=null)delay(350)
            records=withContext(Dispatchers.IO){
                val store=LocalStore.get(app)
                val prefs=app.getSharedPreferences("sheets_status",0)
                val queue=SheetsQueue(store,generation,grant.revision)
                val list=queue.recentConversations().mapNotNull{logical->
                    val key=InboxContent.hash(logical)+"."
                    if(store.business().hasGroup(logical)==0)return@mapNotNull null
                    val last=prefs.getString(key,null)
                    val ready=queue.readyForRetry(logical,System.currentTimeMillis())
                    val message=if(last==uploaded && ready)"等待同步最新内容" else last?:"正在等待处理"
                    Delivery(logical,store.business().displayTitleNow(logical).ifBlank{"未命名对话"},message,prefs.getLong("reported:$key",0),ready)
                }
                check(SheetsAccess(app).libraryGrant()?.optString("revision")==grant.revision)
                list.sortedByDescending{it.time}
            }
            failed=false
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){records=null;failed=true}
    }
    if(!grant.enabled)SettingNote("上传已关闭。以下是这次连接下的历史状态。")
    val data=records
    val pending=data.orEmpty().filter{it.ready && it.message!=uploaded}
    var requested by remember(grant.revision){mutableStateOf(false)}
    LaunchedEffect(requested){if(requested){delay(15000);requested=false}}
    if(grant.enabled && pending.isNotEmpty()){
        SettingButton(if(requested)"已安排重试" else "重试未完成的上传（"+pending.size+"）",Icons.Outlined.Refresh,enabled=!requested){
            requested=true
            pending.forEach{SheetsJobs.retryPending(app,grant.revision,it.logical)}
        }
    }
    when{
        failed->SettingHint("暂时无法查看上传记录","点此重新读取",Icons.Outlined.Refresh,true){retry++}
        data==null->SettingNote("正在读取上传记录…")
        data.isEmpty()->SettingNote("暂无上传记录。符合条件的对话开始同步后，会显示在这里。")
        else->SettingGroup("最近的对话"){
            data.forEach{entry->
                val done=entry.message==uploaded
                SettingRow(entry.title,if(done)"已同步" else "",if(done)Icons.Outlined.Check else Icons.Outlined.History,
                    detail=listOfNotNull(syncTime(entry.time).takeIf{entry.time>0},sheetMessage(entry.message).takeIf{!done}).joinToString(" · "),
                    positive=done){onHistory(entry.logical)}
            }
            if(data.size>=100)SettingNote("显示最近 100 场对话的同步状态。")
        }
    }
}

private fun sheetMessage(value:String)=when(value){
    "此会话不在本次授权范围"->"未同步 · 仅上传连接后录制、导入或手动更正的对话"
    "等待网络恢复，Google Sheets 将自动续传"->"网络恢复后会继续上传"
    "等待会话结束"->"等待对话结束"
    else->value
}

@Composable internal fun SheetsHistoryStatus(logical:String){
    val c=LocalContext.current
    val p=remember(c){c.getSharedPreferences("sheets_status",0)}
    val rev=syncChanges(p)
    val key=remember(logical){InboxContent.hash(logical)+"."}
    val value=remember(rev,key){p.getString(key,null)}
    if(value!=null)Text(sheetMessage(value),style=MaterialTheme.typography.bodySmall)
}
