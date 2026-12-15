package cn.anran.aiassistant.direct.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

internal data class ConversationQuoteQuery(val from: Long, val until: Long, val name: String?,
    val keyword: String, val asksDate: Boolean) {
    val structured get() = from != 0L || name != null || asksDate
    fun matches(text: String) = text.contains(keyword, ignoreCase = true) && (!asksDate || dateClue.containsMatchIn(text))

    companion object {
        private val searchLead = Regex("^(?:请)?(?:帮我|给我|替我)?(?:搜索|查找|查询|查一下|找一下|找找|查查|回顾|查|找)\\s*")
        private val period = Regex("^(上周|上星期|本周|这周|昨天|今天|上个月|上月|本月)")
        private val speaker = Regex("^(.{1,32}?)(?:说过的|提到过的|提到的|说的)\\s*")
        private val dateClue = Regex("日期|时间|今天|明[天早晚]|后天|(?:上|下|本|这)周|(?:周|星期)[一二三四五六日天]|下月|月底|[0-9一二三四五六七八九十廿]{1,3}[日号点]|[0-9]{1,4}[-./月][0-9]{1,2}")
        fun parse(text: String, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): ConversationQuoteQuery? {
            var terms = text.trim().trimEnd('。','？','?').trim()
            if (terms.isEmpty() || terms.length > 160 || terms.any(Char::isISOControl)) return null
            val afterLead = terms.replaceFirst(searchLead, "")
            if (afterLead != terms && (period.containsMatchIn(afterLead) || speaker.containsMatchIn(afterLead))) terms = afterLead
            val span = period.find(terms)
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val month = today.withDayOfMonth(1)
            val dates = when (span?.value) {
                "上周","上星期" -> monday.minusWeeks(1) to monday
                "本周","这周" -> monday to monday.plusWeeks(1)
                "昨天" -> today.minusDays(1) to today
                "今天" -> today to today.plusDays(1)
                "上个月","上月" -> month.minusMonths(1) to month
                "本月" -> month to month.plusMonths(1)
                else -> null
            }
            if (span != null) terms = terms.substring(span.range.last+1).trim().removePrefix("的").trim()
            val who = speaker.find(terms)
            if (who != null) terms = terms.substring(who.range.last+1).trim()
            val asksDate = terms.length > 2 && listOf("日期","时间").any(terms::endsWith)
            if (asksDate) terms = terms.dropLast(2).removeSuffix("的").trim()
            val name = who?.groupValues?.get(1)?.trim()?.ifEmpty { null }
            return ConversationQuoteQuery(dates?.first?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: 0L,
                dates?.second?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE, name, terms, asksDate)
        }
    }
}
