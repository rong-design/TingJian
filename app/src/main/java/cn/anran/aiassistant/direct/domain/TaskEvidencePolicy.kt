package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.TaskCandidate
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.data.TranscriptReducer

internal object TaskEvidencePolicy {
    const val prompt = "待办只有原话明确布置、明确承诺或明确限期，并含可执行动作与具体对象时才输出；先判断同一话轮的上下文。讨论、建议、尚未决定、假设、提问、否定、已完成、引用转述、撤回都不提待办。quote保留一条含安排或承诺及动作对象的完整原话，不可截去转折、条件或否定；text沿用原话的核心动作和对象，不补造细节。无明确证据时tasks为空。"

    private val sentence = Regex("[^。！？!?；;\\r\\n]+[。！？!?；;]?")
    private val clause = Regex("[^，,、]+")
    private val exampleHeading = """(?:^|(?<=[。！？!?；;，,\r\n]))\s*(?:示例(?:文案)?|例句)"""
    private val displayedText = """(?:页面|屏幕|模板|表单)(?:上|里|中)?(?:显示|写着)"""
    private val exampleLead = """(?:$exampleHeading|$displayedText)\s*(?:为|是|如下)?\s*"""
    private val backToMeeting = """[，,]\s*(?:实际(?:上)?(?:安排|请|由|我|你)|本次(?:安排|请|由)|(?:但(?:是)?|不过)?我(?:们)?(?:现在)?(?:收回|撤回|取消))"""
    private val exampleText = Regex(
        exampleLead + """(?:[：:]\s*)?(?:“[^”]*”|「[^」]*」|"[^"]*")""" +
            "|(?:" + exampleLead + """[：:]|$displayedText\s*(?=请|务必|记得|麻烦))""" +
            """[^。！？!?；;\r\n]*?(?=$backToMeeting|[。！？!?；;\r\n]|$)"""
    )
    private val whenWord = "(?:今天|明天|后天|(?:本周|下周)[一二三四五六日天]?|周[一二三四五六日天]|本月|下月)"
    private val weekday = "(?:本周|下周|周)[一二三四五六日天]"
    private val weekdayToken = Regex(weekday)
    private fun sameDeadlineDay(first: String, second: String): Boolean =
        first.last().let { if (it == '天') '日' else it } == second.last().let { if (it == '天') '日' else it } &&
            (first.length == 2 || second.length == 2 || first.first() == second.first())
    private val nonAssignment = Regex("不|别|未|没|勿|能否|能不能|是否|避免|禁止|计划|考虑|打算|假设|如果")
    private val revisedDeadline = Regex(
        "(?:^|(?<=[。！？!?；;\\r\\n]))(请[\\p{IsHan}]{0,8}?改在($weekday)前[^。！？!?；;，,\\r\\n]+)" +
            "[，,]($weekday)的期限取消(?=[。！!；;\\r\\n]|$)"
    )
    private val assignment = Regex(
        "(?<![申邀聘呈报延])请(?!问|教|求|假|柬|帖)|麻烦|务必|记得|记住|由.{1,12}?负责|" +
            "(?:我们|我)(?:$whenWord(?:上午|下午|晚上)?)?(?:来|会|负责|去|保证|一定)|你来|$whenWord.{0,10}?前"
    )
    private val tentative = Regex(
        "考虑|建议(?!稿|书|单|清单|函|材料|方案)|不妨|最好|要不要|能不能|可不可以|行不行|" +
            "(?:吗|嘛|么)[，,。！!\\s]*$|[?？]|如果|假如|假设|要是|除非|万一|等.{1,20}(?:以后|之后|的话|再决定)|" +
            "(?:没|未|尚未|还没|还未)(?:确定|决定|定下来|拍板)|暂定|可能|有空|比如|例如|举个例子|只是.{0,5}(?:讨论|举例)|" +
            "(?:提议|设想|转述|原话是|说过)[：:“「\"']|他说|她说|有人说|之前说|刚才说|原话是|" +
            "不(?:要|用|必|需要|准备|打算)|先不|暂停|取消|撤回|作废|算了|别(?:发|提|交|做|去|改|安排)|" +
            "(?:已经|早就|刚刚).{0,18}(?:完成|完毕|做完|发过|交了|通过|提交了|发了)"
    )
    private val action = Regex("发送|发给|转发|发货|发布|发|提交|交付|交给|交|提供|寄送|寄|上传|下载|打印|签署|签字|盖章|整理|更新|更正|修改|改|补充|补齐|填写|录入|登记|汇总|归档|核对|核查|复查|复核|验证|测试|检查|获取|查询|确认|回复|反馈|联系|通知|预约|预订|组织|安排|召开|准备|编写|起草|制作|完成|处理|修复|更换|采购|支付|结算|退款|付款|移交|对接|落实")
    private val glue = Regex("给我|给你|接下来|一下|尽快|先把|再把|这件事|这项事|去做|处理好")
    private val generic = setOf("事情", "东西", "内容", "问题", "工作", "事项", "情况", "细节", "结果", "这项", "那个", "这个", "清单", "材料")
    private val nonWord = Regex("[^\\p{L}\\p{N}.+/%-]")
    private val parameters = Regex("$whenWord|[-+]?\\d+(?:[./-]\\d+)*%?|[零〇一二两三四五六七八九十百千万亿]+(?=元|块|条|份|人|个|台|次|号|日|月|年|点|天|小时|分钟)")
    private val possible = Regex("是否|有没有|能否|计划|打算|预计")
    private val deniedAction = Regex("(?:不|别|未|没|无需|无须|不再)(?:再|去|会|打算)?$")
    private val withdrawal = Regex("取消|暂停|撤回|作废|不要|不用|不必|无需|无须|先不|不再|别")
    private val referenceWithdrawal = Regex("^(?:那|但|不过|还是)*(?:这项|这事|这件事|这个)?(?:先不做了?|不用了|不要了|不做了|取消了|作废了|算了)$")
    private val priorActionEnd = Regex("(?:后|前|完|完毕|完成|结束|之后|以后|之前|已定|了|过|再|然后|现在|接下来)$")

    private val followUpUncertain = Regex(
        "[?？“”‘’「」\"']|是否|要不要|能不能|可不可以|如果|假如|假设|要是|除非|暂定|考虑|提议|" +
            "建议(?!稿|书|单|清单|函|材料|方案)|(?:他说|她说|有人说|刚才说|之前说|原话是|比如|例如|示例|例句|据说|转述)|" +
            "口误|说错|(?:仍按|照|按)原计划|(?:别|不要|未|没)(?:撤回|取消|暂停|作废)"
    )
    private val cancelledSuffix = Regex("^(.+?)(?:这项|这条|这个)(?:安排|任务|事项)(?:已|正式)?(?:撤回|取消|作废|暂停)$")
    private val cancelledPrefix = Regex("^(?:现在|正式)?(?:撤回|取消|作废|暂停)(.+)$")
    private val cancelledForPerson = Regex("^请([\\p{IsHan}]{1,8}?)(?:撤回|取消|作废|暂停)(.+)$")
    private val revisedTask = Regex("^请([\\p{IsHan}]{1,8}?)改在($weekday)前(.+)$")
    private val dueDay = Regex("^($weekday)前?$")

    internal data class FollowUp(val newDue: String? = null, val namesOwner: Boolean = false)

    fun hasFollowUpWording(text: String): Boolean =
        "改在" in text || "撤回" in text || "取消" in text || "作废" in text || "暂停" in text

    /** A later explicit change must identify the same action and entire object. */
    fun followUp(title: String, owner: String?, previousDue: String?, spoken: String): FollowUp? {
        if (!hasFollowUpWording(spoken) || followUpUncertain.containsMatchIn(spoken)) return null
        val key = actionObject(title) ?: return null
        val expectedOwner = owner?.let(::compact)
        val oldDay = previousDue?.let(::deadlineDay)
        val changes = mutableSetOf<FollowUp>()
        val distinctDeadlines = mutableSetOf<Pair<String, String>>()
        for (change in sentence.findAll(spoken).flatMap { revisedDeadline.findAll(it.value.trim()) }) {
            val (instruction, revised, old) = change.destructured
            val (person, _, task) = revisedTask.matchEntire(instruction)?.destructured ?: continue
            if (compact(person) != expectedOwner || actionObject(task) != key) continue
            val before = deadlineDay(old) ?: continue
            val after = deadlineDay(revised) ?: continue
            if (before == after) continue
            distinctDeadlines += before to after
            if (oldDay == before) changes += FollowUp(revised + "前", namesOwner = true)
        }
        if (distinctDeadlines.size > 1) return null
        for (part in sentence.findAll(spoken)) {
            val text = compact(part.value)
            val ownerChange = cancelledForPerson.matchEntire(text)
            if (ownerChange != null) {
                val (person, task) = ownerChange.destructured
                if (person == expectedOwner && actionObject(task) == key) changes += FollowUp(namesOwner = true)
                continue
            }
            val task = (cancelledSuffix.matchEntire(text) ?: cancelledPrefix.matchEntire(text))?.groupValues?.get(1)
            if (task != null && actionObject(task) == key) changes += FollowUp()
        }
        return changes.singleOrNull()
    }

    fun sameCrossTurnDeadline(left: String?, right: String?): Boolean =
        left?.let(::deadlineDay)?.let { it == right?.let(::deadlineDay) } == true

    fun sameActionAndObject(left: String, right: String): Boolean = actionObject(left)?.let { it == actionObject(right) } == true

    fun containsExactAssignment(spoken: String, title: String): Boolean {
        val expected = actionObject(title) ?: return false
        return sentence.findAll(spoken).any { match ->
            val statement = compact(match.value)
            val marker = assignment.find(statement) ?: return@any false
            val verb = action.find(statement, marker.range.last + 1) ?: return@any false
            if (actionKey(verb.value) != expected.first) return@any false
            val tail = statement.substring(verb.range.last + 1)
            val objectText = when {
                tail.isNotEmpty() -> tail
                else -> {
                    val prefix = statement.substring(marker.range.last + 1, verb.range.first)
                    val front = maxOf(prefix.lastIndexOf('把'), prefix.lastIndexOf('将'))
                    if (front >= 0) prefix.substring(front + 1) else statement.substring(0, marker.range.first)
                }
            }
            objectText == expected.second && explicitAction(spoken, match.value.trim(), title)
        }
    }

    fun connectsReschedule(title: String, owner: String, originalDue: String?, changes: List<String>, targetDue: String): Boolean {
        var due = originalDue ?: return false
        val superseded = mutableSetOf<String>()
        var changed = false
        for (statement in changes) {
            val change = followUp(title, owner, due, statement)
            changed = change != null
            if (change == null) {
                if (superseded.any { old ->
                        followUp(title, owner, old, statement)?.let { !sameCrossTurnDeadline(it.newDue, due) } == true
                    }) return false
                continue
            }
            val newDue = change.newDue ?: return false
            superseded += due
            due = newDue
        }
        return changed && sameCrossTurnDeadline(due, targetDue)
    }

    fun requiresDeadlineReview(existing: UserTask?, candidate: TaskCandidate?): Boolean =
        existing != null && candidate != null && candidate.dueText != null &&
            candidate.dueText != existing.dueText && !sameCrossTurnDeadline(candidate.dueText, existing.dueText)

    private fun deadlineDay(value: String): String? = dueDay.matchEntire(compact(value))?.groupValues?.get(1)
        ?.replace('天', '日')

    private fun actionObject(value: String): Pair<String, String>? {
        val text = compact(value)
        val verb = action.find(text)?.takeIf { it.range.first == 0 } ?: return null
        val target = text.substring(verb.range.last + 1)
        return if (target.length >= 2 && target !in generic) actionKey(verb.value) to target else null
    }

    fun matches(candidate: TaskCandidate, row: Utterance?): Boolean =
        row != null && candidate.recordingId == row.recordingId && candidate.sourceId == row.id &&
            candidate.sourceRevision == row.revision && eligible(row, candidate.quote, candidate.text, candidate.dueText)

    fun blocksAnotherCandidate(previous: TaskCandidate, row: Utterance, currentRun: (String) -> Boolean): Boolean =
        previous.status == "ACCEPTED" || previous.status == "REJECTED" ||
            previous.status == "PENDING" && matches(previous, row) && currentRun(previous.runId)

    @JvmOverloads
    fun eligible(row: Utterance, quote: String, title: String, due: String? = null): Boolean =
        row.final && !row.hidden && !TranscriptReducer.isPartialFileRecovery(row) && explicitAction(row.displayText, quote, title, due)

    /** Only the cited clause that assigns this action can supply its owner and spoken deadline. */
    private val allocationBoundary = Regex("[，,、。！？!?；;\\r\\n]+|(?:之后|随后|然后|接着|另外|同时|并且|后|再|并)(?=由|请|麻烦|委托|我(?:来|会|负责))")
    fun assignmentClauses(source: String, quote: String, title: String, due: String?): List<String> {
        if (!explicitAction(source, quote, title, due)) return emptyList()
        val quoteAt = source.indexOf(quote)
        val result = mutableListOf<String>()
        var start = 0
        var afterLink = false
        fun collect(end: Int) {
            val part = quote.substring(start, end).trim()
            if (part.isNotEmpty() && (supportsAction(part, part, title) || afterLink && directedHandoff(part, title))) result += part
        }
        for (boundary in allocationBoundary.findAll(quote)) {
            collect(boundary.range.first)
            val first = quote.substring(start, boundary.range.first).trim()
            val leadIn = source.substring(0,quoteAt + start).takeLastWhile { it !in "。！？!?；;\r\n" }
            afterLink = boundary.value.first().isLetter() && assignment.find(first)?.range?.first == 0 &&
                !followUpUncertain.containsMatchIn(leadIn + first) && !tentative.containsMatchIn(leadIn + first)
            start = boundary.range.last + 1
        }
        collect(quote.length)
        return result
    }

    /** “后由李工发送验收合同” borrows the assignment from the already verified first clause. */
    private fun directedHandoff(part: String, title: String): Boolean {
        if (!part.startsWith("由") || tentative.containsMatchIn(part)) return false
        val verb = action.find(part, 1) ?: return false
        val actor = part.substring(1, verb.range.first).trim()
        if (actor.isEmpty() || nonAssignment.containsMatchIn(actor) || possible.containsMatchIn(actor)) return false
        val target = actionObject(title) ?: return false
        return actionObject(part.substring(verb.range.first)) == target
    }

    fun spokenDeadline(clause: String, due: String): Boolean {
        val verb = action.find(clause) ?: return false
        val beforeAction = clause.substring(0,verb.range.first)
        if (!Regex("$whenWord|[0-9一二三四五六七八九十]+[月日号点]|[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}").containsMatchIn(due)) return false
        val text = Regex.escape(due)
        return Regex("${text}(?:之前|以前|前|截止|到期|$)").containsMatchIn(beforeAction) ||
            Regex("(?:截止到?|最迟|不晚于)$text(?:前|之前)?$").containsMatchIn(beforeAction)
    }

    private val firstPersonActor = Regex("^(?:好的?[，, ]*)?(?:由)?(?:我|本人)(?=来|负责|会|将|保证|承诺|确认|明天|今天|周|下周|下午|上午)")
    private val ownerModifiers = Regex("(?:(?:来|负责|务必|尽快|在|于|前|后|把|将|会|已经|已|保证|一定|承诺|$whenWord|上午|下午|晚上|\\d+[月日号点时]))*")

    fun namesAssignee(clause: String, owner: String): Boolean {
        if (owner.isBlank()) return false
        val name = Regex.escape(owner.trim())
        val actor = if (owner in setOf("我", "本人", "我来")) firstPersonActor
            else Regex("^(?:(?:请|麻烦|由|交给|委托)$name|$name(?=负责|承诺|确认|会|来))")
        val spoken = clause.trim()
        val named = actor.find(spoken) ?: return false
        val rest = spoken.substring(named.range.last + 1)
        val verb = action.find(rest) ?: return false
        return ownerModifiers.matches(rest.substring(0,verb.range.first))
    }

    @JvmOverloads
    fun explicitAction(source: String, quote: String, title: String, due: String? = null): Boolean {
        val quoteStart = source.indexOf(quote)
        if (quote.isBlank() || quoteStart < 0) return false
        if ("改在" !in source) return supportsAction(source, quote, title)
        val spoken = exampleText.replace(source) { "。".repeat(it.value.length) }
        val quoteEnd = quoteStart + quote.length
        var amended: Boolean? = null
        for (change in revisedDeadline.findAll(spoken)) {
            val (instruction, revised, old) = change.destructured
            val cited = quoteStart <= change.range.first && change.range.first + instruction.length <= quoteEnd
            val addressee = instruction.substringBefore("改在").removePrefix("请")
            if (nonAssignment.containsMatchIn(addressee)) {
                if (cited) return false
                continue
            }
            val operative = instruction.replaceFirst("改在$revised", "在$revised")
            if (!cited) {
                val earlierRequest = quote.substringAfter("请", "")
                val sameAddressee = addressee.isNotEmpty() && earlierRequest.startsWith(addressee) &&
                    earlierRequest.removePrefix(addressee).let { tail ->
                        tail.startsWith("在") || tail.startsWith("于") || weekdayToken.find(tail)?.range?.first == 0
                    }
                if (weekdayToken.findAll(due ?: quote).any { sameDeadlineDay(it.value, old) } &&
                    sameAddressee &&
                    quoteEnd <= change.range.first && supportsAction(operative, operative, title)
                ) return false
                continue
            }
            if (sameDeadlineDay(old, revised)) return false
            if (due != null && due != revised && due != revised + "前") return false
            if (!sameCrossTurnDeadline(followUp(title, addressee, old, spoken)?.newDue, revised)) return false
            // Keep the rest of the turn so a subsequent cancellation can still invalidate this instruction.
            amended = supportsAction(spoken.replaceRange(change.range, operative), operative, title)
        }
        return amended ?: supportsAction(source, quote, title)
    }

    private fun supportsAction(source: String, quote: String, title: String): Boolean {
        if (quote.isBlank() || title.isBlank() || !source.contains(quote) || tentative.containsMatchIn(title)) return false
        val normalizedTitle = compact(title)
        val actionInTitle = action.find(normalizedTitle) ?: return false
        if (deniedAction.containsMatchIn(normalizedTitle.substring(0, actionInTitle.range.first))) return false
        val titleSubject = subjectWords(normalizedTitle.removeRange(actionInTitle.range))
        if (titleSubject.length < 2 || titleSubject in generic) return false
        val key = actionKey(actionInTitle.value)
        val titleParameters = parameters.findAll(normalizedTitle).map { it.value }.toSet()

        val clipped = quote.trim().trim('。', '！', '!')
        if (clipped.isBlank()) return false
        // Quoted UI text may contain an imperative even when nobody assigned that action.
        val sentences = sentence.findAll(exampleText.replace(source, "。")).toList()
        return sentences.withIndex().any sentenceMatches@{ (index, match) ->
            if (tentative.containsMatchIn(match.value)) return@sentenceMatches false
            if (!match.value.contains(clipped)) return@sentenceMatches false
            val clauses = clause.findAll(match.value).toList()
            clauses.withIndex().any clauseMatches@{ (position, part) ->
                val cited = when {
                    part.value.trim().trimEnd('。', '！', '!') in clipped -> compact(part.value)
                    clipped in part.value -> compact(clipped)
                    else -> return@clauseMatches false
                }
                if (!supports(compact(part.value), cited, key, titleSubject, titleParameters)) return@clauseMatches false
                val later = (clauses.asSequence().drop(position + 1).map { it.value } +
                    sentences.asSequence().drop(index + 1).flatMap { clause.findAll(it.value).map { next -> next.value } })
                    .map(::compact).filter { it.isNotEmpty() }
                !withdrawn(later, key, titleSubject)
            }
        }
    }

    private fun supports(
        whole: String, cited: String, key: String, titleSubject: String, titleParameters: Set<String>,
    ): Boolean {
        val start = whole.indexOf(cited)
        if (cited.isBlank() || start == -1) return false
        val end = start + cited.length
        val marker = assignment.find(whole) ?: return false
        if (marker.range.first < start || possible.containsMatchIn(whole.substring(0, marker.range.first))) return false
        val prior = whole.substring(start, marker.range.first)
        val frontedObject = prior.takeUnless { action.containsMatchIn(it) && priorActionEnd.containsMatchIn(it) }.orEmpty()
        val afterMarker = marker.range.last + 1
        val first = action.find(whole, afterMarker) ?: return false
        val prefix = whole.substring(afterMarker, first.range.first)
        if (possible.containsMatchIn(prefix)) return false
        val actions = if ('把' in prefix || '将' in prefix) action.findAll(whole, first.range.first) else sequenceOf(first)
        return actions.any { spoken ->
            if (spoken.range.last >= end || actionKey(spoken.value) != key ||
                deniedAction.containsMatchIn(whole.substring(afterMarker, spoken.range.first))) return@any false
            val argument = frontedObject + whole.substring(afterMarker, spoken.range.first) +
                whole.substring(spoken.range.last + 1, end)
            subjectWords(argument).contains(titleSubject) &&
                parameters.findAll(whole.substring(maxOf(start, marker.range.first), end) + frontedObject)
                    .map { it.value }.toSet().containsAll(titleParameters)
        }
    }

    private fun withdrawn(later: Sequence<String>, key: String, titleSubject: String): Boolean {
        val following = later.toList()
        return following.withIndex().any { (index, text) ->
            val directlyAfter = index == 0 || index == 1 && following.first() == "算了"
            if (directlyAfter && referenceWithdrawal.matches(text) && (text != "算了" || following.size == 1)) return@any true
            if (titleSubject !in text) return@any false
            val actions = action.findAll(text).toList()
            val sameAction = actions.filter { actionKey(it.value) == key }
            val specificallyDenied = sameAction.any { deniedAction.containsMatchIn(text.substring(0, it.range.first)) }
            specificallyDenied || (sameAction.isNotEmpty() || actions.isEmpty()) && withdrawal.containsMatchIn(text)
        }
    }

    private fun compact(value: String): String = nonWord.replace(TaskPolicy.normalized(value), "")
    private fun subjectWords(value: String): String = glue.replace(assignment.replace(value, ""), "")
        .trim('把', '将', '的', '了', '给', '个', '啊', '吧', '呀', '好', '再')

    private fun actionKey(value: String): String = when (value) {
        "发送", "发给", "发" -> "发"
        "提交", "交" -> "提交"
        "修改", "改" -> "修改"
        else -> value
    }
}
