package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode
import cn.anran.aiassistant.direct.strategy.VoiceAuditionStatus
import cn.anran.aiassistant.direct.strategy.VoiceOutputAudition
import cn.anran.aiassistant.direct.strategy.liveAuditionRecording

private enum class DeviceSetting(val title:String) {
    PRE_ROLL("保留开口前的声音"), SILENCE("安静多久后结束"), ROTATION("长录音分段"),
    TONE("提示音"), MEDIA("耳机按键"), WAKE("小听与语音唤醒")
}

internal fun silenceTime(seconds:Long)=if(seconds>0&&seconds%60==0L)"${seconds/60} 分钟" else "$seconds 秒"

internal fun CaptureView.sensingSwitchEnabled(canStart:Boolean)=
    !inputRecovering&&!waitingForInputRelease&&logicalId==null&&pausedEndLogical==null&&
        ((mode=="OFF"&&canStart)||mode=="MONITORING")

@Composable internal fun DeviceConversationSettings(
    capture:CaptureView,canStart:Boolean,onSystemAudioEnabled:()->Unit,onWakeStart:()->Unit,
    onWakeStop:()->Unit,onListen:()->Unit,onStopSensing:()->Unit,
) {
    val nav=LocalSettingsNav.current
    val prefs=conversationPreferences("pre_roll_seconds","rules_haptic","silence_ms",
        "recording_rotation_minutes","start_cue_enabled","reminder_media_feedback")
    val preRoll=prefs.getInt("pre_roll_seconds",2).coerceIn(0,5)
    val haptics=prefs.getBoolean("rules_haptic",false)
    var setting by rememberSaveable{mutableStateOf<DeviceSetting?>(null)}
    var audition by remember{mutableStateOf(false)}
    val silence=SilenceSettingsPolicy.normalized(prefs.getLong("silence_ms",SilenceSettingsPolicy.DEFAULT_MS))/1000
    val rotation=RotationPolicy.minutes(prefs.getInt("recording_rotation_minutes",RotationPolicy.DEFAULT_MINUTES))
    val sensing=capture.mode=="MONITORING"||capture.automaticListening
    val available=capture.sensingSwitchEnabled(canStart)
    SettingGroup("收音与提醒"){
        AudioInputSettings(settingsRow=true,onSystemAudioEnabled=onSystemAudioEnabled)
        AudioOutputSettings(settingsRow=true)
        SettingRow("提示音",if(prefs.getBoolean("start_cue_enabled",true))"默认" else "关闭",Icons.Outlined.GraphicEq){
            setting=DeviceSetting.TONE
        }
        SettingRow("位置记录",conversationBrief("locM"),JournalIcons["MapPin"]){nav.open("locM")}
    }
    SettingGroup("智能感知"){
        SettingsToggle("听到讲话时开始对话",when{
            !available&&capture.logicalId!=null->"对话进行中。暂停和结束请点顶部录音条。"
            !available->capture.captureLabel()
            sensing&&capture.receiving->"等你开口。自动结束后继续感知。"
            sensing->"正在等待麦克风"
            else->""
        },sensing,Icons.Outlined.GraphicEq,enabled=available){enabled->
            val actual=CaptureStatus.state.value
            if(actual.mode==capture.mode&&actual.sensingSwitchEnabled(canStart)){
                if(enabled)onListen() else onStopSensing()
            }
        }
        SettingRow(DeviceSetting.PRE_ROLL.title,if(preRoll==0)"关闭" else "$preRoll 秒",Icons.Outlined.History){setting=DeviceSetting.PRE_ROLL}
        SettingRow(DeviceSetting.SILENCE.title,silenceTime(silence),Icons.Outlined.Schedule){setting=DeviceSetting.SILENCE}
    }
    capture.error?.takeIf{it.isNotBlank()}?.let{SettingHint("录音需要处理",it,Icons.Outlined.MicOff,warm=true)}
    SettingGroup("更多"){
        SettingRow(DeviceSetting.ROTATION.title,"$rotation 分钟",Icons.Outlined.ContentCut){setting=DeviceSetting.ROTATION}
        SettingRow("耳机按键",if(prefs.getBoolean("reminder_media_feedback",false))"播报时反馈" else "关闭",Icons.Outlined.Headphones){setting=DeviceSetting.MEDIA}
        SettingsToggle("提醒时振动","",haptics,JournalIcons["Vibrate"]){
            prefs.edit().putBoolean("rules_haptic",it).apply()
        }
        SettingRow("小听与语音唤醒",when{
            CloudOnlyVoiceMode.enabled->"查看支持情况"
            capture.wakeUnavailable->"暂不可用"
            capture.wakeReady->"已就绪"
            else->"查看设置"
        },JournalIcons["MicVocal"]){setting=DeviceSetting.WAKE}
    }
    setting?.let{option->
        WorkbenchBottomPanel(option.title,onClose={setting=null}){
            when(option){
                DeviceSetting.PRE_ROLL->{
                    SettingNote("感知时在本机回看 5 秒。开场后只保留你选择的长度，开启云端转写时也会发送这段声音。下次启动录音时生效。")
                    listOf(0,2,5,preRoll).distinct().sorted().forEach{seconds->
                        RadioOption(if(seconds==0)"关闭" else "$seconds 秒",preRoll==seconds){
                            prefs.edit().putInt("pre_roll_seconds",seconds).apply()
                            setting=null
                        }
                    }
                }
                DeviceSetting.SILENCE->SilenceTimeoutSettings()
                DeviceSetting.ROTATION->RecordingRotationSettings()
                DeviceSetting.MEDIA->MediaFeedbackSettings()
                DeviceSetting.TONE->{
                    StartCueSettings()
                    SettingRow("试听提示音","开始 · 默认    结束 · 经典",Icons.Outlined.PlayCircleOutline){audition=true}
                    val cue by ConversationCue.recent.collectAsStateWithLifecycle()
                    cue?.takeIf{it.generation==prefs.getLong("generation",0)}?.let{
                        val phase=if(it.phase==ConversationCuePhase.START)"开始" else "结束"
                        SettingNote("最近一次${phase}提示音 · ${it.detail}")
                    }
                    if(audition)ConversationCueAudition(capture){audition=false}
                }
                DeviceSetting.WAKE->if(CloudOnlyVoiceMode.enabled){
                    SettingHint("当前版本不支持唤醒词","智能感知在本机判断是否有人讲话。你也可以在对话页直接开始录音。",Icons.Outlined.KeyboardVoice)
                }else LocalWakeSettings(capture,canStart,onWakeStart,onWakeStop)
            }
        }
    }
}

@Composable
private fun ConversationCueAudition(capture: CaptureView, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val registry = remember(context) { AudioDeviceState.get(context) }
    val devices by registry.state.collectAsState()
    val player by VoiceOutputAudition.state.collectAsState()
    var requested by remember { mutableStateOf(false) }
    val busy = player == VoiceAuditionStatus.PREPARING || player == VoiceAuditionStatus.PLAYING
    val connected = remember(devices) { runCatching { registry.conversationCueSelection(devices.generation) }.isSuccess }
    val available = !capture.inputRecovering &&
        (capture.mode in setOf("OFF", "PAUSED") || liveAuditionRecording(capture) != null)
    fun play(phase: ConversationCuePhase) {
        requested = true
        VoiceOutputAudition.play(context, devices.generation, phase)
    }
    DisposableEffect(Unit) { onDispose { if (requested) VoiceOutputAudition.stop() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("试听提示音") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(when {
                    player == VoiceAuditionStatus.RELEASE_UNCONFIRMED -> "播放设备尚未释放，请保存录音后重新打开听见。"
                    !connected -> "请连接并选择耳机。"
                    !available -> "当前状态无法试听，可暂停智能感知或在对话中试听。"
                    player == VoiceAuditionStatus.PREPARING -> "正在连接耳机…"
                    player == VoiceAuditionStatus.PLAYING -> "正在试听"
                    requested && player == VoiceAuditionStatus.ROUTE_UNAVAILABLE -> "耳机连接已变化，请重新试听。"
                    requested && player == VoiceAuditionStatus.UNAVAILABLE -> "试听未完成，请检查媒体音量和勿扰设置。"
                    else -> "使用已连接耳机试听进入和结束对话的声音。"
                })
                val enabled = connected && available && !busy && player != VoiceAuditionStatus.RELEASE_UNCONFIRMED
                TextButton(enabled = enabled, onClick = { play(ConversationCuePhase.START) }) { Text("进入对话 · 默认") }
                TextButton(enabled = enabled, onClick = { play(ConversationCuePhase.END) }) { Text("结束对话 · 经典") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
