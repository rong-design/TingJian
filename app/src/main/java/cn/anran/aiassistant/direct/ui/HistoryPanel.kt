package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.ReadingSpeakerKey
import cn.anran.aiassistant.direct.identity.ReadingSpeaker
import cn.anran.aiassistant.direct.identity.readingSpeakerOptions
import cn.anran.aiassistant.direct.identity.readingSpeakers

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.*
import cn.anran.aiassistant.direct.export.*
import cn.anran.aiassistant.direct.identity.VoiceSuggestions
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import cn.anran.aiassistant.direct.identity.SpeakerOverlapIndex
import cn.anran.aiassistant.direct.identity.ShortVoiceReview
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.summary.DisplayedSummaryReference
import cn.anran.aiassistant.direct.summary.MinutesTemplate
import cn.anran.aiassistant.direct.summary.checkedSummaryReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.Callable
import java.time.*

data class HistoryFocus(val recordingId:String,val sourceId:String,val token:Long=System.nanoTime(),
 val verified:Utterance?=null,val verifiedGeneration:Long?=null,val playNow:Boolean=false)
private data class HistoryPlay(val audio:HistoryAudioSelection,
 val stage:HistoryPlayStage,val ticket:LocalPlaybackTicket,val operationEpoch:Long,val view:ConversationView,val playbackSource:String?)
private data class HistoryWindow(val requested:Int,val rows:List<HistoryGroup>,val hits:List<ConversationQuoteHit>){
 val more get()=rows.size>requested||hits.size>requested
}
private data class HistoryRename(val logical:String,val generation:Long,val manualTitle:String,val displayTitle:String)
private data class HistoryDelete(val group:HistoryGroup,val generation:Long,val recordings:List<Recording>)
private data class HistoryAnchor(val logical:String,val generation:Long,val id:String,val verified:Utterance?=null,val playNow:Boolean=false)
private data class HistoryReturn(val view:ConversationView,val item:Int,val offset:Int)
private data class HistoryScroll(val logical:String?,val view:ConversationView,val item:Int=0,val offset:Int=0,val waitForContent:Boolean=false)
private const val historyWindow=30
@Composable private fun <T> scopedHistory(flow:Flow<T>,initial:T):State<T> = key(flow){flow.collectAsState(initial)}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun HistoryPanel(focus:HistoryFocus?,people:List<Person>,
 exporter:ConversationExportActivityState,onEdit:(Utterance)->Unit,onIdentity:(Utterance)->Unit,onNotice:(String)->Unit,
 peopleLoaded:Boolean,onSection:(MutableState<Boolean>?)->Unit,onNavigation:(Boolean)->Unit,onFocusConsumed:(Long)->Unit,onExit:()->Unit,onExitGuard:(((() -> Unit)->Unit)?)->Unit,backRequest:Int,onSelected:(String)->Unit,
 onImportSettings:(String)->Unit,canImport:Boolean,onImport:(List<android.net.Uri>,Long)->Unit,personRequest:Pair<String,Long>?=null,
 projectRequest:Pair<String,Long>?=null,onStartProject:(String)->Unit,onImportProject:(List<android.net.Uri>,Long,String)->Unit){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val coroutine=rememberCoroutineScope()
 val historyScroll=rememberLazyListState()
 var query by rememberSaveable{mutableStateOf("")};var needle by rememberSaveable{mutableStateOf("%%")}
 var favorites by rememberSaveable{mutableStateOf(false)}
 var from by rememberSaveable{mutableStateOf("")};var until by rememberSaveable{mutableStateOf("")};var origin by rememberSaveable{mutableStateOf("")}
 var filterPerson by rememberSaveable{mutableStateOf<String?>(null)}
 var jump by rememberSaveable{mutableStateOf<LocalDate?>(null)}
 var seek by rememberSaveable{mutableStateOf(false)}
 var lastPersonRequest by rememberSaveable{mutableStateOf<Long?>(null)}
 var selected by rememberSaveable{mutableStateOf<String?>(null)}
 var search by rememberSaveable{mutableStateOf(false)};var calendarMonth by remember{mutableStateOf<YearMonth?>(null)}
 val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
 var showImportTasks by remember(generation){mutableStateOf(false)}
 val projectsState=rememberSaveable(generation){mutableStateOf(projectRequest!=null)}
 var showProjects by projectsState
 var projectId by rememberSaveable(generation){mutableStateOf(projectRequest?.first)}
 var projectFocus by remember(generation){mutableStateOf<HistoryFocus?>(null)}
 var importProject by rememberSaveable{mutableStateOf<String?>(null)}
 val projectPages=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
 val samples=if(selected!=null)remember(store){store.voices().samples()}.collectAsState(initial=emptyList()).value else emptyList()
 var message by remember{mutableStateOf("")}
 var destination by remember{mutableStateOf<HistoryAnchor?>(null)}
 val activeAnchor=destination?.takeIf{it.logical==selected&&it.generation==generation}
 val highlight=activeAnchor?.id
 val pinnedTurn=activeAnchor?.verified
 var selectionAction by remember{mutableIntStateOf(0)}
 var sourceSelection by remember{mutableIntStateOf(0)}
 var importGeneration by rememberSaveable{mutableStateOf<Long?>(null)}
 val detailScroll=key(selected,generation){rememberLazyListState()}
 val scroll=if(selected==null)historyScroll else detailScroll
 val lens=rememberTranscriptFilters(selected,generation)
 var taskQuote by remember(selected,generation){mutableStateOf<Utterance?>(null)}
 var chooseQuote by remember(selected,generation){mutableStateOf(false)}
 var pendingReference by remember(selected,generation){mutableStateOf<DisplayedSummaryReference?>(null)}
 var view by rememberSaveable(selected,generation){mutableStateOf(ConversationView.TRANSCRIPT)}
 var viewPositions by rememberSaveable(selected,generation){mutableStateOf(IntArray(ConversationView.entries.size*2))}
 var returnTo by remember(selected,generation){mutableStateOf<HistoryReturn?>(null)}
 var scrollRequest by remember{mutableStateOf<HistoryScroll?>(null)}
 val audioPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){uris->
  val expected=importGeneration
  val project=importProject
  importGeneration=null;importProject=null
  if(uris.isNotEmpty()&&expected!=null){
   if(project==null)onImport(uris.distinct(),expected) else onImportProject(uris.distinct(),expected,project)
  }
 }
 fun pickImport(project:String?){
  importGeneration=generation;importProject=project
  runCatching{audioPicker.launch(arrayOf("audio/*","video/mp4","application/mp4","application/ogg","application/x-flac"))}
   .onFailure{importGeneration=null;importProject=null;message="暂时无法打开系统文件选择器"}
 }
 var viewReady by remember(selected,generation,view){mutableStateOf(false)}
 var template by remember(selected,generation){mutableStateOf(MinutesTemplate.RECORD)}
 val mapState=remember(selected,generation){ConversationMapEditorState()}
 var leaveDraft by remember(selected,generation){mutableStateOf<(() -> Unit)?>(null)}
 var exportRequest by remember(selected,generation){mutableStateOf<WorkspaceExport?>(null)}
 val exportStatus by exporter.state.collectAsState()
 val interruption by LocalPlayback.interruptions.collectAsState()
 var pendingPlay by remember(selected,generation,interruption){mutableStateOf<HistoryPlay?>(null)}
 LaunchedEffect(exportStatus.message){exportStatus.message?.let(onNotice)}
 fun move(next:ConversationView,item:Int?=null,offset:Int?=null,waitForContent:Boolean=next!=ConversationView.TRANSCRIPT){
  if(view!=next){
   if(pendingPlay!=null)LocalPlayback.interrupt()
   pendingPlay=null
   viewPositions=viewPositions.copyOf().also{
    it[view.ordinal*2]=scroll.firstVisibleItemIndex
    it[view.ordinal*2+1]=scroll.firstVisibleItemScrollOffset
   }
   view=next
   scrollRequest=HistoryScroll(selected,next,item?:viewPositions[next.ordinal*2],offset?:viewPositions[next.ordinal*2+1],waitForContent)
  }
 }
 fun returnFromSource(){
  val origin=returnTo?:return
  destination=null;pendingReference=null;returnTo=null
  move(origin.view,origin.item,origin.offset,waitForContent=true)
 }
 fun closeDetails(){
  selectionAction++;destination=null;selected=null
  scrollRequest=null
 }
 val requiresExitGuard=mapState.changed||mapState.saving
 DisposableEffect(mapState){
  onExitGuard{action->
   if(mapState.saving)message="正在保存导图" else if(mapState.changed)leaveDraft=action else action()
  }
  onDispose{onExitGuard(null)}
 }
 LaunchedEffect(selected,projectId,projectRequest){onNavigation(selected!=null||projectId!=null&&projectRequest==null);selected?.let(onSelected)}
 var seenBack by remember{mutableIntStateOf(backRequest)}
 LaunchedEffect(backRequest){
  if(backRequest!=seenBack){
   seenBack=backRequest
   if(selected==null&&projectId!=null){projectFocus=null;projectId=null}
   else if(returnTo!=null)returnFromSource()
   else if(mapState.saving)message="正在保存导图"
   else if(mapState.changed)leaveDraft={closeDetails()} else closeDetails()
  }
 }
 LaunchedEffect(scrollRequest,selected,view,viewReady,showProjects){
  if(selected==null&&showProjects)return@LaunchedEffect
  val request=scrollRequest?:return@LaunchedEffect
  if(request.logical==selected&&request.view==view&&(!request.waitForContent||viewReady)){
   withFrameNanos{ }
   if(scrollRequest==request){
    val last=(scroll.layoutInfo.totalItemsCount-1).coerceAtLeast(0)
    scroll.scrollToItem(request.item.coerceAtMost(last),request.offset);scrollRequest=null
   }
  }
 }
 BackHandler(enabled=returnTo!=null||requiresExitGuard){
  if(returnTo!=null)returnFromSource()else if(mapState.saving)message="正在保存导图"else leaveDraft=onExit
 }
 var management by remember(selected,generation){mutableStateOf<HistoryGroup?>(null)}
 var deletion by remember(selected,generation){mutableStateOf<HistoryDelete?>(null)}
 var rename by remember(selected,generation){mutableStateOf<HistoryRename?>(null)}
 var draftLogical by rememberSaveable(generation){mutableStateOf<String?>(null)}
 var draftBase by rememberSaveable(generation){mutableStateOf<String?>(null)}
 var draftTitle by rememberSaveable(generation){mutableStateOf("")}
 var managementBusy by remember{mutableStateOf(false)}
 var revisions by remember(selected,generation){mutableStateOf<List<TranscriptRevision>?>(null)}
 fun showTurnRevisions(id:String){
  val expected=selected
  coroutine.launch {
   val entries=withContext(Dispatchers.IO){runCatching{OperationGate.shared{
    check(context.getSharedPreferences("settings",0).getLong("generation",0)==generation)
    val turn=store.speech().row(id)?:error("missing")
    val source=store.recordings().find(turn.recordingId)
    check(source?.let{it.logicalId.ifBlank{it.id}}==expected)
    store.speech().revisionsFor(id)
   }}.getOrNull()}
   if(expected==selected&&context.getSharedPreferences("settings",0).getLong("generation",0)==generation){
    if(entries==null)message="无法核对原话版本，请重新打开会话" else revisions=entries
   }
  }
 }
 val capture by CaptureStatus.state.collectAsState();val playback by LocalPlayback.state.collectAsState()
 val playbackStatus by LocalPlayback.status.collectAsState()
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 fun locateSource(id:String,pin:Utterance?=null){
  val logical=selected?:return
  pendingPlay=null;LocalPlayback.stop()
  if(view!=ConversationView.TRANSCRIPT){
   returnTo=HistoryReturn(view,scroll.firstVisibleItemIndex,scroll.firstVisibleItemScrollOffset)
   view=ConversationView.TRANSCRIPT;scrollRequest=null
  }
  lens.reset();pendingReference=null;destination=HistoryAnchor(logical,generation,id,pin);sourceSelection++
 }
 val zone=ZoneId.systemDefault()
 val available=remember(people){PersonRepository.sort(people.filter{!it.deleted&&it.mergedInto==null})}
 LaunchedEffect(personRequest){
  val request=personRequest?:return@LaunchedEffect
  if(lastPersonRequest==request.second)return@LaunchedEffect
  lastPersonRequest=request.second
  if(mapState.changed||mapState.saving){message="请先保存或放弃当前导图修改";return@LaunchedEffect}
  if(selected!=null)closeDetails()
  projectId=null;showProjects=false
  scrollRequest=null;query="";needle="%%";search=false;favorites=false;origin="";from="";until=""
  filterPerson=request.first;jump=null;seek=false
  historyScroll.scrollToItem(0)
 }
 LaunchedEffect(filterPerson,available,peopleLoaded){
  if(peopleLoaded&&available.none{it.id==filterPerson})filterPerson=null
 }
 val bounds=remember(from,until,zone){
  val left=if(from.isBlank())0L else LocalDate.parse(from).midnight(zone)
  val right=if(until.isBlank())Long.MAX_VALUE else LocalDate.parse(until).plusDays(1).midnight(zone)
  left to right
 }
 LaunchedEffect(query){delay(300);needle=SearchPolicy.like(query)}
 val quoteQuery=remember(query,needle){if(needle==SearchPolicy.like(query))ConversationQuoteQuery.parse(query) else null}
 val criteria=HistoryCriteria(needle,setOfNotNull(filterPerson),false,origin,favorites,generation,quoteQuery)
 val revision=rememberVoiceSettingsRevision()
 val voiceSettingsRevision=if(filterPerson!=null||quoteQuery!=null)revision else 0
 val searchScope=listOf(needle,from,until,origin,filterPerson,generation,favorites,jump).joinToString("\u0000")
 var limit by rememberSaveable(searchScope){mutableIntStateOf(historyWindow)}
 var newerLimit by rememberSaveable(searchScope){mutableIntStateOf(historyWindow)}
 val split=jump?.plusDays(1)?.midnight(zone)
 val pin=split==null&&origin!="IMPORT"
 @Composable fun window(newer:Boolean,requested:Int):HistoryWindow?{
  val left=if(newer)split?:return HistoryWindow(requested,emptyList(),emptyList()) else bounds.first
  val right=if(newer)bounds.second else split?:bounds.second
  return key(criteria,left,right,newer,pin,voiceSettingsRevision){
   val browsing=selected==null&&!showProjects
   remember(criteria,left,right,newer,pin,requested,voiceSettingsRevision,browsing){
    if(!browsing)emptyFlow() else combine(criteria.groups(context,store,left,right,requested+1,newer,pin),
     criteria.hits(context,left,right,requested+1,newer)){rows,hits->HistoryWindow(requested,rows,hits)}
   }.collectAsStateWithLifecycle(initialValue=null).value
  }
 }
 val readGroups=window(false,limit)
 val newerGroups=window(true,newerLimit)
 val loaded=readGroups!=null&&newerGroups!=null
 val priorRows=remember(newerGroups){newerGroups?.let{it.rows.take(it.requested).asReversed()}.orEmpty()}
 val priorQuotes=remember(newerGroups){newerGroups?.let{it.hits.take(it.requested).asReversed()}.orEmpty()}
 val groups=remember(priorRows,readGroups){(priorRows+readGroups?.let{it.rows.take(it.requested)}.orEmpty()).distinctBy{it.logicalId}}
 val quoteRows=remember(priorQuotes,readGroups){(priorQuotes+readGroups?.let{it.hits.take(it.requested)}.orEmpty()).distinctBy{it.turn.id}}
 val details=if(selected==null&&!showProjects)rememberHistoryRows(scroll,groups,available,generation,revision) else emptyMap()
 val historyHasMore=readGroups?.let{it.requested==limit&&it.more}==true
 val newerAvailable=newerGroups?.let{it.requested==newerLimit&&it.more}==true
 val atTail by remember(scroll){derivedStateOf{scroll.layoutInfo.visibleItemsInfo.any{it.key=="history-tail"}}}
 val atHead by remember(scroll){derivedStateOf{scroll.layoutInfo.visibleItemsInfo.any{it.key=="history-head"}}}
 var pendingHead by remember(searchScope){mutableStateOf<String?>(null)}
 LaunchedEffect(selected,atTail,historyHasMore,limit,seek,showProjects){if(!showProjects&&selected==null&&atTail&&historyHasMore&&!seek)limit+=historyWindow}
 LaunchedEffect(selected,atHead,newerAvailable,newerLimit,seek,pendingHead,newerGroups?.requested,showProjects){
  if(showProjects||selected!=null||seek||newerGroups?.requested!=newerLimit)return@LaunchedEffect
  val previous=pendingHead
  if(previous!=null){
   val position=if(previous.startsWith("quote:"))quoteRows.indexOfFirst{"quote:"+it.turn.id==previous}
    else groups.indexOfFirst{"group:"+it.logicalId==previous}.let{if(it<0)-1 else it+quoteRows.size}
   if(position>=0){
    withFrameNanos{ }
    scroll.scrollToItem(position+1+if(newerAvailable)1 else 0)
   }
   pendingHead=null
  }else if(atHead&&newerAvailable){
   pendingHead=priorQuotes.firstOrNull()?.let{"quote:"+it.turn.id}?:priorRows.firstOrNull()?.let{"group:"+it.logicalId}
   newerLimit+=historyWindow
  }
 }
 var appliedSearch by rememberSaveable{mutableStateOf<String?>(null)}
 LaunchedEffect(searchScope){
  if(appliedSearch!=searchScope&&selected==null&&!seek)scroll.scrollToItem(0)
  appliedSearch=searchScope
 }
 LaunchedEffect(selected,loaded,seek,searchScope){
  if(selected==null&&loaded){
   viewReady=true
   if(seek){
    val quoteHit=quoteRows.getOrNull(priorQuotes.size)?.sortAt?.dayAt(zone)==jump
    val groupHit=groups.getOrNull(priorRows.size)?.sortAt?.dayAt(zone)==jump
    val index=if(quoteHit||groups.isEmpty())priorQuotes.size else quoteRows.size+priorRows.size
    withFrameNanos{ }
    scroll.scrollToItem((index+1+if(newerAvailable)1 else 0).coerceAtMost((scroll.layoutInfo.totalItemsCount-1).coerceAtLeast(0)))
    if(!quoteHit&&!groupHit)message="当天没有符合条件的会话"
    seek=false
   }
  }
 }
 if(selected==null)calendarMonth?.let{month->key(voiceSettingsRevision,month){
  HistoryCalendar(month,criteria,zone,onDismiss={calendarMonth=null},
   onLocate={day->calendarMonth=null;from="";until="";jump=day;seek=true},
   onDates={a,b->calendarMonth=null;jump=null;seek=false;from=a.toString();until=b.toString()})
 }}
 val segments=selected?.let{id->scopedHistory(remember(id,generation){store.business().segments(id)},emptyList()).value}.orEmpty()
 val sealedSegments=remember(segments){segments.filter{it.endedAt!=null}.map{it.id}}
 LaunchedEffect(selected,generation,sealedSegments){
  val logical=selected?:return@LaunchedEffect
  withContext(Dispatchers.IO){
   for(recording in sealedSegments){
    ensureActive()
    runCatching{cn.anran.aiassistant.direct.identity.StreamReviewJobs.schedule(context,recording,generation,sealed=true)}
    runCatching{RealtimeDraftRepair.run(context,logical,recording,generation)}
    store.recordings().find(recording)?.let{item->runCatching{
     if(SpeakerOverlapIndex.read(store,item,generation)==null)SpeakerOverlapIndex.schedule(context,item,generation)
     else ShortVoiceReview.schedule(context,item.id,generation)
    }}
   }
   runCatching{cn.anran.aiassistant.direct.identity.AnonymousVoiceGroups.scheduleConversation(context,logical,generation)}
  }
 }
 val gaps=selected?.let{id->scopedHistory(remember(id,generation){store.gaps().observe(id)},emptyList()).value}.orEmpty()
 val segmentIds=remember(segments){segments.map{it.id}}
 val segmentById=remember(segments){segments.associateBy{it.id}}
 val ordinals=remember(segmentIds){segmentIds.mapIndexed{index,id->id to index+1}.toMap()}
 val offsets=remember(segments){conversationSampleOffsets(segments.map{it.id to it.samples})}
 val importedId=segments.firstOrNull()?.takeIf{it.id==selected&&it.endReason==AudioImportRepository.IMPORTED}?.id
 val speakerFilterKey=lens.speaker
 var showRevisions by remember(selected){mutableStateOf(false)}
 var showInsights by remember(selected,generation){mutableStateOf(false)}
 var clipDialog by remember(selected,generation){mutableStateOf<VoiceSuggestions.DetailClip?>(null)}
 val reading by rememberSpeakerSnapshot(selected,generation,openedSource=highlight)
 val speakerSnapshot=reading?.snapshot
 val assistantReplies=rememberAssistantReplies(selected.takeIf{view==ConversationView.TRANSCRIPT},generation)
 val loadedTurns=speakerSnapshot?.rows
 // A link to an original draft must remain immediately available while its reading view is being prepared.
 val turns=reading?.let{if(speakerFilterKey==ReadingSpeakerKey() || it.openedSource!=highlight)it.window else it.visible}.orEmpty()
 val identities=speakerSnapshot?.assignments.orEmpty()
 val speakerChoices=remember(speakerSnapshot,people){
  readingSpeakers(speakerSnapshot?.decisions.orEmpty(),people)
 }
 val speakerOptions=remember(turns,speakerChoices){readingSpeakerOptions(turns,speakerChoices)}
 val selectedSpeaker=remember(speakerOptions,speakerFilterKey){speakerOptions.firstOrNull{it.speaker.key==speakerFilterKey}}
 val speakerFilter=selectedSpeaker?.speaker
 val filtered=remember(turns,speakerFilterKey,speakerChoices,lens.query,lens.context){
  transcriptRows(turns,speakerChoices,speakerFilterKey,lens.query,lens.context!=null)
 }
 val turnOrder=remember(turns){turns.mapIndexed{index,row->row.id to index}.toMap()}
 fun currentAnchor()=lens.anchor(scroll,turnOrder)
 fun restoreReading(){
  lens.back(currentAnchor());destination=null;pendingPlay=null
 }
 val interceptReading=selected!=null&&view==ConversationView.TRANSCRIPT&&lens.interceptsBack
 BackHandler(enabled=interceptReading){restoreReading()}
 BackHandler(enabled=selected==null&&!showProjects&&(search||filterPerson!=null&&filterPerson!=personRequest?.first)){
  if(search){query="";search=false}else filterPerson=null
 }
 fun filterSpeaker(next:ReadingSpeaker?,anchor:ReadingAnchor?=currentAnchor()){
  pendingPlay=null;pendingReference=null;destination=null;scrollRequest=null
  lens.reset(anchor);lens.speaker=next?.key
 }
 LaunchedEffect(loadedTurns!=null,peopleLoaded,speakerFilterKey,speakerFilter,filtered,lens.context){
  if(loadedTurns==null||!peopleLoaded)return@LaunchedEffect
  if(lens.context!=null&&lens.context !in turnOrder){
   lens.back(currentAnchor());message="这段原话已变化，已返回筛选结果"
  }else if(speakerFilterKey!=null&&speakerFilter==null){
   lens.speaker=null
   lens.pending=lens.editing?:currentAnchor()
   lens.editing=null
   message="此发言人已无对应段落，已取消人物筛选"
  }else if(lens.context==null){
   val changed=lens.editing
   if(changed!=null&&lens.filtered&&filtered.none{it.id==changed.id}){
    lens.editing=null;lens.pending=changed.copy(offset=0)
    message=if(filtered.isEmpty())"修改后没有匹配的发言" else "该段已离开筛选结果，已定位到附近的发言"
   }
  }
 }
 LaunchedEffect(lens.pending,filtered,view,importedId,peopleLoaded){
  val anchor=lens.pending?:return@LaunchedEffect
  if(view!=ConversationView.TRANSCRIPT||selected==null)return@LaunchedEffect
  if(speakerFilterKey?.person!=null&&!peopleLoaded)return@LaunchedEffect
  val target=nearestTurn(filtered,turnOrder,anchor)?:return@LaunchedEffect
  withFrameNanos{ }
  if(lens.pending===anchor){
   scroll.scrollToItem(target.first+(if(importedId==null)1 else 2),target.second)
   lens.pending=null
  }
 }
 val visibleTurnIds by remember(scroll){derivedStateOf{scroll.layoutInfo.visibleItemsInfo.mapNotNull{(it.key as? String)?.takeIf{key->key.startsWith("turn:")}?.removePrefix("turn:")}}}
 val turnById=remember(turns){turns.associateBy{it.id}}
 val visibleTurns=remember(visibleTurnIds,turnById){visibleTurnIds.mapNotNull(turnById::get)}
 val clips=remember(selected,generation,turns,identities,gaps,segments,samples,speakerSnapshot?.decisions){mutableStateMapOf<String,VoiceSuggestions.DetailClip>()}
 var playingRequest by remember(selected,generation){mutableStateOf<HistoryPlay?>(null)}
 LaunchedEffect(clips,visibleTurns,view){
  if(view!=ConversationView.TRANSCRIPT)return@LaunchedEffect
  for(row in visibleTurns){
   if(row.id in clips)continue
   val rec=segmentById[row.recordingId]?:continue
   val clip=withContext(Dispatchers.IO){runCatching{VoiceSuggestions.detailClip(context,row,rec,generation)}.getOrNull()}
   if(clip!=null)clips[row.id]=clip
  }
 }
 DisposableEffect(selected){onDispose{LocalPlayback.stop()}}
 val targetFocus=focus?:projectFocus
 LaunchedEffect(targetFocus?.token,generation){
  val target=targetFocus?:return@LaunchedEffect
  fun consumeFocus(){if(projectFocus==target)projectFocus=null else onFocusConsumed(target.token)}
  if(target.verifiedGeneration!=null&&target.verifiedGeneration!=generation){
   message="原话所属数据空间已变化";consumeFocus();return@LaunchedEffect
  }
  val requested=selectionAction
  val recording=withContext(Dispatchers.IO){runCatching{OperationGate.shared{store.recordings().find(target.recordingId)}}.getOrNull()}
  if(requested!=selectionAction||OperationGate.busy||context.getSharedPreferences("settings",0).getLong("generation",0)!=generation)return@LaunchedEffect
  if(recording==null||recording.endReason.startsWith("VOICE_SAMPLE")){message="源录音已不存在";consumeFocus();return@LaunchedEffect}
  if(mapState.changed&&selected!=recording.logicalId.ifBlank{recording.id}){message="请先保存或放弃当前导图修改";consumeFocus();return@LaunchedEffect}
  pendingPlay=null;LocalPlayback.stop();pendingReference=null
  val logical=recording.logicalId.ifBlank{recording.id}
  lens.reset();selected=logical;view=ConversationView.TRANSCRIPT;returnTo=null;scrollRequest=HistoryScroll(logical,ConversationView.TRANSCRIPT)
  destination=target.sourceId.takeIf{it.isNotBlank()}?.let{HistoryAnchor(logical,generation,it,target.verified,target.playNow)};sourceSelection++
  // Report the detail synchronously before releasing the focus. A transient root page
  // would close the preserved memory path or reopen it over the requested quote.
  onNavigation(true)
  consumeFocus()
 }
 LaunchedEffect(pendingReference,selected,generation){
  val reference=pendingReference?:return@LaunchedEffect
  val source=try{
   withContext(Dispatchers.IO){OperationGate.shared{
    val current=context.getSharedPreferences("settings",0).getLong("generation",0)
    if(reference.generation!=current||reference.epoch!=OperationGate.epoch.get())null
    else store.runInTransaction(Callable{store.checkedSummaryReference(reference)})
   }}
  }catch(cancel:CancellationException){throw cancel}catch(_:Exception){null}
  if(pendingReference!==reference||selected!=reference.logicalId)return@LaunchedEffect
  if(source!=null&&reference.epoch==OperationGate.epoch.get()&&!OperationGate.busy){locateSource(source.turn.id,source.turn);message=""}
  else{pendingReference=null;message="引用的原话已变化，或已无法核对。你仍可查看保留的纪要版本。"}
 }
 val index=highlight?.let(turnOrder::get)?.takeIf{pinnedTurn==null||turns[it]==pinnedTurn}
 LaunchedEffect(highlight,sourceSelection,index,pinnedTurn,view,importedId){
  if(view!=ConversationView.TRANSCRIPT)return@LaunchedEffect
  val pin=pinnedTurn
  if(index!=null){lens.reset();scrollRequest=null;withFrameNanos{ };scroll.scrollToItem(index + (if(importedId==null) 1 else 2))}
  else if(loadedTurns!=null&&highlight!=null&&pin!=null){
   val current=try{
    withContext(Dispatchers.IO){OperationGate.shared{store.speech().row(pin.id)}}
   }catch(cancel:CancellationException){throw cancel}catch(_:Exception){null}
   if(current!=pin&&destination==activeAnchor){destination=null;message="引用的原话已变化，请重新核对来源。"}
  }
 }
 LaunchedEffect(playingRequest,playback.sourceId,turns){
  val active=playingRequest?:return@LaunchedEffect
  if(LocalPlayback.state.value.sourceId!=active.playbackSource)playingRequest=null
  else if(turns.none{it==active.audio.source}){
   LocalPlayback.interrupt();playingRequest=null
   message="这段转写已更新，请重新选择原音"
  }
 }
 fun checkShownSource(request:HistoryPlay){
  request.audio.source?.let{source->check(turns.any{it==source})}
 }
 fun checkPlaybackRequest(request:HistoryPlay){
  check(pendingPlay===request&&view==request.view&&lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
  check(!OperationGate.busy&&OperationGate.epoch.get()==request.operationEpoch&&context.getSharedPreferences("settings",0).getLong("generation",0)==generation)
  check(LocalPlayback.current(context,request.ticket))
  checkShownSource(request)
 }
 LaunchedEffect(pendingPlay,selected,generation,interruption,view){
  val request=pendingPlay?:return@LaunchedEffect
  if(request.stage==HistoryPlayStage.WAIT_CONSENT||request.view!=view)return@LaunchedEffect
  val logical=selected
  if(request.stage==HistoryPlayStage.CHECK_SOURCE){
   try{
    runInterruptible(Dispatchers.IO){checkedHistoryAudio(context,logical,generation,request.audio)}
    checkPlaybackRequest(request)
    val actual=CaptureStatus.state.value
    when(HistoryPlaybackPolicy.request(actual.mode,actual.inputRecovering,CaptureStatus.owner.get()==null)){
     null->error("CAPTURE_NOT_READY")
     HistoryPlayStage.READY->pendingPlay=request.copy(stage=HistoryPlayStage.READY)
     else->{CaptureService.command(context,"PAUSE");pendingPlay=request.copy(stage=HistoryPlayStage.WAIT_PAUSE)}
    }
   }catch(cancel:CancellationException){throw cancel}
   catch(_:cn.anran.aiassistant.direct.maintenance.OriginalCleared){if(pendingPlay===request){pendingPlay=null;message="原音已按设置清理，文字记录仍保留。"}}
   catch(_:Exception){if(pendingPlay===request){pendingPlay=null;message="原话、录音或设备已变化，请重新选择播放"}}
   return@LaunchedEffect
  }
  if(request.stage==HistoryPlayStage.WAIT_PAUSE){
   val paused=withTimeoutOrNull(10000){CaptureStatus.state.first{HistoryPlaybackPolicy.canStart(request.stage,it.mode,it.inputRecovering,CaptureStatus.owner.get()==null)}}
   if(paused==null){
    if(pendingPlay===request){
     pendingPlay=null
     message="未确认采集已暂停，请重新选择要播放的片段"
    }
    return@LaunchedEffect
   }
  }
  try{
   val file=runInterruptible(Dispatchers.IO){
    check(OutputIsolation.broker.awaitStopped())
    checkedHistoryAudio(context,logical,generation,request.audio)
   }
   checkPlaybackRequest(request)
   val actual=CaptureStatus.state.value
   check(HistoryPlaybackPolicy.canStart(request.stage,actual.mode,actual.inputRecovering,CaptureStatus.owner.get()==null))
   val audio=request.audio
   LocalPlayback.play(context,file,request.ticket,recordingRange=audio.start until audio.end,recordingSamples=audio.recording.samples,
    label=java.text.DateFormat.getDateTimeInstance().format(java.util.Date(audio.recording.startedAt)),sourceId=request.playbackSource,
    timelineStartSample=offsets[audio.recording.id]?.plus(audio.start))
   playingRequest=request.takeIf{audio.source!=null}
  }catch(cancel:CancellationException){throw cancel}
  catch(_:cn.anran.aiassistant.direct.maintenance.OriginalCleared){if(pendingPlay===request)message="原音已按设置清理，文字记录仍保留。"}
  catch(_:Exception){if(pendingPlay===request)message="播放未完成，录音、页面或音频状态可能已变化，请重新播放"}
  if(pendingPlay===request)pendingPlay=null
 }
 fun play(audio:HistoryAudioSelection,issued:LocalPlaybackTicket?=null,expectedView:ConversationView=view,playbackSource:String?=audio.source?.id){
  val recording=audio.recording
  val start=audio.start
  val end=audio.end
  if(view!=expectedView||selected!=recording.logicalId.ifBlank{recording.id})return
  if(issued!=null&&!LocalPlayback.current(context,issued)){message="播放设备或请求已变化，请重新选择播放";return}
  val actual=CaptureStatus.state.value
  val stage=HistoryPlaybackPolicy.request(actual.mode,actual.inputRecovering,CaptureStatus.owner.get()==null)
  if(stage==null){message="当前采集正在准备或取样，请稍后播放历史";return}
  if(recording.endedAt==null){message=if(recording.endReason.endsWith("RECOVERY_DEFERRED"))"原音待核对，未判定已恢复；请到我的—原音保全恢复处理"else "录音尚未封口，请先结束本段或核对恢复记录";return}
  if(start<0||end<=start||end>recording.samples){message="这个区间没有可播放的原音";return}
  pendingReference=null
  pendingPlay=HistoryPlay(audio,stage,issued?:LocalPlayback.request(context),OperationGate.epoch.get(),view,playbackSource)
 }
 val playHit=activeAnchor?.takeIf{it.playNow}?.verified
 val hitRecording=playHit?.let{segmentById[it.recordingId]}
 val hitReady=playHit!=null && hitRecording!=null && turns.any{it==playHit}
 LaunchedEffect(activeAnchor,hitReady){
  if(hitReady){
   destination=activeAnchor.copy(playNow=false)
   play(HistoryAudioSelection(hitRecording,playHit.startSample,playHit.endSample,playHit))
  }
 }
 val resolvedTitle=selected?.let{id->scopedHistory(remember(id,generation){store.business().displayTitle(id)},"").value}.orEmpty()
 val fallback=if(importedId!=null&&resolvedTitle.isBlank()){
  // A project or search link can open details before the history list has ever been observed.
  val raw=scopedHistory(remember(importedId,generation){store.maintenance().observeValue(SessionInfo.key(importedId))},
   groups.firstOrNull{it.logicalId==importedId}?.info).value
  remember(raw){historyOrigin(raw,AudioImportRepository.IMPORTED).fileName.orEmpty()}
 }else ""
 val title=HistoryTitlePolicy.display(resolvedTitle.ifBlank{fallback},segments.firstOrNull()?.startedAt)
 fun beginRename(logical:String,visibleTitle:String){
  if(managementBusy)return
  managementBusy=true
  coroutine.launch{
   try{
    val manual=withContext(Dispatchers.IO){store.business().metadata(logical)?.title.orEmpty()}
    if(context.getSharedPreferences("settings",0).getLong("generation",0)==generation){
     management=null
     rename=HistoryRename(logical,generation,manual,visibleTitle)
    }
   }catch(cancel:CancellationException){throw cancel}
   catch(_:Exception){message="无法读取会话标题，请稍后重试"}
   finally{managementBusy=false}
  }
 }
 fun manageFlag(action:()->Unit){
  if(managementBusy)return
  managementBusy=true
  coroutine.launch{
   try{withContext(Dispatchers.IO){action()};management=null}
   catch(cancel:CancellationException){throw cancel}
   catch(_:Exception){message="未能更新此会话，请重新打开"}
   finally{managementBusy=false}
  }
 }
 val sourceVersion=remember(segments,turns,gaps){
  segments.joinToString{it.id+":"+it.samples+":"+it.endedAt}+turns.joinToString{it.id+":"+it.revision}+gaps.joinToString{it.id+":"+it.revision}
 }
 fun offer(selection:ConversationExportSelection){
  val logical=selected?:return
  if(exportStatus.phase!=ConversationExportPhase.IDLE){message="已有文件正在处理";return}
  exportRequest=WorkspaceExport(view,ConversationExportRepository.stamp(context,logical),selection)
 }
 val logical=selected
 var showInfo by remember(logical,generation){mutableStateOf(false)}
 var editInfo by remember(selected,generation){mutableStateOf<String?>(null)}
 val openInfo={showInfo=true}
 val exportSlot=remember(logical,generation,view){mutableStateOf<(() -> Unit)?>(null)}
 if(chooseQuote&&logical!=null)TaskQuotePicker(turns,speakerChoices,loadedTurns==null,
  onDismiss={chooseQuote=false},onSelect={chooseQuote=false;taskQuote=it})
 if(logical!=null)taskQuote?.let{row->QuoteTaskEditor(logical,generation,row,{taskQuote=null},onNotice)}
 if(logical==null&&!showProjects)HistoryHeaderAction { search=!search }

 if(showInfo&&logical!=null)key(logical,generation){
  ConversationInfoDialog(logical,generation,store,segments,speakerChoices.takeIf{loadedTurns!=null&&peopleLoaded},
   onEdit={showInfo=false;editInfo=logical}){showInfo=false}
 }
 editInfo?.let{id->EditSessionDialog(id,generation){editInfo=null}}
 management?.let{group->
  AlertDialog(onDismissRequest={if(!managementBusy)management=null},title={Text("管理会话")},
   text={FormBody{
    SheetsHistoryStatus(group.logicalId)
    if(group.title.isNotBlank())Text(group.title,style=MaterialTheme.typography.bodyMedium)
    ProjectLinks(group.logicalId,generation)
    if(group.title.isBlank()&&group.endedAt!=null){
     TextButton(enabled=!managementBusy,onClick={
      if(!managementBusy){
       managementBusy=true
       coroutine.launch{
        try{
         val result=withContext(Dispatchers.IO){
          cn.anran.aiassistant.direct.summary.TopicWorker.generate(context,group.logicalId,generation,manual=true)
         }
         management=null
         message=result.notice
        }finally{managementBusy=false}
       }
      }
     }){Text(if(managementBusy)"正在处理…" else "生成标题")}
     Text("使用云端分析，重新生成可能再次计费。",style=MaterialTheme.typography.bodySmall,
      color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
    TextButton(enabled=!managementBusy,onClick={beginRename(group.logicalId,group.title)}){
     Icon(JournalIcons["Pencil"],null);Spacer(Modifier.width(8.dp));Text("修改标题")
    }
    TextButton(enabled=!managementBusy&&group.endedAt!=null,onClick={management=null;editInfo=group.logicalId}){
     Icon(JournalIcons["CalendarDays"],null);Spacer(Modifier.width(8.dp));Text("修改时间和地点")
    }
    TextButton(enabled=!managementBusy,onClick={manageFlag{
     LogicalHistoryRepository.setPinned(context,group.logicalId,generation,group.pinnedAt==null)
    }}){
     Icon(Icons.Outlined.PushPin,null);Spacer(Modifier.width(8.dp));Text(if(group.pinnedAt==null)"置顶" else "取消置顶")
    }
    TextButton(enabled=!managementBusy,onClick={manageFlag{
     LogicalHistoryRepository.setFavorite(context,group.logicalId,generation,group.favoritedAt==null)
    }}){
     Icon(Icons.Outlined.StarBorder,null);Spacer(Modifier.width(8.dp));Text(if(group.favoritedAt==null)"收藏" else "取消收藏")
    }
    TextButton(enabled=!managementBusy&&group.endedAt!=null,onClick={
     managementBusy=true
     coroutine.launch{
      try{
       val rows=withContext(Dispatchers.IO){store.business().deletableSegments(group.logicalId)}
       if(rows.isNotEmpty()&&rows.all{it.endedAt!=null}){management=null;deletion=HistoryDelete(group,generation,rows)}
       else message="会话内容已变化，请重新打开。"
      }catch(cancel:CancellationException){throw cancel}
      catch(_:Exception){message="未能读取会话范围，请重新打开。"}
      finally{managementBusy=false}
     }
    }){
     Icon(JournalIcons["Trash2"],null,tint=MaterialTheme.colorScheme.error);Spacer(Modifier.width(8.dp));Text("删除",color=MaterialTheme.colorScheme.error)
    }
   }},confirmButton={TextButton(enabled=!managementBusy,onClick={management=null}){Text("关闭")}})
 }
 deletion?.let{draft->
  AlertDialog(onDismissRequest={if(!managementBusy)deletion=null},title={Text("删除这条会话？")},
   text={FormBody{
    Text(HistoryTitlePolicy.display(draft.group.title,draft.group.startedAt))
    Text("将删除 ${draft.recordings.size} 段本机录音及相应的转写、纪要、章节、导图。本场单句珍藏、相关见面留言和依赖这些原话的「后来」标题与个人笔记将永久删除。其他会话原话保留。已确认的待办、已采纳的人物资料和已登记的声纹将保留。已审核声纹可保留加密的本机比对特征，删除样本或撤回人物授权时一并移除。")
    if(capture.mode!="OFF")Text("请先结束采集，再删除会话。",color=MaterialTheme.colorScheme.error)
   }},dismissButton={TextButton(enabled=!managementBusy,onClick={deletion=null}){Text("取消")}},
   confirmButton={TextButton(enabled=!managementBusy&&capture.mode=="OFF",onClick={
    managementBusy=true
    coroutine.launch{
     try{
      val finished=withContext(Dispatchers.IO){ConversationDeletion.delete(context,draft.group.logicalId,draft.generation,draft.recordings)}
      message=(if(finished.filesRemoved)"会话已删除"else "会话已移除，剩余原音将在重新打开 App 时继续清理")+
       (if(finished.registrationsWithoutTemplate>0)"。${finished.registrationsWithoutTemplate} 个已登记样本缺少可用的本机比对特征" else "")
      deletion=null
     }catch(cancel:CancellationException){throw cancel}
     catch(error:Exception){message=ConversationDeletion.failureMessage(error);deletion=null}
     finally{managementBusy=false}
    }
   }){Text("删除会话",color=MaterialTheme.colorScheme.error)}})
 }
 rename?.let{draft->
  val titleFocus=remember(draft){FocusRequester()}
  var value by remember(draft){
   val initial=if(draftLogical==draft.logical&&draftBase==draft.manualTitle)draftTitle else draft.manualTitle
   mutableStateOf(TextFieldValue(initial,selection=TextRange(initial.length)))
  }
  val valid=value.text.trim().length<=HistoryTitlePolicy.MANUAL_LIMIT&&value.text.none(Char::isISOControl)
  AlertDialog(onDismissRequest={if(!managementBusy)rename=null},title={Text("修改标题")},
   text={FormBody{
    OutlinedTextField(value=value,onValueChange={
     value=it;draftLogical=draft.logical;draftBase=draft.manualTitle;draftTitle=it.text
    },modifier=Modifier.focusRequester(titleFocus),label={Text("会话标题")},isError=!valid,
     placeholder={if(draft.displayTitle.isNotBlank())Text(draft.displayTitle)},singleLine=true,
     supportingText={Text(if(valid)"留空时使用自动标题或录音时间" else "标题最多 ${HistoryTitlePolicy.MANUAL_LIMIT} 个字符，且须为单行。")})
    LaunchedEffect(titleFocus){withFrameNanos{ };titleFocus.requestFocus()}
   }},dismissButton={TextButton(enabled=!managementBusy,onClick={rename=null}){Text("取消")}},
   confirmButton={TextButton(enabled=!managementBusy&&valid,onClick={
    val titleToSave=value.text
    managementBusy=true
    coroutine.launch{
     try{
      withContext(Dispatchers.IO){LogicalHistoryRepository.rename(context,draft.logical,draft.generation,draft.manualTitle,titleToSave)}
      draftLogical=null;draftBase=null;draftTitle="";rename=null
      onNotice("标题已保存")
     }catch(cancel:CancellationException){throw cancel}
     catch(_:Exception){message="标题未保存，会话或标题已变化。请重新打开。";rename=null}
     finally{managementBusy=false}
    }
   }){Text("保存")}})
 }
 Column(Modifier.fillMaxSize()){
 if(logical==null&&projectId==null){
  DisposableEffect(projectsState){
   onSection(projectsState)
   onDispose{onSection(null)}
  }
 }
 if(logical==null&&showProjects){
  val id=projectId
  projectPages.SaveableStateProvider(id?:"project-list"){
   if(id==null)ProjectDirectory(generation,available){projectId=it}
   else ProjectDetail(id,generation,available,peopleLoaded,canImport&&importGeneration==null,
    onBack={projectFocus=null;if(projectRequest!=null)onExit()else projectId=null},
    onStart={onStartProject(id)},onImport={pickImport(id)},onSource={projectFocus=it},
    onConversation={target->
     selectionAction++;destination=null;selected=target;view=ConversationView.TRANSCRIPT
     scrollRequest=HistoryScroll(target,ConversationView.TRANSCRIPT)
    })
  }
 }else{
 if(logical!=null)Row(Modifier.fillMaxWidth().padding(horizontal=4.dp),verticalAlignment=Alignment.CenterVertically){
  IconButton(onClick={if(interceptReading)restoreReading()else if(returnTo!=null)returnFromSource()else if(mapState.saving)message="正在保存导图"else if(mapState.changed)leaveDraft=onExit else onExit()}){
   Icon(JournalIcons["ChevronLeft"],if(interceptReading)"返回上一层阅读" else returnTo?.let{"返回${it.view.label}"}?:"返回上一页")
  }
  val titleScroll=key(logical,generation,title){rememberScrollState()}
  Box(Modifier.weight(1f).heightIn(min=48.dp).clickable(enabled=!managementBusy,onClickLabel="修改标题"){beginRename(logical,title)}
   .horizontalScroll(titleScroll).padding(vertical=6.dp),contentAlignment=Alignment.CenterStart){
   Text(singleLineHistoryTitle(title),style=ReadingTitleTypography.copy(fontSize=18.sp),maxLines=1,softWrap=false)
  }
  if(view==ConversationView.TRANSCRIPT){
   val single=speakerFilterKey
   val enabled=remember(turns,speakerChoices,single,peopleLoaded){
    (single?.person==null||peopleLoaded)&&turns.any{it.final&&it.displayText.isNotBlank()&&(single==null||speakerChoices[it.id]?.key==single)}
   }
   WorkspaceIcons(view,openInfo,if(!enabled)null else {{offer(ConversationExportSelection.Transcript(single))}})
  }else WorkspaceIcons(view,openInfo,exportSlot.value)

 }
 if(logical==null){
  val visibleMonth by remember(groups,scroll,zone){
   val byKey=groups.associateBy{"group:"+it.logicalId}
   derivedStateOf{scroll.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull{byKey[it.key]?.sortAt?.dayAt(zone)}}
  }
  val fallback=visibleMonth?:quoteRows.firstOrNull()?.sortAt?.dayAt(zone)?:jump?:from.takeIf{it.isNotBlank()}?.let{LocalDate.parse(it)}
   ?:groups.firstOrNull()?.sortAt?.dayAt(zone)?:LocalDate.now(zone)
  HistoryBar(criteria,available,if(from==until)from else "$from 至 $until",query,search,
   month=YearMonth.from(fallback),onCalendar={calendarMonth=it},clearDates={from="";until="";jump=null;seek=false},
   onPerson={filterPerson=it;jump=null;seek=false},
   onSource={origin=it;jump=null;seek=false},onFavorite={favorites=it;jump=null;seek=false},
   toggleSearch={search=!search},onQuery={query=it;jump=null;seek=false},
   canImport=canImport&&importGeneration==null,onImport={pickImport(null)},onImportTasks={showImportTasks=true})
  if(showImportTasks)AlertDialog(
   onDismissRequest={showImportTasks=false},title={Text("导入任务")},
   text={FormBody{
    AudioImportQueue(generation){id->
     showImportTasks=false
     selectionAction++;destination=null;selected=id;view=ConversationView.TRANSCRIPT
     scrollRequest=HistoryScroll(id,ConversationView.TRANSCRIPT)
    }
   }},confirmButton={TextButton(onClick={showImportTasks=false}){Text("关闭")}}
  )
 }
 if(logical!=null){
  ConversationViewTabs(view){next->if(view!=next){destination=null;returnTo=null;pendingReference=null;move(next)}}
  if(view==ConversationView.TRANSCRIPT){
   Box(Modifier.fillMaxWidth().padding(horizontal=12.dp)){
    TranscriptToolbar(speakerOptions,selectedSpeaker,turns.size,filtered.size,
     lens.searching,lens.query,lens.context!=null,onContextBack=::restoreReading,
     onShowAll={val anchor=currentAnchor();lens.reset(anchor)},
     onSearch={if(it)lens.searching=true else restoreReading()},
     onQuery={text->
      if(text!=lens.query){
       val anchor=currentAnchor();destination=null;pendingPlay=null;scrollRequest=null
       lens.editing=null;lens.pending=anchor;lens.query=text
      }
     },onSelect={filterSpeaker(it)},onRevisions={showRevisions=true},onInsights={showInsights=true})
   }
   if(!cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled&&segments.isNotEmpty()&&segments.all{it.endedAt!=null})
    WholeSpeakerMergeAction(logical,generation,loadedTurns?.any{it.final}==true,onNotice)
   HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
  }
 }
 // Keep a restored history viewport detached until its data window is present. Attaching it to
 // a single loading item would clamp the stored index to zero on return from another tab.
 val loading=if(logical==null)!loaded else view==ConversationView.TRANSCRIPT&&
  (loadedTurns==null||speakerFilterKey?.person!=null&&!peopleLoaded)
 if(loading)Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){CircularProgressIndicator(Modifier.size(24.dp),strokeWidth=2.dp)}
 else CompositionLocalProvider(LocalWorkspaceExport provides exportSlot){
  val margin=if(androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp<360)15.dp else if(logical!=null)18.dp else 21.dp
  val switchMotion=key(logical,generation){readingMotion(view,lens.speaker,lens.context)}
  LazyColumn(state=scroll,modifier=Modifier.weight(1f).then(switchMotion),contentPadding=PaddingValues(start=margin,end=margin,bottom=20.dp)){

  if(logical==null){
   item(key="history-memory"){
    if(query.isBlank()&&origin.isEmpty()&&filterPerson==null&&!favorites&&from.isEmpty()&&until.isEmpty()&&jump==null)
     MemoryHistoryStrip()
   }
   if(newerAvailable||newerGroups?.requested!=newerLimit)item(key="history-head"){
    Box(Modifier.fillMaxWidth().padding(10.dp),contentAlignment=Alignment.Center){CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)}
   }
   items(quoteRows,key={"quote:"+it.turn.id}){hit->
    Surface(onClick={
     selectionAction++;selected=hit.logicalId;view=ConversationView.TRANSCRIPT
     destination=HistoryAnchor(hit.logicalId,generation,hit.turn.id,hit.turn,playNow=true);sourceSelection++
    },modifier=Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.medium,color=MaterialTheme.colorScheme.surfaceContainerLow){
     Column(Modifier.padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
      Text(hit.title,style=MaterialTheme.typography.titleSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
      Text(listOfNotNull(hit.speaker.takeIf{it.isNotBlank()},recordingTime(hit.position/16_000),
       java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(hit.spokenAt))).joinToString(" · "),
       style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
      Text(hit.turn.displayText,maxLines=3,overflow=TextOverflow.Ellipsis)
     }
    }
   }
   itemsIndexed(groups,key={_,group->"group:"+group.logicalId}){i,group->
    val day=group.sortAt.dayAt(zone)
    val prior=groups.getOrNull(i-1)?.sortAt?.dayAt(zone)
    val previousPinned=pin&&groups.getOrNull(i-1)?.pinnedAt!=null
    val heading=when{
     pin&&group.pinnedAt!=null->"置顶".takeIf{i==0}
     previousPinned||prior!=day->historyDayTitle(day,LocalDate.now(zone))
     else->null
    }
    if(heading!=null)Text(heading,style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,
     fontWeight=FontWeight.SemiBold,modifier=Modifier.padding(top=12.dp,bottom=3.dp))
    Surface(Modifier.fillMaxWidth(),color=MaterialTheme.colorScheme.background){
    Column(Modifier.fillMaxWidth().combinedClickable(onLongClickLabel="管理会话",onLongClick={management=group},onClick={
     selectionAction++;destination=null;selected=group.logicalId
     scrollRequest=HistoryScroll(group.logicalId,ConversationView.TRANSCRIPT)
    }).heightIn(min=67.dp).padding(vertical=9.dp),verticalArrangement=Arrangement.spacedBy(3.dp,Alignment.CenterVertically)){
     val info=remember(group.info){group.sessionInfo()}
     val row=details[group.logicalId]
     Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
      Text(group.title.ifBlank{info?.optString("name").orEmpty().ifBlank{java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(group.startedAt))}},style=MaterialTheme.typography.titleMedium.copy(fontSize=16.sp,lineHeight=23.sp),fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f,fill=false))
       MemoryHistoryBadge(group.logicalId)
      if(group.pinnedAt!=null)Icon(Icons.Outlined.PushPin,"置顶",Modifier.size(16.dp))
      if(group.favoritedAt!=null)Icon(Icons.Filled.Star,"已收藏整场对话",Modifier.size(16.dp),tint=MaterialTheme.colorScheme.primary)
     }
     val imported=info?.optString("source")=="IMPORT"
     HistorySubtitle(group,row?.names.orEmpty(),info?.optString("place").orEmpty().trim(),zone,imported)
     row?.Suggestions(group.logicalId)
     if(imported&&row?.checkProgress==true)ImportTranscriptProgress(group.logicalId,generation)
     val status=if(group.reviewPending>0)"${group.reviewPending} 项原音待核对"
      else if(group.endedAt==null&&capture.logicalId==group.logicalId&&capture.mode in setOf("ACTIVE","ENROLLING"))"正在录音"
      else if(group.endedAt==null)"录音尚未完整保存"else ""
     if(status.isNotBlank())Text(status,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
     if(group.labels.isNotBlank())Text(group.labels,style=MaterialTheme.typography.labelSmall)
    }
    }
    HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
   }
   if(!loaded||readGroups?.requested!=limit||historyHasMore)item(key="history-tail"){Box(Modifier.fillMaxWidth().padding(10.dp),contentAlignment=Alignment.Center){
    CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)
   }}
   else if(groups.isEmpty()&&quoteRows.isEmpty())item(key="empty-history"){
    val filtered=query.isNotBlank()||origin.isNotBlank()||filterPerson!=null||favorites||from.isNotBlank()||until.isNotBlank()||jump!=null
    if(filtered)SettingNote("没有符合条件的对话。试试更换日期、人物或来源。")
    else {
     SettingNote("还没有对话。录音结束后会显示在这里，也可以导入已有录音。")
     if(canImport&&importGeneration==null)SettingRow("导入本地音频",icon=JournalIcons["FolderInput"]){pickImport(null)}
    }
   }
  }else{
   item(key="session-header"){
    HistoryBookmarks(logical,generation,segments){play(it)}
    if(segments.isNotEmpty()){
     for(gap in gaps.filter{it.reason=="CALL_OCCUPIED"}){
      val clock=java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM)
      val start=clock.format(java.util.Date(gap.startedAt))
      val until=gap.endedAt?.let{" 至 "+clock.format(java.util.Date(it))}.orEmpty()
      Text("通话缺口 · $start$until · 此间未录音",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
     }
    }
   }
   when(view){
    ConversationView.TRANSCRIPT->{
     if(importedId!=null)item(key="transcript-progress"){
      Column{
       ImportTranscriptProgress(importedId,generation,onSettings={onImportSettings(importedId)})
       NumberedImportRetry(segmentIds,generation)
      }
     }
     items(filtered,key={row->"turn:"+row.id}){row->
      val segment=segmentById[row.recordingId]
      val time=if(TranscriptReducer.hasAudioAnchor(row)&&segment!=null){
       val clock=recordingTime((offsets.getValue(segment.id)+row.startSample)/16000)
       if(segments.size>1)"段${ordinals[segment.id]} · $clock" else clock
      }else "未定位"
      Column {
        val speaker=if(row.final)speakerChoices[row.id]?:ReadingSpeaker("未标注",ReadingSpeakerKey(),"未标注",counted=false)
         else ReadingSpeaker("临时字幕",ReadingSpeakerKey(),"临时字幕",counted=false)
        val anchor=ReadingAnchor(row.id,turnOrder.getValue(row.id),0)
        val canFilter=row.id in speakerChoices&&speaker.key!=speakerFilterKey
        TranscriptParagraph(row,speaker,time,
        focused=row.id==lens.context||row.id==index?.let{turns[it].id}||playback.sourceId==row.id,
        search=if(lens.context==null)lens.query else "",sampleAvailable=row.id in clips,
        onCorrect={lens.editing=anchor;onIdentity(row)},onSample={message="";clipDialog=clips[row.id]},
        onEdit={lens.editing=anchor;onEdit(row)},onTask={taskQuote=row},
        onRevisions={showTurnRevisions(row.id)},
        onOnly=if(!canFilter)null else {{filterSpeaker(speaker,anchor)}},
        onContext=if(lens.context!=null||!lens.filtered)null else {{
         val previous=currentAnchor();destination=null;scrollRequest=null;pendingPlay=null
         lens.expand(anchor,previous)
        }},
        onPlay={
         when{
          segment==null->message="找不到这段文字对应的录音，可长按编辑文字。"
          !TranscriptReducer.hasAudioAnchor(row)->message="已保存文字，缺少准确的录音时间，暂时无法点播这一句。可长按编辑文字。"
          else->play(HistoryAudioSelection(segment,row.startSample,row.endSample,row))
         }
        })
       if(!lens.filtered||lens.context!=null)assistantReplies[row.id]?.takeIf{it.sourceRevision==row.revision&&!row.hidden}
        ?.let{MeetingAnswerCard(it)}
      }
     }
     if(filtered.isEmpty()&&(importedId==null||lens.filtered))item(key="empty-transcript"){
      Column(Modifier.fillMaxWidth().padding(vertical=24.dp),horizontalAlignment=Alignment.CenterHorizontally){
       Text(if(lens.filtered)"未找到匹配的发言" else "暂无转写")
       if(lens.filtered)TextButton(onClick={restoreReading()}){Text(if(lens.searching)"清空搜索" else "查看全部")}
      }
     }
     if(highlight!=null&&loadedTurns!=null&&index==null&&pinnedTurn==null)item(key="old-source"){
      TextButton(onClick={showTurnRevisions(highlight)}){
       Text("源话轮已替换，查看保留的修订记录")
      }
     }
    }
    ConversationView.MINUTES->item(key="minutes"){key(logical,generation){Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
     LogicalSummaryPanel(logical,generation,sourceVersion,template,onTemplate={template=it},
      onSource={pendingReference=it},onInfo=openInfo,onExport=::offer,onReady={viewReady=it})
    }}}
    ConversationView.TASKS->item(key="tasks"){key(logical,generation){Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
     ConversationTaskPane(logical,generation,sourceVersion,onSource={locateSource(it.id,it)},onInfo=openInfo,onExport=::offer,
      onNotice={message=it},onReady={viewReady=it},onFromQuote={chooseQuote=true})
    }}}
    ConversationView.CHAPTERS->item(key="chapters"){key(logical,generation){Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
     ConversationChapterPane(logical,generation,sourceVersion,ordinals,offsets,onSource={locateSource(it.id,it)},
      onPlay={audio,ticket->play(audio,ticket,ConversationView.CHAPTERS)},onInfo=openInfo,onExport=::offer,onNotice={message=it},onReady={viewReady=it})
    }}}
    ConversationView.MAP->item(key="map"){key(logical,generation){Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
     ConversationMapPane(logical,generation,mapState,coroutine,onSource={locateSource(it.id,it)},onInfo=openInfo,onExport=::offer,onNotice={message=it},onReady={viewReady=it})
    }}}
   }
  }
 }
 }
 }
 }
 exportRequest?.let{ConversationExportSheet(it,exporter){exportRequest=null}}
 leaveDraft?.let{action->AlertDialog(onDismissRequest={leaveDraft=null},title={Text("放弃未保存的导图修改？")},
  text={DialogText("保存过的版本会保留。")},confirmButton={TextButton(onClick={leaveDraft=null;mapState.draft=null;action()}){Text("放弃修改")}},
  dismissButton={TextButton(onClick={leaveDraft=null}){Text("继续编辑")}})}

 LaunchedEffect(message){if(message.isNotBlank()){onNotice(message);message=""}}
 if(playbackStatus !in setOf("未播放","本机播放中","正在定位本机音频"))Text(playbackStatus)
 if(showRevisions)selected?.let{ConversationRevisionDialog(it,store){showRevisions=false}}
 if(showInsights)selected?.let{logical->HistoryInsights(store,logical,generation,turns,segmentById,
  onSource={row->showInsights=false;locateSource(row.id,row)},onDismiss={showInsights=false})}
 clipDialog?.let{clip->HistorySampleDialog(clip,people,timelineOffset=offsets[clip.source.row.recordingId]?:0L,onSaved={registration->clipDialog=null;message=registration.message},onDismiss={clipDialog=null})}

 if(pendingPlay?.stage in setOf(HistoryPlayStage.WAIT_CONSENT,HistoryPlayStage.CHECK_SOURCE))AlertDialog(
  onDismissRequest={pendingPlay=null},title={Text("暂停录音后播放？")},
  text={DialogText("避免原音播放被麦克风再次录入。暂停期间不录音。听完后请手动恢复录音。")},
  confirmButton={TextButton(enabled=pendingPlay?.stage==HistoryPlayStage.WAIT_CONSENT,onClick={
   pendingPlay?.takeIf{it.stage==HistoryPlayStage.WAIT_CONSENT}?.let{pendingPlay=it.copy(stage=HistoryPlayStage.CHECK_SOURCE)}
  }){Text(if(pendingPlay?.stage==HistoryPlayStage.CHECK_SOURCE)"正在核对原音" else "暂停录音并播放")}},dismissButton={TextButton(onClick={pendingPlay=null}){Text("取消")}})
 revisions?.let{rows->AlertDialog(onDismissRequest={revisions=null},title={Text("转写修订记录")},text={Column(Modifier.heightIn(max=420.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())){rows.forEach{row->Text("修订${row.revision} · ${revisionSource(row.actor)}");Text(row.text);HorizontalDivider()};if(rows.isEmpty())Text("未保留可用修订")}},confirmButton={TextButton(onClick={revisions=null}){Text("关闭")}})}
}
