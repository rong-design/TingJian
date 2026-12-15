package cn.anran.aiassistant.direct.export

import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.domain.TaskEvidencePolicy

internal data class BriefItem(val id: String, val section: String, val text: String)

internal fun confirmedBriefTask(task: UserTask, source: Utterance?): BriefItem? {
    if (task.deleted || task.evidenceState != "VALID" || source == null ||
        source.hidden || !source.final || source.recordingId != task.recordingId ||
        source.id != task.sourceId || source.revision != task.sourceRevision ||
        !TranscriptReducer.hasAudioAnchor(source) || !TaskEvidencePolicy.eligible(source, task.quote, task.title, task.dueText)) return null
    val clauses = TaskEvidencePolicy.assignmentClauses(source.displayText,task.quote,task.title,task.dueText)
    val lines = listOfNotNull(task.title,
        task.owner?.takeIf { owner -> owner !in setOf("我","本人","我来") && clauses.any { TaskEvidencePolicy.namesAssignee(it,owner) } }?.let { "负责人 $it" },
        task.dueText?.takeIf { due -> clauses.any { TaskEvidencePolicy.spokenDeadline(it,due) } }?.let { "期限 $it" })
    return BriefItem("task/${task.id}", "已确认待办", lines.joinToString("　"))
}

internal fun externalBrief(items: List<BriefItem>, omitted: Set<String>): ConversationExportContent.Text {
    val paragraphs = buildList {
        add(ExportParagraph("对外简报", ExportParagraphStyle.TITLE))
        for ((label, selected) in items.filterNot { it.id in omitted }.groupBy { it.section }) {
            add(ExportParagraph(label, ExportParagraphStyle.HEADING))
            selected.forEach { add(ExportParagraph(it.text)) }
        }
    }
    return ConversationExportContent.Text(paragraphs, briefItems = items)
}
