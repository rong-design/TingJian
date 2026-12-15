package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.*

@Composable fun ProfileFactsPanel(person:Person,onEvidence:(String,String,String)->Unit={_,_,_->},onLoaded:()->Unit){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val scope=rememberCoroutineScope();val gen=remember{context.getSharedPreferences("settings",0).getLong("generation",0)}
 var limit by rememberSaveable(person.id,gen){mutableIntStateOf(20)}
 val stream=remember(person.id,limit){store.profiles().facts(person.id,limit)}
 val loadedFacts by stream.collectAsState(initial=null)
 val facts=loadedFacts.orEmpty()
 LaunchedEffect(loadedFacts!=null){if(loadedFacts!=null)onLoaded()}
 var busy by remember{mutableStateOf(false)};var notice by remember{mutableStateOf<String?>(null)};var source by remember{mutableStateOf<ProfileCandidateRecord?>(null)}
 var remove by remember{mutableStateOf<ProfileFactRecord?>(null)};var edit by remember{mutableStateOf<ProfileFactRecord?>(null)};var resolve by remember{mutableStateOf<Pair<ProfileFactRecord,List<ProfileFactRecord>>?>(null)}
 fun perform(success:String,done:()->Unit={},block:()->Unit){if(busy)return;busy=true;scope.launch{try{val result=withContext(Dispatchers.IO){runCatching{block()}};if(result.isSuccess){done();notice=success}else notice=profileFailure(result.exceptionOrNull())}finally{busy=false}}}
 if(loadedFacts==null)Text("正在读取确认事实",style=MaterialTheme.typography.bodyMedium)
 else if(facts.isEmpty())Text("暂无人工确认事实。",style=MaterialTheme.typography.bodyMedium)
 if(facts.isNotEmpty()){
  HorizontalDivider()
  Text("人工确认事实",style=MaterialTheme.typography.titleSmall)
  Text("原话与审核历史独立保留；档案变化后须重新审核云背景。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
  facts.forEachIndexed{index,fact->
  if(index>0)HorizontalDivider()
  Column(Modifier.fillMaxWidth().padding(vertical=6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
   Text(ProfileRecordPolicy.fields[fact.fieldKey]?:"事实",style=MaterialTheme.typography.labelLarge)
   Text(fact.value)
   val label=when(fact.evidenceState){"VALID"->"已人工确认";"CONFLICT"->"存在不同资料，待核实";"RESTORED_REVIEW"->"恢复的历史，需重新核对";"SOURCE_DELETED"->"已保留的人物资料";else->"原依据已变化，需重新核对"}
   Text(label,style=MaterialTheme.typography.bodySmall,color=if(fact.evidenceState=="CONFLICT")MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
   ActionRow{
    TextButton(enabled=!busy,onClick={if(fact.evidenceState=="SOURCE_DELETED")notice="原会话已删除" else scope.launch{source=withContext(Dispatchers.IO){store.profiles().find(fact.candidateId)}}}){Text("原话与审核记录")}
    if(fact.evidenceState!="SOURCE_DELETED")TextButton(enabled=!busy,onClick={edit=fact}){Text("修订")}
    if(fact.evidenceState !in setOf("VALID","SOURCE_DELETED"))TextButton(enabled=!busy,onClick={scope.launch{val all=withContext(Dispatchers.IO){ProfileRepository.fieldFacts(context,person.id,fact.fieldKey)};resolve=fact to all}}){Text("核实当前事实")}
    TextButton(enabled=!busy,onClick={remove=fact}){Text("移除")}
   }
  }}
  if(facts.size>=limit)TextButton(onClick={limit=Math.addExact(limit,20)}){Text("更多确认事实")}
 }
 if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
 source?.let{ProfileEvidenceDialog(it,onDismiss={source=null},onEvidence={recording,id->onEvidence(recording,id,"person:"+person.id)})}
 remove?.let{fact->AlertDialog(onDismissRequest={if(!busy)remove=null},title={Text("移除这条确认事实？")},text={DialogText("这条内容将从当前事实区移除，原话和审核历史保留。档案字段与其他事实不改变。")},confirmButton={TextButton(enabled=!busy,onClick={perform("已移除当前事实，审核历史保留。",done={remove=null}){ProfileRepository.removeFact(context,fact.id,fact.revision,gen)}}){Text("确认移除")}},dismissButton={TextButton(enabled=!busy,onClick={remove=null}){Text("取消")}})}
 edit?.let{fact->val personVersion=remember(fact.id){person.revision};var value by remember(fact.id){mutableStateOf(fact.value)};var verified by remember{mutableStateOf(false)};var ack by remember{mutableStateOf(false)};var others by remember{mutableStateOf(emptyList<ProfileFactRecord>())};var adoption by remember{mutableStateOf<ProfileAdoptionChoice?>(null)}
  LaunchedEffect(fact.id){others=withContext(Dispatchers.IO){ProfileRepository.fieldFacts(context,person.id,fact.fieldKey)}}
  val conflicts=others.filter{it.id!=fact.id&&it.evidenceState in setOf("VALID","CONFLICT")&&fact.fieldKey!="other_fact"&&ProfileCandidatePolicy.normalized(it.value)!=ProfileCandidatePolicy.normalized(value)}
  AlertDialog(onDismissRequest={if(!busy)edit=null},title={Text("人工修订事实")},text={FormBody{
   Text("原值：${fact.value}")
   OutlinedTextField(value=value,onValueChange={value=it;verified=false;ack=false;adoption=null},enabled=!busy,label={Text("核实后的值")},supportingText={Text("最多${ProfileAdoptionPolicy.limit(fact.fieldKey)}字。")},isError=value.isBlank()||value.trim().length>ProfileAdoptionPolicy.limit(fact.fieldKey),modifier=Modifier.fillMaxWidth())
   ProfileAdoptionControls(person,fact.fieldKey,value,adoption,!busy,onChange={adoption=it})
   if(person.revision!=personVersion)Text("人物资料已更新，请关闭后重新审核。",color=MaterialTheme.colorScheme.error)
   Text("本次变更记录为人工修订，保留此前原话和旧值；档案字段按所选方式处理，变化后的云背景须重新审核。",style=MaterialTheme.typography.bodySmall)
   CheckOption("我已核实对象与事实；不含未经授权的敏感画像或稳定人格判断",checked=verified,enabled=!busy,onCheckedChange={verified=it})
   if(conflicts.isNotEmpty()){Text("已有不同资料，将并列保留：");conflicts.forEach{Text(it.value)};CheckOption("我已看到差异，保留为冲突待核实",checked=ack,enabled=!busy,onCheckedChange={ack=it})}
  }},confirmButton={TextButton(enabled=!busy&&verified&&person.revision==personVersion&&value.isNotBlank()&&value.trim().length<=ProfileAdoptionPolicy.limit(fact.fieldKey)&&(conflicts.isEmpty()||ack)&&(!ProfileAdoptionPolicy.conflict(person,fact.fieldKey,value)||adoption!=null),onClick={perform("人工修订已保存，旧值和来源保留。档案如有变化，请重新审核云背景。",done={edit=null}){ProfileRepository.editFact(context,fact.id,fact.revision,personVersion,value,ProfileReviewAttestation(verified,verified,verified,verified),ack,adoption?:ProfileAdoptionChoice.FILL_EMPTY,gen)}}){Text("保存修订")}},dismissButton={TextButton(enabled=!busy,onClick={edit=null}){Text("取消")}})
 }
 resolve?.let{(fact,all)->val personVersion=remember(fact.id){person.revision};var verified by remember(fact.id){mutableStateOf(false)};var evidence by remember(fact.id){mutableStateOf("")};var adoption by remember(fact.id){mutableStateOf<ProfileAdoptionChoice?>(null)}
  LaunchedEffect(fact.id){evidence=withContext(Dispatchers.IO){store.profiles().find(fact.candidateId)?.let{ProfileRecordPolicy.ticket(it).proposal.evidence.joinToString("\n"){ref->ref.quote}}?:"原依据不可用"}}
  AlertDialog(onDismissRequest={if(!busy)resolve=null},title={Text("核实当前事实")},text={FormBody{
   Text("选择：${fact.value}",style=MaterialTheme.typography.titleMedium);Text("原话：$evidence")
   if(fact.evidenceState=="RESTORED_REVIEW")Text("恢复的历史仅在本机重新核实，不会恢复原有云授权。",style=MaterialTheme.typography.bodySmall)
   ProfileAdoptionControls(person,fact.fieldKey,fact.value,adoption,!busy,onChange={adoption=it})
   if(person.revision!=personVersion)Text("人物资料已更新，请关闭后重新审核。",color=MaterialTheme.colorScheme.error)
   if(fact.fieldKey!="other_fact"){Text("同字段的其他资料：");all.filter{it.id!=fact.id}.forEach{Text(it.value)};Text(if(adoption==ProfileAdoptionChoice.KEEP_EXISTING)"保留档案旧值时，差异仍标记为冲突，不自动裁定。"else "确认后选择项设为当前有效，其他不同资料保留为待复核，不删除旧值或原话。",style=MaterialTheme.typography.bodySmall)}
   CheckOption("我已核对原话与人物，确认此条为当前事实",checked=verified,enabled=!busy,onCheckedChange={verified=it})
  }},confirmButton={TextButton(enabled=!busy&&verified&&person.revision==personVersion&&(!ProfileAdoptionPolicy.conflict(person,fact.fieldKey,fact.value)||adoption!=null),onClick={perform("核实结果已记录，档案按所选方式处理。字段变化后请重新审核云背景。",done={resolve=null}){ProfileRepository.resolve(context,fact.id,fact.revision,personVersion,all.associate{it.id to it.revision},adoption?:ProfileAdoptionChoice.FILL_EMPTY,gen)}}){Text("确认此条")}},dismissButton={TextButton(enabled=!busy,onClick={resolve=null}){Text("取消")}})
 }
 notice?.let{text->AlertDialog(onDismissRequest={notice=null},title={Text("处理结果")},text={DialogText(text)},confirmButton={TextButton(onClick={notice=null}){Text("知道了")}})}
}
