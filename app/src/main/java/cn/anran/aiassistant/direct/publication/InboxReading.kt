package cn.anran.aiassistant.direct.publication

import cn.anran.aiassistant.direct.capture.recordingTime
import cn.anran.aiassistant.direct.summary.SummaryClaimPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** The reading fields are projections. The stored JSON and publication key remain the source of truth. */
internal object InboxReading {
    private const val MAX_CELL = 90_000
    const val LEGACY_REVIEWED_SPEAKER = "未确认发言人"
    val versionColumns = mapOf(
        "reading_title" to ("标题" to "singleLineText"),
        "reading_minutes" to ("听见纪要" to "multilineText"),
        "reading_body" to ("可读正文" to "multilineText"),
        "reading_source" to ("阅读来源版本" to "singleLineText"),
        "reading_digest" to ("阅读校验值" to "singleLineText"),
    )
    val partColumns = mapOf(
        "reading_title" to ("阅读标题" to "singleLineText"),
        "reading_body" to ("可读正文" to "multilineText"),
        "reading_digest" to ("阅读校验值" to "singleLineText"),
    )
    private val minuteHeadings = linkedMapOf(
        "summary" to "整体摘要", "decisions" to "明确决定", "open_questions" to "未核实 / 分歧",
        "tasks" to "待办候选（任务页确认）", "people" to "人物事实候选（未入档）",
    )

    fun digest(key: String, fields: Map<String, String>) =
        InboxContent.hash(key + fields.toSortedMap().entries.joinToString("") { (role, value) ->
            "\n$role:${value.length}:$value"
        })

    data class Local(val offsets: Map<String, Long>, val speakers: Map<String, String>, val unlocated: Set<String>,
                     val reviewedSpeakers: Boolean = false, val correctedSpeakers: Map<String, String> = emptyMap(),
                     val originalSpeakers: Map<String, String> = emptyMap()) {
        fun encode() = JSONObject().put("offsets", JSONObject(offsets)).put("speakers", JSONObject(speakers))
            .put("unlocated", JSONArray(unlocated.sorted()))
            .also {
                if (reviewedSpeakers) it.put("reviewed_speakers",true)
                if (correctedSpeakers.isNotEmpty()) it.put("corrected_speakers", JSONObject(correctedSpeakers))
                if (originalSpeakers.isNotEmpty()) it.put("original_speakers", JSONObject(originalSpeakers))
            }
        companion object {
            fun decode(value: JSONObject): Local {
                val offsets = value.getJSONObject("offsets")
                val speakers = value.getJSONObject("speakers")
                val unresolved = value.getJSONArray("unlocated")
                val corrected = value.optJSONObject("corrected_speakers")
                val original = value.optJSONObject("original_speakers")
                return Local(offsets.keys().asSequence().associateWith(offsets::getLong),
                    speakers.keys().asSequence().associateWith(speakers::getString),
                    List(unresolved.length(), unresolved::getString).toSet(), value.optBoolean("reviewed_speakers",false),
                    corrected?.let { labels -> labels.keys().asSequence().associateWith(labels::getString) }.orEmpty(),
                    original?.let { labels -> labels.keys().asSequence().associateWith(labels::getString) }.orEmpty())
            }
        }
    }

    internal data class SpeakerAt(val position:String,val name:String)
    internal class Labels(private val section:InboxContent.Section,private val local:Local?) {
        private val aliases = linkedMapOf<String,String>()
        private val firstRecording = fragments(section.parts.first()).first().getString("recording")
        fun at(fragment:JSONObject):SpeakerAt {
            val id = fragment.getString("id")
            val localName = local?.correctedSpeakers?.get(id)?.takeIf { section.kind == InboxContent.Kind.CORRECTED }
                ?: local?.speakers?.get(id)
            // Old published rows are immutable; their stored reading context reproduces the original digest.
            val pinned = local?.originalSpeakers?.get(id)?.takeIf { section.kind == InboxContent.Kind.ORIGINAL }
            val anonymous=pinned ?: if(local?.reviewedSpeakers==true) localName ?: LEGACY_REVIEWED_SPEAKER else {
                val old = if(fragment.isNull("speaker")) "匿名发言人" else
                    aliases.getOrPut("${fragment.getString("recording")}|${fragment.getString("speaker")}") { "发言人 ${letters(aliases.size+1)}" }
                localName.takeIf { section.kind == InboxContent.Kind.CORRECTED } ?: old
            }
            val name=when {
                fragment.getString("role")=="ASSISTANT_REPLY" -> "小听（助手）"
                !fragment.isNull("verified_person") -> fragment.getString("verified_person")
                else -> anonymous
            }
            return SpeakerAt(position(fragment,firstRecording,local),name)
        }
    }
    fun frozenOriginalSpeakers(section: InboxContent.Section, local: Local?): Map<String,String> {
        require(section.kind == InboxContent.Kind.ORIGINAL)
        val labels = Labels(section,local)
        return buildMap {
            for (fragment in section.parts.asSequence().flatMap { fragments(it).asSequence() }) {
                val name = labels.at(fragment).name
                if (fragment.isNull("verified_person") && fragment.getString("role") != "ASSISTANT_REPLY")
                    put(fragment.getString("id"),name)
            }
        }
    }

    fun parts(section: InboxContent.Section, local: Local?): List<String> {
        if (section.kind == InboxContent.Kind.REVISION_HISTORY) return section.parts.map { part ->
            fragments(part).joinToString("\n\n") { event ->
                val label=when(event.getString("edit_kind")){
                    "TITLE_OVERRIDE" -> "人工改题"
                    "TEXT" -> "人工改文"
                    else -> "人工更正人物"
                }
                "修改 "+event.getLong("sequence")+" · "+label+"\n"+event.getString("text")
            }
        }
        if (section.kind == InboxContent.Kind.MINUTES) return listOf(minutes(section))
        val labels=Labels(section,local)
        return section.parts.map { part ->
            fragments(part).joinToString("\n") { fragment ->
                val (position,speaker)=labels.at(fragment)
                val continuation = if (fragment.getInt("offset_utf16") > 0) "（续）" else ""
                "$position　$speaker$continuation：${fragment.getString("text")}"
            }
        }
    }

    fun manifest(batch: InboxContent.Publication): Map<String, String> {
        val corrected = batch.readingSections.getValue(InboxContent.Kind.CORRECTED)
        val original = batch.readingSections.getValue(InboxContent.Kind.ORIGINAL)
        val header = batch.transcriptHeader?.let { "$it\n\n转写正文\n" } ?: batch.recordingPeriod?.let { period ->
            val formatter = java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", java.util.Locale.ROOT)
                .withZone(java.time.ZoneId.of("Asia/Shanghai"))
            fun date(ms: Long?) = ms?.let { formatter.format(Instant.ofEpochMilli(it)) + "（北京时间）" } ?: "未记录"
            "录音开始　${date(period.start)}\n录音结束　${date(period.end)}\n\n"
        }.orEmpty()
        val transcript = if (batch.linkedTranscript) {
            if (batch.speakerOverlay == null) "正文沿用已核验的转写分段。"
            else JSONArray(batch.speakerOverlay).let { edits ->
                val changes = (0 until edits.length()).map(edits::getJSONObject).joinToString("\n") { e ->
                    "${e.getString("position")}　${e.getString("before")} → ${e.getString("after")}"
                }
                "本版发言人更正\n$changes\n\n完整原话见关联的转写分段。"
            }
        } else if (corrected.size == 1 && corrected.single().length + header.length <= MAX_CELL) corrected.single()
            else if (batch.recordingSources != null) "转写共 ${corrected.size} 段，请按「转写分段」中的顺序阅读。"
            else "转写共 ${corrected.size} 段。请在「内容分段」按会话键、校正版内容版本和数字段号查看。"
        return mapOf(
            "reading_title" to (batch.title?.takeIf(String::isNotBlank) ?: Instant.ofEpochMilli(batch.startedAt).toString()),
            "reading_minutes" to ((if (batch.transcriptHeader == null) header else "") + (batch.minutes?.let { batch.readingSections.getValue(it.kind).single() } ?: when (batch.minutesState) {
                InboxContent.MinutesState.DISABLED -> "会后纪要未开启。"
                InboxContent.MinutesState.NO_SOURCES -> "本会话没有可生成纪要的内容。"
                InboxContent.MinutesState.PAUSED -> "转写已就绪，纪要生成已暂停。请在听见查看原因。"
                else -> "会后纪要尚未生成。"
            })),
            "reading_body" to (header + transcript),
            "reading_source" to ("CORRECTED:${batch.corrected.version}; " +
                if (original == corrected && batch.speakerOverlay == null) "ORIGINAL:与校正版相同"
                else "ORIGINAL:${batch.original.version}"),
        )
    }

    fun part(batch: InboxContent.Publication, part: InboxContent.Part): Map<String, String> {
        val bodies = batch.readingSections.getValue(part.kind)
        val label = when (part.kind) {
            InboxContent.Kind.MINUTES -> "听见纪要"
            InboxContent.Kind.ORIGINAL -> "原始转写"
            InboxContent.Kind.CORRECTED -> "转写"
            InboxContent.Kind.REVISION_HISTORY -> "修改记录"
        }
        if (part.kind == InboxContent.Kind.MINUTES && part.index > 0) return emptyMap()
        val title = if (part.kind == InboxContent.Kind.REVISION_HISTORY) "$label · 第 "+(part.index+1)+" 段" else if (bodies.size == 1) label else "$label · 第 ${part.index + 1} 段，共 ${bodies.size} 段"
        val prefix = batch.transcriptHeader?.takeIf { part.index == 0 && bodies.size > 1 &&
            part.kind in setOf(InboxContent.Kind.ORIGINAL, InboxContent.Kind.CORRECTED) &&
            it.length + bodies.first().length < MAX_CELL }?.let { "$it\n\n转写正文\n" }.orEmpty()
        return mapOf("reading_title" to title, "reading_body" to (prefix + bodies[part.index]))
    }

    private fun fragments(part: InboxContent.Part): List<JSONObject> {
        val array = JSONArray(part.payload)
        return List(array.length(), array::getJSONObject)
    }

    private fun minutes(section: InboxContent.Section): String {
        val raw = buildString {
            for (part in section.parts) for (fragment in fragments(part)) {
                require(fragment.getInt("offset_utf16") == length)
                append(fragment.getString("text"))
            }
        }
        val value = JSONObject(raw)
        return buildList {
            for ((field, title) in minuteHeadings) {
                val items = value.optJSONArray(field) ?: continue
                val visible = SummaryClaimPolicy.itemIndices(field, items)
                if (visible.isEmpty()) continue
                add(title)
                for (index in visible) {
                    val entry = items.getJSONObject(index)
                    val details = listOf("owner_text" to "负责人", "due_text" to "时间").mapNotNull { (key, label) ->
                        (entry.opt(key) as? String)?.takeIf(String::isNotBlank)?.let { "$label $it" }
                    }
                    add("• " + (listOf(entry.getString("text")) + details).joinToString(" · "))
                }
            }
        }.joinToString("\n").ifBlank { "本次纪要没有提炼出可记录的内容。" }
    }

    private fun position(fragment: JSONObject, firstRecording: String, local: Local?): String {
        val recording = fragment.getString("recording")
        val exact = local?.offsets?.get(recording)
        if (fragment.getString("id") in local?.unlocated.orEmpty() && fragment.optString("position_kind") != "FILE_CLIP_RANGE")
            return "时间未定位"
        val offset = exact ?: if (recording == firstRecording) 0L else return "时间未定位"
        val start = fragment.getLong("start_sample")
        val end = fragment.getLong("end_sample")
        if (offset !in 0..Long.MAX_VALUE / 2 || start !in 0..Long.MAX_VALUE / 2 || end !in start..Long.MAX_VALUE / 2)
            return "时间未定位"
        val from = recordingTime((offset + start) / 16_000)
        return when (fragment.optString("position_kind")) {
            "FILE_CLIP_RANGE" -> "$from–${recordingTime((offset + end) / 16_000)}（音频范围）"
            "QUESTION_ANCHOR" -> "约 $from"
            "UNLOCATED" -> "时间未定位"
            else -> if (exact != null) from else "约 $from"
        }
    }

    private fun letters(number: Int): String = buildString {
        var index = number
        while (index > 0) {
            index--
            append(('A'.code + index % 26).toChar())
            index /= 26
        }
        reverse()
    }
}
