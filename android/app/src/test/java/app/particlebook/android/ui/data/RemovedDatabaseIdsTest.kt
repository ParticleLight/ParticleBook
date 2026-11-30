package app.particlebook.android.ui.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * r3 D1-D3：删除书架条目后，SQLite 行清理的**身份选择**语义。
 *
 * 真正的删除在 LibraryStore.purgeRemovedBookRows 里做（需要仓库/DB），这里只锁：
 * 只删「本次 removed 的 stableKey 精确解析到」的 db id，且同一行仍被存活书引用时必须保留。
 * 不能用 source.contains 之类静态断言代替这条语义。
 */
class RemovedDatabaseIdsTest {

    @Test
    fun deletesOnlyRowsResolvedFromRemovedIds() {
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L, 12L),
            remainingIds = listOf(21L, 22L),
            uiToDatabaseId = mapOf(11L to 101L, 12L to 102L, 21L to 201L, 22L to 202L),
        )
        assertEquals(setOf(101L, 102L), targets)
    }

    @Test
    fun protectsRowStillReferencedBySurvivingAlias() {
        // 两个 UI 条目共享同一个 stable_key（别名/双条）：删掉其中一个不能把仍在书架的那行的
        // 进度/标注/会话级联掉。
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L),
            remainingIds = listOf(21L),
            uiToDatabaseId = mapOf(11L to 101L, 21L to 101L),
        )
        assertEquals(emptySet<Long>(), targets)
    }

    @Test
    fun keepsRowsOfOtherSurvivingBooks() {
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L),
            remainingIds = listOf(21L, 22L),
            uiToDatabaseId = mapOf(11L to 101L, 21L to 201L, 22L to 202L),
        )
        assertEquals(setOf(101L), targets)
    }

    @Test
    fun unresolvableRemovedDeletesNothing() {
        // resolveBookIds 只做精确 stable_key 匹配：DB 里没有该键（或身份未 pin）时映射缺失，
        // 这时宁可残留也不能按 path/legacyId/hash 猜。
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L, 12L),
            remainingIds = listOf(21L),
            uiToDatabaseId = mapOf(21L to 201L),
        )
        assertEquals(emptySet<Long>(), targets)
    }

    @Test
    fun emptyRemovedYieldsEmptyEvenWithMappings() {
        val targets = selectRemovedDatabaseIds(
            removedIds = emptyList(),
            remainingIds = listOf(21L),
            uiToDatabaseId = mapOf(21L to 201L),
        )
        assertEquals(emptySet<Long>(), targets)
    }

    @Test
    fun twoRemovedUiIdsSharingOneRowYieldThatRowOnce() {
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L, 12L),
            remainingIds = emptyList(),
            uiToDatabaseId = mapOf(11L to 101L, 12L to 101L),
        )
        assertEquals(setOf(101L), targets)
    }

    @Test
    fun survivingIdWithoutResolvedRowProtectsNothing() {
        // 存活 UI id 在 DB 里没有对应行时，它不能“保护”任何 db id；否则删除会被无端跳过。
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L),
            remainingIds = listOf(21L),
            uiToDatabaseId = mapOf(11L to 101L),
        )
        assertEquals(setOf(101L), targets)
    }

    @Test
    fun reclaimPurgeKeepsRowWhenSurvivingAliasStillUsesIt() {
        // reclaimAdoptedDuringRemoval 路径：主删除的原书（11）与竞态窗口里被静默回收的新 adopt
        // 条目（12）同 stableKey，而书架里还有同键别名（21）→ 三者解析到同一行时必须保留。
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L, 12L),
            remainingIds = listOf(21L),
            uiToDatabaseId = mapOf(11L to 101L, 12L to 101L, 21L to 101L),
        )
        assertEquals(emptySet<Long>(), targets)
    }

    @Test
    fun unrelatedMappingsAreNeverDeleted() {
        val targets = selectRemovedDatabaseIds(
            removedIds = listOf(11L),
            remainingIds = emptyList(),
            uiToDatabaseId = mapOf(11L to 101L, 99L to 909L),
        )
        assertEquals(setOf(101L), targets)
    }
}
