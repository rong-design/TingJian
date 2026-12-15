package cn.anran.aiassistant.direct.export

import cn.anran.aiassistant.direct.domain.ConversationMindMap
import cn.anran.aiassistant.direct.domain.MindMapNode
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class ExportParagraphStyle(val wordStyleId: String) {
    TITLE("Title"), HEADING("Heading1"), BODY("Normal"),
}

internal data class ExportParagraph(
    val text: String, val style: ExportParagraphStyle = ExportParagraphStyle.BODY, val compact: Boolean = false,
)

internal data class ExportTaskRow(
    val title: String,
    val status: String,
    val owner: String?,
    val dueDate: String?,
    val dueText: String?,
    val notes: String,
    val evidenceStatus: String,
)

/** The destination is published only after the format writer finishes successfully. */
internal fun <T> writeExportAtomically(file: File, write: (File) -> T): T {
    val destination = file.absoluteFile.toPath()
    val staging = Files.createTempFile(destination.parent, ".conversation-export-", ".partial")
    try {
        val result = write(staging.toFile())
        Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return result
    } finally {
        Files.deleteIfExists(staging)
    }
}

internal object ConversationExportFiles {
    private const val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
    private const val wordNamespace = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val relationshipsNamespace = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val officeRelationships = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val wordContentType = "application/vnd.openxmlformats-officedocument.wordprocessingml"

    fun writeText(file: File, paragraphs: Sequence<ExportParagraph>) = writeExportAtomically(file) { staged ->
        staged.bufferedWriter().use { output ->
            appendText(output, paragraphs)
        }
    }

    internal fun appendText(output: Appendable, paragraphs: Sequence<ExportParagraph>) {
        for (paragraph in paragraphs) {
            output.appendLine(paragraph.text)
            if (!paragraph.compact) output.appendLine()
        }
    }

    fun writeWord(file: File, paragraphs: Sequence<ExportParagraph>) = writeExportAtomically(file) { staged ->
        ZipOutputStream(staged.outputStream().buffered()).use { zip ->
            zip.xmlPart("[Content_Types].xml", """
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                    <Override PartName="/word/document.xml" ContentType="$wordContentType.document.main+xml"/>
                    <Override PartName="/word/styles.xml" ContentType="$wordContentType.styles+xml"/>
                </Types>
            """.trimIndent())
            zip.xmlPart("_rels/.rels", """
                <Relationships xmlns="$relationshipsNamespace">
                    <Relationship Id="rId1" Type="$officeRelationships/officeDocument" Target="word/document.xml"/>
                </Relationships>
            """.trimIndent())
            zip.xmlPart("word/_rels/document.xml.rels", """
                <Relationships xmlns="$relationshipsNamespace">
                    <Relationship Id="rId1" Type="$officeRelationships/styles" Target="styles.xml"/>
                </Relationships>
            """.trimIndent())
            zip.xmlPart("word/styles.xml", """
                <w:styles xmlns:w="$wordNamespace">
                    <w:style w:type="paragraph" w:default="1" w:styleId="Normal">
                        <w:name w:val="Normal"/><w:qFormat/>
                        <w:pPr><w:widowControl/><w:spacing w:after="140" w:line="336" w:lineRule="auto"/></w:pPr>
                        <w:rPr>
                            <w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:eastAsia="Microsoft YaHei"/>
                            <w:color w:val="000000"/><w:sz w:val="22"/><w:szCs w:val="22"/>
                            <w:lang w:val="zh-CN" w:eastAsia="zh-CN"/>
                        </w:rPr>
                    </w:style>
                    <w:style w:type="paragraph" w:styleId="Title">
                        <w:name w:val="Title"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
                        <w:pPr><w:keepNext/><w:keepLines/><w:spacing w:after="300"/></w:pPr>
                        <w:rPr><w:b/><w:sz w:val="42"/><w:szCs w:val="42"/></w:rPr>
                    </w:style>
                    <w:style w:type="paragraph" w:styleId="Heading1">
                        <w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
                        <w:pPr>
                            <w:keepNext/><w:keepLines/><w:spacing w:before="200" w:after="100"/><w:outlineLvl w:val="0"/>
                        </w:pPr>
                        <w:rPr><w:b/><w:sz w:val="28"/><w:szCs w:val="28"/></w:rPr>
                    </w:style>
                </w:styles>
            """.trimIndent())
            zip.putNextEntry(ZipEntry("word/document.xml"))
            val output = zip.writer(Charsets.UTF_8).buffered()
            output.append(xml).append("""<w:document xmlns:w="$wordNamespace"><w:body>""")
            paragraphs.forEach { output.wordParagraph(it) }
            output.append("""
                <w:sectPr>
                    <w:pgSz w:w="11906" w:h="16838"/>
                    <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/>
                </w:sectPr>
            """.trimIndent())
            output.append("</w:body></w:document>")
            output.flush()
            zip.closeEntry()
        }
    }

    private fun ZipOutputStream.xmlPart(path: String, content: String) {
        putNextEntry(ZipEntry(path))
        write((xml + content).toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    fun writeTasks(file: File, tasks: Sequence<ExportTaskRow>) = writeExportAtomically(file) { staged ->
        staged.bufferedWriter().use { output ->
            // UTF-8 BOM lets spreadsheet applications detect the encoding when opening the file directly.
            output.append('\uFEFF')
            output.csvRow(listOf("事项", "状态", "责任人", "确认截止日", "时间原话", "备注", "依据状态"))
            tasks.forEach { task ->
                output.csvRow(listOf(task.title, task.status, task.owner.orEmpty(), task.dueDate.orEmpty(),
                    task.dueText.orEmpty(), task.notes, task.evidenceStatus))
            }
        }
    }

    fun writeOutline(file: File, document: ConversationMindMap): Unit = writeExportAtomically(file) { staged ->
        val children = document.nodes.groupBy { it.parentId }
        staged.bufferedWriter().use { output ->
            fun writeNode(node: MindMapNode) {
                output.append("<outline text=\"")
                output.appendXml(node.title, attribute = true)
                val nested = children[node.id].orEmpty()
                if (nested.isEmpty()) output.append("\"/>") else {
                    output.append("\">")
                    nested.forEach(::writeNode)
                    output.append("</outline>")
                }
            }
            output.append(xml).append("<opml version=\"2.0\"><head><title>")
            output.appendXml(document.root.title)
            output.append("</title></head><body>")
            writeNode(document.root)
            output.append("</body></opml>")
            Unit
        }
    }

    private fun Writer.csvRow(cells: List<String>) {
        cells.forEachIndexed { index, value ->
            if (index > 0) append(',')
            append('"')
            val leading = value.dropWhile { it.isWhitespace() || Character.isISOControl(it) || it == '\uFEFF' }
            if (value.firstOrNull() in listOf('\t', '\r', '\n') || leading.firstOrNull() in
                listOf('=', '+', '-', '@', '＝', '＋', '－', '＠')) append('\'')
            append(value.replace("\"", "\"\""))
            append('"')
        }
        append("\r\n")
    }

    private fun Writer.wordParagraph(paragraph: ExportParagraph) {
        append("""<w:p><w:pPr><w:pStyle w:val="${paragraph.style.wordStyleId}"/></w:pPr><w:r>""")
        paragraph.text.lineSequence().forEachIndexed { lineIndex, line ->
            if (lineIndex > 0) append("<w:br/>")
            line.split('\t').forEachIndexed { index, part ->
                if (index > 0) append("<w:tab/>")
                append("<w:t xml:space=\"preserve\">")
                appendXml(part)
                append("</w:t>")
            }
        }
        append("</w:r></w:p>")
    }

    private fun Writer.appendXml(value: String, attribute: Boolean = false) {
        var offset = 0
        while (offset < value.length) {
            val codePoint = value.codePointAt(offset)
            val size = Character.charCount(codePoint)
            when (codePoint) {
                38 -> append("&amp;")
                60 -> append("&lt;")
                62 -> append("&gt;")
                34 -> append("&quot;")
                9, 10, 13 -> if (attribute) append("&#$codePoint;") else append(value[offset])
                in 0x20..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> append(value, offset, offset + size)
                else -> append('�')
            }
            offset += size
        }
    }
}
