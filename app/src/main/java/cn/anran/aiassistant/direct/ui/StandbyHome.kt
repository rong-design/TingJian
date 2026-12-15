package cn.anran.aiassistant.direct.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ShowChart
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.identity.SessionParticipants

internal fun canShowStandby(state:CaptureView, microphoneOwner:String?) =
    state.mode=="OFF"&&!state.inputRecovering&&!state.receiving&&state.logicalId==null&&
        state.sessionId==null&&state.outputSourceRecording==null&&microphoneOwner==null

@Composable internal fun StandbyCloudStatus(generation:Long) {
    val context=LocalContext.current
    val measured by DirectSpeech.get(context).measurement.collectAsStateWithLifecycle()
    val sample=measured?.takeIf { it.generation==generation&&it.durationMs>=0&&it.wallAt>=0&&it.elapsedAt>=0 }
    val text=sample?.let { "上次云建连 · ${it.durationMs} ms" } ?: "上次云建连 · 暂无"
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Outlined.ShowChart,null,Modifier.size(16.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal enum class QuickSelectionField(val title:String,val icon:ImageVector) {
    INPUT("录音输入",JournalIcons["Mic"]), OUTPUT("提醒输出",JournalIcons["Headphones"])
}

@Composable internal fun QuickSelectionButton(field:QuickSelectionField,value:String,open:Boolean,ink:Color,modifier:Modifier,enabled:Boolean=true,onClick:()->Unit) {
    Box(modifier.semantics{stateDescription=if(open)"已展开" else "已收起"}){
        SettingRow(field.title,value,field.icon,enabled=enabled,onClick=onClick)
    }
}

@Composable internal fun CompactDeviceChoice(
    field:QuickSelectionField,value:String,modifier:Modifier,enabled:Boolean,home:Boolean,onExpand:(QuickSelectionField)->Unit
){
    val scheme=MaterialTheme.colorScheme
    val icon=when{
        field==QuickSelectionField.INPUT&&value.startsWith("手机")->"Smartphone"
        field==QuickSelectionField.INPUT->"Mic"
        value=="仅文字提醒"->"MessageCircle"
        else->"Headphones"
    }
    Row(modifier.heightIn(min=48.dp).clickable(enabled=enabled,role=Role.Button,onClickLabel="选择${field.title}"){onExpand(field)},
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
        Box(if(home)Modifier.size(27.dp).background(scheme.primaryContainer,RoundedCornerShape(10.dp)) else Modifier.size(20.dp),
            contentAlignment=Alignment.Center){
            Icon(JournalIcons[icon],field.title,Modifier.size(if(home)16.dp else 18.dp),tint=scheme.onPrimaryContainer)
        }
        Text(value,Modifier.weight(1f,fill=false),maxLines=if(LocalDensity.current.fontScale>1.3f)2 else 1,
            overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall.copy(fontSize=13.sp,lineHeight=18.sp))
        Icon(JournalIcons["ChevronDown"],null,Modifier.size(12.dp),tint=scheme.onSurfaceVariant)
    }
}

@Composable internal fun ConversationChoice(person:Boolean,caption:String,click:()->Unit){
    val label=if(person)"识别人员" else "关联项目"
    val scheme=MaterialTheme.colorScheme
    val selected=caption.isNotBlank()
    val tint=if(selected)scheme.primary else scheme.onSurfaceVariant
    Box(Modifier.heightIn(min=48.dp).clickable(role=Role.Button,onClickLabel=label,onClick=click),contentAlignment=Alignment.CenterStart){
        Row(Modifier.background(if(selected)scheme.primaryContainer else Color.Transparent,RoundedCornerShape(16.dp))
            .padding(horizontal=if(selected)8.dp else 2.dp,vertical=6.dp),
            horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically){
            Icon(JournalIcons[if(person)"UserRoundPlus" else "Folder"],null,Modifier.size(16.dp),tint=tint)
            Text(caption.ifBlank{label},color=tint,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall.copy(fontSize=13.sp))
        }
    }
}

@Composable internal fun ConversationChoices(logical:String?,generation:Long,settings:(()->Unit)?=null){
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(10.dp,if(settings==null)Alignment.Start else Alignment.CenterHorizontally)){
        Box(Modifier.weight(1f,fill=false)){ LiveParticipantPicker(logical,compact=true) }
        Box(Modifier.weight(1f,fill=false)){ ActiveProjectField(logical,generation,compact=true) }
        settings?.let { IconButton(onClick=it){Icon(JournalIcons["SlidersHorizontal"],"本场设置",Modifier.size(18.dp))} }
    }
}

@Composable internal fun ConversationDevices(capture:CaptureView,generation:Long,enabled:Boolean,onSystemAudioEnabled:()->Unit){
    var panel by remember(capture.logicalId,generation){mutableStateOf<QuickSelectionField?>(null)}
    QuickDeviceFields(capture,generation,null,enabled,onExpand={panel=it},onSystemAudioEnabled=onSystemAudioEnabled,compact=true)
    panel?.let{field->
        WorkbenchBottomPanel(field.title,onClose={panel=null}){
            QuickDeviceFields(capture,generation,field,enabled,onExpand={panel=null},onSystemAudioEnabled=onSystemAudioEnabled,
                separatePage=true,showAudition=true)
        }
    }
}

@Composable internal fun selectedForMemory(logical:String?,generation:Long):Set<String>{
    val c=LocalContext.current.applicationContext
    val prefs=remember(c){c.getSharedPreferences("settings",0)}
    var extras by remember(logical,generation){mutableStateOf(SessionParticipants.extras(c,logical))}
    DisposableEffect(prefs,logical,generation){
        fun update(){extras=if(prefs.getLong("generation",0)==generation)SessionParticipants.extras(c,logical)else emptySet()}
        val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,key->
            if(SessionParticipants.affectsSelection(c,logical,key))update()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        update()
        onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }
    return extras
}

@Composable internal fun StandbyHome(
    generation:Long, people:List<Person>, state:CaptureView, starting:Boolean,
    onListen:()->Unit,onDirect:()->Unit,onHistory:()->Unit,onRecent:(String)->Unit,
    onSystemAudioEnabled:()->Unit,onWakeSettings:()->Unit,
    onStopSensing:(()->Unit)?=null,onPauseSensing:(()->Unit)?=null,
    wake:@Composable ()->Unit={},
) {
    val context=LocalContext.current
    val scheme=MaterialTheme.colorScheme
    val monitoring=state.mode=="MONITORING"
    val wakeOnly=state.mode=="WAKE_STANDBY"
    val ready=!starting&&!state.inputRecovering&&!state.waitingForInputRelease&&(!wakeOnly||state.receiving)
    var settings by remember(generation,state.mode){mutableStateOf(false)}
    val selected=selectedForMemory(null,generation)
    val permitted=remember(people,selected){people.filter{it.id in selected&&!it.deleted&&it.revokedAt==null&&it.mergedInto==null}.map{it.id}}
    BoxWithConstraints(Modifier.fillMaxSize()){
        val edge=if(maxWidth<350.dp)16.dp else 22.dp
        val artHeight=(maxHeight*.48f).coerceIn(178.dp,376.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())){
            Box(Modifier.fillMaxWidth().height(artHeight)){
                LandscapeArt(Modifier.matchParentSize())
                Row(Modifier.fillMaxWidth().padding(start=edge,end=edge,top=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text("听见",Modifier.semantics{heading()},style=MaterialTheme.typography.titleLarge.copy(
                        fontSize=25.sp,fontWeight=FontWeight.SemiBold,letterSpacing=2.sp))
                    ScenePicker()
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.heightIn(min=48.dp).toggleable(monitoring,enabled=ready&&(!monitoring||onStopSensing!=null),
                        role=Role.Switch,onValueChange={if(it)onListen()else onStopSensing?.invoke()}),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        Text("智能感知",style=MaterialTheme.typography.labelMedium)
                        val offset by animateFloatAsState(if(monitoring)1f else 0f,
                            tween(if(LocalReducedMotion.current)0 else 180),label="智能感知")
                        Box(Modifier.size(40.dp,24.dp).background(if(monitoring)scheme.primary else scheme.onSurfaceVariant.copy(alpha=.48f),CircleShape).padding(3.dp)){
                            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset((16*offset).dp.roundToPx(),0) }.size(18.dp).background(Color.White,CircleShape))
                        }
                    }
                }
                if(monitoring||wakeOnly||starting)Surface(Modifier.align(Alignment.BottomStart).padding(horizontal=edge,vertical=8.dp),
                    shape=RoundedCornerShape(16.dp),color=scheme.background.copy(alpha=.87f)){
                    Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
                        Icon(JournalIcons["AudioLines"],null,Modifier.size(18.dp),tint=scheme.primary)
                        Text(when{
                            starting->"正在准备麦克风"
                            state.inputRecovering->"正在恢复录音设备"
                            monitoring&&state.receiving->"等你开口"
                            else->state.captureLabel()
                        },Modifier.padding(start=8.dp),style=MaterialTheme.typography.titleSmall)
                    }
                }
            }
            HorizontalDivider(color=scheme.outlineVariant)
            Column(Modifier.fillMaxWidth().padding(horizontal=edge).padding(bottom=12.dp)){
                ConversationDevices(state,generation,!starting,onSystemAudioEnabled)
                StartConversationButton(starting,ready,onDirect)
                ConversationChoices(null,generation){settings=true}
                state.error?.let{Text(it,color=scheme.error)}
                state.warning?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=scheme.onSurfaceVariant)}
                if(state.wakeUnavailable)TextButton(onClick=onWakeSettings){Text("小听待命暂不可用 · 打开设置")}
                else if(state.wakeReady&&state.receiving&&(wakeOnly||monitoring))TextButton(onClick=onWakeSettings){
                    Text("可以说「小听小听」并接着提问",style=MaterialTheme.typography.bodySmall)
                }
                wake()
                Spacer(Modifier.height(10.dp))
                MemoryHome(permitted,onHistory)
            }
        }
    }
    if(settings)RecorderSettingsSheet(state,generation,{settings=false},onSystemAudioEnabled,extras={
        StandbyCloudStatus(generation)
        val recent by remember(context,generation){LocalStore.get(context).business().recentCompletedConversations()}.collectAsStateWithLifecycle(null)
        if(!recent.isNullOrEmpty()){
            Text("最近会话",style=MaterialTheme.typography.labelLarge)
            recent.orEmpty().forEach{row->
                TextButton(onClick={settings=false;onRecent(row.recordingId)}){
                    Text(HistoryTitlePolicy.display(row.title,row.startedAt),maxLines=1,overflow=TextOverflow.Ellipsis)
                }
            }
        }
        TextButton(onClick={settings=false;onWakeSettings()}){Text("小听与设备设置")}
    }){
        if(monitoring||wakeOnly)ActionRow{
            onPauseSensing?.let{pause->OutlinedButton(onClick={settings=false;pause()}){Text(state.pauseActionLabel())}}
            onStopSensing?.let{stop->TextButton(onClick={settings=false;stop()}){Text(state.stopLabel())}}
        }
    }
}

@Composable private fun StartConversationButton(starting:Boolean,ready:Boolean,onDirect:()->Unit){
    val interaction=remember{MutableInteractionSource()}
    val pressed by interaction.collectIsPressedAsState()
    val reduced=LocalReducedMotion.current
    val scale by animateFloatAsState(if(pressed&&!reduced).982f else 1f,tween(125),label="开始对话")
    val dark=LocalDarkAppearance.current
    val gradient=Brush.horizontalGradient(if(dark)listOf(Color(0xff8eb8e3),Color(0xffb1d5f5)) else listOf(Color(0xff15395b),Color(0xff315d85)))
    val ink=if(dark)Color(0xff102943) else Color.White
    Box(Modifier.fillMaxWidth().padding(top=4.dp,bottom=6.dp).graphicsLayer{scaleX=scale;scaleY=scale;alpha=if(ready)1f else .65f}){
        Surface(enabled=ready,onClick=onDirect,interactionSource=interaction,shape=RoundedCornerShape(19.dp),color=Color.Transparent,shadowElevation=if(ready)4.dp else 0.dp){
            Row(Modifier.fillMaxWidth().background(gradient).heightIn(min=58.dp).padding(10.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp,Alignment.CenterHorizontally)){
                Icon(JournalIcons["AudioLines"],null,Modifier.size(25.dp),tint=ink)
                Text(if(starting)"正在准备录音" else "开始对话",color=ink,
                    style=MaterialTheme.typography.titleMedium.copy(fontSize=18.sp,letterSpacing=2.sp))
            }
        }
    }
}
