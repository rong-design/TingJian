package cn.anran.aiassistant.direct.capture

import android.media.AudioManager

/** Communication mode takes precedence over an ordinary microphone interruption. */
internal fun callOccupiesInput(mode: Int): Boolean = when (mode) {
    AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_CALL_SCREENING,
    AudioManager.MODE_CALL_REDIRECT, AudioManager.MODE_COMMUNICATION_REDIRECT -> true
    else -> false
}

internal const val CALL_WAITING_MESSAGE = "录音中断，等待通话结束"

internal const val INPUT_WAITING_MESSAGE = "采集已中断，等待麦克风释放"
internal enum class CallReturn { WAIT, RESUME }

internal class CallRecovery(
    val context: InputRecoveryContext,
    val epoch: Long,
    private val interruptedAt: Long,
    confirmed: Boolean
) {
    @Volatile var witnessed = confirmed
        private set
    @Volatile var waitingForOtherApp = !confirmed
        private set
    private var normalSince: Long? = null
    private var nextProbeAt = interruptedAt
    private var sawExternalRecorder = false
    private var silenceDelayMs = 3000L
    private var attempts = 0

    @Volatile var rejectedInputs: Set<String> = emptySet()
        private set

    @Synchronized fun rejectBluetoothRead(key: String, code: Int, normalAndUnsilenced: Boolean) {
        if (normalAndUnsilenced && BluetoothMicPolicy.isBluetooth(key) && code in setOf(0, -1, -3, -6)) {
            rejectedInputs = rejectedInputs + key
        }
    }

    @Synchronized fun beginProbe() { attempts++ }

    @Synchronized fun retryAfterRelease(): Boolean {
        normalSince = null
        return attempts < 2
    }

    /** Some devices omit competing applications from the recording configuration list. */
    @Synchronized fun stillSilenced(now: Long) {
        normalSince = null
        waitingForOtherApp = true
        nextProbeAt = now + silenceDelayMs
        silenceDelayMs = minOf(30_000L, silenceDelayMs * 2)
        attempts = 0
    }

    @Synchronized fun observe(mode: Int, now: Long, otherRecorderActive: Boolean = false): CallReturn {
        if (callOccupiesInput(mode)) {
            witnessed = true
            waitingForOtherApp = false
            attempts = 0
            nextProbeAt = now
            silenceDelayMs = 3000L
        }
        if (mode == AudioManager.MODE_NORMAL) {
            if (otherRecorderActive) waitingForOtherApp = true
            else if (sawExternalRecorder) nextProbeAt = now
            sawExternalRecorder = otherRecorderActive
        } else sawExternalRecorder = false
        if (mode != AudioManager.MODE_NORMAL || otherRecorderActive) {
            normalSince = null
            return CallReturn.WAIT
        }
        val since = normalSince ?: now.also { normalSince = it }
        return if (now >= nextProbeAt && now - since >= 1200) CallReturn.RESUME else CallReturn.WAIT
    }

    @Synchronized fun nearProbe(now: Long) = normalSince != null && nextProbeAt - now <= 1200
}
