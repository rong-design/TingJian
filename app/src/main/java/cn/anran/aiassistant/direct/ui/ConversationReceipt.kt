package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.diagnostics.AudioInventory
import cn.anran.aiassistant.direct.identity.readingSpeakers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Observe a transition on the conversation page only. This is never restored as a command. */
internal data class ReceiptWatch(val pending:String?=null,val finished:String?=null,val latest:String?=null) {
    fun move(logical:String?,mode:String,recording:String?=null):ReceiptWatch=when{
        logical!=null&&mode in setOf("ACTIVE","OUTPUT_ISOLATED","PAUSED","CALL_WAITING")->ReceiptWatch(pending=logical,latest=recording?:latest.takeIf{logical==pending})
        logical==null&&mode in setOf("OFF","MONITORING","WAKE_STANDBY")->ReceiptWatch(finished=pending?:finished,latest=latest)
        mode in setOf("OUTPUT_STOPPING","STOPPING")->this
        else->ReceiptWatch()
    }
}

internal data class ReceiptTarget(val logical:String,val latest:String?,val close:()->Unit)

@Composable internal fun rememberConversationReceipt(visible:Boolean,logical:String?,mode:String,generation:Long,recording:String?):ReceiptTarget?{
    var watch by remember(visible,generation){mutableStateOf(ReceiptWatch())}
    if(!visible)return null
    val next=watch.move(logical,mode,recording)
    SideEffect{if(watch!=next)watch=next}
    return next.finished?.takeIf{logical==null&&mode in setOf("OFF","MONITORING","WAKE_STANDBY")}?.let{
        ReceiptTarget(it,next.latest){watch=ReceiptWatch()}
    }
}

internal enum class SealState { WAITING, VERIFIED, INCOMPLETE }

internal fun receiptState(logical:String,rows:List<Recording>,latest:String?=null,present:(Recording)->Boolean):SealState{
    if(rows.isEmpty()||rows.any{it.endedAt==null}||latest!=null&&rows.none{it.id==latest})return SealState.WAITING
    if(rows.any{it.logicalId.ifBlank{it.id}!=logical||it.endReason.startsWith("VOICE_SAMPLE")||it.samples<0}||
        rows.none{it.samples>0}||rows.last().endReason !in setOf("MONITOR_STOPPED","USER_ENDED","AUTO_SILENCE","PAUSED")||
        rows.any{!present(it)})return SealState.INCOMPLETE
    return SealState.VERIFIED
}

@Composable internal fun ConversationReceipt(target:ReceiptTarget,generation:Long,people:List<Person>,onHistory:(String)->Unit){
    val app=LocalContext.current.applicationContext
    val logical=target.logical
    val store=remember(app){LocalStore.get(app)}
    val scheme=MaterialTheme.colorScheme
    val receipt by key(logical,generation,target.latest){remember(store,logical,generation,target.latest){
        store.business().segments(logical).map{rows->
            val state=receiptState(logical,rows,target.latest){record->
                val image=AudioInventory.inspect(AudioRecoveries.root(app),File(record.path))
                image.code=="STRUCTURE_VALID"&&image.samples==record.samples
            }
            if(AudioRecoveries.generation(app)==generation)state to rows else SealState.INCOMPLETE to emptyList()
        }.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(null)}
    val rows=receipt?.second.orEmpty()
    val state=receipt?.first?:SealState.WAITING
    val saved=state==SealState.VERIFIED
    val reading by rememberSpeakerSnapshot(logical.takeIf{saved},generation)
    val confirmed=remember(reading,people){
        readingSpeakers(reading?.snapshot?.decisions.orEmpty(),people).values
            .filter{it.counted&&!it.provisional&&it.identity!=null}.distinctBy{it.identity}.joinToString("、"){it.name}
    }
    val stats=remember(rows,confirmed){
        val start=rows.firstOrNull()?.let{Instant.ofEpochMilli(it.startedAt).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))}
        listOfNotNull(start?.plus(" 开始"),recordingTime(rows.sumOf{it.samples}/16000),confirmed.ifBlank{null}).joinToString(" · ")
    }
    val speech=remember(app){DirectSpeech.get(app)}
    val progress by speech.state.collectAsStateWithLifecycle()
    val pending=remember(rows,reading,progress){speech.pendingTranscriptRecordings(false)}
    val stalled=remember(rows,reading,progress){speech.stalledRecordings()}
    BackHandler(onBack=target.close)
    BoxWithConstraints(Modifier.fillMaxSize()){
        val picture=(maxHeight*.32f).coerceIn(135.dp,280.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally){
            Box(Modifier.fillMaxWidth().height(picture)){
                LandscapeArt(Modifier.matchParentSize())
                Row(Modifier.fillMaxWidth().padding(horizontal=18.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically){
                    Text("听见",Modifier.weight(1f),style=MaterialTheme.typography.headlineSmall)
                    IconButton(onClick=target.close){Icon(Icons.Outlined.Close,"完成")}
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal=22.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.spacedBy(12.dp)){
                if(state==SealState.WAITING)CircularProgressIndicator(Modifier.size(32.dp),strokeWidth=2.dp)
                else Icon(if(saved)Icons.Outlined.Check else Icons.Outlined.Info,null,
                    Modifier.size(46.dp).background(scheme.primaryContainer,CircleShape).padding(10.dp),
                    tint=if(saved)scheme.primary else scheme.error)
                Text(when(state){
                    SealState.VERIFIED->"已为你记下。"
                    SealState.WAITING->"正在核对本地保存…"
                    SealState.INCOMPLETE->"原音保存待核对"
                },Modifier.semantics{heading();liveRegion=LiveRegionMode.Polite},textAlign=TextAlign.Center,
                    style=MaterialTheme.typography.headlineSmall.copy(fontFamily=FontFamily.Serif,fontSize=27.sp))
                if(saved){
                    Text(stats,textAlign=TextAlign.Center,style=MaterialTheme.typography.bodyMedium)
                    Text(when{
                        rows.any{it.id in stalled}->"原音已保存，转写有待核对的部分。"
                        rows.any{it.id in pending}->"原音已保存，转写仍在处理。"
                        else->"原音已保存，可在对话中查看转写状态。"
                    },color=scheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
                    MemoryEnd(logical)
                }else if(state==SealState.INCOMPLETE){
                    Text("请在历史中检查转写和各段原音。",color=scheme.onSurfaceVariant)
                }
                Button(onClick=target.close,modifier=Modifier.fillMaxWidth().heightIn(min=52.dp),shape=RoundedCornerShape(18.dp)){
                    Text("完成")
                }
                rows.firstOrNull()?.let{record->
                    OutlinedButton(onClick={target.close();onHistory(record.id)},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){
                        Text("查看对话")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}
