package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal object DoubaoNamedStream {
    const val url = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async"

    fun initial(ids: List<String>, hints: AsrHints = AsrHints.NONE): ByteArray {
        require(ids.size in 1..50)
        val options = JSONObject().put("model_name", "bigmodel").put("result_type", "single")
            .put("show_utterances", true).put("enable_speaker_info", true).put("enable_nonstream", true)
            .put("voiceprints", JSONArray(ids.map { JSONObject().put("id", it) }))
        hints.corpus()?.let { options.put("corpus", it) }
        val audio = JSONObject().put("format", "pcm").put("codec", "raw").put("rate", 16000)
            .put("bits", 16).put("channel", 1)
        val body = JSONObject().put("user", JSONObject().put("uid", "tingjian-cloudtest"))
            .put("audio", audio).put("request", options)
        return SpeechProtocol.initial(body.toString().toByteArray(Charsets.UTF_8))
    }

    data class Update(val finals: List<Utterance>, val draft: Utterance?, val pendingStartMs: Double?)

    class Progress {
        private val seen = mutableSetOf<String>()
        private val transcript = MessageDigest.getInstance("SHA-256")
        private var length = 0
        private var lastFinal: String? = null
        private var lastEndMs: Double? = null
        var draftText: String? = null
        var draftStartMs: Double? = null

        fun confirmed(row: Utterance, endMs: Double?) {
            if (seen.add(row.id)) {
                transcript.update(row.rawText.toByteArray(Charsets.UTF_8))
                length += row.rawText.length
                lastFinal = row.rawText
                lastEndMs = endMs
            }
        }

        fun terminalText(text: String): String {
            if (length == 0) return text
            if (text == draftText && draftStartMs != null && lastEndMs != null &&
                checkNotNull(draftStartMs) >= checkNotNull(lastEndMs)) return text
            if (text == lastFinal) return ""
            if (text.length < length) return text
            val prefix = MessageDigest.getInstance("SHA-256").digest(text.substring(0,length).toByteArray(Charsets.UTF_8))
            val confirmedHash = transcript.digest() // Called only for the terminal response.
            return if (prefix.contentEquals(confirmedHash)) text.substring(length) else text
        }
    }

    fun rows(payload: JSONObject, recording: String, epoch: String, sent: SampleRange, last: Boolean,
             progress: Progress): Update? {
        val result = when (val value = payload.opt("result")) {
            is JSONArray -> value.optJSONObject(0)
            is JSONObject -> value
            else -> null
        } ?: return null
        val utterances = result.optJSONArray("utterances")
        val finals = mutableListOf<Utterance>()
        val pending = StringBuilder()
        var pendingStart: Double? = null
        val occurrences = mutableMapOf<String, Int>()
        fun appendFinal(text: String, speaker: String?, range: SampleRange?, start: Double?, end: Double?) {
            val evidence = JSONArray().put(start).put(end).put(speaker).put(text)
            val base = "$epoch:native:" + TosSigning.hash(evidence.toString().toByteArray(Charsets.UTF_8))
            val ordinal = occurrences.getOrDefault(base, 0)
            occurrences[base] = ordinal + 1
            val row = Utterance("$base:$ordinal", recording, epoch, range?.start ?: sent.end,
                range?.end ?: sent.end, text, sourceSpeaker = speaker, final = true)
            finals += row
            progress.confirmed(row,end)
        }
        for (index in 0 until (utterances?.length() ?: 0)) {
            val item = utterances?.optJSONObject(index) ?: continue
            val text = item.opt("text") as? String ?: continue
            if (text.isBlank()) continue
            val start = item.optDouble("start_time").takeIf { it.isFinite() && it >= 0 }
            if (item.optBoolean("definite")) {
                val range = AsrSampleTimes.range(sent, item.opt("start_time"), item.opt("end_time"))
                val end = item.optDouble("end_time").takeIf { it.isFinite() && it >= 0 }
                appendFinal(text, RealtimeTranscriptParser.speakerLabel(item), range, start, end)
            } else {
                pending.append(text)
                if (pendingStart == null) pendingStart = start
            }
        }
        if (utterances == null || utterances.length() == 0) {
            val text = result.optString("text")
            if (text.isBlank()) return null
            if (last) {
                val tail = progress.terminalText(text)
                if (tail.isBlank() && progress.draftText != null) return null // Keep the pending recovery range.
                if (tail.isNotBlank()) appendFinal(tail, null, null, progress.draftStartMs.takeIf { tail == progress.draftText }, null)
            } else pending.append(text)
        }
        if (pending.isNotEmpty() && pendingStart == null && pending.toString() == progress.draftText) {
            pendingStart = progress.draftStartMs
        }
        val draft = pending.takeIf { it.isNotEmpty() }?.let {
            Utterance(DoubaoRealtime.draftId(epoch,"native"), recording, epoch, sent.end, sent.end, it.toString(), final = false)
        }
        progress.draftText = draft?.rawText
        progress.draftStartMs = pendingStart
        return Update(finals, draft, pendingStart)
    }
}
