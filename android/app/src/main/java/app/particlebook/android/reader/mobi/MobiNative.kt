package app.particlebook.android.reader.mobi

/**
 * libmobi 封装层的 JNI 声明（C++ 侧见 android/app/src/main/cpp/mobi_bridge.cpp）。
 *
 * 这层刻意只做搬运：路径按 UTF-8 字节进出，正文与图片按 byte[] 进出，失败码放进 int[1] 回传。
 *
 * 为什么不用 jstring：JNI 的 GetStringUTFChars / NewStringUTF 都是 modified UTF-8，
 * 路径里的 emoji 会被改成代理对编码导致 fopen 找不到文件，正文里的 U+0000 会被静默改写。
 * 为什么不在原生层抛异常：失败码交给 [MobiStatus] 映射，文案可以在 JVM 单测里覆盖，
 * 也不需要在 JNI 里 FindClass 找 Kotlin 异常类。
 *
 * 句柄是 C++ 对象指针的地址，只在 [open] 与 [close] 之间有效；[close] 之后再传进来是未定义行为，
 * 所以 [MobiParser] 用 try / finally 包住整个生命周期。
 */
internal object MobiNative {

    /**
     * 动态库加载失败的原因；null 表示 libpbcore 已加载。
     *
     * 不在这里直接抛，是因为 <clinit> 失败会让整个 object 变成 erroneous：
     * 第一次访问抛 UnsatisfiedLinkError（Error 不会被包成 ExceptionInInitializerError，实测如此），
     * 之后每次访问都变成 NoClassDefFoundError("Could not initialize class ...")。
     * 用户重试打开书本时拿到的就是一个跟原因无关的 Error，而 [MobiParser] 的契约只承诺
     * [MobiParseException]。把原因存下来、由调用方统一翻译，异常类型与文案才稳定。
     */
    internal val loadFailure: UnsatisfiedLinkError? = try {
        System.loadLibrary("pbcore")
        null
    } catch (error: UnsatisfiedLinkError) {
        error
    }

    /**
     * 打开并解包。返回 0 表示失败，原因写进 [status]（取值见 [MobiStatus]）。
     * 四个上限传 0 表示用原生层的默认值（见 mobi_document.h 的 Limits）。
     */
    external fun open(
        path: ByteArray,
        maxTextBytes: Long,
        maxPartBytes: Long,
        maxResourceBytes: Long,
        maxMetaBytes: Long,
        status: IntArray,
    ): Long

    external fun close(handle: Long)

    /** 0 = mobi6，1 = kf8，2 = hybrid；句柄无效时返回 -1。 */
    external fun flavor(handle: Long): Int

    /** 书名 / 作者的 UTF-8 字节；没有元数据时是空数组，句柄无效时是 null。 */
    external fun title(handle: Long): ByteArray?
    external fun author(handle: Long): ByteArray?

    external fun partCount(handle: Long): Int

    /** 第 index 个 markup 分片的 UTF-8 字节；下标越界返回 null。 */
    external fun partBytes(handle: Long, index: Int): ByteArray?

    external fun resourceCount(handle: Long): Int

    /** uid 对应的图片字节；不存在 / 不是图片 / 超限时返回 null，原因写进 [status]。 */
    external fun resourceBytes(handle: Long, uid: Int, status: IntArray): ByteArray?
}
