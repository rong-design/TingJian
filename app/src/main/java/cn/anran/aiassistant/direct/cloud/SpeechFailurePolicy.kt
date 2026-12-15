package cn.anran.aiassistant.direct.cloud

internal enum class SpeechRecovery { RETRY, STOP, TRY_ANONYMOUS }

internal data class SpeechFailure(val recovery:SpeechRecovery,val message:String)

internal object SpeechFailurePolicy {
    fun transport(http:Int?):SpeechFailure = when {
        http==401||http==403 -> SpeechFailure(SpeechRecovery.STOP,"语音 Key 或实时资源未获授权（HTTP $http）")
        http==429 -> SpeechFailure(SpeechRecovery.RETRY,"语音云请求受限，稍后重试（HTTP 429）")
        http==null||http==101 -> SpeechFailure(SpeechRecovery.RETRY,"语音网络连接断开，本机继续录音")
        http==408||http in 500..599 -> SpeechFailure(SpeechRecovery.RETRY,"语音连接暂时失败（HTTP $http）")
        else -> SpeechFailure(SpeechRecovery.STOP,"语音连接被拒绝（HTTP $http），请核对实时资源和配置")
    }

    fun provider(code:Long,initializing:Boolean,hasVoiceRoster:Boolean,hasHints:Boolean=false):SpeechFailure {
        val suffix="（代码 $code）"
        return when(code) {
            // A generic invalid-parameter code cannot identify a rejected roster when
            // optional vocabulary was supplied. Never drop names to probe that case.
            45000001L -> if(initializing&&hasVoiceRoster&&!hasHints)
                SpeechFailure(SpeechRecovery.TRY_ANONYMOUS,"带声纹名单的初始化被拒绝，尝试匿名转写$suffix")
            else SpeechFailure(SpeechRecovery.STOP,"语音识别参数有误或连接冲突$suffix")
            45000002L -> SpeechFailure(SpeechRecovery.STOP,"语音云未收到可识别的音频$suffix")
            45000151L -> SpeechFailure(SpeechRecovery.STOP,"语音云无法读取音频格式$suffix")
            45000081L,45000091L -> SpeechFailure(SpeechRecovery.RETRY,"语音流已超时或结束，准备重新连接$suffix")
            55000000L,55000001L,55000031L,55001010L ->
                SpeechFailure(SpeechRecovery.RETRY,"语音云暂时无法继续识别，稍后重试$suffix")
            else -> SpeechFailure(SpeechRecovery.STOP,"语音服务拒绝请求$suffix，请核对资源及授权")
        }
    }
}
