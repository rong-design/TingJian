package cn.anran.aiassistant.direct.capture

internal const val START_SENSING = "开启智能对话感知"
internal const val SENSING_ACTIVE = "智能感知中"
internal const val SENSING_HINT = "正在智能感知，感知到对话后会自动记录。"
internal const val DIRECT_CONVERSATION = "直接开始对话"

internal fun CaptureView.pauseActionLabel() = when {
    mode == "MONITORING" -> "暂停智能感知"
    mode == "WAKE_STANDBY" -> "暂停小听待命"
    mode == "ACTIVE" -> "暂停录音"
    mode == "PAUSED" && pausedConversation -> "继续本次录音"
    mode == "PAUSED" && automaticListening -> "恢复智能感知"
    mode == "PAUSED" -> "恢复采集"
    else -> "暂停采集"
}

internal fun CaptureView.captureLabel(): String = when {
    mode == "CALL_WAITING" -> if (waitingForInputRelease) INPUT_WAITING_MESSAGE else CALL_WAITING_MESSAGE
    inputRecovering -> "录音设备恢复中"
    else -> when (mode) {
        "OFF" -> "感知未开启"
        "MONITORING" -> if (receiving) SENSING_ACTIVE else "等待麦克风"
        "WAKE_STANDBY" -> if (wakeReady && receiving) "小听待命中" else "正在准备小听待命"
        "ACTIVE" -> if (receiving && capturedSamples > 0) "正在录音" else "等待录音输入"
        "PAUSED" -> when {
            pausedConversation -> "录音已暂停"
            automaticListening -> "智能感知已暂停"
            else -> "采集已暂停"
        }
        "OUTPUT_ISOLATED" -> "播报中 · 录音已暂停"
        "OUTPUT_STOPPING", "STOPPING" -> "正在停止"
        "AUDIO_INTERRUPTED" -> "录音已中断"
        "ENROLLING" -> "声纹采样中"
        "ENROLL_PREPARING" -> "准备声纹采样"
        else -> "正在准备录音"
    }
}

internal fun CaptureView.stopLabel(): String = when {
    mode == "CALL_WAITING" -> "取消恢复"
    mode.startsWith("ENROLL") -> "停止声纹采样"
    (logicalId != null || pausedConversation) && automaticListening -> "结束对话并关闭感知"
    logicalId != null || pausedConversation -> "结束本次录音"
    automaticListening || mode == "MONITORING" -> "关闭智能对话感知"
    mode == "WAKE_STANDBY" -> "关闭小听待命"
    else -> "停止采集"
}
