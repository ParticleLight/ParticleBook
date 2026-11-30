package app.particlebook.android.reader.mobi

/**
 * 原生层失败码与容器类型的 Kotlin 镜像。
 *
 * 数字必须和 android/app/src/main/cpp/mobi_document.h 里的 pbmobi::Status 一一对应：
 * 0..16 是 libmobi 的 MOBI_RET 原值（透传），100 起是本项目自己加的。
 *
 * 为什么文案放在 Kotlin 而不是 C++：错误信息要进日志和界面，措辞属于产品决定；
 * 而且纯 Kotlin 的映射表能在 JVM 单测里逐条覆盖，C++ 里只能靠人读。
 */
internal object MobiStatus {

    const val OK = 0
    const val ERROR = 1
    const val DATA_CORRUPT = 3
    const val FILE_NOT_FOUND = 4
    const val FILE_ENCRYPTED = 5
    const val FILE_UNSUPPORTED = 6
    const val MALLOC_FAILED = 7
    const val INVALID_HANDLE = 100
    const val FILE_UNREADABLE = 101
    const val LIMIT_EXCEEDED = 102
    const val INDEX_OUT_OF_RANGE = 103
    const val NOT_AN_IMAGE = 104

    /** 失败码 → 中文原因。未知码也要说清是哪个码，否则线上日志里只剩一串数字。 */
    fun describe(code: Int): String = when (code) {
        OK -> "成功"
        ERROR -> "解析失败"
        DATA_CORRUPT -> "文件结构损坏"
        FILE_NOT_FOUND -> "文件不存在或不可读"
        FILE_ENCRYPTED -> "文件受 DRM 保护"
        FILE_UNSUPPORTED -> "不是受支持的 MOBI / AZW3 容器"
        MALLOC_FAILED -> "内存不足"
        INVALID_HANDLE -> "原生句柄无效"
        FILE_UNREADABLE -> "文件打不开"
        LIMIT_EXCEEDED -> "正文或单张图片超出大小上限"
        INDEX_OUT_OF_RANGE -> "资源下标越界"
        NOT_AN_IMAGE -> "该资源不是图片"
        else -> "未知错误（code=" + code + "）"
    }

    /** 原生 flavor 枚举 → MobiDocument.flavor 的字符串；契约里只有 mobi6 / kf8 / hybrid 三种。 */
    fun flavorName(code: Int): String = when (code) {
        FLAVOR_MOBI6 -> "mobi6"
        FLAVOR_KF8 -> "kf8"
        FLAVOR_HYBRID -> "hybrid"
        else -> "unknown"
    }

    /** 原生 Flavor 枚举值，与 pbmobi::Flavor 对齐。 */
    private const val FLAVOR_MOBI6 = 0
    private const val FLAVOR_KF8 = 1
    private const val FLAVOR_HYBRID = 2
}
