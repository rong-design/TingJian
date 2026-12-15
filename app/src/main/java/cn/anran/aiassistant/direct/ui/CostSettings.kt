package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.CloudUsageBudget
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DateFormat
import java.text.NumberFormat
import java.time.YearMonth
import java.time.ZoneId
import java.util.Date

private data class UsageMonth(val month:YearMonth, val updated:Long, val totals:MonthTotals?)
private const val USAGE_SQL="""SELECT provider,kind,id,unit,quantity,status FROM cloud_usage
 WHERE createdAt>=? AND createdAt<? AND provider IN ('volc_asr','ark')
 AND unit IN ('submitted_audio_seconds_estimate','request_attempt_count','request_count','input_tokens',
              'prompt_tokens','output_tokens','completion_tokens')"""

@Composable private fun monthReading(enabled:Boolean,generation:Long,refresh:Int=0):UsageMonth? {
    val app=LocalContext.current.applicationContext
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var reading by remember(generation,enabled,refresh,lifecycle){mutableStateOf<UsageMonth?>(null)}
    LaunchedEffect(generation,enabled,refresh,lifecycle){
        if(!enabled)return@LaunchedEffect
        val db=LocalStore.get(app)
        val prefs=app.getSharedPreferences("settings",0)
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
            val monthFlow=flow {
                while(currentCoroutineContext().isActive){
                    val zone=ZoneId.systemDefault()
                    emit(YearMonth.now(zone) to zone)
                    delay(60_000)
                }
            }.distinctUntilChanged()
            combine(monthFlow,db.speech().recentUsage().distinctUntilChanged()){date,_->date}
                .conflate().catch{reading=UsageMonth(YearMonth.now(),System.currentTimeMillis(),null)}
                .collect{(month,zone)->
                    val start=month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    val end=month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    val totals=withContext(Dispatchers.IO){
                        val job=currentCoroutineContext().job
                        runCatching {
                            OperationGate.shared {
                                check(prefs.getLong("generation",0)==generation)
                                val count=MonthCounter()
                                db.openHelper.readableDatabase.query(USAGE_SQL,arrayOf<Any>(start,end)).use { cursor ->
                                    while(cursor.moveToNext()){
                                        job.ensureActive()
                                        count.add(cursor.getString(0),cursor.getString(1),cursor.getString(2),
                                            cursor.getString(3),cursor.getDouble(4),cursor.getString(5))
                                    }
                                }
                                count.totals()
                            }
                        }.getOrNull()
                    }
                    if(prefs.getLong("generation",0)==generation)
                        reading=UsageMonth(month,System.currentTimeMillis(),totals)
                    // Coalesce the per-request token rows during recording.
                    delay(2_000)
                }
        }
    }
    return reading
}

@Composable internal fun MonthlyCostNotice(host:SnackbarHostState,onOpen:()->Unit){
    val prefs=conversationPreferences(ContractRates.PREF)
    val generation=prefs.getLong("generation",0)
    val raw=prefs.getString(ContractRates.PREF,null)
    val rates=remember(raw){ContractRates.parse(raw)}
    if(rates?.alert==null)return
    val monthly=monthReading(true,generation)?:return
    val estimate=monthly.totals?.estimate(rates)?:return
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val open by rememberUpdatedState(onOpen)
    val reached=estimate.reached(rates)
    LaunchedEffect(monthly.month,reached,raw,lifecycle,generation){
        if(!reached)return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            val key=monthly.month.toString()
            if(monthly.month!=YearMonth.now()||OperationGate.busy||prefs.getLong("generation",0)!=generation||
                prefs.getString(ContractRates.PREF,null)!=raw||prefs.getString(ContractRates.NOTICED_MONTH,null)==key)
                return@repeatOnLifecycle
            prefs.edit().putString(ContractRates.NOTICED_MONTH,key).apply()
            if(host.showSnackbar("本月语音与文字预估费用已达提醒金额",actionLabel="查看用量",duration=SnackbarDuration.Long)==SnackbarResult.ActionPerformed)open()
        }
    }
}

private fun costLabel(amount:BigDecimal)="¥ "+amount.setScale(2,RoundingMode.HALF_UP).toPlainString()
private fun usageNumber(value:Double)=NumberFormat.getNumberInstance().apply{maximumFractionDigits=1}.format(value)
private fun minutes(seconds:Double)=usageNumber(seconds/60)+" 分钟"

@Composable internal fun UsagePages(route:String,generation:Long,reading:UsageReading?,budget:CloudUsageBudget,onBudget:(CloudUsageBudget)->Unit){
    val nav=LocalSettingsNav.current
    val prefs=conversationPreferences(ContractRates.PREF)
    val raw=prefs.getString(ContractRates.PREF,null)
    val rates=remember(raw){ContractRates.parse(raw)}
    var refresh by remember{mutableIntStateOf(0)}
    var priceDialog by remember{mutableStateOf(false)}
    var requireThreshold by remember{mutableStateOf(false)}
    var daily by remember{mutableStateOf(false)}
    val readingMonth=monthReading(true,generation,refresh)
    val usage=readingMonth?.totals
    val estimate=usage?.estimate(rates)
    val month=readingMonth?.month?:YearMonth.now()
    val time=readingMonth?.let{DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it.updated))}.orEmpty()
    val available=usage!=null
    SettingAction(Icons.Outlined.Refresh,"刷新用量"){refresh++}
    if(!available){
        if(readingMonth==null)LinearProgressIndicator(Modifier.fillMaxWidth())
        else SettingHint("暂时无法读取用量","点此重新读取本机记录",Icons.Outlined.Refresh,warm=true){refresh++}
    }
    if(route=="costM"){
        if(usage!=null){
            if(estimate!=null){
                PrivateMetric("${month.monthValue} 月预估费用",costLabel(estimate.total),"","更新于 $time")
                PrivateBar(listOf((estimate.audio*BigDecimal(10000)).toLong() to Color(0xFF376187),
                    (estimate.text*BigDecimal(10000)).toLong() to Color(0xFF9FBCCA)))
            }else{
                PrivateMetric("${month.monthValue} 月语音用量",usageNumber((usage.streamingSeconds+usage.fileSeconds)/60),"分钟","更新于 $time")
            }
            SettingRow("语音识别",estimate?.let{costLabel(it.audio)}?:minutes(usage.streamingSeconds+usage.fileSeconds),Icons.Outlined.GraphicEq)
            SettingRow("文字分析",estimate?.let{costLabel(it.text)}?:"${usage.requests} 次",JournalIcons["NotebookText"])
        }
        SettingRow("用量明细",icon=JournalIcons["ChartNoAxesColumn"]){nav.open("costDetailM")}
        SettingGroup("费用提醒"){
            SettingsToggle("达到金额时提醒我",rates?.alert?.let{"每月 "+costLabel(it)}.orEmpty(),rates?.alert!=null,JournalIcons["Bell"]){on->
                if(on){requireThreshold=true;priceDialog=true}
                else if(rates!=null&&prefs.getLong("generation",0)==generation)
                    prefs.edit().putString(ContractRates.PREF,rates.copy(alert=null).encode()).apply()
            }
            SettingRow("估算单价与金额",if(rates==null)"未设置" else "已设置",JournalIcons["Wallet"]){requireThreshold=false;priceDialog=true}
            SettingRow("每日用量提醒",if(daily)"收起" else if(budget.enabled)"已开启" else "已关闭",Icons.Outlined.Schedule){daily=!daily}
            if(daily)CloudUsageSettings(reading,budget,onBudget)
        }
        SettingGroup("服务状态"){
            SettingRow("会话诊断",icon=JournalIcons["Stethoscope"]){nav.open("testM")}
            SettingRow("录音守护",guardSubtitle(),Icons.Outlined.HealthAndSafety){nav.open("guardM")}
        }
    }else{
        SettingGroup("${month.monthValue} 月 · 本机用量"){
            if(usage!=null){
                SettingRow("实时转写与语音提问",minutes(usage.streamingSeconds),Icons.Outlined.GraphicEq,detail=estimate?.let{costLabel(it.live)}.orEmpty())
                SettingRow("文件与补转写",minutes(usage.fileSeconds),JournalIcons["FolderInput"],detail=estimate?.let{costLabel(it.file)}.orEmpty())
                SettingRow("文字分析","${usage.requests} 次",JournalIcons["NotebookText"],detail=estimate?.let{costLabel(it.text)}.orEmpty())
                SettingRow("已回报的输入用量",usageNumber(usage.input)+" 词元")
                SettingRow("已回报的输出用量",usageNumber(usage.output)+" 词元")
            }
            SettingRow("估算单价与金额",if(rates==null)"未设置" else "已设置",JournalIcons["Wallet"]){requireThreshold=false;priceDialog=true}
        }
        CloudUsageSettings(reading,budget,onBudget)
    }
    if(usage?.incomplete==true)SettingNote("部分请求没有完整用量回执，暂不估算本月总额或触发金额提醒。")
    if(rates==null)SettingNote("填写自己的服务单价后，可查看本月预估费用。")
    SettingNote("按本机提交的音频时长和已回报的文字用量估算，不含声纹登记、存储、联网搜索、套餐与折扣。实际金额以服务商账单为准。")
    if(priceDialog)RatesEditor(rates,requireThreshold,{priceDialog=false}){next->
        if(prefs.getLong("generation",0)==generation&&!OperationGate.busy){
            prefs.edit().putString(ContractRates.PREF,next?.encode()).apply()
        }
        priceDialog=false
    }
}

@Composable private fun RatesEditor(existing:ContractRates?,required:Boolean,cancel:()->Unit,save:(ContractRates?)->Unit){
    var values by remember{mutableStateOf(existing?.fields()?:List(5){""})}
    val labels=listOf("实时语音（元 / 小时）","文件语音（元 / 小时）","文字输入（元 / 百万词元）","文字输出（元 / 百万词元）","每月提醒金额（元）")
    val next=ContractRates.parse(values.joinToString("|"))
    AlertDialog(onDismissRequest=cancel,title={Text("设置费用估算")},text={
        FormBody{
            Text("请按自己的合同填写。四项单价用于估算当月全部记录，免费项可填 0。不会更改服务商的计费或处理方式。")
            labels.forEachIndexed{i,label->
                OutlinedTextField(value=values[i],onValueChange={s->
                    if(s.length<=15&&s.all{it in '0'..'9'||it=='.'})values=values.toMutableList().also{it[i]=s}
                },singleLine=true,modifier=Modifier.fillMaxWidth(),label={Text(label)},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
            }
            SettingNote("单价最多保留六位小数。金额须大于 0，最多两位小数。每月只在听见内提醒一次，达到金额后仍会继续处理。"+if(required)"" else "提醒金额留空即可关闭。")
            if(existing!=null)TextButton(onClick={save(null)}){Text("清空单价并关闭金额提醒")}
        }
    },confirmButton={TextButton(enabled=next!=null&&(!required||next.alert!=null),onClick={save(next)}){Text("保存")}},
        dismissButton={TextButton(onClick=cancel){Text("取消")}})
}
