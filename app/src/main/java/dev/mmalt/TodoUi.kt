package dev.mmalt

import android.Manifest
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.*

internal val LocalTodos = staticCompositionLocalOf<TodoController?> { null }
internal val LocalTodoTap = staticCompositionLocalOf<MutableState<String?>?> { null }

internal class TodoController(
    initial: List<Todo>,
    private val update: (Todo, Boolean) -> Boolean,
    private val consume: (String) -> Boolean,
    val preview: suspend (String) -> ChatPost? = { null },
) {
    var items by mutableStateOf(initial.associateBy { it.postId })
        private set
    val activeCount get() = items.values.count { !it.done }
    var listVisible by mutableStateOf(false)
    var editing by mutableStateOf<Todo?>(null)

    fun showList() { listVisible = true }
    fun save(item: Todo, delete: Boolean = false) {
        if (!update(item, delete)) return
        items = if (delete) items - item.postId else items + (item.postId to item)
        editing = null
    }

    fun openReminder(key: String) {
        val item = items.values.firstOrNull { it.key == key && !it.done && it.dueAt > 0 } ?: return
        if (consume(key)) {
            showList()
            editing = item
        }
    }
}

@Composable
internal fun rememberTodos(reader: ChatController, self: String): TodoController? {
    if (self.isBlank()) return null
    val open = reader.features?.openTodos ?: return null
    val context = LocalContext.current.applicationContext
    val controller by key(reader, self) {
        produceState<TodoController?>(null) {
            value = withContext(Dispatchers.IO) { runCatching { open(self) }.getOrNull() }
        }
    }
    val scope = rememberCoroutineScope()
    controller?.let { todos ->
        LifecycleResumeEffect(todos) {
            if (todos.items.values.any { !it.done && it.dueAt > 0 }) {
                scope.launch(Dispatchers.IO) { TodoReminders.refresh(context) }
            }
            onPauseOrDispose { }
        }
    }
    return controller
}

@Composable
internal fun TodoMenuItem(post: ChatPost, close: () -> Unit) {
    val todos = LocalTodos.current ?: return
    if (post.deleted || post.caption == PostCaption.Disappearing) return
    val ui = LocalStrings.current
    val item = todos.items[post.id]
    val label = if (item == null) ui.channelText("Добавить в задачи", "Add to to-dos")
        else ui.channelText("Моя задача", "My to-do")
    DropdownMenuItem(text = { Text(label) }, modifier = Modifier.testTag("message-todo"), onClick = {
        close()
        todos.editing = item ?: Todo(post.id, post.channelId, post.createdAt)
    })
}

@Composable
internal fun TodoHost(directory: Directory) {
    val todos = LocalTodos.current ?: return
    val pending = LocalTodoTap.current
    val editors = LocalNoticeEditors.current
    pending?.value?.let { key ->
        LaunchedEffect(todos, key) {
            snapshotFlow { (editors?.intValue ?: 0) == 0 && todos.editing == null }.first { it }
            if (pending.value == key) {
                todos.openReminder(key)
                pending.value = null
            }
        }
    }
    val context = LocalContext.current
    val ui = LocalStrings.current
    val scope = rememberCoroutineScope()
    val disabled = ui.channelText("Уведомления о задачах отключены", "To-do notifications are off")
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) scope.launch(Dispatchers.IO) { TodoReminders.refresh(context.applicationContext) }
        else Toast.makeText(context, disabled, Toast.LENGTH_LONG).show()
    }
    val follow = LocalChatLink.current
    fun original(item: Todo) {
        todos.editing = null
        todos.listVisible = false
        follow(ChatLink.Post(item.postId))
    }
    if (todos.listVisible) AppTheme(active = false) { TodoList(todos, directory, disabled, ::original) }
    todos.editing?.let { item ->
        HoldNoticeWhileEditing()
        AppTheme(active = false) {
            TodoEditor(item, directory, exists = todos.items.containsKey(item.postId),
                dismiss = { todos.editing = null }, delete = { todos.save(item, delete = true) },
                original = { original(item) }, save = { changed ->
                    todos.save(changed)
                    if (changed.dueAt > 0 && !TodoReminders.allowed(context)) {
                        if (TodoReminders.needsPermission(context)) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else Toast.makeText(context, disabled, Toast.LENGTH_LONG).show()
                    }
                })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TodoList(todos: TodoController, directory: Directory, disabled: String, original: (Todo) -> Unit) {
    val ui = LocalStrings.current
    val context = LocalContext.current
    var done by remember { mutableStateOf(false) }
    var blocked by remember { mutableStateOf(false) }
    LifecycleResumeEffect(todos.items) {
        blocked = todos.items.values.any { !it.done && it.dueAt > 0 } && !TodoReminders.allowed(context)
        onPauseOrDispose { }
    }
    val rows = remember(todos.items, done) {
        todos.items.values.filter { it.done == done }
            .sortedWith(compareBy<Todo> { it.dueAt.takeIf { t -> t > 0 } ?: Long.MAX_VALUE }
                .thenByDescending { it.createdAt })
    }
    ModalBottomSheet(onDismissRequest = { todos.listVisible = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(ui.channelText("Задачи", "To-dos"), style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(!done, { done = false }, label = {
                    Text(ui.channelText("Активные", "Active") + " · " + todos.activeCount)
                })
                FilterChip(done, { done = true }, label = {
                    Text(ui.done + " · " + (todos.items.size - todos.activeCount))
                }, modifier = Modifier.testTag("todos-done"))
            }
            if (blocked) TextButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }) { Text(disabled + " ›", color = MaterialTheme.colorScheme.error) }
            if (rows.isEmpty()) Text(if (done) ui.channelText("Нет выполненных задач", "No completed to-dos")
                else ui.channelText("Удерживайте сообщение, чтобы создать задачу.", "Hold a message to create a to-do."),
                Modifier.padding(vertical = 20.dp))
            LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(rows, key = { it.postId }) { item ->
                    val channel = directory.channels.firstOrNull { it.id == item.channelId }
                    val preview by produceState("", item, channel != null, ui) {
                        if (channel != null && item.note.isEmpty()) value = withContext(Dispatchers.IO) {
                            runCatching {
                                todos.cachedPreview(item, ui)
                            }.getOrNull().orEmpty()
                        } else value = ""
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(item.done, { todos.save(item.toggle(System.currentTimeMillis())) },
                            Modifier.testTag("todo-check-${item.postId}"))
                        Column(Modifier.weight(1f).clickable { original(item) }.padding(vertical = 6.dp)
                            .testTag("todo-source-${item.postId}")) {
                            Text(channel?.displayTitle(ui) ?: ui.noAccess, maxLines = 1,
                                style = MaterialTheme.typography.titleSmall, overflow = TextOverflow.Ellipsis)
                            Text(item.note.ifEmpty { preview.ifBlank { ui.scheduledDate(item.createdAt) } }, maxLines = 3,
                                style = MaterialTheme.typography.bodyMedium, overflow = TextOverflow.Ellipsis)
                            if (item.dueAt > 0L && !done) Text(ui.scheduledDate(item.dueAt),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (item.dueAt <= System.currentTimeMillis()) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.primary)
                        }
                        TextButton(onClick = { todos.editing = item }, modifier = Modifier.testTag("todo-edit-${item.postId}")) {
                            Text(ui.channelText("Изменить", "Edit"))
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun TodoEditor(
    item: Todo, directory: Directory, exists: Boolean, dismiss: () -> Unit,
    delete: () -> Unit, original: () -> Unit, save: (Todo) -> Unit,
) {
    val ui = LocalStrings.current
    val channel = directory.channels.firstOrNull { it.id == item.channelId }
    var note by remember { mutableStateOf(item.note) }
    var due by remember { mutableLongStateOf(if (item.done && item.dueAt <= System.currentTimeMillis()) 0L else item.dueAt) }
    var calendar by remember { mutableStateOf(false) }
    var day by remember { mutableStateOf<LocalDate?>(null) }
    var invalid by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val remove = ui.channelText("Удалить", "Delete")
    fun select(time: Long?) {
        invalid = time == null || time != 0L && time <= System.currentTimeMillis()
        if (!invalid && time != null) due = time
    }
    val initial = Instant.ofEpochMilli(maxOf(due, System.currentTimeMillis() + 3600000)).atZone(ZoneId.systemDefault())
    if (calendar) PickDate(initial.toLocalDate(), { calendar = false }) { calendar = false; day = it }
    day?.let { date ->
        PickTime(initial.toLocalTime(), { day = null }) { time ->
            day = null
            select(date.atTime(time).scheduleTime(ZoneId.systemDefault()))
        }
    }
    if (removing) {
        AlertDialog(onDismissRequest = { removing = false },
            title = { Text(ui.channelText("Удалить задачу?", "Delete this to-do?")) },
            confirmButton = { TextButton(onClick = delete) { Text(remove) } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text(ui.cancel) } })
        return
    }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(ui.channelText("Моя задача", "My to-do")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(channel?.displayTitle(ui) ?: ui.noAccess, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(ui.scheduledDate(item.createdAt), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(note, { note = it.take(200) }, maxLines = 3,
                    label = { Text(ui.channelText("Заметка", "Note")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).testTag("todo-note"))
                Text(if (due == 0L) ui.channelText("Без напоминания", "No reminder") else ui.scheduledDate(due),
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                if (invalid) Text(ui.channelText("Выберите время в будущем", "Choose a future time"),
                    color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { select(System.currentTimeMillis() + 3600000) }, modifier = Modifier.testTag("todo-hour")) {
                    Text(ui.channelText("Через час", "In one hour"))
                }
                TextButton(onClick = { select(todoTomorrow(ZonedDateTime.now())) }) {
                    Text(ui.channelText("Завтра в 09:00", "Tomorrow at 09:00"))
                }
                TextButton(onClick = { calendar = true }) { Text(ui.channelText("Выбрать дату и время", "Choose date and time")) }
                if (due != 0L || invalid) TextButton(onClick = { select(0) }) {
                    Text(ui.channelText("Без напоминания", "No reminder"))
                }
                Text(ui.channelText("Только на этом устройстве до выхода из аккаунта. Android может задержать уведомление.",
                    "On this device until sign-out. Android may delay the notification."),
                    style = MaterialTheme.typography.bodySmall)
                if (exists) {
                    TextButton(onClick = original) { Text(ui.channelText("К сообщению", "Go to message")) }
                    TextButton(onClick = { removing = true }) { Text(remove, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (due > 0 && due != item.dueAt && due <= System.currentTimeMillis()) invalid = true
                else save(item.edit(note, due))
            }, enabled = !invalid, modifier = Modifier.testTag("todo-save")) {
                Text(if (item.done) ui.channelText("Вернуть в работу", "Reopen") else ui.save)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(ui.cancel) } },
    )
}
