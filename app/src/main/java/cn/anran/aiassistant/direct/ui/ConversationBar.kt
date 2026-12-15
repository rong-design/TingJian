package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.*
import kotlinx.coroutines.delay
import kotlin.math.sqrt

internal fun CaptureView.bookmarkReady()=mode=="ACTIVE"&&receiving&&capturedSamples>0&&
    !inputRecovering&&!waitingForInputRelease&&!pausedConversation&&!logicalId.isNullOrBlank()&&!sessionId.isNullOrBlank()

internal enum class FinishCommand { END, STOP, NONE }

internal fun CaptureView.finishCommand():FinishCommand=when{
    mode=="PAUSED"&&pausedConversation&&pausedEndLogical!=null->FinishCommand.STOP
    logicalId!=null&&(mode=="ACTIVE"||mode=="OUTPUT_ISOLATED"||mode=="CALL_WAITING"||inputRecovering)->FinishCommand.END
    else->FinishCommand.NONE
}

@Composable internal fun ConversationBar(
    state:CaptureView,enabled:Boolean,expanded:Boolean,rows:List<Utterance>,onInspect:(Utterance)->Unit,
    onStart:()->Unit,onDirect:()->Unit,onPause:()->Unit,onResume:()->Unit,onEnd:()->Unit,onStop:()->Unit,
    onSystemAudioEnabled:()->Unit
){
    val context=LocalContext.current
    val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
    val logical=state.logicalId?:state.pausedEndLogical
    val sample by DirectSpeech.get(context).measurement.collectAsStateWithLifecycle()
    val speech by DirectSpeech.get(context).state.collectAsStateWithLifecycle()
    val latency=sample?.takeIf{it.generation==generation&&it.durationMs>=0&&it.wallAt>=0&&it.elapsedAt>=0}?.let{
        val current=state.mode=="ACTIVE"&&speech.connectedAt==it.wallAt&&speech.error==null
        (if(current)"建连 " else "上次建连 ")+it.durationMs+" ms"
    }
    val time=recordingTime(state.conversationSamples/16000)
    val notice=remember(logical,state.sessionId,generation){mutableStateOf<MomentNotice?>(null)}
    LaunchedEffect(notice.value){if(notice.value!=null){delay(if(notice.value?.saved==true)2000 else 3500);notice.value=null}}
    val feedback=notice.value
    val scheme=MaterialTheme.colorScheme
    val focus=remember{FocusRequester()}
    var restoreFocus by remember{mutableStateOf(false)}
    var settings by remember(logical,generation,enabled){mutableStateOf(false)}
    LaunchedEffect(settings,enabled){
        if(!settings&&enabled&&restoreFocus){
            withFrameNanos{}
            focus.requestFocus()
            restoreFocus=false
        }
    }
    val label=state.captureLabel()
    val active=state.bookmarkReady()
    Surface(shape=RoundedCornerShape(if(expanded)17.dp else 15.dp),color=scheme.primaryContainer){
        Row(Modifier.fillMaxWidth().heightIn(min=if(expanded)54.dp else 48.dp),verticalAlignment=Alignment.CenterVertically){
            BoxWithConstraints(Modifier.weight(1f).heightIn(min=if(expanded)54.dp else 48.dp).focusRequester(focus)
                .clickable(enabled=enabled,role=Role.Button,onClickLabel="打开对话设置"){restoreFocus=true;settings=true}
                .semantics{stateDescription=label}.padding(horizontal=8.dp),contentAlignment=Alignment.CenterStart){
                val fontScale=LocalDensity.current.fontScale
                val enough=maxWidth>=(if(time.length>5)237*fontScale else 193*fontScale).dp
                val meter=maxWidth>(if(time.length>5)132*fontScale else 94*fontScale).dp
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    if(meter)RecordingMeter(state)
                    if(logical==null)Text(label,Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelMedium)
                    else {
                        Column(Modifier.weight(1f,fill=!enough||!expanded)){
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                                if(meter)Box(Modifier.size(6.dp).background(if(active)Color(0xffd76153) else scheme.onSurfaceVariant,CircleShape))
                                Text(time,Modifier.horizontalScroll(rememberScrollState()),maxLines=1,softWrap=false,
                                    style=TimeTypography.copy(fontSize=if(expanded&&enough)23.sp else 15.sp,
                                        lineHeight=if(expanded&&enough)28.sp else 19.sp,fontWeight=FontWeight.SemiBold),color=scheme.onSurface)
                            }
                            if(!expanded||!enough)RecordingCaption(feedback,if(active)latency?:label else label)
                        }
                        if(enough&&expanded){
                            Spacer(Modifier.width(4.dp))
                            Box(Modifier.weight(1f),contentAlignment=Alignment.CenterEnd){
                                RecordingCaption(feedback,if(active&&speech.error==null)speech.label else if(active)"转写异常" else label)
                            }
                        }
                    }
                }
            }
            if(logical!=null){
                VerticalDivider(Modifier.height(28.dp),color=scheme.primary.copy(alpha=.22f))
                MarkMeetingMoment(state,generation,enabled,notice)
            }
        }
    }
    if(settings&&enabled){
        val end=state.finishCommand()
        val canPause=state.inputRecovering||state.mode in setOf("ACTIVE","MONITORING","WAKE_STANDBY","CALL_WAITING","OUTPUT_ISOLATED","OUTPUT_STOPPING")
        val canResume=state.mode=="PAUSED"
        val canBegin=!state.inputRecovering&&state.mode in setOf("OFF","AUDIO_INTERRUPTED")
        fun dispatch(action:()->Unit){
            if(!settings)return
            settings=false
            val current=CaptureStatus.state.value
            if(current.mode==state.mode&&(current.logicalId?:current.pausedEndLogical)==logical)action()
        }
        RecorderSettingsSheet(state,generation,onClose={settings=false},onSystemAudioEnabled=onSystemAudioEnabled,header={
            if(logical!=null)Surface(shape=RoundedCornerShape(16.dp),color=scheme.primaryContainer){
                Row(Modifier.fillMaxWidth().padding(horizontal=10.dp).heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    RecordingMeter(state)
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        Text(time,style=TimeTypography.copy(fontSize=19.sp,lineHeight=24.sp))
                        Text(label,style=MaterialTheme.typography.labelMedium)
                    }
                    val store=remember(context){LocalStore.get(context)}
                    val segments by remember(store,logical){store.business().segments(logical)}.collectAsStateWithLifecycle(emptyList())
                    LiveBookmarks(logical,generation,segments,canResume,onPlay={settings=false})
                }
            }
        },extras={
            latency?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=scheme.onSurfaceVariant)}
            if(logical!=null){
                Text(speech.error?:speech.label,style=MaterialTheme.typography.bodySmall,
                    color=if(speech.error==null)scheme.onSurfaceVariant else scheme.error)
                SessionFocusAction(logical)
                val recent=remember(rows,state.sessionId){rows.asReversed().filter{
                    it.recordingId==state.sessionId&&it.final&&!it.hidden&&TranscriptReducer.hasAudioAnchor(it)
                }.distinctBy{it.startSample/16000}.take(3).asReversed()}
                if(recent.isNotEmpty())Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
                    Text("最近原话",style=MaterialTheme.typography.labelSmall)
                    for(turn in recent)if(turn.endSample<=state.capturedSamples)TextButton(onClick={settings=false;onInspect(turn)}){
                        Text(recordingTime(((state.conversationSamples-state.capturedSamples).coerceAtLeast(0)+turn.startSample)/16000))
                    }
                }
            }
            if(end==FinishCommand.END&&state.automaticListening)TextButton(onClick={dispatch(onStop)}){Text(state.stopLabel())}
            if(end==FinishCommand.STOP&&state.automaticListening)Text("暂停中结束将同时关闭智能感知。",style=MaterialTheme.typography.bodySmall)
        }){
            if(canBegin)TextButton(onClick={dispatch(onStart)}){Text(START_SENSING)}
            if(canBegin||state.mode in setOf("MONITORING","WAKE_STANDBY"))TextButton(onClick={dispatch(onDirect)}){Text(DIRECT_CONVERSATION)}
            Row(Modifier.fillMaxWidth().padding(vertical=5.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                if(canPause||canResume)FilledTonalButton(modifier=Modifier.weight(1f).heightIn(min=52.dp),
                    contentPadding=PaddingValues(6.dp),shape=RoundedCornerShape(16.dp),onClick={dispatch(if(canResume)onResume else onPause)}){
                    Icon(JournalIcons[if(canResume)"Play" else "Pause"],null,Modifier.size(18.dp))
                    Text(if(logical!=null&&canResume)"继续" else if(logical!=null)"暂停" else state.pauseActionLabel())
                }
                if(end!=FinishCommand.NONE)Button(modifier=Modifier.weight(1f).heightIn(min=52.dp),
                    contentPadding=PaddingValues(6.dp),shape=RoundedCornerShape(16.dp),
                    colors=ButtonDefaults.buttonColors(containerColor=scheme.error,contentColor=scheme.onError),
                    onClick={dispatch(if(end==FinishCommand.END)onEnd else onStop)}){
                    Icon(JournalIcons["Square"],null,Modifier.size(18.dp))
                    Text("结束对话")
                }else if(state.mode!="OFF"&&state.mode!="STOPPING")OutlinedButton(onClick={dispatch(onStop)},modifier=Modifier.weight(1f)){
                    Text(state.stopLabel())
                }
            }
        }
    }
}

@Composable private fun RecordingCaption(feedback:MomentNotice?,fallback:String){
    Text(feedback?.text?:fallback,if(feedback!=null)Modifier.semantics{liveRegion=LiveRegionMode.Polite} else Modifier,
        style=MaterialTheme.typography.labelSmall,maxLines=if(feedback!=null)2 else 1,overflow=TextOverflow.Ellipsis,
        color=if(feedback?.saved==false)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
}

@Composable private fun RecordingMeter(state:CaptureView){
    val color=MaterialTheme.colorScheme.primary
    val samples=remember(state.sessionId){mutableStateListOf<Float>()}
    val active=state.bookmarkReady()&&!LocalReducedMotion.current
    if(active)LaunchedEffect(state.capturedSamples/1600){
        if(samples.size>=6)samples.removeAt(0)
        samples.add(sqrt(state.inputLevel.coerceIn(0f,1f)))
    }
    Canvas(Modifier.size(26.dp,21.dp)){
        for(i in 0..5){
            val level=if(active)samples.getOrNull(i+samples.size-6)?:0f else 0f
            val height=(1.5.dp.toPx()+level*size.height*.43f).coerceAtMost(center.y)
            val x=(i+.5f)*size.width/6
            drawLine(color,Offset(x,center.y-height),Offset(x,center.y+height),strokeWidth=2.dp.toPx(),cap=StrokeCap.Round)
        }
    }
}
