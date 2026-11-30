package app.particlebook.android.reader.mobi

import android.util.Log
import java.io.File

/**
 * MOBI / AZW / AZW3 → [MobiDocument] 的解析入口（契约）。
 *
 * 实现归属：mobi-engine。契约冻结后本文件的签名不允许改：
 * - [parse] 必须在 **IO 线程** 调用；
 * - 不认识的容器 / 加密 / 损坏文件抛 [MobiParseException]，message 带原因；
 * - 不打印、不记录正文内容，日志只允许文件名、大小、flavor 与耗时。
 *
 * 分工：容器解析在原生层（libmobi，见 cpp/mobi_document.cpp），
 * markup → 段落 / 图片在纯 Kotlin 侧（[MobiParagraphs] / [MobiImageResolver]）。
 * 这么切的原因是原生层只能靠真实样本验证，而段落投影可以 JVM 单测逐条覆盖。
 */
internal object MobiParser {

    private const val TAG = "PBMOBI"

    fun parse(file: File): MobiDocument {
        val startedAt = System.nanoTime()
        // 库没装好属于构建问题，但用户视角就是「这本书打不开」：报成契约里的解析失败，
        // 不要让它变成 ExceptionInInitializerError（Error 不会被 catch (e: Exception) 接住）。
        MobiNative.loadFailure?.let { error ->
            throw MobiParseException("MOBI_PARSE: 原生解析库未加载（libpbcore）", error)
        }
        // 路径按 UTF-8 字节交给原生层：JNI 的 modified UTF-8 会把 emoji 文件名改坏。
        val pathBytes = file.path.toByteArray(Charsets.UTF_8)
        val status = IntArray(1)
        val handle = try {
            // 四个上限传 0：用原生层的默认值，默认值的依据写在 mobi_document.h 的 Limits 注释里。
            MobiNative.open(pathBytes, 0L, 0L, 0L, 0L, status)
        } catch (error: UnsatisfiedLinkError) {
            // 少了 libpbcore.so 属于构建问题，但用户看到的应该是「打不开这本书」而不是崩溃；
            // 原因保留在 cause 里，日志里能直接看出是原生库没加载。
            throw MobiParseException("MOBI_PARSE: 原生解析库未加载（libpbcore）", error)
        }
        if (handle == 0L) {
            throw MobiParseException("MOBI_PARSE: " + MobiStatus.describe(status[0]))
        }
        try {
            val flavor = MobiStatus.flavorName(MobiNative.flavor(handle))
            val title = decodeMetadata(MobiNative.title(handle))
            val author = decodeMetadata(MobiNative.author(handle))

            val partCount = MobiNative.partCount(handle)
            val parts = ArrayList<ByteArray>(partCount.coerceAtLeast(0))
            for (index in 0 until partCount) {
                MobiNative.partBytes(handle, index)?.let(parts::add)
            }

            // 图片字节在句柄关闭前取；TextImage 拿到的是副本，关句柄之后照样能渲染。
            // MobiImageResolver 是普通类，尾随 lambda 不适用；显式构造 SAM 才能把 JNI 取字节接进来。
            val images = MobiImageResolver(
                source = MobiResourceSource { uid ->
                    val resourceStatus = IntArray(1)
                    MobiNative.resourceBytes(handle, uid, resourceStatus)
                },
            )
            val paragraphs = MobiParagraphs.project(parts, flavor, images)
            if (paragraphs.isEmpty()) {
                throw MobiParseException("MOBI_PARSE: 正文为空")
            }

            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            Log.i(
                TAG,
                "mobi 解析完成 name=" + file.name + " bytes=" + file.length() +
                    " flavor=" + flavor + " parts=" + parts.size +
                    " paragraphs=" + paragraphs.size + " elapsed=" + elapsedMs + "ms",
            )
            return MobiDocument(title = title, author = author, paragraphs = paragraphs, flavor = flavor)
        } finally {
            MobiNative.close(handle)
        }
    }

    /** 元数据是 UTF-8 字节；空数组与空白串都当「没有」，交给导入流程用文件名兜底。 */
    private fun decodeMetadata(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val text = String(bytes, Charsets.UTF_8).trim()
        return text.ifEmpty { null }
    }
}
