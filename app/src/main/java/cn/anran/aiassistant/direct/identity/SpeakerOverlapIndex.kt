package cn.anran.aiassistant.direct.identity

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.WaveExcerpt
import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.capture.checkedRecordingPlaybackFile
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs
import kotlin.math.exp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object SpeakerOverlapIndex {
    /** Transaction-scoped lookup: a recording's sealed index is decoded at most once. */
    class Lookup(private val store: LocalStore, private val generation: Long) {
        private val frames = mutableMapOf<String,SpeakerOverlapFrames?>()
        fun withholds(row: cn.anran.aiassistant.direct.data.Utterance): Boolean {
            if (row.recordingId !in frames) frames[row.recordingId] = store.recordings().find(row.recordingId)
                ?.let { read(store,it,generation) }
            return frames[row.recordingId]?.contradictsSingleSpeaker(row.startSample,row.endSample) == true
        }
    }

    private fun key(id: String, generation: Long) = "speaker-overlap:$generation:$id"

    private fun fingerprint(recording: Recording): String? {
        val endedAt = recording.endedAt ?: return null
        if (recording.endReason.startsWith("VOICE_SAMPLE") ||
            recording.samples !in SpeakerOverlapFrames.WINDOW.toLong()..SpeakerOverlapFrames.MAX_SAMPLES
        ) return null
        val file = File(recording.path)
        val modified = file.lastModified()
        if (modified <= 0 || file.length() != WaveHeader.bytes(0).size + recording.samples * 2) return null
        return "1:$endedAt:${recording.samples}:$modified\n"
    }

    fun read(store: LocalStore, recording: Recording, generation: Long): SpeakerOverlapFrames? {
        if (CloudOnlyVoiceMode.enabled) return null
        val stored = store.maintenance().value(key(recording.id, generation)) ?: return null
        val stamp = fingerprint(recording) ?: return null
        if (!stored.startsWith(stamp)) return null
        return SpeakerOverlapFrames.decode(stored.removePrefix(stamp), recording.samples)
    }

    fun remove(store: LocalStore, id: String, generation: Long) {
        store.maintenance().remove(key(id, generation))
    }

    fun schedule(context: Context, recording: Recording, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        if (fingerprint(recording) == null || read(LocalStore.get(context), recording, generation) != null) return
        val work = OneTimeWorkRequestBuilder<SpeakerOverlapWorker>()
            .setInputData(workDataOf("recording" to recording.id, "generation" to generation))
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(key(recording.id, generation), ExistingWorkPolicy.KEEP, work)
    }

    fun recordingStamp(recording: Recording): String? = fingerprint(recording)

    fun save(store: LocalStore, recording: Recording, generation: Long, stamp: String, evidence: SpeakerOverlapFrames) {
        check(store.inTransaction())
        if (store.recordings().find(recording.id) != recording || fingerprint(recording) != stamp) return
        store.maintenance().put(LocalMeta(key(recording.id, generation), stamp + evidence.encode()))
        val suggestions = store.suggestions()
        for (proposal in suggestions.readyForRecording(recording.id, generation)) {
            if (evidence.intersects(proposal.startSample, proposal.endSample)) {
                suggestions.update(proposal.copy(state = "STALE", reason = "OVERLAP_OR_GAP_CHANGED",
                    updatedAt = System.currentTimeMillis()))
            }
        }
    }
}

class SpeakerOverlapWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        if (CloudOnlyVoiceMode.enabled) return@withContext Result.success()
        val id = inputData.getString("recording") ?: return@withContext Result.failure()
        val generation = inputData.getLong("generation", -1)
        val settings = applicationContext.getSharedPreferences("settings", 0)
        val epoch = OperationGate.epoch.get()
        fun current(): Boolean = !isStopped && settings.getLong("generation", 0) == generation &&
            OperationGate.epoch.get() == epoch && !OperationGate.busy
        fun idle(): Boolean = CaptureStatus.owner.get() == null && CaptureStatus.state.value.mode in setOf("OFF", "PAUSED")

        if (generation < 0 || settings.getLong("generation", 0) != generation) return@withContext Result.success()
        if (!current() || !idle() || !inferenceLock.tryLock()) return@withContext Result.retry()
        try {
            val store = LocalStore.get(applicationContext)
            val recording = store.recordings().find(id) ?: return@withContext Result.success()
            val stamp = SpeakerOverlapIndex.recordingStamp(recording) ?: return@withContext Result.success()
            if (SpeakerOverlapIndex.read(store, recording, generation) != null) return@withContext Result.success()
            val source = checkedRecordingPlaybackFile(
                File(applicationContext.filesDir, "audio"), recording, generation, store.recoveries()::find,
            )
            val evidence = infer(source, recording.samples) {
                current() && idle() && source.isFile && store.recordings().find(id) == recording
            } ?: return@withContext if (store.recordings().find(id) == null) Result.success() else Result.retry()
            OperationGate.shared {
                store.runInTransaction {
                    if (current()) SpeakerOverlapIndex.save(store, recording, generation, stamp, evidence)
                }
            }
            if (current()) {
                cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(applicationContext)
                runCatching { StreamReviewJobs.schedule(applicationContext, id, generation, sealed=true) }
                runCatching { ShortVoiceReview.schedule(applicationContext, id, generation) }
                runCatching { AnonymousVoiceGroups.schedule(applicationContext, id, generation) }
                runCatching { WholeConversationSpeakers.refreshRequested(applicationContext, id, generation) }
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MaintenanceBusy) {
            Result.retry()
        } catch (_: LinkageError) {
            Result.failure()
        } catch (_: Exception) {
            Result.failure()
        } finally {
            inferenceLock.unlock()
        }
    }

    private fun infer(file: File, samples: Long, current: () -> Boolean): SpeakerOverlapFrames? {
        val model = applicationContext.assets.open("speaker-overlap/model.onnx").use { it.readBytes() }
        val engine = OrtEnvironment.getEnvironment()
        val accumulator = OverlapWindowAccumulator(samples)
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            engine.createSession(model, options).use { session ->
                check(session.inputNames == setOf("x") && session.outputNames == setOf("y"))
                val width = SpeakerOverlapFrames.WINDOW
                val direct = ByteBuffer.allocateDirect(width * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val pcm = ByteArray(width * 2)
                val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val header = WaveHeader.bytes(0).size
                WaveExcerpt(file, 0, samples, samples).use { audio ->
                    for (offset in SpeakerOverlapFrames.windowOffsets(samples)) {
                        if (!current()) return null
                        check(audio.read(header + offset * 2L, pcm, 0, pcm.size) == pcm.size)
                        direct.clear()
                        for (i in 0 until width) direct.put(shorts.get(i) / 32768f)
                        direct.flip()
                        OnnxTensor.createTensor(engine, direct, longArrayOf(1, 1, width.toLong())).use { input ->
                            session.run(mapOf("x" to input)).use { result ->
                                val output = (result[0] as OnnxTensor).floatBuffer
                                check(output.remaining() > 0 && output.remaining() % 7 == 0)
                                val probabilities = DoubleArray(output.remaining() / 7) {
                                    var total = 0.0
                                    var overlapping = 0.0
                                    repeat(7) { label ->
                                        val value = exp(output.get().toDouble())
                                        total += value
                                        if (label >= 4) overlapping += value
                                    }
                                    check(abs(total - 1.0) <= .001)
                                    overlapping
                                }
                                accumulator.add(offset, probabilities)
                            }
                        }
                    }
                    audio.requireSealed()
                }
            }
        }
        return if (current()) accumulator.evidence() else null
    }

    private companion object {
        val inferenceLock = ReentrantLock()
    }
}
