package cn.anran.aiassistant.direct.cloud

import okhttp3.WebSocket
import okhttp3.Call
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Linearizes a one-shot connection and its outgoing packets with capture and consent changes. */
internal class WakeQuestionDispatch {
    @Volatile private var current: Permit? = null
    private var socket: WebSocket? = null
    private var textCall: Call? = null
    private var stopPlayback: (() -> Unit)? = null
    private val activeAnswer = MutableStateFlow<Permit?>(null)
    val answering = activeAnswer.asStateFlow()

    @Synchronized fun answering(permit: Permit) {
        if (current === permit) activeAnswer.value = permit
    }
    @Synchronized fun answered(permit: Permit) { activeAnswer.compareAndSet(permit, null) }
    @Synchronized fun stopAnswer(permit: Permit) {
        if (current === permit) revokeCurrent()
    }

    @Synchronized
    fun begin(onRevoke: () -> Unit = {}): Permit {
        revokeCurrent()
        return Permit(onRevoke).also { current = it }
    }

    fun owns(permit: Permit): Boolean = permit === current

    @Synchronized
    fun revoke(permit: Permit?) {
        if (permit != null && permit === current) revokeCurrent()
    }

    @Synchronized
    fun <T> configurationChange(change: () -> T): T {
        revokeCurrent()
        return change()
    }

    @Synchronized
    fun connect(permit: Permit, eligible: () -> Boolean, open: () -> WebSocket): WebSocket =
        submit(permit, eligible) { open().also { socket = it } }

    @Synchronized
    fun registerTextCall(permit: Permit, eligible: () -> Boolean, call: Call) {
        submit(permit, eligible) {
            check(textCall == null) { "WAKE_TEXT_ALREADY_SENT" }
            textCall = call
        }
    }

    @Synchronized
    fun registerPlayback(permit: Permit, eligible: () -> Boolean, cancel: () -> Unit) {
        submit(permit, eligible) {
            check(stopPlayback == null) { "WAKE_REPLY_ALREADY_PLAYING" }
            stopPlayback = cancel
        }
    }

    @Synchronized
    fun commitAnswer(permit: Permit, eligible: () -> Boolean, save: () -> Boolean): Boolean {
        if (current !== permit || !eligible()) return false
        return save()
    }

    @Synchronized
    fun <T> submit(permit: Permit, eligible: () -> Boolean, action: () -> T): T {
        if (permit !== current || !eligible()) throw IOException("WAKE_SPEECH_ACCESS_CHANGED")
        return action()
    }

    private fun revokeCurrent() {
        val prior = current
        current = null
        activeAnswer.value = null
        prior?.onRevoke?.invoke()
        val old = socket
        socket = null
        old?.cancel()
        val oldText = textCall
        textCall = null
        oldText?.cancel()
        val audio = stopPlayback
        stopPlayback = null
        audio?.invoke()
    }

    class Permit internal constructor(internal val onRevoke: () -> Unit)

    companion object { val app = WakeQuestionDispatch() }
}
