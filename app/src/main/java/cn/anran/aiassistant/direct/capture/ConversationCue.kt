package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ConversationCuePhase {
    START, END;

    fun matches(capture: CaptureView, recording: String): Boolean =
        capture.automaticListening && !capture.inputRecovering && when (this) {
            START -> capture.mode == "ACTIVE" && capture.sessionId == recording
            END -> capture.mode == "MONITORING" && capture.sessionId == null
        }
}

internal object ConversationCueAudio {
    const val GAIN = 0.36f

    fun asset(phase: ConversationCuePhase): String = when (phase) {
        ConversationCuePhase.START -> "conversation-cues/codex-notification.wav"
        ConversationCuePhase.END -> "conversation-cues/codex-classic.wav"
    }

    fun load(context: Context, phase: ConversationCuePhase): OutputPcm =
        context.assets.open(asset(phase)).use { OutputPcmCodec.wave(it.readBytes()) }
}

/** Feedback is optional audio on the current headset, independent of microphone capture. */
internal object ConversationCue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val latest = AtomicLong()
    private val status = MutableStateFlow<Result?>(null)
    val recent = status.asStateFlow()

    data class Result(val generation: Long, val phase: ConversationCuePhase, val detail: String)

    class Ticket internal constructor(
        val app: Context, val owner: String, val recording: String, val phase: ConversationCuePhase,
        val generation: Long, val at: Long, val sequence: Long, val device: CueOutputSelection,
    )

    fun prepare(context: Context, owner: String, recording: String, phase: ConversationCuePhase, generation: Long): Ticket? {
        val sequence = latest.incrementAndGet()
        if (OperationGate.busy) return null
        val registry = AudioDeviceState.currentRegistry()
        val device = runCatching { registry?.conversationCueSelection(generation) }.getOrNull() ?: run {
            if (runCatching { context.getSharedPreferences("settings", 0).getBoolean("start_cue_enabled", true) }.getOrDefault(false))
                status.value = Result(generation, phase, "切换对话时没有可用的已选耳机")
            return null
        }
        return Ticket(context.applicationContext, owner, recording, phase, generation, SystemClock.elapsedRealtime(),
            sequence, device)
    }

    fun offer(context: Context, owner: String, recording: String, phase: ConversationCuePhase, generation: Long) {
        prepare(context, owner, recording, phase, generation)?.let(::play)
    }

    fun play(ticket: Ticket) {
        scope.launch {
            try { playIfCurrent(ticket) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { publish(ticket, "播放设备未准备好") }
        }
    }

    private suspend fun playIfCurrent(ticket: Ticket) {
        val app = ticket.app
        val prefs = app.getSharedPreferences("settings", 0)
        val expiresAt = ticket.at + 5_000
        var audioStarted = false
        fun current() = latest.get() == ticket.sequence && !OperationGate.busy &&
            prefs.getBoolean("start_cue_enabled", true) && prefs.getLong("generation", 0) == ticket.generation &&
            CaptureStatus.service.get() == ticket.owner && CaptureStatus.owner.get() == ticket.owner &&
            ticket.phase.matches(CaptureStatus.state.value, ticket.recording) &&
            (audioStarted || SystemClock.elapsedRealtime() < expiresAt)

        if (!current()) {
            if (prefs.getBoolean("start_cue_enabled", true) && prefs.getLong("generation", 0) == ticket.generation)
                publish(ticket, "对话状态已变化")
            return
        }
        val devices = AudioDeviceState.currentRegistry() ?: return publish(ticket, "播放设备未准备好")
        if (!NativeOutputPlayer.systemAllows(app, true)) return publish(ticket, "媒体音量、勿扰或通话状态禁止播放")
        val route = runCatching { devices.targetConversationCue(ticket.generation, ticket.device) }.getOrNull()
            ?: return publish(ticket, "原先选中的耳机已变化")
        val pcm = ConversationCueAudio.load(app, ticket.phase)
        val spec = OutputSpec(kind = OutputKind.START_CUE, recording = ticket.recording, generation = ticket.generation,
                configRevision = StrategyRepository.get(app).revisions.value, requestedAt = ticket.at,
                expiresAt = expiresAt, priority = 10)
        val broker = OutputIsolation.broker
        var lastFailure = "播放通道忙"
        while (current() && devices.current(route, ticket.generation)) {
            val lease = broker.conversationCue(spec, ticket.owner, ::current)
            if (lease == null) {
                delay(40)
                continue
            }
            var player: NativeOutputPlayer? = null
            var released = false
            try {
                player = NativeOutputPlayer(app, lease)
                player.play(pcm, privateOnly = true, preparedRoute = route,
                    onAudioStarted = { audioStarted = true }, valid = ::current)
                publish(ticket, "已通过已选耳机播放")
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lastFailure = when (lease.failure ?: failure.message) {
                    "AUDIO_FOCUS_DENIED", "AUDIO_FOCUS_LOST" -> "系统音频焦点不可用"
                    "OUTPUT_ROUTE_LOST", "OUTPUT_ROUTE_CHANGED", "OUTPUT_ROUTE_NOT_CONFIRMED", "OUTPUT_ROUTE_REFUSED" -> "耳机实际输出未通过核对"
                    else -> "播放设备未准备好"
                }
                if (!lease.cancelled) lease.cancel("CONVERSATION_CUE_NOT_COMPLETED")
            } finally {
                released = runCatching { player?.close() ?: true }.getOrDefault(false)
                lease.complete(released)
            }
            if (!released || audioStarted || lastFailure == "耳机实际输出未通过核对") break
            delay(120)
        }
        publish(ticket, lastFailure)
    }

    private fun publish(ticket: Ticket, detail: String) {
        if (latest.get() == ticket.sequence) status.value = Result(ticket.generation, ticket.phase, detail)
    }
}
