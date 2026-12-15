package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.capture.CaptureEventHealth
import cn.anran.aiassistant.direct.data.LocalStore
import org.json.JSONObject

/** Read-only functional disclosure; the separate visual-design approval gate remains unchanged. */
@Composable fun CaptureEventTimeline(logical:String?=null){
 val app=LocalContext.current;val store=remember{LocalStore.get(app)}
 val rows by remember(logical){if(logical==null)store.events().recent()else store.events().logical(logical)}.collectAsState(initial=emptyList())
 val health by CaptureEventHealth.state.collectAsState()
 var expanded by remember(logical){mutableStateOf(false)};var page by remember(logical){mutableIntStateOf(0)}
 TextButton(onClick={expanded=!expanded}){Text("采集环境与事件（${if(rows.size==1001)"最近1000+"else rows.size.toString()}条）")}
 if(expanded){
  Text("仅记录开始采集后的本机观测。网络可用不代表云服务可用；设备列表回调也可能是初始列表。没有记录不证明录音连续。")
  Text("当前进程待写${health.pending}条，未能记录${health.omitted}条；异常退出可能来不及保存末尾。按观测日期显示，同轮序号才有先后意义。",style=MaterialTheme.typography.bodySmall)
  if(logical!=null)Text("这里只含已关联本会话的事件；仅开启智能感知或关联未确认的事件请到“我的”查看。")
  if(rows.isEmpty())Text("暂无已保存事件；升级前的录音不会补造历史事件。")
  val safe=page.coerceAtMost((rows.size-1).coerceAtLeast(0)/20)
  val format=java.text.DateFormat.getDateTimeInstance()
  rows.drop(safe*20).take(20).forEach{event->
   HorizontalDivider()
   Text(format.format(java.util.Date(event.observedAt))+" · "+eventKind(event.kind))
   Text(eventDetail(event.kind,event.detail))
   Text("同轮序号${event.sequence} · ${if(event.scope=="RESTORED_HISTORY")"导入历史"else "本机观测"}"+(if(event.omittedBefore>0)" · 此前${event.omittedBefore}条未保存"else ""),style=MaterialTheme.typography.bodySmall)
   Text(when(event.anchor){"ATTACHED"->"关联录音采样计数${event.samples}：这是观测计数，不能证明崩溃后全部留存。";"UNAVAILABLE"->"当时录音关联未确认；未猜测音频位置。";else->"无录音关联（例如智能感知等待对话）。"},style=MaterialTheme.typography.bodySmall)
  }
  if(rows.size==1001)Text("这里只查询最近1001条，较早事件仍保存在本机及完整加密备份中。")
  if(rows.size>20)Row{TextButton(enabled=safe>0,onClick={page=safe-1}){Text("上一页")};Text("第${safe+1}页");TextButton(enabled=(safe+1)*20<rows.size,onClick={page=safe+1}){Text("下一页")}}
 }
}
private fun eventKind(kind:String)=mapOf("LIFECYCLE" to "采集阶段","DEVICE" to "音频设备列表","INPUT" to "录音输入","NETWORK" to "系统网络","POWER" to "电量与省电","STORAGE" to "可用空间","HEALTH" to "采集中断原因","CHECKPOINT" to "采集观测点","OBSERVER_ERROR" to "状态观测失败","ASSISTANT_AUDIO_CLOCK" to "小听播报时标","ASSISTANT_TAIL_PREFIX" to "小听跨段播报","ASSISTANT_ECHO_CONFIRMED" to "小听回采比对")[kind]?:"未知历史事件"
private fun eventDetail(kind:String,raw:String):String=runCatching{
 val j=JSONObject(raw)
 fun value(key:String)=if(j.isNull(key))"未知"else j.get(key).toString()
 fun yes(key:String)=if(j.isNull(key))"未知"else if(j.getBoolean(key))"是"else "否"
 when(kind){
  "LIFECYCLE"->"阶段："+mapOf("RUN_START" to "开始观测","RUN_STOP" to "结束观测","CAPTURE_STARTED" to "麦克风已启动","CAPTURE_STOPPED" to "麦克风已停止","FILE_OPENED" to "开始保存录音","FILE_SEALED" to "录音已封口","PAUSE_REQUESTED" to "请求暂停","STOP_REQUESTED" to "请求停止","OUTPUT_STARTED" to "声音输出隔离","OUTPUT_ENDED" to "声音输出结束")[j.getString("stage")]+"；原因："+eventReason(j.getString("reason"))
  "DEVICE"->"输入新增${value("added_inputs")}、移除${value("removed_inputs")}；输出新增${value("added_outputs")}、移除${value("removed_outputs")}"
  "INPUT"->"请求："+(mapOf("SYSTEM" to "系统默认","BUILTIN" to "内置麦克风","WIRED" to "有线麦克风","USB" to "USB麦克风","BLUETOOTH" to "蓝牙麦克风")[j.getString("requested")]?:"未知")+"；实际输入类型${value("actual_type")}；匹配请求：${yes("matched")}"
  "NETWORK"->"默认网络："+(mapOf("AVAILABLE" to "存在","NONE" to "无","LOST" to "已丢失")[j.getString("state")]?:"未知")+"；类型："+(0 until j.getJSONArray("transports").length()).joinToString("、"){mapOf("WIFI" to "Wi-Fi","CELLULAR" to "蜂窝","ETHERNET" to "有线","VPN" to "VPN","BLUETOOTH" to "蓝牙","OTHER" to "其它")[j.getJSONArray("transports").getString(it)]?:"未知"}.ifBlank{"未知"}+"；系统已验证：${yes("validated")}；按流量计费：${yes("metered")}"
  "POWER"->"电量${value("level")}%；充电：${yes("charging")}；省电：${yes("power_save")}；设备空闲：${yes("device_idle")}"
  "STORAGE"->"空间："+(mapOf("NORMAL" to "正常","LOW" to "少于128MiB","CRITICAL" to "少于32MiB","UNKNOWN" to "未知")[j.getString("status")])+"；观测可用${value("available_mib")}MiB"
  "HEALTH"->eventReason(j.getString("reason"))
  "ASSISTANT_AUDIO_CLOCK"->"录音与答复音频时标重合 ${value("during_reply")} 帧（约 20 毫秒一帧），其余可对齐 ${value("outside_reply")} 帧。缺采集时标 ${value("missing_input_clock")} 帧，缺有效播放定位 ${value("missing_output_clock")} 帧。重合不能确认回声。"
  "ASSISTANT_TAIL_PREFIX"->"本段开头可能收进上一段的播报尾音，相关原音不作自动识人依据。"
  "ASSISTANT_ECHO_CONFIRMED"->"已保存同一录音段的波形比对范围。符合范围且与答复文字一致时可隐藏重复字幕，原音仍可回放。"
  "CHECKPOINT"->"距离最近完整采集帧${value("frame_age_ms")}毫秒；CPU唤醒锁持有：${yes("wake_held")}"
  "OBSERVER_ERROR"->"未能读取"+(mapOf("NETWORK" to "网络","POWER" to "电量/省电","DEVICE" to "设备列表","STORAGE" to "存储","CHECKPOINT" to "采集观测点")[j.getString("component")]?:"系统")+"状态；未据此停止本机录音"
  else->"无法解释的历史记录"
 }
}.getOrDefault("记录无法解释；请保留本机数据供排查")
private fun eventReason(value:String)=mapOf("NONE" to "无额外原因","MIC_RELEASE_UNCONFIRMED" to "麦克风资源释放未确认","STOP" to "用户停止","PAUSE" to "用户暂停","PAUSED" to "用户暂停","USER_ENDED" to "手动结束对话","AUTO_SILENCE" to "无人对话达到截止时间","ROTATED" to "定时分段","VOICE_SAMPLE" to "声纹样本采集结束","MONITOR_STOPPED" to "关闭智能对话感知","SERVICE_DESTROYED" to "服务结束","SERVICE_STOPPED" to "服务停止","SYSTEM_SILENCED" to "系统静音采集","CALL_OCCUPIED" to "通话占用","PERMISSION_LOST" to "麦克风权限丢失","LOW_STORAGE" to "存储不足","INPUT_ROUTE_MISMATCH" to "实际录音输入不匹配","INPUT_UNAVAILABLE" to "所选输入不可用","CAPTURE_STALL_UNCERTAIN" to "连续5秒未获得完整帧","START_CUE" to "自动启动提示音","PRIVATE_REMINDER" to "私密提醒播报")[value]?:"其它已记录的采集变化"
