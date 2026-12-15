package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.identity.CloudTestSeed
import cn.anran.aiassistant.direct.maintenance.*
import kotlinx.coroutines.*

@Composable internal fun FirstInstallPanel(restore:RestoreStatus,clear:ClearStatus,onReady:()->Unit){
 val app=LocalContext.current.applicationContext
 val scope=rememberCoroutineScope()
 var busy by remember{mutableStateOf(false)}
 var failure by remember{mutableStateOf(false)}
 Surface(Modifier.fillMaxSize()){
  Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
   verticalArrangement=Arrangement.spacedBy(12.dp)){
   Text("开始使用听见",style=MaterialTheme.typography.headlineSmall)
   when{
    clear.busy||clear.pending->ClearProgressPanel(clear)
    restore.busy||restore.pending||restore.review!=null->RestoreProgressPanel(restore)
    busy->LinearProgressIndicator(Modifier.fillMaxWidth())
    else->{
     Text("使用自己的服务配置，或恢复加密备份。")
     Button(onClick={
      if(!busy){
       busy=true
       scope.launch{
        try{withContext(Dispatchers.IO){CloudTestSeed.choosePreset(app)};onReady()}
        catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){failure=true}
        finally{busy=false}
       }
      }
     }){Text("开始使用")}
     if(failure)Text("初始化失败，请检查可用空间后重试。")
     HorizontalDivider()
     RestoreSettings()
    }
   }
  }
 }
}
