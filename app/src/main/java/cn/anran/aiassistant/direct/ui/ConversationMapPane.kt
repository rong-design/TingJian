package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.*
import cn.anran.aiassistant.direct.export.ConversationExportSelection
import cn.anran.aiassistant.direct.export.MindMapExportDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ConversationMapEditorState {
    var snapshot by mutableStateOf<ConversationMindMapSnapshot?>(null)
    var draft by mutableStateOf<MindMapExportDraft?>(null)
    var selected by mutableStateOf<String?>(null)
    var viewport by mutableStateOf<MapViewport?>(null)
    var viewportSize by mutableStateOf<MapSize?>(null)
    var saving by mutableStateOf(false)
    val changed: Boolean get() = draft?.document?.nodes?.let { it != snapshot?.document?.nodes } == true
}

private enum class NodeEdit { RENAME, ADD, REMOVE, DISCARD }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConversationMapPane(
    logical: String, generation: Long, state: ConversationMapEditorState, sessionScope: CoroutineScope,onSource: (Utterance) -> Unit,
    onInfo: () -> Unit, onExport: (ConversationExportSelection) -> Unit, onNotice: (String) -> Unit,onReady: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { LocalStore.get(context) }
    val jobs by remember(logical, generation) { store.summaries().observe(logical, generation) }.collectAsState(initial = null)
    var loadFailed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(logical, generation, jobs, reload) {
        if (state.draft != null || state.snapshot?.revision?.let { it > 0 } == true) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { runCatching { ConversationMindMapRepository.load(context, logical) } }
        loadFailed = result.isFailure
        result.getOrNull()?.let {
            state.snapshot = it
            if (it.document.nodes.none { node -> node.id == state.selected }) {
                state.selected = it.document.nodes.getOrNull(1)?.id ?: it.document.root.id
                state.viewport = null
            }
        }
    }
    var nodeList by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<NodeEdit?>(null) }
    var busy by remember { mutableStateOf(false) }
    val latest = remember(jobs) { jobs.orEmpty().forOutput(PostMeetingSettings.MAP) }
    val base = state.snapshot
    val draft = state.draft
    val tree = draft?.document ?: base?.document
    SideEffect { onReady(tree != null || loadFailed) }
    if (base?.revision == 0 && draft == null) {
        if (jobs == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else PostMeetingAction(logical, generation, PostMeetingSettings.MAP, "导图", latest, onNotice, empty = true,
            onLocalReady = { reload++ })
        return
    }
    PartialAnalysisNotice(jobs?.firstOrNull { it.id == base?.document?.summaryId })
    val selected = tree?.nodes?.firstOrNull { it.id == state.selected } ?: tree?.root
    val measurer = rememberTextMeasurer(cacheSize = 128)
    val style = MaterialTheme.typography.labelLarge
    val density = androidx.compose.ui.platform.LocalDensity.current
    val labels = remember(tree, style, density, measurer) {
        val max = with(density) { 190.dp.roundToPx() }
        tree?.nodes.orEmpty().associate { it.id to measurer.measure(it.title, style, constraints = Constraints(maxWidth = max)) }
    }
    val pad = with(density) { 12.dp.toPx().toDouble() }
    val layout = remember(tree, labels, density) { tree?.let {
        ConversationMapLayout.arrange(it, levelGap = pad * 3, siblingGap = pad * 1.25) { node ->
            val label = labels.getValue(node.id)
            MapSize(label.size.width + pad * 2, maxOf(pad * 4, label.size.height + pad * 2))
        }
    } }
    val viewport = state.viewportSize
    val fitted = remember(layout, viewport, pad) { if (layout == null || viewport == null) null else MapViewport.fit(layout.size, viewport, pad) }
    val transform = state.viewport ?: fitted
    fun zoom(factor: Double) {
        if (layout != null && viewport != null && transform != null) {
            state.viewport = transform.zoomBy(factor, MapPoint(viewport.width / 2, viewport.height / 2), layout, viewport, pad)
        }
    }
    fun select(node: MindMapNode, center: Boolean) {
        state.selected = node.id
        if (!center || layout == null || viewport == null || transform == null) return
        val rect = layout.nodes.firstOrNull { it.id == node.id }?.rect ?: return
        state.viewport = transform.focus(MapPoint(rect.origin.x + rect.size.width / 2, rect.origin.y + rect.size.height / 2),
            layout.size, viewport, pad)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FlowRow(Modifier.weight(1f)) {
            TextButton(onClick = { zoom(.8) }, enabled = transform != null, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.widthIn(min = 48.dp).semantics { contentDescription = "缩小导图" }) { Text("−") }
            TextButton(onClick = { zoom(1.25) }, enabled = transform != null, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.widthIn(min = 48.dp).semantics { contentDescription = "放大导图" }) { Text("＋") }
            TextButton(onClick = { state.viewport = null }, enabled = transform != null, contentPadding = PaddingValues(3.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("全图")
                    transform?.let { Text("${(it.zoom * 100).toInt()}%", style = MaterialTheme.typography.labelSmall) }
                }
            }
            TextButton(onClick = { nodeList = true }, enabled = tree != null, contentPadding = PaddingValues(horizontal = 5.dp)) { Text("节点列表") }
        }
        WorkspaceActions(ConversationView.MAP, onInfo, base != null && !busy && !state.saving) {
            onExport(ConversationExportSelection.Map(state.draft?.takeIf { state.changed }))
        }
    }
    HorizontalDivider()
    if (tree == null || selected == null || layout == null) {
        if (loadFailed) TextButton(onClick = { reload++ }) { Text("导图读取失败，重新打开") }
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.medium, color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant)) {
        Canvas(
            Modifier.fillMaxWidth().height(300.dp).onSizeChanged {
                if (it.width > 0 && it.height > 0) {
                    val measured = MapSize(it.width.toDouble(), it.height.toDouble())
                    if (measured != state.viewportSize) { state.viewportSize = measured; state.viewport = null }
                }
            }.semantics { contentDescription = "会话导图，可平移和缩放。节点列表提供全部节点。" }
                .pointerInput(tree, viewport) {
                    val screen = viewport ?: return@pointerInput
                    detectTransformGestures { focal, drag, zoom, _ ->
                        val current = state.viewport ?: fitted ?: return@detectTransformGestures
                        val point = MapPoint(focal.x.toDouble(), focal.y.toDouble())
                        state.viewport = current.zoomBy(zoom.toDouble(), point, layout, screen, pad)
                            .pan(MapPoint(drag.x.toDouble(), drag.y.toDouble()), layout, screen, pad)
                    }
                }
                .pointerInput(tree, viewport) {
                    val screen = viewport ?: return@pointerInput
                    detectTapGestures { at ->
                        val current = state.viewport ?: fitted ?: return@detectTapGestures
                        state.selected = current.hit(layout, screen, MapPoint(at.x.toDouble(), at.y.toDouble())) ?: state.selected
                    }
                },
        ) {
            val current = transform ?: return@Canvas
            val bounds = viewport ?: return@Canvas
            val grid = 18.dp.toPx()
            var y = grid
            while (y < size.height) {
                var x = grid
                while (x < size.width) {
                    drawCircle(colors.outlineVariant.copy(alpha = .55f), 1.dp.toPx(), Offset(x, y))
                    x += grid
                }
                y += grid
            }
            clipRect {
                withTransform({
                    translate(current.offset.x.toFloat(), current.offset.y.toFloat())
                    scale(current.zoom.toFloat(), current.zoom.toFloat(), pivot = Offset.Zero)
                }) {
                    val links = Path()
                    for ((from, to) in layout.connectors) {
                        val mid = ((from.x + to.x) / 2).toFloat()
                        links.moveTo(from.x.toFloat(), from.y.toFloat())
                        links.cubicTo(mid, from.y.toFloat(), mid, to.y.toFloat(), to.x.toFloat(), to.y.toFloat())
                    }
                    drawPath(links, colors.outline, style = Stroke(1.5.dp.toPx()))
                    for ((id, rect) in current.visibleNodes(layout, bounds)) {
                        val offset = Offset(rect.origin.x.toFloat(), rect.origin.y.toFloat())
                        val size = Size(rect.size.width.toFloat(), rect.size.height.toFloat())
                        val radius = CornerRadius(8.dp.toPx())
                        val root = id == tree.root.id
                        drawRoundRect(if (root) colors.primaryContainer else colors.surfaceVariant, offset, size, radius)
                        drawRoundRect(if (id == selected.id) colors.primary else colors.outlineVariant, offset, size, radius,
                            style = Stroke(if (id == selected.id) 2.dp.toPx() else 1.dp.toPx()))
                        val label = labels.getValue(id)
                        drawText(label, color = if (root) colors.onPrimaryContainer else colors.onSurface,
                            topLeft = offset + Offset(pad.toFloat(), (size.height - label.size.height) / 2))
                    }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(selected.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        if (selected.sources.isNotEmpty()) TextButton(enabled = !busy && !state.saving, onClick = {
            val baseline = base ?: return@TextButton
            busy = true
            scope.launch {
                try {
                    val row = withContext(Dispatchers.IO) {
                        runCatching { selected.sources.firstNotNullOfOrNull { ConversationMindMapRepository.source(context, baseline, selected.id, it) } }.getOrNull()
                    }
                    if (row == null) onNotice("这条原话已变化，请重新核对") else onSource(row)
                } finally { busy = false }
            }
        }) { Text("查看原话") }
        else if (selected.id != tree.root.id) Text("无原话", style = MaterialTheme.typography.labelSmall)
    }
    if (draft == null) TextButton(onClick = { base?.let { state.draft = MindMapExportDraft.open(it) } }) { Text("编辑导图") }
    else {
        ActionRow {
            TextButton(enabled = !busy && !state.saving, onClick = { action = NodeEdit.RENAME }) { Text("改名") }
            TextButton(enabled = !busy && !state.saving, onClick = { action = NodeEdit.ADD }) { Text("加子节点") }
            TextButton(enabled = !busy && !state.saving && selected.id != tree.root.id, onClick = { action = NodeEdit.REMOVE }) { Text("删除") }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (state.changed) "有未保存的修改" else "编辑导图", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            TextButton(enabled = !busy && !state.saving, onClick = { if (state.changed) action = NodeEdit.DISCARD else state.draft = null }) { Text("取消") }
            Button(enabled = !busy && !state.saving && state.changed, onClick = {
                val baseline = base ?: return@Button
                state.saving = true
                sessionScope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { runCatching { ConversationMindMapRepository.save(context, baseline, draft.document) } }
                        result.getOrNull()?.let { state.snapshot = it; state.draft = null; onNotice("导图已保存") }
                            ?: onNotice("导图未保存，请核对版本或存储空间。")
                    } finally { state.saving = false }
                }
            }) { Text(if(state.saving)"保存中" else "保存") }
        }
    }
    if (nodeList) AlertDialog(
        onDismissRequest = { nodeList = false }, title = { Text("导图节点") },
        text = { LazyColumn(Modifier.fillMaxWidth().heightIn(max = 450.dp)) {
            items(orderedNodes(tree), key = { it.first.id }) { (node, depth) ->
                TextButton(onClick = { nodeList = false; select(node, center = true) }, modifier = Modifier.fillMaxWidth()) {
                    Text(node.title, Modifier.fillMaxWidth().padding(start = minOf(depth, 5).times(8).dp))
                }
            }
        } },
        confirmButton = { TextButton(onClick = { nodeList = false }) { Text("关闭") } },
    )
    action?.let { operation ->
        var title by remember(operation, selected.id) { mutableStateOf(if (operation == NodeEdit.RENAME) selected.title else "") }
        var error by remember(operation, selected.id) { mutableStateOf("") }
        val removes = remember(tree, selected.id, operation) {
            if (operation != NodeEdit.REMOVE) 0 else tree.nodes.size - tree.removeBranch(selected.id).nodes.size
        }
        AlertDialog(
            onDismissRequest = { action = null },
            title = { Text(when (operation) {
                NodeEdit.RENAME -> "修改节点名称"; NodeEdit.ADD -> "新增子节点"
                NodeEdit.REMOVE -> if (removes > 1) "删除这棵子树？" else "删除节点？"
                NodeEdit.DISCARD -> "放弃本次导图修改？"
            }) },
            text = { FormBody {
                when (operation) {
                    NodeEdit.RENAME, NodeEdit.ADD -> OutlinedTextField(title, { title = it.take(200); error = "" },
                        label = { Text("节点名称") }, singleLine = true)
                    NodeEdit.REMOVE -> Text("将从导图移除 $removes 个节点，保留原始转写。")
                    NodeEdit.DISCARD -> Text("将恢复上次保存的导图。")
                }
                if (error.isNotBlank()) Text(error, color = colors.error, style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(
                enabled = operation !in setOf(NodeEdit.RENAME, NodeEdit.ADD) || title.isNotBlank(),
                onClick = {
                    val current = state.draft ?: return@TextButton
                    val ok = runCatching {
                        when (operation) {
                            NodeEdit.RENAME -> state.draft = current.rename(selected.id, title)
                            NodeEdit.ADD -> { val added = current.addChild(selected.id, title); state.draft = added; state.selected = added.document.nodes.last().id }
                            NodeEdit.REMOVE -> { state.draft = current.removeBranch(selected.id); state.selected = selected.parentId }
                            NodeEdit.DISCARD -> { state.draft = null; state.viewport = null }
                        }
                    }.isSuccess
                    if (ok) action = null else error = "操作未完成，请核对名称、节点数量和层级。"
                },
            ) { Text(when (operation) {
                NodeEdit.REMOVE -> "删除"; NodeEdit.DISCARD -> "放弃修改"; NodeEdit.ADD -> "添加"; NodeEdit.RENAME -> "应用"
            }) } },
            dismissButton = { TextButton(onClick = { action = null }) { Text("取消") } },
        )
    }
}

private fun orderedNodes(tree: ConversationMindMap): List<Pair<MindMapNode, Int>> {
    val children = tree.nodes.groupBy { it.parentId }
    return buildList {
        fun visit(node: MindMapNode, depth: Int) {
            add(node to depth)
            children[node.id].orEmpty().forEach { visit(it, depth + 1) }
        }
        visit(tree.root, 0)
    }
}
