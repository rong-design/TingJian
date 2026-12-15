package cn.anran.aiassistant.direct.ui

import cn.anran.aiassistant.direct.capture.CaptureView
import cn.anran.aiassistant.direct.capture.DeviceState

internal data class RecorderRoutes(val input:String,val output:String,val outputDetail:String)

internal fun recorderRoutes(capture:CaptureView,devices:DeviceState,generation:Long):RecorderRoutes {
 val input=when {
  capture.inputRecovering->"正在恢复"
  capture.mode=="OFF"->"已关闭"
  capture.mode=="PAUSED"->"已暂停"
  capture.mode=="OUTPUT_ISOLATED"->"播报期间停采"
  capture.mode in setOf("OUTPUT_STOPPING","STOPPING")->"正在停止"
  capture.mode=="CALL_WAITING"->"录音中断"
  capture.mode=="AUDIO_INTERRUPTED"->"采集已中断"
  capture.input.isBlank()||capture.input=="—"->"待确认"
  else->capture.input
 }
 if(devices.generation!=generation)return RecorderRoutes(input,"待确认","等待当前设备状态")

 val selected=devices.reminderOutput?.label
 val stopping=devices.playing&&selected==null
 val output=when {
  stopping->"正在停播"
  devices.playing->devices.actual
  selected==null->"文字提醒"
  else->"未播放"
 }
 val detail=when {
  stopping->output
  devices.playing->"实际输出 · $output"
  devices.error!=null->devices.error
  selected!=null->"$output · $selected"
  devices.defaultOutput!=null->"$output · 默认设备未连接"
  else->"$output · 等待耳机"
 }
 return RecorderRoutes(input,output,detail)
}
