package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.readingSpeakers

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.sheets.LibraryContext
import cn.anran.aiassistant.direct.sheets.LibraryCitations
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.VoiceSuggestions
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import cn.anran.aiassistant.direct.domain.PersonContextRepository
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import cn.anran.aiassistant.direct.strategy.LiveAnalysis
import cn.anran.aiassistant.direct.strategy.LiveEvidence
import cn.anran.aiassistant.direct.strategy.LivePoint
import cn.anran.aiassistant.direct.strategy.LiveSourceOrigin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

val WorkbenchLabels=listOf("对话","历史","任务","人物","我的")
private val workbenchIcons=listOf("AudioLines","History","CircleCheckBig","UsersRound","UserRound").map(JournalIcons::get)

@Composable private fun HistorySectionSwitch(section:MutableState<Boolean>){
 val project=section.value
 val next=if(project)"对话" else "项目"
 Row(Modifier.heightIn(min=48.dp).clickable(role=Role.Button,onClickLabel="切换到"+next){section.value=!section.value}
  .semantics{heading()}.padding(start=2.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically,
  horizontalArrangement=Arrangement.spacedBy(4.dp)){
  Text(if(project)"项目" else "对话",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold,maxLines=1,
   overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f,fill=false))
  Icon(JournalIcons["ChevronsUpDown"],null,Modifier.size(19.dp),tint=MaterialTheme.colorScheme.primary)
 }
}

private val LocalHeaderAction = staticCompositionLocalOf<MutableState<(() -> Unit)?>?> { null }
internal val LocalPanelCount = staticCompositionLocalOf<MutableIntState?> { null }

@Composable internal fun HistoryHeaderAction(action: (() -> Unit)?) {
 val slot = LocalHeaderAction.current ?: return
 val latest by rememberUpdatedState(action)
 DisposableEffect(slot, action != null) {
  val callback: (() -> Unit)? = if (action == null) null else ({ latest?.invoke(); Unit })
  slot.value = callback
  onDispose { if (slot.value === callback) slot.value = null }
 }
}

@Composable private fun WorkbenchTabs(page:Int, active:Boolean, onPage:(Int)->Unit) {
 val reduced=LocalReducedMotion.current
 Column(Modifier.navigationBarsPadding()) {
  HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
  BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical=5.dp)) {
   val width=maxWidth / WorkbenchLabels.size
   val indicator=minOf(50.dp,width-4.dp)
   val target=width*page+(width-indicator)/2
   val left by animateDpAsState(target,tween(if(reduced)0 else 400),label="入口")
   val extra=minOf(10.dp,kotlin.math.abs((target-left).value).dp*.16f)
   Box(Modifier.offset { androidx.compose.ui.unit.IntOffset((left-extra/2).roundToPx(),1.dp.roundToPx()) }.size(indicator+extra,30.dp)
     .background(MaterialTheme.colorScheme.primaryContainer,RoundedCornerShape(18.dp)))
   Row(Modifier.fillMaxWidth().selectableGroup()) {
    WorkbenchLabels.forEachIndexed { i,label ->
     val color=if(page==i)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
     Column(Modifier.weight(1f).heightIn(min=54.dp).selectable(page==i,role=Role.Tab,onClick={onPage(i)}),
       horizontalAlignment=Alignment.CenterHorizontally){
      Box(Modifier.size(38.dp,32.dp),contentAlignment=Alignment.Center) {
       Icon(workbenchIcons[i],null,Modifier.size(22.dp),tint=color)
       if(i==0&&active)Box(Modifier.align(Alignment.TopEnd).padding(top=3.dp).size(7.dp)
        .background(if(LocalDarkAppearance.current) Color(0xfffd9984) else Color(0xffd76153),RoundedCornerShape(50)))
      }
      Text(label,color=color,style=MaterialTheme.typography.labelMedium,fontWeight=if(i==page)FontWeight.Bold else FontWeight.Normal)
     }
    }
   }
  }
 }
}

@Composable internal fun WorkbenchShell(page:Int,title:String,brand:Boolean,expandedRecorder:Boolean,showRecorder:Boolean,
 playing:Boolean,active:Boolean,navigation:MemoryNavigation,available:Boolean,memorySource:(HistoryFocus)->Unit,standby:Boolean=false,back:(()->Unit)?,onPage:(Int)->Unit,
 host:SnackbarHostState,depth:Int=0,recorderNotice:String?=null,historySection:MutableState<Boolean>?=null,
 recorder:@Composable (Boolean)->Unit,content:@Composable ()->Unit){
 val wakeDispatch=cn.anran.aiassistant.direct.cloud.WakeQuestionDispatch.app
 val answering by wakeDispatch.answering.collectAsStateWithLifecycle()
 val wakeListening by CaptureStatus.wakeListening.collectAsStateWithLifecycle()
 val wakeActions=rememberCoroutineScope()
 val window=LocalConfiguration.current
 val scale=LocalDensity.current.fontScale
 val navigationHeight=maxOf(62f,32+28*scale).dp
 val wide=window.screenWidthDp>=600||(window.screenWidthDp>=480&&window.screenHeightDp<480)||window.screenHeightDp<300
 val detail=depth>0&&page==1
 val header=remember(page,depth){mutableStateOf<(() -> Unit)?>(null)}
 val actionSlot=remember(page,depth,title){mutableStateOf<TitleAction?>(null)}
 val panels=remember{mutableIntStateOf(0)}
 val reduced=LocalReducedMotion.current
 val bgScale by animateFloatAsState(if(panels.intValue>0&&!reduced).986f else 1f,tween(if(reduced)0 else 300),label="面板背景")
 CompositionLocalProvider(LocalTitleAction provides actionSlot, LocalHeaderAction provides header, LocalPanelCount provides panels, LocalMemorySource provides memorySource){
 MemoryHost(navigation,page,detail,available){
 Scaffold(modifier=Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
  .graphicsLayer { scaleX=bgScale; scaleY=bgScale },containerColor=MaterialTheme.colorScheme.background,snackbarHost={SnackbarHost(host)},topBar={Column(Modifier.statusBarsPadding()){
  if((!brand&&!detail)||showRecorder)BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=3.dp)){
   val expanded=expandedRecorder&&!playing
   val separate=showRecorder&&(maxWidth<328.dp||depth>0||page==1||scale>1.35f||playing||detail||brand)
   val width=if(separate||expanded)maxWidth else minOf(maxWidth*.50f,216.dp)
   val animated by animateDpAsState(width,tween(if(reduced||wide||playing)0 else 360),label="录音条")
   Column(Modifier.align(Alignment.TopStart)) {
    if(!brand&&!detail)Row(Modifier.fillMaxWidth().heightIn(min=50.dp)
      .padding(end=if(showRecorder&&!separate)width else 0.dp),verticalAlignment=Alignment.CenterVertically){
     if(back!=null)IconButton(onClick=back){Icon(JournalIcons["ChevronLeft"],"返回上层",Modifier.size(22.dp))}
     if(historySection!=null)Box(Modifier.weight(1f).padding(start=6.dp)){HistorySectionSwitch(historySection)}
     else Text(title,style=if(depth==0)MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
      fontWeight=FontWeight.SemiBold,fontSize=if(depth==0)24.sp else 17.sp,lineHeight=if(depth==0)32.sp else 25.sp,
      maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f)
       .padding(start=if(back==null)10.dp else 0.dp).semantics{heading()})
     if(depth==0) {
      header.value?.let { action ->
       IconButton(onClick=action) {
        when(page){
         1->Icon(JournalIcons["Search"],"搜索")
         2->Icon(JournalIcons["Plus"],"新增任务")
         3->Icon(JournalIcons["UserRoundPlus"],"新增人物")
        }
       }
      }
     }
     if(page==1&&historySection?.value==false&&header.value!=null) {
      val deck=LocalDeck.current
      if(deck!=null)IconButton(onClick={deck.filter=null;deck.open(MemoryPage.ALBUM)}){
       Icon(JournalIcons["Heart"],"珍藏的声音",Modifier.size(20.dp))
      }
     }
     if(page==4)actionSlot.value?.let{ action->
      IconButton(onClick=action.invoke){Icon(action.icon,action.description,Modifier.size(21.dp))}
     }
    }

   }
   if(showRecorder)Box(Modifier.width(animated).align(Alignment.CenterEnd).padding(top=if(separate&&!brand&&!detail)50.dp else 0.dp)
      .background(MaterialTheme.colorScheme.background)) { recorder(expanded) }
  }
  if(answering!=null||wakeListening!=null)Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
   Text(if(answering!=null)"小听正在回答" else "小听正在听",Modifier.weight(1f)
    .semantics{liveRegion=LiveRegionMode.Polite},style=MaterialTheme.typography.labelLarge)
   answering?.let{permit->TextButton(onClick={wakeActions.launch(Dispatchers.IO){wakeDispatch.stopAnswer(permit)}}){Text("停止本次回答")}}
  }
  if(recorderNotice!=null)Text(
   recorderNotice,Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,bottom=6.dp)
    .semantics{liveRegion=LiveRegionMode.Polite},
   style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,
  )
 }},bottomBar={if(!wide&&!detail)WorkbenchTabs(page,active,onPage)}){padding->
  Row(Modifier.fillMaxSize().padding(padding).imePadding()){
   if(wide&&!detail)NavigationRail(containerColor=MaterialTheme.colorScheme.surface,modifier=Modifier.fillMaxHeight().verticalScroll(rememberScrollState())){WorkbenchLabels.forEachIndexed{i,label->NavigationRailItem(selected=page==i,onClick={onPage(i)},modifier=Modifier.heightIn(min=navigationHeight),icon={Icon(workbenchIcons[i],null)},label={Text(label,style=MaterialTheme.typography.labelMedium)})}}
   Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()){
    Box(Modifier.fillMaxSize().then(destinationMotion(page,250,shellMotionDepth(page,depth)))){content()}
   }
  }
 }
 }
 }
}

@Composable fun WorkbenchRecorder(state:CaptureView,enabled:Boolean=true,expanded:Boolean=false,rows:List<Utterance> = emptyList(),onInspect:(Utterance)->Unit={},onStart:()->Unit,onDirect:()->Unit,onPause:()->Unit,onResume:()->Unit,onEnd:()->Unit,onStop:()->Unit,onSystemAudioEnabled:()->Unit){
 val playback by LocalPlayback.state.collectAsStateWithLifecycle()
 if(playback.label.isNotBlank()){CompactOriginalPlayer(playback);return}
 ConversationBar(state,enabled,expanded,rows,onInspect,onStart,onDirect,onPause,onResume,onEnd,onStop,onSystemAudioEnabled)
}

@Composable internal fun CompactOriginalPlayer(playback:PlaybackView){
 var details by remember{mutableStateOf(false)}
 var restoreFocus by remember{mutableStateOf(false)}
 val detailsFocus=remember{FocusRequester()}
 val elapsed=(playback.positionMs-playback.startMs).coerceAtLeast(0)
 val duration=(playback.durationMs-playback.startMs).coerceAtLeast(1)
 val progress=(elapsed.toFloat()/duration).coerceIn(0f,1f)
 val timelineStart=playback.timelineStartMs?:0
 val positionText=recordingTime((timelineStart+elapsed)/1000)+" / "+recordingTime((timelineStart+duration)/1000)
 fun seek(fraction:Float){LocalPlayback.seek(playback.startMs+(duration*fraction.coerceIn(0f,1f)).toLong())}
 LaunchedEffect(details){
  if(!details&&restoreFocus){
   withFrameNanos{ }
   detailsFocus.requestFocus()
   restoreFocus=false
  }
 }
 Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(12.dp)){
  Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
   IconButton(onClick=LocalPlayback::togglePause){Icon(if(playback.playing)Icons.Outlined.Pause else Icons.Outlined.PlayArrow,if(playback.playing)"暂停播放" else "继续播放")}
   Column(Modifier.weight(1f).heightIn(min=48.dp).focusRequester(detailsFocus).semantics{
    progressBarRangeInfo=ProgressBarRangeInfo(progress,0f..1f)
    setProgress{seek(it);true}
   }.pointerInput(playback.startMs,duration){
    detectHorizontalDragGestures(onDragStart={if(size.width>0)seek(it.x/size.width)}){change,_->
     if(size.width>0)seek(change.position.x/size.width)
    }
   }.clickable(onClickLabel="调整播放进度和倍速"){restoreFocus=true;details=true},verticalArrangement=Arrangement.Center){
    Text("原音",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
    Text(positionText,style=MaterialTheme.typography.labelSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
    LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth().height(3.dp))
   }
   IconButton(onClick=LocalPlayback::interrupt){Icon(Icons.Outlined.Close,"停止播放")}
  }
 }
 if(details)WorkbenchBottomPanel("原音播放",onClose={details=false},centered=true,
  footer={close->TextButton(onClick=close){Text("关闭")}}){
  Text(playback.label,style=MaterialTheme.typography.bodyMedium)
  Slider(value=progress,onValueChange=::seek)
  ActionRow{listOf(0.5f,1f,1.5f,2f).forEach{rate->TextButton(onClick={LocalPlayback.speed(rate)}){Text("${rate}倍")}}}
 }
}

internal fun keepLiveTranscriptAwake(onLivePage:Boolean,state:CaptureView)=
 onLivePage && state.mode=="ACTIVE" && !state.inputRecovering && !state.waitingForInputRelease && !state.pausedConversation

@OptIn(ExperimentalFoundationApi::class)
@Composable fun ConversationWorkbench(state:CaptureView,rows:List<Utterance>,people:List<Person>,samples:List<VoiceSample>,conflicts:Set<String>,alerts:List<RuleAlert>,runs:List<AnalysisRun>,recordings:List<Recording>,segments:List<Recording>,onListen:()->Unit,onDirect:()->Unit,onWakeSettings:()->Unit,onWakeHistory:(String,Utterance?,Long?)->Unit,onSource:(String,String)->Unit,onVerifiedSource:(Utterance,Long)->Unit,onEdit:(Utterance)->Unit,onIdentity:(Utterance)->Unit,onDismiss:(RuleAlert)->Unit,
 onStopSensing:()->Unit,onPauseSensing:()->Unit,onSystemAudioEnabled:()->Unit,onHistory:()->Unit,onRules:()->Unit){
 val context=LocalContext.current;val revision by StrategyRepository.get(context).revisions.collectAsState();val background by PersonContextRepository.changes.collectAsState();foregroundElapsed()
 val cloud by DirectSpeech.get(context).state.collectAsState();val currentGeneration=context.getSharedPreferences("settings",0).getLong("generation",0)
 val wakeAnswer by CaptureStatus.localQuestion.collectAsStateWithLifecycle()
 val visibleWake=wakeAnswer?.takeIf{
  it.logicalId==state.logicalId&&state.mode in setOf("ACTIVE","MONITORING","WAKE_STANDBY")
 }
 if(state.mode in setOf("MONITORING","WAKE_STANDBY")&&!state.inputRecovering){
  StandbyHome(currentGeneration,people,state,false,onListen,onDirect,onHistory,{onSource(it,"")},
   onSystemAudioEnabled,onWakeSettings,onStopSensing,onPauseSensing){
    visibleWake?.let{WakeQuestionCard(it,onWakeHistory)}
   }
  return
 }
 val logical=cn.anran.aiassistant.direct.project.EvidenceScope.session(state)
 val active=logical!=null
 var selected by remember(logical){mutableStateOf<Utterance?>(null)}
 var task by remember(logical){mutableStateOf<Utterance?>(null)}
 var taskNotice by remember(logical){mutableStateOf<String?>(null)}
 val reading by rememberSpeakerSnapshot(logical,currentGeneration,live=true,liveWindow=rows)
 val speakerSnapshot=reading?.snapshot
 val liveSpeakers=remember(speakerSnapshot,people){readingSpeakers(speakerSnapshot?.decisions.orEmpty(),people)}
 val speakerRows=speakerSnapshot?.rowsById.orEmpty()
 // A newly received utterance can be displayed while the background reading pass catches up.
 val readingRows=reading?.takeIf{it.window==rows}?.visible?:rows
 fun speakerLabel(row:Utterance):String {
  if(!row.final)return ""
  val current=speakerRows[row.id]
  return if(current==row)liveSpeakers[row.id]?.name.orEmpty() else ""
 }
 val historyVisibility by LibraryAccess.visibility.collectAsStateWithLifecycle()
 val historyStatus by StrategyAnalysis.get(context).liveHistoryStatus.collectAsStateWithLifecycle()
 val livePrefs=conversationPreferences("cloud_ai","analysis_live")
 val liveAI=livePrefs.getBoolean("cloud_ai",false)&&livePrefs.getBoolean("analysis_live",true)
 val historyNotice=historyStatus?.takeIf{liveAI&&active&&it.logical==state.logicalId&&it.generation==currentGeneration&&it.visibility==historyVisibility}
  ?.notice?.message()
 var point by remember(logical){mutableStateOf<LivePoint?>(null)}
 var fullTranscript by remember(logical){mutableStateOf(false)}
 var sampleIssue by remember(logical,currentGeneration){mutableStateOf<String?>(null)}
 var sampleClip by remember(logical,currentGeneration){mutableStateOf<VoiceSuggestions.DetailClip?>(null)}

 val sampleReads=remember{Semaphore(1)}
 val sampleSegments=remember(segments){segments.associateBy{it.id}}
 val recent=remember(recordings,state.mode){
  if(state.mode !in setOf("OFF","MONITORING"))null else recordings
   .groupBy{it.logicalId.ifBlank{it.id}}.values
   .filter{group->group.all{it.endedAt!=null&&!it.endReason.startsWith("VOICE_SAMPLE")}&&group.any{it.samples>0}}
   .maxByOrNull{group->group.maxOf{it.startedAt}}?.minByOrNull{it.startedAt}
 }
 val recentTitle by key(recent?.id){
  remember(recent?.id){recent?.let{LocalStore.get(context).business().displayTitle(it.logicalId.ifBlank{it.id})}
   ?:kotlinx.coroutines.flow.flowOf("")}.collectAsState(initial="")
 }
 var points by remember(logical,revision,background,currentGeneration,historyVisibility){mutableStateOf<List<LivePoint>>(emptyList())}
 var checkedPointRows by remember(logical,revision,background,currentGeneration,historyVisibility){mutableStateOf<Map<String,Utterance>>(emptyMap())}
 val currentRows=remember(rows){rows.associateBy{it.id}}
 val wakeQuestion by CaptureStatus.localMeetingQuestion.collectAsStateWithLifecycle()
 val discussion by CaptureStatus.discussionLogical.collectAsStateWithLifecycle()
 val assistantReplies=rememberAssistantReplies(logical,currentGeneration)
 fun replyFor(row:Utterance)=assistantReplies[row.id]?.takeIf{it.sourceRevision==row.revision&&!row.hidden&&row.id !in conflicts}
 val recordedOffsets=remember(segments){conversationSampleOffsets(segments.map{it.id to it.samples})}
 fun timestamp(row:Utterance):String{
  if(!TranscriptReducer.hasAudioAnchor(row))return "未定位"
  val offset=if(row.recordingId==state.sessionId)(state.conversationSamples-state.capturedSamples).coerceAtLeast(0)
   else recordedOffsets[row.recordingId]?:return "未定位"
  return recordingTime((offset+row.startSample)/16000)
 }
 fun currentSource(p:LivePoint,evidence:LiveEvidence,source:Utterance?=currentRows[evidence.utteranceId]?:checkedPointRows[evidence.utteranceId])=source?.takeIf{row->
  val owner=runCatching{LiveAnalysis.origin(JSONObject(p.run.policy),evidence.sourceId)}.getOrNull()?.recording?:p.run.recordingId
  val text=if(evidence.sourceId==row.id)row.displayText else row.displayText.chunked(4000)
   .getOrNull(evidence.sourceId.substringAfter("#part:").toIntOrNull()?:-1)
  row.recordingId==owner&&row.revision==evidence.revision&&row.final&&!row.hidden&&text?.contains(evidence.quote)==true
 }
 LaunchedEffect(logical,runs,currentRows,revision,background,active,currentGeneration,historyVisibility){
  val snapshot=if(!active)emptyList<LivePoint>() to emptyMap<String,Utterance>() else withContext(Dispatchers.IO){
   val store=LocalStore.get(context);val evidenceRows=mutableMapOf<String,Utterance?>()
   fun lookup(e:LiveEvidence)=evidenceRows.getOrPut(e.utteranceId){store.speech().row(e.utteranceId)}
   fun legacyOrigin(e:LiveEvidence):LiveSourceOrigin?{
    val row=lookup(e)?:return null
    val record=recordings.firstOrNull{it.id==row.recordingId}?:return null
    return LiveSourceOrigin(row.recordingId,record.startedAt,row.startSample)
   }
   val contexts=mutableMapOf<String,Boolean>()
   val found=LiveAnalysis.points(runs.filter{it.configRevision==revision&&it.generation==currentGeneration},::legacyOrigin,limit=Int.MAX_VALUE,includePrevious=true){p->
    p.evidence.all{currentSource(p,it,lookup(it))!=null}&&contexts.getOrPut(p.run.id){
     runCatching{val policy=JSONObject(p.run.policy);PersonContextRepository.current(context,policy)&&LibraryContext.current(context,policy)}.getOrDefault(false)
    }
   }
   found to evidenceRows.mapNotNull{(id,row)->row?.let{id to it}}.toMap()
  }
  checkedPointRows=snapshot.second;points=snapshot.first
 }
 val activePoints=if(active)points.filter{p->p.evidence.all{currentSource(p,it)!=null}}else emptyList()
 val citation by LibraryCitations.display.collectAsStateWithLifecycle()
 val now=System.currentTimeMillis()
 val suggested=LibraryCitations.read(citation,historyVisibility,currentGeneration,state.logicalId,revision,background,runs,currentRows,now)
 val visibleAlerts=if(liveAI)alerts+listOfNotNull(suggested) else alerts.filterNot{it.ruleId=="AI_PROPOSAL"}
 val reminders=activeLiveAlerts(visibleAlerts,logical,currentGeneration,revision,now)
 val transcriptNotice:@Composable ()->Unit={
  (state.error?:state.warning?:cloud.error?:historyNotice)?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=if(state.error!=null||cloud.error!=null)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)}
  if(rows.isEmpty())Text(when{
    state.mode=="PAUSED"->"录音已暂停。点顶部录音条继续。"
    state.inputRecovering||state.mode=="CALL_WAITING"->"录音暂时中断，已录内容会保留。"
    state.mode=="STOPPING"->"正在保存本次对话…"
    cloud.error!=null->"录音仍会保存在本机。"
    else->"等待第一句转写"
  },style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
 }
 val statusBody:@Composable ()->Unit={
    if(state.mode=="WAKE_STANDBY"){
     Text(state.captureLabel(),style=ReadingTitleTypography)
     Text(when{
      state.wakeUnavailable->"本地唤醒暂不可用，正在重试。"
      state.wakeReady&&state.receiving->"本机正在等待「小听小听」。"
      else->"正在等待麦克风和本地唤醒就绪。"
     },
      style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
     TextButton(onClick=onWakeSettings){Text("待命设置")}
     if(state.receiving)ActionRow{
      FilledTonalButton(onClick=onListen){Text(START_SENSING)}
      OutlinedButton(onClick=onDirect){Text(DIRECT_CONVERSATION)}
     }
    }else{
    Text(if(state.inputRecovering)"正在恢复录音设备"else when(state.mode){"MONITORING"->if(state.receiving)"等待对话开始"else "正在等待麦克风";"PAUSED"->state.captureLabel();"STOPPING","OUTPUT_STOPPING"->"正在结束采集";"CALL_WAITING"->state.captureLabel();"AUDIO_INTERRUPTED"->"采集已中断";"ENROLLING","ENROLL_PREPARING"->"正在采集声纹样本";"PREPARING"->"正在准备采集";else->"准备好时，开始一段对话"},style=ReadingTitleTypography)
    Text(if(state.inputRecovering)"当前未采集，已有内容已保存。恢复后接回原会话；可从顶部暂停或结束，缺口不会补造。"else when(state.mode){"MONITORING"->when{state.wakeUnavailable->"本地唤醒暂不可用，自动开始对话正在等待恢复。";state.receiving->SENSING_HINT;else->"正在等麦克风就绪。"};"CALL_WAITING"->if(state.logicalId!=null)"麦克风可用后，将续录本次对话。中断时段会标在历史里。"else "麦克风可用后，将自动恢复之前的采集状态。";"PAUSED"->"暂停期间不采集新声音，从顶部恢复。";"STOPPING","OUTPUT_STOPPING"->"已有内容保留，等待录音或声音资源真实释放。";"ENROLLING","ENROLL_PREPARING"->"样本可在人物详情中结束采集。";"PREPARING"->"正在核对原音、设备与采集权限。";else->"开启智能对话感知，或直接开始本次对话。"},style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    if(!state.inputRecovering&&state.mode in setOf("OFF","AUDIO_INTERRUPTED","MONITORING"))ActionRow(){
     if(state.mode!="MONITORING")FilledTonalButton(onClick=onListen){Text(START_SENSING)}
     OutlinedButton(onClick=onDirect){Text(DIRECT_CONVERSATION)}
    }
    if(!state.inputRecovering&&state.mode in setOf("OFF","AUDIO_INTERRUPTED"))Text("手动对话由你结束，结束后麦克风关闭。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    if(state.mode in setOf("MONITORING","AUDIO_INTERRUPTED")&&state.wakeUnavailable)TextButton(onClick=onWakeSettings){Text("打开小听设置")}
    if(state.mode=="MONITORING"&&!state.wakeUnavailable)Text("感知在本机进行。自动开始的对话默认在两分钟无人说话后结束，随后继续感知。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    if(state.mode=="MONITORING"&&state.wakeReady&&state.receiving)Text("可以说「小听小听」并接着提问。",style=MaterialTheme.typography.bodySmall)
    }
    visibleWake?.let{WakeQuestionCard(it,onWakeHistory)}
    if(!state.inputRecovering&&recent!=null)SettingsEntry("最近会话",
     HistoryTitlePolicy.display(recentTitle,recent.startedAt),Icons.Outlined.History){onSource(recent.id,"")}
    state.error?.let{Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
    state.warning?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
 }
 if(logical==null){
  Column(Modifier.fillMaxSize().padding(horizontal=18.dp).verticalScroll(rememberScrollState()),
   verticalArrangement=Arrangement.spacedBy(LIVE_STATUS_SPACING_DP.dp)){statusBody()}
  return
 }
 val project=rememberLiveProjectCard(logical,currentGeneration,runs,paused=state.mode=="PAUSED"){focus->
  val row=focus.verified
  val generation=focus.verifiedGeneration
  if(row!=null&&generation!=null){
   if(focus.playNow)onWakeHistory(logical,row,generation)else onVerifiedSource(row,generation)
  }
 }
 val latest=remember(activePoints,currentRows,checkedPointRows,recordings){
  LiveAnalysis.latestPoint(activePoints){e->
   val row=currentRows[e.utteranceId]?:checkedPointRows[e.utteranceId]
   val record=row?.let{r->recordings.firstOrNull{it.id==r.recordingId}}
   if(row!=null&&record!=null)LiveSourceOrigin(record.id,record.startedAt,row.startSample)else null
  }
 }
 val selectedPeople=selectedForMemory(logical,currentGeneration)
 val permitted=remember(people,selectedPeople){people.filter{it.id in selectedPeople&&!it.deleted&&it.mergedInto==null&&it.revokedAt==null}.map{it.id}}
 val list=key(logical,currentGeneration){rememberLazyListState()}
 var follow by rememberSaveable(logical,currentGeneration){mutableStateOf(true)}
 val drag by list.interactionSource.collectIsDraggedAsState()
 val coroutine=rememberCoroutineScope()
 LaunchedEffect(drag,list){
  if(drag)follow=false
  else snapshotFlow{list.isScrollInProgress to list.canScrollForward}.collect{(moving,more)->
   if(!moving&&!more&&list.layoutInfo.totalItemsCount>2)follow=true
  }
 }
 LaunchedEffect(readingRows.lastOrNull(),readingRows.size,follow,drag,assistantReplies){
  if(follow&&!drag&&readingRows.isNotEmpty()&&!list.isScrollInProgress){
   withFrameNanos{}
   if(follow&&!list.isScrollInProgress)list.scrollToItem(readingRows.size+1)
  }
 }
 val transcript:@Composable ()->Unit={
  Box(Modifier.fillMaxSize()){
   LazyColumn(Modifier.fillMaxSize(),state=list){
    item(key="live-header"){
     transcriptNotice()
     sampleIssue?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)}
     if(discussion==logical)Text("小听讨论中 · 等待明确提问",
      style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
     visibleWake?.let{WakeQuestionCard(it,onWakeHistory)}
     wakeQuestion?.takeIf{it.position.logical==logical&&it.utterance !in assistantReplies&&it.utterance!=visibleWake?.request}
      ?.let{Text("助手问答 · " + it.text,style=MaterialTheme.typography.bodySmall)}
    }
    items(readingRows,key={"live-turn-"+it.id}){row->
     val anchored=row.final&&!row.hidden&&TranscriptReducer.hasAudioAnchor(row)
     val label=speakerLabel(row)
     val segment=sampleSegments[row.recordingId]
     Column(Modifier.fillMaxWidth()){
      Row(Modifier.fillMaxWidth().heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically){
       Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
        if(label.isNotBlank())Box(Modifier.heightIn(min=48.dp).clickable(enabled=anchored,role=Role.Button,
         onClickLabel="纠正此段发言人"){onIdentity(row)},contentAlignment=Alignment.CenterStart){
         val known=liveSpeakers[row.id]?.identity!=null
         val tones=MaterialTheme.colorScheme
         Row(Modifier.background(if(known)tones.primaryContainer else tones.surfaceVariant,RoundedCornerShape(12.dp))
          .padding(horizontal=8.dp,vertical=2.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
          Box(Modifier.size(5.dp).background(if(known)tones.primary else tones.outline,RoundedCornerShape(50)))
          Text(label,style=MaterialTheme.typography.labelMedium.copy(fontSize=13.sp,fontWeight=FontWeight.SemiBold),
           color=if(known)tones.onPrimaryContainer else tones.onSurfaceVariant,maxLines=1)
         }
        }
        Text(if(row.final)timestamp(row) else "转写中",style=TimeTypography.copy(fontSize=12.sp),
         color=MaterialTheme.colorScheme.onSurfaceVariant)
       }
       if(anchored&&segment!=null&&(segment.endedAt!=null||state.sessionId==segment.id&&state.capturedSamples>=row.endSample)){
        key(currentGeneration,row,segment.endedAt,samples){
         var qualified by remember{mutableStateOf<VoiceSuggestions.DetailClip?>(null)}
         LaunchedEffect(Unit){
          qualified=sampleReads.withPermit{withContext(Dispatchers.IO){
           runCatching{VoiceSuggestions.detailClip(context,row,segment,currentGeneration)}.getOrNull()
          }}
         }
         qualified?.let{clip->
          IconButton(onClick={sampleIssue=null;sampleClip=clip}){
           Icon(JournalIcons["Mic"],"选为声纹样本",Modifier.size(17.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
          }
         }
        }
       }
       if(anchored)MemoryHeart(row)
       IconButton(onClick={selected=row}){Icon(JournalIcons["Ellipsis"],"原话与更多操作",Modifier.size(18.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)}
      }
      Text(row.displayText,Modifier.fillMaxWidth().combinedClickable(onClickLabel="查看原话及操作",
       onClick={selected=row},onLongClickLabel=if(row.final)"更正文字" else null,
       onLongClick=if(row.final)({onEdit(row)}) else null).padding(bottom=10.dp),
       style=MaterialTheme.typography.bodyLarge.copy(fontSize=16.sp,lineHeight=25.sp))
      HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
      replyFor(row)?.let{MeetingAnswerCard(it)}
     }
    }
    item("live-end"){Spacer(Modifier.height(2.dp))}
   }
   if(!follow&&list.canScrollForward)FilledTonalButton(onClick={
    follow=true
    coroutine.launch{list.scrollToItem(readingRows.size+1)}
   },modifier=Modifier.align(Alignment.BottomEnd)){Text("回到最新")}
  }
 }
 val actions:@Composable ()->Unit={
  ConversationDevices(state,currentGeneration,true,onSystemAudioEnabled)
  Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
   Box(Modifier.weight(1f)){ConversationChoices(logical,currentGeneration)}
   IconButton(onClick={fullTranscript=true}){Icon(Icons.Outlined.OpenInFull,"打开完整对话记录",Modifier.size(18.dp))}
  }
  HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
 }
 val notes:@Composable ()->Unit={
  LiveNotes(logical,currentGeneration,revision,segments,state.mode=="PAUSED",reminders,activePoints,latest,project,
   onDismiss,onSource,{point=it},onRules)
 }
 BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal=18.dp)){
  val density=LocalDensity.current
  val layout=livePaneLayout(constraints.maxWidth,constraints.maxHeight,density.density,density.fontScale,
   with(density){MaterialTheme.typography.titleLarge.lineHeight.roundToPx()})
  val noteHeight=(108*density.fontScale.coerceIn(1f,1.55f)).dp
  val availableHeight=maxHeight
  if(layout.split){
   Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
    Box(Modifier.weight(1f)){transcript()}
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())){
     if(availableHeight>=noteHeight+96.dp)actions()
     else IconButton(onClick={fullTranscript=true}){Icon(Icons.Outlined.OpenInFull,"打开完整对话记录")}
     Box(Modifier.height(noteHeight)){notes()}
     MemoryLive(permitted,logical)
    }
   }
  }else Column(Modifier.fillMaxSize()){
   if(availableHeight>noteHeight+196.dp)actions()
   else IconButton(onClick={fullTranscript=true}){Icon(Icons.Outlined.OpenInFull,"打开完整对话记录")}
   Column(Modifier.heightIn(max=availableHeight*.24f).verticalScroll(rememberScrollState())){
    MemoryLive(permitted,logical)
   }
   Box(Modifier.weight(1f)){transcript()}
   Box(Modifier.height(noteHeight.coerceAtMost(availableHeight*.44f))){notes()}
  }
 }
 selected?.let{row->
  WorkbenchBottomPanel("当前原话",onClose={selected=null}){
   Text(row.displayText)
   Text(speakerLabel(row),style=MaterialTheme.typography.bodySmall)
   if(row.final&&!row.hidden){
    ActionRow{
     TextButton(onClick={selected=null;onEdit(row)}){Text("更正文字")}
     if(TranscriptReducer.hasAudioAnchor(row))TextButton(onClick={selected=null;onIdentity(row)}){Text("纠正人物")}
     if(row.displayText.isNotBlank())TextButton(onClick={selected=null;task=row}){Text("记为任务")}
    }
    TextButton(onClick={selected=null;onSource(row.recordingId,row.id)}){Text("完整记录")}
   }else Text("转写中，终稿后可修改和珍藏。")
  }
 }
 task?.let{row->QuoteTaskEditor(logical,currentGeneration,row,{task=null},{taskNotice=it})}
 taskNotice?.let{notice->AlertDialog(onDismissRequest={taskNotice=null},text={Text(notice)},
  confirmButton={TextButton(onClick={taskNotice=null}){Text("知道了")}})}

 if(fullTranscript&&active)AlertDialog(onDismissRequest={fullTranscript=false},title={Text("实时转写")},
  text={FormBody{transcriptNotice();rows.forEach{row->Text(row.displayText);replyFor(row)?.let{MeetingAnswerCard(it)}}}},
  dismissButton={rows.lastOrNull{it.final && TranscriptReducer.hasAudioAnchor(it)}?.let{row->
   TextButton(onClick={fullTranscript=false;onSource(row.recordingId,row.id)}){Text("完整记录")}
  }},
  confirmButton={TextButton(onClick={fullTranscript=false}){Text("关闭")}})
 point?.let{p->
  val current=activePoints.firstOrNull{it.topic==p.topic}
  AlertDialog(onDismissRequest={point=null},title={Text("重点依据")},
   text={FormBody{
    if(current==null)Text("这条重点的来源已变化，请查看当前的重点记录。")else{
     Text(current.text)
     current.evidence.forEach{evidence->
      Text(evidence.quote)
      TextButton(onClick={currentSource(current,evidence)?.let{row->point=null;onVerifiedSource(row,currentGeneration)}}){Text("定位原话")}
     }
     current.previous?.let{previous->
      val origin=previous.evidence.first()
      if(origin !in current.evidence && currentSource(previous,origin)!=null){
       Text("更改前的原话",style=MaterialTheme.typography.labelMedium)
       Text(origin.quote)
       TextButton(onClick={currentSource(previous,origin)?.let{row->point=null;onVerifiedSource(row,currentGeneration)}}){Text("定位更改前原话")}
      }
     }
    }
   }},confirmButton={TextButton(onClick={point=null}){Text("关闭")}})
 }
 sampleClip?.let{clip->DetailSampleDialog(clip,people,onSaved={sampleClip=null;sampleIssue=it.liveIssue},onDismiss={sampleClip=null},
  timelineOffset=recordedOffsets[clip.source.row.recordingId]?:0L)}
}
