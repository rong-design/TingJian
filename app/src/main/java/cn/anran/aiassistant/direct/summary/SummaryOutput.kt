package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.domain.TaskEvidencePolicy
import org.json.JSONObject

internal enum class SummaryOutputIssue {
    INPUT, FIELDS, SIZE, CITATION_FIELDS, CITATION_SOURCE, CITATION_QUOTE, TASK_DETAIL;

    val code get() = "SUMMARY_OUTPUT_${name}_NO_AUTORETRY"

    companion object {
        fun of(error: String?): SummaryOutputIssue? = entries.firstOrNull { it.code == error }
    }
}

internal object SummaryOutput {
    fun finishSelection(expanded: JSONObject, checked: JSONObject, superseded: (JSONObject) -> Boolean) {
        var trimmed = SummaryPolicy.fields.any { expanded.getJSONArray(it).length() != checked.getJSONArray(it).length() }
        val tasks = checked.getJSONArray("tasks")
        for (i in tasks.length() - 1 downTo 0) {
            if (superseded(tasks.getJSONObject(i))) {
                tasks.remove(i)
                trimmed = true
            }
        }
        if (trimmed) checked.put("title",JSONObject.NULL)
    }
    const val LEGACY_REJECTED = "OUTPUT_OR_EVIDENCE_REJECTED_NO_AUTORETRY"

    sealed interface Result {
        data class Accepted(val value: JSONObject) : Result
        data class Rejected(val issue: SummaryOutputIssue) : Result
    }

    /** New replies only. Validate each claim before the size cap, so a broken first item
     * cannot push a later supported claim out of the batch. Never rewrite saved results. */
    fun checkExchange(
        expanded: JSONObject,
        input: JSONObject,
        sourceText: (SummaryCitation) -> String?,
        superseded: (JSONObject) -> Boolean = { false }
    ): Result {
        val allowed = SummaryPolicy.allowed(input)
        val kept = SummaryPolicy.empty(SummaryPolicy.isPartial(expanded))
        var firstIssue: SummaryOutputIssue? = null
        var count = 0
        for (field in SummaryPolicy.fields) {
            val items = expanded.getJSONArray(field)
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val one = SummaryPolicy.empty()
                one.getJSONArray(field).put(item)
                val issue = SummaryPolicy.validationIssue(one, input, ::containsWholeLiteral, allowed)
                    ?: originalIssue(one, sourceText)
                    ?: claimIssue(field, one, item, sourceText, superseded)
                if (issue != null) {
                    if (firstIssue == null) firstIssue = issue
                    continue
                }
                kept.getJSONArray(field).put(item)
                count++
            }
        }
        if (firstIssue != null) {
            if (count == 0) return Result.Rejected(firstIssue)
            kept.put(SummaryPolicy.PARTIAL, true)
        }
        if (expanded.has("title")) kept.put("title", if (firstIssue == null) expanded.get("title") else JSONObject.NULL)
        return check(kept, input)
    }

    private fun claimIssue(
        field: String, one: JSONObject, item: JSONObject,
        sourceText: (SummaryCitation) -> String?, superseded: (JSONObject) -> Boolean
    ): SummaryOutputIssue? {
        val citations = SummaryPolicy.citations(one)
        val text = item.getString("text")
        val quotes = citations.map { it.quote }
        if (!SummaryClaimLiterals.supported(text, quotes)) return SummaryOutputIssue.CITATION_QUOTE
        if (field == "decisions" || field == "people") {
            if (SummaryClaimPolicy.itemIndices(field, one.getJSONArray(field)).isEmpty())
                return SummaryOutputIssue.CITATION_QUOTE
        }
        if (field != "tasks") return null
        val cite = citations.single()
        val original = sourceText(cite) ?: return SummaryOutputIssue.CITATION_SOURCE
        val owner = item.opt("owner_text") as? String
        val due = item.opt("due_text") as? String
        if (due != null && !SummaryClaimLiterals.supported(due, quotes)) return SummaryOutputIssue.TASK_DETAIL
        val clauses = TaskEvidencePolicy.assignmentClauses(original, cite.quote, text, due)
        if (clauses.none { clause ->
                (owner == null || TaskEvidencePolicy.namesAssignee(clause, owner)) &&
                    (due == null || TaskEvidencePolicy.spokenDeadline(clause, due))
            } || superseded(item)) return SummaryOutputIssue.TASK_DETAIL
        return null
    }

    fun check(output: JSONObject, input: JSONObject): Result {
        val issue = SummaryPolicy.validationIssue(output, input, ::containsWholeLiteral) ?: return Result.Accepted(output)
        if (issue == SummaryOutputIssue.SIZE) return fitOversizedResult(output, input)
        if (issue != SummaryOutputIssue.CITATION_QUOTE) return Result.Rejected(issue)
        val repaired = JSONObject(SummaryPolicy.encode(output))
        val changed = runCatching { restoreLiteralQuotes(repaired, input) }.getOrDefault(false)
        if (!changed) return Result.Rejected(issue)
        return SummaryPolicy.validationIssue(repaired, input, ::containsWholeLiteral)
            ?.let { Result.Rejected(it) } ?: Result.Accepted(repaired)
    }

    private fun fitOversizedResult(output: JSONObject, input: JSONObject): Result {
        val final = input.optString("stage") == "FINAL"
        val fitted = SummaryPolicy.empty(partial = true)
        val byImportance = listOf("decisions", "tasks", "open_questions", "summary", "people")
        val originals = byImportance.associateWith {
            output.optJSONArray(it) ?: return Result.Rejected(SummaryOutputIssue.FIELDS)
        }
        val lengthLimit = SummaryPolicy.resultLengthLimit(final)
        val itemLimit = SummaryPolicy.resultItemLimit(final)
        var retained = 0
        for (index in 0 until SummaryPolicy.MAX_ITEMS_PER_FIELD) {
            for (field in byImportance) {
                if (retained >= itemLimit) break
                val original = originals.getValue(field)
                if (index >= original.length()) continue
                val item = original.optJSONObject(index) ?: return Result.Rejected(SummaryOutputIssue.FIELDS)
                val items = fitted.getJSONArray(field)
                items.put(item)
                if (SummaryPolicy.encode(fitted).length > lengthLimit) items.remove(items.length() - 1)
                else retained++
            }
        }
        if (retained == 0 && originals.values.any { it.length() != 0 }) return Result.Rejected(SummaryOutputIssue.SIZE)
        if (final && output.has("title")) {
            fitted.put("title", JSONObject.NULL)
            if (SummaryPolicy.encode(fitted).length > lengthLimit) fitted.remove("title")
        }
        // The bounded result still goes through normal field, source and literal quote checks.
        return check(fitted, input)
    }

    private fun restoreLiteralQuotes(output: JSONObject, input: JSONObject): Boolean {
        val sources = SummaryPolicy.allowed(input).groupBy { Triple(it.recording, it.id, it.revision) }
        var changed = false
        for (field in SummaryPolicy.fields) {
            val items = output.getJSONArray(field)
            for (index in 0 until items.length()) {
                val citations = items.getJSONObject(index).getJSONArray("citations")
                for (citationIndex in 0 until citations.length()) {
                    val json = citations.getJSONObject(citationIndex)
                    val citation = SummaryPolicy.citation(json)
                    val texts = sources[Triple(citation.recording, citation.source, citation.revision)]
                        .orEmpty().map { it.text }
                    if (texts.any { containsWholeLiteral(it, citation.quote) }) continue
                    val literal = uniqueLiteral(citation.quote, texts) ?: continue
                    json.put("quote", literal)
                    changed = true
                }
            }
        }
        return changed
    }

    private data class Folded(val text: String, val starts: List<Int>, val ends: List<Int>)

    /** Preserve letters, digits, symbols and word boundaries. Only fold whitespace runs. */
    private fun fold(text: String): Folded {
        val normalized = StringBuilder()
        val starts = mutableListOf<Int>()
        val ends = mutableListOf<Int>()
        var index = 0
        while (index < text.length) {
            val start = index
            val current = text[index++]
            if (current.isWhitespace()) {
                while (index < text.length && text[index].isWhitespace()) index++
                normalized.append(' ')
            } else normalized.append(current)
            starts.add(start)
            ends.add(index)
        }
        return Folded(normalized.toString(), starts, ends)
    }

    private val wrappers = listOf('“' to '”', '「' to '」', '『' to '』', '"' to '"')
    private const val HAN_NUMBERS = "零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟"
    private val chineseDate = Regex("(?<!\\p{Nd})(?:\\p{Nd}{4}年)?\\p{Nd}{1,2}月\\p{Nd}{1,2}[日号號]")

    internal fun originalIssue(
        output: JSONObject,
        sourceText: (SummaryCitation) -> String?
    ): SummaryOutputIssue? {
        for (cite in SummaryPolicy.citations(output)) {
            val text = sourceText(cite) ?: return SummaryOutputIssue.CITATION_SOURCE
            val part = cite.source.substringAfter("#part:", "")
            if (!cite.source.contains("#part:")) {
                if (!containsWholeLiteral(text, cite.quote)) return SummaryOutputIssue.CITATION_QUOTE
                continue
            }
            val index = part.toIntOrNull() ?: return SummaryOutputIssue.CITATION_SOURCE
            val parts = SummaryPolicy.parts(text)
            val selected = parts.getOrNull(index) ?: return SummaryOutputIssue.CITATION_SOURCE
            val from = parts.take(index).sumOf { it.length }
            if (!containsWholeLiteral(text, cite.quote, from, from + selected.length)) {
                return SummaryOutputIssue.CITATION_QUOTE
            }
        }
        return null
    }

    private fun containsWholeLiteral(text: String, quote: String): Boolean =
        containsWholeLiteral(text, quote, 0, text.length)

    private fun containsWholeLiteral(text: String, quote: String, from: Int, to: Int): Boolean {
        var start = text.indexOf(quote, from)
        while (start >= 0 && start + quote.length <= to) {
            if (hasTokenBoundaries(text, start, start + quote.length)) return true
            start = text.indexOf(quote, start + 1)
        }
        return false
    }

    internal fun hasTokenBoundaries(text: String, start: Int, end: Int): Boolean =
        !crossesToken(text, start, true) && !crossesToken(text, end, false)

    private fun crossesToken(text: String, boundary: Int, startsAtBoundary: Boolean): Boolean {
        if (boundary !in 1 until text.length) return false
        if (Character.isSurrogatePair(text[boundary - 1], text[boundary])) return true
        val left = text.codePointBefore(boundary)
        val right = text.codePointAt(boundary)
        val edge = if (startsAtBoundary) right else left
        val adjacent = if (startsAtBoundary) left else right
        val next = if (startsAtBoundary) boundary - Character.charCount(adjacent)
            else boundary + Character.charCount(adjacent)
        val far = if (startsAtBoundary) {
            if (next > 0) text.codePointBefore(next) else null
        } else if (next < text.length) text.codePointAt(next) else null
        val marker = if (Character.isBmpCodePoint(adjacent)) adjacent.toChar() else '\u0000'
        fun word(c: Int) = Character.isDigit(c) || Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN
        fun hanNumber(c: Int) = Character.isBmpCodePoint(c) && c.toChar() in HAN_NUMBERS
        if (startsAtBoundary && marker in "负負" && (Character.isDigit(edge) || hanNumber(edge))) return true
        if (word(edge) && (word(adjacent) || (marker in "-_‑–'’" && far?.let(::word) == true))) return true
        if (Character.isDigit(edge)) {
            if (startsAtBoundary && marker in "+-＋−－") return true
            if (!startsAtBoundary && marker in "%％‰") return true
            if (far?.let(Character::isDigit) == true) {
                if (marker in ".．:/／·") return true
                if (marker == ',' && startsWithThreeDigits(text, if (startsAtBoundary) boundary else next)) return true
            }
        }
        if (text[boundary - 1] in "年月" && Character.isDigit(right) &&
            chineseDate.findAll(text).any { boundary > it.range.first && boundary <= it.range.last }) return true
        return hanNumber(edge) && (hanNumber(adjacent) || (marker in "点點" && far?.let(::hanNumber) == true))
    }

    private fun startsWithThreeDigits(text: String, start: Int): Boolean {
        var cursor = start
        var digits = 0
        while (cursor < text.length) {
            val codePoint = text.codePointAt(cursor)
            if (!Character.isDigit(codePoint)) break
            if (++digits > 3) return false
            cursor += Character.charCount(codePoint)
        }
        return digits == 3
    }

    private fun uniqueLiteral(quote: String, texts: List<String>): String? {
        fun matches(value: String): Set<String> {
            val needle = fold(value.trim()).text
            if (needle.length < 2) return emptySet()
            return buildSet {
                for (text in texts) {
                    val hay = fold(text)
                    var from = 0
                    while (true) {
                        val at = hay.text.indexOf(needle, from)
                        if (at < 0) break
                        val start = hay.starts[at]
                        val end = hay.ends[at + needle.length - 1]
                        if (hasTokenBoundaries(text, start, end)) {
                            add(text.substring(start, end))
                        }
                        if (size > 1) return@buildSet
                        from = at + 1
                    }
                }
            }
        }

        val whole = matches(quote)
        if (whole.isNotEmpty()) return whole.singleOrNull()?.takeIf { it.length <= 200 }
        val trimmed = quote.trim()
        if (trimmed.length < 4 || (trimmed.first() to trimmed.last()) !in wrappers) return null
        return matches(trimmed.substring(1, trimmed.lastIndex)).singleOrNull()?.takeIf { it.length <= 200 }
    }
}
