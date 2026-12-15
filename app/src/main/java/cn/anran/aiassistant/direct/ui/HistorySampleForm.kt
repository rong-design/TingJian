package cn.anran.aiassistant.direct.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.anran.aiassistant.direct.capture.recordingTime
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.DetailSampleTarget
import cn.anran.aiassistant.direct.identity.VoiceWindow
import java.util.Locale

/** Only display uses the conversation clock. PCM and sample IDs use the original physical interval. */
internal fun historySampleTime(window: VoiceWindow, timelineOffset: Long): String {
    val start = recordingTime((timelineOffset + window.start) / 16_000)
    val end = recordingTime((timelineOffset + window.end) / 16_000)
    val duration = String.format(Locale.ROOT, "%.1f", (window.end - window.start) / 16_000.0).removeSuffix(".0")
    return "$start – $end  ·  $duration 秒"
}

/** Transient per-clip state. Only beginSubmission hands an owner to the registration transaction. */
internal class HistorySampleForm(private val reviewRequired: Boolean = false) {
    enum class Page { CONFIRM, PICK, CREATE }
    var page by mutableStateOf(Page.CONFIRM)
        private set
    var chosen by mutableStateOf<Person?>(null)
        private set
    var name by mutableStateOf("")
        private set
    var query by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
    var heard by mutableStateOf(false)
        private set
    var confirmed by mutableStateOf(false)
        private set
    private var draft: DetailSampleTarget.Draft? = null

    fun heardPlayback() { heard = true }
    fun confirm(value: Boolean) { if (!busy && heard) confirmed = value }

    fun pick() {
        if (busy) return
        confirmed = false
        error = ""
        page = Page.PICK
    }

    fun choose(person: Person?) {
        if (busy) return
        confirmed = false
        chosen = person?.takeUnless { it.deleted || it.mergedInto != null }
        if (person != null && chosen == null) error = "人物资料已变化，请重新选择"
        page = Page.CONFIRM
    }

    fun create(initial: String) {
        if (busy) return
        page = Page.CREATE
        edit(initial.trim().takeIf { it.length <= 40 }.orEmpty())
    }

    fun edit(value: String) {
        if (busy || value.length > 40) return
        if (name.trim() != value.trim()) { draft = null; confirmed = false }
        name = value
        error = ""
    }

    fun back() {
        if (busy) return
        error = ""
        if (page == Page.CREATE) {
            edit("")
            page = Page.PICK
        } else page = Page.CONFIRM
    }

    fun canSubmit(people: List<Person>): Boolean = !busy && (!reviewRequired || heard && confirmed) && when (page) {
        Page.CONFIRM -> chosen?.let { it in people } == true
        Page.PICK -> false
        Page.CREATE -> name.isNotBlank()
    }

    fun beginSubmission(people: List<Person>): DetailSampleTarget? {
        if (!canSubmit(people)) return null
        val target = when (page) {
            Page.CONFIRM -> DetailSampleTarget.Existing(requireNotNull(chosen))
            Page.CREATE -> draft ?: DetailSampleTarget.Draft(name).also { draft = it }
            Page.PICK -> return null
        }
        error = ""
        busy = true
        return target
    }

    fun failed(cause: Exception) {
        busy = false
        confirmed = false
        error = when (cause.message) {
            DetailSampleTarget.DUPLICATE_NAME -> DetailSampleTarget.DUPLICATE_NAME
            "此片段已经关联样本，请勿重复登记" -> "该片段已有样本，请到人物页查看登记状态"
            "原音仍在收口，请稍后重试" -> "原音仍在保存，请稍后重试"
            else -> "登记未完成，请核对人物、片段和授权后重试"
        }
    }
}
