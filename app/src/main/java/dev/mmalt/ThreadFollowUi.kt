package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal val LocalThreadReader = staticCompositionLocalOf<ThreadReader?> { null }

@Composable
internal fun ThreadFollowBadge(post: ChatPost) {
    if (post.reply || post.replyCount <= 0) return
    val reader = LocalThreadReader.current
    val status = reader?.follows?.collectAsState()?.value?.get(post.id)
    if (reader != null && status != null && post.following == status.enabled) {
        LaunchedEffect(reader, post, status) { reader.reconcileFollow(post) }
    }
    if (status?.enabled ?: (post.following == true)) {
        Text(LocalStrings.current.following, Modifier.padding(start = 6.dp).testTag("thread-following-${post.id}")
            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
            color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun ThreadFollowAction(post: ChatPost, close: () -> Unit) {
    val reader = LocalThreadReader.current ?: return
    if (!reader.canFollow(post)) return
    val root = post.rootId.ifBlank { post.id }
    val statuses by reader.follows.collectAsState()
    val state by reader.state.collectAsState()
    val status = statuses[root]
    val current = status?.enabled ?: state.root?.takeIf { it.id == root }?.following ?: post.following
    var submitted by remember(root) { mutableStateOf(false) }
    var attempt by remember(root) { mutableIntStateOf(0) }
    var checking by remember(root) { mutableStateOf(false) }
    LaunchedEffect(root, attempt) {
        // A bookmark or an old cache row might lack is_following. Resolve it only on long press.
        if (current == null) {
            checking = true
            reader.checkFollowing(post)
            checking = false
        }
    }
    LaunchedEffect(status, submitted) {
        val latest = reader.follows.value[root]
        if (submitted && latest?.pending != true && latest?.failed != true) close()
    }
    val label = when {
        status?.pending == true -> LocalStrings.current.saving
        current == null && checking -> LocalStrings.current.checkingFollow
        current == null -> LocalStrings.current.checkFollow
        status?.failed == true && submitted -> LocalStrings.current.retryFollow
        current -> LocalStrings.current.unfollow
        else -> LocalStrings.current.follow
    }
    DropdownMenuItem(
        text = { Text(label) }, enabled = status?.pending != true && !checking,
        modifier = Modifier.testTag("thread-follow"),
        onClick = {
            if (current == null) attempt++
            else {
                reader.setFollowing(post, !current)
                submitted = true
            }
        },
    )
}
