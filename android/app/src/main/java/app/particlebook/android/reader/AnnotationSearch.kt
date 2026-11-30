package app.particlebook.android.reader

/**
 * 标注侧栏的内容搜索：按 [ReaderAnnotation.quote] 或 [ReaderAnnotation.note] 的字面子串筛选。
 *
 * 四条约定：
 * - 整条短语：query 只去首尾空白，中间原样保留；不分词、不正则、不做全半角或大小写归一化。
 * - 字段隔离：quote 与 note 各自独立匹配，不拼接、不跨字段 —— 拼接会凑出原文里不存在的短语。
 * - 空查询同实例：trim 后为空时原样返回入参列表本身，不新建空表（那会让整份标注凭空消失）。
 * - 原序与身份：保持入参顺序、重复条目与对象身份，不修改入参；locatorError 非空的坏位置照常保留。
 *
 * 不搜索 id、颜色、标签、locator 与位置副标题；类型交集、计数与导出由宿主按全量 annotations 处理。
 */
internal object AnnotationSearch {
    /** 忽略大小写按 `contains(ignoreCase = true)` 的平台语义。 */
    fun filter(annotations: List<ReaderAnnotation>, query: String): List<ReaderAnnotation> {
        val needle = query.trim()
        if (needle.isEmpty()) return annotations
        return annotations.filter { annotation ->
            annotation.quote.contains(needle, ignoreCase = true) ||
                annotation.note.contains(needle, ignoreCase = true)
        }
    }
}
