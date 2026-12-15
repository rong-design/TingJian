package cn.anran.aiassistant.direct.domain

import kotlin.math.abs
import kotlin.math.max

internal data class MapPoint(val x: Double, val y: Double) {
    init { require(x.isFinite() && y.isFinite()) }
}

internal data class MapSize(val width: Double, val height: Double) {
    init { require(width.isFinite() && height.isFinite() && width > 0 && height > 0) }
}

internal data class MapRect(val origin: MapPoint, val size: MapSize) {
    val right get() = origin.x + size.width
    val bottom get() = origin.y + size.height
    val midY get() = origin.y + size.height / 2

    operator fun contains(point: MapPoint): Boolean =
        point.x >= origin.x && point.x < right && point.y >= origin.y && point.y < bottom
}

internal data class MapPlacedNode(val id: String, val rect: MapRect)
internal data class MapConnector(val from: MapPoint, val to: MapPoint)
internal data class ConversationMapLayout(
    val nodes: List<MapPlacedNode>,
    val connectors: List<MapConnector>,
    val size: MapSize,
) {
    companion object {
        /** Adapted from the local OfflineMind right-tree layout: measure subtrees, then center children within each band. */
        fun arrange(
            document: ConversationMindMap,
            levelGap: Double,
            siblingGap: Double,
            measure: (MindMapNode) -> MapSize,
        ): ConversationMapLayout {
            require(levelGap.isFinite() && siblingGap.isFinite() && levelGap > 0 && siblingGap > 0)
            val children = document.nodes.groupBy { it.parentId }
            val sizes = document.nodes.associate { it.id to measure(it) }
            val heights = HashMap<String, Double>()
            val childrenHeights = HashMap<String, Double>()
            fun measureBranch(node: MindMapNode): Double {
                val branches = children[node.id].orEmpty()
                val combinedHeight = branches.sumOf(::measureBranch) + siblingGap * (branches.size - 1).coerceAtLeast(0)
                childrenHeights[node.id] = combinedHeight
                val height = max(sizes.getValue(node.id).height, combinedHeight)
                heights[node.id] = height
                return height
            }
            val height = measureBranch(document.root)
            val placed = mutableListOf<MapPlacedNode>()
            val connectors = mutableListOf<MapConnector>()
            fun place(node: MindMapNode, x: Double, bandTop: Double, parent: MapRect?) {
                val size = sizes.getValue(node.id)
                val center = bandTop + heights.getValue(node.id) / 2
                val rect = MapRect(MapPoint(x, center - size.height / 2), size)
                placed += MapPlacedNode(node.id, rect)
                if (parent != null) connectors += MapConnector(MapPoint(parent.right, parent.midY), MapPoint(x, center))
                var childTop = center - childrenHeights.getValue(node.id) / 2
                for (child in children[node.id].orEmpty()) {
                    place(child, rect.right + levelGap, childTop, rect)
                    childTop += heights.getValue(child.id) + siblingGap
                }
            }
            place(document.root, 0.0, 0.0, null)
            return ConversationMapLayout(placed.toList(), connectors.toList(), MapSize(placed.maxOf { it.rect.right }, height))
        }
    }
}

internal data class MapViewport private constructor(val zoom: Double, val offset: MapPoint) {
    init { require(zoom.isFinite() && zoom > 0 && zoom <= 2.2) }

    fun screen(world: MapPoint) = MapPoint(world.x * zoom + offset.x, world.y * zoom + offset.y)
    fun world(screen: MapPoint) = MapPoint((screen.x - offset.x) / zoom, (screen.y - offset.y) / zoom)

    fun pan(delta: MapPoint, layout: ConversationMapLayout, viewport: MapSize, margin: Double): MapViewport =
        constrained(zoom, MapPoint(offset.x + delta.x, offset.y + delta.y), layout.size, viewport, margin)
            .keepNodeInView(layout, viewport, margin)

    fun focus(point: MapPoint, content: MapSize, viewport: MapSize, margin: Double): MapViewport =
        constrained(zoom, MapPoint(viewport.width / 2 - point.x * zoom, viewport.height / 2 - point.y * zoom),
            content, viewport, margin)

    fun zoomBy(factor: Double, focal: MapPoint, layout: ConversationMapLayout, viewport: MapSize, margin: Double): MapViewport {
        require(factor.isFinite() && factor > 0)
        val minimum = minOf(0.35, fitScale(layout.size, viewport, margin))
        val zoom = (zoom * factor).coerceIn(minimum, 2.2)
        val anchor = world(focal)
        val offset = MapPoint(focal.x - anchor.x * zoom, focal.y - anchor.y * zoom)
        return constrained(zoom, offset, layout.size, viewport, margin).keepNodeInView(layout, viewport, margin)
    }

    private fun keepNodeInView(layout: ConversationMapLayout, viewport: MapSize, margin: Double): MapViewport {
        if (visibleNodes(layout, viewport).isNotEmpty()) return this
        val center = world(MapPoint(viewport.width / 2, viewport.height / 2))
        val nearest = layout.nodes.minBy { node ->
            val box = node.rect
            abs(center.x - center.x.coerceIn(box.origin.x, box.right)) +
                abs(center.y - center.y.coerceIn(box.origin.y, box.bottom))
        }.rect
        return focus(MapPoint(nearest.origin.x + nearest.size.width / 2, nearest.midY), layout.size, viewport, margin)
    }

    fun visibleNodes(layout: ConversationMapLayout, viewport: MapSize): List<MapPlacedNode> {
        val topLeft = world(MapPoint(0.0, 0.0))
        val bottomRight = world(MapPoint(viewport.width, viewport.height))
        return layout.nodes.filter { node ->
            val box = node.rect
            box.right > topLeft.x && box.bottom > topLeft.y &&
                box.origin.x < bottomRight.x && box.origin.y < bottomRight.y
        }
    }

    fun hit(layout: ConversationMapLayout, viewport: MapSize, screen: MapPoint): String? {
        if (screen !in MapRect(MapPoint(0.0, 0.0), viewport)) return null
        val point = world(screen)
        return layout.nodes.firstOrNull { point in it.rect }?.id
    }

    companion object {
        fun fit(content: MapSize, viewport: MapSize, margin: Double): MapViewport {
            val scale = fitScale(content, viewport, margin)
            val center = MapPoint((viewport.width - content.width * scale) / 2, (viewport.height - content.height * scale) / 2)
            return constrained(scale, center, content, viewport, margin)
        }

        private fun fitScale(content: MapSize, viewport: MapSize, margin: Double): Double {
            require(margin.isFinite() && margin >= 0)
            val insetX = minOf(margin, viewport.width / 4)
            val insetY = minOf(margin, viewport.height / 4)
            return minOf(1.0, (viewport.width - 2 * insetX) / content.width, (viewport.height - 2 * insetY) / content.height)
                .also { require(it > 0) }
        }

        private fun constrained(
            zoom: Double, desired: MapPoint, content: MapSize, viewport: MapSize, margin: Double,
        ): MapViewport {
            require(margin.isFinite() && margin >= 0)
            fun axis(pan: Double, span: Double, view: Double): Double {
                val inset = minOf(margin, view / 4)
                val otherEdge = view - inset - span
                return pan.coerceIn(minOf(inset, otherEdge), maxOf(inset, otherEdge))
            }
            return MapViewport(zoom, MapPoint(axis(desired.x, content.width * zoom, viewport.width),
                axis(desired.y, content.height * zoom, viewport.height)))
        }
    }
}
