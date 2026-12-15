package cn.anran.aiassistant.direct.cloud

import org.json.JSONArray
import org.json.JSONObject

/** Only used when the provider omitted the formatted sentence. Preserve explicit spaces and punctuation. */
internal fun asrWordText(words: JSONArray?, maxWords: Int = 4096, maxChars: Int = 10000,
                         valid: (JSONObject) -> Boolean = { true }): String? {
    if (words == null || words.length() !in 1..maxWords) return null
    val result = StringBuilder()
    var previous = ""
    for (i in 0 until words.length()) {
        val word = words.optJSONObject(i)?.takeIf(valid) ?: return null
        val token = word.opt("text") as? String ?: return null
        if (token.isEmpty() || token.length > maxChars - result.length) return null
        // Whole English word tokens can be unspaced. Keep spelled-out capitals, model numbers
        // and punctuation literal (U + I, iPhone + 16, can + ' + t).
        if (previous.lastOrNull()?.isAsciiLetter() == true && token.first().isAsciiLetter() &&
            !(previous.length == 1 && token.length == 1 && previous[0] in 'A'..'Z' && token[0] in 'A'..'Z')) {
            if (result.length + token.length == maxChars) return null
            result.append(' ')
        }
        result.append(token)
        previous = token
    }
    return result.toString().takeUnless { it.isBlank() }
}

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
