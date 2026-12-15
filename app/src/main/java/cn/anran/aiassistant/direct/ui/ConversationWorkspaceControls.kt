package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.export.ConversationExportFormat
import cn.anran.aiassistant.direct.export.ConversationExportSelection

internal enum class ConversationView(val label: String) {
    TRANSCRIPT("转写"), MINUTES("纪要"), TASKS("待办"), CHAPTERS("章节"), MAP("导图"),
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConversationViewTabs(view: ConversationView, onSelect: (ConversationView) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val equalWidths = maxWidth >= (240 * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp
        val tabs = ConversationView.entries
        val focus = remember { tabs.associateWith { FocusRequester() } }
        val reduced = LocalReducedMotion.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
        val step = maxWidth / tabs.size
        val x by animateDpAsState(step * view.ordinal + (step - 30.dp) / 2, tween(if (reduced) 0 else 350), label = "详情标签")
        if (equalWidths) Box(Modifier.align(Alignment.BottomStart).offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(),0) }.width(30.dp).height(3.dp)
            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(50)))
        Row(
            (if (equalWidths) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState()))
                .selectableGroup(),
        ) {
            for (item in tabs) {
                val selected = view == item
                val requester = remember { BringIntoViewRequester() }
                LaunchedEffect(selected, equalWidths) {
                    if (selected && !equalWidths) { withFrameNanos { }; requester.bringIntoView() }
                }
                Column(
                    (if (equalWidths) Modifier.weight(1f) else Modifier.widthIn(min = 56.dp))
                        .bringIntoViewRequester(requester)
                        .focusRequester(focus.getValue(item))
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            val destination = when (event.key) {
                                Key.DirectionLeft -> tabs[(item.ordinal - 1).coerceAtLeast(0)]
                                Key.DirectionRight -> tabs[(item.ordinal + 1).coerceAtMost(tabs.lastIndex)]
                                Key.MoveHome -> tabs.first()
                                Key.MoveEnd -> tabs.last()
                                else -> return@onPreviewKeyEvent false
                            }
                            onSelect(destination)
                            focus.getValue(destination).requestFocus()
                            true
                        }
                        .heightIn(min = 48.dp)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(item) })
                        .padding(top = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        item.label, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp), maxLines = 1,
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(
                        Modifier.padding(top = 8.dp).width(40.dp), thickness = 2.dp,
                        color = if (!equalWidths && selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    )
                }
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/** Each pane owns its version-specific export action. Detaching it must also disable export. */
internal val LocalWorkspaceExport = compositionLocalOf<MutableState<(() -> Unit)?>?> { null }

@Composable
internal fun WorkspaceActions(view: ConversationView, onInfo: () -> Unit, enabled: Boolean, onClick: () -> Unit) {
    val header = LocalWorkspaceExport.current
    if (header == null) {
        WorkspaceIcons(view, onInfo, onClick.takeIf { enabled })
    } else {
        val latest by rememberUpdatedState(onClick)
        DisposableEffect(header, enabled, view) {
            val action: () -> Unit = { latest() }
            if (enabled) header.value = action
            onDispose { if (header.value === action) header.value = null }
        }
    }
}

@Composable
internal fun WorkspaceIcons(view: ConversationView, onInfo: () -> Unit, export: (() -> Unit)?) {
    IconButton(onClick = onInfo, modifier = Modifier.size(48.dp)) {
        Icon(JournalIcons["Info"], contentDescription = "会话信息", modifier = Modifier.size(21.dp))
    }
    IconButton(onClick = { export?.invoke() }, enabled = export != null, modifier = Modifier.size(48.dp)) {
        Icon(JournalIcons["Share"], contentDescription = "导出${view.label}", modifier = Modifier.size(21.dp))
    }
}

internal fun ConversationExportSelection.formats(): List<ConversationExportFormat> = when (this) {
    is ConversationExportSelection.Transcript, is ConversationExportSelection.Minutes, is ConversationExportSelection.Chapters ->
        listOf(ConversationExportFormat.WORD, ConversationExportFormat.TXT)
    ConversationExportSelection.Tasks -> listOf(ConversationExportFormat.CSV)
    is ConversationExportSelection.Map -> listOf(ConversationExportFormat.PNG, ConversationExportFormat.OPML)
}

internal val ConversationExportFormat.label: String get() = when (this) {
    ConversationExportFormat.WORD -> "Word 文档"
    ConversationExportFormat.TXT -> "纯文本 TXT"
    ConversationExportFormat.CSV -> "CSV 表格"
    ConversationExportFormat.PNG -> "PNG 图片"
    ConversationExportFormat.OPML -> "OPML 大纲"
}
