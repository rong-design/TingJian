package cn.anran.aiassistant.direct.export

import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonDetails
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.identity.ConversationSpeaker
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import cn.anran.aiassistant.direct.identity.canDisplayTalkSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The exported view and the published reading use the same visible turns and field allowlist. */
internal object TranscriptHeading {
    private val dateTime = DateTimeFormatter.ofPattern("uuuu年M月d日 HH:mm:ss", Locale.ROOT)
    private val lineBreak = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+")
    private fun singleLine(text: String) = text.replace(lineBreak, " ").trim()

    fun lines(title: String, start: Long?, end: Long?, people: List<String>,
              zone: ZoneId = ZoneId.systemDefault()): List<String> {
        val format = dateTime.withZone(zone)
        fun date(time: Long?) = time?.takeIf { it > 0 }?.let { format.format(Instant.ofEpochMilli(it)) } ?: "未记录"
        return buildList {
            add(singleLine(title).ifBlank { "会话记录" })
            add("录音开始：${date(start)}")
            add("录音结束：${date(end)}")
            if (people.isNotEmpty()) {
                add("人物信息")
                addAll(people)
            }
        }
    }

    fun people(store: LocalStore, rows: List<Utterance>, decisions: Map<String, HistorySpeakerDecision>,
               people: List<Person>): List<String> =
        personLines(rows, decisions, people, store.personDetails()::get)

    internal fun personLines(rows: List<Utterance>, decisions: Map<String, HistorySpeakerDecision>,
                             people: List<Person>, details: (String) -> PersonDetails?): List<String> {
        val byId = people.associateBy { it.id }
        return rows.asSequence().filter { it.final && !it.hidden && it.displayText.isNotBlank() }
            .mapNotNull { row ->
                val decision = decisions[row.id]
                val id = (decision?.speaker as? ConversationSpeaker.Person)?.id
                id?.takeIf { decision.canDisplayTalkSource(it) }
            }.distinct().mapNotNull { id ->
                val person = byId[id]?.takeIf { !it.deleted && it.mergedInto == null && it.name.isNotBlank() }
                    ?: return@mapNotNull null
                personLine(person, details(id))
            }.toList()
    }

    private fun personLine(person: Person, details: PersonDetails?): String = buildList<String> {
        fun field(label: String, value: String?) {
            val text = singleLine(value.orEmpty())
            if (text.isNotEmpty()) add("$label：$text")
        }
        field("姓名", person.name)
        field("别名", person.aliases.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString("、"))
        field("公司", person.company)
        field("职务", person.position)
        field("职业", person.profession)
        field("性别", details?.gender)
        if (details?.observedAge != null && !details.observedOn.isNullOrBlank()) {
            field("年龄观察", "${details.observedOn} · ${details.observedAge} 岁")
        }
    }.joinToString("，")
}
