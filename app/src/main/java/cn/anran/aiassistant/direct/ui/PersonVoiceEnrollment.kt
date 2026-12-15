package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.PersonRepository
import cn.anran.aiassistant.direct.identity.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import java.io.File
import java.text.DateFormat
import java.util.Date

private class LocalAudioChoice(val samples:Long,val chosen:CompletableDeferred<VoiceWindow>)

@Composable internal fun VoiceEnrollmentPanel(
    person:Person,generation:Long,busy:Boolean,recordings:List<Recording>?,
    onCapture:(String)->Unit,onMessage:(String)->Unit,
) = key(person.id,generation) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var draft by remember { mutableStateOf<VoiceDraft?>(null) }
    var chooseHistory by remember { mutableStateOf(false) }
    var localChoice by remember { mutableStateOf<LocalAudioChoice?>(null) }
    var progress by remember { mutableStateOf("") }
    var pendingFile by remember { mutableStateOf<Person?>(null) }
    val capture by CaptureStatus.state.collectAsState()
    val available=!busy && job==null && draft==null && !capture.mode.startsWith("ENROLL")
    fun prepare(label:String,block:suspend ()->VoiceDraft) {
        if(!available) return
        onMessage("")
        progress=label
        job=scope.launch(start=CoroutineStart.LAZY){
            try {
                val clip=block()
                if(clip.quality.eligible)draft=clip
                else{clip.pcm.fill(0);onMessage("声音过轻、有效发言不足或失真，请重新选取清晰的单人发言。")}
            } catch(e:TimeoutCancellationException){onMessage("现场采样未完成，请确认权限后重试。")}
            catch(e:CancellationException){throw e}
            catch(_:Exception){onMessage("未能准备样本，请检查录音、时长和人物资料后重试。")}
            finally { job=null;progress="";localChoice=null }
        }
        job?.start()
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        val opened=pendingFile
        pendingFile=null
        if(uri!=null&&opened==person)prepare("正在本机读取音频") {
            AudioImportRepository.withLocalAudio(context,uri,generation){file,samples->
                require(samples>=80000)
                val choice=LocalAudioChoice(samples,CompletableDeferred())
                withContext(Dispatchers.Main){ localChoice=choice }
                val window=choice.chosen.await()
                VoiceDraft(person,generation,readVoiceWindow(file,samples,window))
            }
        }
    }
    SettingsSection("添加声纹",inset=true){
        Text("请先取得本人同意。只在本机准备 5–30 秒清晰的单人发言，试听确认后才上传登记。",style=MaterialTheme.typography.bodySmall)
        ActionRow {
            TextButton(enabled=available,onClick={
                if(capture.mode!="OFF" || CaptureStatus.owner.get()!=null)onMessage("请先停止当前采集，再录制声纹。")
                else prepare("请自然说话，最多 15 秒"){
                    LocalPlayback.interrupt()
                    val request=LocalVoiceCapture.open(person,generation)
                    try {
                        onCapture(request.action)
                        val (file,samples)=withTimeout(90_000){request.result.await()}
                        try {
                            withContext(Dispatchers.IO){
                                VoiceDraft(person,generation,readVoiceWindow(file,samples,VoiceWindow(0,samples)),live=true)
                            }
                        } finally {file.delete()}
                    } finally {request.cancel()}
                }
            }){Text("现场录制")}
            TextButton(enabled=available,onClick={chooseHistory=true}){Text("历史会话")}
            TextButton(enabled=available,onClick={
                pendingFile=person
                try{picker.launch(arrayOf("audio/*"))}catch(_:Exception){pendingFile=null;onMessage("无法打开音频选择器，请稍后重试。")}
            }){Text("本地音频")}
        }
        if(progress.isNotBlank()&&localChoice==null){
            Text(progress)
            TextButton(onClick={job?.cancel()}){Text("取消准备")}
        }
    }
    if(chooseHistory) VoiceIntervalDialog(recordings,null,onCancel={chooseHistory=false}){source,window->
        val recording=checkNotNull(source)
        chooseHistory=false
        prepare("正在检查原音"){
            withContext(Dispatchers.IO){ OperationGate.shared {
                val pcm=VoiceIdentity.readPcm(context,recording,window.start,window.end)
                VoiceDraft(person,generation,pcm,recording,window.start)
            }}
        }
    }
    localChoice?.let { choice ->
        VoiceIntervalDialog(null,choice.samples,onCancel={job?.cancel()}){_,window->
            localChoice=null
            choice.chosen.complete(window)
        }
    }
    draft?.let { clip ->
        VoiceReviewDialog(clip,onClose={draft=null},onSaved={scheduled->draft=null;onMessage(if(scheduled)"已提交登记，可在声纹样本中查看进度。" else "样本已保存，等待后台恢复登记。")})
    }
}

@Composable private fun VoiceIntervalDialog(
    records:List<Recording>?,fileSamples:Long?,onCancel:()->Unit,onSelect:(Recording?,VoiceWindow)->Unit,
) {
    val entries=remember(records){ records.orEmpty().filter{it.endedAt!=null&&it.samples>=80000&&!it.endReason.startsWith("VOICE_SAMPLE")} }
    var id by remember { mutableStateOf<String?>(null) }
    val chosen=if(id==null)entries.firstOrNull() else entries.find{it.id==id}
    val samples=fileSamples?:chosen?.samples?:0
    var menu by remember{mutableStateOf(false)}
    var start by remember(chosen,fileSamples){mutableStateOf("0")}
    var end by remember(chosen,fileSamples){mutableStateOf(minOf(15.0,samples/16000.0).toString())}
    val window=sampleWindow(start,end,samples)
    fun caption(record:Recording)=DateFormat.getDateTimeInstance().format(Date(record.startedAt))+" · "+recordingTime(record.samples/16000)
    AlertDialog(onDismissRequest=onCancel,title={Text("选择音频片段")},text={FormBody{
        if(fileSamples==null) Box {
            TextButton(enabled=entries.isNotEmpty(),onClick={menu=true}){
                Text(chosen?.let(::caption)?:if(records==null)"正在读取会话" else "暂无可用录音")
            }
            DropdownMenu(expanded=menu,onDismissRequest={menu=false},modifier=Modifier.heightIn(max=240.dp)){
                entries.forEach{row->DropdownMenuItem(text={Text(caption(row))},onClick={id=row.id;menu=false})}
            }
        }
        Text("总时长 ${recordingTime(samples/16000)}，请选取 5–30 秒。")
        OutlinedTextField(start,{start=it},label={Text("起点（秒）")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
        OutlinedTextField(end,{end=it},label={Text("终点（秒）")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
    }},confirmButton={TextButton(enabled=window!=null,onClick={onSelect(chosen,checkNotNull(window))}){Text("准备试听")}},
        dismissButton={TextButton(onClick=onCancel){Text("取消")}})
}

@Composable private fun VoiceReviewDialog(clip:VoiceDraft,onClose:()->Unit,onSaved:(Boolean)->Unit)=key(clip.id){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val source="person-voice:${clip.id}"
    val player by LocalPlayback.state.collectAsState()
    val failure by LocalPlayback.auditionFailure.collectAsState()
    var heard by remember{mutableStateOf(false)}
    var submitting by remember{mutableStateOf(false)}
    var preparing by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    val playing=player.sourceId==source
    LaunchedEffect(playing,player.playing){if(playing&&player.playing)heard=true}
    DisposableEffect(clip){
        onDispose {
            if(LocalPlayback.state.value.sourceId==source)LocalPlayback.interrupt()
            if(!submitting&&!preparing)clip.pcm.fill(0)
        }
    }
    var excluded by remember(clip){mutableStateOf(false)}
    LaunchedEffect(clip) {
        excluded=withContext(Dispatchers.IO){
            val parents=PersonRepository.parents(LocalStore.get(context).voices().allPeople())
            !PersonMatchPreferences.read(context.getSharedPreferences("settings",0)).includesMember(clip.person.id,parents)
        }
    }
    AlertDialog(onDismissRequest={if(!submitting)onClose()},title={Text("为${clip.person.name}添加声纹")},text={FormBody{
        Text("片段时长 ${clip.length/16000.0} 秒")
        TextButton(enabled=!preparing&&!submitting,onClick={
            error=""
            if(playing)LocalPlayback.interrupt()
            else if(!LocalPlayback.micQuiet())error="请先暂停感知或结束对话，再试听。"
            else {
                preparing=true
                val ticket=LocalPlayback.request(context)
                scope.launch {
                    var temp:File?=null
                    try {
                        withContext(Dispatchers.IO){temp=clip.audition(context)}
                        check(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)&&!OperationGate.busy)
                        LocalPlayback.play(context,checkNotNull(temp),ticket,deleteAfter=true,label="声纹试听",sourceId=source)
                        temp=null
                    } catch(e:CancellationException){clip.pcm.fill(0);throw e}
                    catch(_:Exception){error="未能试听，请检查原音和播放设备后重试。"}
                    finally{temp?.delete();preparing=false}
                }
            }
        }){Text(if(playing)"停止试听" else if(preparing)"正在准备" else "试听片段")}
        Text("确认登记即表示已试听，确认只有此人清晰发言，并已取得本人同意。此段原音会保存在本机并上传豆包，用于声纹登记和后续比对，可能产生费用。")
        if(clip.person.revokedAt!=null)Text("本次将为此人重新登记，旧样本保持停用。")
        if(excluded)Text("此人物之前已排除。登记后仍不参与比对。")
        val issue=error.ifBlank{failure?.takeIf{it.sourceId==source}?.message.orEmpty()}
        if(issue.isNotEmpty())Text(issue,color=MaterialTheme.colorScheme.error)
    }},confirmButton={TextButton(enabled=heard&&!submitting&&!preparing,onClick={
        submitting=true
        LocalPlayback.interrupt()
        scope.launch {
            try {
                val scheduled=withContext(Dispatchers.IO){clip.register(context)}
                clip.pcm.fill(0)
                onSaved(scheduled)
            } catch(e:CancellationException){clip.pcm.fill(0);throw e}
            catch(_:Exception){error="登记未完成，请检查是否重复、人物或原音是否变化后重试。"}
            finally{submitting=false}
        }
    }){Text(if(submitting)"正在提交" else "确认登记")}},dismissButton={TextButton(enabled=!submitting,onClick=onClose){Text("取消")}})
}
