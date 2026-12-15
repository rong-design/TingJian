package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.data.CaptureEvent
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Playback can be heard by the mic or by system audio capture. Record the
 * potentially affected physical sample intervals before unmuting. A missing end stays open. */
internal object SampleAuditionExposure {
    const val START = "SAMPLE_AUDITION_START"
    const val END = "SAMPLE_AUDITION_END"
    const val STREAM_START = "ASSISTANT_STREAM_START"
    const val STREAM_END = "ASSISTANT_STREAM_END"
    val startKinds = setOf(START, STREAM_START)
    val endKinds = setOf(END, STREAM_END)
    private val settling = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = mutableSetOf<Window>()
    @Volatile private var observing = false

    class Part(record: Recording, generation: Long, val wave: WaveFile, start: Long, private val streamed: Boolean) {
        internal val drain = SampleAuditionDrain()
        private val at = CaptureClock.now()
        private val id = UUID.randomUUID().toString()
        private val opening = CaptureEvent(id, generation, id, 1, at.clock, at.wall, at.elapsed, if (streamed) STREAM_START else START,
            "ACTIVE", record.id, record.logicalId.ifBlank { record.id }, start, "ATTACHED", "{}", 0)
        @Volatile private var ending: CaptureEvent? = null

        /** Called in the recording index transaction. Closing may have raced the async index writer. */
        fun insert(store: LocalStore) {
            check(store.events().insert(opening) != -1L)
            ending?.let { store.events().insert(it) }
        }

        fun finish(context: Context, writtenThrough: Long) {
            val now = CaptureClock.now()
            val event = opening.copy(id = UUID.randomUUID().toString(), sequence = 2, kind = if (streamed) STREAM_END else END,
                observedAt = now.wall, elapsedAt = now.elapsed, samples = writtenThrough)
            ending = event
            settling.launch {
                runCatching {
                    val store = LocalStore.get(context)
                    store.runInTransaction { if (store.events().hasLivePlaybackExposure(id, opening.generation)) store.events().insert(event) }
                } // If persistence fails, the start alone still guards the remainder.
            }
        }
    }

    class Window internal constructor(val generation: Long, val input: SampleAuditionInput, val streamed: Boolean, val parts: MutableList<Part> = mutableListOf()) {
        var releasedAt: Long? = null
    }

    fun open(context: Context, record: Recording, generation: Long, streamed: Boolean = false): Window {
        val (window, first) = synchronized(this) {
            val writer = requireNotNull(ActiveRecordingPcm.writer(context, record, generation))
            val window = Window(generation, requireNotNull(writer.auditionInput), streamed)
            val part = Part(record, generation, writer, writer.samples, streamed)
            window.parts += part
            pending += window
            observing = true
            window to part
        }
        try {
            val store = LocalStore.get(context)
            store.runInTransaction {
                check(store.recordings().find(record.id) == record)
                first.insert(store)
            }
        } catch (failure: Throwable) {
            synchronized(this) { pending.remove(window); observing = pending.isNotEmpty() }
            throw failure
        }
        return window
    }

    /** Captured synchronously at part creation, before the capture state publishes the new recording. */
    @Synchronized fun openedPart(record: Recording, generation: Long, writer: WaveFile): List<Part> {
        pending.removeAll { it.generation != generation ||
            it.parts.isEmpty() && writer.auditionInput?.startsCleanAfter(it.input, it.releasedAt) == true }
        observing = pending.isNotEmpty()
        return pending.map { window ->
            Part(record, generation, writer, 0, window.streamed).also { window.parts += it }
        }
    }

    @Synchronized fun released(window: Window) {
        window.releasedAt = SystemClock.elapsedRealtime()
    }

    /** Only the capture reader acknowledges complete, already appended mic frames. A pre-roll append
     * or a delayed frame from before the release horizon cannot advance the drain. */
    fun written(context: Context, writer: WaveFile, readBegan: Long, count: Int, capacity: () -> Int) {
        if (!observing) return
        synchronized(this) {
            val windows = pending.iterator()
            while (windows.hasNext()) {
                val window = windows.next()
                val released = window.releasedAt ?: continue
                val part = window.parts.find { it.wave === writer } ?: continue
                if (part.drain.written(released, readBegan, count, capacity)) {
                    part.finish(context.applicationContext, writer.samples)
                    windows.remove()
                }
            }
            observing = pending.isNotEmpty()
        }
    }

    /** No further frame can be appended to this sealed part. New parts still inherit the open guard
     * until their reader confirms its own drain. A failed seal or missing END stays conservative. */
    @Synchronized fun sealed(context: Context, writer: WaveFile) {
        for (window in pending) {
            val index = window.parts.indexOfFirst { it.wave === writer }
            if (index >= 0) window.parts.removeAt(index).finish(context.applicationContext, writer.samples)
        }
    }
}

