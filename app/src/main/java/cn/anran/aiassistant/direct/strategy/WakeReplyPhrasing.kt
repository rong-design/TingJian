package cn.anran.aiassistant.direct.strategy

/** Preserves speech order and favors punctuation before the renderer's duration ceiling. */
internal object WakeReplyPhrasing {
    private val sentenceEnd = setOf('。', '！', '？', '!', '?', '\n', '；', ';')
    private val clauseEnd = setOf('，', '、', ',', '：', ':', ' ')
    private const val WINDOW = 22
    private const val EARLIEST_CLAUSE = 9
    private val spokenUnit = Regex("""[0-9]{2,4}[-/.年][0-9]{1,2}[-/.月][0-9]{1,2}[日号]?|(?:[0-9]+月)?[0-9]+[日号](?:上午|下午|晚上)?[0-9]*[点时]?|[0-9]{1,2}[:：][0-9]{2}|[A-Za-z0-9]+(?:[-./_+][A-Za-z0-9]+)*%?""")

    private fun keepUnitWhole(input: String, start: Int, cut: Int): Int {
        val unit = spokenUnit.findAll(input, start).takeWhile { it.range.first < cut }
            .firstOrNull { cut <= it.range.last } ?: return cut
        return unit.range.first.takeIf { it > start } ?: cut
    }

    fun speed(text: String): Float =
        if (spokenUnit.findAll(text).take(3).count() >= 3) 0.96f else 1.0f

    fun hasSpokenText(text: String): Boolean = text.codePoints().anyMatch(Character::isLetterOrDigit)

    fun isListOrdinal(text: CharSequence): Boolean {
        val prefix = text.trim()
        return prefix.length in 1..3 && prefix.all { it in '0'..'9' }
    }

    fun isNumberedListMarker(text: CharSequence): Boolean {
        val marker = text.trim()
        return marker.endsWith('.') && isListOrdinal(marker.dropLast(1))
    }

    fun phrases(text: String): List<String> {
        val input = text.trim()
        val result = mutableListOf<String>()
        var start = 0
        while (start < input.length) {
            val limit = input.offsetByCodePoints(start, minOf(WINDOW, input.codePointCount(start, input.length)))
            val sentence = (start until limit).firstOrNull { index ->
                val ch = input[index]
                ch in sentenceEnd && (ch != '\n' || !isNumberedListMarker(input.subSequence(start, index)))
            }
            val clause = if (limit < input.length) (start + EARLIEST_CLAUSE until limit).lastOrNull {
                input[it] in clauseEnd &&
                    !(input[it] in ":：" && input.getOrNull(it-1)?.isDigit()==true && input.getOrNull(it+1)?.isDigit()==true)
            } else null
            val until = when {
                sentence != null -> sentence + 1
                clause != null -> clause + 1
                limit < input.length -> keepUnitWhole(input, start, limit)
                else -> limit
            }
            input.substring(start, until).replace('\n', ' ').trim().takeIf(::hasSpokenText)?.let(result::add)
            start = until
        }
        return result
    }

    /** If a provider-specific script expands a phrase, retry shorter without dropping its tail. */
    fun splitOverlong(phrase: String): Pair<String, String>? {
        val chars = phrase.codePointCount(0, phrase.length)
        if (chars < 2) return null
        val at = keepUnitWhole(phrase, 0, phrase.offsetByCodePoints(0, chars / 2))
        return phrase.substring(0, at) to phrase.substring(at)
    }
}
