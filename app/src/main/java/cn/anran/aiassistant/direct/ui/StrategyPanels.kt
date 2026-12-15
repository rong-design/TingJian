package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.strategy.*
import org.json.JSONArray
import org.json.JSONObject

internal fun strategyLines(value:String)=value.lines().map{it.trim()}.filter{it.isNotBlank()}.distinct()
private fun names(profiles:List<JSONObject>,ids:List<String>)=ids.mapNotNull{id->profiles.firstOrNull{it.getString("id")==id}?.getString("name")}.joinToString("、")

internal enum class ProfileEditArea(val title:String){ALL(""),GOAL("目标"),FOCUS("侧重点"),TERMS("专业术语"),ANALYSIS("分析策略")}

@Composable internal fun ProfileEditor(
 profile:JSONObject,profiles:List<JSONObject>,area:ProfileEditArea,linkedRules:List<String>,error:String,
 onDismiss:()->Unit,onSave:(JSONObject)->Unit,
){
 var name by remember{mutableStateOf(profile.getString("name"))};var goal by remember{mutableStateOf(profile.getString("goal"))}
 var focus by remember{mutableStateOf(StrategyRepository.strings(profile.getJSONArray("focus")).joinToString("\n"))}
 val originalTerms=profile.getJSONArray("terms")
 var terms by remember(profile){mutableStateOf(ProfileTermEditor.display(originalTerms))}
 val analysis=profile.getJSONObject("analysis")
 var live by remember{mutableStateOf(analysis.getString("realtime"))};var summary by remember{mutableStateOf(analysis.getString("summary"))}
 var tasks by remember{mutableStateOf(analysis.getString("tasks"))};var people by remember{mutableStateOf(analysis.getString("people"))}
 val defaultAsr=profile.getString("kind")=="INDUSTRY"
 val savedAsr=remember(profile){profile.getJSONArray("terms").let{array->(0 until array.length()).map{array.getJSONObject(it).optBoolean("asrEnabled",true)}.toSet()}}
 var asr by remember(profile){mutableStateOf(savedAsr.singleOrNull()?:defaultAsr)}
 var applyAsr by remember(profile){mutableStateOf(false)}
 var parent by remember{mutableStateOf(profile.optString("parentId").takeUnless{it=="null"}.orEmpty())};var parentMenu by remember{mutableStateOf(false)}
 val full=area==ProfileEditArea.ALL
 val title=if(full)if(profile.getString("kind")=="SCENE")"编辑场景"else "编辑行业"else area.title
 AlertDialog(onDismissRequest=onDismiss,title={Text(title)},text={FormBody{
  if(full)StrategyField("名称",name,{name=it},enabled=profile.getString("id")!="scene-general",singleLine=true)
  if(!full)Text(profile.getString("name"),style=MaterialTheme.typography.bodySmall)
  if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  if(full&&profile.getString("kind")=="INDUSTRY"){
   TextButton(onClick={parentMenu=true}){Text("父行业："+names(profiles,listOf(parent)).ifBlank{"无（一级行业）"})}
   DropdownMenu(expanded=parentMenu,onDismissRequest={parentMenu=false},modifier=Modifier.heightIn(max=220.dp)){
    DropdownMenuItem(text={Text("无（一级行业）")},onClick={parent="";parentMenu=false})
    profiles.filter{it.getString("kind")=="INDUSTRY"&&it.getString("id")!=profile.getString("id")}.forEach{item->DropdownMenuItem(text={Text(item.getString("name"))},onClick={parent=item.getString("id");parentMenu=false})}
   }
  }
  if(full)Text("目标与侧重点",style=MaterialTheme.typography.titleSmall)
  if(full||area==ProfileEditArea.GOAL)StrategyField("业务目标和背景",goal,{goal=it})
  if(full||area==ProfileEditArea.FOCUS)StrategyField("侧重点，每行一项",focus,{focus=it})
  if(full||area==ProfileEditArea.TERMS){
   if(full)Text("术语与热词",style=MaterialTheme.typography.titleSmall)
   StrategyField("术语，每行一个，可用 | 分隔别名",terms,{terms=it})
   if(savedAsr.size>1&&!applyAsr){
    Text("部分术语已设为识别参考词")
    ActionRow{
     TextButton(onClick={asr=true;applyAsr=true}){Text("全部加入")}
     TextButton(onClick={asr=false;applyAsr=true}){Text("全部停用")}
    }
   }else SettingsToggle("用作识别参考词","还需在词汇来源中允许使用对应词语。",asr){asr=it;applyAsr=true}
  }
  if(full||area==ProfileEditArea.ANALYSIS){
   if(full)Text("分析策略",style=MaterialTheme.typography.titleSmall)
   StrategyField("实时分析重点",live,{live=it})
   StrategyField("会后总结重点",summary,{summary=it})
   StrategyField("任务提取重点",tasks,{tasks=it})
   StrategyField("人物资料分析重点",people,{people=it})
  }
  if(full&&linkedRules.isNotEmpty()){
   Text("关联的提醒规则",style=MaterialTheme.typography.titleSmall)
   Text(linkedRules.joinToString("、"),style=MaterialTheme.typography.bodySmall)
  }
 }},confirmButton={TextButton(onClick={
  val edited=JSONObject(profile.toString())
  if(full)edited.put("parentId",parent.ifBlank{null}).put("name",name.trim())
  if(full||area==ProfileEditArea.GOAL)edited.put("goal",goal)
  if(full||area==ProfileEditArea.FOCUS){
   val active=strategyLines(focus)
   edited.put("focus",JSONArray(active))
   if(profile.has("pausedFocus"))edited.put("pausedFocus",JSONArray(
    StrategyRepository.strings(profile.optJSONArray("pausedFocus")).filterNot{it in active}))
  }
  if(full||area==ProfileEditArea.TERMS)edited.put("terms",ProfileTermEditor.save(originalTerms,terms,asr.takeIf{applyAsr},asr))
  if(full||area==ProfileEditArea.ANALYSIS)edited.put("analysis",JSONObject().put("realtime",live).put("summary",summary).put("tasks",tasks).put("people",people))
  onSave(edited)
 }){Text("保存")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}

internal enum class RuleEditArea(val title:String){ALL("编辑提醒规则"),CONDITIONS("触发条件"),MESSAGE("提醒内容")}

@Composable internal fun RuleEditor(
 rule:StrategyRule,profiles:List<JSONObject>,area:RuleEditArea,error:String,onDismiss:()->Unit,onSave:(StrategyRule)->Unit,
){
 var name by remember{mutableStateOf(rule.name)};var topic by remember{mutableStateOf(rule.topic)};var message by remember{mutableStateOf(rule.message)}
 var any by remember{mutableStateOf(rule.any.joinToString("\n"))};var all by remember{mutableStateOf(rule.all.joinToString("\n"))};var exclude by remember{mutableStateOf(rule.exclude.joinToString("\n"))}
 var priority by remember{mutableStateOf(rule.priority.toString())};var enabled by remember{mutableStateOf(rule.enabled)}
 var scopeId by remember{mutableStateOf(rule.scopeId)};var menu by remember{mutableStateOf(false)}
 var channel by remember{mutableStateOf(rule.channel)};var cooldown by remember{mutableStateOf((rule.cooldownMs/1000).toString())};var ttl by remember{mutableStateOf((rule.ttlMs/1000).toString())};var finalOnly by remember{mutableStateOf(rule.requireFinal)}
 var level by remember{mutableStateOf(rule.level)};var suppress by remember{mutableStateOf(rule.effect==RuleEffect.SUPPRESS)}
 var eventKeys by remember{mutableStateOf(rule.eventKeys.joinToString("\n"))}
 val full=area==RuleEditArea.ALL
 var advanced by remember(rule.id){mutableStateOf(false)}
 AlertDialog(onDismissRequest=onDismiss,title={Text(if(full&&rule.name.isBlank())"新建提醒规则" else area.title)},text={FormBody{
  if(full&&rule.overridesRuleId!=null)SettingNote("个人设置优先。停用这条规则后，它替代的原规则也不会生效。")
  else if(!full)Text(rule.name,style=MaterialTheme.typography.bodySmall)
  if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  if(full){
   StrategyField("名称",name,{name=it},singleLine=true)
   TextButton(onClick={menu=true}){Text("作用范围："+names(profiles,listOf(scopeId)).ifBlank{"全部"})}
   DropdownMenu(expanded=menu,onDismissRequest={menu=false},modifier=Modifier.heightIn(max=260.dp)){
    DropdownMenuItem(text={Text("全部")},onClick={scopeId="";menu=false})
    profiles.forEach{profile->DropdownMenuItem(text={Text(profile.getString("name"))},onClick={scopeId=profile.getString("id");menu=false})}
   }
   StrategyField("提醒主题（相同主题一起判断）",topic,{topic=it},singleLine=true)
  }
  if(full||area==RuleEditArea.CONDITIONS){
   if(full)Text("触发条件",style=MaterialTheme.typography.titleSmall)
   StrategyField("任一关键词，每行一个",any,{any=it})
   StrategyField("全部需包含，每行一个",all,{all=it})
   StrategyField("排除条件，每行一个",exclude,{exclude=it})
   SettingsToggle("只使用转写终稿","关闭后也可用草稿预览，实际提醒仍会核对终稿。",finalOnly){finalOnly=it}
  }
  if(full||area==RuleEditArea.MESSAGE)StrategyField("提醒内容",message,{message=it})
  if(full){
   SettingsToggle("启用规则","",enabled){enabled=it}
   SettingRow("高级设置",if(advanced)"收起" else "方式与频率",JournalIcons["SlidersHorizontal"]){advanced=!advanced}
  }
  if(full&&advanced){
   StrategyField("同级优先顺序（-100 至 100）",priority,{priority=it},singleLine=true)
   SettingsToggle("符合条件时不提醒此主题","",suppress){suppress=it}
   ReminderLevel.entries.forEach{value->RadioOption(when(value){ReminderLevel.NORMAL->"普通";ReminderLevel.IMPORTANT->"重要";ReminderLevel.URGENT->"紧急"},selected=level==value,onClick={level=value})}
   StrategyField("同类提醒间隔（0–3600 秒）",cooldown,{cooldown=it},singleLine=true)
   StrategyField("保留提醒（1–3600 秒）",ttl,{ttl=it},singleLine=true)
   if(level==ReminderLevel.URGENT){
    StrategyField("独立事件区分词（可选，每行一个对象）",eventKeys,{eventKeys=it})
    SettingNote("同一对象的别名用 | 分隔。原话明确提到一个新对象时，可立即再次提醒。留空沿用原间隔。")
   }
   ReminderChannel.entries.forEach{value->RadioOption(when(value){ReminderChannel.TEXT->"文本";ReminderChannel.HAPTIC->"文本 + 振动（需授权）";ReminderChannel.PRIVATE_AUDIO->"私密语音（未满足安全输出时仅文本）"},selected=channel==value,onClick={channel=value})}
   SettingNote("语音按媒体音量在所选设备播放。选择扬声器时，身边的人也能听见。")
  }
 }},confirmButton={TextButton(enabled=!full||(
  priority.toIntOrNull()?.let{it in -100..100}==true&&cooldown.toLongOrNull()?.let{it in 0..3600}==true&&ttl.toLongOrNull()?.let{it in 1..3600}==true),
  onClick={
   val edited=when(area){
    RuleEditArea.CONDITIONS->rule.copy(any=strategyLines(any),all=strategyLines(all),exclude=strategyLines(exclude),requireFinal=finalOnly)
    RuleEditArea.MESSAGE->rule.copy(message=message)
    RuleEditArea.ALL->rule.copy(name=name.trim(),topic=topic.trim(),scopeId=scopeId,
     any=strategyLines(any),all=strategyLines(all),exclude=strategyLines(exclude),message=message,priority=priority.toInt(),
     enabled=enabled,level=level,channel=channel,requireFinal=finalOnly,cooldownMs=cooldown.toLong()*1000,
     ttlMs=ttl.toLong()*1000,effect=if(suppress)RuleEffect.SUPPRESS else RuleEffect.REMIND,eventKeys=strategyLines(eventKeys))
   }
   onSave(edited.copy(version=rule.version+1))
  }){Text("保存")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}

@Composable private fun StrategyField(label:String,value:String,onChange:(String)->Unit,enabled:Boolean=true,singleLine:Boolean=false){
 OutlinedTextField(value,onChange,Modifier.fillMaxWidth(),enabled=enabled,label={Text(label)},singleLine=singleLine,maxLines=5)
}

