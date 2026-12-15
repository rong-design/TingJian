package cn.anran.aiassistant.direct.ui
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.capture.*

@Composable fun StartCueSettings(){
 val context=LocalContext.current;val prefs=remember{context.getSharedPreferences("settings",0)}
 var enabled by remember{mutableStateOf(prefs.getBoolean("start_cue_enabled",true))}
 SettingsToggle("对话开始与结束提示音","智能感知开启时，通过选中的已连接耳机各提示一声。",enabled){
  enabled=it;prefs.edit().putBoolean("start_cue_enabled",it).apply()
  if(!it)OutputIsolation.broker.cancelAll("START_CUE_DISABLED",OutputKind.START_CUE)
 }
}
