package app.particlebook.android.reader.docx

import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.XMLReader
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/**
 * DOCX 各 XML 部件共用的解析底座。
 *
 * 为什么是 SAX 而不是 DOM：word/document.xml 就是整本正文，10 MB 的 docx 解压后能到上百 MB，
 * DOM 会把整棵树搬进内存；这里一遍流式扫过去，解析期间只留当前段落的状态。也因为没有建树，
 * 不存在「每段一次 XPath」的开销——5 万段就是 5 万次绝对路径查询，几秒预算全耗在寻路上。
 *
 * 安全：docx 是外部文件，document.xml 里的 DOCTYPE 可以指向 file:/// 或内网 URL。
 * 这里关掉 doctype 声明与全部外部实体，并让实体解析器永远返回空串——两道保险各自独立，
 * 某个平台不认某个 feature 时另一道还在。
 */
internal object DocxXml {

    /** 关掉 DOCTYPE / 外部实体的 feature 名；单个不被支持只影响那一个，不中断解析。 */
    private val HARDENING_FEATURES = listOf(
        "http://apache.org/xml/features/disallow-doctype-decl" to true,
        "http://xml.org/sax/features/external-general-entities" to false,
        "http://xml.org/sax/features/external-parameter-entities" to false,
        "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
    )

    /** 新建一个 namespace-aware、关掉外部实体的 [XMLReader]；调用方自己装 contentHandler。 */
    fun newReader(): XMLReader {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        factory.isValidating = false
        for ((name, value) in HARDENING_FEATURES) {
            runCatching { factory.setFeature(name, value) }
        }
        val reader = factory.newSAXParser().xmlReader
        // 不认识的实体一律解析成空：即使某个平台没实现 disallow-doctype-decl，也读不到本地文件。
        reader.entityResolver = EntityResolver { _, _ -> InputSource(StringReader("")) }
        return reader
    }

    /** 用 [handler] 扫一遍 [input]；handler 同时当 ErrorHandler，坏 XML 直接在 parse 里抛出。 */
    fun parse(input: InputStream, handler: DefaultHandler) {
        val reader = newReader()
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.parse(InputSource(input))
    }

    /** 元素名只取本地名：OOXML 一定带前缀（w:p / a:blip），localName 才是 p / blip。 */
    fun elementName(localName: String?, qName: String?): String = when {
        !localName.isNullOrEmpty() -> localName
        !qName.isNullOrEmpty() -> qName.substringAfterLast(':')
        else -> ""
    }

    /**
     * 按本地名取属性值。namespace-aware 解析后 [Attributes.getValue] 匹配的是 qName（w:val），
     * 直接查名字取不到；r:embed / r:id 这类带前缀的属性同理。
     */
    fun attribute(attributes: Attributes, localName: String): String? {
        for (index in 0 until attributes.length) {
            val name = elementName(attributes.getLocalName(index), attributes.getQName(index))
            if (name == localName) return attributes.getValue(index)
        }
        return null
    }
}
