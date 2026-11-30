package app.particlebook.android.data.backup

import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 启动期恢复状态机：把 stage 换入 live，失败回滚。
 *
 * 调用点只有一个：[app.particlebook.android.data.LibraryDatabaseProvider] 在创建
 * [app.particlebook.android.data.LibraryDatabase] **之前**调用 [applyPendingIfAny]。
 * 那时 SQLite 还没有打开任何连接，rename 文件是安全的；一旦库被打开，本进程内绝不覆盖它。
 *
 * 幂等性：每一步都可以被进程杀死后重跑。判断依据是三个目录里的文件现状 + 标记方向，
 * 而不是某个"进度指针"——任何额外的进度文件本身都会成为新的故障点。
 *
 * 绝不抛异常：启动路径上任何异常都会让用户开不了书架。失败只体现在返回的
 * [LibraryRestoreOutcome] 与磁盘上"保留 marker 以便下次继续"这两件事上。
 */
internal class RestoreCoordinator(
    private val layout: LibraryBackupLayout,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val monitor = Any()

    fun hasPendingRestore(): Boolean = layout.pendingMarker.isFile

    /** 设置页展示用；标记损坏时返回 null（详情看 [lastOutcome]）。 */
    fun pendingRestore(): LibraryPendingRestore? = synchronized(monitor) {
        try {
            PendingRestoreStore.read(layout)?.toPending()
        } catch (error: LibraryBackupException) {
            null
        }
    }

    fun pendingDirection(): RestoreDirection? = synchronized(monitor) {
        try {
            PendingRestoreStore.read(layout)?.direction
        } catch (error: LibraryBackupException) {
            null
        }
    }

    fun lastOutcome(): LibraryRestoreOutcome? = synchronized(monitor) {
        PendingRestoreStore.readOutcome(layout)
    }

    /**
     * 用户看过并确认了「上次恢复未完成」的提示：只删 last-restore.json。
     *
     * 不碰 pending 标记、stage、rollback 和 live——提示是展示状态，不是恢复流程的一部分。
     * 返回 false 表示本来就没有结果文件（重复确认/已被清掉）。
     */
    fun acknowledgeOutcome(): Boolean = synchronized(monitor) {
        val file = layout.lastOutcome
        if (!file.exists()) return false
        if (!file.delete()) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法清除上次恢复的结果提示",
            )
        }
        true
    }

    /**
     * 取消"已 stage、还没应用"的恢复。只有在方向是 APPLY 时允许——那时 live 一个字节都没动。
     * ROLLBACK 方向意味着上一轮已经动过 live，必须让下次启动继续回滚，不能取消。
     */
    fun cancelPending(): Boolean = synchronized(monitor) {
        val marker = try {
            PendingRestoreStore.read(layout)
        } catch (error: LibraryBackupException) {
            quarantineCorruptMarker()
            return false
        } ?: return false
        if (marker.direction != RestoreDirection.APPLY) return false
        PendingRestoreStore.clear(layout)
        LibraryBackupLayout.deleteRecursively(layout.stage)
        LibraryBackupLayout.deleteRecursively(layout.stageTemp)
        true
    }

    /** 启动期入口。返回 null 表示"没有待应用的恢复"，不需要任何提示。 */
    fun applyPendingIfAny(): LibraryRestoreOutcome? = synchronized(monitor) {
        val marker = try {
            PendingRestoreStore.read(layout)
        } catch (error: LibraryBackupException) {
            return quarantineCorruptMarker()
        }
        if (marker == null) {
            cleanupOrphans()
            return null
        }
        if (marker.direction == RestoreDirection.ROLLBACK) {
            return resumeRollback(marker)
        }
        return applyStaged(marker)
    }

    private fun applyStaged(marker: PendingRestoreMarker): LibraryRestoreOutcome {
        var failure: Throwable? = null
        try {
            swapIn()
        } catch (error: Throwable) {
            failure = error
        }
        if (failure == null) {
            return completeApply(marker)
        }
        return rollbackAfterFailure(marker, failure)
    }

    /**
     * 逐项：live → rollback，stage → live。可重入（见每个分支的注释）。
     */
    private fun swapIn() {
        LibraryBackupLayout.ensureDirectory(layout.workRoot, "备份工作目录")
        val hasStagedPayload = layout.items.any { layout.stagedFile(it).exists() }
        if (!hasStagedPayload) {
            // 上一轮可能已经把 stage 里的东西全换进 live、只差收尾：live 齐全就当成功。
            val liveComplete = layout.items.all { layout.liveFile(it).exists() }
            if (liveComplete) return
            throw LibraryBackupException(
                LibraryBackupFailure.RESTORE_FAILED,
                "暂存数据缺失，无法完成恢复",
            )
        }
        LibraryBackupLayout.ensureDirectory(layout.rollback, "回滚目录")
        moveSidecarsToRollback()
        layout.items.forEach { item -> swapItem(item) }
    }

    private fun swapItem(item: LibraryDataItem) {
        val live = layout.liveFile(item)
        val staged = layout.stagedFile(item)
        val back = layout.rollbackFile(item)
        if (!staged.exists()) {
            if (!live.exists()) {
                if (item == LibraryDataItem.BOOK_FILES) {
                    // 空书库备份里没有 _pb_files 目录条目：换出一个空目录即可。
                    LibraryBackupLayout.ensureDirectory(live, "书籍目录")
                    return
                }
                throw LibraryBackupException(
                    LibraryBackupFailure.RESTORE_FAILED,
                    "暂存里缺少 " + item.name,
                )
            }
            // live 在、stage 不在：这一项上一轮已经换入过了。
            return
        }
        if (live.exists()) {
            if (back.exists() && !LibraryBackupLayout.deleteRecursively(back)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.RESTORE_FAILED,
                    "无法清理旧的回滚数据：" + item.name,
                )
            }
            LibraryBackupLayout.moveOrCopy(live, back)
        }
        LibraryBackupLayout.moveOrCopy(staged, live)
    }

    private fun moveSidecarsToRollback() {
        SIDECAR_SUFFIXES.forEach { suffix ->
            val live = layout.databaseSidecar(suffix)
            if (!live.exists()) return@forEach
            val back = File(layout.rollback, live.name)
            if (back.exists() && !LibraryBackupLayout.deleteRecursively(back)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.RESTORE_FAILED,
                    "无法清理旧的回滚数据：" + live.name,
                )
            }
            LibraryBackupLayout.moveOrCopy(live, back)
        }
    }

    private fun completeApply(marker: PendingRestoreMarker): LibraryRestoreOutcome {
        val outcome = LibraryRestoreOutcome(
            applied = true,
            at = now(),
            createdAt = marker.createdAt,
            detail = null,
        )
        // 顺序很重要：先写结果（UI 要知道发生了什么），再清标记，最后删暂存与回滚副本。
        // 中途被杀时标记还在 → 下次启动走"已换入"分支重跑一遍收尾，不会二次搬文件。
        runCatching { PendingRestoreStore.writeOutcome(layout, outcome) }
        runCatching { PendingRestoreStore.clear(layout) }
        LibraryBackupLayout.deleteRecursively(layout.stage)
        LibraryBackupLayout.deleteRecursively(layout.rollback)
        return outcome
    }

    private fun rollbackAfterFailure(
        marker: PendingRestoreMarker,
        failure: Throwable,
    ): LibraryRestoreOutcome {
        val reason = describe(failure)
        // 先改方向再动手：回滚中途被杀，下次启动才知道要接着回滚而不是接着换入。
        runCatching {
            PendingRestoreStore.write(layout, marker.copy(direction = RestoreDirection.ROLLBACK))
        }
        val restored = runCatching { restoreFromRollback() }.isSuccess
        if (restored) {
            return finishRollback(
                marker = marker,
                detail = "恢复失败，已回滚到原书库：" + reason,
            )
        }
        val outcome = LibraryRestoreOutcome(
            applied = false,
            at = now(),
            createdAt = marker.createdAt,
            detail = "恢复失败且回滚未完成，重启后会继续回滚：" + reason,
        )
        runCatching { PendingRestoreStore.writeOutcome(layout, outcome) }
        return outcome
    }

    private fun resumeRollback(marker: PendingRestoreMarker): LibraryRestoreOutcome {
        val restored = runCatching { restoreFromRollback() }.isSuccess
        if (restored) {
            return finishRollback(marker = marker, detail = "上次恢复失败，已回滚到原书库")
        }
        val outcome = LibraryRestoreOutcome(
            applied = false,
            at = now(),
            createdAt = marker.createdAt,
            detail = "回滚仍未完成，重启后会继续尝试",
        )
        runCatching { PendingRestoreStore.writeOutcome(layout, outcome) }
        return outcome
    }

    /** 把 rollback 里的东西换回 live；幂等。 */
    private fun restoreFromRollback() {
        layout.items.reversed().forEach { item ->
            val live = layout.liveFile(item)
            val back = layout.rollbackFile(item)
            if (!back.exists()) return@forEach
            if (live.exists() && !LibraryBackupLayout.deleteRecursively(live)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.ROLLBACK_FAILED,
                    "无法清理新数据：" + item.name,
                )
            }
            LibraryBackupLayout.moveOrCopy(back, live)
        }
        SIDECAR_SUFFIXES.forEach { suffix ->
            val back = File(layout.rollback, LibraryBackupFormat.DATABASE_ENTRY + suffix)
            if (!back.exists()) return@forEach
            val live = layout.databaseSidecar(suffix)
            if (live.exists() && !LibraryBackupLayout.deleteRecursively(live)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.ROLLBACK_FAILED,
                    "无法清理新的 " + back.name,
                )
            }
            LibraryBackupLayout.moveOrCopy(back, live)
        }
    }

    private fun finishRollback(marker: PendingRestoreMarker, detail: String): LibraryRestoreOutcome {
        val outcome = LibraryRestoreOutcome(
            applied = false,
            at = now(),
            createdAt = marker.createdAt,
            detail = detail,
        )
        runCatching { PendingRestoreStore.writeOutcome(layout, outcome) }
        runCatching { PendingRestoreStore.clear(layout) }
        LibraryBackupLayout.deleteRecursively(layout.stage)
        LibraryBackupLayout.deleteRecursively(layout.stageTemp)
        LibraryBackupLayout.deleteRecursively(layout.rollback)
        return outcome
    }

    /**
     * 标记损坏：方向已不可知，绝不能猜。
     * 把标记改名隔离、保留 stage/rollback 现场，live 保持原样，给用户一个可解释的错误。
     */
    private fun quarantineCorruptMarker(): LibraryRestoreOutcome {
        val marker = layout.pendingMarker
        val stamp = FILE_STAMP.format(Date(now()))
        val quarantine = File(layout.workRoot, marker.name + ".corrupt-" + stamp)
        try {
            if (marker.exists() && !marker.renameTo(quarantine)) {
                marker.delete()
            }
        } catch (error: IOException) {
            marker.delete()
        }
        val outcome = LibraryRestoreOutcome(
            applied = false,
            at = now(),
            createdAt = 0L,
            detail = "待应用的恢复标记损坏，已保留现场但未改动书库；如需人工恢复请查看 " + quarantine.name,
        )
        runCatching { PendingRestoreStore.writeOutcome(layout, outcome) }
        return outcome
    }

    /** 没有待应用任务时清理上次成功/失败留下的残渣；有隔离的损坏现场时不动 rollback。 */
    private fun cleanupOrphans() {
        LibraryBackupLayout.deleteRecursively(layout.stageTemp)
        LibraryBackupLayout.deleteRecursively(layout.stage)
        val hasQuarantine = layout.workRoot.isDirectory && layout.workRoot.listFiles().orEmpty().any {
            it.name.startsWith(layout.pendingMarker.name + ".corrupt-")
        }
        if (!hasQuarantine) {
            LibraryBackupLayout.deleteRecursively(layout.rollback)
        }
    }

    private fun describe(error: Throwable): String = when (error) {
        is LibraryBackupException -> error.message
        else -> error.javaClass.simpleName + ": " + (error.message ?: "未知错误")
    }

    companion object {
        private val SIDECAR_SUFFIXES = listOf("-wal", "-shm")
        private val FILE_STAMP: SimpleDateFormat
            get() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
    }
}
