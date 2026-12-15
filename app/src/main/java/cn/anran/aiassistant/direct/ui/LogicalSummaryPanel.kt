package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.export.ConversationExportSelection
import cn.anran.aiassistant.direct.export.ExportMinutesVersion
import cn.anran.aiassistant.direct.summary.*
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import org.json.*

private data class DisplayedSummary(
 val job:LogicalSummaryJob,val requestId:String,val body:JSONObject,val sourceValid:Boolean,val epoch:Long
)
private data class SummarySourceDialog(val summary:DisplayedSummary,val item:MinutesItem)

@Composable internal fun LogicalSummaryPanel(logical:String,generation:Long,sourceVersion:String,template:MinutesTemplate,
 onTemplate:(MinutesTemplate)->Unit,
 onSource:(DisplayedSummaryReference)->Unit,onInfo:()->Unit,onExport:(ConversationExportSelection)->Unit,onReady:(Boolean)->Unit){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val scope=rememberCoroutineScope();val revision by StrategyRepository.get(context).revisions.collectAsState()
 val personContextVersion by cn.anran.aiassistant.direct.domain.PersonContextRepository.changes.collectAsState()
 val loadedJobs by remember(logical,generation){store.summaries().observe(logical,generation)}.collectAsState(initial=null)
 val versionsLoaded by remember(logical,generation){store.summaries().observeReadableVersions(logical,generation)}.collectAsState(initial=null)
 var message by remember(logical){mutableStateOf("")}
 var source by remember(logical){mutableStateOf<SummarySourceDialog?>(null)}
 var busy by remember(logical,generation){mutableStateOf(false)}
 var formatMenu by remember{mutableStateOf(false)};var full by remember{mutableStateOf(false)}
 val latest=remember(loadedJobs){loadedJobs.orEmpty().forOutput(PostMeetingSettings.MINUTES)}
 val budgetLimit=remember(latest){
  latest?.takeIf{it.state=="WAITING_BUDGET"}?.let{job->
   runCatching{SummaryRequestBudget.suggestedLimit(job.error,JSONObject(job.plan))}.getOrNull()
  }
 }
 val shown=remember(versionsLoaded){versionsLoaded.orEmpty().forOutput(PostMeetingSettings.MINUTES)}
 val historyGrant=rememberSummaryHistoryGrant(generation)
 val activity=summaryActivityMessage(latest?.state,latest?.error)
 val attention=summaryReviewMessage(latest?.state,latest?.error,latest?.policy,historyGrant,approvedOnClick=budgetLimit)?:
  (latest?:shown)?.takeIf{it.state!="RESTORED_HISTORY"}?.let{summaryPlanHistoryMessage(it.plan,it.policy,historyGrant)}
 var displayed by remember(logical,shown,revision,sourceVersion){mutableStateOf<DisplayedSummary?>(null)}
 var readFailed by remember(logical,shown,revision,sourceVersion){mutableStateOf(false)}
 var backgroundValid by remember(logical,shown,personContextVersion){mutableStateOf(false)}
 val valid=displayed?.sourceValid==true&&backgroundValid
 LaunchedEffect(logical,shown,revision,sourceVersion){
  val job=shown?.takeIf{it.logicalId==logical}?:return@LaunchedEffect
  val requestId=job.finalRequestId?:return@LaunchedEffect
  val epoch=OperationGate.epoch.get()
  val result=withContext(Dispatchers.IO){runCatching{OperationGate.shared{
   val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
   val body=completedSummaryResult(store,job,logical,generation,allowHistoricalEvidence=true)?:error("RESULT_MISSING")
   DisplayedSummary(job,requestId,PostMeetingSelection.minutesBody(job,body),SummaryRepository.sourceCurrent(context,job),epoch)
  }}}
  ensureActive()
  if(epoch!=OperationGate.epoch.get()||OperationGate.busy)return@LaunchedEffect
  result.onSuccess{displayed=it}.onFailure{readFailed=true;message="总结来源或格式不可读取，未作为有效结果展示"}
 }
 LaunchedEffect(logical,shown,personContextVersion){
  val job=shown?.takeIf{it.logicalId==logical}?:return@LaunchedEffect
  val okay=withContext(Dispatchers.IO){runCatching{
   cn.anran.aiassistant.direct.domain.PersonContextRepository.current(context,JSONObject(job.policy))
  }.getOrDefault(false)}
  if(cn.anran.aiassistant.direct.domain.PersonContextRepository.changes.value==personContextVersion)backgroundValid=okay
 }
 val sections=remember(displayed,template){displayed?.let{template.present(it.body)}.orEmpty().filter{it.items.isNotEmpty()}}
 val assistantReplies=rememberAssistantReplies(displayed?.job?.logicalId,generation,displayed?.job)
 val hasContent=sections.isNotEmpty()||assistantReplies.isNotEmpty()
 SideEffect { onReady(loadedJobs!=null&&versionsLoaded!=null&&(shown==null||displayed!=null||readFailed)) }
 Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
  Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically){
   Box(Modifier.weight(1f,fill=false)){
    TextButton(onClick={formatMenu=true}){Text(template.title+" ▾")}
    DropdownMenu(expanded=formatMenu,onDismissRequest={formatMenu=false}){
     MinutesTemplate.entries.forEach{option->DropdownMenuItem(text={Text(option.title)},onClick={formatMenu=false;onTemplate(option)})}
    }
   }
   TextButton(enabled=hasContent,onClick={full=true}){Text("阅读全文")}
  }
  WorkspaceActions(ConversationView.MINUTES,onInfo,hasContent){
   displayed?.let{onExport(ConversationExportSelection.Minutes(ExportMinutesVersion(it.job.id,it.requestId),template))}
  }
 }
 HorizontalDivider()
 if(latest!=null && latest.state in setOf("UNKNOWN","QUEUED","RUNNING","NEEDS_REVIEW","WAITING_BUDGET","WAITING_ACTIVE")){
  val maps=remember(latest.plan){runCatching{
   val ids=JSONObject(latest.plan).getJSONArray("maps")
   require(ids.length() in 2..512)
   (0 until ids.length()).map(ids::getString).also{require(it.distinct().size==it.size)}
  }.getOrNull()}
  if(maps!=null)key(logical,generation,maps){
   val completed by remember{store.summaries().observeCompletedMaps(logical,generation,maps)}.collectAsState(initial=null)
   completed?.let{count->Text(if(count<maps.size)"已保存 $count / ${maps.size} 批" else "已保存全部 ${maps.size} 批 · 整场纪要尚未完成",style=MaterialTheme.typography.labelMedium)}
   if(completed==maps.size && shown?.id!=latest.id)key(latest.id,sourceVersion,revision,personContextVersion,historyGrant){
    SavedMinutesReader(latest)
   }
  }
 }
 activity?.let{status->
  Text(status,modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite},style=MaterialTheme.typography.labelLarge)
  if(latest?.state=="RUNNING"&&!LocalReducedMotion.current)LinearProgressIndicator(Modifier.fillMaxWidth())
 }
 attention?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
 if(message.isNotBlank())Text(message)
 PartialAnalysisNotice(shown)
 displayed?.let{summary->
  val current=valid&&summary.job.configRevision==revision
  Text(if(current)"已整理 · 可回看原话" else "原话或配置已更新，本版纪要待复核",
   modifier=confirmedMotion(summary.requestId.takeIf{current},300),style=MaterialTheme.typography.labelMedium,
   color=if(current)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
  MinutesSections(sections){item->source=SummarySourceDialog(summary,item)}
  assistantReplies.values.forEach{MeetingAnswerCard(it,showQuestion=true)}
  if(!hasContent)Text("当前格式没有纪要内容。")
 }
 if(displayed==null&&attention==null&&activity==null)Text(when{
  readFailed->"无法读取纪要。"
  versionsLoaded==null||loadedJobs==null||shown!=null->"正在读取纪要。"
  else->"生成后可在这里查看纪要。"
 })
 if(loadedJobs!=null&&(latest?.state !in setOf("QUEUED","RUNNING","WAITING_ACTIVE")||SummarySubmission.canSkipWaitingHistory(latest?.state,latest?.error))&&
  (latest?.state!="WAITING_BUDGET"||budgetLimit!=null||SummaryRequestBudget.needsLegacyRecheck(latest.error))){
  Text("优先复用已核对结果。需要云端分析时可能产生费用。",style=MaterialTheme.typography.bodySmall)
  Button(enabled=!busy,onClick={
    busy=true
    message=""
    scope.launch{
     try{message=withContext(Dispatchers.IO){LogicalSummaries.regenerate(context,logical,generation,latest)}
      .takeUnless{it==LogicalSummaries.SCHEDULED_MESSAGE}.orEmpty()}
     catch(cancelled:CancellationException){throw cancelled}
     catch(blocked:SummaryRetryUnavailable){message=summaryRetryMessage(blocked.reason)}
     catch(_:Exception){message="暂时无法重新生成，请稍后再试。"}
     finally{busy=false}
    }
   }){Text(if(latest==null)"生成纪要" else "重新生成")}
 }
 if(full)displayed?.let{summary->AlertDialog(onDismissRequest={full=false},title={Text(template.title)},text={
  Column(Modifier.heightIn(max=520.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
   MinutesSections(sections){item->full=false;source=SummarySourceDialog(summary,item)}
   assistantReplies.values.forEach{MeetingAnswerCard(it,showQuestion=true)}
  }
 },confirmButton={TextButton(onClick={full=false}){Text("关闭")}})}
 source?.let{dialog->AlertDialog(onDismissRequest={source=null},title={Text("原文依据")},text={Column(Modifier.heightIn(max=400.dp).verticalScroll(rememberScrollState())){
  val summary=dialog.summary
  Text(dialog.item.text);if(!valid||displayed!==summary)Text("这是待更新版本的历史引用，请核对当前原话")
  dialog.item.citations.forEach{cite->Text(cite.quote);Text("修订 ${cite.revision}");TextButton(onClick={source=null;onSource(DisplayedSummaryReference(summary.job.logicalId,summary.job.generation,summary.epoch,summary.job.id,summary.requestId,dialog.item.id,cite))}){Text("定位原话与原音")}}
 }},confirmButton={TextButton(onClick={source=null}){Text("关闭")}})}
}

@Composable private fun SavedMinutesReader(job:LogicalSummaryJob){
 val context=LocalContext.current
 var open by remember{mutableStateOf(false)}
 TextButton(onClick={open=true}){Text("阅读分段纪要")}
 if(!open)return
 var batches by remember{mutableStateOf<List<List<MinutesSection>>?>(null)}
 var failed by remember{mutableStateOf(false)}
 LaunchedEffect(job.id){
  val epoch=OperationGate.epoch.get()
  val result=withContext(Dispatchers.IO){runCatching{OperationGate.shared{
   val store=LocalStore.get(context)
   store.runInTransaction<List<List<MinutesSection>>>{
    check(SummaryRepository.currentForDispatch(context,job))
    savedMinutesBatches(job,store.summaries()::request){cite->
     store.speech().row(cite.source.substringBefore("#part:"))?.takeIf{matchesSummaryCitation(cite,it)}?.displayText
    }.map{MinutesTemplate.RECORD.present(it).filter{section->section.items.isNotEmpty()&&(section.field!="tasks"||PostMeetingSelection.visible(job,PostMeetingSettings.TASKS))}}
   }
  }}}
  ensureActive()
  if(epoch==OperationGate.epoch.get()&&!OperationGate.busy)result.onSuccess{batches=it}.onFailure{failed=true}
  else failed=true
 }
 AlertDialog(onDismissRequest={open=false},title={Text("分段纪要")},text={
  val rows=batches
  when{
   failed->Text("原话或资料已更新，暂时无法读取这些分批。")
   rows==null->Text("正在读取本机保存的纪要…")
   else->LazyColumn(Modifier.heightIn(max=520.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
    items(rows.size){i->Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
     Text("第 ${i+1} 批，共 ${rows.size} 批",style=MaterialTheme.typography.titleMedium)
     if(rows[i].isEmpty())Text("这一段没有提取到要点。")
     for(section in rows[i]){
      Text(when(section.field){"summary"->"本段摘要";"tasks"->"本段提到的待办";else->section.label},
       style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
      section.items.forEach{Text(it.text,style=MaterialTheme.typography.bodyMedium)}
     }
     HorizontalDivider()
    }}
   }
  }
 },confirmButton={TextButton(onClick={open=false}){Text("关闭")}})
}

@Composable private fun MinutesSections(sections:List<MinutesSection>,onSource:(MinutesItem)->Unit){
 for(section in sections){
  Column(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(7.dp)){
   Text(section.label,modifier=Modifier.semantics{heading()},style=ReadingTitleTypography)
   section.items.forEach{item->
    Text(item.text,style=MaterialTheme.typography.bodyLarge)
    TextButton(onClick={onSource(item)}){Text("查看原话")}
   }
  }
  HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
 }
}
