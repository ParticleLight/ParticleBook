package app.particlebook.android.reader.docx

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 包内路径与关系表：rels 里的 Target 决定「这张图在包里的哪个条目」，
 * 解析错了就是一张都取不到，解析过头就是访问包外路径，所以逐条钉住。
 */
internal class DocxPathsTest {

    @Test
    fun relativeTargetIsJoinedWithBaseDirectory() {
        assertEquals("word/media/image1.png", DocxPaths.resolveEntryPath("word", "media/image1.png"))
    }

    @Test
    fun dotSegmentsAreDropped() {
        assertEquals("word/media/a.png", DocxPaths.resolveEntryPath("word", "./media/./a.png"))
    }

    @Test
    fun parentSegmentsAreResolved() {
        assertEquals("word/media/a.png", DocxPaths.resolveEntryPath("word", "../word/media/a.png"))
    }

    @Test
    fun parentSegmentEscapingPackageRootIsRejected() {
        assertNull(DocxPaths.resolveEntryPath("word", "../../etc/passwd"))
    }

    @Test
    fun absoluteTargetIgnoresBaseDirectory() {
        assertEquals("word/media/a.png", DocxPaths.resolveEntryPath("word", "/word/media/a.png"))
    }

    @Test
    fun backslashesAreNormalised() {
        assertEquals("word/media/a.png", DocxPaths.resolveEntryPath("word", "media\\a.png"))
    }

    @Test
    fun targetWithSchemeIsRejected() {
        assertNull(DocxPaths.resolveEntryPath("word", "https://example.com/a.png"))
        assertNull(DocxPaths.resolveEntryPath("word", "file:///etc/passwd"))
    }

    @Test
    fun emptyTargetIsRejected() {
        assertNull(DocxPaths.resolveEntryPath("word", "   "))
        assertNull(DocxPaths.resolveEntryPath("word", "/"))
        assertNull(DocxPaths.resolveEntryPath("word", "./"))
    }

    @Test
    fun relationshipsKeepInternalTargetsOnly() {
        val relationships = relationshipsOf(
            "<Relationship Id=\"rId1\" Target=\"media/a.png\"/>" +
                "<Relationship Id=\"rId2\" Target=\"https://example.com/b.png\" TargetMode=\"External\"/>" +
                "<Relationship Id=\"rId3\" Target=\"../../outside.png\"/>",
        )

        assertEquals("word/media/a.png", relationships.target("rId1"))
        assertNull(relationships.target("rId2"))
        assertNull(relationships.target("rId3"))
        assertNull(relationships.target(null))
        assertNull(relationships.target(""))
    }

    @Test
    fun duplicateRelationshipIdKeepsFirstTarget() {
        val relationships = relationshipsOf(
            "<Relationship Id=\"rId1\" Target=\"media/first.png\"/>" +
                "<Relationship Id=\"rId1\" Target=\"media/second.png\"/>",
        )

        assertEquals("word/media/first.png", relationships.target("rId1"))
    }

    @Test
    fun externalModeIsCaseInsensitive() {
        val relationships = relationshipsOf(
            "<Relationship Id=\"rId1\" Target=\"media/a.png\" TargetMode=\"external\"/>",
        )

        assertNull(relationships.target("rId1"))
    }

    private fun relationshipsOf(body: String): DocxRelationships = DocxRelationships.parse(
        ByteArrayInputStream(DocxFixtures.relationshipsXml(body).toByteArray(Charsets.UTF_8)),
        "word",
    )
}
