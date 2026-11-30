package app.particlebook.android.data.backup

/**
 * 备份/恢复的失败原因码。
 *
 * 测试锁原因码（稳定的机器判据），UI 只显示 [LibraryBackupException.message]（中文、可直接给用户看）。
 * 新增原因时同步补中文文案，不要复用不相干的码。
 */
enum class LibraryBackupFailure {
    /** 文件不是 zip（或 zip 结构损坏到连中央目录都读不出来）。 */
    NOT_ARCHIVE,

    /** zip 结构合法但不符合本格式：条目集合与 manifest 不符、目录条目带数据等。 */
    MALFORMED_ARCHIVE,

    /** 条目名不安全：路径穿越、绝对路径、盘符、反斜杠、不在白名单的顶层文件。 */
    UNSAFE_ENTRY,

    /** 同一条目名出现多次（解压型攻击的常见手法）。 */
    DUPLICATE_ENTRY,

    /** 必需条目缺失（manifest 里声明但 zip 没有，或根本没有 manifest/books/数据库）。 */
    MISSING_ENTRY,

    /** 备份格式版本比当前应用新，拒绝按旧规则解释。 */
    FORMAT_UNSUPPORTED,

    /** manifest.json 自身不合法（字段缺失/类型错误/重复条目/哈希格式错/计数不符）。 */
    MANIFEST_INVALID,

    /** 解压出的字节与 manifest 的 sha256 不符。 */
    HASH_MISMATCH,

    /** 解压出的字节数与 manifest 或 zip 声明不符。 */
    SIZE_MISMATCH,

    /** 超过条目数 / 单条目 / 整包字节上限。 */
    LIMIT_EXCEEDED,

    /** 目标卷剩余空间不够。 */
    NOT_ENOUGH_SPACE,

    /** books.json 不是可解析的书架索引。 */
    LIBRARY_INDEX_INVALID,

    /** 数据库快照的 SQLite 头不合法（或自检未通过）。 */
    DATABASE_INVALID,

    /** 已有待应用的恢复：必须先重启让上一个恢复落地。 */
    PENDING_RESTORE_EXISTS,

    /** 应用 stage 失败，但已成功回滚到原书库。 */
    RESTORE_FAILED,

    /** 回滚也没完成：现场保留，下次启动继续回滚。 */
    ROLLBACK_FAILED,

    /** 导出阶段失败（读源、写 zip、写目标位置）。 */
    EXPORT_FAILED,

    /** 普通文件 IO 失败。 */
    IO_FAILED,
}

/**
 * 备份/恢复对外的唯一异常类型。
 *
 * 约定：能到用户面前的消息都在这里构造（中文、说明后果），调用方不需要也不应该再拼文案；
 * cause 只用于日志/诊断，不展示给用户。
 */
class LibraryBackupException(
    val failure: LibraryBackupFailure,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 把任意异常收敛成 [LibraryBackupException]：已经是本类型就原样保留原因码。 */
internal fun Throwable.asBackupFailure(
    fallback: LibraryBackupFailure,
    prefix: String,
): LibraryBackupException = this as? LibraryBackupException
    ?: LibraryBackupException(fallback, prefix + "：" + failureMessage(this), this)

/** 异常的可读摘要：message 为空时退回类名，绝不返回空串。 */
internal fun failureMessage(error: Throwable): String =
    error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
