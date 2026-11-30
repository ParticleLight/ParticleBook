package app.particlebook.android.reader.mobi

import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MobiParser] 的失败契约：任何打不开的情况都必须是 [MobiParseException]。
 *
 * 这条在 JVM 上尤其重要：宿主机没有 libpbcore，动态库加载会失败。如果让 object 的
 * <clinit> 直接 loadLibrary，第一次访问抛 UnsatisfiedLinkError，之后每次都变成
 * NoClassDefFoundError("Could not initialize class ...") —— 两个都是 Error，
 * 调用方按契约只接 Exception，就崩在打开书本那一步。这里把「必须抛 MobiParseException」
 * 钉成测试，防止以后有人把 loadLibrary 挪回 init 里。
 */
class MobiParserTest {

    @Test
    fun unopenableFileBecomesMobiParseException() {
        val missing = File("mobi-parser-test-" + System.nanoTime() + ".mobi")

        val failure = try {
            MobiParser.parse(missing)
            null
        } catch (error: MobiParseException) {
            error
        } catch (throwable: Throwable) {
            throw AssertionError("必须是 MobiParseException，实际是 " + throwable.javaClass.name, throwable)
        }

        assertNotNull(failure)
        val message = failure!!.message ?: ""
        assertTrue("message 必须带契约前缀，实际是: " + message, message.startsWith("MOBI_PARSE: "))
    }
}
