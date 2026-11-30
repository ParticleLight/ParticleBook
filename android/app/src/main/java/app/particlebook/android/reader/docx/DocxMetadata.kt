package app.particlebook.android.reader.docx

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream

/** docProps/core.xml 里的书名与作者；缺失时都是 null，由上层退回文件名 / 书库字段。 */
internal class DocxMetadata(val title: String?, val author: String?) {

    companion object {
        val EMPTY = DocxMetadata(null, null)

        /**
         * 只收 dc:title 与 dc:creator。
         *
         * core.xml 是可选部件，还经常被各种导出工具写坏：解析失败只丢元数据，不该连正文一起失败，
         * 所以 DocxParser 把它当「可选部件」，异常在外层被吞掉。
         */
        fun parse(input: InputStream): DocxMetadata {
            val handler = Handler()
            DocxXml.parse(input, handler)
            return DocxMetadata(handler.title?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                handler.author?.toString()?.trim()?.takeIf { it.isNotEmpty() })
        }
    }

    /** 每个字段只取第一次出现的元素：core.xml 里同名元素重复时，后者通常是残留。 */
    private class Handler : DefaultHandler() {

        var title: StringBuilder? = null
        var author: StringBuilder? = null

        private var capturing: StringBuilder? = null

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            when (DocxXml.elementName(localName, qName)) {
                "title" -> if (title == null) capturing = StringBuilder().also { title = it }
                "creator" -> if (author == null) capturing = StringBuilder().also { author = it }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            capturing?.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val name = DocxXml.elementName(localName, qName)
            if (name == "title" || name == "creator") capturing = null
        }
    }
}
