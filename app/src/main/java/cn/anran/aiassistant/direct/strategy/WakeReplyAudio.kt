package cn.anran.aiassistant.direct.strategy

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.AudioDeviceState
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.NativeOutputPlayer
import cn.anran.aiassistant.direct.capture.MeetingReplyCapture
import cn.anran.aiassistant.direct.capture.MeetingEchoReference
import cn.anran.aiassistant.direct.capture.OutputIsolation
import cn.anran.aiassistant.direct.capture.OutputKind
import cn.anran.aiassistant.direct.capture.OutputLease
import cn.anran.aiassistant.direct.capture.OutputPcm
import cn.anran.aiassistant.direct.capture.OutputPolicy
import cn.anran.aiassistant.direct.capture.OutputRoutePolicy
import cn.anran.aiassistant.direct.capture.OutputSpec
import cn.anran.aiassistant.direct.capture.SampleAuditionExposure
import cn.anran.aiassistant.direct.capture.WakeReplyWindow
import cn.anran.aiassistant.direct.cloud.WakeQuestionDispatch
import cn.anran.aiassistant.direct.data.LocalStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class WakeReplyAudioState { PREPARING, PLAYING, COMPLETE, TEXT_ONLY, INTERRUPTED }

internal fun wakeReplyDelivery(completed: Boolean, began: Boolean, released: Boolean) = when {
    !released -> WakeReplyAudioState.INTERRUPTED
    completed -> WakeReplyAudioState.COMPLETE
    began -> WakeReplyAudioState.INTERRUPTED
    else -> WakeReplyAudioState.TEXT_ONLY
}

/** A standalone reply shares the already open microphone owner without entering meeting history. */
internal object WakeReplyAudio {
    private const val FIRST_PHRASE_MS = 15_000L
    private val mask = AtomicReference<WakeReplyWindow?>()

    fun exclusion(owner: String): WakeReplyWindow? = mask.get()?.takeIf { it.owner == owner }

    fun play(context: Context, owner: String, generation: Long, answer: String, permit: WakeQuestionDispatch.Permit,
             eligible: () -> Boolean, onPhase: (WakeReplyAudioState) -> Unit): WakeReplyAudioState =
        playVoice(context, owner, generation, answer, permit, eligible, null, onPhase = onPhase)

    fun acknowledge(context: Context, owner: String, generation: Long, permit: WakeQuestionDispatch.Permit,
                    eligible: () -> Boolean): WakeReplyAudioState =
        playVoice(context, owner, generation, null, permit, eligible, null) {}

    fun playMeeting(context: Context, owner: String, generation: Long, answer: String, permit: WakeQuestionDispatch.Permit,
                    eligible: () -> Boolean, capture: MeetingReplyCapture): WakeReplyAudioState =
        playVoice(context, owner, generation, answer, permit, eligible, capture) {}

    fun playStream(context: Context, owner: String, generation: Long, stream: WakeReplySentences, permit: WakeQuestionDispatch.Permit,
                   eligible: () -> Boolean, meeting: MeetingReplyCapture? = null, recording: String? = null,
                   verifyPhrase: (() -> Unit)? = null,
                   onPhase: (WakeReplyAudioState) -> Unit): WakeReplyAudioState {
        require((meeting == null) == (recording == null))
        fun current() = !stream.cancelled && eligible()
        var observePlayback: () -> Unit = {}
        val sentences = stream.sentences(onIdle = { observePlayback() }, eligible = ::current).iterator()
        if (!sentences.hasNext()) return WakeReplyAudioState.TEXT_ONLY
        return playVoice(context, owner, generation, null, permit, ::current, meeting, sentences.asSequence(),
            provisionalRecording = recording, verifyPhrase = verifyPhrase,
            observeWhileWaiting = { observePlayback = it }, onPhase = onPhase)
    }

    private fun playVoice(context: Context, owner: String, generation: Long, answer: String?,
                          permit: WakeQuestionDispatch.Permit, eligible: () -> Boolean,
                          meeting: MeetingReplyCapture?,
                          sentences: Sequence<String>? = null,
                          provisionalRecording: String? = null,
                          verifyPhrase: (() -> Unit)? = null,
                          observeWhileWaiting: ((() -> Unit) -> Unit)? = null,
                          onPhase: (WakeReplyAudioState) -> Unit): WakeReplyAudioState {
        val started = SystemClock.elapsedRealtime()
        val devices = AudioDeviceState.get(context)
        fun current() = eligible() && CaptureStatus.owner.get() == owner && NativeOutputPlayer.systemAllows(context, true)
        if (!current()) return WakeReplyAudioState.TEXT_ONLY
        val route = runCatching { devices.targetReminder(generation) }.getOrElse { return WakeReplyAudioState.TEXT_ONLY }
        val endpoint = AudioDeviceState.endpoint(route.device)
        val chosenSpeaker = route.preference == OutputRoutePolicy.SPEAKER && OutputRoutePolicy.isSpeaker(endpoint)
        if (meeting != null && !chosenSpeaker && !route.privateHeadset)
            return WakeReplyAudioState.TEXT_ONLY
        if (meeting != null && chosenSpeaker) meeting.echo = MeetingEchoReference()
        var lease: OutputLease? = null
        var player: NativeOutputPlayer? = null
        var began = false
        var completed = false
        var releaseConfirmed: Boolean
        val releaseObserved = AtomicBoolean(false)
        val exposure = AtomicReference<SampleAuditionExposure.Window?>()
        fun releaseExposure() { exposure.getAndSet(null)?.let(SampleAuditionExposure::released) }
        var activeMask: WakeReplyWindow? = null
        var playbackDeadline = Long.MAX_VALUE
        fun valid() = current() && devices.current(route, generation) && lease?.cancelled != true &&
            (SystemClock.elapsedRealtime() < if (lease == null) started + FIRST_PHRASE_MS else playbackDeadline)
        try {
            onPhase(WakeReplyAudioState.PREPARING)
            fun deliver(phrases: Iterator<OutputPcm>): Boolean {
                if (!phrases.hasNext() || !valid()) return false
                val first = phrases.next()
                try {
                    val now = SystemClock.elapsedRealtime()
                    val spec = OutputSpec(kind = OutputKind.WAKE_REPLY, recording = "local-wake", generation = generation,
                        configRevision = 1, requestedAt = now, expiresAt = now + 4_000, priority = 0)
                    val granted = OutputIsolation.broker.wakeReply(spec, owner) { current() } ?: return false
                    playbackDeadline = now + OutputPolicy.WAKE_REPLY_WINDOW_MS
                    lease = granted
                    val silencing = WakeReplyWindow(owner, Long.MAX_VALUE, acknowledgement = answer == null && sentences == null, meeting = meeting,
                        privateHeadset = route.privateHeadset,
                        headsetCurrent = { devices.current(route, generation) && granted.failure?.startsWith("OUTPUT_ROUTE") != true })
                    val output = NativeOutputPlayer(context, granted, onClosed = {
                        meeting?.stopped()
                        if (releaseObserved.compareAndSet(false, true)) {
                            releaseExposure()
                            val tail = if (granted.audible) silencing.copy(through = SystemClock.elapsedRealtime() + OutputPolicy.TAIL_MS) else null
                            mask.updateAndGet { current -> if (current?.sameUnreleased(silencing) == true) tail else current }
                            // Closing can occur inside the lease abort callback. Notify the broker outside that monitor.
                            Handler(Looper.getMainLooper()).post { granted.confirmLateRelease() }
                        }
                    }).also { player = it }
                    val dispatch = WakeQuestionDispatch.app
                    dispatch.submit(permit, ::valid) {
                        dispatch.registerPlayback(permit, ::valid) {
                            granted.cancel("WAKE_REPLY_REVOKED")
                            runCatching { output.close() }
                        }
                    }
                    output.playReply(first, phrases, route, beforeAudible = {
                        // This runs under the track lease. Keep the microphone available during the muted probe.
                        check(dispatch.owns(permit) && valid())
                        mask.set(silencing)
                        activeMask = silencing
                    }, onAudioStarted = {
                        began = true
                        meeting?.started()
                        onPhase(WakeReplyAudioState.PLAYING)
                    }, valid = ::valid, meeting = meeting, preparePlayback = provisionalRecording?.let { recording ->
                        {
                            val row = requireNotNull(LocalStore.get(context).recordings().find(recording))
                            exposure.set(SampleAuditionExposure.open(context, row, generation, streamed = true))
                            verifyPhrase?.invoke()
                        }
                    }, verifyPhrase = verifyPhrase, observeWhileWaiting = observeWhileWaiting)
                    return true
                } finally { first.bytes.fill(0) }
            }
            completed = when {
                sentences != null -> OfflineChineseSpeech.reply(context.assets, sentences, ::valid, ::deliver,
                    if (chosenSpeaker) meeting?.streamedEcho?.let { it::prepared } else null)
                answer != null -> OfflineChineseSpeech.reply(context.assets, answer, ::valid, ::deliver)
                else -> deliver(listOf(OfflineChineseSpeech.wakePresence(context.assets)).iterator())
            }
        } catch (_: LinkageError) {
            // Android playback or the bundled voice runtime was unavailable.
        } catch (_: Exception) {
            // The caller already has the text and will receive the actual playback outcome.
        } finally {
            releaseConfirmed = runCatching { player?.close() ?: true }.getOrDefault(false) || releaseObserved.get()
            if (releaseConfirmed) releaseExposure()
            meeting?.echo?.let { reference ->
                if (!releaseConfirmed || lease?.cancelled == true) reference.close()
                else Handler(Looper.getMainLooper()).postDelayed({ reference.close() }, 750)
            }
            meeting?.stopped()
            lease?.complete(releaseConfirmed)
            if (!releaseConfirmed) activeMask?.let { prior ->
                mask.updateAndGet { current -> if (current?.sameUnreleased(prior) == true) current.copy(releaseFailed = true) else current }
            }
            if (!releaseConfirmed && releaseObserved.get()) {
                lease?.confirmLateRelease()
                releaseConfirmed = true
            }
        }
        return wakeReplyDelivery(completed, began, releaseConfirmed)
    }
}
