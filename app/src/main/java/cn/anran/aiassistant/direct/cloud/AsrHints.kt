package cn.anran.aiassistant.direct.cloud

import org.json.JSONArray
import org.json.JSONObject

/**
 * Already approved, ranked and budgeted input for this connection only.
 * Never infer permission from a saved strategy, participant list or voiceprint.
 * Keep the default Object.toString() so diagnostics cannot print the terms.
 */
internal class AsrHints(words: List<String> = emptyList(), background: String = "") {
    private val words = words.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    private val background = background.trim()
    val empty get() = words.isEmpty() && background.isEmpty()
    val count get() = words.size

    /** Both bigmodel_async and file ASR expect nested JSON encoded as a string. */
    fun corpus(): JSONObject? {
        if (empty) return null
        val context = JSONObject()
        if (words.isNotEmpty()) {
            context.put("hotwords", JSONArray(words.map { JSONObject().put("word", it) }))
        }
        if (background.isNotEmpty()) {
            context.put("context_type", "dialog_ctx")
                .put("context_data", JSONArray().put(JSONObject().put("text", background)))
        }
        return JSONObject().put("context", context.toString())
    }

    /** Realtime 2.0 uses a string list and a separate oldest-first message array. */
    fun applyRealtime(transcription: JSONObject, request: JSONObject) {
        if (words.isNotEmpty()) transcription.put("keywords", JSONArray(words))
        if (background.isNotEmpty()) {
            val part = JSONObject().put("type", "input_text").put("text", background)
            val message = JSONObject().put("role", "user").put("content", JSONArray().put(part))
            request.put("context", JSONArray().put(message))
        }
    }

    companion object {
        val NONE = AsrHints()
    }
}
