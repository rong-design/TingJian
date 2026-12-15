package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.outlined.Place
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import cn.anran.aiassistant.direct.capture.CaptureView

@Composable
internal fun RecorderSettingsSheet(
    capture: CaptureView,
    generation: Long,
    onClose: () -> Unit,
    onSystemAudioEnabled: () -> Unit,
    extras: @Composable ColumnScope.() -> Unit = {},
    header: @Composable ColumnScope.() -> Unit = {},
    actions: @Composable ColumnScope.() -> Unit,
) {
    val logical=capture.logicalId?:capture.pausedEndLogical
    var advanced by remember { mutableStateOf<String?>(null) }
    var details by remember { mutableStateOf(false) }
    val locationFocus = remember { FocusRequester() }
    val analysisFocus = remember { FocusRequester() }
    var advancedFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var field by remember { mutableStateOf<QuickSelectionField?>(null) }
    var returnTo by remember { mutableStateOf<QuickSelectionField?>(null) }
    val fieldFocus = remember { QuickSelectionField.entries.associateWith { FocusRequester() } }
    fun back() { field = null; advanced = null }
    fun select(next: QuickSelectionField) {
        if (field == next) back()
        else {
            returnTo = next
            advancedFocus = null
            field = next
        }
    }
    val current = field
    val rowModifier: (QuickSelectionField) -> Modifier = { Modifier.focusRequester(fieldFocus.getValue(it)) }
    RecordingSettingsPanel(
        advanced ?: current?.title ?: if(logical!=null)"对话设置" else "本场设置",
        onClose,
        onBack = if (current != null || advanced!=null) ::back else null,
        returnFocus = if (current == null && advanced==null) advancedFocus ?: returnTo?.let { fieldFocus.getValue(it) } else null,
        footer = if(logical!=null && current==null && advanced==null) actions else null,
    ) {
        if (advanced == "记录位置") SessionLocationSettings()
        else if (advanced == "会后整理") AnalysisSettings(includePostMeeting=true)
        else {
            if(current==null)header()
            QuickDeviceFields(
                capture, generation, current, onExpand = ::select,
                onSystemAudioEnabled = onSystemAudioEnabled, showAudition = true, separatePage = true,
                rowModifier = rowModifier,
            )
            if (current == null) {
                LiveParticipantPicker(logical,inSheet=true)
                ActiveProjectField(logical,generation,inSheet=true)
                RecordLocationSwitch()
                Box(Modifier.focusRequester(analysisFocus)){
                    SettingRow("会后整理",icon=JournalIcons["BookOpen"]){
                        advancedFocus=analysisFocus;advanced="会后整理"
                    }
                }
                SettingRow("更多设置",if(details)"收起" else "展开",JournalIcons["SlidersHorizontal"]){details=!details}
                if(details){
                    Box(Modifier.focusRequester(locationFocus)){
                        SettingRow("位置与地名",icon=JournalIcons["MapPin"]){
                            advancedFocus=locationFocus;advanced="记录位置"
                        }
                    }
                    extras()
                }
                if(logical==null)actions()
            }
        }
    }
}

@Composable
private fun RecordingSettingsPanel(
    title: String,
    onClose: () -> Unit,
    onBack: (() -> Unit)?,
    returnFocus: FocusRequester?,
    footer: (@Composable ColumnScope.() -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    WorkbenchBottomPanel(
        title = title,
        onClose = onClose,
        onBack = onBack,
        returnFocus = returnFocus,
        footer = if (footer==null) null else { _ -> Column(Modifier.fillMaxWidth(),content=footer) },
        content = content,
    )
}
