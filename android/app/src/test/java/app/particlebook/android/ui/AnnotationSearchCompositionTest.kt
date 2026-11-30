package app.particlebook.android.ui

import app.particlebook.android.reader.AnnotationSearch
import app.particlebook.android.reader.ReaderAnnotation
import app.particlebook.android.reader.ReaderAnnotationType
import app.particlebook.android.reader.ReaderLocator
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AnnotationSearch.filter] 与既有类型筛选纯函数的组合属性回归（第 29 批）。
 *
 * 契约来自 docs/android-port/p1/feature-batch29-annotation-search.md：
 * - `query.trim()` 为空 → 返回原列表同一实例；
 * - 非空 → 字面子串、`ignoreCase = true`，命中 quote 或 note 任一字段；
 * - 保持顺序 / 对象身份 / 重复条目，不改输入；不搜索 id、颜色、tags、locator、副标题；
 * - 类型 chips、计数、[resolveFilter]、导出都按**全量** annotations 算，不被搜索裁窄。
 *
 * [oracle] 只按上面的文字契约逐条写 quote / note 的 `contains(ignoreCase = true)`，不调用被测
 * [AnnotationSearch]；计数另有独立写法。生产实现若改成跨字段拼接、按空白分词、或把搜索结果
 * 当计数来源，这里的组合属性会先红。
 */
class AnnotationSearchCompositionTest {

    // ---- 独立 oracle：只认契约，不认实现 ----

    private fun oracle(annotations: List<ReaderAnnotation>, query: String): List<ReaderAnnotation> {
        val needle = query.trim()
        if (needle.isEmpty()) return annotations
        val matches = ArrayList<ReaderAnnotation>()
        for (index in annotations.indices) {
            val annotation = annotations[index]
            val quoteHits = annotation.quote.contains(needle, ignoreCase = true)
            val noteHits = annotation.note.contains(needle, ignoreCase = true)
            if (quoteHits || noteHits) matches.add(annotation)
        }
        return matches
    }

    /** 独立复算 chips 计数：书签 / 高亮（含 PDF）/ 笔记，固定顺序，只留 > 0 的档位。 */
    private fun expectedCounts(annotations: List<ReaderAnnotation>): List<Pair<AnnotationFilter, Int>> {
        var bookmarks = 0
        var highlights = 0
        var notes = 0
        for (annotation in annotations) {
            when (annotation.type) {
                ReaderAnnotationType.BOOKMARK -> bookmarks++
                ReaderAnnotationType.HIGHLIGHT, ReaderAnnotationType.PDF -> highlights++
                ReaderAnnotationType.NOTE -> notes++
            }
        }
        val counts = ArrayList<Pair<AnnotationFilter, Int>>(3)
        if (bookmarks > 0) counts.add(AnnotationFilter.BOOKMARK to bookmarks)
        if (highlights > 0) counts.add(AnnotationFilter.HIGHLIGHT to highlights)
        if (notes > 0) counts.add(AnnotationFilter.NOTE to notes)
        return counts
    }

    /** 类型 → chip 档位（PDF 与高亮同档）：也是被测语义，独立写一份用来验交集。 */
    private fun bucketOf(type: ReaderAnnotationType): AnnotationFilter = when (type) {
        ReaderAnnotationType.BOOKMARK -> AnnotationFilter.BOOKMARK
        ReaderAnnotationType.HIGHLIGHT, ReaderAnnotationType.PDF -> AnnotationFilter.HIGHLIGHT
        ReaderAnnotationType.NOTE -> AnnotationFilter.NOTE
    }

    // ---- 夹具 ----

    private val quotePool = listOf("Moon", "moonlit", "river", "夜航", "Archive", "café", "PDF", "Highlight")
    private val notePool = listOf("note", "想法", "Chapter", "alpha", "beta", "夜航")

    private fun annotation(
        id: Long,
        type: ReaderAnnotationType,
        quote: String = "",
        note: String = "",
        bookId: Long = 42L,
        tags: List<String> = emptyList(),
        locatorError: String? = null,
    ): ReaderAnnotation = ReaderAnnotation(
        id = id,
        bookId = bookId,
        type = type,
        locator = ReaderLocator.Epub(chapterHref = "chap" + id + ".xhtml", blockIndex = id.toInt()),
        quote = quote,
        note = note,
        color = "#FFF59D",
        tags = tags,
        locatorError = locatorError,
        rawLocatorJson = if (locatorError == null) null else "{\"raw\":\"broken-" + id + "\"}",
        createdAt = 1_000L * id,
    )

    private fun randomText(random: Random, pool: List<String>): String {
        val wordCount = random.nextInt(0, 4)
        val builder = StringBuilder()
        for (index in 0 until wordCount) {
            if (index > 0) builder.append(' ')
            builder.append(pool[random.nextInt(pool.size)])
        }
        return builder.toString()
    }

    private fun randomAnnotation(random: Random, index: Int): ReaderAnnotation {
        val types = ReaderAnnotationType.values()
        val broken = random.nextInt(8) == 0
        return annotation(
            id = (index + 1).toLong(),
            type = types[random.nextInt(types.size)],
            quote = randomText(random, quotePool),
            note = randomText(random, notePool),
            tags = if (random.nextInt(4) == 0) listOf("tag" + index) else emptyList(),
            locatorError = if (broken) "E_BAD_LOCATOR" else null,
        )
    }

    /** 有重复条目（同一对象出现两次）的随机列表：契约要求重复条目原样保留。 */
    private fun randomList(random: Random, size: Int): List<ReaderAnnotation> {
        val list = ArrayList<ReaderAnnotation>(size)
        for (index in 0 until size) {
            if (index > 0 && random.nextInt(5) == 0) {
                list.add(list[random.nextInt(list.size)])
            } else {
                list.add(randomAnnotation(random, index))
            }
        }
        return list
    }

    private fun randomQuery(random: Random): String {
        val needle = when (random.nextInt(5)) {
            0 -> ""
            1 -> " \t\n "
            2 -> quotePool[random.nextInt(quotePool.size)]
            3 -> notePool[random.nextInt(notePool.size)]
            else -> "§NOMATCH" + random.nextInt(1000)
        }
        val shaped = if (random.nextBoolean()) needle.uppercase() else needle
        val pad = " ".repeat(random.nextInt(0, 3))
        return pad + shaped + pad
    }

    // ---- 断言工具 ----

    private fun assertSameElements(
        context: String,
        expected: List<ReaderAnnotation>,
        actual: List<ReaderAnnotation>,
    ) {
        assertEquals(context + "：条数", expected.size, actual.size)
        for (index in expected.indices) {
            assertSame(context + "：下标 " + index + " 必须是输入里的同一对象", expected[index], actual[index])
        }
    }

    private fun ids(annotations: List<ReaderAnnotation>): List<Long> = annotations.map { it.id }

    // ---- 1. 全类型随机列表 + 随机查询，对比独立 oracle ----

    @Test
    fun queryMatchesIndependentQuoteOrNoteOracleForMixedTypes() {
        val random = Random(0x29A001)
        var sawHit = false
        var sawMiss = false
        repeat(160) { sample ->
            val input = randomList(random, random.nextInt(0, 12)).toMutableList()
            val snapshot = input.toList()
            val query = randomQuery(random)

            val actual = AnnotationSearch.filter(input, query)
            val expected = oracle(snapshot, query)
            val context = "sample " + sample + "，query=[" + query + "]，input=" + ids(snapshot)

            assertEquals(context + "：与 oracle 条数一致", expected.size, actual.size)
            assertEquals(context + "：与 oracle 的 id 序列一致", ids(expected), ids(actual))
            assertSameElements(context, expected, actual)

            if (expected.isEmpty()) sawMiss = true else sawHit = true

            assertEquals(context + "：输入列表不能被改写", snapshot, input)
            assertEquals(context + "：输入长度不能变", snapshot.size, input.size)
        }
        assertTrue("样本必须同时覆盖命中与不命中，否则属性是空转", sawHit && sawMiss)
    }

    // ---- 2. 空查询：同一实例，且对每个类型筛选与计数都是恒等 ----

    @Test
    fun blankQueryIsIdentityForSearchAndEveryTypeFilter() {
        val random = Random(0x29A002)
        val blanks = listOf("", " ", "\t", "\n\t ", "   ", "\u000C")
        repeat(24) { sample ->
            val input = randomList(random, random.nextInt(0, 10))
            for (blank in blanks) {
                val searched = AnnotationSearch.filter(input, blank)
                assertSame("sample " + sample + "：空白 query 必须返回同一列表实例", input, searched)
                for (filter in AnnotationFilter.values()) {
                    val context = "sample " + sample + "，filter=" + filter + "，blank=[" + blank + "]"
                    assertSameElements(context, filterAnnotations(input, filter), filterAnnotations(searched, filter))
                    assertEquals(context + "：计数不受空查询影响", annotationFilterCounts(input), annotationFilterCounts(searched))
                }
            }
        }
    }

    // ---- 3. 搜索与类型筛选可交换（交集与先后顺序无关） ----

    @Test
    fun searchAndTypeFilterCommuteWithoutChangingResults() {
        val random = Random(0x29A003)
        repeat(96) { sample ->
            val input = randomList(random, random.nextInt(0, 14))
            val query = randomQuery(random)
            for (filter in AnnotationFilter.values()) {
                val context = "sample " + sample + "，filter=" + filter + "，query=[" + query + "]"
                val searchThenFilter = filterAnnotations(AnnotationSearch.filter(input, query), filter)
                val filterThenSearch = AnnotationSearch.filter(filterAnnotations(input, filter), query)

                assertSameElements(context + "：两种顺序结果必须一致", filterThenSearch, searchThenFilter)
                assertTrue(
                    context + "：交集不能比该档位全量还多",
                    searchThenFilter.size <= filterAnnotations(input, filter).size,
                )
                if (filter != AnnotationFilter.ALL) {
                    for (annotation in searchThenFilter) {
                        assertEquals(context + "：命中必须落在该档位（PDF 归高亮）", filter, bucketOf(annotation.type))
                    }
                }
            }
        }
    }

    // ---- 4. PDF 落在高亮档、笔记独立成档 ----

    @Test
    fun highlightBucketKeepsPdfRowsAndNoteBucketKeepsNotesUnderSearch() {
        val input = listOf(
            annotation(1, ReaderAnnotationType.BOOKMARK, quote = "moon river"),
            annotation(2, ReaderAnnotationType.HIGHLIGHT, quote = "moonlight sonata"),
            annotation(3, ReaderAnnotationType.PDF, quote = "moon map"),
            annotation(4, ReaderAnnotationType.NOTE, note = "moon 笔记"),
            annotation(5, ReaderAnnotationType.NOTE, quote = "sun", note = "day"),
        )
        val hits = AnnotationSearch.filter(input, "MOON")
        assertEquals(listOf(1L, 2L, 3L, 4L), ids(hits))
        assertEquals(listOf(2L, 3L), ids(filterAnnotations(hits, AnnotationFilter.HIGHLIGHT)))
        assertEquals(listOf(4L), ids(filterAnnotations(hits, AnnotationFilter.NOTE)))
        assertEquals(
            "id 1 是书签且 quote「moon river」含 MOON：交到书签档必须剩下它",
            listOf(1L),
            ids(filterAnnotations(hits, AnnotationFilter.BOOKMARK)),
        )
        assertEquals(
            "chips 计数按全量列表：书签 1、高亮（含 PDF）2、笔记 2",
            listOf(
                AnnotationFilter.BOOKMARK to 1,
                AnnotationFilter.HIGHLIGHT to 2,
                AnnotationFilter.NOTE to 2,
            ),
            annotationFilterCounts(input),
        )
        assertEquals(
            "ALL 档按全量取 5 条：类型过滤不看查询",
            listOf(1L, 2L, 3L, 4L, 5L),
            ids(filterAnnotations(input, AnnotationFilter.ALL)),
        )
    }

    // ---- 5. 无命中查询不得改动全量计数与档位归位 ----

    @Test
    fun queryWithoutHitsDoesNotChangeFullTypeCountsOrFilterResolution() {
        val input = listOf(
            annotation(1, ReaderAnnotationType.BOOKMARK, quote = "moon river"),
            annotation(2, ReaderAnnotationType.HIGHLIGHT, quote = "moonlight"),
            annotation(3, ReaderAnnotationType.PDF, quote = "moon map"),
            annotation(4, ReaderAnnotationType.NOTE, note = "moon note"),
        )
        val before = annotationFilterCounts(input)
        val hits = AnnotationSearch.filter(input, "no-such-phrase")

        assertTrue(hits.isEmpty())
        assertEquals("无命中查询不能改动全量类型计数", before, annotationFilterCounts(input))
        assertEquals(
            listOf(AnnotationFilter.BOOKMARK, AnnotationFilter.HIGHLIGHT, AnnotationFilter.NOTE),
            before.map { it.first },
        )
        for (entry in before) {
            val filter = entry.first
            assertTrue("前置条件：该档位在全量列表里确实有条目", entry.second > 0)
            assertEquals("档位必须按全量列表解析，搜索无命中不能把 chip 打回全部", filter, resolveFilter(input, filter))
            // 反证：若宿主误把搜索结果当成计数/归位依据，非 ALL 档位会被打回 ALL。这条专门卡住那种接线。
            assertEquals(AnnotationFilter.ALL, resolveFilter(hits, filter))
            assertTrue(filterAnnotations(input, resolveFilter(input, filter)).isNotEmpty())
        }
    }

    // ---- 6. 删除 / 编辑后按新输入重算，不缓存旧命中 ----

    @Test
    fun newInputListsAreRecomputedAfterDeleteAndEdit() {
        val a = annotation(1, ReaderAnnotationType.HIGHLIGHT, quote = "moonlit archive")
        val b = annotation(2, ReaderAnnotationType.NOTE, note = "moonlit 想法")
        val c = annotation(3, ReaderAnnotationType.BOOKMARK, quote = "sunrise")
        val query = "moonlit"

        val first = AnnotationSearch.filter(listOf(a, b, c), query)
        assertEquals(listOf(1L, 2L), ids(first))

        val afterDelete = AnnotationSearch.filter(listOf(b, c), query)
        assertEquals("删掉 a 后只剩 b", listOf(2L), ids(afterDelete))
        assertSame("仍然返回输入里的同一对象", b, afterDelete.single())
        assertEquals("旧结果不能随新输入变化", listOf(1L, 2L), ids(first))

        val editedB = b.copy(note = "改成别的批注")
        assertEquals("编辑后不再命中就必须消失", listOf(1L), ids(AnnotationSearch.filter(listOf(a, editedB, c), query)))

        val editedC = c.copy(quote = "MOONLIT 新版书签")
        val afterAddMatch = AnnotationSearch.filter(listOf(a, editedB, editedC), query)
        assertEquals("编辑出命中就必须出现", listOf(1L, 3L), ids(afterAddMatch))
        assertSame(editedC, afterAddMatch[1])

        assertSameElements(
            "同一 query、等价的新列表重复调用必须稳定",
            afterAddMatch,
            AnnotationSearch.filter(listOf(a, editedB, editedC), query),
        )
    }

    // ---- 7. 不同输入列表之间不串结果 ----

    @Test
    fun resultsBelongOnlyToTheInputListTheyWereComputedFrom() {
        val listA = listOf(
            annotation(1, ReaderAnnotationType.HIGHLIGHT, quote = "moon A", bookId = 7L),
            annotation(2, ReaderAnnotationType.NOTE, note = "moon A note", bookId = 7L),
        )
        val listB = listOf(
            annotation(1, ReaderAnnotationType.HIGHLIGHT, quote = "moon B", bookId = 8L),
            annotation(3, ReaderAnnotationType.NOTE, note = "sun B", bookId = 8L),
        )

        val hitsA = AnnotationSearch.filter(listA, "moon")
        val hitsB = AnnotationSearch.filter(listB, "moon")

        assertEquals(listOf(1L, 2L), ids(hitsA))
        assertEquals(listOf(1L), ids(hitsB))
        for (annotation in hitsB) {
            assertTrue("listB 的结果必须引用 listB 的对象", listB.any { it === annotation })
            assertTrue("listB 的结果不能混入 listA 的对象", listA.none { it === annotation })
        }
        assertNotEquals("同一 id 但不同书的行不能复用上一次命中", hitsA.first(), hitsB.first())
        assertEquals(8L, hitsB.single().bookId)

        assertSameElements("重新计算 listA 不受 listB 影响", hitsA, AnnotationSearch.filter(listA, "moon"))
        assertTrue(AnnotationSearch.filter(emptyList(), "moon").isEmpty())
    }

    // ---- 8. 重复条目与坏 locator 原样保留 ----

    @Test
    fun duplicateRowsAndBrokenLocatorsSurviveSearchUnchanged() {
        val shared = annotation(11, ReaderAnnotationType.HIGHLIGHT, quote = "moon shared")
        val broken = annotation(12, ReaderAnnotationType.NOTE, quote = "moon broken", locatorError = "E_BAD")
        val input = listOf(shared, broken, shared, annotation(13, ReaderAnnotationType.BOOKMARK, quote = "sun"))

        val hits = AnnotationSearch.filter(input, "moon")
        assertEquals("重复条目不能被去重", listOf(11L, 12L, 11L), ids(hits))
        assertSame(shared, hits[0])
        assertSame(shared, hits[2])
        assertEquals("坏 locator 仍保留在结果里，跳转禁用由原 UI 负责", "E_BAD", hits[1].locatorError)
        assertEquals(3, hits.size)
    }

    // ---- 9. 字面短语只作用于 quote / note，不外溢到元数据 ----

    @Test
    fun queryIsALiteralPhraseOverQuoteOrNoteOnly() {
        val decoy = annotation(
            id = 21,
            type = ReaderAnnotationType.NOTE,
            quote = "alpha",
            note = "beta",
            tags = listOf("gamma"),
        )
        val quoted = annotation(22, ReaderAnnotationType.HIGHLIGHT, quote = "Chapter opening")
        val input = listOf(decoy, quoted)

        assertEquals("子串命中 quote", listOf(21L), ids(AnnotationSearch.filter(input, "alp")))
        assertEquals("ignoreCase 命中 quote", listOf(21L), ids(AnnotationSearch.filter(input, "ALPHA")))
        assertEquals("ignoreCase 命中 note", listOf(21L), ids(AnnotationSearch.filter(input, "BET")))
        assertEquals("子串命中另一行 quote", listOf(22L), ids(AnnotationSearch.filter(input, "chapter")))

        assertTrue("tags 不是搜索域", AnnotationSearch.filter(input, "gamma").isEmpty())
        assertTrue("颜色不是搜索域", AnnotationSearch.filter(input, "FFF59D").isEmpty())
        assertTrue("locator 不是搜索域", AnnotationSearch.filter(input, "chap21").isEmpty())
        assertTrue("bookId 不是搜索域", AnnotationSearch.filter(input, "42").isEmpty())
        assertTrue("quote 与 note 不拼接", AnnotationSearch.filter(input, "alpha beta").isEmpty())
        assertTrue("中间空白不做归一化", AnnotationSearch.filter(input, "alpha  beta").isEmpty())
        assertTrue("query 不当正则", AnnotationSearch.filter(input, "alpha.*").isEmpty())
        assertTrue("正则元字符按字面处理", AnnotationSearch.filter(input, "Cha.*opening").isEmpty())
    }

    // ---- 10. 全量计数与档位归位的独立复算（随机样本） ----

    @Test
    fun fullTypeCountsIgnoreSearchAndFollowIndependentBucketOracle() {
        val random = Random(0x29A010)
        repeat(64) { sample ->
            val input = randomList(random, random.nextInt(0, 14))
            val query = randomQuery(random)
            val expected = expectedCounts(input)

            assertEquals("sample " + sample + "：计数必须与独立分桶一致", expected, annotationFilterCounts(input))
            AnnotationSearch.filter(input, query)
            assertEquals("sample " + sample + "：搜索后全量计数不变", expected, annotationFilterCounts(input))

            val noHits = AnnotationSearch.filter(input, "§NOMATCH" + sample)
            assertTrue("sample " + sample + "：哨兵查询必须无命中", noHits.isEmpty())
            assertEquals("sample " + sample + "：无命中后计数仍不变", expected, annotationFilterCounts(input))

            for (entry in expected) {
                val filter = entry.first
                assertEquals("sample " + sample + "：" + filter + " 必须按全量列表归位", filter, resolveFilter(input, filter))
                assertEquals(
                    "sample " + sample + "：" + filter + " 在全量列表下的条数",
                    entry.second,
                    filterAnnotations(input, filter).size,
                )
            }
        }
    }
}
