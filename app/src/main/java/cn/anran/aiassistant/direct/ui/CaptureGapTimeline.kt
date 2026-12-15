package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.capture.GapPolicy
import cn.anran.aiassistant.direct.data.LocalStore

/** Functional coverage disclosure; visual redesign waits for the user's design approval. */
@Composable fun CaptureGapTimeline(logical:String?=null,onBoundary:((String,Long)->Unit)?=null){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)}
 val rows by remember(logical){if(logical==null)store.gaps().recent()else store.gaps().observe(logical)}.collectAsState(initial=emptyList())
 var expanded by remember(logical){mutableStateOf(false)};var page by remember(logical){mutableIntStateOf(0)}
 TextButton(onClick={expanded=!expanded}){Text("采集中断记录（${if(logical==null)"最近"else "本会话"} ${rows.size}${if(rows.size==1001)"+"else ""} 条）")}
 if(expanded){
  Text("这些区间不能当作已录到的声音；已保存但云断联的音频，可在单独的补识别任务中处理。时长为本机观测区间，不是精确漏录时长。")
  if(rows.isEmpty())Text("没有已记录的中断；这不证明设备始终无丢帧。")
  if(rows.size==1001)Text("记录超过本页容量；统一总结会提示容量限制，不会静默漏掉尾部。")
  val safePage=page.coerceAtMost(((rows.size-1).coerceAtLeast(0))/20)
  rows.drop(safePage*20).take(20).forEach{gap->
   HorizontalDivider()
   Text(GapPolicy.describe(gap))
   val format=java.text.DateFormat.getDateTimeInstance()
   Text("开始观测：${format.format(java.util.Date(gap.startedAt))}；${gap.endedAt?.let{"结束观测："+format.format(java.util.Date(it))}?:"未确认结束"}",style=MaterialTheme.typography.bodySmall)
   if(onBoundary!=null){gap.beforeRecordingId?.let{id->TextButton(onClick={onBoundary(id,gap.beforeSample?:0)}){Text("定位中断前原音边界")}};gap.afterRecordingId?.let{id->TextButton(onClick={onBoundary(id,gap.afterSample?:0)}){Text("定位恢复后原音边界")}}}
  }
  if(rows.size>20)Row{TextButton(enabled=safePage>0,onClick={page=safePage-1}){Text("上一页")};Text("第${safePage+1}页");TextButton(enabled=(safePage+1)*20<rows.size,onClick={page=safePage+1}){Text("下一页")}}
 }
}
