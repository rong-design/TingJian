package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonRelationMerge
import cn.anran.aiassistant.direct.data.ProfileCandidateRecord
import cn.anran.aiassistant.direct.domain.PersonRelationPolicy
import cn.anran.aiassistant.direct.domain.PersonRelationRepository
import cn.anran.aiassistant.direct.domain.PersonRelationReviewPolicy
import cn.anran.aiassistant.direct.domain.PersonRelationView
import cn.anran.aiassistant.direct.domain.PersonRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class RelationMergeSelection(val person:Person,val target:PersonRelationView,val sources:List<PersonRelationView>)

@Composable internal fun PersonRelationPanel(
 person:Person,people:List<Person>,generation:Long,pageBusy:Boolean,onPerson:(String)->Unit,onEvidence:(String,String,String)->Unit,onLoaded:()->Unit,
){
 val context=LocalContext.current
 val coroutine=rememberCoroutineScope()
 val stream=remember{LocalStore.get(context).personRelations().observe()}
 val rows by stream.collectAsState(initial=null)
 val targets by remember{LocalStore.get(context).personRelationMerges().targets()}.collectAsState(initial=emptyList())
 val relations=remember(person.id,people,rows){PersonRelationPolicy.display(person.id,people,rows.orEmpty())}
 val byOther=remember(relations){relations.groupBy{it.other.id}}
 val choices=remember(person.id,people){PersonRepository.sort(people.filter{!it.deleted&&it.mergedInto==null&&it.id!=person.id})}
 var showEditor by remember{mutableStateOf(false)}
 var editing by remember{mutableStateOf<PersonRelationView?>(null)}
 var removing by remember{mutableStateOf<PersonRelationView?>(null)}
 var merging by remember{mutableStateOf<RelationMergeSelection?>(null)}
 var undoing by remember{mutableStateOf<PersonRelationMerge?>(null)}
 var busy by remember{mutableStateOf(false)}
 var message by remember{mutableStateOf("")}
 var error by remember{mutableStateOf("")}
 var showHistory by rememberSaveable(person.id,generation){mutableStateOf(false)}
 var historyLoaded by remember(showHistory){mutableStateOf(false)}
 var mergesLoaded by remember(showHistory){mutableStateOf(false)}
 LaunchedEffect(rows!=null,showHistory,historyLoaded,mergesLoaded){
  if(rows!=null&&(!showHistory||historyLoaded&&mergesLoaded))onLoaded()
 }
 val enabled=!busy&&!pageBusy
 fun perform(success:String,operation:()->Unit){
  busy=true
  error=""
  coroutine.launch{
   val result=withContext(Dispatchers.IO){runCatching{operation()}}
   if(result.isSuccess){message=success;showEditor=false;removing=null;merging=null;undoing=null}
   else error=(result.exceptionOrNull() as? IllegalArgumentException)?.message?.takeIf{it.isNotBlank()}?:"操作未完成，请关闭后重新核对关系和人物资料"
   busy=false
  }
 }
 Column(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
  Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
   Text("人物关系",style=MaterialTheme.typography.titleSmall,modifier=Modifier.weight(1f))
   if(choices.isNotEmpty())TextButton(enabled=enabled,onClick={editing=null;error="";message="";showEditor=true}){Text("添加关系")}
  }
  if(rows==null)Text("正在读取关系",style=MaterialTheme.typography.bodySmall)
  else if(relations.isEmpty())Text(if(choices.isEmpty())"新建另一位人物后可添加关系"else "暂无关系",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
  for(relation in relations)key(relation.row.id){
   HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
   Column(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(enabled=enabled,role=Role.Button,onClickLabel="查看${relation.other.name}的档案"){onPerson(relation.other.id)}.padding(vertical=8.dp)){
    Text(relation.other.name,style=MaterialTheme.typography.bodyLarge)
    RelationDirections(person.name,relation.other.name,relation.otherToSelf,relation.selfToOther)
    if(relation.fromMerge)Text("合并来源 ${relation.originalSelf.name} / ${relation.originalOther.name}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
   }
   ActionRow{
    if(!relation.fromMerge)TextButton(enabled=enabled,onClick={editing=relation;error="";message="";showEditor=true}){Text("编辑与${relation.other.name}的关系")}
    val options=byOther[relation.other.id].orEmpty()
    if(options.size>1)TextButton(enabled=enabled,onClick={
     error="";message=""
     merging=RelationMergeSelection(person,relation,options.filter{it.row.id!=relation.row.id})
    }){Text("归并到此关系")}
   }
  }
  if(message.isNotEmpty())Text(message,modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite},style=MaterialTheme.typography.bodySmall)
  TextButton(enabled=enabled,onClick={showHistory=!showHistory}){Text(if(showHistory)"收起关系历史"else "关系依据与修改历史")}
  if(showHistory){
   RelationMergeHistory(person,people,enabled,onUndo={undoing=it;error="";message=""},onLoaded={mergesLoaded=true})
   PersonRelationHistoryPanel(person,people,generation,onEvidence,onLoaded={historyLoaded=true})
  }
 }
 if(showEditor){
  val original=editing
  PersonRelationEditor(person,choices,original,original?.row?.id in targets,enabled,error,onDismiss={showEditor=false},onDelete={removing=original;showEditor=false},onSave={other,forward,reverse->
   perform(if(original==null)"关系已添加"else "关系已更新"){
    PersonRelationRepository.save(context,person.id,other.id,forward,reverse,original?.row?.id,original?.row?.revision,generation)
   }
  })
 }
 removing?.let{relation->
  AlertDialog(onDismissRequest={if(!busy)removing=null},title={Text("移除人物关系")},text={FormBody{
   Text("确认从 ${person.name} 和 ${relation.other.name} 的档案中移除这条关系？")
   RelationDirections(person.name,relation.other.name,relation.otherToSelf,relation.selfToOther)
   if(relation.row.id in targets)Text("因这条关系而收起的来源会重新显示。",style=MaterialTheme.typography.bodySmall)
   if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  }},confirmButton={TextButton(enabled=enabled,onClick={perform("关系已移除"){
   PersonRelationRepository.remove(context,relation.row.id,relation.row.revision,generation)
  }}){Text("移除")}},dismissButton={TextButton(enabled=!busy,onClick={removing=null}){Text("取消")}})
 }
 merging?.let{selection->
  RelationMergeDialog(selection.person,selection.target,selection.sources,enabled,error,onDismiss={merging=null}){source,checked->
   perform("关系已归并。可在关系依据与修改历史中撤销。"){
    PersonRelationRepository.merge(context,selection.person,source,selection.target,checked,generation)
   }
  }
 }
 undoing?.let{row->
  RelationMergeUndoDialog(row,people,enabled,error,onDismiss={undoing=null}){
   perform("已撤销归并，原关系重新显示。"){PersonRelationRepository.undoMerge(context,row,generation)}
  }
 }
}

@Composable private fun PersonRelationEditor(person:Person,choices:List<Person>,original:PersonRelationView?,grouped:Boolean,enabled:Boolean,error:String,onDismiss:()->Unit,onDelete:()->Unit,onSave:(Person,String,String)->Unit){
 var otherId by remember{mutableStateOf(original?.other?.id)}
 var otherToSelf by remember{mutableStateOf(original?.otherToSelf.orEmpty())}
 var selfToOther by remember{mutableStateOf(original?.selfToOther.orEmpty())}
 val other=choices.firstOrNull{it.id==otherId}
 val changed=original==null||original.otherToSelf!=otherToSelf.trim()||original.selfToOther!=selfToOther.trim()
 val valid=other!=null&&changed&&PersonRelationPolicy.labelValid(otherToSelf)&&PersonRelationPolicy.labelValid(selfToOther)
 AlertDialog(onDismissRequest={if(enabled)onDismiss()},title={Text(if(original==null)"添加人物关系"else "编辑人物关系")},text={FormBody{
  if(original!=null)Text(other?.name?:"对方档案已变化，请重新打开")
  else if(other==null){
   PersonChoiceButton(choices,null,enabled,"选择关系人"){otherId=it.id}
  }else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
   Text(other.name,modifier=Modifier.weight(1f))
   TextButton(enabled=enabled,onClick={otherId=null;otherToSelf="";selfToOther=""}){Text("重新选择")}
  }
  if(other!=null){
   RelationLabels(person.name,other.name,otherToSelf,selfToOther,enabled,{otherToSelf=it},{selfToOther=it})
  }
  if(grouped)Text("修改称谓后，因这条关系而收起的来源会重新显示。",style=MaterialTheme.typography.bodySmall)
  if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  if(original!=null)TextButton(enabled=enabled,onClick=onDelete){Text("移除此关系",color=MaterialTheme.colorScheme.error)}
 }},confirmButton={TextButton(enabled=enabled&&valid,onClick={other?.let{onSave(it,otherToSelf,selfToOther)}}){Text("保存关系")}},dismissButton={TextButton(enabled=enabled,onClick=onDismiss){Text("取消")}})
}

@Composable private fun PersonRelationHistoryPanel(person:Person,people:List<Person>,generation:Long,onEvidence:(String,String,String)->Unit,onLoaded:()->Unit){
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 val store=remember{LocalStore.get(context)}
 var limit by rememberSaveable(person.id,generation){mutableIntStateOf(15)}
 val stream=remember(person.id,limit){store.personRelationEvents().observe(person.id,limit)}
 val history by stream.collectAsState(initial=null)
 LaunchedEffect(history!=null){if(history!=null)onLoaded()}
 val names=remember(people){people.associate{it.id to it.name}}
 var source by remember{mutableStateOf<ProfileCandidateRecord?>(null)}
 var opening by remember{mutableStateOf(false)}
 var failed by remember{mutableStateOf(false)}
 when{
  history==null->Text("正在读取关系历史",style=MaterialTheme.typography.bodySmall)
  history.orEmpty().isEmpty()->Text("暂无关系历史",style=MaterialTheme.typography.bodySmall)
 }
 history.orEmpty().forEach{entry->key(entry.event.id){
  val event=entry.event
  val a=names[event.personA]?:"一方"
  val b=names[event.personB]?:"另一方"
  val heading=when(event.action){
   "CREATED"->"手动添加"
   "EDITED"->"手动修改"
   "REMOVED"->"从档案移除"
   "ACCEPTED_CREATED"->"从候选接受"
   "ACCEPTED_LINKED"->"候选证据已关联"
   else->"关系差异待核实"
  }
  HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
  Text(heading,style=MaterialTheme.typography.titleSmall)
  Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(event.createdAt)),style=MaterialTheme.typography.bodySmall)
  for((label,raw) in listOf("原关系" to event.beforeSnapshot,"记录关系" to event.afterSnapshot)){
   if(raw!=null)runCatching{PersonRelationReviewPolicy.relation(raw)}.getOrNull()?.let{row->
    Text("$label · 第 ${row.revision} 版",style=MaterialTheme.typography.labelMedium)
    RelationDirections(a,b,row.bToA,row.aToB)
   }
  }
  val alternatives=remember(event.id){runCatching{PersonRelationReviewPolicy.labels(event.alternatives)}.getOrDefault(emptyList())}
  if(alternatives.isNotEmpty()){
   Text("审核时已有关系",style=MaterialTheme.typography.labelMedium)
   alternatives.forEach{(forward,reverse)->RelationDirections(a,b,forward,reverse)}
  }
  when(entry.evidenceState){
   "NEEDS_REVIEW"->Text("原话或人物归属有变化，请重新核对依据。",style=MaterialTheme.typography.bodySmall)
   "RESTORED_REVIEW"->Text("来自备份的原话依据，待核对。",style=MaterialTheme.typography.bodySmall)
  }
  event.candidateId?.let{candidateId->TextButton(enabled=!opening,onClick={
   opening=true
   failed=false
   scope.launch{
    try{
     source=withContext(Dispatchers.IO){runCatching{store.profiles().find(candidateId)?.takeIf{it.generation==generation}}.getOrNull()}
     failed=source==null
    }finally{opening=false}
   }
  }){Text("原话与审核历史")}}
 }}
 if(failed)Text("原话依据已不可用。请返回人物页后重试。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
 if(history.orEmpty().size>=limit)TextButton(onClick={limit=Math.addExact(limit,15)}){Text("更多关系历史")}
 source?.let{row->ProfileEvidenceDialog(row,onDismiss={source=null},onEvidence={recording,id->onEvidence(recording,id,"person:"+person.id)},people=people)}
}
