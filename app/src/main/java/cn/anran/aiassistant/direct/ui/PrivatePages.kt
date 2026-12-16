package cn.anran.aiassistant.direct.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.CloudUsageBudget
import cn.anran.aiassistant.direct.security.CredentialSnapshot
import cn.anran.aiassistant.direct.security.CredentialStorage
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable internal fun privateBrief(route:String):String {
    val prefs = conversationPreferences("cloud_", "usage_budget_")
    return when(route) {
        "guardM" -> guardSubtitle()
        "spaceM" -> storageSubtitle()
        "backupM" -> backupReceipts().firstOrNull()?.let { backupDate(it.createdAt) } ?: "暂无记录"
        "modelM" -> {
            val n=listOf("cloud_asr","cloud_voice","cloud_ai").count { prefs.getBoolean(it,false) }
            when(n){0 -> "未开启";3 -> "已授权";else -> "已开启 $n 项"}
        }
        "speechM", "voiceM", "textM" -> {
            val key=when(route){"speechM"->"cloud_asr";"voiceM"->"cloud_voice";else->"cloud_ai"}
            if(prefs.getBoolean(key,false)) "已开启" else "已关闭"
        }
        else -> ""
    }
}

@Composable internal fun PrivatePages(
    route:String,generation:Long,lastLogical:String?,onSource:(String,String)->Unit,notice:(String)->Unit,
    reading:UsageReading?,budget:CloudUsageBudget,onBudget:(CloudUsageBudget)->Unit,
) = key(route,generation) {
    val nav=LocalSettingsNav.current
    when(route){
        "guardM" -> RecordingGuard { onSource(it,"") }
        "spaceM" -> StorageSettings(generation)
        "backupM" -> BackupLanding()
        "backupListM" -> BackupList()
        "restoreM" -> RestoreSettings()
        "clearM" -> {
            SettingGroup("本机资料"){
                SettingRow("存储空间",storageSubtitle(),Icons.Outlined.Storage){nav.open("spaceM")}
                SettingRow("隐私与备份","先备份",Icons.Outlined.Lock){nav.open("backupM")}
            }
            ClearSettings()
        }
        "privacyM" -> PrivacyScope()
        "modelM" -> ServiceOverview()
        "speechM" -> ModelSettings(speechOnly=true,onNotice=notice)
        "voiceM" -> VoiceSettings()
        "textM" -> AnalysisSettings()
        "advM" -> ModelSettings(onNotice=notice)
        "costM","costDetailM" -> UsagePages(route,generation,reading,budget,onBudget)
        "testM","recoveryM","technicalM" -> DiagnosticPages(route,generation,lastLogical,onSource)
        else -> Unit
    }
}

@Composable private fun ServiceOverview() {
    val nav=LocalSettingsNav.current
    val app=LocalContext.current.applicationContext
    val settings=conversationPreferences("cloud_")
    val speech=settings.getBoolean("cloud_asr",false)
    val text=settings.getBoolean("cloud_ai",false)
    val voice=settings.getBoolean("cloud_voice",false)
    val file=settings.getBoolean("cloud_storage",false)
    var snapshot by remember(app){mutableStateOf<CredentialSnapshot?>(null)}
    LaunchedEffect(app){
        snapshot=withContext(Dispatchers.IO){ProviderVault(app).snapshot()}
    }
    val saved=snapshot
    val title=when {
        saved==null -> "正在读取配置"
        saved.storage==CredentialStorage.UNREADABLE -> "配置暂时不可用"
        !speech -> "语音处理已关闭"
        !saved.receipt.speech -> "语音服务待配置"
        else -> "已开启实时转写"
    }
    val detail=when {
        saved==null -> ""
        saved.storage==CredentialStorage.UNREADABLE -> "请在高级配置中检查安全存储"
        !speech -> "开启后才会发送对话音频"
        !saved.receipt.speech -> "请先填写语音服务密钥"
        else -> "由豆包提供语音识别"
    }
    SettingHero(title,detail,"服务与授权",Icons.Outlined.Cloud,landscape=true)
    SettingGroup("服务与授权"){
        fun state(granted:Boolean,ready:Boolean)=when{
            !granted->"已关闭"; saved==null->"正在读取"; !ready->"待配置";else->"已开启"
        }
        val ready=saved?.receipt?.speech==true
        SettingRow("语音服务",state(speech,ready),Icons.Outlined.GraphicEq,positive=speech&&ready){nav.open("speechM")}
        SettingRow("声纹识别",state(voice,ready),JournalIcons["ScanFace"],positive=voice&&ready){nav.open("voiceM")}
        SettingRow("文字分析",state(text,saved?.receipt?.ark==true),JournalIcons["NotebookPen"],positive=text&&saved?.receipt?.ark==true){nav.open("textM")}
    }
    if(saved!=null&&file&&!saved.receipt.temporaryObjects)
        SettingHint("临时上传待配置","导入或补转写前，请核对文件上传配置。",Icons.Outlined.FolderOpen,warm=true){nav.open("advM")}
    SettingGroup("管理"){
        SettingRow("诊断与费用",icon=JournalIcons["ChartNoAxesColumn"]){nav.open("costM")}
        SettingRow("资料使用范围",icon=Icons.Outlined.HealthAndSafety){nav.open("privacyM")}
        SettingRow("高级配置",icon=JournalIcons["Settings2"]){nav.open("advM")}
    }
    SettingNote("各项授权可单独关闭，已保存的对话仍可查看。配置保存在本机，连接状态以实际使用为准。")
}

@Composable private fun PrivacyScope(){
    val nav=LocalSettingsNav.current
    var policy by remember{mutableStateOf(false)}
    SettingGroup("只留在本机与加密备份中"){
        SettingRow("个人留言与回顾","仅本机",Icons.Outlined.FavoriteBorder)
        SettingRow("标记照片","仅本机",JournalIcons["Image"])
    }
    SettingGroup("受你控制的云端处理"){
        SettingRow("语音服务",privateBrief("speechM"),Icons.Outlined.GraphicEq){nav.open("speechM")}
        SettingRow("声纹识别",privateBrief("voiceM"),JournalIcons["ScanFace"]){nav.open("voiceM")}
        SettingRow("文字分析",privateBrief("textM"),JournalIcons["NotebookText"]){nav.open("textM")}
        SettingRow("Google Sheets",syncBrief("sheetsM"),Icons.Outlined.TableChart){nav.open("sheetsM")}
        SettingRow("位置记录",conversationBrief("locM"),Icons.Outlined.LocationOn){nav.open("locM")}
    }
    SettingHint("每项服务可单独关闭","查看上传内容和保存方式",Icons.Outlined.HealthAndSafety){policy=true}
    if(policy)AlertDialog(onDismissRequest={policy=false},title={Text("资料怎样使用")},text={
        FormBody{
            Text("语音服务处理你授权的音频和识别词。文件转写使用临时存储，结果保存后会请求清理。声纹登记与比对单独授权。")
            Text("文字分析只使用获准的转写和参考资料。个人留言与回顾不会上传，所引用的原话仍按对话本身的授权处理。")
            Text("表格仅同步授权范围内的文字、已有纪要和已确认人物的基础资料，不含原音、电话、备注或画像。离线资料库另行选择。")
            Text("位置记录只用于新对话。系统地名服务可能联网解析大致坐标。关闭云端处理后，已发出的请求仍可能计费。")
        }
    },confirmButton={TextButton(onClick={policy=false}){Text("知道了")}})
}

@Composable private fun DiagnosticPages(route:String,generation:Long,lastLogical:String?,onSource:(String,String)->Unit){
    val nav=LocalSettingsNav.current
    val context=LocalContext.current
    val store=remember(context){LocalStore.get(context)}
    if(route=="technicalM"){
        DiagnosticSettings(null,0,expanded=true)
        SettingGroup("连接与录音"){
            ConnectionMeasureView()
            CaptureGapTimeline()
            CaptureEventTimeline()
        }
        val usage by remember(store){store.speech().recentUsage()}.collectAsStateWithLifecycle(emptyList())
        val jobs by remember(store){store.speech().recentJobs()}.collectAsStateWithLifecycle(null)
        val jobCount by remember(store){store.speech().jobCount()}.collectAsStateWithLifecycle(null)
        SettingGroup("近期用量记录"){
            if(usage.isEmpty())SettingNote("暂无用量记录。")
            usage.take(10).forEach{row->Text("${row.kind} · ${String.format(Locale.US,"%.1f",row.quantity)} ${row.unit} · ${row.status}")}
        }
        SettingGroup("补处理记录"){
            val recent=jobs?.take(10)
            SettingNote(when{
                recent==null||jobCount==null->"正在读取补处理记录…"
                jobCount==0->"暂无补处理记录"
                else->"共 $jobCount 项，显示最近 ${recent.size} 项。"
            })
            recent.orEmpty().forEachIndexed{index,job->
                if(index>0)HorizontalDivider()
                Text("${job.kind} · ${job.state}",style=MaterialTheme.typography.titleSmall)
                SettingNote("${job.startSample/16000} 至 ${job.endSample/16000} 秒 · 清理 ${job.cleanupState}")
                job.errorCode?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)}
            }
        }
        return
    }
    val records by remember(store){store.recordings().observe()}.collectAsStateWithLifecycle(null)
    if(route=="recoveryM"){
        records?.let{AudioRecoveryPanel(it)}?:SettingNote("正在读取录音…")
        return
    }
    var selected by rememberSaveable(generation){mutableStateOf<String?>(null)}
    var allSelected by remember(generation){mutableStateOf(false)}
    SettingRow("全部诊断",if(allSelected)"已选" else "",JournalIcons["FileDown"],
        detail="检查整个应用的运行记录，不限于某场对话",positive=allSelected){
        selected=null
        allSelected=true
    }
    if(allSelected)DiagnosticSettings(null,0,all=true)
    SettingGroup("最近的对话"){
        records?.let{ConversationDiagnostics(it,if(allSelected)null else lastLogical,selected,{allSelected=false;selected=it},onSource)}
            ?:SettingNote("正在读取会话…")
    }
    SettingGroup("排查问题"){
        val count=records?.count{it.endedAt==null||it.endReason=="RECOVERY_DEFERRED"}
        SettingRow("原音恢复",if(count!=null&&count>0)"$count 条待核对" else "",Icons.Outlined.History){nav.open("recoveryM")}
        SettingRow("技术详情与脱敏诊断",icon=JournalIcons["FileDown"]){nav.open("technicalM")}
    }
    SettingNote("诊断只在本机进行。导出前可以核对范围，报告不含原音、转写、姓名或密钥。")
}
