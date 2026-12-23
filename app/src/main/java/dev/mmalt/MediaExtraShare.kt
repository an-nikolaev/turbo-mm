package dev.mmalt

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalSharedContent = staticCompositionLocalOf<SharedContentInbox?> { null }

internal class SharedContent(val text: String, val files: List<Uri>)

// A fresh instance per intent invalidates a previous confirmation, even when the data is identical.
// Do not put the payload, temporary URI grants or destination into savedInstanceState.
internal class SharedContentInbox : ViewModel() {
    var account by mutableStateOf<String?>(null)
        private set
    var pending by mutableStateOf<SharedContent?>(null)
        private set

    fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        account = null
        pending = parseSharedContent(intent)
    }

    fun select(key: String) { if (pending != null) account = key }

    fun clearPending() {
        pending = null
        account = null
    }
}

private val providerAuthority = Regex("(?:([0-9]{1,10})@)?([a-zA-Z0-9_.-]+)")

internal fun Uri.externalDocument(): Boolean {
    if (scheme != ContentResolver.SCHEME_CONTENT) return false
    // Android may prefix the authority with a numeric profile ID. Keep the original URI for
    // permission checks and IO, but reject our providers regardless of the source profile.
    val match = providerAuthority.matchEntire(encodedAuthority ?: return false) ?: return false
    val (profile, provider) = match.destructured
    if (profile.isNotEmpty() && profile.toIntOrNull() == null) return false
    return !provider.equals("${BuildConfig.APPLICATION_ID}.attachments", true) &&
        !provider.equals("dev.mmalt.attachments", true) && !provider.equals("dev.mmalt.debug.attachments", true) &&
        !provider.equals("dev.mmalt.turbo.attachments", true)
}

@Suppress("DEPRECATION")
internal fun parseSharedContent(intent: Intent): SharedContent? {
    try {
        val many = intent.action == Intent.ACTION_SEND_MULTIPLE
        if (!many && intent.action != Intent.ACTION_SEND) return null
        val clip = intent.clipData
        if (clip != null && clip.itemCount > MAX_ATTACHMENTS) return null
        val granted = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        val files = when {
            !intent.hasExtra(Intent.EXTRA_STREAM) -> granted
            many -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: return null
            else -> listOf(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return null)
        }
        if (files.size > (if (many) MAX_ATTACHMENTS else 1)) return null
        // EXTRA_STREAM alone is not proof that the caller granted access to that URI.
        if (files.isNotEmpty() && (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0 ||
                files.any { !it.externalDocument() || it !in granted && it != intent.data })) return null
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        if (text.length > 65_536 || text.isBlank() && files.isEmpty()) return null
        return SharedContent(text, files.distinct())
    } catch (_: RuntimeException) {
        // Malformed or improperly typed extras from another application.
        return null
    }
}

internal fun Context.canReadSharedFile(uri: Uri): Boolean = try {
    uri.externalDocument() &&
        checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
} catch (_: RuntimeException) {
    false
}

private fun ChatChannel.recipient(directory: Directory, ui: UiStrings) =
    peerId?.let { directory.names[it] } ?: displayTitle(ui)

@Composable
internal fun SharedContentDialog(
    directory: Directory, resolve: (suspend (String) -> ChatChannel?)? = null, onOpen: (ChatChannel) -> Unit,
) {
    val inbox = LocalSharedContent.current ?: return
    val content = inbox.pending ?: return
    val composer = LocalComposer.current ?: return
    val attachments = LocalAttachments.current ?: return
    key(inbox, content, directory.selfId) {
        val ui = LocalStrings.current
        val context = LocalContext.current
        val people = LocalPeople.current
        val created = remember { mutableMapOf<String, String>() }
        var query by remember { mutableStateOf("") }
        var openError by remember(query) { mutableStateOf(false) }
        var channelId by remember { mutableStateOf<String?>(null) }
        val channel = directory.channels.firstOrNull { it.id == channelId }
        val target = channel?.let { MessageTarget(it.id) }
        val state = remember(composer, target) { target?.let(composer::open) }
        val draft = state?.collectAsStateWithLifecycle()?.value
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        fun choose(row: ForwardRecipient) {
            if (busy) return
            failed = false
            openError = false
            if (row.channel != null) {
                channelId = row.channel
                return
            }
            val peer = row.peer ?: return
            busy = true
            scope.launch {
                val id = created[peer] ?: people?.conversation(listOf(peer))?.also { created[peer] = it }
                val destination = id?.let { resolve?.invoke(it) }
                if (inbox.pending !== content) return@launch
                if (destination != null && destination.id == id && destination.forwardPeer(directory.selfId) == peer) {
                    channelId = destination.id
                } else openError = true
                busy = false
            }
        }
        val title = ui.mediaLabel("Share to a chat", "Поделиться в чате")
        val review = ui.mediaLabel("Add to draft", "Добавить в черновик")
        fun MessageDraft.commandConflict() = text.isSlashCommand() || text.isEmpty() && content.text.isSlashCommand()
        val unavailable = draft == null || draft.locked || draft.pendingId != null || draft.storageError || draft.commandConflict()
        AlertDialog(
            onDismissRequest = { if (!busy) inbox.clearPending() },
            title = { Text(if (channel == null) title else review) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (content.text.isNotBlank()) Text(content.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (content.files.isNotEmpty()) Text("${ui.attachments} · ${content.files.size}")
                    if (channel == null) {
                        OutlinedTextField(query, { query = it.take(128) }, singleLine = true, enabled = !busy,
                            placeholder = { Text(ui.peopleText("Find people or chats", "Поиск людей и чатов")) },
                            modifier = Modifier.fillMaxWidth().testTag("share-query"))
                        val (results, searching, offline) = recipientMatches(directory, query.trim(), resolve != null)
                        if (busy || searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (openError || offline) Text(
                            if (openError) ui.peopleText("Could not open chat. Try again.", "Не удалось открыть чат. Повторите попытку.")
                            else ui.peopleText("People search unavailable", "Поиск людей недоступен"),
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        if (results.isEmpty() && !searching && !offline)
                            Text(if (directory.fetchedAt == 0L) ui.loading else ui.noResults)
                        key(query) {
                            LazyColumn(Modifier.heightIn(max = 300.dp)) {
                                items(results, key = { it.key }) { row ->
                                    Column(Modifier.fillMaxWidth().testTag("share-to-${row.channel ?: row.key}")
                                        .clickable(enabled = !busy) { choose(row) }.padding(vertical = 10.dp)) {
                                        Text(row.title, style = MaterialTheme.typography.titleSmall)
                                        Text(row.detail, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    } else {
                        Text(listOf(channel.recipient(directory, ui), channel.teamName).filter { it.isNotBlank() }
                            .joinToString(" · "), style = MaterialTheme.typography.titleMedium)
                        Text(ui.mediaLabel("This adds to the current draft. Review it before sending.",
                            "Содержимое дополнит текущий черновик. Перед отправкой его можно проверить."))
                        if (content.files.isNotEmpty()) Text(ui.mediaLabel(
                            "Adding files uploads them to Mattermost.", "При добавлении файлы загрузятся в Mattermost."))
                        if (draft?.loading == true || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else if (draft?.commandConflict() == true) Text(ui.mediaLabel(
                            "Cannot combine shared content with a slash command. Edit the draft or choose another chat.",
                            "Нельзя объединить содержимое с командой. Измените черновик или выберите другой чат."),
                            color = MaterialTheme.colorScheme.error)
                        else if (unavailable || failed) Text(ui.mediaLabel(
                            "Could not add to the draft. Check the draft, file access and number of files.",
                            "Не удалось дополнить черновик. Проверьте его состояние, доступ к файлам и их количество."),
                            color = MaterialTheme.colorScheme.error)
                        TextButton(enabled = !busy, onClick = { channelId = null }) {
                            Text(ui.mediaLabel("Change chat", "Сменить чат"))
                        }
                    }
                }
            },
            confirmButton = {
                if (channel != null && target != null && state != null) TextButton(
                    enabled = !busy && !unavailable, modifier = Modifier.testTag("share-confirm"),
                    onClick = {
                        busy = true
                        scope.launch {
                            val granted = withContext(Dispatchers.IO) { content.files.all(context::canReadSharedFile) }
                            if (inbox.pending !== content) return@launch
                            val current = state.value
                            if (!granted || current.locked || current.pendingId != null || current.storageError || current.commandConflict() ||
                                content.files.isNotEmpty() && !attachments.add(target, content.files, composer)) {
                                failed = true
                                busy = false
                                return@launch
                            }
                            if (content.text.isNotBlank()) {
                                val prefix = if (current.text.isEmpty()) "" else current.text + "\n"
                                composer.edit(target, prefix + content.text)
                                composer.flush(target)
                            }
                            inbox.clearPending()
                            onOpen(channel)
                        }
                    }) { Text(review) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = inbox::clearPending) { Text(ui.cancel) }
            },
        )
    }
}
