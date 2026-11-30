package app.particlebook.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import app.particlebook.android.data.ProgressSnapshot
import app.particlebook.android.ui.data.ReadingProgress
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** A card observes its own progress; stable Book arguments must not hide snapshot updates. */
@Composable
internal fun bookProgressState(bookId: Long): State<ProgressSnapshot?> {
    val bookFlow = remember(bookId) {
        ReadingProgress.snapshots.map { it[bookId] }.distinctUntilChanged()
    }
    return bookFlow.collectAsState(initial = ReadingProgress.snapshot(bookId))
}
