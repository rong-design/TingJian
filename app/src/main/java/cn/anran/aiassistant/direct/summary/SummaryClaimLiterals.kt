package cn.anran.aiassistant.direct.summary

/** Selecting a genuine excerpt alone does not prove a generated number or deadline. */
internal object SummaryClaimLiterals {
    private const val HAN = "零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟"
    private const val AMOUNT = "(?:万亿|百万|千万|万|亿|千)?(?:人民币|美元|欧元|港元|日元|元|块钱|块|圆|%|％|‰)"
    private const val NUMBER = """(?:\p{Nd}+(?:[,，]\p{Nd}{3})*(?:[.．]\p{Nd}+)?)"""
    // A bare space before a date must not let the number branch consume its year first.
    private const val NUMBER_PREFIX = """(?:[+＋−－负負-][¥￥\x24€]?|[¥￥\x24€])"""
    private val literals = Regex(
        """(?:\p{Nd}{4}年)?\p{Nd}{1,2}月\p{Nd}{1,2}[日号號]?""" +
            """|(?:\p{Nd}{4}[-/])?\p{Nd}{1,2}[-/]\p{Nd}{1,2}""" +
            """|(?:上|这|本|下|下下)?(?:周|星期|礼拜)[一二三四五六日天]""" +
            """|(?:前天|昨天|今天|明天|后天|大后天|今晚|明早|明晚|本月|下月)""" +
            """|(?:$NUMBER_PREFIX\s*)?$NUMBER(?:\s*(?:$AMOUNT|[年月日号號时分点]|万|亿))?""" +
            """|(?:负|負)?[$HAN]+(?:[点點][$HAN]+)?(?:$AMOUNT|[年月日号號时分点]|[万亿][$HAN]*)"""
    )
    private fun values(text: String) = literals.findAll(text).map { it.value.trim() }

    // Bind the stated person and action within one clause. Do not infer equivalent tasks.
    private data class Assignment(val actor: String, val verb: String, val action: String)
    private val clauses = Regex("""[，,。；;、！？!?\r\n]+""")
    private const val NAME = """[\p{IsHan}A-Za-z·]"""
    private const val AUX = """\s*(?:将会|将|会|来)?\s*"""
    private val directed = Regex("""(.*?)(?:由|交给|委托)\s*($NAME{1,8}?)$AUX(负责(?!人)|执行|落实|处理)\s*(.*)""")
    private val direct = Regex("""(?:请|麻烦)?\s*($NAME{1,4}?)${AUX}负责(?!人)\s*(.*)""")
    private val title = Regex("""(.*?)(?:负责人|责任人)(?:是|为|[：:])\s*($NAME{1,8})""")

    private fun assignments(text: String): List<Assignment> = clauses.split(text).mapNotNull { part ->
        val clause = part.trim()
        directed.matchEntire(clause)?.let {
            val (before, actor, verb, after) = it.destructured
            if (before.trimEnd().endsWith("不") || listOf("不是","并非","无需","不再","取消","未曾","没有").any { prefix ->
                    before.trimEnd().endsWith(prefix)
                }) return@mapNotNull null
            return@mapNotNull Assignment(actor, verb, after.ifBlank { before.trim() })
        }
        direct.matchEntire(clause)?.let {
            val (actor, action) = it.destructured
            return@mapNotNull Assignment(actor, "负责", action)
        }
        title.matchEntire(clause)?.let {
            val (action, actor) = it.destructured
            Assignment(actor, "负责", action.trim())
        }
    }

    fun supported(claim: String, quotes: List<String>): Boolean {
        val evidence = quotes.flatMap { values(it).toList() }.toSet()
        if (!values(claim).all { it in evidence }) return false
        val claimed = assignments(claim)
        if (claimed.isEmpty()) return true
        val spoken = quotes.flatMap(::assignments)
        return claimed.all { expected ->
            spoken.any { source ->
                source.actor == expected.actor && source.verb == expected.verb &&
                    (expected.action.isEmpty() || source.action == expected.action)
            }
        }
    }
}
