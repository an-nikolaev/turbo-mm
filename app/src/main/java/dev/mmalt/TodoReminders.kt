package dev.mmalt

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private fun reminderCategory(key: String) = if (key == FIRST_ACCOUNT) null else "dev.mmalt.todo.$key"

internal object TodoReminders {
    private const val CHANNEL = "todo-reminders"
    private const val TAP = "dev.mmalt.OPEN_TODO"
    private const val ID = 15004

    private fun prefs(context: Context) = context.getSharedPreferences("todos", Context.MODE_PRIVATE)
    private fun SharedPreferences.rows(): List<Todo> = all.mapNotNull { (id, data) ->
        if (id.startsWith("post:") && data is String) Todo.decode(id.removePrefix("post:"), data) else null
    }

    // Called only when AccountStore matched the same verified user on the same server.
    @Synchronized
    fun rebind(context: Context, session: ServerSession) {
        val store = prefs(context)
        if (session.userId.isNotBlank() && store.getString("self", null) == session.userId) {
            store.edit().putString("owner", session.backgroundOwner()).apply()
        }
    }

    // Called on IO. All access, including a late alarm, is bound to this particular login.
    @Synchronized
    fun open(context: Context, owner: String, self: String, preview: suspend (String) -> ChatPost?): TodoController {
        val store = prefs(context)
        if (store.getString("owner", null) != owner || store.getString("self", null) != self) {
            clear(context)
            store.edit().putString("owner", owner).putString("self", self).apply()
        }
        return TodoController(store.rows(), update = { item, delete ->
            change(context, owner, self, item, delete)
        }, consume = { key ->
            synchronized(this) {
                if (store.getString("owner", null) != owner || store.getString("self", null) != self ||
                    store.getString("sent:$key", null) != "new") false
                else {
                    store.edit().putString("sent:$key", "read").apply()
                    true
                }
            }
        }, preview = preview)
    }

    @Synchronized
    private fun change(context: Context, owner: String, self: String, item: Todo, delete: Boolean): Boolean {
        val store = prefs(context)
        if (store.getString("owner", null) != owner || store.getString("self", null) != self) return false
        val id = "post:${item.postId}"
        val old = store.getString(id, null)?.let { Todo.decode(item.postId, it) }
        val edit = store.edit()
        if (old != null && (delete || old.key != item.key)) {
            context.getSystemService(NotificationManager::class.java)?.cancel(old.key, ID)
            edit.remove("sent:${old.key}")
        }
        if (delete) edit.remove(id) else edit.putString(id, item.encode())
        edit.apply()
        schedule(context, store)
        return true
    }

    @Synchronized
    fun clear(context: Context, expectedOwner: String? = null) {
        val store = prefs(context)
        if (expectedOwner != null && store.getString("owner", null) != expectedOwner) return
        if (store.all.isEmpty()) return
        val rows = store.rows()
        store.edit().clear().apply()
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            rows.forEach { manager?.cancel(it.key, ID) }
            context.getSystemService(AlarmManager::class.java)?.cancel(alarm(context))
        }
    }

    private fun alarm(context: Context) = PendingIntent.getBroadcast(context, ID,
        Intent(context, TodoReceiver::class.java).apply {
            reminderCategory(context.accountKey)?.let { addCategory(it) }
        }, PendingIntent.FLAG_IMMUTABLE)

    // A single inexact alarm per account for its earliest pending reminder. No exact alarm permission,
    // no periodic polling. On wake, handle all due items before requesting the next wake-up.
    private fun schedule(context: Context, store: SharedPreferences) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val fired = store.all.keys.mapNotNullTo(mutableSetOf()) {
            if (it.startsWith("sent:")) it.removePrefix("sent:") else null
        }
        val now = System.currentTimeMillis()
        val pending = store.rows().pendingReminders(fired)
        val next = pending.firstOrNull { it.dueAt > now }
        if (next == null) manager.cancel(alarm(context))
        else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.dueAt, alarm(context))
        for (item in pending.takeWhile { it.dueAt <= now }) {
            if (!allowed(context)) break
            if (runCatching { notify(context, item.key) }.isSuccess) {
                store.edit().putString("sent:${item.key}", "new").apply()
            }
        }
    }

    @Synchronized
    fun refresh(context: Context) {
        val store = prefs(context)
        val owner = store.getString("owner", null) ?: return
        if (store.all.keys.none { it.startsWith("post:") }) return
        val current = runCatching {
            AccountStore(context).session(context.accountKey).load()?.backgroundOwner()
        }.getOrNull()
        if (current == owner) schedule(context, store)
    }

    @Synchronized
    internal fun acceptsTap(context: Context, key: String): Boolean {
        val store = prefs(context)
        if (store.getString("sent:$key", null) != "new") return false
        val owner = store.getString("owner", null) ?: return false
        return runCatching {
            AccountStore(context).session(context.accountKey).load()?.backgroundOwner() == owner &&
                store.rows().any { it.key == key && !it.done && it.dueAt > 0 }
        }.getOrDefault(false)
    }

    fun needsPermission(context: Context) = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun allowed(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return !needsPermission(context) && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun tap(intent: Intent): String? = if (intent.action == TAP)
        runCatching { intent.getStringExtra("key") }.getOrNull()?.takeIf { it.length == 36 } else null

    private fun notify(context: Context, key: String) {
        val ui = BackgroundChecks.strings(context)
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val title = ui.channelText("Напоминания о задачах", "To-do reminders")
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).setAction(TAP)
            .setData(android.net.Uri.fromParts("todo", key, null)).putExtra("key", key)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(context, ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(ui.channelText("Пора вернуться к задаче", "A to-do is due"))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(open).setAutoCancel(true).build()
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) throw SecurityException()
        manager.notify(key, ID, notification)
    }
}

class TodoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext
                for (key in AccountStore(app).keys()) {
                    // At boot/time change, restore every alarm. Normal wakes belong to one account.
                    if (intent.action == null && reminderCategory(key) != intent.categories?.singleOrNull()) continue
                    runCatching { TodoReminders.refresh(app.forAccount(key)) }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
