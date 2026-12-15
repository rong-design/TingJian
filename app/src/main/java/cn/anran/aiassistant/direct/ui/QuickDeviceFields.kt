package cn.anran.aiassistant.direct.ui

import android.media.AudioManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*

internal data class OutputChoiceConfirmation(val device: OutputChoice, val epoch: Long, val service: String?)

@Composable
internal fun QuickDeviceFields(
    capture:CaptureView, generation:Long, open:QuickSelectionField?, enabled:Boolean=true,
    onExpand:(QuickSelectionField)->Unit, onSystemAudioEnabled:()->Unit, showAudition:Boolean=false,
    separatePage:Boolean=false, rowModifier:(QuickSelectionField)->Modifier={Modifier}, compact:Boolean=false,
) {
    val context=LocalContext.current
    val registry=remember(context){runCatching{AudioDeviceState.get(context)}.getOrNull()}
    LaunchedEffect(registry,open){if(open==QuickSelectionField.OUTPUT)registry?.refresh()}
    val devices=registry?.state?.collectAsStateWithLifecycle()?.value
    val manager=remember(context){context.getSystemService(AudioManager::class.java)}
    val (inputs,scanError)=rememberInputChoices(manager)
    val preferredKey=remember(inputs,devices){
        runCatching{InputPriorityPolicy.choose(devices?.inputKey?:InputPolicy.SYSTEM,registry?.inputPriorities().orEmpty(),inputs)}.getOrNull()
    }
    val preferredLabel=inputs.firstOrNull{it.key==preferredKey}?.label?:"等待设备"
    val input=if(capture.receiving && capture.input.isNotBlank() && capture.input!="—")capture.input else preferredLabel
    val systemAudio=rememberSystemAudioSelected(generation)
    val actualInput=input.replace("手机内置麦克风","手机麦克风")
    val inputSummary=if(systemAudio)"$actualInput + 系统声音" else actualInput
    val output=devices?.reminderOutput?.label?:"仅文字提醒"
    val service=if(capture.mode=="OFF")null else CaptureStatus.service.get()
    val selectable=enabled&&devices?.generation==generation
    val outputEnabled=selectable && devices?.error==null &&
        canSelectTemporaryOutput(capture,service,CaptureStatus.service.get(),CaptureStatus.owner.get())
    var error by remember(generation,open){mutableStateOf<String?>(null)}
    var bluetooth by remember(generation,open){mutableStateOf<OutputChoiceConfirmation?>(null)}
    fun choose(field:QuickSelectionField,action:()->Unit){
        error=runCatching(action).exceptionOrNull()?.let{"选项未保存，请重新选择。"}
        if(error==null)onExpand(field)
    }
    val ink=MaterialTheme.colorScheme.onSurface
    if(compact){
        val home=capture.logicalId==null&&capture.pausedEndLogical==null
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(16.dp,if(home)Alignment.CenterHorizontally else Alignment.Start)){
            CompactDeviceChoice(QuickSelectionField.INPUT,inputSummary,Modifier.weight(1f,false),enabled,home,onExpand)
            CompactDeviceChoice(QuickSelectionField.OUTPUT,output,Modifier.weight(1f,false),enabled,home,onExpand)
        }
        return
    }
    if(!separatePage||open==null)QuickSelectionButton(QuickSelectionField.INPUT,inputSummary,open==QuickSelectionField.INPUT,ink,
        rowModifier(QuickSelectionField.INPUT).fillMaxWidth(),enabled){onExpand(QuickSelectionField.INPUT)}
    if(open==QuickSelectionField.INPUT){
        Column(Modifier.fillMaxWidth().padding(horizontal=8.dp)){
            (scanError?:if(registry==null)"暂时无法读取录音设备" else null)?.let{Text(it,color=MaterialTheme.colorScheme.error)}
            for(item in inputs.filter{it.key!=InputPolicy.SYSTEM}) QuickDeviceOption(item.label,
                devices?.inputKey==item.key||(devices?.inputKey==InputPolicy.SYSTEM&&preferredKey==item.key),selectable){
                choose(QuickSelectionField.INPUT){checkNotNull(registry).input(item.key,generation)}
            }
            registry?.inputPriorities().orEmpty().filter { saved -> inputs.none { it.key==saved.key } }.forEach { saved ->
                QuickDeviceOption("${saved.label} · 未连接",devices?.inputKey==saved.key,false){}
            }
            SystemAudioOption(generation,systemAudio,compact=true,onSystemAudioEnabled=onSystemAudioEnabled)
            error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        }
    }
    if(!separatePage||open==null){
        QuickSelectionButton(QuickSelectionField.OUTPUT,output,open==QuickSelectionField.OUTPUT,ink,
            rowModifier(QuickSelectionField.OUTPUT).fillMaxWidth(),enabled){onExpand(QuickSelectionField.OUTPUT)}
        reminderMediaBlock(devices?.reminderOutput!=null)?.let{Text("$it，保留文字提醒",style=MaterialTheme.typography.bodySmall)}
    }
    if(open==QuickSelectionField.OUTPUT){
        Column(Modifier.fillMaxWidth().padding(horizontal=8.dp)){
            fun select(key:String,headset:Boolean=false,epoch:Long?=devices?.routeEpoch,owner:String?=service)=choose(QuickSelectionField.OUTPUT){
                checkNotNull(registry).selectTemporaryOutput(key,generation,owner,headset,epoch)
            }
            QuickDeviceOption("仅文字提醒",devices?.reminderOutput==null,outputEnabled){select(OutputPreferencePolicy.TEXT_ONLY)}
            for(item in devices?.temporaryOutputChoices.orEmpty()){
                QuickDeviceOption(if(item.key==OutputRoutePolicy.SPEAKER)"手机扬声器（会外放）"else item.label,
                    (devices?.temporaryOutputKey ?: devices?.reminderOutput?.key)==item.key,outputEnabled){
                    if(item.key in devices?.unclassifiedBluetoothKeys.orEmpty()&&devices!=null)
                        bluetooth=OutputChoiceConfirmation(item,devices.routeEpoch,service)
                    else select(item.key)
                }
            }
            devices?.remembered?.firstOrNull{it.key==devices.defaultOutput&&devices.choices.none{choice->choice.key==it.key}}?.let {
                QuickDeviceOption("${it.label} · 未连接",false,false){}
            }
            bluetooth?.let{choice->BluetoothOutputConfirmation(choice.device.label,false,{bluetooth=null}){headset->
                bluetooth=null
                select(choice.device.key,headset,choice.epoch,choice.service)
            }}
            if(showAudition && devices!=null)OutputAuditionControl(devices,compact=true)
            else devices?.error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
            if(registry==null)Text("暂时无法读取播放设备，提醒仅显示文字。",style=MaterialTheme.typography.bodySmall)
            error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        }
    }

}

@Composable internal fun BluetoothOutputConfirmation(label:String,default:Boolean,dismiss:()->Unit,select:(Boolean)->Unit){
    AlertDialog(onDismissRequest=dismiss,title={Text("确认蓝牙设备类型")},
        text={DialogText("$label。选为耳机后，智能感知开始和结束时可在该设备播放提示音。")},
        confirmButton={TextButton(onClick={select(true)}){Text(if(default)"设为默认耳机"else "用作耳机")}},
        dismissButton={TextButton(onClick={select(false)}){Text(if(default)"设为默认音频"else "用作其他音频设备")}})
}

@Composable private fun QuickDeviceOption(label:String,selected:Boolean,enabled:Boolean,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp)
        .selectable(selected,enabled=enabled,role=Role.RadioButton,onClick=onClick).padding(horizontal=8.dp,vertical=5.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium.copy(fontSize=15.sp,lineHeight=22.sp),
            color=LocalContentColor.current.copy(alpha=if(enabled)1f else .5f))
        if(selected)Icon(JournalIcons["Check"],null,Modifier.size(18.dp),tint=MaterialTheme.colorScheme.primary)
    }
}
