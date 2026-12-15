package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.captureLabel
import cn.anran.aiassistant.direct.capture.stopLabel
import cn.anran.aiassistant.direct.capture.pauseActionLabel
import cn.anran.aiassistant.direct.capture.CaptureView

@Composable fun CaptureStatusControls(state:CaptureView,cloudLabel:String,onPause:()->Unit,onResume:()->Unit,onEnd:()->Unit,onStop:()->Unit,onSystemAudioEnabled:()->Unit){
 var expanded by remember{mutableStateOf(false)}
 val mode=state.captureLabel()
 TextButton(onClick={expanded=!expanded}){Text("本机：$mode · $cloudLabel · ${if(expanded)"收起控制"else "展开控制"}")}
 Text("实际输入：${state.input}")
 AudioOutputStatus()
 if(state.mode in setOf("ACTIVE","OUTPUT_ISOLATED"))Text(if(state.automaticEnd)"无人对话将按设置自动结束；结束后恢复智能感知"else if(state.automaticListening)"手动结束对话后恢复智能感知。"else "手动结束对话后关闭麦克风。")
 if(expanded)Card(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
  AudioInputSettings(onSystemAudioEnabled=onSystemAudioEnabled);AudioOutputSettings()
  if(state.inputRecovering||state.mode=="CALL_WAITING"||state.mode in setOf("MONITORING","ACTIVE","OUTPUT_ISOLATED","OUTPUT_STOPPING"))OutlinedButton(onClick=onPause){Text(state.pauseActionLabel())}
  if(state.mode=="PAUSED")Button(onClick=onResume){Text(state.pauseActionLabel())}
  if(state.mode in setOf("ACTIVE","OUTPUT_ISOLATED")||(state.inputRecovering||state.mode=="CALL_WAITING")&&state.logicalId!=null)Button(onClick=onEnd){Text("结束当前对话")}
  if(state.mode!="OFF")OutlinedButton(onClick=onStop){Text(state.stopLabel())}
 }}
}
