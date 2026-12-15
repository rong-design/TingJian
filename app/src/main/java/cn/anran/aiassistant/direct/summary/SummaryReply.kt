package cn.anran.aiassistant.direct.summary

import okhttp3.ResponseBody
import okio.BufferedSource
import org.json.JSONObject
import java.io.EOFException

/** Read only the assistant's answer. The caller still validates its schema, quotes and source revisions. */
internal data class SummaryReply(val finish: String, val content: String?, val usage: JSONObject?) {
    companion object {
        private const val MAX_BODY = 256 * 1024L
        private const val MAX_STREAM = 8 * 1024 * 1024L

        fun read(body: ResponseBody?, streaming: Boolean): SummaryReply? {
            if (body == null) return null
            val type = body.contentType()
            val source = body.source()
            if (streaming && type?.type == "text" && type.subtype == "event-stream") return readStream(source)
            if (source.request(MAX_BODY + 1)) return null
            val root = SummaryTransport.objectOnly(source.readUtf8()) ?: return null
            val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return null
            return SummaryReply(choice.optString("finish_reason"), choice.optJSONObject("message")?.opt("content") as? String,
                root.optJSONObject("usage"))
        }

        private fun readStream(source: BufferedSource): SummaryReply? {
            var responseId: String? = null
            var wireBytes = 0L
            val answer = StringBuilder()
            val event = StringBuilder()
            while (wireBytes < MAX_STREAM) {
                val newline = source.indexOf(10.toByte(), 0, minOf(MAX_BODY + 1, MAX_STREAM - wireBytes))
                if (newline < 0) {
                    if (source.buffer.size >= minOf(MAX_BODY + 1, MAX_STREAM - wireBytes)) return null
                    throw EOFException("Incomplete summary stream")
                }
                val line = source.readUtf8(newline).removeSuffix("\r")
                source.skip(1)
                wireBytes += newline + 1
                if (line.isNotEmpty()) {
                    if (line.startsWith("data:")) {
                        if (event.isNotEmpty()) event.append('\n')
                        event.append(line.substring(5).removePrefix(" "))
                        if (event.length > MAX_BODY) return null
                    }
                    continue
                }
                if (event.isEmpty()) continue
                val payload = event.toString()
                event.setLength(0)
                if (payload == "[DONE]") throw EOFException("Missing summary completion")
                val frame = SummaryTransport.objectOnly(payload) ?: return null
                val id = (frame.opt("id") as? String)?.takeIf { it.isNotEmpty() } ?: return null
                if (responseId != null && responseId != id) return null
                responseId = id
                val choices = frame.optJSONArray("choices") ?: return null
                if (choices.length() != 1) return null
                val choice = choices.optJSONObject(0) ?: return null
                if (choice.optInt("index", -1) != 0) return null
                val delta = choice.optJSONObject("delta") ?: return null
                if (!delta.isNull("role") && delta.optString("role") != "assistant") return null
                if (!delta.isNull("content")) answer.append(delta.opt("content") as? String ?: return null)
                if (answer.length > MAX_BODY) return null
                if (!choice.isNull("finish_reason")) {
                    val finish = choice.opt("finish_reason") as? String ?: return null
                    // The enabled Ark model reports usage on this frame. A missing usage stays unknown.
                    return SummaryReply(finish, answer.toString(), frame.optJSONObject("usage"))
                }
            }
            return null
        }
    }
}
