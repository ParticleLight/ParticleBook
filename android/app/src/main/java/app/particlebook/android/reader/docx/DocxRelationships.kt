package app.particlebook.android.reader.docx

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream

/**
 * word/_rels/document.xml.rels 的最小投影：rId → 包内条目名。
 *
 * 只收 Internal 关系：External 的 Target 是 URL，阅读器不联网、也不把正文里的链接当资源，
 * 这类关系直接丢掉，图片引用自然落到「包里没有这张图」。
 */
internal class DocxRelationships private constructor(private val targets: Map<String, String>) {

    fun target(relationshipId: String?): String? =
        if (relationshipId.isNullOrEmpty()) null else targets[relationshipId]

    companion object {
        val EMPTY = DocxRelationships(emptyMap())

        /** [baseDirectory] 是关系所属部件（word/document.xml）所在的目录。 */
        fun parse(input: InputStream, baseDirectory: String = DEFAULT_BASE_DIRECTORY): DocxRelationships {
            val handler = Handler(baseDirectory)
            DocxXml.parse(input, handler)
            return DocxRelationships(handler.targets)
        }

        private const val DEFAULT_BASE_DIRECTORY = "word"
    }

    private class Handler(private val baseDirectory: String) : DefaultHandler() {

        val targets = HashMap<String, String>()

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            if (DocxXml.elementName(localName, qName) != "Relationship") return
            val mode = DocxXml.attribute(attributes, "TargetMode")
            if (mode.equals("External", ignoreCase = true)) return
            val id = DocxXml.attribute(attributes, "Id") ?: return
            val target = DocxXml.attribute(attributes, "Target") ?: return
            val entry = DocxPaths.resolveEntryPath(baseDirectory, target) ?: return
            targets.putIfAbsent(id, entry)
        }
    }
}

/**
 * OPC 包内路径解析：rels 里的 Target 是相对关系所在目录写的（"media/image1.png"），
 * 也可能写成绝对路径（"/word/media/image1.png"）或向上回退（"../media/x.png"）。
 * 统一解析成包内条目名；越出包根的 ".." 视为坏数据返回 null，宁缺一张图也不去访问包外路径。
 */
internal object DocxPaths {

    fun resolveEntryPath(baseDirectory: String, target: String): String? {
        val trimmed = target.trim().replace('\\', '/')
        if (trimmed.isEmpty()) return null
        // 带 scheme 的 Target 是外部资源（http / file），即使忘了写 TargetMode=External 也不收。
        if (trimmed.contains("://")) return null
        // 以 / 结尾的 Target 指向目录（连 base 自身都会被消成 "word"），不可能是一个图片部件。
        if (trimmed.endsWith("/")) return null
        val combined = if (trimmed.startsWith("/")) {
            trimmed.drop(1)
        } else {
            baseDirectory.trim('/') + "/" + trimmed
        }
        val segments = ArrayList<String>()
        for (segment in combined.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.size - 1)
                else -> segments.add(segment)
            }
        }
        return if (segments.isEmpty()) null else segments.joinToString("/")
    }
}
