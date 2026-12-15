package cn.anran.aiassistant.direct

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import cn.anran.aiassistant.direct.ui.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.domain.CloudUsageBudget
import cn.anran.aiassistant.direct.ui.TaskPanel
import cn.anran.aiassistant.direct.ui.HistoryPanel
import cn.anran.aiassistant.direct.ui.HistoryFocus
import cn.anran.aiassistant.direct.maintenance.BackupCoordinator
import cn.anran.aiassistant.direct.maintenance.RestoreCoordinator
import cn.anran.aiassistant.direct.maintenance.ClearCoordinator
import cn.anran.aiassistant.direct.maintenance.CleanupJobs
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.ui.ClearProgressPanel
import cn.anran.aiassistant.direct.ui.RestoreProgressPanel
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.ui.AssistantTheme
import cn.anran.aiassistant.direct.ui.PeoplePanel
import cn.anran.aiassistant.direct.ui.IdentityCorrection
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.cloud.VoiceJobs
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.CloudJobs
import cn.anran.aiassistant.direct.platform.BirthdayNotifications
import cn.anran.aiassistant.direct.platform.BirthdayCalendarSync
import cn.anran.aiassistant.direct.platform.TaskCalendarSync
import cn.anran.aiassistant.direct.platform.CapturePrivacy
import cn.anran.aiassistant.direct.platform.CapturePrivacyStep
import cn.anran.aiassistant.direct.platform.PendingCapturePermission
import cn.anran.aiassistant.direct.platform.MicrophonePermissionRequest
import cn.anran.aiassistant.direct.platform.InstallationPrivacyChoice
import cn.anran.aiassistant.direct.export.ConversationExportActivityState
import cn.anran.aiassistant.direct.export.bindConversationExportPicker
import cn.anran.aiassistant.direct.strategy.VoiceOutputAudition
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

// Keep PCM progress and meter changes in the recorder and live view that draw them.
internal data class CaptureNavigation(
 val mode:String,val logical:String?,val recording:String?,val endLogical:String?,
 val idle:Boolean,val keepAwake:Boolean,val automaticListening:Boolean,
){
 constructor(view:CaptureView,microphoneOwner:String?):this(view.mode,view.logicalId,
  view.sessionId?:view.outputSourceRecording,view.logicalId?:view.pausedEndLogical,
  canShowStandby(view,microphoneOwner),keepLiveTranscriptAwake(true,view),view.automaticListening)

 fun liveLogical(recordings:()->List<Recording>):String? = logical?:endLogical?:recording?.let{id->
  recordings().firstOrNull{it.id==id}?.let{it.logicalId.ifBlank{it.id}}
 }
}

@Composable private fun <T> liveRows(logical:String?,observe:(String)->Flow<List<T>>):State<List<T>> =
 key(logical){
  if(logical==null)remember{mutableStateOf(emptyList<T>())}
  else remember{observe(logical)}.collectAsStateWithLifecycle(emptyList())
 }

// Keep optional lifecycle collectors in their own composition group as pages enter and leave.
@Composable private fun <T> pageRows(enabled:Boolean, observe:()->Flow<List<T>>):State<List<T>?> =
 key(enabled){
  if(enabled)remember{observe()}.collectAsStateWithLifecycle(null)
  else remember{mutableStateOf<List<T>?>(null)}
 }

class MainActivity:ComponentActivity(){
 private val privacyDisclosure=MutableStateFlow(false)
 private val microphoneUnavailable=MutableStateFlow(false)
 private val microphoneSettingsHint=MutableStateFlow(false)
 private var privacyPending:PendingCapturePermission?=null
 private var microphoneRequest:MicrophonePermissionRequest?=null
 private var restoredMicrophoneResult:MicrophonePermissionRequest?=null
 private val message=MutableStateFlow("")
 private val birthdayNotice=MutableStateFlow(false)
 private val guardNotice=MutableStateFlow(false)
 private fun consumeGuardIntent(intent:Intent){
  if(intent.getBooleanExtra("open_recording_guard",false)){
   intent.removeExtra("open_recording_guard")
   guardNotice.value=true
  }
 }
 private val audioImporter by lazy { ViewModelProvider(this)[AudioImportActivityState::class.java] }
 private val startingStandby=MutableStateFlow(false)
 private var standbyStartWatch:Job?=null
 private data class SystemAudioRequest(val capture:PendingCapturePermission,val owner:String,val commandVersion:Long,val logicalId:String?)
 private data class ConversationEndRequest(val target:ConfirmedConversationEnd,val closeSensing:Boolean)
 private var systemAudioRequest:SystemAudioRequest?=null
 private var systemAudioStartup:Job?=null
 private val captureNoticeRequest=MutableStateFlow(false)
 private val captureNoticePermission=registerForActivityResult(ActivityResultContracts.RequestPermission()){granted->
  captureNoticeRequest.value=false
  if(granted)runCatching{cn.anran.aiassistant.direct.capture.CaptureFailureNotifications.deliver(this)}
 }
 private val playbackPermission=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){result->
  val pending=systemAudioRequest
  systemAudioRequest=null
  val capture=CaptureStatus.state.value
  if(pending!=null&&pending.owner==CaptureStatus.service.get()&&
   matchesSystemAudioRequest(pending.commandVersion,CaptureStatus.systemAudioCommandVersion.get(),pending.logicalId,capture.logicalId)&&
   pending.capture.canContinue(generation(),OperationGate.epoch.get(),!OperationGate.busy)&&systemAudioSelected()){
   val grant=result.data.takeIf{result.resultCode==Activity.RESULT_OK}
   if(grant==null){
    CaptureStatus.systemAudio.update{current->
     if(current==SystemAudioState.READY||current==SystemAudioState.RECORDING)current else SystemAudioState.DENIED
    }
   }else if(captureCanAddSystemAudio(capture)&&canContinue(pending.capture)){
    try{CaptureService.addSystemAudio(this,grant,pending.owner,pending.capture.generation,pending.capture.epoch,pending.commandVersion,pending.logicalId)}
    catch(_:Exception){message.value="系统声音未能接入，麦克风继续录音"}
   }
  }
 }
 private val mic=registerForActivityResult(ActivityResultContracts.RequestPermission()){granted->
  val requested=microphoneRequest?:restoredMicrophoneResult
  microphoneRequest=null
  restoredMicrophoneResult=null
  if(granted&&hasMicrophone()){
   if(requested is MicrophonePermissionRequest.Capture)continueCapture(requested.pending)
   if(requested==MicrophonePermissionRequest.StartAgain)message.value="麦克风已授权，请重新点击开始采集"
  }else when(requested){
   is MicrophonePermissionRequest.Capture->microphoneUnavailable.value=true
   MicrophonePermissionRequest.PermissionOnly->microphoneSettingsHint.value=true
   else->Unit
  }
 }
 override fun onKeyDown(code:Int,event:android.view.KeyEvent):Boolean {if(cn.anran.aiassistant.direct.capture.ReminderMediaControls.key(event))return true;return super.onKeyDown(code,event)}
 override fun onKeyUp(code:Int,event:android.view.KeyEvent):Boolean {if(cn.anran.aiassistant.direct.capture.ReminderMediaControls.key(event))return true;return super.onKeyUp(code,event)}
 override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState)
  val conversationExporter=ViewModelProvider(this)[ConversationExportActivityState::class.java]
  bindConversationExportPicker(this,conversationExporter)
  val privacy=CapturePrivacy.choice(this)
  privacyDisclosure.value=CapturePrivacy.showOnLaunch(privacy)||
   (privacy!=InstallationPrivacyChoice.ACCEPTED&&savedInstanceState?.getBoolean("privacy_disclosure")==true)
  restoredMicrophoneResult=when(savedInstanceState?.getString("microphone_request")){
   "permission_only"->MicrophonePermissionRequest.PermissionOnly
   "start_again"->MicrophonePermissionRequest.StartAgain
   else->null
  }
  savedInstanceState?.getBundle("system_audio_request")?.let{saved->
   val owner=saved.getString("owner")?:return@let
   val request=PendingCapturePermission(CaptureService.SYSTEM_AUDIO_ACTION,saved.getLong("generation",-1),saved.getLong("epoch",-1))
   systemAudioRequest=SystemAudioRequest(request,owner,saved.getLong("command_version",-1),saved.getString("logical_id"))
  }
  if(savedInstanceState==null&&intent?.action==BirthdayNotifications.OPEN_ACTION)birthdayNotice.value=true
  if(savedInstanceState==null)intent?.let(::consumeGuardIntent)
  if(savedInstanceState==null)intent?.let(::receiveSharedAudio)
  else if(!audioImporter.restorePending(this,savedInstanceState,generation()))message.value="文件读取授权或草稿已失效，请重新选择要导入的文件"
  ClearCoordinator.initialize(applicationContext)
  if(!ClearCoordinator.state.value.pending)RestoreCoordinator.initialize(applicationContext)
  setContent {
   val appearance=rememberAppearance()
   val motion=rememberMotionPreference()
   AssistantTheme(appearance.dark,motion.reduced) {
   val background=MaterialTheme.colorScheme.background.toArgb()
   val navigationColor=MaterialTheme.colorScheme.surfaceContainer.toArgb()
   SideEffect {
    WindowCompat.getInsetsController(window,window.decorView).apply{
     isAppearanceLightStatusBars=!appearance.dark
     isAppearanceLightNavigationBars=!appearance.dark
    }
    @Suppress("DEPRECATION")
    window.statusBarColor=background
    @Suppress("DEPRECATION")
    window.navigationBarColor=navigationColor
   }
   val restore by RestoreCoordinator.state.collectAsState()
   val clear by ClearCoordinator.state.collectAsState()
   val seed = cn.anran.aiassistant.direct.identity.CloudTestSeed
   var chooseStart by remember(restore.uiEpoch){mutableStateOf(seed.needsChoice(this@MainActivity))}
   if(chooseStart){
    FirstInstallPanel(restore,clear,onReady={chooseStart=false})
    return@AssistantTheme
   }
   LaunchedEffect(restore.uiEpoch,clear.uiEpoch){
    if (!OperationGate.startupBarrier.get()){
     if(restore.uiEpoch>0)seed.start(applicationContext)
     cn.anran.aiassistant.direct.capture.CaptureRecovery.initialize(applicationContext)
     startBackgroundWork()
    }
   }
   key(restore.uiEpoch,clear.uiEpoch){
   CompositionLocalProvider(cn.anran.aiassistant.direct.ui.LocalDirectoryCache provides remember{cn.anran.aiassistant.direct.ui.DirectoryCache()}){
   var page by rememberSaveable{mutableIntStateOf(0)}
   var historyFocus by remember{mutableStateOf<HistoryFocus?>(null)}
   var peopleEvidenceReturn by rememberSaveable{mutableStateOf<String?>(null)}
   var peopleEvidenceOrigin by rememberSaveable{mutableStateOf<String?>(null)}
   val coroutine=rememberCoroutineScope()
   val privacyPendingUi by privacyDisclosure.collectAsState()
   val missingMicrophone by microphoneUnavailable.collectAsState()
   val showMicrophoneHint by microphoneSettingsHint.collectAsState()
   val capture=CaptureStatus.state.collectAsStateWithLifecycle()
   val microphoneOwner=CaptureStatus.owner.get()
   val navigation by remember(capture,microphoneOwner){derivedStateOf(structuralEqualityPolicy()){
    CaptureNavigation(capture.value,microphoneOwner)
   }}
   val systemAudio by CaptureStatus.systemAudio.collectAsStateWithLifecycle()
   var endRequest by remember { mutableStateOf<ConversationEndRequest?>(null) }
   val endLogical=navigation.endLogical
   val owner=CaptureStatus.service.get()
   val endConfirm=endRequest?.target?.matches(owner,endLogical)==true
   fun requestEnd(closeSensing:Boolean){
    if(endLogical!=null&&owner!=null)endRequest=ConversationEndRequest(ConfirmedConversationEnd(owner,endLogical),closeSensing)
    else if(owner!=null&&closeSensing&&!capture.value.pausedConversation)start("STOP",ConfirmedConversationEnd(owner,null))
   }
   val starting by startingStandby.collectAsStateWithLifecycle()
   val captureIdle=navigation.idle
   val backupState by BackupCoordinator.state.collectAsState()
   val notice by message.collectAsState()
   val store=remember{LocalStore.get(this)}
   var identityEdit by remember{mutableStateOf<Utterance?>(null)}
   var editing by remember{mutableStateOf<TranscriptEditRequest?>(null)}
   val openTranscriptEdit:(Utterance)->Unit={row->editing=TranscriptEditRequest(row,generation())}
   val usagePrefs=remember{getSharedPreferences("settings",MODE_PRIVATE)}
   val generation=usagePrefs.getLong("generation",0)
   var savedSettingsPath by rememberSaveable(generation){mutableStateOf<List<String>>(emptyList())}
   val settingsPath=remember(savedSettingsPath){validSettingsPath(savedSettingsPath)}
   val settingsPage=settingsPath.lastOrNull()
   var returnFromSettingsTarget by rememberSaveable(generation){mutableStateOf<Int?>(null)}
   var settingsPerson by rememberSaveable(generation){mutableStateOf<String?>(null)}
   fun returnToSettings(){
    returnFromSettingsTarget=null
    settingsPerson=null
    page=4
   }
   var importSettingsReturn by rememberSaveable{mutableStateOf<String?>(null)}
   var lastHistoryLogical by rememberSaveable{mutableStateOf<String?>(null)}
   var historyDetail by rememberSaveable{mutableStateOf(false)}
   var linkedHistoryDetail by rememberSaveable{mutableStateOf(false)}
   var projectFromProfile by remember{mutableStateOf<Pair<String,Long>?>(null)}
   var filterFromProfile by remember{mutableStateOf<Pair<String,Long>?>(null)}
   var historyBack by remember{mutableIntStateOf(0)}
   var historyExitGuard by remember{mutableStateOf<((()->Unit)->Unit)?>(null)}
   var personDetail by rememberSaveable{mutableStateOf<String?>(null)};var personBack by remember{mutableIntStateOf(0)}
   var personNotice by rememberSaveable{mutableIntStateOf(0)}
   var historyOrigin by rememberSaveable{mutableStateOf<Int?>(null)}
   val pageStates=rememberSaveableStateHolder()
   val externalHistoryKey="linked-history"
   val currentHistoryDetail=if(historyOrigin!=null)linkedHistoryDetail else historyDetail
   fun leaveLinkedHistory(){
    historyFocus=null
    historyOrigin=null
    filterFromProfile=null
    projectFromProfile=null
    linkedHistoryDetail=false
    peopleEvidenceOrigin=null
    pageStates.removeState(externalHistoryKey)
   }
   val snackbar=remember{SnackbarHostState()}
   LaunchedEffect(notice){if(notice.isNotBlank())snackbar.showSnackbar(notice)}
   fun openHistory(target:HistoryFocus,personOrigin:String?=null){
    val open={
     if(page!=1){leaveLinkedHistory();historyOrigin=page;peopleEvidenceOrigin=personOrigin}
     historyFocus=target
     page=1
    }
    val guard=historyExitGuard.takeIf{page==1}
    if(guard!=null)guard(open)else open()
   }
   fun source(recording:String,id:String)=openHistory(HistoryFocus(recording,id))
   val backAction:(()->Unit)?=if(page==4&&settingsPage!=null)({
    savedSettingsPath=settingsPath.dropLast(1)
    if(savedSettingsPath.isEmpty()){
     importSettingsReturn?.let{recording->page=1;historyFocus=HistoryFocus(recording,"")}
     importSettingsReturn=null
    }
   })else if(page!=0)({
    if(page==1&&currentHistoryDetail&&(filterFromProfile!=null||projectFromProfile!=null)){historyBack++}else if(page==1&&(currentHistoryDetail||historyOrigin!=null)){
     val origin=historyOrigin
     if(origin!=null){
      val personOrigin=peopleEvidenceOrigin
      leaveLinkedHistory()
      if(origin==3)peopleEvidenceReturn=personOrigin
      page=origin
     }else historyBack++
    }else if(page==3&&personDetail!=null)personBack++
    else if(page==returnFromSettingsTarget)returnToSettings()
    else page=0
   })else null
   BackHandler(enabled=backAction!=null){backAction?.invoke()}
   val maintenanceUi=clear.busy||clear.pending||restore.busy||restore.pending||restore.review!=null||backupState.busy
   val importState by audioImporter.state.collectAsStateWithLifecycle()
   val sharedInput by audioImporter.shared.collectAsStateWithLifecycle()
   val importRecoveryReady by audioImporter.recoveryReady.collectAsStateWithLifecycle()
   LaunchedEffect(importState,maintenanceUi){
    val result=importState
    if(maintenanceUi)return@LaunchedEffect
    when(result){
     AudioImportState.Idle->audioImporter.resumeConfirmed(this@MainActivity,generation())
     is AudioImportState.Notice->if(audioImporter.acknowledge(result))lifecycleScope.launch{snackbar.showSnackbar(result.text)}
     else->Unit
    }
   }
   LaunchedEffect(showMicrophoneHint,maintenanceUi){
    if(showMicrophoneHint&&!maintenanceUi){
     val result=snackbar.showSnackbar("麦克风未授权，可继续查看已有记录",actionLabel="去设置",withDismissAction=true)
     microphoneSettingsHint.value=false
     if(result==SnackbarResult.ActionPerformed)openMicrophoneSettings()
    }
   }
   var budget by remember{mutableStateOf(CloudUsageBudget(usagePrefs.getInt(CloudUsageBudget.AUDIO_LIMIT,0),usagePrefs.getInt(CloudUsageBudget.TEXT_LIMIT,0)))}
   val reading=rememberUsageReading(!maintenanceUi&&(budget.enabled||(page==4&&settingsPage in setOf("costM","costDetailM"))))
   fun openPage(target:Int,nextSettings:String?=null,returnToImport:String?=null){
    if(page==target&&nextSettings==null)return
    val apply={
     returnFromSettingsTarget=null
     settingsPerson=null
     if(target==4&&nextSettings!=null){savedSettingsPath=nextSettingsPath(emptyList(),nextSettings);importSettingsReturn=returnToImport}
     page=target
    }
    val guard=historyExitGuard.takeIf{page==1}
    if(guard==null)apply()else guard(apply)
   }
   CloudUsageNotice(reading,budget,snackbar){openPage(4,"diagnostics")}
   val openGuard by guardNotice.collectAsState()
   LaunchedEffect(openGuard,maintenanceUi,editing,identityEdit,privacyPendingUi,missingMicrophone,endConfirm){
    if(openGuard&&!maintenanceUi&&editing==null&&identityEdit==null&&!privacyPendingUi&&!missingMicrophone&&!endConfirm){
     openPage(4,"recordingGuard")
     guardNotice.value=false
    }
   }
   val openBirthday by birthdayNotice.collectAsState()
   LaunchedEffect(openBirthday,maintenanceUi,editing,identityEdit,privacyPendingUi,missingMicrophone,endConfirm){
    if(openBirthday&&!maintenanceUi&&editing==null&&identityEdit==null&&!privacyPendingUi&&!missingMicrophone&&!endConfirm){
     openPage(3)
     personNotice++
     birthdayNotice.value=false
    }
   }
   val showBrand=page==0
   val standby=page==0&&!maintenanceUi&&captureIdle
   val livePage=page==0&&!maintenanceUi&&!captureIdle
   val liveRecords=pageRows(livePage){store.recordings().observe()}
   val liveLogical=if(livePage)navigation.liveLogical{liveRecords.value.orEmpty()}else null
   val transcripts by liveRows(liveLogical){store.business().liveTranscript(it)}
   val peopleResult=pageRows(!maintenanceUi&&(page==0||page==1||identityEdit!=null)){store.voices().people()}
   val endedSession=rememberConversationReceipt(page==0&&!maintenanceUi,navigation.endLogical,navigation.mode,generation,navigation.recording)
   val playbackActive by remember{LocalPlayback.state.map{it.label.isNotBlank()}.distinctUntilChanged()}
    .collectAsStateWithLifecycle(initialValue=remember{LocalPlayback.state.value.label.isNotBlank()})
   if(livePage&&navigation.keepAwake){
    val host=androidx.compose.ui.platform.LocalView.current
    androidx.lifecycle.compose.LifecycleResumeEffect(host){
     val previous=host.keepScreenOn
     host.keepScreenOn=true
     onPauseOrDispose{host.keepScreenOn=previous}
    }
   }
   val backInHeader=backAction.takeIf{page==returnFromSettingsTarget||(page==1&&historyOrigin!=null&&!currentHistoryDetail&&projectFromProfile==null&&historyFocus==null)||(page==3&&personDetail!=null)||(page==4&&settingsPage!=null)}
   var historySection by remember(generation){mutableStateOf<MutableState<Boolean>?>(null)}
   val destinationDepth=if(page==4)settingsPath.size else if(page==3&&personDetail!=null||page==1&&(currentHistoryDetail||historyFocus!=null||projectFromProfile!=null))1 else 0
   WorkbenchShell(page=page,historySection=historySection.takeIf{page==1&&!maintenanceUi},title=if(showBrand)"听见" else if(page==4&&settingsPage!=null)SettingsTitles[settingsPage]?:WorkbenchLabels[page]else if(page==3&&personDetail!=null)personDetail!! else WorkbenchLabels[page],brand=showBrand,expandedRecorder=page==0&&!maintenanceUi&&navigation.endLogical!=null&&!playbackActive,
    showRecorder=!maintenanceUi&&(playbackActive||navigation.endLogical!=null||!captureIdle&&navigation.mode !in setOf("MONITORING","WAKE_STANDBY")||page!=0&&!captureIdle),
    playing=playbackActive,active=navigation.mode=="ACTIVE",
    navigation=remember{androidx.lifecycle.ViewModelProvider(this@MainActivity)[MemoryNavigation::class.java]},available=!maintenanceUi,
    memorySource={openHistory(it)},standby=standby,back=backInHeader,onPage={openPage(it)},host=snackbar,depth=destinationDepth,
    recorderNotice=SYSTEM_AUDIO_DENIED.takeIf{!maintenanceUi&&!standby&&systemAudio==SystemAudioState.DENIED&&navigation.mode in setOf("ACTIVE","MONITORING")},recorder={expanded->
    WorkbenchRecorder(capture.value,enabled=!maintenanceUi,expanded=expanded,rows=if(expanded)transcripts else emptyList(),
      onInspect={row->source(row.recordingId,row.id)},onStart={start("LISTEN")},onDirect={start("DIRECT")},onPause={start("PAUSE")},onResume={start("RESUME")},
      onEnd={requestEnd(closeSensing=false)},
      onStop={requestEnd(closeSensing=true)},
      onSystemAudioEnabled=::systemAudioEnabled)
   }){
    if(maintenanceUi)Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
     if(clear.busy||clear.pending)ClearProgressPanel(clear)else if(restore.busy||restore.pending||restore.review!=null)RestoreProgressPanel(restore)else{Text(backupState.message);LinearProgressIndicator(Modifier.fillMaxWidth())}
    }else pageStates.SaveableStateProvider(when{
     page==1&&historyOrigin!=null->externalHistoryKey
     standby->"standby"
     else->"page-$page"
    }){
    if(page==0&&endedSession!=null){
     ConversationReceipt(endedSession,generation,peopleResult.value.orEmpty(),onHistory={source(it,"")})
    }else if(standby){
     StandbyHome(generation,peopleResult.value.orEmpty(),capture.value,starting,onListen={start("LISTEN")},onDirect={start("DIRECT")},
      onHistory={openPage(1)},onRecent={recording->openHistory(HistoryFocus(recording,""))},onSystemAudioEnabled=::systemAudioEnabled,onWakeSettings={openPage(4,"devices")})
   }else if(page==0){
     val records=liveRecords.value.orEmpty()
     val liveAnalyses by liveRows(liveLogical){store.analysis().observeLiveRuns(it)}
     val liveSegments by liveRows(liveLogical){store.business().segments(it)}
     val speakerConflicts by liveRows(liveLogical){store.speech().speakerConflicts(it)}
     val alerts by liveRows(liveLogical){store.reminders().active(it)}
     val voiceSamples=if(liveLogical!=null)
      remember(store){store.voices().samples()}.collectAsStateWithLifecycle(emptyList()).value else emptyList()
     LaunchedEffect(liveLogical,transcripts){transcripts.lastOrNull()?.let{DirectSpeech.get(this@MainActivity).noteUiPresented(it.epoch)}}
     ConversationWorkbench(capture.value,transcripts,peopleResult.value.orEmpty(),voiceSamples,remember(speakerConflicts){speakerConflicts.toSet()},alerts,liveAnalyses,records,liveSegments,
      onListen={start("LISTEN")},onDirect={start("DIRECT")},
      onWakeSettings={openPage(4,"devices")},onWakeHistory={logical,row,sourceGeneration->
       val loaded=liveRecords.value
       val recording=loaded?.firstOrNull{it.logicalId.ifBlank{it.id}==logical&&it.endedAt!=null}
       if(row!=null&&sourceGeneration!=null)openHistory(HistoryFocus(row.recordingId,row.id,verified=row,verifiedGeneration=sourceGeneration,playNow=true))
       else if(recording!=null)openHistory(HistoryFocus(recording.id,""))
       else message.value=if(loaded==null)"正在读取会话，请稍后再试。"else "这条会话已不可用。"
      },
      onSource={recording,id->source(recording,id)},
      onVerifiedSource={row,sourceGeneration->openHistory(HistoryFocus(row.recordingId,row.id,verified=row,verifiedGeneration=sourceGeneration))},
      onEdit=openTranscriptEdit,
      onStopSensing={requestEnd(true)},onSystemAudioEnabled=::systemAudioEnabled,onHistory={openPage(1)},onPauseSensing={start("PAUSE")},onRules={openPage(4,"rules")},
      onIdentity={identityEdit=it},onDismiss={cn.anran.aiassistant.direct.strategy.ReminderFeedback.screen(this@MainActivity,it)})
    }else if(page==1){
     HistoryPanel(historyFocus,peopleResult.value.orEmpty(),conversationExporter,personRequest=filterFromProfile,
      projectRequest=projectFromProfile,onStartProject={id->
       if(capture.value.logicalId!=null||capture.value.pausedConversation||capture.value.mode.startsWith("ENROLL")){
        lifecycleScope.launch{snackbar.showSnackbar("请先结束当前对话或声纹采集")}
       }else{
        cn.anran.aiassistant.direct.strategy.VocabularySources.selectNext(generation,setOf(id))
        start("DIRECT");openPage(0)
       }
      },onImportProject={uris,expected,id->
       val input=cn.anran.aiassistant.direct.capture.SharedAudioInput(uris,expected)
       if(audioImporter.offer(input)){
        val files=audioImporter.editor(this@MainActivity,input).files
        files.indices.forEach{i->files[i]=files[i].copy(projectIds=setOf(id))}
       }
      },
      onEdit=openTranscriptEdit,
      onIdentity={identityEdit=it},onNotice={notice->lifecycleScope.launch{snackbar.showSnackbar(notice)}},
      peopleLoaded=peopleResult.value!=null,onSection={historySection=it},onNavigation={if(historyOrigin!=null)linkedHistoryDetail=it else historyDetail=it},
      onFocusConsumed={token->if(historyFocus?.token==token)historyFocus=null},
      onExit={backAction?.invoke()},onExitGuard={historyExitGuard=it},backRequest=historyBack,onSelected={lastHistoryLogical=it},
      onImportSettings={recording->openPage(4,"cloud",returnToImport=recording)},
      canImport=importState==AudioImportState.Idle&&sharedInput==null,onImport={uris,expected->
       audioImporter.offer(cn.anran.aiassistant.direct.capture.SharedAudioInput(uris,expected))})
    }else if(page==2){
     TaskPanel{recording,id->source(recording,id)}
    }else if(page==3){
     PeoplePanel(returnPersonId=settingsPerson,onReturnToSettings={personDetail=null;returnToSettings()},onProject={personId,id->
      leaveLinkedHistory();historyOrigin=3;peopleEvidenceOrigin="person:"+personId
      projectFromProfile=id to System.nanoTime();page=1
     },onCaptureSample={start(it)},onStartWith={id->
      if(capture.value.logicalId!=null||capture.value.pausedConversation||capture.value.mode.startsWith("ENROLL")){
       lifecycleScope.launch{snackbar.showSnackbar("请先结束当前对话或声纹采集")}
      }else{start("DIRECT",participant=id);openPage(0)}
     },onHistoryFor={id->
      leaveLinkedHistory();historyOrigin=3;peopleEvidenceOrigin="person:"+id
      filterFromProfile=id to System.nanoTime();page=1
     },onNavigation={personDetail=it},backRequest=personBack,noticeRequest=personNotice,evidenceReturn=peopleEvidenceReturn,onEvidenceReturnConsumed={peopleEvidenceReturn=null},onEvidence={recording,id,origin->openHistory(HistoryFocus(recording,id),origin)})
    }else{
     val route=settingsPage?:"me"
     val nav=SettingsNav(route,push={next->
      if(next=="tasks"){
       openPage(2)
       returnFromSettingsTarget=2
      }else savedSettingsPath=nextSettingsPath(settingsPath,next)
     },pop={backAction?.invoke()},directory={id->
      peopleEvidenceReturn=id?.let{"detail:PROFILE::$it"}?:"directory"
      openPage(3)
      settingsPerson=id
      returnFromSettingsTarget=3
     })
     CompositionLocalProvider(LocalSettingsNav provides nav){
      SyncDrafts(generation){
       pageStates.SaveableStateProvider("settings-$generation-$route"){
        Column(Modifier.fillMaxSize().padding(horizontal=22.dp).verticalScroll(rememberScrollState())){
         when(route){
          in SyncRoutes->SyncPages(route,generation){openHistory(HistoryFocus(it,""))}
          in RecordingRoutes->ConversationSettingsPages(route,generation,capture.value,captureIdle&&!starting,
           ::systemAudioEnabled,{start(CaptureService.WAKE_STANDBY_ACTION)},
           {if(CaptureStatus.state.value.mode=="WAKE_STANDBY")requestEnd(closeSensing=true)},
           {start("LISTEN")},{requestEnd(true)})
          in PrivateRoutes->PrivatePages(route,generation,lastHistoryLogical,::source,
           {value->coroutine.launch{snackbar.showSnackbar(value)}},reading,budget){next->
           usagePrefs.edit().putInt(CloudUsageBudget.AUDIO_LIMIT,next.audioMinutes)
            .putInt(CloudUsageBudget.TEXT_LIMIT,next.textRequests).apply()
           budget=next
          }
          else->SettingsHub(motion,appearance)
         }
         Spacer(Modifier.height(32.dp))
        }
       }
      }
     }
    }
   }
   }
   if(privacyPendingUi&&!maintenanceUi)AlertDialog(
    onDismissRequest={answerPrivacy(false)},title={Text("隐私与录音说明")},text={FormBody{
     Text("智能感知使用麦克风，在本机回看最近 5 秒声音来判断是否有人说话。开始对话后按设置保留触发前的原音，开启云转写时一并发送。启用录音前请告知参与者。")
     Text("开启相应云功能后，音频或转写才会发送给已配置的服务商，可能计费。声纹登记、人物背景发送、通知和日历分别按所用功能授权。")
     Text("你可在系统设置撤回麦克风权限。只查看本机已有记录无需麦克风权限。")
    }},confirmButton={TextButton(onClick={answerPrivacy(true)}){Text("同意并授权麦克风")}},
    dismissButton={TextButton(onClick={answerPrivacy(false)}){Text("暂不启用")}})
   if(missingMicrophone&&!privacyPendingUi&&!maintenanceUi)AlertDialog(
    onDismissRequest={microphoneUnavailable.value=false},title={Text("麦克风权限未开启")},
    text={DialogText("请在系统设置中允许麦克风访问。返回后可开启智能对话感知、直接开始对话或采集声纹。")},
    confirmButton={TextButton(onClick={openMicrophoneSettings()}){Text("前往系统设置")}},
    dismissButton={TextButton(onClick={microphoneUnavailable.value=false}){Text("取消")}})
   sharedInput?.takeIf{importRecoveryReady&&!privacyPendingUi&&!maintenanceUi&&!endConfirm&&editing==null&&identityEdit==null&&importState==AudioImportState.Idle}?.let{input->
    key(input){ImportRecognitionSheet(input,audioImporter.editor(this,input),{audioImporter.consume(input)}){files->
     if(OperationGate.busy||MaintenanceLedger.pending(this)||generation()!=input.generation){
      audioImporter.consume(input);message.value="数据空间正在变更，音频未导入"
     }else if(!audioImporter.start(this,input,files))message.value="已有音频正在导入，请稍后再试"
    }}
   }
   if(!maintenanceUi)editing?.let{request->key(request){
    TranscriptEditDialog(request,onDismiss={if(editing==request)editing=null},notice={message.value=it})
   }}
   identityEdit?.let{row->val identityGeneration=remember(row.id){getSharedPreferences("settings",MODE_PRIVATE).getLong("generation",0)}
    IdentityCorrection(row,peopleResult.value.orEmpty(),identityGeneration,preferGroup=page==1,onDismiss={identityEdit=null},onSaved={notice->identityEdit=null;lifecycleScope.launch{snackbar.showSnackbar(notice)}})}
   LaunchedEffect(endLogical,owner,maintenanceUi){if(maintenanceUi||!endConfirm)endRequest=null}
   if(endConfirm&&!maintenanceUi)EndConversationConfirmation(
    returnsToSensing=navigation.automaticListening&&endRequest?.closeSensing==false,
    onContinue={endRequest=null},
    onSave={
     val request=endRequest
     endRequest=null
     if(request!=null)start(if(request.closeSensing)"STOP" else "END",request.target)
    })
  }}}}
 }
 private fun startBackgroundWork(){
  if(!ClearCoordinator.state.value.pending&&!RestoreCoordinator.state.value.pending){
  LocalStore.writes.execute{
   LocalPlayback.clearOrphanAuditions(applicationContext)
   runCatching{cn.anran.aiassistant.direct.capture.AudioImportRepository.clearAbandoned(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.identity.RegisteredVoiceTemplates.clear(LocalStore.get(applicationContext))}
   BackupCoordinator.interrupted(applicationContext)
  }
  lifecycleScope.launch(Dispatchers.IO){runCatching{TaskRepository.sync(applicationContext,reviewProfileHistory=false)}}
  CloudJobs.schedule(this)
  VoiceJobs.schedule(this)
  VoiceJobs.scheduleCleanup(this)
  CleanupJobs.schedule(this)
  cn.anran.aiassistant.direct.summary.LogicalSummaries.schedule(this)
  lifecycleScope.launch(Dispatchers.IO){
   runCatching{CloudJobs.resumeMatchingConfigurationWaits(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.cloud.TranscriptTailRecovery.resumePending(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.summary.LogicalSummaries.resumeAutomatic(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.sheets.RetiredLibraryCleanup.run(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.sheets.SheetsJobs.start(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.sheets.SheetsLibrary.recoverLegacyRefresh(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.cloud.VoiceBackfillPlanner.resumePending(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.identity.StreamReviewJobs.resumeSealed(applicationContext)}
   runCatching{cn.anran.aiassistant.direct.identity.WholeConversationSpeakers.resumeFileRefreshes(applicationContext)}
  }
  }
 }
 override fun onResume(){
  super.onResume()
  if(hasMicrophone()){microphoneUnavailable.value=false;microphoneSettingsHint.value=false}
  if(cn.anran.aiassistant.direct.identity.CloudTestSeed.needsChoice(this)||OperationGate.startupBarrier.get())return
  lifecycleScope.launch(Dispatchers.IO){
   BirthdayNotifications.schedule(applicationContext);BirthdayCalendarSync.request(applicationContext);TaskCalendarSync.request(applicationContext)
  }
 }
 override fun onSaveInstanceState(outState:Bundle){
  super.onSaveInstanceState(outState)
  outState.putBoolean("privacy_disclosure",privacyDisclosure.value)
  audioImporter.savePending(outState)
  val marker=when((microphoneRequest?:restoredMicrophoneResult)?.afterLeavingActivity()){
   MicrophonePermissionRequest.PermissionOnly->"permission_only"
   MicrophonePermissionRequest.StartAgain->"start_again"
   else->null
  }
  if(marker!=null)outState.putString("microphone_request",marker)
  systemAudioRequest?.let{request->
   outState.putBundle("system_audio_request",Bundle().apply{
    putString("owner",request.owner)
    putLong("generation",request.capture.generation)
    putLong("epoch",request.capture.epoch)
    putLong("command_version",request.commandVersion)
    putString("logical_id",request.logicalId)
   })
  }
 }
 override fun onNewIntent(intent:Intent){
  super.onNewIntent(intent)
  consumeGuardIntent(intent)
  if(intent.action==BirthdayNotifications.OPEN_ACTION)birthdayNotice.value=true
  receiveSharedAudio(intent)
 }
 private fun receiveSharedAudio(intent:Intent){
  if(intent.action!=Intent.ACTION_SEND&&intent.action!=Intent.ACTION_SEND_MULTIPLE&&intent.action!=Intent.ACTION_VIEW)return
  val input=runCatching{sharedAudioInput(intent,generation())}.getOrNull()
  if(input==null){message.value="此文件无法作为音频导入，请从来源应用重新分享";return}
  if(!audioImporter.offer(input))message.value="请先处理正在等待确认的共享音频"
 }
 private val noisyOutput=object:android.content.BroadcastReceiver(){
  override fun onReceive(context:android.content.Context,intent:android.content.Intent){
   if(intent.action==android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY)LocalPlayback.interrupt()
  }
 }
 private val mediaRouteCallback=object:android.media.MediaRouter.SimpleCallback(){
  override fun onRouteSelected(router:android.media.MediaRouter,type:Int,info:android.media.MediaRouter.RouteInfo){LocalPlayback.interrupt()}
  override fun onRouteUnselected(router:android.media.MediaRouter,type:Int,info:android.media.MediaRouter.RouteInfo){LocalPlayback.interrupt()}
 }
 override fun onStart(){
  super.onStart()
  getSystemService(android.media.MediaRouter::class.java)?.addCallback(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO,mediaRouteCallback)
  ContextCompat.registerReceiver(this,noisyOutput,android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY),ContextCompat.RECEIVER_NOT_EXPORTED)
 }
 override fun onStop(){
  privacyPending=null
  microphoneRequest=microphoneRequest?.afterLeavingActivity()
  systemAudioStartup?.cancel()
  LocalPlayback.interrupt()
  VoiceOutputAudition.stop()
  getSystemService(android.media.MediaRouter::class.java)?.removeCallback(mediaRouteCallback)
  unregisterReceiver(noisyOutput)
  super.onStop()
 }
 private fun generation()=getSharedPreferences("settings",MODE_PRIVATE).getLong("generation",0)
 private fun hasMicrophone()=ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED

 private fun start(action:String,confirmedEnd:ConfirmedConversationEnd?=null,participant:String?=null){
  if(!CapturePrivacy.requiresMicrophone(action)){
   if(confirmedEnd!=null){
    val view=CaptureStatus.state.value
    if(!confirmedEnd.matches(CaptureStatus.service.get(),view.logicalId?:view.pausedEndLogical))return
   }
   standbyStartWatch?.cancel()
   startingStandby.value=false
   systemAudioRequest=null
   systemAudioStartup?.cancel()
   privacyPending=null
   microphoneRequest=microphoneRequest?.afterLeavingActivity()
   CaptureService.command(this,action,confirmedEnd)
   return
  }
  if(startingStandby.value||privacyPending!=null||microphoneRequest!=null||systemAudioRequest!=null||systemAudioStartup?.isActive==true||OperationGate.busy)return
  val standbyToken=if(action==CaptureService.WAKE_STANDBY_ACTION){
   LocalWakeAccess.standbyToken(getSharedPreferences("settings",MODE_PRIVATE).all)?:return
  }else null
  val request=PendingCapturePermission(action,generation(),OperationGate.epoch.get(),standbyToken,participant)
  when(CapturePrivacy.next(CapturePrivacy.choice(this),hasMicrophone())){
   CapturePrivacyStep.DISCLOSE->{privacyPending=request;privacyDisclosure.value=true}
   CapturePrivacyStep.REQUEST_MICROPHONE->requestMicrophone(request)
   CapturePrivacyStep.START->continueCapture(request)
  }
 }

 private fun answerPrivacy(accepted:Boolean){
  if(!CapturePrivacy.saveChoice(this,accepted)){message.value="未能保存隐私选择，请重试";return}
  val requested=privacyPending
  privacyPending=null
  privacyDisclosure.value=false
  if(!accepted||OperationGate.busy)return
  if(hasMicrophone())requested?.let(::continueCapture)else requestMicrophone(requested)
 }

 private fun requestMicrophone(request:PendingCapturePermission?){
  if(microphoneRequest!=null)return
  microphoneRequest=if(request==null)MicrophonePermissionRequest.PermissionOnly else MicrophonePermissionRequest.Capture(request)
  try{mic.launch(Manifest.permission.RECORD_AUDIO)}
  catch(_:IllegalStateException){microphoneRequest=null;if(request==null)microphoneSettingsHint.value=true else microphoneUnavailable.value=true}
 }

 private fun canContinue(request:PendingCapturePermission):Boolean{
  val available=!OperationGate.busy&&lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)&&
   CapturePrivacy.next(CapturePrivacy.choice(this),hasMicrophone())==CapturePrivacyStep.START
  return request.canContinue(generation(),OperationGate.epoch.get(),available)
 }
 private fun systemAudioSelected()=Build.VERSION.SDK_INT>=29&&
  getSharedPreferences("settings",MODE_PRIVATE).getBoolean(SystemAudioMix.PREFERENCE,false)
 private fun captureCanAddSystemAudio(view:CaptureView)=!view.inputRecovering&&(view.mode=="ACTIVE"||view.mode=="MONITORING")
 private fun systemAudioEnabled(){
  if(captureCanAddSystemAudio(CaptureStatus.state.value))requestSystemAudio()
 }
 private fun continueCapture(request:PendingCapturePermission){
  if(!canContinue(request))return
  val onlyWake=request.action==CaptureService.WAKE_STANDBY_ACTION
  val original=CaptureStatus.state.value
  val idle=canShowStandby(original,CaptureStatus.owner.get())
  if(onlyWake&&(!idle||!LocalWakeAccess.authorizesStandby(getSharedPreferences("settings",MODE_PRIVATE).all,request.standbyToken)))return
  val fromStandby=(request.action in setOf("LISTEN","DIRECT")||onlyWake)&&idle
  if(fromStandby){
   if(startingStandby.value)return
   startingStandby.value=true
  }
  try{CaptureService.command(this,request.action,standbyToken=request.standbyToken,participant=request.participant)}
  catch(_:SecurityException){startingStandby.value=false;microphoneUnavailable.value=!hasMicrophone();message.value="系统当前未允许录音，请回到应用后重试";return}
  catch(_:IllegalStateException){startingStandby.value=false;message.value="系统当前未允许启动录音，请回到应用后重试";return}
  if(fromStandby)standbyStartWatch=lifecycleScope.launch {
   try {
    if(withTimeoutOrNull(10000){CaptureStatus.state.first{it.mode!="OFF"&&it!=original}}==null)
     message.value="录音暂未启动，请检查麦克风权限或设备后重试"
   } finally { startingStandby.value=false }
  }
  if((request.action in setOf("LISTEN","DIRECT","RESUME")||onlyWake)&&
     cn.anran.aiassistant.direct.capture.CaptureFailureNotifications.requestPermissionOnce(this)){
   captureNoticeRequest.value=true
   if(runCatching{captureNoticePermission.launch(Manifest.permission.POST_NOTIFICATIONS)}.isFailure)
    captureNoticeRequest.value=false
  }
  if(onlyWake||request.action.startsWith("ENROLL:")||!systemAudioSelected()||systemAudioAuthorized())return
  // Grant results can only attach an input to existing capture. They never start or resume the microphone.
  systemAudioStartup=lifecycleScope.launch {
   captureNoticeRequest.first{!it}
   val active=withTimeoutOrNull(10000){CaptureStatus.state.first(::captureCanAddSystemAudio)}
   if(active!=null&&canContinue(request))requestSystemAudio()
  }
 }
 private fun systemAudioAuthorized()=CaptureStatus.systemAudio.value in setOf(SystemAudioState.READY,SystemAudioState.RECORDING)
 private fun requestSystemAudio(){
  if(systemAudioRequest!=null||!systemAudioSelected()||systemAudioAuthorized())return
  val owner=CaptureStatus.service.get()?:return
  val request=PendingCapturePermission(CaptureService.SYSTEM_AUDIO_ACTION,generation(),OperationGate.epoch.get())
  val commandVersion=CaptureStatus.systemAudioCommandVersion.get()
  val capture=CaptureStatus.state.value
  if(!canContinue(request)||!captureCanAddSystemAudio(capture))return
  systemAudioRequest=SystemAudioRequest(request,owner,commandVersion,capture.logicalId)
  try{playbackPermission.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())}
  catch(_:Exception){
   systemAudioRequest=null;message.value="系统声音授权未能打开，仅使用麦克风"
  }
 }

 private fun openMicrophoneSettings(){
  microphoneUnavailable.value=false
  runCatching{startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",packageName,null)))}
   .onFailure{message.value="请在系统设置中找到「听见」并允许麦克风访问"}
 }
}
