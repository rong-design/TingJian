package cn.anran.aiassistant.direct.cloud

import org.json.JSONObject

/** Positive evidence only. Do not retain a gateway message, which can contain submitted terms. */
internal enum class HintRejection {
    NONE, VOCABULARY, ROSTER;

    companion object {
        private val hints = Regex("""(?i)(?<![\w])(?:corpus|hotwords?|keywords?|context_data|request\.context)(?![\w])|热词""")
        private val voice = Regex("""(?i)(?<![\w])voiceprints?(?![\w])|声纹""")
        private const val WIRE_FIELD = """(?:request\.corpus(?:\.context)?|corpus(?:\.context)?|hotwords?|(?:session\.audio\.input\.transcription\.)?keywords?|(?:extension\.)?request\.context|context_data|voiceprints?|热词|声纹)"""
        private val invalid = Regex(
            """(?i)(?:\b(?:invalid|unsupported|unknown|malformed|unrecognized|too many)\s+(?:(?:field|parameter|param)\s*[:=]?\s*)?['"「]?$WIRE_FIELD(?!\w)|(?<!\w)$WIRE_FIELD['"」]?\s*[:=]?\s*(?:is\s+|are\s+)?(?:invalid|unsupported|not supported|too long|exceed|malformed|不支持|超限|无效|错误|过长))"""
        )
        private val path = Regex("""(?:session\.audio\.input\.transcription\.keywords|keywords|extension\.request\.context|request\.corpus|corpus|hotwords)(?:\[\d{1,4}]|\.(?:context|hotwords|word|content|text))*""")
        private val voicePath = Regex("""(?:request\.)?voiceprints(?:\[\d{1,4}])?(?:\.id)?""")

        fun field(param: String, message: String): HintRejection {
            if (param.length > 128 || message.length > 4096) return NONE
            if (param.isNotBlank()) return when {
                voicePath.matches(param) && !hints.containsMatchIn(message) -> ROSTER
                path.matches(param) && !voice.containsMatchIn(message) -> VOCABULARY
                else -> NONE
            }
            if (!invalid.containsMatchIn(message)) return NONE
            val named = voice.containsMatchIn(message)
            val optional = hints.containsMatchIn(message)
            return when {
                optional && !named -> VOCABULARY
                named && !optional -> ROSTER
                else -> NONE
            }
        }

        fun parse(text: String): HintRejection {
            if (text.length > 4096) return NONE
            val body = runCatching { JSONObject(text) }.getOrNull() ?: return field("", text)
            val error = body.optJSONObject("error") ?: body
            return field(error.optString("param"), error.optString("message", error.optString("msg")))
        }

        fun realtime(error: JSONObject?, createId: String): Boolean {
            if (error == null || error.optString("type") != "invalid_request_error") return false
            val event = error.optString("event_id")
            if (event.isNotEmpty() && event != createId) return false
            return field(error.optString("param"), error.optString("message")) == VOCABULARY
        }

        fun file(http: Int, code: String, reasons: List<String>): Boolean {
            if (http != 400 || code != "45000001" || SubmissionPolicy.classify(http, code) != SubmissionOutcome.REJECTED)
                return false
            return reasons.none { voice.containsMatchIn(it) } && reasons.any { parse(it) == VOCABULARY }
        }

        fun fileRoster(http: Int, code: String, reasons: List<String>): Boolean =
            http == 400 && code == "45000001" && SubmissionPolicy.classify(http, code) == SubmissionOutcome.REJECTED &&
                reasons.none { hints.containsMatchIn(it) } && reasons.any { parse(it) == ROSTER }

        fun canRetry(hasHints: Boolean, initialized: Boolean, submittedSamples: Long, retried: Boolean) =
            hasHints && !initialized && submittedSamples == 0L && !retried
    }
}
