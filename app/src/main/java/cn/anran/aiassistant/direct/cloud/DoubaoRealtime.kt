package cn.anran.aiassistant.direct.cloud

import android.util.Base64
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToLong

internal object DoubaoRealtime {
    const val url = "wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime"
    const val partial = "conversation.item.input_audio_transcription.partial"
    const val completed = "conversation.item.input_audio_transcription.completed"

    fun eventId(): String = "evt_" + UUID.randomUUID().toString().replace("-", "")

    fun event(type: String, id: String = eventId()): JSONObject = JSONObject().put("type", type)
        .put("event_id", id)

    fun create(eventId: String, hints: AsrHints = AsrHints.NONE): String {
        val request = JSONObject().put("enable_speaker_info", true)
        val input = JSONObject()
            .put("format", JSONObject().put("type", "pcm").put("rate", 16000))
            .put("transcription", JSONObject().put("model", "seed-asr-realtime-2.0").put("delay", "high"))
            .put("turn_detection", JSONObject().put("type", "server_vad").put("silence_duration_ms", 800))
        hints.applyRealtime(input.getJSONObject("transcription"), request)
        val session = JSONObject().put("id", UUID.randomUUID().toString()).put("type", "transcription")
            .put("audio", JSONObject().put("input", input))
        return event("session.create", eventId).put("session", session)
            .put("extension", JSONObject().put("request", request)).toString()
    }

    fun audio(pcm: ByteArray): String = event("input_audio_buffer.append")
        .put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP)).toString()

    // Only echo protocol field names. Provider messages can quote request data.
    private val wireFields = setOf("session", "id", "type", "audio", "input", "format", "rate",
        "transcription", "model", "delay", "turn_detection", "silence_duration_ms",
        "extension", "request", "enable_speaker_info", "ssd_mode", "voiceprints", "group_id", "event_id",
        "keywords", "context", "content", "role", "text")

    fun rejectedField(error: JSONObject?): String? {
        val path = error?.optString("param").orEmpty()
        val tokens = path.replace(Regex("""\[\d{1,2}\]"""), "").split('.')
        if (tokens.all { it in wireFields }) return path
        // Some gateway errors identify the field in message only.
        val message = error?.optString("message").orEmpty()
        return Regex("""[a-zA-Z_][a-zA-Z_0-9]*""").findAll(message)
            .map { it.value }.firstOrNull { it in wireFields && it !in setOf("type", "request", "session", "id", "input") }
    }

    data class Bounds(val startMs: Double? = null, val endMs: Double? = null)

    fun item(event: JSONObject): String = event.getString("item_id")
        .also { require(it.isNotBlank() && it.length <= 256) }

    fun draftId(epoch: String, item: String) = "$epoch:doubao:$item:draft"

    fun rows(
        event: JSONObject, recording: String, epoch: String, item: String,
        bounds: Bounds, submitted: SampleRange,
    ): List<Utterance> {
        val final = event.getString("type") == completed
        val whole = event.optString(if (final) "transcript" else "partial_transcript")
        val itemRange = range(submitted, bounds.startMs, bounds.endMs)
        if (!final) {
            return if (whole.isBlank()) emptyList() else listOf(
                row(draftId(epoch, item), recording, epoch, itemRange, submitted, whole, null, false),
            )
        }
        val segments = event.optJSONObject("extension")?.optJSONArray("segments")
        val rows = buildList {
            if (segments != null) for (index in 0 until segments.length()) {
                val segment = segments.optJSONObject(index) ?: continue
                val text = segment.optString("text")
                if (text.isBlank()) continue
                val range = range(submitted, segment.optDouble("start_ms"), segment.optDouble("end_ms"))
                    ?: itemRange.takeIf { segments.length() == 1 }
                val speaker = segment.optString("speaker").takeIf { it.isNotBlank() && it != "null" }
                val position = index.toString().padStart(6, '0')
                add(row("$epoch:doubao:$item:$position", recording, epoch, range, submitted, text, speaker, true))
            }
        }
        return rows.ifEmpty {
            if (whole.isBlank()) emptyList()
            else listOf(row("$epoch:doubao:$item:whole", recording, epoch, itemRange, submitted, whole, null, true))
        }
    }

    private fun range(submitted: SampleRange, startMs: Double?, endMs: Double?): SampleRange? {
        val length = submitted.end - submitted.start
        if (startMs == null || endMs == null || !startMs.isFinite() || !endMs.isFinite() ||
            startMs < 0 || endMs <= startMs || endMs > (length + 15) / 16
        ) return null
        val start = (startMs * 16).roundToLong()
        val end = (endMs * 16).roundToLong().coerceAtMost(length)
        return if (start < end) SampleRange(submitted.start + start, submitted.start + end) else null
    }

    private fun row(
        id: String, recording: String, epoch: String, range: SampleRange?, submitted: SampleRange,
        text: String, speaker: String?, final: Boolean,
    ): Utterance {
        val start = range?.start ?: submitted.end
        return Utterance(id, recording, epoch, start, range?.end ?: start, text,
            sourceSpeaker = speaker, final = final)
    }
}
