package cn.anran.aiassistant.direct.ui

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.strategy.*
import cn.anran.aiassistant.direct.summary.PostMeetingSettings

/** Observe only the settings that can change this surface, including external permission changes. */
@Composable
internal fun conversationPreferences(vararg prefixes:String):SharedPreferences {
    val app=LocalContext.current.applicationContext
    val prefs=remember(app){app.getSharedPreferences("settings",0)}
    val keys=prefixes.toList()
    var revision by remember(prefs,keys){mutableIntStateOf(0)}
    DisposableEffect(prefs,keys){
        val listener=SharedPreferences.OnSharedPreferenceChangeListener{_,key->
            if(key==null||key=="generation"||keys.any{key.startsWith(it)})revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }
    LifecycleResumeEffect(prefs){revision++;onPauseOrDispose{}}
    // Invalidate callers even when the same preferences instance is reused.
    @Suppress("UNUSED_EXPRESSION")
    revision
    return prefs
}

@Composable internal fun conversationBrief(route:String):String {
    val app=LocalContext.current.applicationContext
    val p=conversationPreferences("record_place","vocab:","post-meeting:","cloud_ai","audio_input_key")
    return when(route){
        "recordM"->when(p.getString("audio_input_key",InputPolicy.SYSTEM)){
            InputPolicy.SYSTEM->"自动选择设备"
            "builtin"->"手机麦克风"
            else->"已选外接设备"
        }
        "locM"->when{
            !p.getBoolean("record_place",false)->"关闭"
            SessionLocation.allowed(app)->"已开启"
            else->"需要位置权限"
        }
        "finishM"->{
            val n=meetingFeatures.count{PostMeetingSettings.auto(app,it)}
            when{
                n==0->"按需生成"
                !p.getBoolean("cloud_ai",false)->"待授权"
                else->"$n 项自动生成"
            }
        }
        "wordM"->if(VocabularySources.enabled(app,"enabled"))"已开启识别辅助" else "仅保存在本机"
        "rulesM"->{
            val repo=remember(app){StrategyRepository.get(app)}
            val revision by repo.revisions.collectAsStateWithLifecycle()
            remember(revision){
                when {
                    !repo.ruleSources().personal->"已停用"
                    else->repo.rules().count{it.layer==RuleLayer.USER}.let{if(it==0)"未添加" else "$it 条"}
                }
            }
        }
        else->""
    }
}

internal val meetingFeatures=listOf(PostMeetingSettings.MINUTES,PostMeetingSettings.TASKS,
    PostMeetingSettings.CHAPTERS,PostMeetingSettings.MAP)

@Composable internal fun ConversationSettingsPages(
    route:String,generation:Long,capture:CaptureView,canStart:Boolean,onSystemAudioEnabled:()->Unit,
    onWakeStart:()->Unit,onWakeStop:()->Unit,onListen:()->Unit,onStopSensing:()->Unit,
) = key(generation,route) {
    when(route){
        "recordM"->DeviceConversationSettings(capture,canStart,onSystemAudioEnabled,onWakeStart,onWakeStop,onListen,onStopSensing)
        "finishM"->PostMeetingOptions(standalone=true)
        "locM"->SessionLocationSettings(standalone=true)
        "mapsM"->SavedPlaces(generation)
        "rulesM"->StrategyManagement("RULES")
        "ruleSuggestionsM"->StrategyManagement("SUGGESTIONS")
        "industryM"->StrategyManagement("INDUSTRY")
        "sceneM"->StrategyManagement("SCENE")
        "wordM","vocabM","filterWordsM","emphasisM"->VocabularyPanel(generation,route)
        else->SettingNote("请返回设置，重新选择要查看的项目。")
    }
}
