package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import cn.anran.aiassistant.direct.export.matchesTaskSource
import cn.anran.aiassistant.direct.maintenance.AudioRetention
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal data class TaskForm(val existing:UserTask?=null,val candidate:TaskCandidate?=null,val generation:Long,val sourceQuote:String?=null)
private data class ProgressForm(val task:UserTask,val rule:TaskProgressRule?,val generation:Long)
private data class TaskHistory(val taskId:String,val revisions:List<TaskRevision>)
private data class TaskCompletion(val before:UserTask,val trackingPaused:Boolean)
internal fun statusName(status:String)=when(status){"TODO"->"待办";"DOING"->"进行中";"DONE"->"完成";else->status}
internal fun taskMatches(task: UserTask, filter: String, selfName: String?): Boolean {
 val owner = task.owner?.trim().orEmpty()
 val mine = owner == "我" || owner == "本人" || (owner.isNotBlank() && owner == selfName)
 return when (filter) {
  "ALL" -> true
  "MINE" -> task.status != "DONE" && mine
  "OTHER" -> task.status != "DONE" && !mine && owner.isNotBlank() &&
      owner !in setOf("未知", "待确认", "未分配", "待定", "我们", "大家", "双方") &&
      owner.none { it in "、,，/&和与＋+；;" }
  else -> task.status == filter
 }
}

internal fun nextAgreement(tasks: List<UserTask>) = tasks.asSequence()
 .filter { !it.deleted && it.status in setOf("TODO","DOING") && it.evidenceState != "NEEDS_REVIEW" }
 .minWithOrNull(compareBy<UserTask> { it.dueDate ?: "9999-12-31" }.thenBy { it.createdAt }.thenBy { it.id })

private val taskTabs = listOf("ALL" to "全部","MINE" to "我答应的","OTHER" to "等对方","DONE" to "已完成")

internal fun agreementGroup(task: UserTask, selfName: String?) = when {
 task.status=="DONE" -> "已完成"
 taskMatches(task,"MINE",selfName) -> "我答应的"
 taskMatches(task,"OTHER",selfName) -> "等对方"
 else -> "其他约定"
}

internal fun featuredAgreement(rows: List<UserTask>, selfName: String?) = nextAgreement(rows.filter {
 taskMatches(it,"MINE",selfName) && it.evidenceState=="VALID" && !it.sourceId.isNullOrBlank() &&
  !it.recordingId.isNullOrBlank() && it.sourceRevision!=null && it.quote.isNotBlank()
})

@Composable private fun TaskFilters(filter:String, select:(String)->Unit, search:Boolean, toggle:()->Unit) {
 Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
  Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
      horizontalArrangement=Arrangement.spacedBy(10.dp)) {
   taskTabs.forEach { (key,label) ->
    val selected=filter==key
    val ink=if(selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(Modifier.widthIn(min=48.dp).heightIn(min=50.dp).selectable(selected,role=Role.Tab){select(key)}
      .padding(vertical=4.dp),contentAlignment=Alignment.Center) {
     Text(label,Modifier.padding(horizontal=3.dp,vertical=7.dp),style=MaterialTheme.typography.labelLarge,
          fontWeight=if(selected) FontWeight.Bold else FontWeight.Normal,color=ink)
     if(selected) Box(Modifier.align(Alignment.BottomCenter).size(19.dp,3.dp).background(ink, CircleShape))
    }
   }
  }
  IconButton(onClick=toggle){Icon(JournalIcons[if(search)"X" else "Search"],if(search)"退出搜索" else "搜索任务",Modifier.size(19.dp))}
 }
}

private data class TaskSource(val title:String, val original:String, val playable:Boolean)

@Composable private fun AgreementCard(task:UserTask, store:LocalStore, enabled:Boolean, featured:Boolean,
  open:()->Unit, locate:(Boolean)->Unit, complete:()->Unit) {
 val scheme=MaterialTheme.colorScheme
 val ink=scheme.tertiary
 var source by remember(task){mutableStateOf<TaskSource?>(null)}
 var loaded by remember(task){mutableStateOf(false)}
 LaunchedEffect(task) {
  source=withContext(Dispatchers.IO) {
   runCatching {
    val row=task.sourceId?.let{store.speech().row(it)} ?:return@runCatching null
    if(!matchesTaskSource(row,task.recordingId,task.sourceId,task.sourceRevision,task.quote))return@runCatching null
    val record=store.recordings().find(row.recordingId) ?:return@runCatching null
    val title=store.business().displayTitleNow(record.logicalId.ifBlank{record.id})
    val cleared=AudioRetention.isCleared(store,task.generation,record.id)
    val canPlay=!cleared && record.endedAt!=null && TranscriptReducer.hasAudioAnchor(row) && row.endSample<=record.samples
    TaskSource(title,when {
     cleared -> "原音已清理"
     record.endedAt==null -> "等待原音保存"
     !canPlay -> "暂无可播原音"
     else -> "回听原音"
    },canPlay)
   }.getOrNull()
  }
  loaded=true
 }
 val current=source
 val fill=if(featured)scheme.tertiaryContainer else scheme.surfaceVariant
 Column(Modifier.fillMaxWidth().padding(top=12.dp,bottom=5.dp).clip(MaterialTheme.shapes.large)
  .background(Brush.horizontalGradient(listOf(fill,if(featured)lerp(fill,ink,.065f) else fill)))
  .padding(horizontal=18.dp,vertical=12.dp)) {
  if(featured) {
   Row(Modifier.fillMaxWidth().clickable(onClickLabel="查看任务详情",onClick=open).heightIn(min=48.dp),
       verticalAlignment=Alignment.CenterVertically) {
    Text("下一个约定",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=ink)
    Text(task.dueDate?:"日期待定",Modifier.weight(1f,fill=false),style=MaterialTheme.typography.bodySmall,color=ink)
    Icon(JournalIcons["ChevronRight"],null,Modifier.size(14.dp),tint=ink)
   }
   Text(task.title,Modifier.fillMaxWidth().clickable(onClick=open).padding(vertical=6.dp),
    style=ReadingTitleTypography,maxLines=3,overflow=TextOverflow.Ellipsis)
  } else Text(current?.title?.takeIf{it.isNotBlank()}?:"当时的对话",style=MaterialTheme.typography.labelLarge,color=scheme.primary)
  Row(Modifier.fillMaxWidth().clickable(enabled=current!=null,onClickLabel="定位原话"){locate(false)}
    .heightIn(min=53.dp).padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically,
    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
   Icon(JournalIcons["Quote"],null,Modifier.size(17.dp).rotate(180f),tint=ink)
   Text(when{current!=null->task.quote;loaded->"原话已修改或暂时无法查看";else->"正在读取原话…"},
    maxLines=if(featured)3 else Int.MAX_VALUE,overflow=TextOverflow.Ellipsis,
    style=MaterialTheme.typography.titleSmall,color=scheme.onSurfaceVariant)
  }
  ActionRow {
   if(current!=null) {
    if(current.playable)TextButton(onClick={locate(true)},contentPadding=PaddingValues(end=6.dp)) {
     Box(Modifier.size(31.dp).background(ink,CircleShape),contentAlignment=Alignment.Center){
      Icon(JournalIcons["Play"],null,Modifier.size(15.dp),tint=scheme.onTertiary)
     }
     Icon(JournalIcons["AudioLines"],null,Modifier.padding(horizontal=7.dp).size(19.dp),tint=ink)
     Text(current.original,color=ink,style=MaterialTheme.typography.bodySmall)
    } else SettingNote(current.original)
    if(!featured)TextButton(onClick={locate(false)}){Text("回到原话")}
   }
   if(featured)OutlinedButton(onClick=complete,enabled=enabled,border=BorderStroke(1.dp,ink.copy(alpha=.5f)),
     colors=ButtonDefaults.outlinedButtonColors(contentColor=ink),contentPadding=PaddingValues(horizontal=14.dp)){
    Icon(JournalIcons["Check"],null,Modifier.size(16.dp))
    Text("完成")
   }
  }
 }
}

@Composable private fun AgreementRow(task:UserTask,enabled:Boolean,open:()->Unit,toggle:()->Unit,locate:()->Unit) {
 val done=task.status=="DONE"
 val scheme=MaterialTheme.colorScheme
 Row(Modifier.fillMaxWidth().heightIn(min=77.dp),verticalAlignment=Alignment.CenterVertically) {
  IconButton(enabled=enabled,onClick=toggle){
   Icon(JournalIcons[if(done)"CircleCheck" else "Circle"],if(done)"重新打开" else "标为完成",
     Modifier.size(22.dp),tint=if(done)calmText else scheme.outline)
  }
  Column(Modifier.weight(1f).clickable(onClickLabel="查看任务详情",onClick=open)
     .heightIn(min=62.dp).padding(vertical=10.dp),verticalArrangement=Arrangement.spacedBy(4.dp,Alignment.CenterVertically)) {
   Text(task.title,style=MaterialTheme.typography.titleMedium,maxLines=3,overflow=TextOverflow.Ellipsis)
   Text(listOfNotNull(task.dueDate,task.owner?:"未分配",if(task.status=="DOING")"进行中" else null).joinToString(" · "),
     style=MaterialTheme.typography.bodySmall,color=scheme.onSurfaceVariant)
   if(done&&task.notes.isNotBlank())Text(task.notes,maxLines=2,overflow=TextOverflow.Ellipsis,color=scheme.tertiary,style=MaterialTheme.typography.bodyMedium)
   if(task.evidenceState=="NEEDS_REVIEW")Text("约定可能有变化，请核对原话",color=scheme.error,style=MaterialTheme.typography.bodySmall)
  }
  if(task.recordingId!=null&&task.sourceId!=null&&task.evidenceState!="SOURCE_DELETED")
   IconButton(onClick=locate){Icon(JournalIcons["AudioLines"],"定位当时的原话",Modifier.size(20.dp),tint=scheme.primary)}
 }
 SettingsDivider()
}

@Composable fun TaskPanel(onSource:(String,String)->Unit){
 val verifiedSource = LocalMemorySource.current
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val coroutine=rememberCoroutineScope()
 val review by remember(context){TaskRepository.observeForReview(context)}.collectAsState(initial=null)
 val tasks=review?.tasks
 val candidates=review?.candidates
 var form by remember{mutableStateOf<TaskForm?>(null)};var message by remember{mutableStateOf("")};var busy by remember{mutableStateOf(false)}
 var query by rememberSaveable{mutableStateOf("")};var filter by rememberSaveable{mutableStateOf("ALL")}
 var search by rememberSaveable{mutableStateOf(false)}
 var completionUndo by remember{mutableStateOf<TaskCompletion?>(null)}
 var progressCompletion by remember{mutableStateOf<UserTask?>(null)}
 var remove by remember{mutableStateOf<UserTask?>(null)};var history by remember{mutableStateOf<TaskHistory?>(null)}
 var progressForm by remember{mutableStateOf<ProgressForm?>(null)}
 fun generation()=context.getSharedPreferences("settings",0).getLong("generation",0)
 val dataGeneration=generation()
 fun verifySource(recording:String,id:String,revision:Int?,g:Long,quote:String,play:Boolean=false) {
  coroutine.launch {
   val row=withContext(Dispatchers.IO){runCatching{store.speech().row(id)}.getOrNull()}
   if(g!=generation()||!matchesTaskSource(row,recording,id,revision,quote))message="原话已失效或发生修改，请重新核对。"
   else verifiedSource(HistoryFocus(recording,id,verified=row,verifiedGeneration=g,playNow=play))
  }
 }
 val rules by remember(dataGeneration){store.taskProgress().observeRules(dataGeneration)}.collectAsState(initial=null)
 val progressRules=remember(rules){rules.orEmpty().associateBy{it.taskId}}
 val progressFailure by TaskProgressRepository.failureGeneration.collectAsState()
 fun run(block:()->Unit,closeOnSuccess:Boolean=false,onSaved:()->Unit={}){
  if(busy)return
  val expectedGeneration=generation()
  busy=true
  message=""
  coroutine.launch{
   try{
    val result=withContext(Dispatchers.IO){runCatching{cn.anran.aiassistant.direct.maintenance.OperationGate.shared{check(generation()==expectedGeneration);block()}}}
    if(result.isSuccess){
     message="已保存"
     if(closeOnSuccess)form=null
     onSaved()
    }else message=(result.exceptionOrNull() as? IllegalArgumentException)?.message?.takeIf{it.isNotBlank()}
      ?:"未能保存，请重新打开任务，核对原话和填写的内容。"
   }finally{busy=false}
  }
 }
 var expanded by rememberSaveable(dataGeneration){mutableStateOf<String?>(null)}
 fun complete(task:UserTask,trackingPaused:Boolean){
  run({TaskRepository.save(context,task,task.title,task.owner,task.dueDate,"DONE",task.notes,task.generation)},
   onSaved={expanded=null;completionUndo=TaskCompletion(task,trackingPaused);message=""})
 }
 LaunchedEffect(Unit){withContext(Dispatchers.IO){TaskRepository.sync(context,reviewProfileHistory=false)}}
 val selfId=rememberSelfContact()
 var selfName by remember(selfId,dataGeneration){mutableStateOf<String?>(null)}
 LaunchedEffect(selfId,dataGeneration) {
  selfName=if(selfId==null)null else withContext(Dispatchers.IO) {
   val people=store.voices().people().first().filter{!it.deleted&&it.mergedInto==null}
   people.singleOrNull{it.id==selfId}?.name?.trim()?.takeIf{name->people.count{it.name.trim()==name}==1}
  }
 }
 HistoryHeaderAction(if(busy)null else ({message="";form=TaskForm(generation=generation())}))
 val visible=remember(tasks,filter,query,selfName){tasks.orEmpty().filter{
  taskMatches(it,filter,selfName)&&(query.isBlank()||it.title.contains(query,true)||
   it.owner.orEmpty().contains(query,true)||it.notes.contains(query,true))
 }}
 val next=remember(visible,selfName){featuredAgreement(visible,selfName)}
 val groups=remember(visible,next,selfName,filter,query){
  visible.filterNot{it.id==next?.id||filter=="ALL"&&query.isBlank()&&it.status=="DONE"}.groupBy{agreementGroup(it,selfName)}
 }
 val pending=remember(candidates){candidates.orEmpty().filter{it.status=="PENDING"}}
 val listState=rememberLazyListState()
 fun select(key:String){filter=key;coroutine.launch{listState.scrollToItem(0)}}
 fun edit(task:UserTask){message="";form=TaskForm(existing=task,generation=task.generation)}
 fun toggle(task:UserTask){
  if(task.status=="DONE")run({TaskRepository.save(context,task,task.title,task.owner,task.dueDate,"TODO",task.notes,task.generation)},
   onSaved={completionUndo=null;expanded=null;message="已重新打开任务"})
  else if(progressRules[task.id]?.armedAt!=null)progressCompletion=task else complete(task,false)
 }
 fun locate(task:UserTask,play:Boolean=false){
  verifySource(task.recordingId?:return,task.sourceId?:return,task.sourceRevision,task.generation,task.quote,play)
 }
 androidx.activity.compose.BackHandler(enabled=search&&expanded==null&&form==null){query="";search=false}
 if(tasks==null||candidates==null)Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
  CircularProgressIndicator(Modifier.size(24.dp),strokeWidth=2.dp)
 } else {
 LazyColumn(Modifier.fillMaxSize(),state=listState,contentPadding=PaddingValues(start=21.dp,end=21.dp,bottom=24.dp)){
  item(key="task-tools"){
   TaskFilters(filter,::select,search){search=!search;if(!search)query=""}
   if(search)JournalSearch(query,"搜索任务、负责人或备注"){query=it}
   if(search||filter in setOf("TODO","DOING"))ActionRow{
    (listOf("ALL")+TaskPolicy.statuses).forEach{status->
     FilterChip(selected=filter==status,onClick={select(status)},modifier=Modifier.heightIn(min=48.dp),
      label={Text(if(status=="ALL")"全部"else statusName(status))})
    }
   }
   TaskCalendarReviews()
   if(progressFailure==dataGeneration)SettingNote("有进度未能保存，请在任务详情中查看修订记录。")
  }
  if(filter=="DONE"&&visible.isNotEmpty())item(key="done-cover"){
   Box(Modifier.fillMaxWidth().padding(top=12.dp).clip(MaterialTheme.shapes.large)
       .background(MaterialTheme.colorScheme.surfaceVariant).heightIn(min=158.dp)){
    MemoryArt(1,Modifier.matchParentSize())
    Text("一件件，说到做到。",Modifier.align(Alignment.BottomStart).background(
      MaterialTheme.colorScheme.surface.copy(alpha=.86f),MaterialTheme.shapes.medium).padding(12.dp),style=ReadingTitleTypography)
   }
  }
  if(next!=null)item(key=next.id){
   AgreementCard(next,store,!busy&&rules!=null,true,{expanded=next.id},{locate(next,it)},{toggle(next)})
  }
  if(next==null&&groups.isEmpty()&&!(pending.isNotEmpty()&&filter=="ALL"&&query.isBlank()))item(key="empty"){
   SettingNote(when {
    query.isNotBlank()->"没有找到相关任务，换个关键词试试。"
    filter=="DONE"->"完成的任务会收在这里。"
    filter=="ALL"&&tasks.isEmpty()->"还没有任务。点右上角的加号新建，或在对话里选一句原话记为任务。"
    else->"这一组暂时没有任务。"
   })
  }
  for(group in listOf("我答应的","等对方","其他约定","已完成")){
   val rows=groups[group]?:continue
   if(filter=="ALL"||filter=="TODO"||filter=="DOING")item(key="group:$group"){SettingGroup(group){}}
   items(rows,key={it.id}){task->
    AgreementRow(task,!busy&&rules!=null,{expanded=task.id},{toggle(task)},{locate(task)})
   }
  }
  if(pending.isNotEmpty()&&filter=="ALL"&&query.isBlank()){
   item(key="candidate-heading"){SettingGroup("待确认 · "+pending.size+" 项"){}}
   items(pending,key={"candidate:"+it.id}){candidate->
    Column(Modifier.padding(vertical=10.dp)){
     Text(candidate.text,style=MaterialTheme.typography.titleMedium)
     SettingNote(listOf(candidate.ownerText?:"负责人待定",candidate.dueText?:"时间待定").joinToString(" · "))
     Text("“"+candidate.quote+"”",style=MaterialTheme.typography.bodyMedium)
     if(candidate.taskId!=null)SettingNote("确认后更新原任务和来源，保留当前进度。")
     ActionRow{
      TextButton(enabled=!busy,onClick={coroutine.launch{
       val linked=withContext(Dispatchers.IO){candidate.taskId?.let{store.business().task(it)}}
       message="";form=TaskForm(linked,candidate,candidate.generation)
      }}){Text(if(candidate.taskId==null)"核对并创建" else "核对更新")}
      TextButton(onClick={verifySource(candidate.recordingId,candidate.sourceId,candidate.sourceRevision,candidate.generation,candidate.quote)}){Text("查看原话")}
      TextButton(enabled=!busy,onClick={run({TaskRepository.reject(context,candidate.id,candidate.generation)},onSaved={message="已忽略这条建议"})}){Text("忽略")}
     }
     SettingsDivider()
    }
   }
  }
  if(filter!="DONE")item(key="finished"){
   Box(Modifier.fillMaxWidth().padding(top=17.dp),contentAlignment=Alignment.Center){
    TextButton(onClick={select("DONE")},colors=ButtonDefaults.textButtonColors(contentColor=MaterialTheme.colorScheme.onSurfaceVariant)){
     Icon(JournalIcons["CircleCheckBig"],null,Modifier.size(18.dp))
     Text("看已完成的事",Modifier.padding(horizontal=7.dp),style=MaterialTheme.typography.bodySmall)
     Icon(JournalIcons["ChevronRight"],null,Modifier.size(14.dp))
    }
   }
  }
 }
 val selected=tasks.firstOrNull{it.id==expanded}
 if(selected!=null)key(selected.id){
  val task=selected
  val done=task.status=="DONE"
  WorkbenchBottomPanel("任务详情",onClose={expanded=null},beforeClose={!busy},footer={
   SettingButton(if(done)"重新打开" else "标为完成",JournalIcons[if(done)"Circle" else "Check"],primary=true,
      enabled=!busy&&rules!=null){toggle(task)}
  }){
   Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
    Text(agreementGroup(task,selfName),Modifier.weight(1f),color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.labelLarge)
    IconButton(enabled=!busy,onClick={edit(task)}){Icon(JournalIcons["Pencil"],"编辑任务",Modifier.size(20.dp))}
   }
   Text(task.title,Modifier.padding(bottom=16.dp),style=ReadingTitleTypography)
   SettingRow("截止日期",task.dueDate?:"日期待定",JournalIcons["Clock"],detail=task.dueText?.let{"当时说的是「$it」"}.orEmpty(),enabled=!busy){edit(task)}
   SettingRow("由谁完成",task.owner?:"未分配",JournalIcons["UserRound"],enabled=!busy){edit(task)}
   SettingRow("进度",statusName(task.status),JournalIcons["CircleCheck"],enabled=!busy){edit(task)}
   SettingRow(if(done)"顺手记一句后来" else "备注",icon=JournalIcons["PencilLine"],detail=task.notes,enabled=!busy){edit(task)}
   when(task.evidenceState){
    "SOURCE_DELETED"->SettingNote("原会话已删除，任务仍保留。")
    "NEEDS_REVIEW"->SettingNote("约定可能有变化，请核对原话和时间。")
   }
   if(task.sourceId!=null&&task.evidenceState!="SOURCE_DELETED")
    AgreementCard(task,store,false,false,{}, {locate(task,it)}, {})
   SettingGroup("更多"){
    SettingRow("进度规则",if(progressRules[task.id]?.armedAt!=null)"已开启" else "未开启",JournalIcons["ListChecks"],enabled=!busy&&rules!=null){
     message="";progressForm=ProgressForm(task,progressRules[task.id],task.generation)
    }
    SettingRow("修订记录",icon=JournalIcons["History"],enabled=!busy){
     coroutine.launch{
      val records=withContext(Dispatchers.IO){runCatching{store.business().revisions(task.id)}.getOrNull()}
      if(expanded==task.id&&generation()==task.generation){
       if(records==null)message="暂时无法读取修订记录，请稍后重试。" else history=TaskHistory(task.id,records)
      }
     }
    }
   }
   TextButton(enabled=!busy,onClick={remove=task}){Text("删除此任务",color=MaterialTheme.colorScheme.error)}
   if(message.isNotBlank())SettingNote(message)
  }
 }
 completionUndo?.let { completion ->
  val before=completion.before
  val done=tasks.firstOrNull{it.id==before.id&&it.status=="DONE"&&it.revision==before.revision+1}
  WorkbenchBottomPanel("这件事，办好了。",onClose={completionUndo=null},beforeClose={!busy},footer={close->
   ActionRow{
    TextButton(enabled=!busy&&done!=null,onClick={
     if(done!=null)run({TaskRepository.save(context,done,before.title,before.owner,before.dueDate,before.status,before.notes,before.generation)},
      onSaved={completionUndo=null;message=if(completion.trackingPaused)"已撤销完成。可在进度规则中重新开启自动跟进。"else "已撤销完成。"})
    }){Text("撤销")}
    Button(enabled=!busy,onClick=close){Text("完成")}
   }
  }){
   Text(before.title,style=ReadingTitleTypography)
   if(done!=null)SettingRow("顺手记一句后来",icon=JournalIcons["PencilLine"],enabled=!busy){edit(done);completionUndo=null}
   if(message.isNotBlank())SettingNote(message)
  }
 }
 if(message.isNotBlank()&&form==null&&selected==null&&completionUndo==null&&progressForm==null){
  LaunchedEffect(message){delay(4800);message=""}
  Box(Modifier.fillMaxSize(),contentAlignment=Alignment.BottomCenter){
   Snackbar(Modifier.padding(12.dp),dismissAction={IconButton({message=""}){Icon(JournalIcons["X"],"关闭提示")}}){Text(message)}
  }
 }
 }
 progressCompletion?.let{task->
  AlertDialog(onDismissRequest={progressCompletion=null},title={Text("标为完成？")},
   text={DialogText("完成此任务会暂停自动跟进。撤销完成后，可以在进度规则中重新开启。")},
   confirmButton={TextButton(enabled=!busy,onClick={progressCompletion=null;complete(task,true)}){Text("标为完成")}},
   dismissButton={TextButton(onClick={progressCompletion=null}){Text("取消")}})
 }
 form?.let{draft->TaskEditor(draft,busy,message,progressRules[draft.existing?.id]?.armedAt!=null,onDismiss={if(!busy)form=null},onSave={title,owner,date,status,notes->run({if(draft.candidate!=null)TaskRepository.accept(context,draft.candidate.id,title,owner,date,notes,draft.generation,draft.existing?.revision,draft.existing?.id)else TaskRepository.save(context,draft.existing,title,owner,date,status,notes,draft.generation)},true)})}
 progressForm?.let{draft->TaskProgressRuleDialog(draft.task,draft.rule,busy,message,onDismiss={progressForm=null}){start,complete,enabled->
  run({TaskProgressRepository.setRule(context,draft.task,draft.rule,start,complete,enabled,draft.generation)},onSaved={progressForm=null;message="已保存任务进度规则"})
 }}
 remove?.let{task->AlertDialog(onDismissRequest={remove=null},title={Text("删除任务？")},text={DialogText("原音、待办建议和修订记录会保留。开启日历同步时会一并处理与此任务关联的系统事件，存在不同修改时先请你核对。")},confirmButton={TextButton(enabled=!busy,onClick={remove=null;run({TaskRepository.remove(context,task,task.generation)},onSaved={expanded=null;message="已删除任务"})}){Text("删除")}},dismissButton={TextButton(onClick={remove=null}){Text("取消")}})}
 history?.let{TaskRevisionDialog(it.taskId,it.revisions,onDismiss={history=null},onSource=onSource)}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun TaskEditor(form:TaskForm,busy:Boolean,error:String,progressArmed:Boolean,onDismiss:()->Unit,
 onViewSource:(()->Unit)?=null,onSave:(String,String?,String?,String,String)->Unit){
 val existing=form.existing;val candidate=form.candidate
 val changedDeadline=TaskEvidencePolicy.requiresDeadlineReview(existing,candidate)
 var title by remember{mutableStateOf(existing?.title?:candidate?.text?:form.sourceQuote?.take(120).orEmpty())};var owner by remember{mutableStateOf(existing?.owner?:candidate?.ownerText.orEmpty())}
 var due by remember{mutableStateOf(existing?.dueDate?.takeUnless{changedDeadline}.orEmpty())};var status by remember{mutableStateOf(existing?.status?:"TODO")};var notes by remember{mutableStateOf(existing?.notes.orEmpty())}
 val valid=runCatching{TaskPolicy.validate(title,owner.takeIf{it.isNotBlank()},due.takeIf{it.isNotBlank()},status,notes)}.isSuccess
 val heading=when {
  candidate!=null->"核对待办建议"
  form.sourceQuote!=null->"从原话记一件事"
  existing==null->"记一件事"
  else->"编辑任务"
 }
 WorkbenchBottomPanel(heading,onClose=onDismiss,beforeClose={!busy},footer={
  SettingButton(if(busy)"保存中…" else if(existing==null)"确认记下" else "保存",JournalIcons["Check"],primary=true,
   enabled=valid&&!busy){onSave(title,owner.takeIf{it.isNotBlank()},due.takeIf{it.isNotBlank()},status,notes)}
 }){
  Column(Modifier.fillMaxWidth().padding(top=6.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
   val quote=candidate?.quote?:form.sourceQuote?:existing?.quote?.takeIf{onViewSource!=null}
   if(!quote.isNullOrBlank())SettingHint("当时的原话",quote,JournalIcons["Quote"],warm=true)
   onViewSource?.let{TextButton(enabled=!busy,onClick=it){Text("回到原话")}}
   candidate?.dueText?.let{SettingNote("当时说的是「$it」，请自行确认截止日期。")}
   if(changedDeadline)SettingNote("对话中的时间有变化，请重新选择日期，也可以先留空。")
   OutlinedTextField(title,{title=it},Modifier.fillMaxWidth(),enabled=!busy,label={Text("要做什么")},
     isError=title.length>300,shape=MaterialTheme.shapes.medium)
   OutlinedTextField(owner,{owner=it},Modifier.fillMaxWidth(),enabled=!busy,label={Text("由谁完成")},
     placeholder={Text("可以先不填")},isError=owner.length>120,shape=MaterialTheme.shapes.medium)
   ChoiceDateField("截止日期",due,{due=it},enabled=!busy,emptyLabel="日期待定")
   if(candidate==null)ActionRow {
    TaskPolicy.statuses.forEach{value->FilterChip(selected=status==value,onClick={status=value},enabled=!busy,
      modifier=Modifier.heightIn(min=48.dp),label={Text(statusName(value))})}
   } else SettingNote(if(existing==null)"确认后加入待办。" else "保留当前进度 · "+statusName(existing.status))
   if(progressArmed&&existing!=null&&(title.trim()!=existing.title||candidate==null&&status!=existing.status))
    SettingNote("保存后会暂停自动跟进，可在进度规则中重新开启。")
   OutlinedTextField(notes,{notes=it},Modifier.fillMaxWidth(),enabled=!busy,minLines=2,
    label={Text(if(status=="DONE")"后来怎么样了" else "备注与进展")},isError=notes.length>4000,shape=MaterialTheme.shapes.medium)
   when{
    title.length>300->SettingNote("请将任务内容缩短到 300 字以内。")
    owner.length>120->SettingNote("请将负责人缩短到 120 字以内。")
    notes.length>4000->SettingNote("请将备注缩短到 4000 字以内。")
   }
   if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  }
 }
}
