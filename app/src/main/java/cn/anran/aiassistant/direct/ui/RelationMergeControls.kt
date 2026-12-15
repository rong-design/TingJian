package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonRelation
import cn.anran.aiassistant.direct.data.PersonRelationMerge
import cn.anran.aiassistant.direct.domain.PersonRelationMergePolicy
import cn.anran.aiassistant.direct.domain.PersonRelationView
import cn.anran.aiassistant.direct.domain.RelationMergeEnding
import java.text.DateFormat
import java.util.Date

@Composable internal fun RelationMergeDialog(
 person:Person,target:PersonRelationView,choices:List<PersonRelationView>,enabled:Boolean,error:String,onDismiss:()->Unit,
 onMerge:(PersonRelationView,Boolean)->Unit,
){
 var sourceId by remember(target.row.id){mutableStateOf<String?>(null)}
 val source=choices.firstOrNull{it.row.id==sourceId}
 var checked by remember(sourceId){mutableStateOf(false)}
 AlertDialog(onDismissRequest={if(enabled)onDismiss()},title={Text("归并人物关系")},text={FormBody{
  Text("保留展示",style=MaterialTheme.typography.titleSmall)
  RelationDirections(person.name,target.other.name,target.otherToSelf,target.selfToOther)
  if(target.fromMerge)Text(mergeOrigin(target),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
  HorizontalDivider()
  Text("选择要收起的关系",style=MaterialTheme.typography.titleSmall)
  choices.forEach{item->key(item.row.id){
   val description="${item.other.name} 是 ${person.name} 的${item.otherToSelf}\n${person.name} 是 ${item.other.name} 的${item.selfToOther}"
   val text=if(item.fromMerge)description+"\n"+mergeOrigin(item)else description
   RadioOption(text,item.row.id==sourceId,enabled){sourceId=item.row.id}
  }}
  Text("被收起的关系保留原话和修改记录，可从关系历史撤销。",style=MaterialTheme.typography.bodySmall)
  CheckOption("我已确认所选两条记录描述的是同一关系",checked=checked,enabled=enabled&&source!=null,onCheckedChange={checked=it})
  if(error.isNotEmpty())RelationMergeError(error)
 }},confirmButton={TextButton(enabled=enabled&&checked&&source!=null,onClick={source?.let{onMerge(it,checked)}}){Text("确认归并")}},
 dismissButton={TextButton(enabled=enabled,onClick=onDismiss){Text("取消")}})
}

private fun mergeOrigin(relation:PersonRelationView):String{
 fun describe(person:Person)=listOf(person.name,person.company,person.position).filter{it.isNotBlank()}.joinToString(" · ")
 return "来源 ${describe(relation.originalSelf)} / ${describe(relation.originalOther)}"
}

@Composable internal fun RelationMergeHistory(person:Person,people:List<Person>,enabled:Boolean,onUndo:(PersonRelationMerge)->Unit,onLoaded:()->Unit){
 val context=LocalContext.current
 val store=remember{LocalStore.get(context)}
 var limit by rememberSaveable(person.id){mutableIntStateOf(10)}
 val stream=remember(person.id,limit){store.personRelationMerges().history(person.id,limit)}
 val loadedRows by stream.collectAsState(initial=null)
 val rows=loadedRows.orEmpty()
 LaunchedEffect(loadedRows!=null){if(loadedRows!=null)onLoaded()}
 val names=remember(people){people.associate{it.id to it.name}}
 if(rows.isNotEmpty())Text("关系归并记录",style=MaterialTheme.typography.titleSmall,modifier=Modifier.padding(top=8.dp))
 for(row in rows)key(row.id){
  val status=when(row.ending){
   null->"归并生效"
   RelationMergeEnding.UNDONE.name->"已撤销"
   RelationMergeEnding.RELATION_UPDATED.name->"关系已修改，归并结束"
   RelationMergeEnding.RELATION_REMOVED.name->"关系已移除，归并结束"
   else->"人物归属已变化，归并结束"
  }
  val versions=remember(row.id){runCatching{PersonRelationMergePolicy.snapshots(row)}.getOrNull()}
  HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
  Text(status,style=MaterialTheme.typography.labelLarge)
  Text(DateFormat.getDateTimeInstance().format(Date(row.endedAt?:row.createdAt)),style=MaterialTheme.typography.bodySmall)
  if(versions!=null){
   RelationSnapshot("当时保留",versions.second,names)
   RelationSnapshot("当时收起",versions.first,names)
   if(row.endedAt==null)TextButton(enabled=enabled,onClick={onUndo(row)}){Text("撤销这次归并")}
  }
 }
 if(rows.size>=limit)TextButton(enabled=enabled,onClick={limit=Math.addExact(limit,10)}){Text("更多归并记录")}
}

@Composable internal fun RelationMergeUndoDialog(
 row:PersonRelationMerge,people:List<Person>,enabled:Boolean,error:String,onDismiss:()->Unit,onUndo:()->Unit,
){
 val source=remember(row.id){runCatching{PersonRelationMergePolicy.snapshots(row).first}.getOrNull()}
 val names=remember(people){people.associate{it.id to it.name}}
 AlertDialog(onDismissRequest={if(enabled)onDismiss()},title={Text("撤销关系归并")},text={FormBody{
  if(source!=null)RelationSnapshot("恢复独立展示",source,names)
  Text("两条关系的原话和修改记录会继续保留。",style=MaterialTheme.typography.bodySmall)
  if(error.isNotEmpty())RelationMergeError(error)
 }},confirmButton={TextButton(enabled=enabled&&source!=null,onClick=onUndo){Text("确认撤销")}},
 dismissButton={TextButton(enabled=enabled,onClick=onDismiss){Text("取消")}})
}

@Composable private fun RelationSnapshot(label:String,row:PersonRelation,names:Map<String,String>){
 Text("$label · 第 ${row.revision} 版",style=MaterialTheme.typography.labelMedium)
 RelationDirections(names[row.personA]?:"一方",names[row.personB]?:"另一方",row.bToA,row.aToB)
}

@Composable private fun RelationMergeError(error:String){
 Text(error,color=MaterialTheme.colorScheme.error,modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite})
}
