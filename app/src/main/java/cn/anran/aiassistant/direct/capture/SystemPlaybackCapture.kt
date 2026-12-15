package cn.anran.aiassistant.direct.capture

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi

internal enum class SystemAudioState { OFF, DENIED, READY, RECORDING, UNAVAILABLE }

/** Monitoring can become a conversation while the dialog is open, until capture ends that turn. */
internal fun matchesSystemAudioRequest(
    requestedVersion: Long,
    currentVersion: Long,
    requestedLogicalId: String?,
    currentLogicalId: String?,
): Boolean = requestedVersion == currentVersion &&
    (requestedLogicalId == null || requestedLogicalId == currentLogicalId)

/** A user-approved, non-persistent playback source owned by the active capture service. */
internal class SystemPlaybackCapture(private val context: Context, private val changed: (SystemAudioState) -> Unit) {
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var input: AudioRecord? = null
    private var generation: Long? = null
    private val frame = ShortArray(320)
    private val alignment = SystemPlaybackAlignment(frame.size)
    private var voiceDetector: AndroidVad? = null

    @Synchronized fun authorized(generation: Long) = projection != null && this.generation == generation

    @Synchronized fun grant(result: Intent, generation: Long) {
        close()
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        val approved = requireNotNull(manager.getMediaProjection(Activity.RESULT_OK, result))
        projection = approved
        try {
            val observer = object : MediaProjection.Callback() {
                override fun onStop() = synchronized(this@SystemPlaybackCapture) {
                    if (projection === approved) close(SystemAudioState.UNAVAILABLE, stopProjection = false)
                }
            }
            callback = observer
            approved.registerCallback(observer, Handler(Looper.getMainLooper()))
            this.generation = generation
            changed(SystemAudioState.READY)
        } catch (failure: Exception) {
            close(SystemAudioState.UNAVAILABLE)
            throw failure
        }
    }

    @Synchronized fun mix(microphone: ShortArray): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val active = projection ?: return false
        return try {
            val reader = input
            if (reader == null) {
                open(active)
                return false
            }
            val count = reader.read(alignment.buffer, 0, alignment.readLimit, AudioRecord.READ_NON_BLOCKING)
            check(count >= 0)
            val available = alignment.place(count, frame)
            SystemAudioMix.add(microphone, frame, available)
            frame.fill(0, available)
            runCatching { voiceDetector?.isSpeech(frame) == true }.getOrDefault(false)
        } catch (_: Exception) {
            close(SystemAudioState.UNAVAILABLE)
            false
        }
    }

    @SuppressLint("MissingPermission")
    @RequiresApi(29)
    private fun open(approved: MediaProjection) {
        val config = AudioPlaybackCaptureConfiguration.Builder(approved)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(context.applicationInfo.uid)
            .build()
        val format = AudioFormat.Builder().setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setSampleRate(16000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(maxOf(minimum, 1920))
            .setAudioPlaybackCaptureConfig(config).build().also { reader ->
                input = reader
                check(reader.state == AudioRecord.STATE_INITIALIZED)
                reader.startRecording()
                check(reader.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                voiceDetector = runCatching { AndroidVad() }.getOrNull()
                changed(SystemAudioState.RECORDING)
            }
    }

    @Synchronized fun idle() {
        releaseInput()
        if (projection != null) changed(SystemAudioState.READY)
    }

    @Synchronized fun close(state: SystemAudioState = SystemAudioState.OFF, stopProjection: Boolean = true) {
        releaseInput()
        val old = projection
        projection = null
        generation = null
        callback?.let { runCatching { old?.unregisterCallback(it) } }
        callback = null
        if (stopProjection) runCatching { old?.stop() }
        changed(state)
    }

    private fun releaseInput() {
        alignment.reset()
        voiceDetector?.let { runCatching { it.close() } }
        voiceDetector = null
        val old = input ?: return
        input = null
        runCatching { old.stop() }
        runCatching { old.release() }
    }
}
