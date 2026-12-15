package cn.anran.aiassistant.direct.ui

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.maintenance.AudioRetention
import cn.anran.aiassistant.direct.maintenance.StorageUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import cn.anran.aiassistant.direct.maintenance.AudioRetentionPolicy

private val periods = AudioRetentionPolicy.periods.sorted()
private fun period(days:Int) = if(days==0)"关闭" else "保留 $days 天"

private data class SpaceReading(val generation:Long,val updated:Long,val data:StorageUsage.Breakdown)
private val lastSpace = AtomicReference<SpaceReading?>()

@Composable internal fun storageSubtitle(): String {
    val context = LocalContext.current
    val generation = context.getSharedPreferences("settings",0).getLong("generation",0)
    val last = lastSpace.get()?.takeIf { it.generation == generation && !it.data.partial }
    return last?.let { Formatter.formatShortFileSize(context,it.data.bytes) } ?: "查看占用"
}

@Composable internal fun PrivateMetric(label:String,amount:String,unit:String,updated:String) {
    Column(Modifier.fillMaxWidth().padding(top=12.dp,bottom=10.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
        SettingNote(label)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.Bottom) {
            Text(amount,modifier=Modifier.weight(1f,fill=false),fontSize=36.sp,lineHeight=42.sp,fontWeight=FontWeight.Bold)
            if(unit.isNotBlank())Text(unit,Modifier.padding(bottom=4.dp),style=MaterialTheme.typography.bodyLarge)
            if(updated.isNotBlank())Text(updated,modifier=Modifier.weight(1f).padding(bottom=3.dp),
                textAlign=androidx.compose.ui.text.style.TextAlign.End,
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable internal fun PrivateBar(slices:List<Pair<Long,Color>>) {
    val values=slices.filter{it.first>0}
    val total=values.sumOf{it.first.toDouble()}
    Row(Modifier.fillMaxWidth().height(14.dp).clip(CircleShape).then(
        if(values.isEmpty())Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)else Modifier),
        horizontalArrangement=Arrangement.spacedBy(3.dp)){
        values.forEach{(size,tint)->
            Box(Modifier.fillMaxHeight().weight((size / total).toFloat()).background(tint,MaterialTheme.shapes.extraSmall))
        }
    }
}

@Composable private fun SpaceChart(reading:SpaceReading,explain:(String,String)->Unit) {
    val context=LocalContext.current
    val data=reading.data
    fun format(bytes:Long)=Formatter.formatShortFileSize(context,bytes)
    val items=listOf(
        Triple("对话原音",data.originals,Color(0xFF335E86)),
        Triple("声纹样本",data.voices,Color(0xFF719EAB)),
        Triple("转写记录",data.transcripts,Color(0xFFB7C9D9)),
        Triple("纪要与任务",data.summaries,Color(0xFFD2AD86)),
        Triple("其他资料",data.remaining,Color(0xFFAEB4BD)),
    )
    val notes=listOf(
        "包括听见录制的原音和导入副本。设置自动清理后，仍在处理或被声纹引用的录音会保留。",
        "包括独立的声纹录音、试听片段和登记资料。引用对话原音的片段不重复计入。",
        "包括转写、修订、对话信息和人物资料。清理原音后仍可查看。",
        "包括纪要、章节、导图、任务与其他分析结果。",
        "包括照片等附件、索引、缓存和其余应用数据。"
    )
    val text=format(data.bytes)
    val amount=text.takeWhile{!it.isLetter()}
    PrivateMetric("听见已使用",amount.trim(),text.drop(amount.length),
        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(reading.updated))+" 更新")
    PrivateBar(items.map{it.second to it.third})
    Column(Modifier.fillMaxWidth().padding(vertical=8.dp)){
        items.forEachIndexed{index,(label,size,tint)->
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Button){explain(label+" · "+ format(size), notes[index])}
                .padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)){
                Box(Modifier.size(10.dp).background(tint,CircleShape))
                Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyLarge)
                Text(format(size),style=MaterialTheme.typography.bodyMedium)
                Icon(Icons.Outlined.ChevronRight,null,Modifier.size(16.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if(data.partial)Text("部分文件暂时无法读取，统计可能偏小。请稍后刷新。",color=MaterialTheme.colorScheme.error)
}

@Composable internal fun StorageSettings(generation:Long) = key(generation) {
    val app=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var refresh by remember{mutableIntStateOf(0)}
    var days by remember{mutableIntStateOf(AudioRetention.readDays(app))}
    var editing by remember{mutableStateOf<Int?>(null)}
    var busy by remember{mutableStateOf(false)}
    var scanning by remember{mutableStateOf(false)}
    var data by remember{mutableStateOf(lastSpace.get()?.takeIf{it.generation==generation})}
    var explanation by remember{mutableStateOf<Pair<String,String>?>(null)}
    var estimate by remember{mutableStateOf<AudioRetention.Estimate?>(null)}
    var error by remember{mutableStateOf("")}
    fun format(bytes:Long)=Formatter.formatShortFileSize(app,bytes)
    fun checkGeneration()=check(app.getSharedPreferences("settings",0).getLong("generation",0)==generation)
    LaunchedEffect(refresh) {
        error=""; scanning=true; estimate=null
        try{
            days=AudioRetention.readDays(app)
            val measured=withContext(Dispatchers.IO){ StorageUsage.read(app,generation) }
            checkGeneration()
            data=SpaceReading(generation,System.currentTimeMillis(),measured).also{lastSpace.set(it)}
            estimate=runInterruptible(Dispatchers.IO){ checkGeneration();AudioRetention.inspect(app,days) }
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){error="暂时无法完成统计，请稍后刷新。"}
        finally{scanning=false}
    }
    SettingAction(Icons.Outlined.Refresh,"刷新空间统计"){if(!scanning&&!busy)refresh++}
    if(scanning)LinearProgressIndicator(Modifier.fillMaxWidth())
    data?.let{ SpaceChart(it){title,detail->explanation=title to detail} }
    if(error.isNotEmpty())SettingHint(error,"点此重试",Icons.Outlined.Refresh,warm=true){if(!scanning&&!busy)refresh++}
    val protected=estimate
    SettingGroup("原音保留"){
        SettingRow("自动清理",period(days),Icons.Outlined.Schedule,enabled=!busy&&!scanning){editing=days}
        SettingRow("受保护的原音",protected?.let{format(it.protectedBytes)}?:if(scanning)"统计中" else "待核对",Icons.Outlined.HealthAndSafety){
            explanation="受保护的原音" to ((protected?.let{"共 ${it.protectedCount} 段，已计入上方占用。"}?:"")+
                "声纹引用的整段录音、待确认样本、转写未完成和等待恢复的原音都会保留。使用中不清理。")
        }
    }
    SettingHint(if(days==0)"原音会一直保留" else if(protected==null)"保留 $days 天" else "预计释放 "+format(protected.eligibleBytes),
        if(days==0)"需要腾出空间时，可以设置保留期限。" else "每天在空闲时检查。到期原音清理后无法回听，文字和纪要会保留。",
        Icons.Outlined.GraphicEq){if(!busy&&!scanning)editing=days}
    TextButton(onClick={explanation="统计范围" to "只统计听见的本机数据，安装包和手机原文件不计入。数据库各项按内容大小估算，声纹引用的原音只计一次。清理后珍藏文字仍可查看，原音将无法回听。"}){
        Text("查看统计范围");Icon(Icons.Outlined.ChevronRight,null,Modifier.size(16.dp))
    }
    explanation?.let{(title,detail)->AlertDialog(onDismissRequest={explanation=null},title={Text(title)},
        text={DialogText(detail)},confirmButton={TextButton(onClick={explanation=null}){Text("知道了")}})}
    editing?.let { choice ->
        var preview by remember(choice){mutableStateOf<AudioRetention.Estimate?>(null)}
        var issue by remember(choice){mutableStateOf("")}
        LaunchedEffect(choice) {
            if(choice>0 && choice!=days)try{
                preview=runInterruptible(Dispatchers.IO){checkGeneration();AudioRetention.inspect(app,choice)}
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){issue="暂时无法核对清理范围，请稍后再试。"}
        }
        AlertDialog(onDismissRequest={if(!busy)editing=null},title={Text("自动清理原音")},text={
            FormBody{
                Column{
                    periods.forEach{n->
                        Row(Modifier.fillMaxWidth().selectable(choice==n,enabled=!busy,role=Role.RadioButton,
                            onClick={editing=n}).heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically){
                            RadioButton(choice==n,null,enabled=!busy)
                            Text(period(n),Modifier.padding(start=12.dp))
                        }
                    }
                }
                if(choice>0){
                    Text("从录音结束、加入听见和文件最后修改中最晚的时间起算，缺少完整转写凭据的旧录音会保留。",style=MaterialTheme.typography.bodySmall)
                    if(choice!=days && issue.isEmpty()){
                        val ready=preview
                        if(ready==null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else {
                            Text("现有 ${ready.eligibleCount} 段到期，预计可释放 "+format(ready.eligibleBytes)+"。")
                            Text("另有 ${ready.protectedCount} 段原音受保护，共 "+format(ready.protectedBytes)+"。声纹引用的整段原音和未完成处理的录音都会保留。")
                        }
                    }
                    Text("只删除听见内的原音，清理后无法在听见回听或重新取样。珍藏的文字仍可查看。手机原文件、转写文字、声纹和纪要会保留。",
                        style=MaterialTheme.typography.bodyMedium)
                }else Text("关闭后不再自动清理。已清理的原音不会恢复。")
                if(issue.isNotBlank())Text(issue,color=MaterialTheme.colorScheme.error)
            }
        },confirmButton={
            TextButton(enabled=!busy&&choice!=days&&(choice==0||preview!=null),onClick={
                busy=true
                scope.launch {
                    try{
                        withContext(Dispatchers.IO){checkGeneration();AudioRetention.setDays(app,choice,generation)}
                        editing=null;days=choice;estimate=null;refresh++
                    }catch(cancel:CancellationException){throw cancel}
                    catch(_:Exception){issue="未能更新清理设置，请重试。"}
                    finally{busy=false}
                }
            }){Text(if(busy)"保存中…" else if(choice==0)"确认关闭" else "确认自动清理")}
        },dismissButton={TextButton(enabled=!busy,onClick={editing=null}){Text("取消")}})
    }
}
