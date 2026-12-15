package cn.anran.aiassistant.direct.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import cn.anran.aiassistant.direct.domain.ConversationMapLayout
import cn.anran.aiassistant.direct.domain.ConversationMindMap
import cn.anran.aiassistant.direct.domain.MapSize
import java.io.File
import kotlin.math.ceil
import kotlin.math.sqrt

internal data class MapPngSize(val width: Int, val height: Int, val scale: Double) {
    val readable get() = bodyTextSize * scale >= 11.0
}

private const val framePadding = 32
private const val bodyTextSize = 20f

internal fun mapPngSize(content: MapSize): MapPngSize {
    val width = content.width + 2 * framePadding
    val height = content.height + 2 * framePadding
    // Bound the allocation to about 16 MiB, including for long and wide trees.
    val edge = 8192
    val pixelBudget = 4_000_000.0
    val scale = minOf(1.0, edge / width, edge / height, sqrt(pixelBudget / (width * height)))
    return MapPngSize(ceil(width * scale).toInt().coerceIn(1, edge), ceil(height * scale).toInt().coerceIn(1, edge), scale)
}

internal object ConversationMapPng {
    /** Render the whole saved or explicitly selected draft tree, independently of the screen viewport. */
    fun write(file: File, document: ConversationMindMap): MapPngSize {
        val rootPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(27, 45, 38)
            textSize = bodyTextSize
            typeface = Typeface.DEFAULT
        }
        val labels = mutableMapOf<String, StaticLayout>()
        val layout = ConversationMapLayout.arrange(document, levelGap = 56.0, siblingGap = 18.0) { node ->
            val paint = if (node.id == document.root.id) rootPaint else bodyPaint
            val width = ceil(paint.measureText(node.title)).toInt().coerceIn(96, 320)
            val text = StaticLayout.Builder.obtain(node.title, 0, node.title.length, paint, width).build()
            labels[node.id] = text
            MapSize(width + 32.0, text.height + 24.0)
        }
        val size = mapPngSize(layout.size)
        require(size.readable) { "导图过大，单张 PNG 无法清晰显示全部节点。请导出 OPML。" }
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(248, 250, 248))
            canvas.scale(size.scale.toFloat(), size.scale.toFloat())
            canvas.translate(framePadding.toFloat(), framePadding.toFloat())
            val connectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.rgb(126, 153, 139)
            }
            val path = Path()
            layout.connectors.forEach { connector ->
                path.reset()
                val mid = ((connector.from.x + connector.to.x) / 2).toFloat()
                val fromY = connector.from.y.toFloat()
                val toY = connector.to.y.toFloat()
                path.moveTo(connector.from.x.toFloat(), fromY)
                path.cubicTo(mid, fromY, mid, toY, connector.to.x.toFloat(), toY)
                canvas.drawPath(path, connectorPaint)
            }
            val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
            layout.nodes.forEach { node ->
                val rect = node.rect
                val x = rect.origin.x.toFloat()
                val y = rect.origin.y.toFloat()
                nodePaint.color = if (node.id == document.root.id) Color.rgb(31, 84, 65) else Color.rgb(226, 239, 230)
                canvas.drawRoundRect(x, y, rect.right.toFloat(), rect.bottom.toFloat(), 13f, 13f, nodePaint)
                canvas.save()
                canvas.translate(x + 16f, y + 12f)
                labels.getValue(node.id).draw(canvas)
                canvas.restore()
            }
            writeExportAtomically(file) { staged ->
                staged.outputStream().buffered().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
            }
        } finally {
            bitmap.recycle()
        }
        return size
    }
}
