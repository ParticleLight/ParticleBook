package app.particlebook.android.data

import app.particlebook.android.ui.dailyGoalOptions
import app.particlebook.android.ui.emptyGoalProgress
import app.particlebook.android.ui.goalMinutesLabel
import app.particlebook.android.ui.goalProgressText
import app.particlebook.android.ui.weeklyGoalOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读目标的纯逻辑单测：不碰 Android、不碰 SharedPreferences。
 *
 * 口径与 UI 一致：
 * - 分钟向下取整；
 * - 进度条 fraction / 百分比封顶 100%，但 readMinutes 保留实际值；
 * - 0 目标返回 Disabled，空周窗口返回 Unavailable，二者都不能被当成 NotStarted。
 */
class ReadingGoalTest {

    private fun stats(todayMinutes: Long, weekMinutes: List<Long>): ReadingStats {
        val days = weekMinutes.mapIndexed { index, minutes ->
            ReadingDay(
                epochDay = 20_000L + index,
                millis = minutes * GoalProgress.MILLIS_PER_MINUTE,
                pages = 0,
            )
        }
        return ReadingStats(
            totalMillis = weekMinutes.sumOf { it } * GoalProgress.MILLIS_PER_MINUTE,
            todayMillis = todayMinutes * GoalProgress.MILLIS_PER_MINUTE,
            days = days,
            streakDays = if (todayMinutes > 0) 1 else 0,
            booksRead = 1,
            pagesTurned = 0,
        )
    }

    @Test
    fun zeroGoalsDisableBothRowsAndHideCard() {
        val progress = ReadingGoalProgress.from(
            stats = stats(todayMinutes = 0, weekMinutes = listOf(0, 0, 0, 0, 0, 0, 0)),
            goals = ReadingGoals(dailyGoalMinutes = 0, weeklyGoalMinutes = 0),
        )

        assertFalse(progress.visible)
        assertEquals(GoalProgressState.Disabled, progress.today.state)
        assertEquals(GoalProgressState.Disabled, progress.week.state)
        assertEquals(0, progress.today.percent)
        assertEquals(0, progress.week.percent)
    }

    @Test
    fun fifteenOfThirtyIsHalfProgress() {
        val progress = GoalProgress.forMillis(
            goalMinutes = 30,
            readMillis = 15 * GoalProgress.MILLIS_PER_MINUTE,
        )

        assertEquals(15L, progress.readMinutes)
        assertEquals(0.5f, progress.fraction, 0.0001f)
        assertEquals(50, progress.percent)
        assertEquals(GoalProgressState.InProgress, progress.state)
        assertTrue(progress.available)
    }

    @Test
    fun twoHundredOfOneEightyCapsBarButKeepsActualMinutes() {
        val progress = GoalProgress.forMillis(
            goalMinutes = 180,
            readMillis = 200 * GoalProgress.MILLIS_PER_MINUTE,
        )

        assertEquals(200L, progress.readMinutes)
        assertEquals(1f, progress.fraction, 0.0001f)
        assertEquals(100, progress.percent)
        assertEquals(GoalProgressState.Exceeded, progress.state)
    }

    @Test
    fun missingSettingsFallBackToSchemaDefaults() {
        val goals = ReadingGoals.fromStored(
            dailyGoalMinutes = null,
            weeklyGoalMinutes = null,
        )

        assertEquals(30, goals.dailyGoalMinutes)
        assertEquals(180, goals.weeklyGoalMinutes)

        val progress = ReadingGoalProgress.from(
            stats = stats(todayMinutes = 12, weekMinutes = listOf(0, 0, 0, 0, 0, 0, 12)),
            goals = goals,
        )
        assertEquals(12L, progress.today.readMinutes)
        assertEquals(40, progress.today.percent)
        assertEquals(12L, progress.week.readMinutes)
        assertEquals(7, progress.week.percent)
        assertTrue(progress.visible)
    }

    @Test
    fun crossDayTodayResetsWhileWeekKeepsHistory() {
        val progress = ReadingGoalProgress.from(
            stats = stats(todayMinutes = 0, weekMinutes = listOf(30, 0, 0, 0, 0, 0, 0)),
            goals = ReadingGoals(dailyGoalMinutes = 30, weeklyGoalMinutes = 30),
        )

        assertEquals(GoalProgressState.NotStarted, progress.today.state)
        assertEquals(0L, progress.today.readMinutes)
        assertEquals(0, progress.today.percent)

        assertEquals(30L, progress.week.readMinutes)
        assertEquals(GoalProgressState.Achieved, progress.week.state)
        assertEquals(100, progress.week.percent)
    }

    @Test
    fun weekWindowUsesOnlyLatestSevenDays() {
        val week = GoalProgress.forDays(
            goalMinutes = 4,
            days = stats(todayMinutes = 0, weekMinutes = listOf(100, 1, 1, 1, 1, 1, 1, 1)).days,
        )

        assertEquals(7L, week.readMinutes)
        assertEquals(GoalProgressState.Exceeded, week.state)
    }

    @Test
    fun emptyWeekWindowIsUnavailableRatherThanZero() {
        val week = GoalProgress.forDays(goalMinutes = 180, days = emptyList())

        assertEquals(GoalProgressState.Unavailable, week.state)
        assertFalse(week.windowAvailable)
        assertFalse(week.available)
        assertEquals(0L, week.readMinutes)
        assertEquals(0, week.percent)

        // 目标为 0 时「关闭」优先于「窗口缺失」，否则 0 目标会被误判成异常态。
        assertEquals(GoalProgressState.Disabled, GoalProgress.forDays(0, emptyList()).state)
    }

    @Test
    fun emptyStateShowsTodayZeroAndWeekUnavailable() {
        val progress = emptyGoalProgress(
            ReadingGoals(dailyGoalMinutes = 30, weeklyGoalMinutes = 180),
        )

        assertTrue(progress.visible)
        assertEquals(GoalProgressState.NotStarted, progress.today.state)
        assertEquals("今日 0/30 分钟", goalProgressText("今日", progress.today))
        assertEquals(GoalProgressState.Unavailable, progress.week.state)
        assertEquals("最近 7 天 暂无数据", goalProgressText("最近 7 天", progress.week))
    }

    @Test
    fun emptyStateHidesCardWhenBothGoalsOff() {
        val progress = emptyGoalProgress(
            ReadingGoals(dailyGoalMinutes = 0, weeklyGoalMinutes = 0),
        )

        assertFalse(progress.visible)
        assertEquals(GoalProgressState.Disabled, progress.today.state)
        assertEquals(GoalProgressState.Disabled, progress.week.state)
    }

    @Test
    fun goalOptionsKeepDailyAndWeeklyPresetsSeparate() {
        val daily = dailyGoalOptions(180)
        assertEquals(listOf(0, 15, 30, 60, 120), daily)
        assertTrue(ReadingGoals().dailyGoalMinutes in daily)
        assertFalse(180 in daily)

        val weekly = weeklyGoalOptions(60)
        assertEquals(listOf(0, 60, 180, 300, 600), weekly)
        assertEquals(180, ReadingGoals().weeklyGoalMinutes)
        assertTrue(ReadingGoals().weeklyGoalMinutes in weekly)
        assertTrue(180 in weekly)
        assertTrue(600 in weekly)

        // 非法/负数回退到同一组固定档位，不把脏值扩进列表。
        assertEquals(daily, dailyGoalOptions(-15))
        assertEquals(weekly, weeklyGoalOptions(-1))
        assertEquals(weekly, weeklyGoalOptions(10_081))
    }

    @Test
    fun goalOptionLabelsHandleZeroAndNegative() {
        assertEquals("关闭", goalMinutesLabel(0))
        assertEquals("关闭", goalMinutesLabel(-5))
        assertEquals("60 分钟", goalMinutesLabel(60))
        assertEquals("180 分钟", goalMinutesLabel(180))
    }
}
