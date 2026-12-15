package cn.anran.aiassistant.direct.identity

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.liveAuditionRecording
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit sample audition shares the running mic lease and uses the selected reminder output. */
internal object DetailVoiceAudition {
    data class State(val sourceId: String? = null, val preparing: Boolean = false,
                     val playing: Boolean = false, val error: String? = null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activity = MutableStateFlow(State())
    val state = activity.asStateFlow()
    private var job: Job? = null
    @Volatile private var activeLease: OutputLease? = null

    @Synchronized fun stop(sourceId: String) {
        if (state.value.sourceId != sourceId) return
        stopAll()
    }

    @Synchronized fun stopAll() {
        job?.cancel()
        activeLease?.cancel("AUDITION_STOPPED")
        activity.value = State()
    }

    @Synchronized fun play(context: Context, clip: VoiceSuggestions.DetailClip) {
        if (job?.isCompleted == false) return
        val app = context.applicationContext
        val epoch = OperationGate.epoch.get()
        val id = clip.auditionId
        val recording = liveAuditionRecording(CaptureStatus.state.value)
        val owner = CaptureStatus.owner.get()
        val generation = clip.generation
        val devices = AudioDeviceState.get(app)
        // Capture route choice before scheduling potentially slow PCM validation. Never switch to speaker on loss.
        val route = runCatching { devices.targetReminder(generation) }.getOrElse {
            activity.value = State(id, error = "所选提醒输出当前不可用，请检查耳机或在提醒输出中选择设备")
            return
        }
        val settings = app.getSharedPreferences("settings", 0)
        fun sameCapture() = if (recording == null) LocalPlayback.micQuiet() else
            owner != null && CaptureStatus.owner.get() == owner && liveAuditionRecording(CaptureStatus.state.value) == recording
        LocalPlayback.interrupt()
        val interruption = LocalPlayback.interruptions.value
        activity.value = State(id, preparing = true)
        job = scope.launch {
            var player: NativeOutputPlayer? = null
            var lease: OutputLease? = null
            var exposure: SampleAuditionExposure.Window? = null
            var pcm: ByteArray? = null
            var failure: String? = null
            try {
                fun current() = isActive && !OperationGate.busy && OperationGate.epoch.get() == epoch &&
                    settings.getLong("generation", 0) == generation && LocalPlayback.interruptions.value == interruption &&
                    sameCapture() && devices.current(route, generation)
                check(current() && !MaintenanceLedger.pending(app)) { "录音状态或输出设备已变化，请重新试听" }
                val now = SystemClock.elapsedRealtime()
                val spec = OutputSpec(kind = OutputKind.AUDITION, recording = recording ?: "detail-audition",
                    generation = generation, configRevision = 1, requestedAt = now, expiresAt = now + 8_000, priority = 0)
                val permit = OutputIsolation.broker.audition(spec, owner, ::current) ?: error("当前无法开始试听，请稍后重试")
                lease = permit
                activeLease = permit
                val store = LocalStore.get(app)
                val source = requireNotNull(store.recordings().find(clip.source.row.recordingId))
                val bytes = VoiceIdentity.readPcm(app, source, clip.window.start, clip.window.end, reviewLive = true)
                pcm = bytes
                check(TosSigning.hash(bytes) == clip.hash && VoiceSuggestions.detailSourceCurrent(app, clip)) { "原音或人物归属已变化，请重新选择" }
                check(current() && NativeOutputPlayer.systemAllows(app, true)) { "当前通话、媒体音量或勿扰设置不允许试听" }
                var lastChecked = 0L
                fun valid(): Boolean {
                    if (!current()) return false
                    val time = SystemClock.elapsedRealtime()
                    if (time - lastChecked < 250) return true
                    if (!VoiceSuggestions.detailSourceCurrent(app, clip)) return false
                    lastChecked = time
                    return true
                }
                player = NativeOutputPlayer(app, permit)
                player.playSample(bytes, route, prepareAudition = {
                    if (recording != null) exposure = SampleAuditionExposure.open(app, requireNotNull(store.recordings().find(recording)), generation)
                }, onAudioStarted = { if (isActive) activity.value = State(id, playing = true) }, valid = ::valid)
            } catch (e: Exception) {
                failure = if (e.message?.any { it in '\u4e00'..'\u9fff' } == true) e.message
                    else "试听已停止，请确认所选输出设备、媒体音量及原音状态"
            } finally {
                pcm?.fill(0)
                val released = runCatching { player?.close() ?: true }.getOrDefault(false)
                lease?.complete(released)
                activeLease = null
                if (released) exposure?.let(SampleAuditionExposure::released)
                else failure = "未确认播放设备已停止，暂不能重新试听"
                if (isActive) activity.value = State(id, error = failure)
            }
        }
    }
}
