package cn.anran.aiassistant.direct.summary

import org.json.JSONArray
import org.json.JSONObject

/** Offsets are UTF-16 indices into this exact source part. They never become audio timestamps. */
internal data class SummaryAnchor(val source: SummarySource, val start: Int, val end: Int) {
    val text get() = source.text.substring(start, end)
    fun citation() = SummaryCitation(source.recording, source.id, source.revision, text)
}

/** Number only complete, bounded excerpts. Retain unquotable text as context for the model. */
internal class SummaryAnchors(sources: List<SummarySource>) {
    val anchors = mutableListOf<SummaryAnchor>()
    val rows = JSONArray()

    init {
        for (source in sources) {
            val row = source.json()
            row.remove("text")
            val fragments = JSONArray()
            val text = source.text
            var start = 0
            while (start < text.length) {
                val end = nextEnd(text, start)
                val span = SummaryAnchor(source, start, end)
                val fragment = JSONObject().put("text", span.text)
                if (span.text.any(Char::isLetterOrDigit) && SummaryOutput.hasTokenBoundaries(text, start, end)) {
                    anchors += span
                    fragment.put("ref", anchors.size)
                }
                fragments.put(fragment)
                start = end
            }
            rows.put(row.put("fragments", fragments))
        }
    }

    private fun nextEnd(text: String, start: Int): Int {
        val limit = minOf(text.length, start + 200)
        // Split at sentence ends so an assignment is not merged with a later cancellation.
        var clause = -1
        for (i in start until limit) {
            if (text[i] in "。！？!?；;\n" && (i == text.lastIndex || text[i + 1] !in "。！？!?；;\r\n")) {
                return i + 1
            }
            if (text[i] in "，、：, " && SummaryOutput.hasTokenBoundaries(text, i + 1, i + 1)) clause = i + 1
        }
        if (limit == text.length) return limit
        if (clause > start) return clause
        for (end in limit downTo start + 1) {
            if (SummaryOutput.hasTokenBoundaries(text, end, end)) return end
        }
        // No whole token fits. Never issue a reference to a clipped word, number or surrogate.
        return if (Character.isSurrogatePair(text[limit - 1], text[limit])) limit - 1 else limit
    }
}
