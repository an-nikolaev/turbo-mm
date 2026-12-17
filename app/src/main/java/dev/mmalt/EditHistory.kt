package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class PostRevision(val time: Long, val message: String, val files: List<String>)

// Archived versions have their own IDs and nonzero delete_at. Do not pass them to
// the timeline parser or cache previous versions of a user's text in Room.
internal suspend fun AccountApi.editHistory(post: ChatPost, self: String): List<PostRevision> {
    require(post.edited && !post.webhook && post.selectableMessage() &&
        threadIdPattern.matches(self) && self == post.userId)
    val versions = JSONArray(get("/posts/${post.id}/edit_history"))
    return List(versions.length()) { i ->
        val row = versions.getJSONObject(i)
        require(row.getString("original_id") == post.id && row.getString("channel_id") == post.channelId &&
            row.getString("user_id") == self && row.optString("root_id") == post.rootId)
        val time = row.optLong("edit_at").takeIf { it > 0 } ?: row.getLong("create_at")
        val files = row.optJSONObject("metadata")?.optJSONArray("files")
        val names = if (files == null) emptyList() else (0 until files.length()).mapNotNull {
            (files.optJSONObject(it)?.opt("name") as? String)?.takeIf(String::isNotBlank)
        }
        PostRevision(time, row.getString("message"), names)
    }.sortedByDescending { it.time }
}

@Composable
internal fun EditHistoryDialog(actions: PostActions, post: ChatPost, close: () -> Unit) {
    val ui = LocalStrings.current
    var rows by remember(post.id) { mutableStateOf<List<PostRevision>?>(null) }
    var unavailable by remember(post.id) { mutableStateOf(false) }
    var failed by remember(post.id) { mutableStateOf(false) }
    var attempt by remember(post.id) { mutableIntStateOf(0) }
    val format = remember(ui) { DateTimeFormatter.ofPattern("dd.MM.yyyy · HH:mm", ui.locale) }
    LaunchedEffect(post.id, attempt) {
        failed = false
        try {
            rows = actions.history(post)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChatHttpException && e.status in listOf(403, 404, 405, 501)) unavailable = true
            else failed = true
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text(ui.channelText("История правок", "Edit history")) },
        text = {
            Column(Modifier.testTag("edit-history")) {
                val revisions = rows
                when {
                    unavailable -> Text(ui.channelText("Сервер не предоставил историю правок", "Edit history is unavailable"))
                    failed -> {
                        Text(ui.channelText("Не удалось загрузить историю", "Could not load edit history"))
                        TextButton(onClick = { attempt++ }) { Text(ui.channelText("Повторить", "Retry")) }
                    }
                    revisions == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    revisions.isEmpty() -> Text(ui.channelText("Нет предыдущих версий", "No previous versions"))
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 470.dp)) {
                        items(revisions) { version ->
                            Text(format.format(Instant.ofEpochMilli(version.time).atZone(ZoneId.systemDefault())),
                                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                            SelectionContainer {
                                Text(version.message.ifEmpty { ui.attachment }, Modifier.padding(vertical = 6.dp))
                            }
                            for (name in version.files) Text(name, style = MaterialTheme.typography.bodySmall)
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(ui.close) } })
}
