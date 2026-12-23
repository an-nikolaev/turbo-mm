package dev.mmalt

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The scheduler can run with a paused activity, a different account open, or no UI at all.
// Never delete an open Room database. Registration and revocation share the account lock.
internal object BackgroundExpiry {
    private class Reader(val owner: String, val controller: ChatController, val changed: (Boolean, Boolean) -> Unit)
    private val readers = mutableMapOf<String, Reader>()

    fun open(
        accounts: AccountStore, key: String, session: ServerSession,
        changed: (expired: Boolean, multiple: Boolean) -> Unit,
        create: () -> ChatController,
    ): ChatController? = synchronized(accountIndexLock) {
        val current = accounts.session(key).load() ?: return null
        if (current.token != session.token || current.origin != session.origin) return null
        val entry = Reader(session.backgroundOwner(), create(), changed)
        readers[key] = entry
        entry.controller.onClosed {
            synchronized(accountIndexLock) { readers.remove(key, entry) }
        }
        entry.controller
    }

    // The token has already been invalidated. Closing the reader also cancels pending writes.
    suspend fun finish(context: Context, owner: String) {
        val accounts = AccountStore(context)
        val key = context.accountKey
        val old = synchronized(accountIndexLock) { readers[key]?.takeIf { it.owner == owner } }
        if (old != null) withContext(Dispatchers.Main.immediate) { old.controller.stop() }
        try {
            TodoReminders.clear(context, owner)
            synchronized(accountIndexLock) {
                if (accounts.session(key).load() == null) {
                    PhoneChats(context).clearFiles()
                    accounts.forget(key)
                }
            }
        } finally {
            val (others, multiple) = synchronized(accountIndexLock) {
                readers.values.toList() to (accounts.keys().size > 1)
            }
            withContext(Dispatchers.Main.immediate) {
                old?.changed?.invoke(true, multiple)
                others.forEach { it.changed(false, multiple) }
            }
        }
    }
}
