package app.particlebook.android.reader.comic

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * 漫画包的元数据来源：能拿到包内 ComicInfo.xml 原文的归档实现实现这个接口。
 *
 * 没有把「读元数据」塞进 [ComicArchive]：那个接口是冻结契约，页访问才是它的职责；
 * ComicInfo 只是可选的增强信息，缺失时用文件名兜底即可。
 */
internal interface ComicMetadataSource {
    /** ComicInfo.xml 原文；不存在、读取失败或超过 [ComicStreams.MAX_METADATA_BYTES] 时返回 null。 */
    fun readComicInfoXml(): ByteArray?
}

/**
 * ComicInfo.xml 的标题解析。
 *
 * ComicInfo 是 ComicRack 的事实标准，标题在 `<ComicInfo><Title>…</Title></ComicInfo>`。
 * 只取标题，不解析页数/作者/阅读方向：那些字段各家写入质量参差，误导性大于收益。
 *
 * 安全约束：XML 来自用户文件，解析前**禁用 DOCTYPE 与外部实体**（XXE）。部分 Android 版本的
 * DocumentBuilderFactory 不支持某个 feature，逐条 runCatching——不支持就跳过，绝不让它变成打开失败。
 */
internal object ComicInfoParser {

    const val FILE_NAME: String = "ComicInfo.xml"

    fun title(archive: ComicArchive): String? {
        val source = archive as? ComicMetadataSource ?: return null
        val xml = source.readComicInfoXml() ?: return null
        return parseTitle(xml)
    }

    /** 是否是 ComicInfo.xml（任意目录层，大小写不敏感）。 */
    fun isComicInfoEntry(rawName: String): Boolean =
        baseName(rawName).equals(FILE_NAME, ignoreCase = true)

    /** 是否是包根目录下的 ComicInfo.xml：同名文件有多份时优先根目录。 */
    fun isRootComicInfoEntry(rawName: String): Boolean =
        isComicInfoEntry(rawName) && !rawName.contains('/') && !rawName.contains('\\')

    fun parseTitle(xml: ByteArray): String? {
        if (xml.isEmpty() || xml.size > ComicStreams.MAX_METADATA_BYTES) return null
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            // 文本只需要元素内容；展开实体既没必要，也正是 XXE 的入口。
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val document = runCatching {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        }.getOrNull() ?: return null
        val elements = document.getElementsByTagName("*")
        for (index in 0 until elements.length) {
            val element = elements.item(index) as? Element ?: continue
            if (!element.tagName.equals("Title", ignoreCase = true)) continue
            element.textContent?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    private fun baseName(rawName: String): String {
        val normalized = rawName.replace('\\', '/')
        return normalized.substringAfterLast('/')
    }
}
