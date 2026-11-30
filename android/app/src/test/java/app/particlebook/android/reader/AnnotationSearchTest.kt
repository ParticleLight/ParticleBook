package app.particlebook.android.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val BOOK_ID = 42L

/**
 * [AnnotationSearch.filter] 的 JVM 命名回归：只锁第 29 批冻结契约里「用户能看到哪些行」那部分。
 *
 * 覆盖：quote/note 任一路命中、大小写、中文、trim、纯空白返回原实例、字面正则元字符、
 * 整条短语不跨字段、tags/id/颜色/locator/位置副标题不参与、空输入、顺序与对象身份、
 * 重复条目、坏 locator 照常参与、入参不被修改。
 *
 * 刻意不断言的东西（写了就是在给契约加码）：
 * - 大小写只按 contains(ignoreCase = true) 的已知行为：ß 与 SS 不互命中这一条是 JDK21 实测的
 *   BMP 反例，不推广成「所有 Unicode 都不折叠」；代理对（emoji / 补充平面字符）与全半角归一化
 *   一律不下断言 —— 不编造平台细节，等 Lead 的全量真机/构建验证；
 * - 不对 U+00A0（NBSP）这类边界空白下断言：空白集合以 query.trim() 的实际 Kotlin 行为为准，
 *   本文件只用输入框里确定会出现在首尾的 ASCII 空白（含 U+000C）；
 * - 搜索与类型 chip 的交集、chip 计数、导出范围都在宿主与 app.particlebook.android.ui 那层，
 *   由同批另一份组合回归负责，这里不重复断言。
 *
 * 所有用例都用真实 [ReaderAnnotation] 构造，不走 fake/mock：本层契约只吃这个模型。
 */
class AnnotationSearchTest {

    private fun annotation(
        id: Long,
        quote: String = "",
        note: String = "",
        type: ReaderAnnotationType = ReaderAnnotationType.HIGHLIGHT,
        locator: ReaderLocator = ReaderLocator.Text(offset = id.toInt()),
        tags: List<String> = emptyList(),
        color: String? = null,
        locatorError: String? = null,
    ): ReaderAnnotation = ReaderAnnotation(
        id = id,
        bookId = BOOK_ID,
        type = type,
        locator = locator,
        quote = quote,
        note = note,
        color = color,
        tags = tags,
        locatorError = locatorError,
        rawLocatorJson = if (locatorError == null) null else "{\"offset\":\"broken\"}",
        createdAt = 1_000L * id,
    )

    private fun ids(annotations: List<ReaderAnnotation>): List<Long> = annotations.map { it.id }

    /** 只回 id，断言读起来比逐个比对象清楚；身份断言单独用 [assertSame]。 */
    private fun matches(annotations: List<ReaderAnnotation>, query: String): List<Long> =
        ids(AnnotationSearch.filter(annotations, query))

    // ---- 空查询：必须原样返回同一个列表实例 ----

    @Test
    fun blankQuery_returnsSameInstance() {
        val list = listOf(annotation(1, quote = "alpha"), annotation(2, note = "beta"))
        // 空串不是「筛掉所有行」，而是「没在搜」。返回副本会让调用方的派生缓存无谓失效。
        assertSame(list, AnnotationSearch.filter(list, ""))
    }

    @Test
    fun whitespaceOnlyQuery_returnsSameInstance() {
        val list = listOf(annotation(1, quote = "alpha"), annotation(2, note = "beta"))
        // 输入框里会出现的 ASCII 空白，其中 U+000C（换页符）最容易漏。
        // U+00A0 之类边界空白不在此列：是否属于 trim() 的集合按 Kotlin 实际行为，本文件不替平台下断言。
        val blankQueries = listOf(" ", "   ", "\t", "\n", "\r\n", "\u000C", " \t\u000C\n ")
        for (query in blankQueries) {
            assertSame(
                "trim 后为空的查询必须返回入参本身（长度 " + query.length + "）",
                list,
                AnnotationSearch.filter(list, query),
            )
        }
    }

    @Test
    fun emptyInput_blankQueryReturnsSameInstance() {
        val empty = emptyList<ReaderAnnotation>()
        assertSame(empty, AnnotationSearch.filter(empty, "   "))
    }

    @Test
    fun emptyInput_realQueryReturnsEmpty() {
        val empty = emptyList<ReaderAnnotation>()
        assertTrue(AnnotationSearch.filter(empty, "alpha").isEmpty())
    }

    // ---- trim：查询首尾空白先去掉再匹配 ----

    @Test
    fun queryIsTrimmedBeforeMatching() {
        val list = listOf(annotation(1, quote = "alphabet"), annotation(2, quote = "beta"))
        // 输入框里最常见的形态就是「粘了一个空格/换行」：不 trim 就变成永远空列表。
        assertEquals(listOf(1L), matches(list, "  alpha\t\n"))
    }

    // ---- quote / note 都是搜索面 ----

    @Test
    fun quoteSubstring_matchesFromAnyPosition() {
        val list = listOf(annotation(1, quote = "the needle sits in the middle"))
        assertEquals(listOf(1L), matches(list, "the needle"))
        assertEquals(listOf(1L), matches(list, "needle"))
        assertEquals(listOf(1L), matches(list, "middle"))
    }

    @Test
    fun noteSubstring_matches() {
        val list = listOf(annotation(1, note = "见第三章关于 needle 的讨论"))
        assertEquals(listOf(1L), matches(list, "needle"))
        assertEquals(listOf(1L), matches(list, "第三章"))
    }

    @Test
    fun quoteOrNote_eitherFieldMatches() {
        val list = listOf(
            annotation(1, quote = "needle in quote"),
            annotation(2, note = "needle in note"),
            annotation(3, quote = "haystack", note = "also haystack"),
        )
        assertEquals(listOf(1L, 2L), matches(list, "needle"))
    }

    @Test
    fun bothFieldsMatch_appearsOnce() {
        val list = listOf(annotation(1, quote = "needle", note = "needle detail"))
        // 两字段是 || 判定，不是各挑一遍再拼：同一条标注命中两次也只能出现一行。
        val result = AnnotationSearch.filter(list, "needle")
        assertEquals(1, result.size)
        assertEquals(listOf(1L), ids(result))
    }

    // ---- 大小写 ----

    @Test
    fun caseInsensitive_inQuote() {
        val list = listOf(annotation(1, quote = "Alpha Beta"))
        for (query in listOf("alpha", "ALPHA", "AlPhA", "beta")) {
            assertEquals("quote 必须忽略大小写：" + query, listOf(1L), matches(list, query))
        }
    }

    @Test
    fun caseInsensitive_inNote() {
        val list = listOf(annotation(1, note = "Footnote Text"))
        for (query in listOf("footnote", "FOOTNOTE", "Text")) {
            assertEquals("note 必须忽略大小写：" + query, listOf(1L), matches(list, query))
        }
    }

    @Test
    fun caseInsensitive_nonAsciiSingleCharFolding() {
        val list = listOf(annotation(1, quote = "Привет, мир"))
        // 西里尔大小写是 1:1 码元映射：任何按码元比较的 ignoreCase 实现都该命中，不涉及多字符折叠。
        assertEquals(listOf(1L), matches(list, "привет"))
        assertEquals(listOf(1L), matches(list, "ПРИВЕТ"))
    }

    @Test
    fun caseInsensitive_doesNotAssumeMultiCharLocaleFolding() {
        val list = listOf(annotation(1, quote = "straße"))
        // 契约只走 contains(ignoreCase = true)：JDK21 实测 ß 不与 SS 互命中。
        // 这里只锁这条 BMP 反例，不推广成通用 Unicode 结论（代理对/全半角一律不断言）。
        assertTrue("STRASSE 不该命中 straße", matches(list, "STRASSE").isEmpty())
        // 同长度的逐码元变体仍然命中：ß 自身不变，其余字母各自折叠。
        assertEquals(listOf(1L), matches(list, "STRAßE"))
    }

    // ---- 中文 ----

    @Test
    fun chineseSubstring_inQuote() {
        val list = listOf(annotation(1, quote = "这是一段中文引文，包含关键词搜索。"))
        assertEquals(listOf(1L), matches(list, "关键词"))
        assertEquals(listOf(1L), matches(list, "中文引文"))
    }

    @Test
    fun chineseSubstring_inNote() {
        val list = listOf(annotation(1, note = "笔记里也写了关键词，引文栏留空。"))
        assertEquals(listOf(1L), matches(list, "关键词"))
        assertEquals(listOf(1L), matches(list, "引文栏"))
    }

    @Test
    fun singleCharacterQuery_matchesAnywhere() {
        val list = listOf(annotation(1, quote = "queue"), annotation(2, quote = "Q and A"))
        assertEquals(listOf(1L, 2L), matches(list, "q"))
    }

    // ---- 字面匹配：正则元字符不能生效 ----

    @Test
    fun regexMetacharacters_matchLiterally() {
        val list = listOf(
            annotation(1, quote = "a.*b"),
            annotation(2, quote = "a[1]"),
            annotation(3, quote = "(x|y)"),
            annotation(4, quote = "C++"),
            annotation(5, quote = "100\$"),
            annotation(6, quote = "a\\b"),
        )
        // 拿 Regex 实现这几条会抛 PatternSyntaxException 或匹配到别的行，两种都算破坏契约。
        assertEquals(listOf(1L), matches(list, ".*"))
        assertEquals(listOf(2L), matches(list, "[1]"))
        assertEquals(listOf(3L), matches(list, "(x|y)"))
        assertEquals(listOf(4L), matches(list, "C++"))
        assertEquals(listOf(5L), matches(list, "100\$"))
        assertEquals(listOf(6L), matches(list, "a\\b"))
    }

    @Test
    fun regexDot_isLiteralNotWildcard() {
        val list = listOf(annotation(1, quote = "axb"), annotation(2, quote = "a.b"))
        // . 只匹配真正的点，不是「任意字符」。
        assertEquals(listOf(2L), matches(list, "a.b"))
        assertEquals(listOf(1L), matches(list, "axb"))
    }

    @Test
    fun regexAlternation_isLiteralNotOperator() {
        val list = listOf(
            annotation(1, quote = "cat"),
            annotation(2, quote = "dog"),
            annotation(3, quote = "cat|dog"),
        )
        // | 不是「或」：只有字面写着 cat|dog 的那一行命中。
        assertEquals(listOf(3L), matches(list, "cat|dog"))
    }

    @Test
    fun regexUnbalancedBracket_isLiteralAndSafe() {
        val list = listOf(annotation(1, quote = "a[b"), annotation(2, quote = "plain"))
        // 未闭合的 [ 正是正则实现会当场炸的输入；契约要求它只是一段文本。
        assertEquals(listOf(1L), matches(list, "["))
        assertEquals(listOf(1L), matches(list, "a["))
    }

    // ---- 整条短语：不分词、不跨字段、不做空白归一化 ----

    @Test
    fun phraseWithSpace_matchesOnlyContiguousText() {
        val list = listOf(
            annotation(1, quote = "alpha beta gamma"),
            annotation(2, quote = "alpha, beta"),
            annotation(3, quote = "alpha  beta"),
            annotation(4, note = "alpha beta"),
        )
        // 中间的分隔符原样保留：不拆词、不把连续空白压成一个。
        assertEquals(listOf(1L, 4L), matches(list, "alpha beta"))
    }

    @Test
    fun phrase_doesNotSpanQuoteAndNote() {
        val list = listOf(annotation(1, quote = "alpha", note = "beta"))
        // 拼字段会造出原文里并不存在的短语，命中一条用户翻不到依据的行。
        assertTrue(matches(list, "alpha beta").isEmpty())
        assertTrue(matches(list, "alphabeta").isEmpty())
    }

    @Test
    fun phrase_doesNotSpanTwoAnnotations() {
        val list = listOf(annotation(1, quote = "alpha"), annotation(2, quote = "beta"))
        // 命中判定是逐行独立，不把相邻两条标注接起来。
        assertTrue(matches(list, "alpha beta").isEmpty())
    }

    // ---- 非搜索字段 ----

    @Test
    fun tagsAreNotSearched() {
        val list = listOf(annotation(1, quote = "正文", tags = listOf("secret-tag", "待办")))
        assertTrue("tags 是元数据，不是原文", matches(list, "secret-tag").isEmpty())
        assertTrue("中文标签同样不参与", matches(list, "待办").isEmpty())
        assertEquals(listOf(1L), matches(list, "正文"))
    }

    @Test
    fun idColorAndLocatorAreNotSearched() {
        val list = listOf(
            annotation(
                777L,
                quote = "unrelated quote",
                color = "#FFFF00",
                locator = ReaderLocator.Epub(chapterHref = "chapter-secret.xhtml", blockIndex = 0),
            ),
        )
        assertTrue("id 不参与内容搜索", matches(list, "777").isEmpty())
        assertTrue("颜色值不参与内容搜索", matches(list, "FFFF00").isEmpty())
        assertTrue("locator 不参与内容搜索", matches(list, "chapter-secret").isEmpty())
        assertEquals(listOf(777L), matches(list, "unrelated"))
    }

    @Test
    fun subtitleIsNotSearched() {
        val list = listOf(annotation(1, quote = "原文引文", locator = ReaderLocator.Pdf(page = 3)))
        // 侧栏副标题（PDF 的「第 N 页」）由 locator 现算，不是存储字段，也不在搜索面内。
        assertTrue(matches(list, "第 3 页").isEmpty())
        assertTrue(matches(list, "第3页").isEmpty())
    }

    @Test
    fun emptyFields_neverMatchNonBlankQuery() {
        val list = listOf(annotation(1), annotation(2, quote = "", note = "  "))
        assertTrue(matches(list, "a").isEmpty())
    }

    @Test
    fun noMatch_returnsEmptyList() {
        val list = listOf(annotation(1, quote = "alpha"), annotation(2, note = "beta"))
        val result = AnnotationSearch.filter(list, "gamma")
        assertTrue(result.isEmpty())
        assertEquals(0, result.size)
    }

    // ---- 顺序、身份、重复项 ----

    @Test
    fun preservesOrderAndObjectIdentity() {
        val a = annotation(5, quote = "needle one")
        val b = annotation(1, quote = "needle two")
        val c = annotation(3, quote = "nothing here")
        val d = annotation(9, note = "needle three")
        val result = AnnotationSearch.filter(listOf(a, b, c, d), "needle")
        assertEquals(listOf(5L, 1L, 9L), ids(result))
        // 只挑选、不复制：UI 的 key、编辑/删除目标都按对象身份找。
        assertSame(a, result[0])
        assertSame(b, result[1])
        assertSame(d, result[2])
    }

    @Test
    fun duplicateEntries_areKept() {
        val dup = annotation(8, quote = "needle")
        val other = annotation(2, quote = "nothing")
        val result = AnnotationSearch.filter(listOf(dup, other, dup), "needle")
        assertEquals(2, result.size)
        assertEquals(listOf(8L, 8L), ids(result))
        assertSame(dup, result[0])
        assertSame(dup, result[1])
    }

    // ---- 坏 locator 仍参与 ----

    @Test
    fun badLocator_matchedByQuote() {
        val broken = annotation(
            4,
            quote = "alpha quote",
            locator = ReaderLocator.Text(offset = 0),
            locatorError = "locator 无法解析",
        )
        val good = annotation(5, quote = "alpha other")
        assertEquals(listOf(4L, 5L), matches(listOf(broken, good), "alpha"))
        // 搜索不改写标注：跳转禁用由原 UI 按 locatorError 决定，不在这里顺手清掉。
        assertEquals("locator 无法解析", broken.locatorError)
    }

    @Test
    fun badLocator_matchedByNote() {
        val broken = annotation(
            6,
            note = "alpha note",
            locator = ReaderLocator.Text(offset = 0),
            locatorError = "locator json 损坏",
        )
        assertEquals(listOf(6L), matches(listOf(broken), "alpha"))
        assertEquals("locator json 损坏", broken.locatorError)
    }

    // ---- 纯函数性质 ----

    @Test
    fun searchIgnoresAnnotationType() {
        val list = ReaderAnnotationType.entries.mapIndexed { index, type ->
            annotation((index + 1).toLong(), quote = "shared token", type = type)
        }
        // 类型 chip 是宿主的交集逻辑；本层对四种类型一视同仁，选出所有命中行。
        assertEquals(listOf(1L, 2L, 3L, 4L), matches(list, "shared token"))
    }

    @Test
    fun repeatedCalls_areStable() {
        val list = listOf(annotation(1, quote = "alpha"), annotation(2, note = "beta"))
        val once = ids(AnnotationSearch.filter(list, " alpha "))
        assertEquals(once, ids(AnnotationSearch.filter(list, "alpha")))
        assertEquals(once, ids(AnnotationSearch.filter(list, " alpha ")))
    }

    @Test
    fun inputListAndAnnotations_areNotModified() {
        val first = annotation(1, quote = "alpha", note = "first note")
        val second = annotation(2, quote = "beta", note = "")
        val input = mutableListOf(first, second)
        val snapshot = input.toList()

        assertEquals(listOf(1L), ids(AnnotationSearch.filter(input, "alpha")))

        // 入参既不能被重排、删元素，也不能被换成新对象。
        assertEquals(snapshot, input)
        assertEquals(2, input.size)
        assertSame(first, input[0])
        assertSame(second, input[1])
        assertEquals("alpha", first.quote)
        assertEquals("first note", first.note)
        assertEquals("beta", second.quote)
    }
}
