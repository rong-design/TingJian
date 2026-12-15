package cn.anran.aiassistant.direct.cloud

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.CaptureClock
import cn.anran.aiassistant.direct.capture.CaptureEventPolicy
import cn.anran.aiassistant.direct.capture.ConfirmedEchoSpan
import cn.anran.aiassistant.direct.capture.MeetingEchoEvidence
import cn.anran.aiassistant.direct.capture.StreamedReplyEcho
import cn.anran.aiassistant.direct.capture.normalizeEchoText
import cn.anran.aiassistant.direct.data.CaptureEvent
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.MeetingAssistantTurn
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.TranscriptRevision
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONObject
import java.util.UUID

internal object AssistantEchoTranscript {
    const val ACTOR = "ASSISTANT_PLAYBACK_ECHO"
    private val sentenceEnd = Regex("[。！？!?；;\\n]+")
    private class LiveProof(val generation: Long, val epoch: Long, val expires: Long, val echo: StreamedReplyEcho)
    private data class EchoAnchor(val start: Long, val end: Long, val text: String)
    private val live = ArrayDeque<LiveProof>()

    private fun Utterance.echoAnchor() = EchoAnchor(startSample, endSample, rawText)

    @Synchronized fun observeStream(echo: StreamedReplyEcho, generation: Long, epoch: Long) {
        val now = SystemClock.elapsedRealtime()
        live.removeAll { it.epoch != epoch || it.expires <= now }
        live.addLast(LiveProof(generation, epoch, now + 180_000, echo))
        while (live.size > 24) live.removeFirst()
    }

    @Synchronized private fun streams(recording: String, generation: Long): List<StreamedReplyEcho> {
        if (live.isEmpty()) return emptyList()
        val now = SystemClock.elapsedRealtime()
        val epoch = OperationGate.epoch.get()
        live.removeAll { it.epoch != epoch || it.expires <= now }
        return live.filter { it.generation == generation && it.echo.recording == recording }.map { it.echo }
    }

    private fun evidenceId(reply: MeetingAssistantTurn) =
        UUID.nameUUIDFromBytes("assistant-echo:${reply.sourceId}:${reply.createdAt}".toByteArray(Charsets.UTF_8)).toString()

    fun matches(row: Utterance, reply: MeetingAssistantTurn, spans: List<ConfirmedEchoSpan>): Boolean {
        val start = reply.playbackFrom ?: return false
        val end = reply.playbackUntil ?: return false
        if (reply.delivery != "SENT" || row.recordingId != reply.recordingId || row.id == reply.sourceId ||
            !row.final || row.hidden || row.overrideText != null || !TranscriptReducer.hasAudioAnchor(row) ||
            row.id.endsWith(":aggregate") || row.startSample < start || row.endSample > end ||
            !MeetingEchoEvidence.covers(row.startSample, row.endSample, spans)) return false
        val phrase = normalizeEchoText(row.rawText)
        if (phrase.length < 8) return false
        return phrase == normalizeEchoText(reply.answer) || sentenceEnd.split(reply.answer).any { phrase == normalizeEchoText(it) }
    }

    /** All matches are checked against the same physical recording and the same played reply. */
    fun filter(store: LocalStore, recording: String, generation: Long, start: Long, clipEnd: Long? = null): (Utterance) -> Boolean {
        val streamed = streams(recording, generation)
        val priorEchoes = clipEnd?.let { store.speech().confirmedEchoesInClip(recording, start, it) }
            .orEmpty().groupBy { it.echoAnchor() }
        val events = runCatching { store.events().assistantEchoes(recording, generation, start).take(200) }.getOrDefault(emptyList())
        val sources = events.mapNotNull { event ->
            val (source, spans) = runCatching { MeetingEchoEvidence.decode(JSONObject(event.detail)) }.getOrNull()
                ?: return@mapNotNull null
            val reply = runCatching { store.meetingAssistant().reply(source) }.getOrNull() ?: return@mapNotNull null
            if (event.id != evidenceId(reply) || reply.logicalId != event.logicalId || reply.recordingId != recording ||
                spans.first().start < (reply.playbackFrom ?: return@mapNotNull null) ||
                spans.last().end > (reply.playbackUntil ?: return@mapNotNull null)) return@mapNotNull null
            reply to spans
        }
        return { row ->
            (streamed.any { it.matches(row) } || sources.any { (reply, spans) -> matches(row, reply, spans) } ||
                priorEchoes[row.echoAnchor()].orEmpty().any { sameEcho(it, row) && mayHide(store, it) }) &&
                mayHide(store, row)
        }
    }

    fun sameEcho(prior: Utterance, next: Utterance): Boolean =
        prior.hidden && prior.final && prior.overrideText == null && next.final && next.overrideText == null &&
            TranscriptReducer.hasAudioAnchor(prior) && TranscriptReducer.hasAudioAnchor(next) &&
            !prior.id.endsWith(":aggregate") && !next.id.endsWith(":aggregate") &&
            prior.recordingId == next.recordingId && prior.startSample == next.startSample &&
            prior.endSample == next.endSample && prior.rawText == next.rawText

    fun retainsExactEcho(store: LocalStore, previous: Utterance?, next: Utterance): Boolean =
        previous != null && sameEcho(previous, next) && mayHide(store, previous) &&
            store.speech().revisionsFor(previous.id).firstOrNull()?.let {
                it.actor == ACTOR && it.revision == previous.revision && it.text == previous.rawText
            } == true

    private fun mayHide(store: LocalStore, row: Utterance) = runCatching {
        store.voices().assignment(row.id)?.source != "HUMAN" && !store.meetingAssistant().contains(row.id)
    }.getOrDefault(false)

    fun persist(store: LocalStore, expected: MeetingAssistantTurn, generation: Long, frames: List<ConfirmedEchoSpan>): Boolean {
        if (cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled) return false
        check(store.inTransaction())
        val start = expected.playbackFrom ?: return false
        val end = expected.playbackUntil ?: return false
        val spans = frames.mapNotNull { span ->
            val from = maxOf(start, span.start)
            val until = minOf(end, span.end)
            if (until > from) span.copy(start = from, end = until) else null
        }
        if (spans.none { it.matching } || expected.delivery != "SENT" ||
            store.meetingAssistant().reply(expected.sourceId) != expected ||
            !ConversationDeletion.mayWriteRecording(store, generation, expected.recordingId)) return false
        val recording = store.recordings().find(expected.recordingId) ?: return false
        if (recording.logicalId.ifBlank { recording.id } != expected.logicalId) return false
        val id = evidenceId(expected)
        val now = CaptureClock.now()
        val event = CaptureEvent(id, generation, id, 1, now.clock, now.wall, now.elapsed, MeetingEchoEvidence.KIND,
            "ACTIVE", expected.recordingId, expected.logicalId, spans.last().end, "ATTACHED",
            MeetingEchoEvidence.encode(expected.sourceId, spans).toString(), 0)
        CaptureEventPolicy.validate(event)
        if (store.events().insert(event) == -1L) store.events().extendAssistantEcho(id, spans.last().end, event.detail)
        return hideMatches(store, recording.id, generation, SampleRange(start, end), filter(store, recording.id, generation, start))
    }

    private fun hideMatches(store: LocalStore, recording: String, generation: Long, range: SampleRange, matches: (Utterance) -> Boolean): Boolean {
        val duplicates = store.speech().timedFinalsForDraftRepair(recording, range.start, range.end).filter(matches)
        for (row in duplicates) {
            val hidden = row.copy(hidden = true, revision = row.revision + 1)
            store.speech().put(hidden)
            store.speech().revision(TranscriptRevision(utteranceId = row.id, revision = hidden.revision,
                text = row.rawText, actor = ACTOR))
            store.reminders().invalidateHidden(row.id)
        }
        if (duplicates.isEmpty()) return false
        store.business().invalidateAutomaticTitle(recording)
        cn.anran.aiassistant.direct.project.invalidateProjectSources(store, recording, generation)
        store.business().reconcileCandidates(recording)
        store.business().reconcileTasks(recording)
        return true
    }

    fun changed(context: Context, recording: String) {
        StrategyAnalysis.get(context).invalidate(recording)
        cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
    }

    fun publishStream(context: Context, echo: StreamedReplyEcho, logical: String, range: SampleRange,
                      generation: Long, epoch: Long) {
        if (cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled) return
        LocalStore.writes.execute {
            if (OperationGate.epoch.get() != epoch ||
                context.getSharedPreferences("settings", 0).getLong("generation", 0) != generation) return@execute
            val store = LocalStore.get(context)
            val removed = commitRealtimeTranscript({ it is android.database.sqlite.SQLiteException }) {
                store.runInTransaction<Boolean> {
                    val recording = store.recordings().find(echo.recording) ?: return@runInTransaction false
                    if (recording.logicalId.ifBlank { recording.id } != logical ||
                        !ConversationDeletion.mayWriteRecording(store, generation, echo.recording)) return@runInTransaction false
                    hideMatches(store, recording.id, generation, range) { echo.matches(it) && mayHide(store, it) }
                }
            }.getOrDefault(false)
            if (removed) changed(context, echo.recording)
        }
    }

    fun publish(context: Context, expected: MeetingAssistantTurn, generation: Long, epoch: Long, frames: List<ConfirmedEchoSpan>) {
        if (cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled) return
        LocalStore.writes.execute {
            val store = LocalStore.get(context)
            val prefs = context.getSharedPreferences("settings", 0)
            if (prefs.getLong("generation", 0) != generation || OperationGate.epoch.get() != epoch) return@execute
            val removed = commitRealtimeTranscript({ it is android.database.sqlite.SQLiteException }) {
                store.runInTransaction<Boolean> { persist(store, expected, generation, frames) }
            }.getOrDefault(false)
            if (removed) changed(context, expected.recordingId)
        }
    }
}
