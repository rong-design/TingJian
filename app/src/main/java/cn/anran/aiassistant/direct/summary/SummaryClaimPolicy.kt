package cn.anran.aiassistant.direct.summary

import org.json.JSONArray
import org.json.JSONObject

/** A second pass over structurally valid evidence. An authentic quotation can still be in the wrong section. */
internal object SummaryClaimPolicy {
    private val sentenceEnd = Regex("(?<=[。！？!?；;])|\\n")
    private val opinionTransition = Regex("[，,](?=\\s*(?:(?:但是|不过|另外|还有|另|有人|也有人|我|他|她)\\s*)*(?:建议|提议|认为|觉得|希望|考虑))")
    private val uncertain = Regex("[？?]|是否|会不会|能不能|要不要|如果|假如|假设|比如|例如|可能|也许|未必|据说|听说")
    private val opinion = Regex("认为|觉得|建议|提议|考虑|不妨|不恰当|不合适|不应该|反对意见")
    private val settled = Regex(
        "(?:^|[，,：:])\\s*(?:(?:会上|我们|大家|双方|各方|我)\\s*)?(?:已(?:经)?|现在|正式|最终)?" +
            "(?:决定|一致同意|达成一致|同意(?:按|采用|采纳|执行)|就这么定|就按|拍板|取消|撤回|作废)|" +
            "(?:决定如下|期限取消|安排取消|任务取消|已取消|已撤回|暂定改为正式)"
    )
    private val disputed = Regex("尚未|还未|未能|没有|并未|不能|不同意|别取消|不要取消|原话是|转述|他说|她说|曾经")
    private val tentative = Regex("建议|提议|考虑|希望|主张|暂定")
    private val questionMark = Regex("[？?]")
    private val unsettledResult = Regex("(?:决定|结论|方案)(?:还|仍|尚)?(?:没|未)|(?:取消|撤回)(?:与否|吗|呢)")
    private val roleOnly = Regex("^(?:提及|提到|谈到).{0,20}(?:这一|这一类|这个)?角色(?:[，,。]|$)")
    private val example = Regex("比如|例如|假设|假如|举例")
    private val exampleSubject = Regex("(?:[A-ZＡ-Ｚ]|甲|乙)\\s*(?:家庭|同学|人员|发言人|客户|员工)")
    private val detailSeparators = Regex("[^\\p{L}\\p{N}]+")
    private val tonePrefix = Regex("^(?:有发言者|有人|发言者|该发言人|本人|我们|我)?(?:建议|提议|认为|觉得|明确决定|决定|提到|称)?")
    private val hypotheticalScope = Regex("如果|假如|假设|比如|例如|举例|如果如此|(?:可能|也许|未必)\\s*$")
    private val personPredicate = Regex("^[\\p{IsHan}]{1,8}?(?:是|负责|担任|任职|就职|叫|来自|从事)")
    private val negativePrefix = Regex("(?:不|不要|不能|不必|不用|不再|尚未|未|没|并非|无需|无须|不得)$")

    fun curate(validated: JSONObject): JSONObject {
        val decisions = validated.getJSONArray("decisions")
        val people = validated.getJSONArray("people")
        val keptDecisions = itemIndices("decisions", decisions)
        val keptPeople = itemIndices("people", people)
        if (keptDecisions.size == decisions.length() && keptPeople.size == people.length()) return validated
        return JSONObject(validated.toString()).put("decisions", JSONArray(keptDecisions.map(decisions::getJSONObject)))
            .put("people", JSONArray(keptPeople.map(people::getJSONObject)))
    }

    private fun personFact(text: String, quotes: List<String>): Boolean =
        !roleOnly.containsMatchIn(text) && !uncertain.containsMatchIn(text) &&
            !(exampleSubject.containsMatchIn(text) && quotes.all { example.containsMatchIn(it) }) &&
            quotes.any { supportsPerson(text, it) }

    private fun supportsPerson(text: String, quote: String): Boolean {
        if (!uncertain.containsMatchIn(quote)) return true
        val claim = literalClaim(text)
        if (claim.length < 2) return false
        return sentenceEnd.split(quote).any { sentence ->
            val clauses = sentence.split('，', ',')
            clauses.indices.any { index ->
                val clause = clauses[index].trim()
                val preceding = clauses.take(index)
                !uncertain.containsMatchIn(clause) && claim in detailSeparators.replace(clause, "") &&
                    preceding.none { hypotheticalScope.containsMatchIn(it) } &&
                    (preceding.none { uncertain.containsMatchIn(it) } ||
                        (personPredicate.containsMatchIn(claim) && detailSeparators.replace(clause, "").startsWith(claim)))
            }
        }
    }

    private fun decision(text: String, quotes: List<String>): Boolean {
        val clauses = quotes.flatMap { sentenceEnd.split(it) }.flatMap { opinionTransition.split(it) }
        val claim = literalClaim(text)
        if (claim.length >= 2) {
            val literal = Regex(Regex.escape(claim))
            val matches = clauses.filter(::expresslySettled).flatMap { clause ->
                val words = detailSeparators.replace(clause, "")
                literal.findAll(words).map { negativePrefix.containsMatchIn(words.take(it.range.first)) }.toList()
            }
            if (matches.isNotEmpty()) return matches.none { it }
        }
        return !isTentative(text) && !uncertain.containsMatchIn(text) &&
            !quotes.all { isTentative(it) || uncertain.containsMatchIn(it) ||
                disputed.containsMatchIn(it) || unsettledResult.containsMatchIn(it) }
    }

    private fun isTentative(text: String): Boolean = opinion.containsMatchIn(text) || tentative.containsMatchIn(text)

    private fun expresslySettled(clause: String): Boolean {
        if (questionMark.containsMatchIn(clause) || unsettledResult.containsMatchIn(clause)) return false
        return settled.findAll(clause).any { match ->
            val leadIn = clause.substring(0, match.range.first)
            !uncertain.containsMatchIn(leadIn) && !disputed.containsMatchIn(leadIn) && !tentative.containsMatchIn(leadIn)
        }
    }

    private fun literalClaim(item: String): String = detailSeparators.replace(item.trim().replaceFirst(tonePrefix,""), "")

    /** Keep raw indexes for history links and saved mind-map nodes. Never use this view for request identity. */
    fun itemIndices(field: String, items: JSONArray): List<Int> {
        val accepts = when (field) {
            "decisions" -> ::decision
            "people" -> ::personFact
            else -> return (0 until items.length()).toList()
        }
        return (0 until items.length()).filter { index ->
            val item = items.getJSONObject(index)
            val citations = item.getJSONArray("citations")
            val quotes = List(citations.length()) { SummaryPolicy.citation(citations.getJSONObject(it)).quote }
            accepts(item.getString("text"), quotes)
        }
    }
}
