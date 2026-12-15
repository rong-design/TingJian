package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.ProfileCandidateRecord
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun ProfileRelationReviewDialog(
 row:ProfileCandidateRecord,people:List<Person>,generation:Long,busy:Boolean,onDismiss:()->Unit,
 onEvidence:(String,String)->Unit,
 onAccept:(Person,Person,String,String,ProfileReviewAttestation,RelationReviewDecision,PersonRelationOptions)->Unit,
){
 val context=LocalContext.current
 val proposal=remember(row.snapshot){ProfileRecordPolicy.ticket(row).proposal}
 val active=remember(people){PersonRepository.sort(people.filter{!it.deleted&&it.mergedInto==null})}
 var first by remember(row.id){mutableStateOf<Person?>(null)}
 var second by remember(row.id){mutableStateOf<Person?>(null)}
 val self=first?.takeIf{selected->active.any{it.id==selected.id&&it.revision==selected.revision}}
 val other=second?.takeIf{selected->active.any{it.id==selected.id&&it.revision==selected.revision}}
 var otherToSelf by remember(self,other){mutableStateOf("")}
 var selfToOther by remember(self,other){mutableStateOf("")}
 var verified by remember(self,other,selfToOther,otherToSelf){mutableStateOf(false)}
 var fact by remember(self,other,selfToOther,otherToSelf){mutableStateOf(false)}
 var privacy by remember(self,other,selfToOther,otherToSelf){mutableStateOf(false)}
 var options by remember(self,other){mutableStateOf<PersonRelationOptions?>(null)}
 var optionError by remember(self,other){mutableStateOf(false)}
 LaunchedEffect(self,other){
  if(self==null||other==null)return@LaunchedEffect
  val result=withContext(Dispatchers.IO){runCatching{PersonRelationRepository.reviewOptions(context,self,other,generation)}}
  options=result.getOrNull()
  optionError=result.isFailure
 }
 val proposed=if(self!=null&&other!=null&&PersonRelationPolicy.labelValid(otherToSelf)&&PersonRelationPolicy.labelValid(selfToOther))
  PersonRelationPolicy.create("draft",self.id,other.id,otherToSelf,selfToOther,0) else null
 val examined=options
 val decisions=if(examined!=null&&proposed!=null)examined.decisions(proposed)else emptySet()
 var choice by remember(examined,proposed){mutableStateOf<RelationReviewDecision?>(null)}
 val decision=decisions.singleOrNull()?:choice?.takeIf{it in decisions}
 val button=when(decision){
  RelationReviewDecision.LINK->"关联现有关系"
  RelationReviewDecision.KEEP->"记录差异"
  else->"保存关系"
 }
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text("核实人物关系")},text={FormBody{
  Text(proposal.text,style=MaterialTheme.typography.titleMedium)
  proposal.evidence.forEach{ref->
   Text(ref.quote,style=MaterialTheme.typography.bodyMedium)
   TextButton(enabled=!busy,onClick={onEvidence(ref.recordingId,ref.sourceId.substringBefore("#part:"))}){Text("定位原话与原音")}
  }
  HorizontalDivider()
  RelationPersonChoice("第一位人物",self,first!=null,active.filter{row.subjectId==null||it.id==row.subjectId},!busy){
   first=it
   second=null
  }
  if(self!=null)RelationPersonChoice("第二位人物",other,second!=null,active.filter{it.id!=self.id},!busy){second=it}
  if(self!=null&&other!=null){
   RelationLabels(self.name,other.name,otherToSelf,selfToOther,!busy,{otherToSelf=it},{selfToOther=it})
   when{
    optionError->Text(
     "未能读取当前关系。请重新选择人物后再试。",
     modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite},color=MaterialTheme.colorScheme.error,
    )
    examined==null->Text("正在读取现有关系",style=MaterialTheme.typography.bodySmall)
    examined.existing.isNotEmpty()->{
     Text("现有关系",style=MaterialTheme.typography.titleSmall)
     examined.existing.forEach{view->
      RelationDirections(self.name,other.name,view.otherToSelf,view.selfToOther)
      if(view.fromMerge)Text("合并来源 ${view.originalSelf.name} / ${view.originalOther.name}",style=MaterialTheme.typography.bodySmall)
      if(view.grouped)Text("此关系已收起，原关系和依据仍保留。",style=MaterialTheme.typography.bodySmall)
     }
     if(decision==RelationReviewDecision.LINK)Text("相同的关系已存在，可将这条原话附在该关系的当前版本。",style=MaterialTheme.typography.bodySmall)
     if(decisions.size>1){
      RadioOption("保留现有关系，记录差异待核实",choice==RelationReviewDecision.KEEP,!busy){choice=RelationReviewDecision.KEEP}
      RadioOption("确认两种关系并存，新增一条",choice==RelationReviewDecision.ADD,!busy){choice=RelationReviewDecision.ADD}
     }
    }
   }
   CheckOption("我已确认原话指的是这两个人",checked=verified,enabled=!busy,onCheckedChange={verified=it})
   CheckOption("两边的关系含义有明确依据",checked=fact,enabled=!busy,onCheckedChange={fact=it})
   CheckOption("内容无需另行授权，不包含对人格的推断",checked=privacy,enabled=!busy,onCheckedChange={privacy=it})
  }
 }},confirmButton={TextButton(
  enabled=!busy&&decision!=null&&self!=null&&other!=null&&verified&&fact&&privacy,
  onClick={
   if(decision!=null&&examined!=null&&self!=null&&other!=null)
    onAccept(self,other,otherToSelf,selfToOther,ProfileReviewAttestation(verified,fact,privacy,privacy),decision,examined)
  },
 ){Text(if(busy)"正在保存"else button)}},dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}

@Composable private fun RelationPersonChoice(
 label:String,person:Person?,changed:Boolean,choices:List<Person>,enabled:Boolean,onSelect:(Person?)->Unit,
){
 if(changed)Text("所选人物有更新，请重新选择。",color=MaterialTheme.colorScheme.error)
 PersonChoiceButton(choices,person,enabled,label){onSelect(it)}
}

@Composable internal fun RelationLabels(
 self:String,other:String,otherToSelf:String,selfToOther:String,enabled:Boolean,onOther:(String)->Unit,onSelf:(String)->Unit,
){
 val invalidOther=otherToSelf.isNotEmpty()&&!PersonRelationPolicy.labelValid(otherToSelf)
 val invalidSelf=selfToOther.isNotEmpty()&&!PersonRelationPolicy.labelValid(selfToOther)
 OutlinedTextField(otherToSelf,onOther,label={Text("${other}的称谓")},supportingText={Text("$other 是 $self 的什么人")},
  singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=enabled,isError=invalidOther)
 OutlinedTextField(selfToOther,onSelf,label={Text("${self}的称谓")},supportingText={Text("$self 是 $other 的什么人")},
  singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=enabled,isError=invalidSelf)
 if(invalidOther||invalidSelf)
  Text("每个称谓填写 1–60 字",modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite},color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
}

@Composable internal fun RelationDirections(self:String,other:String,otherToSelf:String,selfToOther:String){
 Text("$other 是 $self 的$otherToSelf",style=MaterialTheme.typography.bodySmall)
 Text("$self 是 $other 的$selfToOther",style=MaterialTheme.typography.bodySmall)
}
