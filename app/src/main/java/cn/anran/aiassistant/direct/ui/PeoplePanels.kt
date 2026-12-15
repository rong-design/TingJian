package cn.anran.aiassistant.direct.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.maintenance.OperationGate
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.*
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

@Composable fun VoiceSettings(){
 val context=LocalContext.current;val prefs=conversationPreferences("cloud_voice")
 val enabled=prefs.getBoolean("cloud_voice",false)
 val seedStatus by CloudTestSeed.status.collectAsState()
 var consent by remember{mutableStateOf(false)};val status by VoiceIdentity.status.collectAsState()
 val nav=LocalSettingsNav.current
 var scopeInfo by remember{mutableStateOf(false)}
 SettingsToggle("识别选中人物","",enabled,JournalIcons["ScanFace"]){if(it)consent=true else{
  val speech=DirectSpeech.get(context)
  speech.changeVoiceScope{prefs.edit().putBoolean("cloud_voice",false).apply()}
  VoiceIdentity.status.value="声纹识别已关闭。已提交的任务和清理仍会继续。"
  PersonContextRepository.changed(context);CloudJobs.schedule(context)
 }}
 SettingNote("在开始对话或导入录音时选择参与人员。未匹配到的人物保留发言人编号。")
 SettingRow("管理人物与声纹",icon=JournalIcons["UsersRound"]){nav.people()}
 SettingRow("查看声纹使用范围",icon=Icons.Outlined.HealthAndSafety){scopeInfo=true}
 if(scopeInfo)AlertDialog(onDismissRequest={scopeInfo=false},title={Text("声纹使用范围")},text={DialogText("只有本次选中并已授权的有效声纹会参与云端比对。文件名和预选名单不会直接决定发言人姓名。实时比对需要开启云端转写，智能感知等待时仅在本机检测人声。")},confirmButton={TextButton(onClick={scopeInfo=false}){Text("知道了")}})
 if(status.isNotBlank())SettingNote(status)
 seedStatus?.let{SettingNote(it)}
 SettingRow("重新核验云端声纹",icon=Icons.Outlined.Refresh,detail="核验现有登记，并重试实时比对。",enabled=enabled){
  CloudTestSeed.verifyLater(context,replace=true)
  PersonContextRepository.changed(context)
  DirectSpeech.get(context).retryVoice()
 }
 if(consent)AlertDialog(onDismissRequest={consent=false},title={Text("授权云端声纹比对")},text={DialogText("仅使用人物页已取得授权、试听审核并完成云注册的样本。对话音频与声纹引用交由现有语音账号匹配，结果可能错认或拒认；按豆包返回的标签显示。停用后停止在本机使用旧版登记。")},confirmButton={TextButton(onClick={prefs.edit().putBoolean("cloud_voice",true).apply();PersonContextRepository.changed(context);DirectSpeech.get(context).retryVoice();CloudJobs.schedule(context);CloudTestSeed.verifyLater(context);consent=false}){Text("同意并开启")}},dismissButton={TextButton(onClick={consent=false}){Text("取消")}})
}

private data class PeopleSnapshot(val all: List<Person>, val directory: List<Person>)
private data class LocalVoiceList(val registered: Int?, val clips: List<LocalVoiceCard>?,val missing:List<SeedVoiceClips.Missing> = emptyList())

@Composable fun PeoplePanel(returnPersonId:String?=null,onReturnToSettings:()->Unit={},onNavigation:(String?)->Unit={},backRequest:Int=0,noticeRequest:Int=0,evidenceReturn:String?=null,onEvidenceReturnConsumed:()->Unit={},onEvidence:(String,String,String)->Unit={_,_,_->},
 onStartWith:(String)->Unit={},onHistoryFor:(String)->Unit={},onProject:(String,String)->Unit={_,_->},onCaptureSample:(String)->Unit={}){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val coroutine=rememberCoroutineScope()
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 val peopleSnapshot by remember(store) {
  store.voices().people().distinctUntilChanged().map { rows ->
   PeopleSnapshot(rows, rows.filter { !it.deleted && it.mergedInto == null })
  }.flowOn(Dispatchers.Default)
 }.collectAsStateWithLifecycle(initialValue=null)
 val loadedPeople=peopleSnapshot?.all
 val people=loadedPeople.orEmpty()
 val prefs=remember{context.getSharedPreferences("settings",0)}
 var selected by rememberSaveable{mutableStateOf<String?>(null)};var editor by remember{mutableStateOf<Person?>(null)};var newPerson by remember{mutableStateOf(false)}
 var createSelf by remember{mutableStateOf(false)}
 var detailSection by rememberSaveable{mutableStateOf<PersonDetailSection?>(null)}
 val pageStates=rememberSaveableStateHolder()
 var handledBack by remember{mutableIntStateOf(backRequest)}
 var handledNotice by rememberSaveable{mutableIntStateOf(noticeRequest)}
 var revealBirthday by rememberSaveable{mutableStateOf(false)}
 var confirmation by remember{mutableStateOf<Pair<String,String>?>(null)};var approve by remember{mutableStateOf<VoiceSample?>(null)}
 var message by remember{mutableStateOf("")}
 var query by rememberSaveable{mutableStateOf("")}
 var tools by rememberSaveable{mutableStateOf(false)};var profileReview by rememberSaveable{mutableStateOf(false)};var reviewFocus by rememberSaveable{mutableStateOf<String?>(null)}
 val activePerson=remember(people,selected){
  selected?.let{id->people.firstOrNull{it.id==id&&!it.deleted&&it.mergedInto==null}}
 }
 val destination=when{
  profileReview->"review"
  tools->"tools"
  selected!=null->"person:"+selected
  else->"list"
 }
 val listScroll=rememberLazyListState()
 val toolsScroll=rememberScrollState()
 DisposableEffect(destination,detailSection){
  val sampling=destination.startsWith("person:")&&detailSection==PersonDetailSection.VOICE
  onDispose{if(sampling)LocalPlayback.interrupt()}
 }
 fun openProfileReview(){
  if(selected!=null)LocalPlayback.interrupt()
  profileReview=true
 }
 fun openPerson(id:String){
  selected=id
  detailSection=null
 }
 fun restorePerson(id:String){
  if(selected!=id)openPerson(id)
  tools=false
  profileReview=false
 }
 fun openEvidence(recording:String,utterance:String,origin:String){
  val id=selected
  val address=when{
   origin.startsWith("review:")->"review:${if(tools)"tools" else "root"}:${id.orEmpty()}:${origin.removePrefix("review:")}"
   id!=null->"detail:PROFILE:${detailSection?.name.orEmpty()}:$id"
   else->origin
  }
  onEvidence(recording,utterance,address)
 }
 // 从设置或原话返回时先应用指定的目标，不挂载上次保存的档案，也不再启动一次局部转场。
 if(evidenceReturn!=null){
  LaunchedEffect(evidenceReturn){
   val origin=evidenceReturn
   when{
    origin=="directory"->{
     selected=null;detailSection=null
     tools=false;query="";profileReview=false;reviewFocus=null
    }
    origin.startsWith("review:")->{
     val parts=origin.split(':',limit=4)
     if(parts.size==4){
      selected=parts[2].ifBlank{null}
      detailSection=null
      tools=parts[1]=="tools"&&selected==null
      reviewFocus=parts[3]
      profileReview=true
     }
    }
    origin.startsWith("detail:")->{
     val parts=origin.split(':',limit=4)
     if(parts.size==4){
      restorePerson(parts[3])
      detailSection=PersonDetailSection.entries.firstOrNull{it.name==parts[2]}
     }
    }
   }
   onEvidenceReturnConsumed()
  }
  return
 }
 LaunchedEffect(destination,detailSection,activePerson?.id,loadedPeople!=null){
  when(destination){
   "review"->onNavigation("资料候选审核")
   "tools"->onNavigation("合并记录")
   else->if(selected==null||loadedPeople!=null)onNavigation(activePerson?.let{detailSection?.label?:"人物"})
  }
  if(loadedPeople!=null&&selected!=null&&activePerson==null){
   selected=null;detailSection=null;profileReview=false;reviewFocus=null
  }
 }
 fun leavePersonPage(){
  when{
   tools->tools=false
   detailSection!=null->detailSection=null
   returnPersonId!=null&&returnPersonId==selected->{selected=null;onReturnToSettings()}
   else->selected=null
  }
 }
 LaunchedEffect(backRequest){
  if(backRequest!=handledBack){
   handledBack=backRequest
   if(!profileReview)leavePersonPage()
  }
 }
 LaunchedEffect(noticeRequest){
  if(noticeRequest!=handledNotice){
   handledNotice=noticeRequest
   revealBirthday=true
   selected=null;detailSection=null
   tools=false;query="";profileReview=false;reviewFocus=null
  }
 }
 BackHandler(enabled=!profileReview&&(selected!=null||tools),onBack=::leavePersonPage)
 var mergeFrom by remember{mutableStateOf<Person?>(null)};var mergeTo by remember{mutableStateOf<String?>(null)};var mergeConfirm by remember{mutableStateOf(false)}
 val loadedMerges=if(destination=="tools")remember(store){store.business().merges()}.collectAsStateWithLifecycle(initialValue=null).value else null
 val generation=remember{prefs.getLong("generation",0)}
 var busy by remember{mutableStateOf(false)}
 fun action(onSuccess:()->Unit={},success:String="操作已提交",block:()->Unit){busy=true;coroutine.launch{
  val result=withContext(Dispatchers.IO){runCatching{cn.anran.aiassistant.direct.maintenance.OperationGate.shared{check(prefs.getLong("generation",0)==generation);block()}}}
  message=when(val error=result.exceptionOrNull()){
   null->success
   is ContactAlreadyImported->error.message.orEmpty()
   is SeedVoiceClips.RemovalBusy->"正在转写或处理声纹，请在任务结束后移除。"
   else->"操作未完成，请核对资料版本、授权、片段范围、音质或重复样本"
  }
  if(result.isSuccess)onSuccess();busy=false
 }}
 var contactSelection by remember{mutableStateOf<ContactSelection?>(null)}
 var contactGeneration by rememberSaveable{mutableStateOf<Long?>(null)}
 var contactWithPhone by rememberSaveable{mutableStateOf(true)}
 var chooseContactMode by remember{mutableStateOf(false)}
 val contactPicker=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){result->
  val expected=contactGeneration
  val withPhone=contactWithPhone
  contactGeneration=null
  if(result.resultCode==Activity.RESULT_OK&&expected!=null){
   val uri=result.data?.data
   busy=true
   coroutine.launch{
    try{
     val contact=withContext(Dispatchers.IO){ContactImporter.read(context.contentResolver,requireNotNull(uri),withPhone)}
     if(prefs.getLong("generation",0)==expected&&expected==generation){contactSelection=contact;message=""}
     else message="数据空间已变化，请重新选择联系人"
    }catch(cancelled:CancellationException){throw cancelled}
    catch(_:Exception){message=if(withPhone)"未能读取手机号，可改为仅导入姓名或手动新建"else "未能读取姓名，可重试或手动新建"}
    finally{busy=false}
   }
  }
 }
 fun openContactPicker(withPhone:Boolean){
  chooseContactMode=false
  contactWithPhone=withPhone
  contactGeneration=generation
  try{contactPicker.launch(ContactImporter.picker(withPhone))}
  catch(_:ActivityNotFoundException){contactGeneration=null;message="此设备没有可用的联系人选择器，可手动新建人物"}
  catch(_:SecurityException){contactGeneration=null;message="系统未允许打开联系人选择器，可手动新建人物"}
 }
 val route=when{
  profileReview->"review/${selected.orEmpty()}"
  destination.startsWith("person:")->"$destination/${detailSection?.name?:"PROFILE"}"
  else->destination
 }
 val depth=listOf(selected!=null,tools,profileReview,detailSection!=null).count{it}
 val transition=destinationMotion(route,220,depth)
 pageStates.SaveableStateProvider(route){
 if(destination=="list"){
  PeopleDirectory(
   people=peopleSnapshot?.directory,state=listScroll,modifier=Modifier.fillMaxSize().then(transition),
   query=query,busy=busy,message=message,onQuery={query=it},
   onNew={createSelf=false;newPerson=true},onNewSelf={createSelf=true;newPerson=true},onImport={chooseContactMode=true},onReview=::openProfileReview,
   onTools={tools=true},onPerson={id->PersonUsage.record(context,generation,setOf(id));openPerson(id)},
  )
  LaunchedEffect(revealBirthday,peopleSnapshot!=null){
   if(revealBirthday&&peopleSnapshot!=null){
    listScroll.scrollToItem(0)
    revealBirthday=false
   }
  }
 }else{
 val detailScroll=rememberScrollState()
 var sectionLoaded by remember{mutableStateOf(false)}
 val scroll=if(destination=="tools")toolsScroll else detailScroll
 val voicePage=activePerson!=null&&destination.startsWith("person:")&&detailSection==PersonDetailSection.VOICE
 val currentVoiceSamples=if(voicePage)remember(context,generation){
  val currentRecording=CaptureStatus.state.map{it.activeVoiceRecording()}.distinctUntilChanged()
  combine(currentRecording,DirectSpeech.get(context).state){id,speech->
   speech.confirmedVoiceSamples(id,generation)
  }.distinctUntilChanged()
 }.collectAsStateWithLifecycle(initialValue=emptySet()).value else emptySet()
 val loadedSamples=if(voicePage)remember(store){store.voices().samples()}.collectAsStateWithLifecycle(initialValue=null).value else null
 val memberIds=remember(voicePage,activePerson?.id,people){
  if(voicePage)PersonRepository.members(activePerson.id,people) else emptySet()
 }
 val personSamples=remember(loadedSamples,memberIds){loadedSamples.orEmpty().filter{it.personId in memberIds}}

 val needsRecordingSources=remember(personSamples){personSamples.any{it.recordingId.isNotBlank()}}
 val recordings=if(voicePage){
  remember(store){store.recordings().observe()}.collectAsStateWithLifecycle(initialValue=null).value
 }else null
 val readyToScroll=loadedPeople!=null&&when(destination){
  "tools"->loadedMerges!=null
  else->when(detailSection){
   PersonDetailSection.VOICE->loadedSamples!=null&&(!needsRecordingSources||recordings!=null)
   PersonDetailSection.DETAILS,PersonDetailSection.BACKGROUND,PersonDetailSection.MANAGEMENT->true
   else->sectionLoaded
  }
 }
 Column(Modifier.fillMaxSize().then(transition).padding(horizontal=16.dp)
  .then(if(profileReview||!readyToScroll)Modifier else Modifier.verticalScroll(scroll).padding(bottom=12.dp)),
  verticalArrangement=Arrangement.spacedBy(8.dp)){
 if(profileReview){
  if(selected==null||activePerson!=null){
   ProfileReviewPanel(people,scroll=scroll,initialFocus=reviewFocus,backRequest=backRequest,personScope=activePerson,
    onEvidence=::openEvidence,onClose={profileReview=false;reviewFocus=null})
  }else LinearProgressIndicator(Modifier.fillMaxWidth())
 }else{
 EnrollmentBanner()
 if(message.isNotBlank())Text(message,style=MaterialTheme.typography.bodyMedium,modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite})
 if(tools){
  SettingsSection("合并记录",inset=true){
   val activeMerges=loadedMerges.orEmpty().filter{it.undoneAt==null&&it.generation==generation}
   if(loadedMerges==null)LinearProgressIndicator(Modifier.fillMaxWidth())
   else if(activeMerges.isEmpty())Text("暂无可撤销的合并记录。",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
   activeMerges.forEachIndexed{index,log->key(log.id){
    val from=people.firstOrNull{it.id==log.fromId};val to=people.firstOrNull{it.id==log.toId}
    if(index>0)HorizontalDivider()
    Text("${from?.name?:"已移除"} → ${to?.name?:"已移除"}",style=MaterialTheme.typography.titleSmall)
    TextButton(enabled=!busy&&from?.deleted==false&&to?.deleted==false,onClick={action(success="已撤销合并，后续人工修订保留"){PersonRepository.undo(context,log.id,generation)}}){Text("撤销这次合并")}
   }}
  }
 }else{
 if(loadedPeople==null)LinearProgressIndicator(Modifier.fillMaxWidth())
 activePerson?.let{person->key(person.id){Column(Modifier.fillMaxWidth()){
   val voiceAuthorized=remember(person,people){
    val members=PersonRepository.members(person.id,people)
    person.revokedAt==null&&people.any{it.id in members&&it.consentAt!=null&&it.revokedAt==null}
   }
    if(detailSection!=null)Text(remember(person,people){personChoiceLabel(person,people)},style=MaterialTheme.typography.titleMedium)
    when(detailSection){
     null->{
      PersonDetailOverview(person,people,generation,busy,onEdit={editor=person},onOpen={detailSection=it},
       onStartWith={onStartWith(person.id)},onHistoryFor={onHistoryFor(person.id)},onProject={onProject(person.id,it)},
       onReview=::openProfileReview,onSource={recording,utterance->openEvidence(recording,utterance,"person:"+person.id)},
       onCommitmentSource={openEvidence(it.recordingId,it.id,"person:"+person.id)},
       onLoaded={sectionLoaded=true})
     }
     PersonDetailSection.DETAILS->SettingsSection("本机资料",inset=true){
     PersonDetailsSummary(person)
      val bound=rememberSelfContact()
      TextButton(enabled=!busy&&bound!=person.id,onClick={
       cn.anran.aiassistant.direct.identity.SessionParticipants.bind(context,person.id)
       cn.anran.aiassistant.direct.cloud.DirectSpeech.get(context).participantsChanged(CaptureStatus.state.value.logicalId)
      }){Text(if(bound==person.id)"已设为我" else "设为我")}
      TextButton(enabled=!busy,onClick={editor=person}){Text("编辑人物资料")}
     PersonAvatarControls(person,generation,busy)
     HorizontalDivider()
     PersonBirthdayPanel(person,generation,busy)
    }
     PersonDetailSection.RELATIONS->{
      PersonRelationPanel(person,people,generation,busy,onPerson=::openPerson,onEvidence=::openEvidence,onLoaded={sectionLoaded=true})
    }
     PersonDetailSection.SOURCES->SettingsSection("谈话来源",inset=true){
      TalkSourcePages(person.id,generation,
       onSource={recording,id->openEvidence(recording,id,"talk-sources:"+person.id)},
       onLoaded={sectionLoaded=true},
     )
    }
     PersonDetailSection.FACTS->SettingsSection("人物事实",inset=true){
      ProfileFactsPanel(person,onEvidence=::openEvidence,onLoaded={sectionLoaded=true})
     }
     PersonDetailSection.BACKGROUND->SettingsSection("背景发送",inset=true){
     PersonContextPanel(person,busy){task->action(block=task)}
    }
     PersonDetailSection.VOICE->{
      val playingFlow=remember{LocalPlayback.state.map{it.sourceId}.distinctUntilChanged()}
      val playingSample by playingFlow.collectAsState(initial=null)
      val heard=remember(person.id){mutableStateMapOf<String,VoiceSample>()}
      LaunchedEffect(personSamples){
       LocalPlayback.state.collect{state->
        if(state.playing)personSamples.find{state.sourceId=="person-voice:${it.id}"&&it.state=="LOCAL_REVIEW"}?.let{heard[it.id]=it}
       }
      }
      val failedPlayback by LocalPlayback.auditionFailure.collectAsState()
      val playbackScope=rememberCoroutineScope()
      var pendingAudition by remember(person.id){mutableStateOf<Pair<String,LocalPlaybackTicket>?>(null)}
      LaunchedEffect(failedPlayback){
       failedPlayback?.takeIf{it.sourceId.startsWith("person-voice:")||it.sourceId.startsWith("person-local-voice:")}?.let{message=it.message}
      }
      VoiceEnrollmentPanel(person,generation,busy,recordings,onCaptureSample,onMessage={message=it})
      val sourceRecordings=remember(recordings){recordings.orEmpty().associateBy{it.id}}
      SettingsSection("声纹样本",inset=true){

       val seedState by CloudTestSeed.status.collectAsStateWithLifecycle()
       val revision by SeedVoiceClips.revision.collectAsStateWithLifecycle()
       val loadedRevision=revision
       var retry by remember{mutableIntStateOf(0)}
       var localList by remember(seedState,memberIds,people,generation,loadedRevision,retry){mutableStateOf<LocalVoiceList?>(null)}
       LaunchedEffect(seedState,memberIds,people,generation,loadedRevision,retry){
        localList=withContext(Dispatchers.IO){
         try{
          OperationGate.shared{
           check(prefs.getLong("generation",0)==generation)
           val count=runCatching{CloudTestSeed.activeRegistrationCount(store,generation,people.filter{it.id in memberIds}.associateBy{it.id})}.getOrNull()
           // Backup clips are local, independent of the person's current cloud authorization.
           val clips=runCatching{localVoiceCards(SeedVoiceClips.list(context,store,generation,memberIds),generation,memberIds)}.getOrNull()
           LocalVoiceList(count,clips,SeedVoiceClips.missing(context,store,generation,memberIds))
          }
         }catch(cancel:CancellationException){throw cancel}
         catch(_:Exception){LocalVoiceList(null,null)}
        }
       }
       val loaded=localList
       val clips=loaded?.clips.orEmpty()
       var removing by remember(generation,memberIds,loadedRevision){mutableStateOf<LocalVoiceCard?>(null)}
       DisposableEffect(generation,memberIds,loadedRevision){
        onDispose{
         if(pendingAudition?.first?.startsWith("person-local-voice:")==true||
            LocalPlayback.state.value.sourceId?.startsWith("person-local-voice:")==true){
          pendingAudition=null
          LocalPlayback.interrupt()
         }
        }
       }
       if(loaded==null)Text("正在读取本机试听片段…",style=MaterialTheme.typography.bodySmall)
       else{
        val summary=if(loaded.clips==null)loaded.registered?.takeIf{it>0}?.let{"旧版登记 $it 份"}.orEmpty()
         else localVoiceSummary(loaded.registered,clips)
        if(summary.isNotBlank())Text(summary,style=MaterialTheme.typography.bodySmall)
        if(loaded.clips==null||loaded.registered==null){
         Text("未能完整读取旧版登记或本机试听片段。",style=MaterialTheme.typography.bodySmall)
         TextButton(enabled=!busy,onClick={retry++}){Text("重新读取")}
        }
       }
       var disableOld by remember(memberIds,loadedRevision){mutableStateOf<SeedVoiceClips.Missing?>(null)}
       if(!loaded?.missing.isNullOrEmpty())Text("以下登记没有本机原音，暂时无法试听。",style=MaterialTheme.typography.bodySmall)
       loaded?.missing?.forEachIndexed{index,entry->
        Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
         Text("旧版登记 "+(index+1)+" · 无试听原音",Modifier.weight(1f))
         TextButton(enabled=!busy,onClick={disableOld=entry}){Text("停用")}
        }
       }
       disableOld?.takeIf{it in loaded?.missing.orEmpty()}?.let{entry->
        AlertDialog(onDismissRequest={disableOld=null},title={Text("停用这条旧版登记？")},
         text={DialogText("停用后，这条登记将不再用于本机声纹比对。人物资料、历史对话和其他声纹会保留。")},
         confirmButton={TextButton(enabled=!busy,onClick={
          disableOld=null
          action(success="已停用这条旧版登记"){SeedVoiceClips.disable(context,entry)}
         }){Text("停用")}},dismissButton={TextButton(onClick={disableOld=null}){Text("取消")}})
       }
       removing?.takeIf{it in clips}?.let{card->
        AlertDialog(onDismissRequest={removing=null},title={Text("移除${card.source}？")},
         text={DialogText("「${personChoiceLabel(person,people)}」\n${card.removalText}")},
         confirmButton={TextButton(enabled=!busy,onClick={
          removing=null;pendingAudition=null;LocalPlayback.interrupt()
          action(success=if(card.restored)"已移除本机试听片段" else "已停用这条旧版登记和本机试听"){
           check(SeedVoiceClips.revision.value==loadedRevision)
           SeedVoiceClips.remove(context,card.sample)
          }
         }){Text("确认移除",color=MaterialTheme.colorScheme.error)}},
         dismissButton={TextButton(onClick={removing=null}){Text("取消")}})
       }
       if(voiceAuthorized)TextButton(enabled=!busy,onClick={confirmation="REVOKE" to person.id}){Text("移除全部声纹")}
       if(loadedSamples==null||(needsRecordingSources&&recordings==null))Text("正在读取样本。",style=MaterialTheme.typography.bodySmall)
       else if(personSamples.isEmpty()&&loaded!=null&&loaded.registered==0&&loaded.clips?.isEmpty()==true)Text("暂无样本。",style=MaterialTheme.typography.bodySmall)
       val cards:List<Pair<VoiceSample,LocalVoiceCard?>> = remember(clips,personSamples){
        clips.map{it.sample to it}+personSamples.map{it to null}
       }
       cards.forEachIndexed{index,(sample,local)->
        val playbackKey=local?.playbackKey?:"person-voice:${sample.id}"
        key(playbackKey){
        if(index>0)HorizontalDivider()
        val active=sample.deleteRequestedAt==null&&sample.state!="DELETED"
        PersonVoiceSampleCard(sample,sourceRecordings[sample.recordingId],busy,sample.generation==generation && sample.id in currentVoiceSamples,
         onRemove={if(local!=null)removing=local else confirmation="REMOVE_SAMPLE" to sample.id},local=local){
         if(active&&sample.state !in setOf("CAPTURING","SOURCE_DELETED_DISABLED")&&sample.pcmHash.isNotBlank()){
          val listening=playingSample==playbackKey
          val preparing=pendingAudition?.first==playbackKey
          TextButton(enabled=listening||preparing||!busy,onClick={
            val capture=CaptureStatus.state.value
            val quiet=HistoryPlaybackPolicy.quiet(capture.mode,capture.inputRecovering,CaptureStatus.owner.get()==null)
           if(listening||preparing){
            pendingAudition=null
            LocalPlayback.interrupt()
           }
           else if(!quiet){message="请先暂停感知或结束对话，再试听。"}
           else{
            val ticket=LocalPlayback.request(context)
            pendingAudition=playbackKey to ticket
            val personId=selected
            val epoch=OperationGate.epoch.get()
            playbackScope.launch{
             var file:java.io.File?=null
             var handedOff=false
             try{
              withContext(Dispatchers.IO){OperationGate.shared{
               check(prefs.getLong("generation",0)==generation)
               if(local!=null){
                check(SeedVoiceClips.revision.value==loadedRevision)
                file=SeedVoiceClips.audition(context,sample)
               }else{
                val persisted=checkNotNull(store.voices().sample(sample.id))
                check(persisted==sample&&persisted.deleteRequestedAt==null)
                file=VoiceIdentity.clip(context,sample,true)
               }
              }}
              if(pendingAudition?.second!=ticket)return@launch
              check(selected==personId&&detailSection==PersonDetailSection.VOICE&&OperationGate.epoch.get()==epoch&&
               !OperationGate.busy&&lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)&&
               prefs.getLong("generation",0)==generation&&(local==null||SeedVoiceClips.revision.value==loadedRevision))
              LocalPlayback.play(context,checkNotNull(file),ticket,deleteAfter=true,label="声纹样本",sourceId=playbackKey)
              handedOff=true
             }catch(cancel:CancellationException){throw cancel}
             catch(error:Exception){
              if(pendingAudition?.second==ticket)message=if((error as? ProviderFailure)?.code=="VOICE_SOURCE_MISSING")
               "该样本的原音已不可用。" else "试听未完成，请核对原音与播放设备。"
             }
             finally{
              if(pendingAudition?.second==ticket)pendingAudition=null
              if(!handedOff)file?.delete()
             }
            }
           }
          }){Text(if(listening)"停止试听" else if(preparing)"取消试听" else "试听")}
         }
         if(local==null){
          if(active&&sample.state=="LOCAL_REVIEW")TextButton(enabled=!busy&&heard[sample.id]==sample,onClick={approve=sample}){Text("登记声纹")}
          if(active&&sample.state in setOf("UNKNOWN_SUBMISSION","UNKNOWN_REVIEW_REQUIRED"))
           TextButton(enabled=!busy,onClick={action{store.voices().requestReconcile(sample.id);VoiceJobs.schedule(context)}}){Text("查询结果")}
          if(active&&sample.state=="WAITING_GROUP")
           TextButton(enabled=!busy,onClick={confirmation="REPLACE_GROUP" to sample.id}){Text("核对登记")}
          if(active&&sample.state in setOf("WAITING_CONFIG","WAITING_AUTH","WAITING_STORAGE"))
           TextButton(enabled=!busy,onClick={VoiceJobs.retryWaiting(context)}){Text("继续核查")}
         }
        }
       }}
      }
      var showSuggestions by rememberSaveable(person.id){mutableStateOf(false)}
      TextButton(onClick={
       if(showSuggestions){pendingAudition=null;LocalPlayback.interrupt()}
       showSuggestions=!showSuggestions
      }){Text(if(showSuggestions)"收起样本建议" else "样本建议")}
      if(showSuggestions)SettingsSection("样本建议",inset=true){
       VoiceSuggestionPanel(memberIds.toList(),busy){task->action(block=task)}
      }
     }
     PersonDetailSection.MANAGEMENT->SettingsSection("档案管理"){
    SettingsEntry("合并到另一人物","确认属于同一人后合并。",onClick=if(busy)null else ({mergeFrom=person;mergeTo=null;mergeConfirm=false}))
    if(voiceAuthorized){
     SettingsDivider()
     SettingsEntry("移除全部声纹","保留人物资料，停止使用并排队清理云声纹。",onClick=if(busy)null else ({confirmation="REVOKE" to person.id}))
     }
    SettingsDivider()
    SettingsEntry("移除人物","同时撤回该人物的声纹。",onClick=if(busy)null else ({confirmation="DELETE" to person.id}))
   }
    }
 }}}
 }
 }
 }
  }
 }
 mergeFrom?.let{from->
  val targets=people.filter{!it.deleted&&it.mergedInto==null&&it.id!=from.id}
  AlertDialog(onDismissRequest={mergeFrom=null},title={Text("合并人物档案")},text={FormBody{
  Text("将「${personChoiceLabel(from,people)}」映射到所选人物，保留各自来源、样本和授权。字段以目标人物为准。来源关系随映射显示，仍保留原记录供核对和撤销。")
  PersonChoiceButton(targets,targets.find{it.id==mergeTo},!busy,"选择合并目标"){mergeTo=it.id;mergeConfirm=false}
  targets.firstOrNull{it.id==mergeTo&&it.name==from.name}?.let{Text("合并到「${personChoiceLabel(it,people)}」")}
  CheckOption("我已核对，确认是同一个人物",checked=mergeConfirm,onCheckedChange={mergeConfirm=it})
 }},confirmButton={TextButton(enabled=!busy&&mergeConfirm&&targets.any{it.id==mergeTo},onClick={val to=mergeTo!!;mergeFrom=null;action{PersonRepository.merge(context,from.id,to,generation)}}){Text("确认合并")}},dismissButton={TextButton(onClick={mergeFrom=null}){Text("取消")}})}
 if(chooseContactMode)AlertDialog(onDismissRequest={chooseContactMode=false},title={Text("从手机联系人导入")},text={FormBody{
  TextButton(onClick={openContactPicker(true)}){Text("导入姓名和电话")}
  TextButton(onClick={openContactPicker(false)}){Text("仅导入姓名")}
 }},confirmButton={TextButton(onClick={chooseContactMode=false}){Text("取消")}})
 if(newPerson||editor!=null||contactSelection!=null){
  val existing=editor
  val imported=contactSelection
  val asSelf=createSelf&&newPerson&&existing==null&&imported==null
  PersonEditor(existing,imported,people.filter{!it.deleted&&it.mergedInto==null}.map{it.name}.toSet(),busy,message,onDismiss={newPerson=false;editor=null;contactSelection=null;message=""},onSave={fields,details->
   action(onSuccess={
    newPerson=false;editor=null;contactSelection=null;createSelf=false
    if(asSelf)DirectSpeech.get(context).participantsChanged(CaptureStatus.state.value.logicalId)
   },success=if(imported!=null)"已导入本机人物档案"else "人物资料已保存"){
    val savedId=PersonRepository.save(context,existing?.id,fields,false,generation,existing?.revision,details,fromContact=imported!=null)
    if(asSelf)SessionParticipants.bind(context,savedId)
   }
  })
 }
 confirmation?.let{(kind,id)->val texts=when(kind){"REPLACE_GROUP"->"原分组创建结果未知，云端可能留下空组。确认后新建替代组，不重复提交已未知的声纹注册；未核实分组删除接口。";"DELETE"->"将移除人物资料并停用声纹。此人及合并组的见面留言、关联的「后来」标题和个人笔记将永久删除。保留内部删除编号、历史原话和单句珍藏。云端排队软删除，源录音和旧备份另行管理。";else->"将立即停止后续使用，并在后台查询/软删除本项目声纹及清理临时对象。供应商软删除不等于物理擦除；源录音及既有备份仍会保留。旧版登记仅停止在本机使用。"}
  val title=when(kind){"REVOKE"->"移除全部声纹";"DELETE"->"移除人物";"REMOVE_SAMPLE"->"移除声纹样本";else->"处理未知分组结果"}
  val subject=when(kind){
   "REVOKE","DELETE"->people.firstOrNull{it.id==id}
   "REMOVE_SAMPLE"->activePerson
   else->null
  }
  val prompt=if(subject==null)texts else "「${personChoiceLabel(subject,people)}」\n$texts"
  AlertDialog(onDismissRequest={confirmation=null},title={Text(title)},text={DialogText(prompt)},confirmButton={TextButton(enabled=!busy,onClick={confirmation=null;LocalPlayback.interrupt();action{when(kind){"REVOKE"->VoiceIdentity.revoke(context,id);"DELETE"->VoiceIdentity.revoke(context,id,true);"REMOVE_SAMPLE"->VoiceIdentity.removeSample(context,id);"REPLACE_GROUP"->VoiceJobs.replaceUnknownGroup(context,id)}}}){Text("确认")}},dismissButton={TextButton(onClick={confirmation=null}){Text("取消")}})
 }
 approve?.let{sample->AlertDialog(onDismissRequest={approve=null},title={Text("登记这段声纹？")},text={
  DialogText("确认登记即表示已试听并取得本人同意，片段中只有此人清晰发言。将上传原音至豆包用于登记和后续比对，可能产生费用。")
 },confirmButton={TextButton(enabled=!busy,onClick={
  approve=null;LocalPlayback.interrupt()
  action{store.runInTransaction{check(store.voices().sample(sample.id)==sample);VoiceIdentity.approveInTransaction(context,store,sample.id)};VoiceJobs.schedule(context)}
 }){Text("确认登记")}},dismissButton={TextButton(onClick={approve=null}){Text("取消")}})}

}

@Composable
internal fun EnrollmentBanner() {
 val context = LocalContext.current
 fun seconds(view: CaptureView) = if (view.mode.startsWith("ENROLL")) view.capturedSamples / 16_000 else null
 val capture = CaptureStatus.state.collectAsStateWithLifecycle()
 val elapsed by remember(capture) { derivedStateOf(structuralEqualityPolicy()) { seconds(capture.value) } }
 if (elapsed != null) SettingsSection("正在采集声纹样本", inset = true) {
  Text("$elapsed / 15 秒", style = MaterialTheme.typography.bodyMedium)
  FilledTonalButton(onClick = { CaptureService.command(context, "STOP") }) { Text("结束样本采集") }
 }
}

@Composable private fun PersonDetailsSummary(person:Person){
 val context=LocalContext.current
 val stream=remember(person.id){LocalStore.get(context).personDetails().observe(person.id)}
 val details by stream.collectAsState(initial=null)
 val fields=listOfNotNull(
  person.aliases.takeIf{it.isNotBlank()}?.let{"别名" to it.lineSequence().filter(String::isNotBlank).joinToString("、")},
  person.company.takeIf{it.isNotBlank()}?.let{"公司" to it},
  person.position.takeIf{it.isNotBlank()}?.let{"职务" to it},
  person.profession.takeIf{it.isNotBlank()}?.let{"职业" to it},
  details?.gender?.let{"性别" to it},
  details?.phone?.let{"电话" to it},
  details?.let{if(it.observedAge!=null&&it.observedOn!=null)"年龄观察" to "${it.observedOn} · ${it.observedAge} 岁" else null},
  person.notes.takeIf{it.isNotBlank()}?.let{"备注" to it},
 )
 fields.forEach{(label,value)->
  Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(2.dp)){
   Text(label,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
   Text(value,style=MaterialTheme.typography.bodyMedium)
  }
 }
}

@Composable private fun PersonEditor(person:Person?,contact:ContactSelection?,existingNames:Set<String>,busy:Boolean,message:String,onDismiss:()->Unit,onSave:(PersonFields,PersonDetailsInput)->Unit){
 val context=LocalContext.current
 var details by remember(person?.id,contact){mutableStateOf(PersonDetailsInput(phone=contact?.phone.orEmpty()))}
 var detailsReady by remember(person?.id){mutableStateOf(person==null)}
 var detailsFailed by remember(person?.id){mutableStateOf(false)}
 LaunchedEffect(person?.id){
  if(person!=null){
   try{
    val saved=withContext(Dispatchers.IO){LocalStore.get(context).personDetails().observe(person.id).first()}
    details=PersonDetailsInput(gender=saved?.gender.orEmpty(),phone=saved?.phone.orEmpty(),observedAge=saved?.observedAge?.toString().orEmpty(),observedOn=saved?.observedOn.orEmpty())
    detailsReady=true
   }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){detailsFailed=true}
  }
 }
 var name by remember(person?.id,contact){mutableStateOf(person?.name?:contact?.name.orEmpty())};var notes by remember{mutableStateOf(person?.notes.orEmpty())};var expanded by remember{mutableStateOf(false)}
 var aliases by remember{mutableStateOf(person?.aliases.orEmpty())};var company by remember{mutableStateOf(person?.company.orEmpty())};var position by remember{mutableStateOf(person?.position.orEmpty())};var profession by remember{mutableStateOf(person?.profession.orEmpty())}
 val fields=PersonFields(name,notes,aliases,company,position,profession)
 val detailError=runCatching{details.toRecord(person?.id.orEmpty(),java.time.LocalDate.now())}.exceptionOrNull()?.message
 val valid=detailsReady&&detailError==null&&runCatching{fields.validate()}.isSuccess
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text(when{contact!=null->"核对导入的联系人";person==null->"新人物";else->"本机人物资料"})},text={FormBody{
  if(contact!=null)Text("确认后复制到本机人物档案。手机通讯录后续变化不会同步。",style=MaterialTheme.typography.bodySmall)
  Text("只需填写姓名或称呼",style=MaterialTheme.typography.titleSmall)
  OutlinedTextField(value=name,onValueChange={name=it},label={Text("姓名或称呼")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
  if(person==null&&name.trim() in existingNames)Text("已有同名档案，请核对后再创建。",style=MaterialTheme.typography.bodySmall)
  OutlinedTextField(value=aliases,onValueChange={aliases=it},label={Text("别名")},supportingText={Text("每行一个")},enabled=!busy,modifier=Modifier.fillMaxWidth())
  OutlinedTextField(value=company,onValueChange={company=it},label={Text("公司")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
  OutlinedTextField(value=position,onValueChange={position=it},label={Text("职务")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
  if(detailsReady)OutlinedTextField(details.phone,{details=details.copy(phone=it)},enabled=!busy,label={Text("电话（选填）")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Phone),singleLine=true,modifier=Modifier.fillMaxWidth())
  OutlinedTextField(value=notes,onValueChange={notes=it},label={Text("备注")},enabled=!busy,modifier=Modifier.fillMaxWidth())
  HorizontalDivider(Modifier.padding(vertical=4.dp))
  TextButton(onClick={expanded=!expanded}){Text(if(expanded)"收起更多资料" else "更多资料")}
  if(detailsReady&&expanded){
   OutlinedTextField(value=profession,onValueChange={profession=it},label={Text("职业")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
   OutlinedTextField(details.gender,{details=details.copy(gender=it)},enabled=!busy,label={Text("性别（选填）")},singleLine=true,modifier=Modifier.fillMaxWidth())
   OutlinedTextField(details.observedAge,{details=details.copy(observedAge=it)},enabled=!busy,label={Text("观察年龄（选填）")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true,modifier=Modifier.fillMaxWidth())
   ChoiceDateField("观察日期", details.observedOn, { details=details.copy(observedOn=it) }, enabled=!busy)
   Text("请同时选择观察日期并填写观察年龄。", style=MaterialTheme.typography.bodySmall)
  }
  detailError?.let{Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
  if(!detailsReady)Text(if(detailsFailed)"读取补充资料失败，请关闭后重试。"else "正在读取补充资料。",style=MaterialTheme.typography.bodySmall)
  if(person!=null)Text("修改资料会停用旧的人物背景发送授权，需在详情中重新审核字段。")
  if(message.isNotBlank())Text(message)
 }},confirmButton={TextButton(enabled=valid&&!busy,onClick={onSave(fields,details)}){Text(if(contact!=null)"确认导入"else "保存")}},dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}

@Composable fun IdentityCorrection(row:Utterance,people:List<Person>,generation:Long,preferGroup:Boolean,
 onDismiss:()->Unit,onSaved:(String)->Unit){
 val context=LocalContext.current;val coroutine=rememberCoroutineScope()
 var chosen by remember(row){mutableStateOf<Person?>(null)}
 var explicit by remember(row){mutableStateOf(false)}
 var all by remember(row,generation){mutableStateOf(false)}
 var scope by remember(row,generation){mutableStateOf<CorrectionScope?>(null)}
 var notice by remember(row,generation){mutableStateOf("")};var busy by remember{mutableStateOf(false)}
 LaunchedEffect(row,generation){
  val checked=withContext(Dispatchers.IO){runCatching{VoiceIdentity.correctionScope(context,row,generation)}.getOrNull()}
  all=preferGroup&&checked?.canBatch==true
  scope=checked
  if(scope==null)notice="来源已变化，请重新打开发言人"
 }
 val choices=remember(people){people.filter{!it.deleted&&it.mergedInto==null}}
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text("纠正发言人")},text={FormBody{
  Text("应用范围",style=MaterialTheme.typography.labelLarge)
  if(scope==null && notice.isEmpty())Text("正在核对应用范围…")
  scope?.let{review->
   RadioOption("仅这一段",selected=!all,onClick={if(!busy)all=false})
   if(review.canBatch)RadioOption("本识别段内该云端编号的 ${review.members.size} 段",selected=all,onClick={if(!busy)all=true})
   when{
    review.source.protectedFromBatch(generation)->Text("此段已有人工更正，可单独修改。批量更正会跳过此段。",style=MaterialTheme.typography.bodySmall)
    review.protectedCount>0->Text("同编号中有 ${review.protectedCount} 段人工更正已受保护，未计入批量范围。",style=MaterialTheme.typography.bodySmall)
    else->Unit
   }
  }
  Text("更正为",style=MaterialTheme.typography.labelLarge)
  PersonChoiceButton(choices,chosen,!busy&&scope!=null,"选择发言人"){chosen=it;explicit=false}
  if(chosen!=null){
   CheckOption("检查此段能否作为声纹样本",checked=explicit,onCheckedChange={explicit=it})
   if(explicit)Text("仅检查你点开的这一段。合格后可到人物页试听审核，再决定是否登记。",style=MaterialTheme.typography.bodySmall)
  }
  if(notice.isNotEmpty())Text(notice)
 }},confirmButton={TextButton(enabled=!busy&&scope!=null&&chosen in choices,onClick={
  val reviewed=scope?:return@TextButton;val target=chosen?:return@TextButton;val bulk=all;val suggest=explicit;busy=true
  coroutine.launch{val result=withContext(Dispatchers.IO){runCatching{VoiceIdentity.correctReviewed(context,reviewed,target,bulk,suggest)}}
   busy=false;result.onSuccess(onSaved).onFailure{scope=null;notice="人物或应用范围已变化，请关闭后重新确认"}}
 }){Text("应用更正")}},dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}
