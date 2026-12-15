package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.anran.aiassistant.direct.data.DailyCloudUsage
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.CloudUsageBudget
import cn.anran.aiassistant.direct.domain.UsageDay
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.text.NumberFormat

internal data class UsageReading(val day:UsageDay,val usage:DailyCloudUsage)

@Composable internal fun rememberUsageReading(enabled:Boolean):UsageReading? {
 val context=LocalContext.current.applicationContext
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 var reading by remember(enabled){mutableStateOf<UsageReading?>(null)}
 LaunchedEffect(lifecycle,enabled){
  if(!enabled)return@LaunchedEffect
  lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
   while(isActive){
    val day=UsageDay.at(System.currentTimeMillis())
    reading=withContext(Dispatchers.IO){runCatching{
     OperationGate.shared{UsageReading(day,LocalStore.get(context).speech().dailyUsage(day.start,day.end))}
    }.getOrNull()}
    val untilMidnight=day.end-System.currentTimeMillis()
    delay(untilMidnight.coerceIn(1000,30000))
   }
  }
 }
 return reading
}

@Composable internal fun CloudUsageNotice(reading:UsageReading?,budget:CloudUsageBudget,host:SnackbarHostState,onOpen:()->Unit){
 MonthlyCostNotice(host,onOpen)
 val context=LocalContext.current
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 val openLatest by rememberUpdatedState(onOpen)
 val day=reading?.day?.date
 val reached=reading?.let{budget.reached(it.usage)}
 LaunchedEffect(day,reached,lifecycle){
  if(day==null||reached==null||(!reached.audio&&!reached.text))return@LaunchedEffect
  lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
   if(day!=UsageDay.at(System.currentTimeMillis()).date||OperationGate.busy)return@repeatOnLifecycle
   val prefs=context.getSharedPreferences("settings",0)
   val date=day.toString()
   val audio=reached.audio&&prefs.getString(CloudUsageBudget.AUDIO_NOTICED_DAY,null)!=date
   val text=reached.text&&prefs.getString(CloudUsageBudget.TEXT_NOTICED_DAY,null)!=date
   if(!audio&&!text)return@repeatOnLifecycle
   prefs.edit().apply{
    if(audio)putString(CloudUsageBudget.AUDIO_NOTICED_DAY,date)
    if(text)putString(CloudUsageBudget.TEXT_NOTICED_DAY,date)
   }.apply()
   val subject=when{
    audio&&text->"语音识别和方舟文本"
    audio->"语音识别"
    else->"方舟文本"
   }
   if(host.showSnackbar("${subject}用量已达到今日提醒值",actionLabel="查看用量",duration=SnackbarDuration.Long)==SnackbarResult.ActionPerformed)openLatest()
  }
 }
}

@Composable internal fun CloudUsageSettings(reading:UsageReading?,budget:CloudUsageBudget,onSave:(CloudUsageBudget)->Unit){
 var audio by remember(budget.audioMinutes){mutableStateOf(budget.audioMinutes.takeIf{it>0}?.toString().orEmpty())}
 var text by remember(budget.textRequests){mutableStateOf(budget.textRequests.takeIf{it>0}?.toString().orEmpty())}
 var saved by remember{mutableStateOf(false)}
 val audioLimit=CloudUsageBudget.parseThreshold(audio)
 val textLimit=CloudUsageBudget.parseThreshold(text)
 val changed=audioLimit!=null&&textLimit!=null&&CloudUsageBudget(audioLimit,textLimit)!=budget
 Text("今日用量",style=MaterialTheme.typography.titleMedium)
 if(reading==null){
  Text("暂时没有可显示的统计",style=MaterialTheme.typography.bodyMedium)
 }else{
  val minutes=NumberFormat.getNumberInstance().apply{maximumFractionDigits=1}.format(reading.usage.audioSeconds/60.0)
  val reached=budget.reached(reading.usage)
  Text("语音识别约 $minutes 分钟${if(reached.audio)" · 已到提醒值"else ""}",color=if(reached.audio)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
  Text("文字分析 ${reading.usage.textRequests} 次${if(reached.text)" · 已到提醒值"else ""}",color=if(reached.text)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
 }
 Text("按手机日期和本机记录估算，包含实时与文件识别。提醒只在 App 内显示，达到后继续处理。实际费用以云账单为准。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 UsageThresholdField("语音提醒值（分钟）",audio,audioLimit==null){audio=it;saved=false}
 UsageThresholdField("文字分析提醒值（次）",text,textLimit==null){text=it;saved=false}
 OutlinedButton(onClick={onSave(CloudUsageBudget(checkNotNull(audioLimit),checkNotNull(textLimit)));saved=true},enabled=changed,
  modifier=Modifier.heightIn(min=48.dp)){Text("保存提醒值")}
 if(saved)Text("提醒值已保存",style=MaterialTheme.typography.bodySmall)
}

@Composable private fun UsageThresholdField(label:String,value:String,invalid:Boolean,onChange:(String)->Unit){
 OutlinedTextField(value=value,onValueChange=onChange,label={Text(label)},singleLine=true,isError=invalid,
  keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth(),
  supportingText={Text(if(invalid)"请输入 0 到 99999 的整数"else "留空或填 0 关闭")})
}
