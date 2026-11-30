package app.particlebook.android.reader.docx

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 图片投影：键稳定、字节只读一次、总预算硬上限。
 *
 * 这三条直接影响滚动性能与内存：键一抖就重新解码，字节一复制就多一份 8 MB，
 * 预算一松一本扫描件就能把进程带走。
 */
internal class DocxMediaTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun imageIsReadOnceAndShared() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        withArchive(
            mapOf("word/media/image1.png" to bytes),
            DocxFixtures.relationships("rId1" to "media/image1.png"),
            budgetBytes = DocxMedia.MAX_TOTAL_IMAGE_BYTES,
        ) { media ->
            val first = media.image("rId1", "插图")
            val second = media.image("rId1")

            assertNotNull(first)
            assertNotNull(second)
            assertEquals("docx:word/media/image1.png", first!!.key)
            assertEquals("插图", first.alt)
            assertSame(first.bytes, second!!.bytes)
        }
    }

    @Test
    fun missingRelationshipOrUnknownIdYieldsNull() {
        withArchive(
            mapOf("word/media/image1.png" to byteArrayOf(1)),
            DocxFixtures.relationships("rId1" to "media/image1.png"),
            budgetBytes = DocxMedia.MAX_TOTAL_IMAGE_BYTES,
        ) { media ->
            assertNull(media.image("rId9"))
            assertNull(media.image(null))
            assertNull(media.image(""))
        }
    }

    @Test
    fun unsupportedVectorFormatIsSkipped() {
        withArchive(
            mapOf("word/media/image1.emf" to byteArrayOf(1, 2)),
            DocxFixtures.relationships("rId1" to "media/image1.emf"),
            budgetBytes = DocxMedia.MAX_TOTAL_IMAGE_BYTES,
        ) { media ->
            assertNull(media.image("rId1"))
        }
    }

    @Test
    fun budgetExhaustionDropsLaterImages() {
        withArchive(
            mapOf(
                "word/media/first.png" to byteArrayOf(1, 2, 3),
                "word/media/second.png" to byteArrayOf(4, 5, 6),
            ),
            DocxFixtures.relationships("rId1" to "media/first.png", "rId2" to "media/second.png"),
            budgetBytes = 4,
        ) { media ->
            assertNotNull(media.image("rId1"))
            assertNull(media.image("rId2"))
        }
    }

    @Test
    fun oversizedSingleImageIsDropped() {
        withArchive(
            mapOf("word/media/huge.png" to ByteArray(64)),
            DocxFixtures.relationships("rId1" to "media/huge.png"),
            budgetBytes = 16,
        ) { media ->
            assertNull(media.image("rId1"))
        }
    }

    @Test
    fun emptyImagePartIsDropped() {
        withArchive(
            mapOf("word/media/empty.png" to ByteArray(0)),
            DocxFixtures.relationships("rId1" to "media/empty.png"),
            budgetBytes = DocxMedia.MAX_TOTAL_IMAGE_BYTES,
        ) { media ->
            assertNull(media.image("rId1"))
        }
    }

    private fun withArchive(
        media: Map<String, ByteArray>,
        relationshipsXml: String,
        budgetBytes: Long,
        block: (DocxMedia) -> Unit,
    ) {
        val parts = LinkedHashMap<String, ByteArray>()
        parts["word/document.xml"] = "<w:document/>".toByteArray(Charsets.UTF_8)
        parts[DocxFixtures.RELATIONSHIPS_PART] = relationshipsXml.toByteArray(Charsets.UTF_8)
        for ((name, bytes) in media) parts[name] = bytes
        val file: File = DocxFixtures.fileOfParts(temporary.root, parts)

        DocxArchive.open(file).use { archive ->
            val relationships = DocxRelationships.parse(
                ByteArrayInputStream(relationshipsXml.toByteArray(Charsets.UTF_8)),
                "word",
            )
            block(DocxMedia(archive, relationships, budgetBytes))
        }
    }
}