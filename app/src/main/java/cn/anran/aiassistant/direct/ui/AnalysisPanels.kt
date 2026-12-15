package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.cloud.WakeQuestionDispatch
import cn.anran.aiassistant.direct.data.AnalysisRun
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import cn.anran.aiassistant.direct.strategy.*
import org.json.JSONObject
import java.util.UUID

@Composable fun AnalysisSettings(includePostMeeting:Boolean=false){
 val context=LocalContext.current;val prefs=conversationPreferences("cloud_ai","analysis_interval_ms","analysis_max_requests","analysis_live")
 val enabled=prefs.getBoolean("cloud_ai",false);var consent by remember{mutableStateOf(false)}
 val interval=prefs.getLong("analysis_interval_ms",10000)
 val limit=prefs.getInt("analysis_max_requests",120)
 val status by StrategyAnalysis.get(context).status.collectAsState()
 val icons=androidx.compose.material.icons.Icons.Outlined
 SettingsToggle("允许分析转写文字","关闭后本机规则仍可用，已发出的分析请求可能计费。",enabled,icons.Article){
  if(it)consent=true else{WakeQuestionDispatch.app.configurationChange{
   cn.anran.aiassistant.direct.cloud.ArkTextDispatch.revokeAnalysis { prefs.edit().putBoolean("cloud_ai",false).apply() }
  };StrategyAnalysis.get(context).stop()}
 }
 val live=prefs.getBoolean("analysis_live",true)
 SettingsToggle("实时提示与重点",if(!enabled)"先允许分析转写文字" else "重新开启后只分析后续原话，关闭时仍可按需整理会话。",enabled&&live,JournalIcons["Lightbulb"],enabled){
  StrategyAnalysis.get(context).setLiveEnabled(it)
 }
 if(enabled&&live&&status.isNotBlank())SettingNote(status)
 if(includePostMeeting)PostMeetingOptions()
 else {
  val nav=LocalSettingsNav.current
  SettingRow("离线资料库",syncBrief("libsM"),icons.LibraryBooks,detail="选择可供分析参考的资料，上传权限单独管理。"){nav.open("libsM")}
  SettingRow("会后整理",conversationBrief("finishM"),icons.MenuBook){nav.open("finishM")}
  SettingRow("分析偏好",icon=icons.Tune){nav.open("emphasisM")}
 }
 var showLimits by remember{mutableStateOf(false)}
 SettingRow("分析频率与上限",if(showLimits)"收起" else "${interval/1000} 秒 · $limit 次",icons.Schedule){showLimits=!showLimits}
 if(showLimits){
 Text("最短分析间隔",style=MaterialTheme.typography.titleSmall)
 Text("仅在有新终稿时提交，每次处理一个请求。",style=MaterialTheme.typography.bodySmall)
 ActionRow{listOf(5000L,10000L,30000L).forEach{value->FilterChip(selected=interval==value,onClick={prefs.edit().putLong("analysis_interval_ms",value).apply()},modifier=Modifier.heightIn(min=48.dp),label={Text("${value/1000}秒")})}}
 Text("单个录音片段的请求上限",style=MaterialTheme.typography.titleSmall)
 ActionRow{listOf(60,120,300).forEach{value->FilterChip(selected=limit==value,onClick={prefs.edit().putInt("analysis_max_requests",value).apply()},modifier=Modifier.heightIn(min=48.dp),label={Text("$value 次")})}}
 SettingNote("包括分段总结、失败和状态未知的请求。整场会后分析另计上限。实际费用以服务商账单为准。")
 }
 if(consent)AlertDialog(onDismissRequest={consent=false},title={Text("允许分析转写文字？")},text={DialogText("相关转写、已选场景和行业内容、你提供的背景以及逐项批准的人物和资料库信息将交给方舟分析，可能按文字用量收费。生成的提醒和要点可能有误，人物、规则和任务建议要由你核实。个人留言和回顾不会提交。")},confirmButton={TextButton(onClick={StrategyAnalysis.get(context).grantText();consent=false}){Text("同意并开启")}},dismissButton={TextButton(onClick={consent=false}){Text("取消")}})
}

@Composable fun AnalysisResults(runs:List<AnalysisRun>,recordingId:String?,fields:List<String> = listOf("keypoints"),onSummarize:(String)->Unit = {},allowRestored:Boolean=false){
 val context=LocalContext.current;var message by remember{mutableStateOf("")};var source by remember{mutableStateOf<String?>(null)}
 val revision by StrategyRepository.get(context).revisions.collectAsState()
 val visible=runs.filter{recordingId==null||it.recordingId==recordingId}.take(100)
 val headings=mapOf("keypoints" to "会话要点","summary" to "会后分片总结","tasks" to "任务候选（待确认）","people" to "人物事实候选（待审核）","rule_candidates" to "规则建议（未批准）")
 fields.forEach{field->Card(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp)){
  Text(headings[field]?:field,style=MaterialTheme.typography.titleMedium)
  val rows=visible.filter{(it.state=="COMPLETE"||(allowRestored&&it.state=="RESTORED_REVIEW"&&field in setOf("summary","keypoints")))&&(field!="keypoints"||it.configRevision==revision||(allowRestored&&it.state=="RESTORED_REVIEW"))&&(field!="summary"||it.kind=="SUMMARY")}.flatMap{run->runCatching{val list=JSONObject(run.result).getJSONArray(field);(0 until list.length()).map{run to list.getJSONObject(it)}}.getOrDefault(emptyList())}.distinctBy{(_,item)->listOf(item.optString("source_id"),item.optInt("revision"),item.optString("text"))}.take(20)
  if(rows.isEmpty())Text("暂无已核对来源的结果")
  rows.forEach{(run,item)->
   if(run.state=="RESTORED_REVIEW")Text("恢复的历史分析，未重新验证；原话变化后失效")
   Text(item.getString("text"));TextButton(onClick={source="原文：${item.getString("quote")}\n来源：${item.getString("source_id")} / 修订 ${item.getInt("revision")}\n配置 v${run.configRevision} · ${run.kind}\n模型配置摘要：${runCatching{val p=JSONObject(run.policy);"省略领域 ${p.optJSONArray("omitted_profile_ids")?.length()?:0}；裁剪字段 ${p.optInt("clipped_fields")}；未送模型规则 ${p.optInt("omitted_model_rule_count")}；省略分类目录 ${p.optInt("omitted_classification_profiles")}；已审核人物背景 ${p.optJSONObject("person_context")?.optJSONArray("participants")?.length()?:0}人（当前原话优先）"}.getOrDefault("旧版本未记录")}\n此为模型候选，引用有效不等于判断正确。"}){Text("查看原话与版本")}
   if(field=="rule_candidates")TextButton(onClick={runCatching{val quote=item.getString("quote").take(64);StrategyRepository.get(context).saveRule(StrategyRule("user-"+UUID.randomUUID(),item.getString("text").take(40),RuleLayer.USER,topic=item.getString("topic"),any=listOf(quote),message=item.getString("text"),approval=Approval.PENDING));message="已存为待审核用户规则；请在我的中核查条件并批准，当前不会执行"}.onFailure{message="候选未保存，请在我的中手动维护"}}){Text("转为待审核规则")}
  }
  if(field=="summary"&&recordingId!=null)TextButton(onClick={onSummarize(recordingId)}){Text("生成 / 补齐分片总结（可能计费）")}
 }}}
 visible.filter{it.state!="COMPLETE"}.take(3).forEach{Text("分析 ${it.kind} · ${it.state}${it.error?.let{code->" · $code"}?:""}",style=MaterialTheme.typography.bodySmall)}
 if(message.isNotBlank())Text(message)
 source?.let{text->AlertDialog(onDismissRequest={source=null},title={Text("分析来源")},text={DialogText(text)},confirmButton={TextButton(onClick={source=null}){Text("关闭")}})}
}

@Composable internal fun PostMeetingOptions(standalone:Boolean=false) {
    val app=LocalContext.current.applicationContext
    val prefs=conversationPreferences("post-meeting:","cloud_ai")
    val generation=prefs.getLong("generation",0)
    val granted=PostMeetingSettings.authorized(app,generation)
    val title=PostMeetingSettings.auto(app,PostMeetingSettings.TITLE)
    if(standalone)SettingHero("只整理你需要的",when{
        !granted->"开启文字分析后可自动整理"
        title->"标题会随对话自动生成"
        else->"标题由你填写"
    },"会后整理",JournalIcons["NotebookPen"],warm=true,landscape=true)
    SettingGroup("转写完成后自动生成"){
        meetingFeatures.forEach{feature->
            val (name,icon)=when(feature){
                PostMeetingSettings.MINUTES->"纪要" to JournalIcons["NotebookText"]
                PostMeetingSettings.TASKS->"待办" to JournalIcons["ListChecks"]
                PostMeetingSettings.CHAPTERS->"章节" to JournalIcons["BookOpen"]
                else->"导图" to JournalIcons["Network"]
            }
            SettingsToggle(name,"",PostMeetingSettings.auto(app,feature),icon){
                if(prefs.getLong("generation",0)==generation)PostMeetingSettings.setAuto(app,feature,it)
            }
        }
    }
    SettingNote("仅用于新对话，也可在详情页手动生成。待办经你确认后才加入任务。自动整理使用已授权的文字分析服务，可能收费。")
    if(standalone){
        val nav=LocalSettingsNav.current
        SettingRow("文字分析",if(granted)"查看权限" else "未授权",JournalIcons["Cloud"]){nav.open("textM")}
    }
    SettingGroup("对话标题"){
        SettingsToggle("自动生成标题","手写标题优先。自动生成标题可能单独计费。",title,JournalIcons["PencilLine"]){
            if(prefs.getLong("generation",0)==generation)PostMeetingSettings.setAuto(app,PostMeetingSettings.TITLE,it)
        }
    }
}
