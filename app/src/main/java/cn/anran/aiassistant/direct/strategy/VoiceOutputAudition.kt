package cn.anran.aiassistant.direct.strategy

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.AudioDeviceState
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.CaptureView
import cn.anran.aiassistant.direct.capture.ConversationCueAudio
import cn.anran.aiassistant.direct.capture.ConversationCuePhase
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.capture.NativeOutputPlayer
import cn.anran.aiassistant.direct.capture.OutputIsolation
import cn.anran.aiassistant.direct.capture.OutputKind
import cn.anran.aiassistant.direct.capture.OutputLease
import cn.anran.aiassistant.direct.capture.OutputSpec
import cn.anran.aiassistant.direct.capture.SampleAuditionExposure
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class VoiceAuditionStatus { READY, PREPARING, PLAYING, UNAVAILABLE, ROUTE_UNAVAILABLE, RELEASE_UNCONFIRMED }

internal fun liveAuditionRecording(capture: CaptureView): String? =
    capture.sessionId?.takeIf {
        it.isNotBlank() && capture.mode == "ACTIVE" && capture.receiving && !capture.inputRecovering
    }

internal fun auditionResult(success:Boolean,active:Boolean,failure:String?,released:Boolean=true):VoiceAuditionStatus = when {
    !released -> VoiceAuditionStatus.RELEASE_UNCONFIRMED
    !active || failure=="AUDITION_STOPPED" -> VoiceAuditionStatus.READY
    failure in setOf("OUTPUT_ROUTE_REFUSED","OUTPUT_ROUTE_NOT_CONFIRMED","OUTPUT_ROUTE_LOST","OUTPUT_ROUTE_CHANGED") -> VoiceAuditionStatus.ROUTE_UNAVAILABLE
    success && failure==null -> VoiceAuditionStatus.READY
    else -> VoiceAuditionStatus.UNAVAILABLE
}

internal object VoiceOutputAudition {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val status = MutableStateFlow(VoiceAuditionStatus.READY)
    val state = status.asStateFlow()
    private var job: Job? = null

    @Synchronized
    fun play(context: Context, generation: Long, cue: ConversationCuePhase? = null) {
        if (job?.isCompleted == false || status.value == VoiceAuditionStatus.RELEASE_UNCONFIRMED) return
        val app = context.applicationContext
        val devices = AudioDeviceState.get(app)
        val recording = liveAuditionRecording(CaptureStatus.state.value)
        val captureOwner = if (recording == null) null else CaptureStatus.owner.get()
        fun sameCapture() = if (recording == null) LocalPlayback.micQuiet() else
            captureOwner != null && captureOwner == CaptureStatus.owner.get() &&
                liveAuditionRecording(CaptureStatus.state.value) == recording
        val route = runCatching {
            if (cue == null) devices.targetReminder(generation)
            else devices.targetConversationCue(generation, devices.conversationCueSelection(generation))
        }.getOrElse {
            status.value = if (cue == null) VoiceAuditionStatus.UNAVAILABLE else VoiceAuditionStatus.ROUTE_UNAVAILABLE
            return
        }
        val now = SystemClock.elapsedRealtime()
        val spec = OutputSpec(
            kind = OutputKind.AUDITION,
            recording = recording ?: "local-audition",
            generation = generation,
            configRevision = 1,
            requestedAt = now,
            expiresAt = now + 8_000,
            priority = 0,
        )
        status.value = VoiceAuditionStatus.PREPARING
        val submitted = scope.launch {
            val broker = OutputIsolation.broker
            var lease: OutputLease? = null
            var player: NativeOutputPlayer? = null
            var exposure: SampleAuditionExposure.Window? = null
            var success = false
            try {
                fun valid(): Boolean =
                    isActive && lease?.cancelled != true && !OperationGate.busy &&
                        !MaintenanceLedger.pending(app) && sameCapture() &&
                        NativeOutputPlayer.systemAllows(app, true) && devices.current(route, generation)

                check(valid())
                lease = broker.audition(spec, captureOwner, ::sameCapture) ?: error("AUDITION_BUSY")
                LocalPlayback.interrupt()
                val pcm = if (cue == null) OfflineChineseSpeech.audition(app.assets) else ConversationCueAudio.load(app, cue)
                check(SystemClock.elapsedRealtime() < spec.expiresAt)
                player = NativeOutputPlayer(app, lease)
                player.play(
                    pcm, true, preparedRoute = route,
                    onAudioStarted = { status.value = VoiceAuditionStatus.PLAYING }, cuePreview = cue != null,
                    prepareAudition = {
                        if (recording != null) {
                            val part = requireNotNull(LocalStore.get(app).recordings().find(recording))
                            exposure = SampleAuditionExposure.open(app, part, generation)
                        }
                    }, valid = ::valid,
                )
                success = true
            } catch (_: Exception) {
                // Scope cancellation and route failures both silence the same track in finally.
            } finally {
                val released = runCatching { player?.close() ?: true }.getOrDefault(false)
                lease?.complete(released)
                if (released) exposure?.let(SampleAuditionExposure::released)
                status.value = auditionResult(success, isActive, lease?.failure, released)
            }
        }
        job = submitted
        submitted.invokeOnCompletion {
            synchronized(this) {
                if (job === submitted && status.value == VoiceAuditionStatus.PREPARING) {
                    status.value = VoiceAuditionStatus.READY
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        OutputIsolation.broker.cancelAll("AUDITION_STOPPED", OutputKind.AUDITION)
    }
}
