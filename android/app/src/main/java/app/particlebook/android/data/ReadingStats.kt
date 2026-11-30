package app.particlebook.android.data

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** 统计页的一根柱子：某个自然日的阅读时长与翻页数。 */
data class ReadingDay(
    /** 自 1970-01-01 起的自然日序号（[LocalDate.toEpochDay]）；与时区无关，UI 用它反查星期。 */
    val epochDay: Long,
    val millis: Long,
    val pages: Int,
)

/** 统计页「常读的书」的一行：统计窗口内某本书的时长、翻页与占比。 */
data class ReadingBookStat(
    /** books 表主键。 */
    val bookId: Long,
    /** 展示名：优先用调用方给的书名；查不到（书已删、换了库、标题为空）时是「未知书籍 #id」。 */
    val title: String,
    /** 统计窗口内的阅读时长：按天切分后只累加落在窗口内的份额。 */
    val millis: Long,
    /** 统计窗口内的正向翻页数；翻页按会话开始日归属，只有开始日落在窗口内才计入（与柱状图同口径）。 */
    val pages: Int,
    /** [millis] 占窗口总时长的比例，0.0..1.0；窗口总时长为 0（或窗口为空）时恒为 0.0，不会出现 NaN。 */
    val share: Double,
)

/** 阅读统计快照；完全由 [ReadingStatsCalculator] 从会话行聚合，不落库。 */
data class ReadingStats(
    /** 全部历史会话的时长之和。 */
    val totalMillis: Long,
    /** 今天（按调用方 zone 的自然日）的时长。 */
    val todayMillis: Long,
    /** 最近 dayCount 天，旧 → 新；没有阅读的日期补 0。 */
    val days: List<ReadingDay>,
    /** 从今天往前连续有阅读的天数；今天还没读但昨天读过时从昨天起算。 */
    val streakDays: Int,
    /** 出现过会话的不同书籍数。 */
    val booksRead: Int,
    /** 会话里正向页码变化之和（回翻不计负数）。 */
    val pagesTurned: Int,
    /**
     * 常读的书：窗口内时长降序、同长按 bookId 升序，最多 topBookLimit 条。
     *
     * 带默认值是为了让「只要汇总、不要排行」的既有构造调用（含测试夹具）不用改。
     */
    val topBooks: List<ReadingBookStat> = emptyList(),
)

/**
 * 设置页与统计页共用的阅读目标值（分钟）。
 *
 * 默认值与 [app.particlebook.android.settings.SettingsSchema] 的两个 int 键保持一致：
 * 30 分钟/天、180 分钟/最近 7 天。0 表示该项关闭，不渲染对应进度行。
 *
 * [fromStored] 只做「缺设置时回默认值」和负数归零，不做上限夹取；上限由设置 schema 的
 * 0..1440 / 0..10080 负责——统计页读到的已经是规范化后的值。
 */
data class ReadingGoals(
    val dailyGoalMinutes: Int = DEFAULT_DAILY_GOAL_MINUTES,
    val weeklyGoalMinutes: Int = DEFAULT_WEEKLY_GOAL_MINUTES,
) {
    companion object {
        const val DEFAULT_DAILY_GOAL_MINUTES: Int = 30
        const val DEFAULT_WEEKLY_GOAL_MINUTES: Int = 180

        /** 设置页的预设档；0 单独渲染成「关闭」。 */
        val PRESET_MINUTES: List<Int> = listOf(0, 15, 30, 60, 120)

        /**
         * 从持久化层读到的两个值构造目标。
         *
         * null = 键缺失（首次运行、旧备份），回落 schema 默认值；负数 = 脏数据，按 0 处理。
         * 之所以在这里也兜一次，是因为统计页读设置失败时不能把整页打成 Failed——目标卡只是
         * 页面的一块附加信息，缺它时应该退回默认目标而不是让统计消失。
         */
        fun fromStored(dailyGoalMinutes: Int?, weeklyGoalMinutes: Int?): ReadingGoals =
            ReadingGoals(
                dailyGoalMinutes = (dailyGoalMinutes ?: DEFAULT_DAILY_GOAL_MINUTES).coerceAtLeast(0),
                weeklyGoalMinutes = (weeklyGoalMinutes ?: DEFAULT_WEEKLY_GOAL_MINUTES).coerceAtLeast(0),
            )
    }
}

/** 单个目标的明确状态；UI 只按状态渲染，不再自己判断「0 算不算达标」。 */
enum class GoalProgressState {
    /** 目标为 0：卡片不渲染这一行，也不显示 0%。 */
    Disabled,

    /** 目标开启，但统计窗口为空（例如周窗口没有 7 天数据）：不能把「没数据」读成「0 分钟」。 */
    Unavailable,

    /** 目标开启，窗口可用，但读数为 0。 */
    NotStarted,

    /** 0 < 读数 < 目标。 */
    InProgress,

    /** 读数恰好等于目标。 */
    Achieved,

    /** 读数超过目标；[GoalProgress.fraction] 封顶 1，但 [GoalProgress.readMinutes] 保留实际值。 */
    Exceeded,
}

/**
 * 一个目标的纯计算结果。
 *
 * - [fraction] 只给进度条用，范围 0f..1f，超额封顶 1f；
 * - [percent] 给文案用，四舍五入后同样封顶 100；实际分钟数看 [readMinutes]，不因封顶被改写；
 * - [readMinutes] 向下取整到分钟，与界面「12/30 分钟」的分子同一口径；
 * - [windowAvailable] = false 时 [state] 是 [GoalProgressState.Unavailable]，避免把缺窗口误读成 0。
 */
data class GoalProgress(
    val goalMinutes: Int,
    val readMinutes: Long,
    val fraction: Float,
    val percent: Int,
    val state: GoalProgressState,
    val windowAvailable: Boolean = true,
) {
    val enabled: Boolean get() = goalMinutes > 0

    /** 窗口是否可用于展示进度；目标关闭时行本身不渲染，这里仍返回 true。 */
    val available: Boolean get() = windowAvailable && state != GoalProgressState.Unavailable

    companion object {
        const val MILLIS_PER_MINUTE: Long = 60_000L

        /** 周目标只看调用方窗口的最后 7 个自然日（旧 → 新）；超出部分不累加。 */
        private const val WEEK_DAY_COUNT: Int = 7

        /** 单个时长（今天）的目标进度。 */
        fun forMillis(goalMinutes: Int, readMillis: Long): GoalProgress {
            val goal = goalMinutes.coerceAtLeast(0)
            val read = readMillis.coerceAtLeast(0L) / MILLIS_PER_MINUTE
            if (goal == 0) {
                return GoalProgress(
                    goalMinutes = 0,
                    readMinutes = read,
                    fraction = 0f,
                    percent = 0,
                    state = GoalProgressState.Disabled,
                )
            }
            val ratio = read.toDouble() / goal.toDouble()
            val state = when {
                read == 0L -> GoalProgressState.NotStarted
                read < goal.toLong() -> GoalProgressState.InProgress
                read == goal.toLong() -> GoalProgressState.Achieved
                else -> GoalProgressState.Exceeded
            }
            return GoalProgress(
                goalMinutes = goal,
                readMinutes = read,
                fraction = ratio.coerceIn(0.0, 1.0).toFloat(),
                percent = (ratio * 100.0).roundToInt().coerceIn(0, 100),
                state = state,
            )
        }

        /** 最近 7 天窗口的目标进度；空窗口返回 [GoalProgressState.Unavailable]。 */
        fun forDays(goalMinutes: Int, days: List<ReadingDay>): GoalProgress {
            val goal = goalMinutes.coerceAtLeast(0)
            val window = if (days.size > WEEK_DAY_COUNT) days.takeLast(WEEK_DAY_COUNT) else days
            val totalMillis = window.fold(0L) { sum, day -> sum + day.millis.coerceAtLeast(0L) }
            if (goal == 0) return forMillis(0, totalMillis)
            if (window.isEmpty()) {
                return GoalProgress(
                    goalMinutes = goal,
                    readMinutes = 0L,
                    fraction = 0f,
                    percent = 0,
                    state = GoalProgressState.Unavailable,
                    windowAvailable = false,
                )
            }
            return forMillis(goal, totalMillis)
        }
    }
}

/**
 * 统计页目标卡的两个行：今日与最近 7 天。
 *
 * [visible] 只在至少一个目标开启时为 true；某个目标为 0 时只有那一行隐藏，
 * 另一个目标仍然可见——「0 关闭」是逐项开关，不是整卡开关。
 */
data class ReadingGoalProgress(
    val today: GoalProgress,
    val week: GoalProgress,
) {
    val visible: Boolean get() = today.enabled || week.enabled

    companion object {
        fun from(stats: ReadingStats, goals: ReadingGoals): ReadingGoalProgress =
            ReadingGoalProgress(
                today = GoalProgress.forMillis(goals.dailyGoalMinutes, stats.todayMillis),
                week = GoalProgress.forDays(goals.weeklyGoalMinutes, stats.days),
            )
    }
}

/**
 * 纯聚合：不碰 Android、不碰数据库，输入 [ReadingSessionRow] 列表即可，JVM 单测直接调用。
 *
 * 口径（统计页 UI 依赖这些约定）：
 * - 自然日按调用方传入的 [ZoneId] 切分，不用系统默认时区，避免设备改时区把历史数据切乱；
 * - 跨午夜的会话按墙钟重叠比例分到两天，余数归到最后一天，保证每日之和恒等于该行的 durationMs；
 * - 页码变化记在会话开始那天——会话行没有逐页时间点，无法更细地还原；
 * - 负的 durationMs / pagesDelta 视为脏数据按 0 计，统计不出现负值；
 * - [ReadingStats.totalMillis] / [ReadingStats.booksRead] / [ReadingStats.pagesTurned]
 *   覆盖全部历史，不受 dayCount 窗口限制。
 * - 窗口只有一个来源：[windowRange]。柱状图的桶、「常读的书」的时长与翻页、以及占比的分母
 *   全部由它推导；切分只做一次、份额同时写进「按日」与「按书按日」两个桶，
 *   因此各书窗口时长之和恒等于柱状图各日之和。
 */
object ReadingStatsCalculator {

    fun compute(
        sessions: List<ReadingSessionRow>,
        now: Long,
        zone: ZoneId,
        dayCount: Int = 7,
        bookTitles: Map<Long, String> = emptyMap(),
        topBookLimit: Int = 5,
    ): ReadingStats {
        val today = epochDay(now, zone)
        val window = windowRange(today, dayCount)
        val millisByDay = HashMap<Long, Long>()
        val pagesByDay = HashMap<Long, Int>()
        // bookId → (自然日 → 时长)：与 millisByDay 吃同一份切分，只是多带一层书的维度。
        val millisByBookAndDay = HashMap<Long, HashMap<Long, Long>>()
        val pagesByBook = HashMap<Long, Int>()
        val books = HashSet<Long>()
        var totalMillis = 0L
        var pagesTurned = 0

        sessions.forEach { session ->
            books += session.bookId
            val duration = session.durationMs.coerceAtLeast(0L)
            totalMillis += duration
            val pages = session.pagesDelta.coerceAtLeast(0)
            pagesTurned += pages
            if (duration > 0L) {
                val byBook = millisByBookAndDay.getOrPut(session.bookId) { HashMap() }
                splitAcrossDays(session, duration, zone, millisByDay, byBook)
            }
            if (pages > 0) {
                val day = epochDay(session.startedAt, zone)
                pagesByDay[day] = (pagesByDay[day] ?: 0) + pages
                if (day in window) pagesByBook[session.bookId] = (pagesByBook[session.bookId] ?: 0) + pages
            }
        }

        // 空窗口（dayCount 非正数）时 map 出来就是空表：补桶规则与「常读的书」共用 window，不写两遍。
        val days = window.map { day ->
            ReadingDay(epochDay = day, millis = millisByDay[day] ?: 0L, pages = pagesByDay[day] ?: 0)
        }
        val windowMillis = days.sumOf { it.millis }

        return ReadingStats(
            totalMillis = totalMillis,
            todayMillis = millisByDay[today] ?: 0L,
            days = days,
            streakDays = streakDays(today, millisByDay),
            booksRead = books.size,
            pagesTurned = pagesTurned,
            topBooks = buildTopBooks(
                window = window,
                windowMillis = windowMillis,
                millisByBookAndDay = millisByBookAndDay,
                pagesByBook = pagesByBook,
                bookTitles = bookTitles,
                limit = topBookLimit,
            ),
        )
    }

    /**
     * 今天有阅读就从今天数；今天还没有阅读允许从昨天起算一次，
     * 再往前遇到空白天立刻停——不把「歇了一天」当连续。
     */
    private fun streakDays(today: Long, millisByDay: Map<Long, Long>): Int {
        var day = today
        if ((millisByDay[day] ?: 0L) <= 0L) day -= 1
        var count = 0
        while ((millisByDay[day] ?: 0L) > 0L) {
            count += 1
            day -= 1
        }
        return count
    }

    /**
     * 「常读的书」排行。
     *
     * 排序：时长降序，时长相同按 bookId 升序——书名可能缺省或重名，bookId 稳定，
     * 同一份数据两次渲染顺序不变（列表顺序就是名次，UI 不再另加序号）。
     * 窗口内既没时长也没翻页的书不进榜：它在窗口里不可见，占位只会挤掉真正读过的书。
     * [limit] 非正数直接给空表，而不是「不限」——调用方写错数值时宁可少一块 UI，也不要一屏全量。
     */
    private fun buildTopBooks(
        window: LongRange,
        windowMillis: Long,
        millisByBookAndDay: Map<Long, Map<Long, Long>>,
        pagesByBook: Map<Long, Int>,
        bookTitles: Map<Long, String>,
        limit: Int,
    ): List<ReadingBookStat> {
        if (limit <= 0 || window.isEmpty()) return emptyList()
        // LinkedHashSet：先写有时长贡献的书，再补只有翻页贡献的书；排序前顺序无所谓，只为去重不漏。
        val bookIds = LinkedHashSet<Long>()
        bookIds += millisByBookAndDay.keys
        bookIds += pagesByBook.keys
        val rows = bookIds.mapNotNull { bookId ->
            val byDay = millisByBookAndDay[bookId]
            var windowedMillis = 0L
            if (byDay != null) {
                for (day in window) windowedMillis += byDay[day] ?: 0L
            }
            val pages = pagesByBook[bookId] ?: 0
            if (windowedMillis <= 0L && pages <= 0) return@mapNotNull null
            ReadingBookStat(
                bookId = bookId,
                title = bookTitle(bookId, bookTitles),
                millis = windowedMillis,
                pages = pages,
                // 分母是窗口总时长；窗口内没有任何时长时 share 只能是 0.0，不做 0/0。
                share = if (windowMillis <= 0L) 0.0 else windowedMillis.toDouble() / windowMillis.toDouble(),
            )
        }
        return rows
            .sortedWith(compareByDescending<ReadingBookStat> { it.millis }.thenBy { it.bookId })
            .take(limit)
    }

    /** 书名缺省：书被删掉、换库或标题为空时给可辨认的占位，UI 不会出现空白行头。 */
    private fun bookTitle(bookId: Long, bookTitles: Map<Long, String>): String =
        bookTitles[bookId]?.trim()?.takeIf { it.isNotEmpty() } ?: (FALLBACK_TITLE_PREFIX + bookId)

    /**
     * 把一段会话按时区自然日切开。
     *
     * 区间按半开 [start, end) 处理：正好结束在午夜的会话全部算前一天。
     * 每日份额按墙钟重叠比例向下取整，残差统一给最后一天，因此 sum(days) == duration 恒成立。
     *
     * 同一份份额按 [out] 逐个写入：调用方既要知道「每天读了多少」（柱状图），也要知道
     * 「某本书每天读了多少」（常读的书）。两处共用这一次切分，窗口口径因此不会分叉。
     */
    private fun splitAcrossDays(
        session: ReadingSessionRow,
        duration: Long,
        zone: ZoneId,
        vararg out: MutableMap<Long, Long>,
    ) {
        val start = minOf(session.startedAt, session.endedAt)
        val end = maxOf(session.startedAt, session.endedAt)
        val span = end - start
        if (span <= 0L) {
            addToAll(out, epochDay(start, zone), duration)
            return
        }
        val lastDay = epochDay(end - 1, zone)
        var day = epochDay(start, zone)
        var remaining = duration
        while (day <= lastDay) {
            val dayStart = dayStart(day, zone)
            val dayEnd = dayStart(day + 1, zone)
            val overlap = (minOf(dayEnd, end) - maxOf(dayStart, start)).coerceAtLeast(0L)
            val share = if (day == lastDay) {
                remaining
            } else {
                proportional(duration, overlap, span).coerceAtMost(remaining)
            }
            if (share > 0L) addToAll(out, day, share)
            remaining -= share
            day += 1
        }
        // 防御：理论上前面的取整不会多分，若有残差补到最后一天，保证总时长不丢。
        if (remaining > 0L) addToAll(out, lastDay, remaining)
    }

    /** 先除后乘，避免 duration * overlap 在超长会话上溢出 Long。 */
    private fun proportional(duration: Long, overlap: Long, span: Long): Long =
        (duration / span) * overlap + (duration % span) * overlap / span

    /** 一份份额写进所有桶（按日总计 + 按书按日）；顺序与数值都不影响结果。 */
    private fun addToAll(out: Array<out MutableMap<Long, Long>>, day: Long, millis: Long) {
        out.forEach { add(it, day, millis) }
    }

    private fun add(out: MutableMap<Long, Long>, day: Long, millis: Long) {
        out[day] = (out[day] ?: 0L) + millis
    }

    private fun epochDay(millis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay()

    /**
     * 统计窗口：最近 [dayCount] 个自然日（含今天，旧 → 新）。
     *
     * dayCount 非正数时给空区间（[EMPTY_WINDOW]）：柱状图不给桶、「常读的书」不给行，
     * 但汇总数字照旧——与改动前的行为一致。
     */
    private fun windowRange(today: Long, dayCount: Int): LongRange =
        if (dayCount <= 0) EMPTY_WINDOW else (today - dayCount + 1)..today

    /** 空窗口：1..0 的 first 大于 last，迭代为空、in 恒 false。 */
    private val EMPTY_WINDOW: LongRange = 1L..0L

    /** 该自然日在该时区的第一毫秒；夏令时切换日由 [ZoneId] 自己纠正。 */
    private fun dayStart(day: Long, zone: ZoneId): Long =
        LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()

    /** 书名缺省前缀；拼上 bookId 后是「未知书籍 #7」这种可辨认占位。 */
    private const val FALLBACK_TITLE_PREFIX = "未知书籍 #"
}
