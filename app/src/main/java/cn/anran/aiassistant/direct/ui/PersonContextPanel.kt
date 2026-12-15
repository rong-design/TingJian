package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.*
import org.json.JSONObject

/** Field authorization only. Formal visual redesign still requires separate previews and approval. */
@Composable fun PersonContextPanel(person:Person,busy:Boolean,action:(()->Unit)->Unit){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)}
 val contexts by store.personContexts().observe().collectAsState(initial=emptyList());val row=contexts.firstOrNull{it.personId==person.id}
 val history by remember(person.id){store.personContexts().history(person.id)}.collectAsState(initial=emptyList())
 val status by PersonContextRepository.status.collectAsState()
 val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
 var editing by remember(person.id){mutableStateOf<Pair<Person,PersonContext?>?>(null)};var showHistory by remember(person.id){mutableStateOf(false)}
 var detail by remember(person.id){mutableStateOf<PersonContextRevision?>(null)}
 val current=row?.let{PersonContextPolicy.enabled(person,it,generation,"HUMAN_CONFIRMED")}==true
 Text("已审核的人物背景",style=MaterialTheme.typography.titleSmall)
 Text(when{current->"已允许下方审核字段参与相关文本分析";row==null->"默认不向文本模型发送这份人物档案";row.state=="RESTORED_REVIEW"->"导入历史，发送授权未恢复，请重新审核";else->"已停用或资料版本变化，需重新审核"})
 if(current){val fields=JSONObject(row!!.fields);Text("已选字段："+PersonContextPolicy.fields.filter{fields.has(it)}.joinToString("、"){contextFieldLabel(it)});Text(if(row.allowCloudCandidate)"允许云声纹候选关联背景；模型会收到可能认错的说明"else "仅在相关发言身份已人工确认时提供背景")}
 Text("这份授权只覆盖勾选字段；声纹授权单独管理。当前谈话事实优先，背景不作为本次原话或承诺依据。")
 TextButton(enabled=!busy,onClick={editing=person to row}){Text(if(row==null)"逐字段审核可发送的背景"else "重新审核背景字段")}
 if(row!=null&&row.state=="ENABLED")TextButton(enabled=!busy,onClick={val expected=row;action{PersonContextRepository.disable(context,person.id,expected.revision,generation)}}){Text("停止后续发送人物背景")}
 Text(status,style=MaterialTheme.typography.bodySmall)
 Text("已提交的云请求可能计费且无法收回；已发送背景可能保留在本机分析快照及旧备份中，移除人物只清除此背景授权及审核记录。")
 if(history.isNotEmpty())TextButton(onClick={showHistory=!showHistory}){Text("最近审核记录（最多50条）")}
 if(showHistory)history.forEach{entry->TextButton(onClick={detail=entry}){Text("v${entry.revision} · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.createdAt))+" · "+contextActor(entry.actor))}}
 editing?.let{(profile,old)->
  var selected by remember(profile.id,profile.revision,old?.revision){mutableStateOf(old?.fields?.let{runCatching{JSONObject(it).keys().asSequence().toSet()}.getOrDefault(emptySet())}.orEmpty())}
  var cloud by remember(profile.id,profile.revision,old?.revision){mutableStateOf(old?.allowCloudCandidate==true&&old.state=="ENABLED")};var confirmed by remember(profile.id,profile.revision,old?.revision){mutableStateOf(false)}
  val values=PersonContextPolicy.values(profile);val valid=runCatching{PersonContextPolicy.select(profile,selected)}.isSuccess
  AlertDialog(onDismissRequest={editing=null},title={Text("审核具体发送内容")},text={Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState())){
   Text("仅在开启云分析、相关发言有对应人物身份时，勾选内容会随终稿直接发往当前方舟账号；可能增加输入tokens费用。首次审核默认不选字段；再次打开展示上次选择，仍须重新确认。请逐项核对当前内容和适当授权。")
   PersonContextPolicy.fields.forEach{key->val value=values.getValue(key).trim();CheckOption(contextFieldLabel(key)+"\n"+value.ifBlank{"尚未填写"},enabled=value.isNotBlank()||key in selected,checked=key in selected,onCheckedChange={selected=if(it)selected+key else selected-key;confirmed=false})}
   CheckOption("也允许当前已授权云声纹候选关联背景（可能认错；不提升为人工身份）",checked=cloud,onCheckedChange={cloud=it;confirmed=false})
   Text("单次最多8个人物、每人最多8条发言关联，背景参与者内容最多6000字符；超预算会省略并记录数量。不会自动发送整个联系人库、云端人物候选或未审核画像。")
   CheckOption("我已核对勾选内容，确认可按上述范围发送",checked=confirmed,onCheckedChange={confirmed=it})
  }},confirmButton={TextButton(enabled=!busy&&valid&&confirmed,onClick={val chosen=selected.toSet();val cloudAllowed=cloud;editing=null;action{PersonContextRepository.approve(context,profile.id,profile.revision,old?.revision,chosen,cloudAllowed,generation)}}){Text("确认字段与发送范围")}},dismissButton={TextButton(onClick={editing=null}){Text("取消")}})
 }
 detail?.let{entry->AlertDialog(onDismissRequest={detail=null},title={Text("背景审核 v${entry.revision}")},text={Column(Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState())){
  Text(contextActor(entry.actor));val snapshot=runCatching{JSONObject(entry.snapshot)}.getOrNull();val fields=snapshot?.optString("fields")?.let{runCatching{JSONObject(it)}.getOrNull()};if(fields==null)Text("历史内容无法解释，请保留数据核对")else PersonContextPolicy.fields.filter{fields.has(it)}.forEach{key->Text(contextFieldLabel(key)+"："+fields.getString(key))}
  Text("审核历史不具有当前发送权限，当前状态以上方授权为准。")
 }},confirmButton={TextButton(onClick={detail=null}){Text("关闭")}})}
}
private fun contextFieldLabel(key:String)=mapOf("name" to "姓名/称呼","aliases" to "别名","company" to "公司","position" to "职务","profession" to "职业","notes" to "用户明确记录的资料")[key]?:"未知字段"
private fun contextActor(actor:String):String=if(actor.startsWith("RESTORED_HISTORY|"))"导入历史（原动作："+contextActor(actor.removePrefix("RESTORED_HISTORY|"))+"）"else mapOf("HUMAN_APPROVE_FIELDS" to "人工确认字段","HUMAN_DISABLE" to "人工停用","PERSON_OR_MERGE_CHANGED" to "人物或合并版本变化","RESTORED_HISTORY" to "导入历史，授权关闭")[actor]?:"历史记录"
