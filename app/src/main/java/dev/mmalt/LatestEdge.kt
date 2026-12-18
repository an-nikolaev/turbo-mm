package dev.mmalt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private class ArrivalState {
    var newest: String? = null
    var initialized = false
    var awayFrom: String? = null
    var count by mutableIntStateOf(0)
}

// Read the previous layout after a successful composition, before the lazy list
// anchors its stable keys in the next measure pass. Never cancel a drag or fling.
@Composable
internal fun <T> arrivals(
    list: LazyListState, rows: List<T>, enabled: Boolean = true, lastItem: Int? = null,
    key: (T) -> String,
): Int {
    val atEnd = lastItem != null
    val state = remember(list, enabled, atEnd) { ArrivalState() }
    if (!enabled) return 0
    val newest = (if (atEnd) rows.lastOrNull() else rows.firstOrNull())?.let(key)
    SideEffect {
        val previous = state.newest
        if (state.initialized && newest != previous && newest != null) {
            val layout = list.layoutInfo
            val atEdge = if (atEnd) !list.canScrollForward else !list.canScrollBackward
            if (atEdge && !list.isScrollInProgress && layout.visibleItemsInfo.isNotEmpty()) {
                list.requestScrollToItem(lastItem ?: 0)
                state.count = 0
            } else {
                // Count only rows ahead of the old boundary. Loading history or
                // deleting the newest row must not manufacture arrivals.
                val anchor = if (state.count == 0) previous else state.awayFrom
                val index = if (anchor == null) -1 else rows.indexOfFirst { key(it) == anchor }
                state.awayFrom = anchor
                state.count = when {
                    anchor == null && atEnd -> rows.size
                    index < 0 -> 0
                    atEnd -> rows.lastIndex - index
                    else -> index
                }
            }
        } else if (newest == null) state.count = 0
        state.newest = newest
        state.initialized = true
    }
    if (state.count > 0) LaunchedEffect(state, newest) {
        snapshotFlow {
            !list.isScrollInProgress && (if (atEnd) !list.canScrollForward else !list.canScrollBackward)
        }.first { it }
        state.count = 0
    }
    return state.count
}

@Composable
internal fun <T> LatestFirstList(
    tag: String, list: LazyListState, rows: List<T>, key: (T) -> String,
    unread: ((T) -> Boolean)? = null, content: LazyListScope.() -> Unit,
) {
    val arrived = arrivals(list, rows, key = key)
    val count = if (unread == null || arrived == 0) arrived else rows.asSequence().take(arrived).count(unread)
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().testTag(tag), state = list, content = content)
        if (count > 0) FilledTonalButton(
            onClick = { scope.launch { list.scrollToItem(0) } },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp).testTag("$tag-new"),
        ) { Text(LocalStrings.current.channelText("Новые", "New") + " · $count ↑") }
    }
}

internal fun UiStrings.jumpLabel(count: Int) = if (count == 0) latest else "$latest · +$count"
