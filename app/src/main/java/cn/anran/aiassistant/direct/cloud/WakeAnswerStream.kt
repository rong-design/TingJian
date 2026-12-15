package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.strategy.WakeReplyPhrasing
import okhttp3.ResponseBody
import org.json.JSONObject

/** Emits only complete assistant sentences. Final text and usage require the provider's finish receipt. */
internal object WakeAnswerStream {
    data class Reply(val text: String, val usage: JSONObject?)

    fun read(body: ResponseBody, onSentence: (String) -> Unit): Reply {
        require(body.contentType()?.let { it.type == "text" && it.subtype == "event-stream" } == true)
        val source = body.source()
        val answer = StringBuilder()
        val event = StringBuilder()
        var response: String? = null
        var usage: JSONObject? = null
        var stopped = false
        var consumed = 0L
        var spoken = 0
        fun emit(until: Int) {
            answer.substring(spoken, until).trim().takeIf(WakeReplyPhrasing::hasSpokenText)?.let(onSentence)
            spoken = until
        }
        while (consumed < 256 * 1024) {
            val newline = source.indexOf(10.toByte(), 0, minOf(16_384, 256 * 1024 - consumed))
            require(newline >= 0) { "WAKE_TEXT_INCOMPLETE" }
            val line = source.readUtf8(newline).removeSuffix("\r")
            source.skip(1)
            consumed += newline + 1
            if (line.isNotEmpty()) {
                if (line.startsWith("data:")) {
                    if (event.isNotEmpty()) event.append('\n')
                    event.append(line.substring(5).removePrefix(" "))
                    require(event.length <= 16_384)
                }
                continue
            }
            if (event.isEmpty()) continue
            val payload = event.toString()
            event.setLength(0)
            if (payload == "[DONE]") {
                require(stopped && answer.isNotBlank()) { "WAKE_TEXT_INCOMPLETE" }
                emit(answer.length)
                return Reply(answer.toString().trim(), usage)
            }
            val frame = JSONObject(payload)
            val id = frame.getString("id")
            require(id.isNotBlank() && (response == null || response == id) && frame.isNull("error"))
            response = id
            frame.optJSONObject("usage")?.let { usage = it }
            val choices = frame.getJSONArray("choices")
            if (choices.length() == 0 && stopped && frame.optJSONObject("usage") != null) continue
            require(choices.length() == 1 && !stopped)
            val choice = choices.getJSONObject(0)
            val delta = choice.getJSONObject("delta")
            require(choice.getInt("index") == 0 && (delta.isNull("role") || delta.getString("role") == "assistant"))
            require(delta.isNull("tool_calls") && delta.isNull("function_call") && delta.isNull("refusal"))
            if (!choice.isNull("finish_reason")) {
                require(choice.getString("finish_reason") == "stop") { "WAKE_TEXT_INCOMPLETE" }
                stopped = true
            }
            if (!delta.isNull("content")) {
                val content = delta.get("content") as? String ?: error("WAKE_TEXT_INVALID")
                require(answer.length + content.length <= 1_200)
                val first = maxOf(spoken, answer.length - 1)
                answer.append(content)
                for (i in first until answer.length) {
                    val ch = answer[i]
                    val fullStop = ch == '.' && answer.getOrNull(i+1)?.isWhitespace() == true &&
                        !WakeReplyPhrasing.isListOrdinal(answer.subSequence(spoken, i))
                    val lineEnd = ch == '\n' && !WakeReplyPhrasing.isNumberedListMarker(answer.subSequence(spoken, i))
                    if (ch in "。！？!?；;" || fullStop || lineEnd) emit(i+1)
                }
            }
        }
        error("WAKE_TEXT_TOO_LARGE")
    }
}
