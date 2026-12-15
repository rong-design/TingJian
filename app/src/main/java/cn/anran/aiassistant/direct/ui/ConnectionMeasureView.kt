package cn.anran.aiassistant.direct.ui

import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.diagnostics.ConnectionMeasurePolicy
import kotlinx.coroutines.*

@Composable fun foregroundElapsed():Long {
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 var now by remember{mutableLongStateOf(SystemClock.elapsedRealtime())}
 LaunchedEffect(lifecycle){lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){while(isActive){now=SystemClock.elapsedRealtime();delay(1000)}}}
 return now
}
@Composable fun ConnectionMeasureView(){
 val context=LocalContext.current;val sample by DirectSpeech.get(context).measurement.collectAsState();val now=foregroundElapsed()
 val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
 val age=ConnectionMeasurePolicy.age(sample,now,generation);val visible=ConnectionMeasurePolicy.visible(sample,now,generation)
 val time=sample?.takeIf{it.generation==generation}?.wallAt?.let{java.text.DateFormat.getTimeInstance().format(java.util.Date(it))}?:"未测"
 Text("最近语音WSS建连：${if(visible)"${sample!!.durationMs} ms"else "— ms"} · $time${if(age!=null&&age>=ConnectionMeasurePolicy.VALID_MS)"（已过期）"else ""}")
 Text("仅在实际建流时测量，5分钟过期；不是服务器RTT或实时转写延迟。")
}
