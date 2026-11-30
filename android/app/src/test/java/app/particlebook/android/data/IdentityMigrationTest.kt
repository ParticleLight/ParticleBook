package app.particlebook.android.data

import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import app.particlebook.android.ui.data.LibraryCatalogBridge
import app.particlebook.android.ui.data.TestJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * task-55：旧 books.json -> [LegacyLibraryLoader] -> [LibraryMigrator] 的真实身份链。
 *
 * 这里断言的是「创建时固化」的边界：显式持久 key 优先且不因 tags 富化重算；缺省只在
 * 新建行时按 tag-only 规则派生一次；同一组创建输入在 Migration 与 Bridge 上必须同 key。
 * 不覆盖 LibraryStore 的冷启 pin/写回，那属于 task-54/56 的持久化测试。
 */
class IdentityMigrationTest {

    private val safSha = StableKey.sha256Hex("pb30-saf-uri-42")
    private val contentSha = StableKey.sha256Hex("pb30-content-42")

    private class TestJsonParser : LegacyJsonParser {
        override fun parseObject(raw: String): Map<String, Any?> =
            TestJson.asObject(TestJson.parse(raw), "json")

        override fun parseArray(raw: String): List<Any?> =
            TestJson.asArray(TestJson.parse(raw), "json")
    }

    private fun load(json: String): LegacyLoadResult =
        LegacyLibraryLoader(LegacyLibraryReader(TestJsonParser())).load(json).also {
            assertNull(it.fatalError)
        }

    private fun plan(books: List<LegacyBook>): MigrationPlan =
        LibraryMigrator(fileExists = { true })
            .buildPlan(LegacySnapshot(books = books, progress = emptyList(), downloads = emptyList()))

    private fun legacy(id: Long, tags: List<String>, stableKey: String? = null): LegacyBook =
        LegacyBook(
            id = id,
            title = "PB30 Identity " + id,
            author = "Author",
            format = "epub",
            filePath = "/books/pb30-" + id + ".epub",
            fileSize = 236,
            addedAtRaw = "2026-11-27T00:00:00Z",
            tags = tags,
            stableKey = stableKey,
        )

    private fun book(id: Long, tags: List<String>): Book =
        Book(
            id = id,
            title = "PB30 Identity " + id,
            author = null,
            format = BookFormat.Epub,
            filePath = "/books/pb30-" + id + ".epub",
            fileSize = 236,
            addedAt = "2026-11-27T00:00:00Z",
            tags = tags,
        )

    private fun key(name: String): String = '"' + name + '"'

    private fun bookJson(
        id: Long,
        tags: List<String>,
        keyField: Pair<String, String>? = null,
    ): String = buildString {
        append('{')
        append(key("id")).append(':').append(id)
        append(',').append(key("title")).append(':').append(TestJson.quote("Book " + id))
        append(',').append(key("author")).append(':').append(TestJson.quote("Author"))
        append(',').append(key("format")).append(':').append(TestJson.quote("epub"))
        append(',').append(key("filePath")).append(':').append(TestJson.quote("/books/" + id + ".epub"))
        append(',').append(key("fileSize")).append(':').append(236)
        append(',').append(key("addedAt")).append(':').append(TestJson.quote("2026-11-27T00:00:00Z"))
        if (keyField != null) {
            append(',').append(key(keyField.first)).append(':').append(TestJson.quote(keyField.second))
        }
        append(',').append(key("tags")).append(':').append('[')
            .append(tags.joinToString(",") { TestJson.quote(it) }).append(']')
        append('}')
    }

    private fun booksJson(vararg entries: String): String =
        "{" + key("version") + ":1," + key("books") + ":[" + entries.joinToString(",") + "]}"

    @Test
    fun loaderReadsCamelAndSnakeIdentityAndLeavesMissingOrBlankNull() {
        val loaded = load(
            booksJson(
                bookJson(1, listOf("tag:a"), "stableKey" to "opaque:camel"),
                bookJson(2, listOf("tag:b"), "stable_key" to "vendor:snake"),
                bookJson(3, listOf("tag:c")),
                bookJson(4, emptyList(), "stableKey" to "   "),
            ),
        )

        assertEquals("opaque:camel", loaded.snapshot.books[0].stableKey)
        assertEquals("vendor:snake", loaded.snapshot.books[1].stableKey)
        assertNull("缺字段必须留给 load 阶段 pin", loaded.snapshot.books[2].stableKey)
        assertNull("空白不是合法身份", loaded.snapshot.books[3].stableKey)
    }

    @Test
    fun explicitLegacyIdentityWinsEvenWhenTagsWouldDeriveAnotherKey() {
        val explicit = "opaque:legacy-not-tags"
        val tags = listOf("saf-uri:" + safSha, "fp:236-" + contentSha, "tag:user")
        val loaded = load(booksJson(bookJson(42, tags, "stableKey" to explicit)))

        val row = plan(loaded.snapshot.books).books.single()

        assertEquals(explicit, row.stableKey)
        assertNotEquals(StableKey.stableKeyFor(42, tags), row.stableKey)
    }

    @Test
    fun newExplicitOpaqueInputIsPreservedForAnUnknownPrefix() {
        val explicit = "vendor:round4-new-book"
        val row = plan(
            listOf(legacy(7, listOf("saf-uri:" + safSha), stableKey = explicit)),
        ).books.single()

        assertEquals(explicit, row.stableKey)
    }

    @Test
    fun creationInputsAgreeBetweenMigrationAndBridge() {
        data class Case(val name: String, val tags: List<String>, val expected: String)

        val cases = listOf(
            Case("no system tag", listOf("tag:user"), "legacy:42"),
            Case("zlib", listOf("zlib:777"), "zlib:777"),
            Case("sha256 tag", listOf("sha256:" + contentSha), "sha256:" + contentSha),
            Case("saf + fp keeps saf-uri", listOf("saf-uri:" + safSha, "fp:236-" + contentSha), "saf-uri:" + safSha),
            Case("fp only", listOf("fp:236-" + contentSha), "fp:236-" + contentSha),
        )

        for (case in cases) {
            val migrationKey = plan(listOf(legacy(42, case.tags))).books.single().stableKey
            val bridgeKey = LibraryCatalogBridge.bookRows(
                listOf(book(42, case.tags)),
                now = 1_000L,
            ).single().stableKey

            assertEquals(case.name + " migration", case.expected, migrationKey)
            assertEquals(case.name + " bridge", case.expected, bridgeKey)
            assertEquals(case.name + " parity", migrationKey, bridgeKey)
        }
    }

    @Test
    fun copyWithEnrichedTagsKeepsTheCreationIdentity() {
        val original = book(42, emptyList())
        val before = LibraryCatalogBridge.bookRows(listOf(original), now = 1_000L).single().stableKey
        assertEquals("legacy:42", before)

        val enriched = original.copy(
            tags = original.tags + listOf("saf-uri:" + safSha, "fp:236-" + contentSha),
        )
        val after = LibraryCatalogBridge.bookRows(listOf(enriched), now = 2_000L).single().stableKey

        assertEquals("富化 tags 不能改变已创建的身份", before, after)
        assertEquals(original.identityKey, enriched.identityKey)
    }
}
