package cn.anran.aiassistant.direct.capture

/** A single assistant name can address an already open discussion. */
internal object DiscussionAddress {
    private val name = Regex("^\\s*小[听聽](?:[，,：:\\s]+|(?=你|请|帮我|我们|先|退出|结束|参考|结合|根据|综合|基于|引用))")
    private val followUp = Regex("^(?:(?:那|那么)[，,\\s]*你(?:觉得呢|怎么看呢?|怎么想呢?|有什么建议)|" +
        "(?:那[，,\\s]*)?你(?:能不能|可以|能)(?:再)?(?:解释一下|举个例子|举一个例子|说得具体一点)(?:吗|呢)?)[。！？!?\\s]*$")
    private val aside = Regex("^(?:嗯+|呃+|哦+|好(?:的)?|是的|对[对的]?|收到|(?:稍|请稍)?等一下|" +
        "(?:让我|我先|我)(?:想想|想一想|想一下|捋一下))[。！!，,、\\s]*$")

    fun passingRemark(text: String) = aside.matches(text.trim())

    fun question(raw: String): String? {
        val prefix = name.find(raw) ?: return null
        val following = raw.substring(prefix.range.last + 1).trim()
        return following.takeIf { it.length in 1..400 && !it.startsWith("小听") && !it.startsWith("小聽") && !passingRemark(it) }
    }

    fun followUp(raw: String): String? = raw.trim().takeIf(followUp::matches)
}
