package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.RuleAlert
import kotlinx.coroutines.delay

@Composable fun RuleReminderCards(alerts:List<RuleAlert>,recordingId:String?,onSource:(RuleAlert)->Unit,onDismiss:(RuleAlert)->Unit,logicalId:String?=null){
 val revision by cn.anran.aiassistant.direct.strategy.StrategyRepository.get(androidx.compose.ui.platform.LocalContext.current).revisions.collectAsState()
 var now by remember{mutableLongStateOf(System.currentTimeMillis())}
 LaunchedEffect(Unit){while(true){delay(1000);now=System.currentTimeMillis()}}
 Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp)){
  Text("提醒",style=MaterialTheme.typography.titleMedium)
  val visible=alerts.filter{(it.recordingId==recordingId||(logicalId!=null&&it.logicalId==logicalId))&&it.configRevision==revision&&it.state in setOf("ACTIVE","PREVIEW")&&it.expiresAt>now}.sortedByDescending{when(it.level){"URGENT"->2;"IMPORTANT"->1;else->0}}.take(4)
  if(visible.isEmpty())Text("暂无有效提醒；本机明确规则不调用云模型")
  visible.forEach{alert->
   Text((if(alert.state=="PREVIEW")"草稿预览 · "else "")+alert.text)
   Text("${alert.level} · ${alert.topic} · 配置 v${alert.configRevision}",style=MaterialTheme.typography.bodySmall)
   if(":urgent-event:" in alert.id)Text("独立紧急事件：依据已配置的事件区分词",style=MaterialTheme.typography.bodySmall)
   Row{TextButton(onClick={onSource(alert)}){Text("查看依据")};TextButton(onClick={onDismiss(alert)}){Text("无用 / 隐藏")}}
  }
 }}
}
