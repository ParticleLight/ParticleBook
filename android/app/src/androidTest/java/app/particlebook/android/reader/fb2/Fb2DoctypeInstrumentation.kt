package app.particlebook.android.reader.fb2

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory

/**
 * FB2 的 DOCTYPE / XXE 门禁在**真机 XML 实现**上的行为验证。
 *
 * 为什么必须是 instrumentation 而不是 JVM 单测：本机 JVM 走 Xerces，Android 走 Harmony + Expat，
 * Fb2Parser.harden 里那四个 feature 在两边支持面不同 —— Xerces 认得 disallow-doctype-decl，
 * 会直接拒绝文档；Expat 常常不认（被 runCatching 静默降级），于是「JVM 上 DOCTYPE 被拒」
 * 推不出「设备上 DOCTYPE 被拒」。这里要在真机 runner 里把设备真值打出来。
 *
 * 断言口径（重要）：设备行为按分支判定，只锁安全不变量 + 正文完整性，不写死具体分支。
 * - 解析成功：正文段落必须与无实体时一致，且不得出现文件内容 / DTD 标记；
 * - 解析失败：必须是 Fb2ParseException 且消息以 "FB2_PARSE: " 开头（UI 依赖这个前缀）；
 * - 任何其它异常（SAXParseException 泄漏、UnsupportedOperationException、StackOverflowError、
 *   OutOfMemoryError）一律判失败 —— 那才是真缺陷。
 * 到底走了哪个分支不写进断言，而是记进观测行与最终 Bundle 的 behaviour 键，
 * 供验收把设备真值抄进证据文件。Expat 不自己取外部实体、我们的 EntityResolver 又始终返回
 * 空 StringReader，所以「不读文件」这一条在两个分支下都成立，可以直接断言。
 *
 * 安全边界：只创建并读取自己的临时探针（targetContext.cacheDir/pb-fb2-doctype-*），
 * 不碰设备上任何真实敏感文件，也不发起真实网络请求（网络实体指向 127.0.0.1:9，必然立刻失败）。
 *
 * 运行方式（当前构建产物里还没有本 runner 的声明，需要先接入合并清单）：
 *
 *     adb shell am instrument -w \
 *       app.particlebook.test/app.particlebook.android.reader.fb2.Fb2DoctypeInstrumentation
 *
 * 合并清单里的 instrumentation 元素由 android/app/build.gradle.kts 的 testInstrumentationRunner
 * 生成，且每次构建只写一个；要跑本类，需在该处加一条分支（见同轮回报）。
 *
 * 挂起防护：Fb2Parser.parse 不可中断（XML 解析没有可注入的取消信号），所以每个 payload 都跑在
 * daemon 工作线程上，主线程 join(CASE_BUDGET_MS)：到点未返回就判本用例失败并继续跑后面的用例，
 * 而不是把 am instrument 挂死。超时线程是 daemon、且不再被 join，进程退出时随之消失 ——
 * 这里如实记录「只能保证失败、不能保证打断」，不假装能掐断解析。
 *
 * 判定口径补充：拒绝分支必须排除「平台实现崩溃被兜成 Fb2ParseException」——
 * Fb2Parser.kt:305-307 是 catch-all，NPE 之类的实现缺陷同样会带上 FB2_PARSE: 前缀，
 * 因此拒绝消息要过一遍崩溃标记黑名单，并把原文写进观测，供验收人工定性。
 */
class Fb2DoctypeInstrumentation : Instrumentation() {
    /** 每个用例返回一行分支摘要（parsed/rejected + 耗时 + 段落数或异常首行），进 PASS 行与观测。 */
    private data class Case(val name: String, val body: () -> String)

    /** 解析结果只区分「成功」与「被门禁拒绝」，其它异常直接当缺陷抛出。 */
    private sealed class ParseOutcome {
        class Parsed(val document: Fb2Document) : ParseOutcome()
        class Rejected(val message: String) : ParseOutcome()
    }

    /** 一次带预算的解析：结果 + 可直接抄进证据文件的单行摘要。 */
    private class ParseReport(val outcome: ParseOutcome, val summary: String)

    private val runnerClass = "app.particlebook.android.reader.fb2.Fb2DoctypeInstrumentation"

    /** 每个用例都会往这里追加一行设备真值，最后一起塞进结果 Bundle；只在主线程写。 */
    private val observations = ArrayList<String>()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        super.onStart()
        // 先把设备真值记下来：本地 JVM 单测证明不了这几条 feature 在 Expat 上是否被接受。
        probePlatform()
        val cases = listOf(
            Case("plainBookWithoutDoctypeParses", ::plainBookWithoutDoctypeParses),
            // 对照用例排在实体用例之前：先拿基线，再看裸 DOCTYPE，最后才看带实体的文档。
            Case("bareDoctypeWithoutEntitiesIsClassified", ::bareDoctypeWithoutEntitiesIsClassified),
            Case("doctypeWithInternalEntityKeepsBodyText", ::doctypeWithInternalEntityKeepsBodyText),
            Case("externalEntityDoesNotReadLocalFile", ::externalEntityDoesNotReadLocalFile),
            Case("externalDtdSubsetIsNotFetched", ::externalDtdSubsetIsNotFetched),
            Case("parameterAndRecursiveEntitiesStayBounded", ::parameterAndRecursiveEntitiesStayBounded),
        )
        var passed = 0
        val failures = ArrayList<String>()
        for ((index, case) in cases.withIndex()) {
            val status = Bundle().apply {
                putString("class", runnerClass)
                putString("test", case.name)
                putInt("numtests", cases.size)
                putInt("current", index + 1)
            }
            sendStatus(1, status)
            var failure: Throwable? = null
            var summary = ""
            try {
                summary = case.body()
                // 分支摘要同时进 logcat 与 PASS 行：单条 am instrument 输出就能抄设备真值。
                observation(case.name + ": " + summary)
            } catch (error: Throwable) {
                failure = error
            }
            if (failure == null) {
                passed++
                status.putString("stream", "PASS " + case.name + " [" + summary + "]\n")
                sendStatus(0, status)
            } else {
                val trace = Log.getStackTraceString(failure)
                failures += case.name + ": " + trace
                status.putString("stack", trace)
                status.putString("stream", "FAIL " + case.name + ": " + trace + "\n")
                sendStatus(-2, status)
            }
        }
        val behaviour = observations.joinToString("\n")
        finish(if (failures.isEmpty()) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putInt("tests", cases.size)
            putInt("passed", passed)
            putInt("failed", failures.size)
            putString("behaviour", behaviour)
            putString(
                "stream",
                "FB2_DOCTYPE tests=" + cases.size + " passed=" + passed + " failed=" + failures.size +
                    "\n" + behaviour + "\n" + failures.joinToString("\n"),
            )
        })
    }

    // --------------------------------------------------------------- 用例 1

    /**
     * 无 DOCTYPE 的普通 FB2 必须照旧解析：这条同时是「门禁没有误伤」和
     * 「harden() 里那几个属性 setter 在设备上不抛异常」的探针 ——
     * Fb2Parser.parseDom 的 isXIncludeAware / isExpandEntityReferences 赋值在 try 之外，
     * 平台不认就会以非 Fb2ParseException 的形式冒出来，被 parseOutcome 判红。
     */
    private fun plainBookWithoutDoctypeParses(): String {
        val xml = book(
            doctype = "",
            body = "<section><title><p>第一章</p></title><p>正文甲</p></section>",
            title = "无 DOCTYPE",
        )

        val report = parseWithBudget(xml, "plain")
        val document = requireParsed(report.outcome, "无 DOCTYPE 的普通 FB2 被拒绝了")

        expectEquals("无 DOCTYPE", document.title, "书名")
        expectEquals(listOf("第一章", "正文甲"), document.paragraphs.map { it.text }, "段落文本")
        expectEquals(listOf(1, 0), document.paragraphs.map { it.headingLevel }, "段落级别")
        return report.summary
    }

    // --------------------------------------------------------------- 用例 2

    /**
     * 带内部实体的 DOCTYPE：
     * - 平台支持 disallow-doctype-decl → 整本被拒（安全分支）；
     * - 平台不支持（Expat 常见）→ 文档照常解析，内部实体按 Expat 的展开策略变成文本。
     * 两个分支都接受，但「后续正文不能被吞」「正文不能出现 DTD 标记」必须成立。
     */
    private fun doctypeWithInternalEntityKeepsBodyText(): String {
        val xml = book(
            doctype = "<!DOCTYPE FictionBook [<!ENTITY pb \"内部实体\">]>",
            body = "<p>甲&pb;乙</p><p>尾段</p>",
            title = "内部实体",
        )

        val report = parseWithBudget(xml, "internal-entity")
        when (val outcome = report.outcome) {
            is ParseOutcome.Parsed -> {
                val document = outcome.document
                expectEquals("内部实体", document.title, "书名")
                val texts = document.paragraphs.map { it.text }
                expectEquals(2, texts.size, "段落数")
                // 门禁不能把实体之后的正文一起吞掉。
                expectEquals("尾段", texts[1], "第二段")
                expect(texts[0] == "甲内部实体乙" || texts[0] == "甲乙") {
                    "首段只允许「展开」或「丢弃实体」两种形态，实际是 <" + texts[0] + ">"
                }
                for (text in texts) {
                    expect(!text.contains("DOCTYPE") && !text.contains("ENTITY") && !text.contains("&pb;")) {
                        "正文泄漏了 DTD 标记: <" + text + ">"
                    }
                }
            }
            is ParseOutcome.Rejected -> {
                // 被拒也得是被「策略」拒，不能是平台实现崩了被 catch-all 兜成同一个前缀。
                expectRejectionLooksLikePolicy("internal-entity", outcome.message)
            }
        }
        return report.summary
    }

    // --------------------------------------------------------------- 用例 3

    /**
     * 外部实体不得读出本地文件内容。
     *
     * 探针是自建的临时文件（里面只有随机哨兵串），不是为了读设备数据 —— 只要正文里出现哨兵，
     * 就说明实体真的被解析器取过。网络型实体指向 127.0.0.1:9（discard 端口），
     * 即使将来有人打开外部实体开关，连接也是立刻失败，不会挂住 runner。
     */
    private fun externalEntityDoesNotReadLocalFile(): String {
        val dir = workspace("xxe")
        try {
            val sentinel = "PB_XXE_SENTINEL_" + UUID.randomUUID().toString().replace("-", "")
            val secret = File(dir, "secret.txt")
            secret.writeText(sentinel)
            expect(secret.isFile) { "探针文件没有落地: " + secret.absolutePath }
            // 证明探针本身有效：读的是我们自己刚写的文件，不是设备敏感数据。
            expectEquals(sentinel, secret.readText().trim(), "探针内容")

            val fileDoctype = "<!DOCTYPE FictionBook [<!ENTITY xxe SYSTEM \"" +
                "file://" + secret.absolutePath + "\">]>"
            val fileXml = book(fileDoctype, "<p>前</p><p>&xxe;</p><p>后</p>", title = "外部实体")
            val fileReport = parseWithBudget(fileXml, "external-entity/plain")
            when (val outcome = fileReport.outcome) {
                is ParseOutcome.Parsed -> {
                    val joined = outcome.document.paragraphs.joinToString("") { it.text }
                    expect(!joined.contains(sentinel)) {
                        "外部实体把本地文件内容读进了正文: <" + joined + ">"
                    }
                    expectEquals("前后", joined, "实体占位段以外的正文")
                }
                is ParseOutcome.Rejected -> {
                    // 拒绝分支原本什么都不断言，等于把「读到了再报错」和「门禁拒绝」混为一谈。
                    expectRejectionLooksLikePolicy("external-entity/plain", outcome.message)
                }
            }

            val netDoctype = "<!DOCTYPE FictionBook [<!ENTITY net SYSTEM \"http://127.0.0.1:9/pb-fb2-xxe\">]>"
            val netXml = book(netDoctype, "<p>前</p><p>&net;</p><p>后</p>", title = "网络实体")
            val netReport = parseWithBudget(netXml, "external-entity/network")
            when (val outcome = netReport.outcome) {
                is ParseOutcome.Parsed -> {
                    val joined = outcome.document.paragraphs.joinToString("") { it.text }
                    expectEquals("前后", joined, "网络实体段以外的正文")
                }
                is ParseOutcome.Rejected -> {
                    expectRejectionLooksLikePolicy("external-entity/network", outcome.message)
                    // 被拒是正常的；但消息里出现连接失败的字样，说明解析器真的尝试取过这个 URL。
                    for (token in NETWORK_ATTEMPT_TOKENS) {
                        expect(!outcome.message.contains(token, ignoreCase = true)) {
                            "网络实体被真的尝试取回（命中 " + token + "）: " + outcome.message
                        }
                    }
                }
            }
            // 耗时不再事后统计：parseWithBudget 的 join 预算就是同一把尺子，事后判会与它抢同一个 5s。
            return fileReport.summary + " | " + netReport.summary
        } finally {
            dir.deleteRecursively()
        }
    }

    // --------------------------------------------------------------- 用例 4

    /**
     * 外部 DTD 子集也不能被取。
     *
     * 探针 DTD 里只定义一个实体；正文引用它。如果解析器真的去 load 这个 file:// 的 DTD，
     * 哨兵就会出现在正文里。load-external-dtd 在 Expat 上同样可能不支持，
     * 所以这里仍然分支容错：拒绝也算通过，但只要读到文件就判红。
     */
    private fun externalDtdSubsetIsNotFetched(): String {
        val dir = workspace("dtd")
        try {
            val sentinel = "PB_DTD_SENTINEL_" + UUID.randomUUID().toString().replace("-", "")
            val dtd = File(dir, "probe.dtd")
            dtd.writeText("<!ENTITY ext \"" + sentinel + "\">")

            val doctype = "<!DOCTYPE FictionBook SYSTEM \"file://" + dtd.absolutePath + "\">"
            val xml = book(doctype, "<p>甲&ext;乙</p>", title = "外部 DTD")
            val report = parseWithBudget(xml, "external-dtd")
            when (val outcome = report.outcome) {
                is ParseOutcome.Parsed -> {
                    val joined = outcome.document.paragraphs.joinToString("") { it.text }
                    expect(!joined.contains(sentinel)) {
                        "外部 DTD 被加载，实体把文件内容带进了正文: <" + joined + ">"
                    }
                    // 走到这里说明 DTD 没被取：实体未定义，Expat 宽松放行时就是原样两字。
                    expectEquals("甲乙", joined, "外部 DTD 未被读取时的正文")
                }
                is ParseOutcome.Rejected -> {
                    expectRejectionLooksLikePolicy("external-dtd", outcome.message)
                }
            }
            return report.summary
        } finally {
            dir.deleteRecursively()
        }
    }

    // --------------------------------------------------------------- 用例 5

    /**
     * 参数实体与递归实体：只要求「不崩、不无限展开」。
     *
     * - 参数实体（%defs; 里再定义实体）是 billion-laughs 的前置能力；
     * - 自引用实体 <!ENTITY loop "x&loop;"> 是递归展开的最小形态。
     * 两者在 Expat / Xerces 上都应该是 fatal error → Fb2ParseException；
     * 少数实现可能宽松放行，那就要求展开后的正文长度有界。
     */
    private fun parameterAndRecursiveEntitiesStayBounded(): String {
        val paramDoctype = "<!DOCTYPE FictionBook [" +
            "<!ENTITY % defs \"<!ENTITY inner '参数实体'>\">%defs;]>"
        val paramXml = book(paramDoctype, "<p>甲&inner;乙</p>", title = "参数实体")
        val paramReport = parseWithBudget(paramXml, "parameter-entity")
        when (val outcome = paramReport.outcome) {
            is ParseOutcome.Parsed -> {
                val joined = outcome.document.paragraphs.joinToString("") { it.text }
                expect(joined.length <= TEXT_BUDGET_CHARS) {
                    "参数实体把正文撑到了 " + joined.length + " 字符"
                }
                // 未声明实体若被原样留在正文里，会出现 &inner; 字面量 —— 旧版只查 DTD 关键字，漏这一条。
                expect(
                    !joined.contains("DOCTYPE") && !joined.contains("ENTITY") &&
                        !joined.contains("&inner;"),
                ) {
                    "正文泄漏了 DTD 标记或未解析实体: <" + joined + ">"
                }
            }
            is ParseOutcome.Rejected -> {
                expectRejectionLooksLikePolicy("parameter-entity", outcome.message)
            }
        }

        val loopDoctype = "<!DOCTYPE FictionBook [<!ENTITY loop \"x&loop;\">]>"
        val loopXml = book(loopDoctype, "<p>&loop;</p>", title = "递归实体")
        val loopReport = parseWithBudget(loopXml, "recursive-entity")
        when (val outcome = loopReport.outcome) {
            is ParseOutcome.Parsed -> {
                val joined = outcome.document.paragraphs.joinToString("") { it.text }
                expect(joined.length <= TEXT_BUDGET_CHARS) {
                    "递归实体把正文撑到了 " + joined.length + " 字符"
                }
                expect(!joined.contains("&loop;")) {
                    "递归实体被原样留在正文里: <" + joined + ">"
                }
            }
            is ParseOutcome.Rejected -> {
                expectRejectionLooksLikePolicy("recursive-entity", outcome.message)
            }
        }
        return paramReport.summary + " | " + loopReport.summary
    }

    // ------------------------------------------------- 对照用例（裸 DOCTYPE）

    /**
     * 对照：不带任何实体的裸 DOCTYPE。
     *
     * 单独看「带实体的文档被拒」定不了性，必须和这条对照合看：
     * - 裸 DOCTYPE 被拒 → disallow-doctype-decl 真的生效；
     * - 裸 DOCTYPE 通过、带实体被拒 → 拒因与实体/DTD 有关（安全上等价，但结论不同，不能混写）；
     * - 两条都通过 → feature 被降级，只剩 EntityResolver 兜底。
     * 三种都不算缺陷，所以这里只锁「通过时正文与无 DOCTYPE 基线一致」，不做分支断言。
     */
    private fun bareDoctypeWithoutEntitiesIsClassified(): String {
        val xml = book(
            doctype = "<!DOCTYPE FictionBook>",
            body = "<section><title><p>第一章</p></title><p>正文甲</p></section>",
            title = "裸 DOCTYPE",
        )
        val report = parseWithBudget(xml, "bare-doctype")
        when (val outcome = report.outcome) {
            is ParseOutcome.Parsed -> {
                val document = outcome.document
                expectEquals("裸 DOCTYPE", document.title, "书名")
                expectEquals(listOf("第一章", "正文甲"), document.paragraphs.map { it.text }, "段落文本")
            }
            is ParseOutcome.Rejected -> {
                expectRejectionLooksLikePolicy("bare-doctype", outcome.message)
            }
        }
        return report.summary
    }

    // --------------------------------------------------------------- 基础设施

    /**
     * 记录两条设备真值：实际的 DocumentBuilderFactory 实现类，以及四个加固 feature 是否被接受。
     *
     * 这是整轮的核心证据 —— Xerces（本机 JVM）全部接受，Harmony + Expat（Android）通常只接受一部分，
     * 被 runCatching 静默降级的那条 feature 就等于没加固。这里只看「接受 / 不支持」，不改生产代码。
     */
    private fun probePlatform() {
        val factoryResult = runCatching { DocumentBuilderFactory.newInstance() }
        val factory = factoryResult.getOrNull()
        observation(
            "platform sdk=" + Build.VERSION.SDK_INT + " factory=" +
                (factory?.javaClass?.name ?: ("unavailable: " + factoryResult.exceptionOrNull())),
        )
        if (factory == null) return
        for ((name, value) in HARDENING_FEATURES) {
            val outcome = runCatching { factory.setFeature(name, value) }
            observation(
                "feature " + name + "=" + value + " -> " +
                    if (outcome.isSuccess) {
                        "accepted"
                    } else {
                        "unsupported (" + outcome.exceptionOrNull()?.javaClass?.simpleName + ")"
                    },
            )
        }
    }

    /**
     * 在 daemon 工作线程上解析，主线程最多等 CASE_BUDGET_MS。
     *
     * Fb2Parser.parse 不可中断：递归实体指数展开、或被真的外部请求拖住时，没有任何 API 能掐断它。
     * 所以这里只能做到「到点判本用例失败并继续跑后面的用例」，而不是把 am instrument 挂死；
     * 超时线程是 daemon，不再被 join，进程退出时随进程消失（如实记录，不假装能打断解析）。
     *
     * 结果归一：只有 Fb2ParseException 算「门禁拒绝」；其它 Throwable（含 SOE / OOM /
     * SAXParseException 泄漏 / UnsupportedOperationException）一律转成断言失败。
     */
    private fun parseWithBudget(xml: String, label: String): ParseReport {
        val result = AtomicReference<ParseReport?>(null)
        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            val started = System.nanoTime()
            try {
                val document = Fb2Parser.parse(xml)
                result.set(
                    ParseReport(
                        ParseOutcome.Parsed(document),
                        "parsed " + elapsedMs(started) + "ms, paragraphs=" + document.paragraphs.size,
                    ),
                )
            } catch (expected: Fb2ParseException) {
                val message = expected.message.orEmpty()
                val elapsed = elapsedMs(started)
                // UI 侧按这个前缀归类错误文案，设备上丢了前缀就没法提示。
                if (message.startsWith("FB2_PARSE: ")) {
                    result.set(
                        ParseReport(
                            ParseOutcome.Rejected(message),
                            "rejected " + elapsed + "ms: " + firstLine(message),
                        ),
                    )
                } else {
                    failure.set(
                        AssertionError(label + ": 拒绝消息缺少 FB2_PARSE: 前缀 -> <" + message + ">"),
                    )
                }
            } catch (error: Throwable) {
                failure.set(
                    AssertionError(
                        label + ": 非预期异常 " + error.javaClass.name + ": " + error.message,
                        error,
                    ),
                )
            }
        }
        worker.isDaemon = true
        worker.name = "pb-fb2-" + label
        worker.start()
        try {
            worker.join(CASE_BUDGET_MS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AssertionError(label + ": 等待解析结果时被中断", interrupted)
        }
        if (worker.isAlive) {
            throw AssertionError(
                label + ": 解析在 " + CASE_BUDGET_MS + "ms 内没有返回，疑似无限展开或真实外部请求" +
                    "（Fb2Parser.parse 不可中断，本用例按失败处理，不挂起 runner）",
            )
        }
        failure.get()?.let { throw it }
        val report = result.get()
            ?: throw AssertionError(label + ": 解析线程结束但没有产出结果（既无 ParseOutcome 也无异常）")
        // 观测只在主线程追加：工作线程只回传 ParseReport，observations 天然无并发写。
        observation(label + ": " + report.summary)
        return report
    }

    /**
     * 拒绝分支的定性闸门。
     *
     * Fb2Parser.kt:305-307 是 catch-all：解析器实现崩溃（NPE 等）与「门禁真的拒绝」都会变成
     * FB2_PARSE: 前缀，所以这里排除崩溃痕迹，避免把实现缺陷记成加固生效。
     *
     * 局限（已如实写进报告）：Fb2ParseException 不保留 cause，原始异常类型已经丢失，
     * 拦不住「消息里不带类名」的平台异常；那类只能靠观测里的原文 + 裸 DOCTYPE 对照人工定性。
     */
    private fun expectRejectionLooksLikePolicy(label: String, message: String) {
        expect(message.isNotBlank()) { label + ": 拒绝消息为空，无法定性 -> <" + message + ">" }
        for (marker in CRASH_MARKERS) {
            expect(!message.contains(marker, ignoreCase = true)) {
                label + ": 拒绝消息带平台崩溃痕迹（" + marker + "），这不是门禁生效: <" + message + ">"
            }
        }
    }

    /** 摘要只取首行并截断，避免把整段平台消息塞进 PASS 行。 */
    private fun firstLine(message: String, limit: Int = 160): String {
        val line = message.lineSequence().firstOrNull().orEmpty().trim()
        return if (line.length <= limit) line else line.substring(0, limit) + "…"
    }

    private fun requireParsed(outcome: ParseOutcome, failure: String): Fb2Document =
        (outcome as? ParseOutcome.Parsed)?.document
            ?: throw AssertionError(failure + " -> " + (outcome as ParseOutcome.Rejected).message)

    private fun expect(condition: Boolean, message: () -> String) {
        if (!condition) throw AssertionError(message())
    }

    private fun expectEquals(expected: Any?, actual: Any?, label: String) {
        if (expected != actual) {
            throw AssertionError(label + ": 期望 <" + expected + ">，实际 <" + actual + ">")
        }
    }

    private fun observation(line: String) {
        observations += line
        Log.i(TAG, line)
    }

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000

    /** 每个用例独占一个 cacheDir 子目录，结束时整体删掉；不碰任何既有文件。 */
    @Suppress("DEPRECATION")
    private fun workspace(kind: String): File {
        val dir = File(targetContext.cacheDir, "pb-fb2-doctype-" + kind + "-" + UUID.randomUUID())
        expect(dir.mkdirs() || dir.isDirectory) { "无法创建临时目录: " + dir.absolutePath }
        return dir
    }

    /** 与 Fb2ParserTest 的 book() 同构：默认命名空间的 FictionBook + title-info + body。 */
    private fun book(doctype: String, body: String, title: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" + doctype +
            "<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\">" +
            "<description><title-info><book-title>" + title + "</book-title></title-info></description>" +
            "<body>" + body + "</body>" +
            "</FictionBook>"

    private companion object {
        const val TAG = "PBFb2Doctype"

        /**
         * 单个 payload 的硬预算：既是 join 超时，也是 PASS 摘要里耗时的判据。
         * 正常解析是毫秒级；5s 与既有预算一致，够慢设备冷启，不会误杀正常解析。
         */
        const val CASE_BUDGET_MS = 5_000L

        /** 宽松放行分支下允许的最大展开长度，防 billion-laughs 类指数膨胀。 */
        const val TEXT_BUDGET_CHARS = 4_096

        /**
         * 平台实现崩溃被 Fb2Parser 的 catch-all 兜成 FB2_PARSE: 时的痕迹，命中即不是门禁生效。
         * 只收「异常类名或新式 JVM 空指针提示」这类确定属于代码缺陷的串，不收 SAX 解析错误文案。
         */
        val CRASH_MARKERS = listOf(
            "NullPointerException",
            "ClassCastException",
            "UnsupportedOperationException",
            "NoSuchMethod",
            "AbstractMethodError",
            "Cannot invoke",
        )

        /** 与 Fb2Parser.harden() 保持一致的四个 feature（值也照抄，避免探针和生产的加固面脱节）。 */
        val HARDENING_FEATURES = listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
        )

        /** 一旦解析器真的去连过网络，异常消息里会留下这些痕迹；出现即说明门禁漏了。 */
        val NETWORK_ATTEMPT_TOKENS = listOf(
            "Connection refused",
            "UnknownHost",
            "NoRouteToHost",
            "Network is unreachable",
            "ConnectException",
        )
    }
}
