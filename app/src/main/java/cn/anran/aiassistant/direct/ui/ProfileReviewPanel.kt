package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.*
import org.json.JSONObject

private val profileStates=linkedMapOf("PENDING" to "待审核","ARCHIVED" to "已归档","STALE" to "依据变化","RESTORED_REVIEW" to "恢复待核对","ACCEPTED" to "已接受","REJECTED" to "已处理","ALL" to "全部")
internal fun profileFailure(error:Throwable?):String=when(error?.message){
 "PROFILE_SOURCE_CHANGED"->"原话或分析依据已变化，未保存。请刷新后核对新的候选。"
 "PROFILE_CONFLICT_REQUIRES_CONFIRMATION"->"出现了新的不同资料，未覆盖旧值。请重新打开审核并查看冲突。"
 "PROFILE_FACTS_CHANGED"->"资料已被另一项操作更新，请重新打开核对。"
 "PROFILE_EXISTING_FACT_REQUIRES_REVIEW"->"这条候选已有确认事实。请到对应人物详情核实现有事实，避免重复保存。"
 "PROFILE_FIELD_CONFLICT_REQUIRES_CHOICE"->"档案中已有不同值。请重新打开审核，明确选择保留旧值或采用新值。"
 "PROFILE_SPACE_CHANGED"->"数据空间已变化，请返回后重新进入。"
 "PROFILE_EVIDENCE_ALREADY_SEEN"->"这份证据以前已经记录，没有重开或重置归档时间。"
 "PROFILE_STORAGE_LOW"->"手机可用空间不足。原分析结果保留，请释放空间后刷新，不必重新调用模型。"
 "PROFILE_RELATION_CHANGED"->"人物或现有关系已变化。请关闭审核窗口，重新打开并核对两位人物和关系后再保存。"
 "PROFILE_RELATION_ALREADY_REVIEWED"->"这条关系已有审核记录。可在人物详情中查看依据和编辑现有关系。"
 else->"未能完成操作。请刷新并核对资料版本、原话和人物归属后重试。"
}

@Composable fun ProfileReviewPanel(people:List<Person>,scroll:ScrollState,initialFocus:String?=null,backRequest:Int=0,personScope:Person?=null,onEvidence:(String,String,String)->Unit={_,_,_->},onClose:()->Unit){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val scope=rememberCoroutineScope();val gen=remember{context.getSharedPreferences("settings",0).getLong("generation",0)}
 var filter by rememberSaveable{mutableStateOf("PENDING")};var limit by rememberSaveable{mutableIntStateOf(30)}
 val personScopeId=personScope?.id
 val stream=remember(gen,filter,limit,personScopeId){store.profiles().observe(gen,filter,limit,personScopeId)}
 val loadedRows by key(stream){stream.collectAsState(initial=null)}
 val rows=loadedRows.orEmpty()
 val status by ProfileRepository.status.collectAsState();var busy by remember{mutableStateOf(false)};var notice by remember{mutableStateOf<String?>(null)}
 var selected by remember{mutableStateOf<ProfileCandidateRecord?>(null)};var source by remember{mutableStateOf<ProfileCandidateRecord?>(null)};var deny by remember{mutableStateOf<ProfileCandidateRecord?>(null)};var reopen by remember{mutableStateOf<ProfileCandidateRecord?>(null)}
 var relation by remember{mutableStateOf<ProfileCandidateRecord?>(null)}
 var focused by remember{mutableStateOf<ProfileReviewInbox?>(null)}
 var handledBack by remember{mutableIntStateOf(backRequest)}
 fun perform(success:String,done:()->Unit={},block:()->Unit){if(busy)return;busy=true;scope.launch{try{val result=withContext(Dispatchers.IO){runCatching{block()}};focused?.candidate?.id?.let{id->focused=withContext(Dispatchers.IO){store.profiles().inbox(id,gen,personScopeId)}};if(result.isSuccess){done();notice=success}else notice=profileFailure(result.exceptionOrNull())}finally{busy=false}}}
 fun refresh(){perform("候选来源已刷新；未额外调用模型。",block={ProfileRepository.sync(context)})}
 LaunchedEffect(initialFocus,personScopeId){busy=true;try{val result=withContext(Dispatchers.IO){runCatching{ProfileRepository.sync(context)}};focused=initialFocus?.let{id->withContext(Dispatchers.IO){store.profiles().inbox(id,gen,personScopeId)}};if(result.isFailure)notice=profileFailure(result.exceptionOrNull())}finally{busy=false}}
 BackHandler{if(!busy)onClose()}
 LaunchedEffect(backRequest){
  if(backRequest!=handledBack){handledBack=backRequest;if(!busy)onClose()}
 }
 Column(Modifier.fillMaxSize().then(if(loadedRows!=null)Modifier.verticalScroll(scroll).padding(bottom=12.dp) else Modifier),
  verticalArrangement=Arrangement.spacedBy(8.dp)){
 SettingsSection(personScope?.let{"${it.name} · 审核状态"}?:"审核状态",inset=true,action={
  IconButton(enabled=!busy,onClick=::refresh){Icon(Icons.Outlined.Refresh,"刷新人物候选和依据")}
 }){
  ActionRow{profileStates.forEach{(value,label)->FilterChip(selected=filter==value,enabled=!busy,onClick={filter=value;limit=30},label={Text(label)},modifier=Modifier.heightIn(min=48.dp))}}
  if(busy||loadedRows==null)LinearProgressIndicator(Modifier.fillMaxWidth())
  Text(status,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 }
 if(loadedRows!=null&&rows.isEmpty()&&focused==null&&!busy)SettingsSection("候选记录",inset=true){
  val empty=when{
   filter!="PENDING"->"此分类暂无记录。"
   personScope!=null->"暂无已关联此人的待审核资料。尚未归属的候选可从人物列表审核。"
   else->"暂无待审核候选。已有分析结果会在本机整理到这里。"
  }
  Text(empty,style=MaterialTheme.typography.bodyMedium)
 }
 val display=focused?.takeIf{focus->rows.none{it.candidate.id==focus.candidate.id}}?.let{listOf(it)+rows}?:rows
 display.forEach{entry->key(entry.candidate.id){val row=entry.candidate;val ticket=remember(row.snapshot){runCatching{ProfileRecordPolicy.ticket(row)}.getOrNull()}
  if(ticket==null)Text("这条历史记录需要核对，请保留数据。",color=MaterialTheme.colorScheme.error)
  else SettingsSection("${profileStates[row.state]?:row.state} · ${row.subjectId?.let{id->people.firstOrNull{it.id==id}?.name}?:"尚未认领人物"}",inset=true){
   Text(ticket.proposal.text,maxLines=3,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleSmall)
   Text(ticket.proposal.evidence.first().quote,maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
   entry.relationAction?.let{action->Text(if(action=="RETAINED_CONFLICT")"关系差异已记录"else "关系已核实",style=MaterialTheme.typography.labelMedium)}
   ActionRow{
    FilledTonalButton(enabled=!busy,onClick={source=row}){Text("查看原话与记录")}
    if(entry.relationAction==null){
     if(row.state=="PENDING"){
      TextButton(enabled=!busy,onClick={selected=row}){Text("核实人物事实")}
      TextButton(enabled=!busy,onClick={relation=row}){Text("核实人物关系")}
     }
     if(row.state in setOf("PENDING","ARCHIVED","STALE","RESTORED_REVIEW"))TextButton(enabled=!busy,onClick={deny=row}){Text("拒绝")}
     if(row.state in setOf("RESTORED_REVIEW","STALE"))TextButton(enabled=!busy,onClick={reopen=row}){Text("重新核对原依据")}
    }
   }
   if(row.state in setOf("ARCHIVED","STALE"))Text("有新证据时，可从新的同文候选中选择“补充已有候选”，核实人物后重开。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
  }
 }}
 if(rows.size>=limit)TextButton(enabled=!busy,onClick={limit=Math.addExact(limit,30)}){Text("加载更多")}
 }
 selected?.let{row->ProfileAcceptDialog(row,people,busy,onDismiss={if(!busy)selected=null},onAccept={person,field,value,checks,ack,choice->
  val retained=ProfileAdoptionPolicy.conflict(person,field,value)&&choice==ProfileAdoptionChoice.KEEP_EXISTING
  val changed=field!="other_fact"&&!retained&&ProfileAdoptionPolicy.value(person,field)!=value.trim()
  val text=if(changed)"已接受并更新本机档案。旧值和来源保留；原云背景已失效，发送新资料前请重新审核。"else if(retained)"已保留档案旧值，新资料另存为差异待核实。"else "已保存确认事实；档案无需变更。"
  perform(text,done={selected=null}){ProfileRepository.accept(context,row.id,row.revision,person.id,person.revision,field,value,checks,ack,choice,gen)}
 },onAttach={target,person,verified->perform("新证据已保留并补充到已有候选，旧审核历史保持。",done={selected=null}){ProfileRepository.attach(context,row.id,row.revision,target.id,target.revision,person.id,person.revision,verified,gen)}},onEvidence={recording,id->onEvidence(recording,id,"review:"+row.id)})}
 relation?.let{row->ProfileRelationReviewDialog(row,people,gen,busy,onDismiss={if(!busy)relation=null},onEvidence={recording,id->onEvidence(recording,id,"review:"+row.id)},onAccept={self,other,otherToSelf,selfToOther,checks,decision,options->
  val message=when(decision){
   RelationReviewDecision.ADD->"已保存双向关系及原话依据。"
   RelationReviewDecision.LINK->"已把原话依据关联到现有关系。"
   RelationReviewDecision.KEEP->"已记录待核实的差异，现有关系已保留。"
  }
  perform(message,done={relation=null}){
   ProfileRepository.acceptRelation(context,row.id,row.revision,self,other,otherToSelf,selfToOther,checks,decision,options,gen)
  }
 })}
 source?.let{row->ProfileEvidenceDialog(row,onDismiss={source=null},onEvidence={recording,id->onEvidence(recording,id,"review:"+row.id)},people=people)}
 deny?.let{row->AlertDialog(onDismissRequest={if(!busy)deny=null},title={Text("拒绝这条资料候选？")},text={DialogText("此候选不会写入人物事实，拒绝记录保留。重复的模型结果不会重新打开它。")},confirmButton={TextButton(enabled=!busy,onClick={perform("已记录拒绝。",done={deny=null}){ProfileRepository.reject(context,row.id,row.revision,gen)}}){Text("确认拒绝")}},dismissButton={TextButton(enabled=!busy,onClick={deny=null}){Text("取消")}})}
 reopen?.let{row->var checked by remember(row.id){mutableStateOf(false)};AlertDialog(onDismissRequest={if(!busy)reopen=null},title={Text("重新核对候选依据")},text={FormBody{Text("原有云授权不会恢复。请查看原话后确认仍可用于本机审核；下一步仍需逐条接受。不会重新调用模型。");ProfileRecordPolicy.ticket(row).proposal.evidence.forEach{Text(it.quote)};CheckOption("我已核对原话与归属，可重新进入待审核",checked=checked,onCheckedChange={checked=it})}},confirmButton={TextButton(enabled=checked&&!busy,onClick={perform("已重新开放本机审核，尚未接受事实或开启云处理。",done={reopen=null}){ProfileRepository.reopenHistory(context,row.id,row.revision,checked,gen)}}){Text("重新审核")}},dismissButton={TextButton(enabled=!busy,onClick={reopen=null}){Text("取消")}})}
 notice?.let{text->AlertDialog(onDismissRequest={notice=null},title={Text("处理结果")},text={DialogText(text)},confirmButton={TextButton(onClick={notice=null}){Text("知道了")}})}
}

@Composable private fun ProfileAcceptDialog(row:ProfileCandidateRecord,people:List<Person>,busy:Boolean,onDismiss:()->Unit,onAccept:(Person,String,String,ProfileReviewAttestation,Boolean,ProfileAdoptionChoice)->Unit,onAttach:(ProfileCandidateRecord,Person,Boolean)->Unit,onEvidence:(String,String)->Unit){
 val context=LocalContext.current;val ticket=remember(row.snapshot){ProfileRecordPolicy.ticket(row)}
 var personId by remember(row.id){mutableStateOf<String?>(null)};var personVersion by remember(row.id){mutableStateOf<Int?>(null)};var field by remember{mutableStateOf("other_fact")};var value by remember(row.id){mutableStateOf(ticket.proposal.text)}
 var subject by remember{mutableStateOf(false)};var factual by remember{mutableStateOf(false)};var privacy by remember{mutableStateOf(false)};var trait by remember{mutableStateOf(false)};var ack by remember{mutableStateOf(false)}
 var existing by remember{mutableStateOf(emptyList<ProfileFactRecord>())};var targets by remember{mutableStateOf(emptyList<ProfileCandidateRecord>())};var targetId by remember{mutableStateOf<String?>(null)};var attaching by remember{mutableStateOf(false)}
 var adoption by remember{mutableStateOf<ProfileAdoptionChoice?>(null)}
 val person=people.firstOrNull{it.id==personId&&it.revision==personVersion&&!it.deleted&&it.mergedInto==null}
 LaunchedEffect(personId,personVersion,field){subject=false;factual=false;privacy=false;trait=false;ack=false;adoption=null;existing=withContext(Dispatchers.IO){personId?.let{ProfileRepository.fieldFacts(context,it,field)}.orEmpty()}}
 LaunchedEffect(row.id){targets=withContext(Dispatchers.IO){ProfileRepository.attachTargets(context,ticket.proposal,row.id)}}
 val conflicts=existing.filter{it.evidenceState in setOf("VALID","CONFLICT")&&field!="other_fact"&&ProfileCandidatePolicy.normalized(it.value)!=ProfileCandidatePolicy.normalized(value)}
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text(if(attaching)"补充已有候选"else "核实人物事实")},text={FormBody{
  Text(ticket.proposal.text,style=MaterialTheme.typography.titleMedium)
  ticket.proposal.evidence.forEach{ref->Text("原话：${ref.quote}");TextButton(enabled=!busy,onClick={onEvidence(ref.recordingId,ref.sourceId.substringBefore("#part:"))}){Text("定位这段原话与原音")}}
  if(targets.isNotEmpty())TextButton(enabled=!busy,onClick={attaching=!attaching;targetId=null;subject=false}){Text(if(attaching)"返回核实并接受"else "作为已有候选的新证据")}
  PersonChoiceButton(people,person,!busy,"选择认领人物"){candidate->personId=candidate.id;personVersion=candidate.revision}
  if(person==null&&personId!=null)Text("人物资料已更新，请重新选择后核对。",color=MaterialTheme.colorScheme.error)
  if(attaching){
   Text("只补充同文候选的新证据，归档或依据变化的候选可重新开放；不撤销以前的接受或拒绝。",style=MaterialTheme.typography.bodySmall)
   targets.filter{it.subjectId==null||it.subjectId==personId}.forEach{target->RadioOption("${profileStates[target.state]} · ${target.subjectId?.let{id->people.firstOrNull{it.id==id}?.name}?:"待认领"} · ${target.id.take(8)}",selected=targetId==target.id,enabled=!busy,onClick={targetId=target.id;subject=false})}
   targets.firstOrNull{it.id==targetId}?.let{target->Text("已有候选的原依据",style=MaterialTheme.typography.titleSmall);ProfileRecordPolicy.ticket(target).proposal.evidence.forEach{ref->Text(ref.quote);TextButton(enabled=!busy,onClick={onEvidence(ref.recordingId,ref.sourceId.substringBefore("#part:"))}){Text("定位已有候选的原音")}}}
   CheckOption("我已核实，两份原话描述的是同一所选人物",checked=subject,enabled=!busy,onCheckedChange={subject=it})
  }else{
   CheckOption("我已核实，这条事实描述的是所选人物",checked=subject,enabled=!busy,onCheckedChange={subject=it})
   Text("保存位置",style=MaterialTheme.typography.titleSmall)
   ActionRow{ProfileRecordPolicy.fields.forEach{(key,label)->FilterChip(selected=field==key,enabled=!busy,onClick={field=key},label={Text(label)},modifier=Modifier.heightIn(min=48.dp))}}
   OutlinedTextField(value=value,onValueChange={value=it;factual=false;privacy=false;trait=false;ack=false;adoption=null},enabled=!busy,label={Text("人工核实后的字段值")},supportingText={Text("最多${ProfileAdoptionPolicy.limit(field)}字；公司等字段请填写名称。")},isError=value.isBlank()||value.trim().length>ProfileAdoptionPolicy.limit(field),minLines=2,modifier=Modifier.fillMaxWidth())
   person?.let{ProfileAdoptionControls(it,field,value,adoption,!busy,onChange={choice->adoption=choice})}
   if(conflicts.isNotEmpty()){Text("已有不同资料，将并列保留并标记冲突：",color=MaterialTheme.colorScheme.error);conflicts.forEach{Text(it.value)};CheckOption("我已看到差异，保留两项待进一步核实",checked=ack,enabled=!busy,onCheckedChange={ack=it})}
   CheckOption("这是一条有原话依据的明确事实",checked=factual,enabled=!busy,onCheckedChange={factual=it})
   CheckOption("不包含需要另行授权的敏感画像",checked=privacy,enabled=!busy,onCheckedChange={privacy=it})
   CheckOption("没有把单次行为定性为稳定人格特征",checked=trait,enabled=!busy,onCheckedChange={trait=it})
   Text("姓名、公司、职务和职业会按选择更新本机档案；变化后的云背景须重新审核。其他事实单独保存。",style=MaterialTheme.typography.bodySmall)
  }
 }},confirmButton={TextButton(enabled=!busy&&person!=null&&subject&&(if(attaching)targetId!=null else factual&&privacy&&trait&&value.isNotBlank()&&value.trim().length<=ProfileAdoptionPolicy.limit(field)&&(conflicts.isEmpty()||ack)&&(!ProfileAdoptionPolicy.conflict(person,field,value)||adoption!=null)),onClick={val target=person?:return@TextButton;if(attaching)targets.firstOrNull{it.id==targetId}?.let{onAttach(it,target,subject)}else onAccept(target,field,value,ProfileReviewAttestation(subject,factual,privacy,trait),ack,adoption?:ProfileAdoptionChoice.FILL_EMPTY)}){Text(if(busy)"正在保存"else if(attaching)"补充证据"else "接受并保存")}},dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}

@Composable internal fun ProfileAdoptionControls(person:Person,field:String,value:String,choice:ProfileAdoptionChoice?,enabled:Boolean,onChange:(ProfileAdoptionChoice)->Unit){
 if(field!="other_fact"){
  val current=ProfileAdoptionPolicy.value(person,field)
  if(ProfileAdoptionPolicy.conflict(person,field,value)){
   Text("档案当前值：$current",style=MaterialTheme.typography.labelLarge)
   RadioOption("保留档案旧值，新值另存为差异待核实",selected=choice==ProfileAdoptionChoice.KEEP_EXISTING,enabled=enabled,onClick={onChange(ProfileAdoptionChoice.KEEP_EXISTING)})
   RadioOption("采用新值更新档案，旧值留在审核历史中",selected=choice==ProfileAdoptionChoice.REPLACE_EXISTING,enabled=enabled,onClick={onChange(ProfileAdoptionChoice.REPLACE_EXISTING)})
  }else Text(if(current.isBlank())"此档案字段未填写，确认后填入新值。"else "档案值一致，无需更改。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 }
}

@Composable internal fun ProfileEvidenceDialog(row:ProfileCandidateRecord,onDismiss:()->Unit,onEvidence:((String,String)->Unit)?=null,people:List<Person> = emptyList()){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};var limit by remember(row.id){mutableIntStateOf(20)};val stream=remember(row.id,limit){store.profiles().history(row.id,limit)};val history by stream.collectAsState(initial=emptyList())
 var provenance by remember(row.runId,row.originKind){mutableStateOf<AnalysisProvenance?>(null)}
 var showDetails by rememberSaveable(row.id){mutableStateOf(false)}
 LaunchedEffect(row.runId,row.originKind){
  if(row.originKind=="REALTIME"){
   provenance=withContext(Dispatchers.IO){
    store.analysis().find(AnalysisProvenance.originalRunId(row.runId))?.let{AnalysisProvenance.read(it.policy)}
   }
  }
 }
 AlertDialog(onDismissRequest=onDismiss,title={Text("原话与审核历史")},text={FormBody{
  val ticket=ProfileRecordPolicy.ticket(row);Text(ticket.proposal.text,style=MaterialTheme.typography.titleMedium)
  ticket.proposal.evidence.forEachIndexed{index,ref->
   if(index>0)HorizontalDivider()
   Text(ref.quote)
   if(onEvidence!=null)TextButton(onClick={onEvidence(ref.recordingId,ref.sourceId.substringBefore("#part:"))}){Text("定位原话与原音")}
  }
  Text("审核记录",style=MaterialTheme.typography.titleSmall)
  val actors=mapOf("MODEL_PROPOSAL" to "模型提出","HUMAN_ACCEPT" to "人工接受","HUMAN_REJECT" to "人工拒绝","ARCHIVE_30_DAYS" to "满30天归档","SOURCE_CHANGED" to "依据变化","CONFLICT_DETECTED" to "保留不同资料","HUMAN_ATTACH_EVIDENCE" to "人工补充/归并证据","HUMAN_REOPEN_HISTORY" to "人工重开历史审核","HUMAN_REMOVE_FACT" to "人工移除事实","HUMAN_EDIT_FACT" to "人工修订事实","HUMAN_RESOLVE_CONFLICT" to "人工核实当前事实","RESTORED_HISTORY" to "恢复的历史记录")
  history.forEach{log->HorizontalDivider();Text(actors[log.actor]?:"历史操作",style=MaterialTheme.typography.labelLarge);Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(log.createdAt)),style=MaterialTheme.typography.bodySmall)
   log.beforeSnapshot?.let{raw->runCatching{ProfileCandidateCodec.decode(raw)}.getOrNull()?.proposal?.evidence?.forEach{Text("此前原话：${it.quote}",style=MaterialTheme.typography.bodySmall)}}
   runCatching{JSONObject(log.provenance)}.getOrNull()?.let{proof->for(key in listOf("fact_before","fact_after"))proof.optJSONObject(key)?.let{fact->
    if(fact.optString("fieldKey")==ProfileRecordPolicy.RELATION_FIELD){
     runCatching{PersonRelationReviewPolicy.relation(fact.getString("value"))}.getOrNull()?.let{relation->
      val nameA=people.firstOrNull{it.id==relation.personA}?.name?:"一方"
      val nameB=people.firstOrNull{it.id==relation.personB}?.name?:"另一方"
      RelationDirections(nameA,nameB,relation.bToA,relation.aToB)
     }
    }else Text((if(key=="fact_before")"原值："else "记录值：")+fact.optString("value"),style=MaterialTheme.typography.bodySmall)
   }
    proof.optJSONObject("profile_change")?.let{change->val field=change.optString("field");Text("档案${ProfileRecordPolicy.fields[field]?:field}：${change.getJSONObject("before").optString(field)} → ${change.getJSONObject("after").optString(field)}",style=MaterialTheme.typography.bodySmall)}
   }
  }
  if(history.size>=limit)TextButton(onClick={limit=Math.addExact(limit,20)}){Text("更多审核记录")}
  HorizontalDivider()
  TextButton(onClick={showDetails=!showDetails}){Text(if(showDetails)"收起技术详情"else "技术详情")}
  if(showDetails){
   Text("请求模型 ${provenance?.requestedModel?:row.modelRef?:"当时未记录"} · ${if(row.originKind=="LOGICAL")"会后总结"else "实时/分片分析"}",style=MaterialTheme.typography.bodySmall)
   ticket.proposal.evidence.forEach{ref->
    Text("录音 ${ref.recordingId}\n来源 ${ref.sourceId} / 修订 ${ref.revision}",style=MaterialTheme.typography.bodySmall)
   }
   provenance?.let{
    Text("系统提示词 SHA-256\n${it.promptSha256}\n输出结构 SHA-256\n${it.schemaSha256}",style=MaterialTheme.typography.bodySmall)
   }
  }
 }},confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
}
