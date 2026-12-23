package dev.mmalt

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.util.UUID

internal const val FIRST_ACCOUNT = "default"
internal val accountIndexLock = Any()
private const val REGISTERING = "registering"
private val slot = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
internal fun validAccountKey(key: String) = key == FIRST_ACCOUNT || slot.matches(key)

private class AccountContext(val root: Context, val key: String) : ContextWrapper(root) {
    override fun getApplicationContext(): Context = this

    private fun preferenceName(name: String) = if (name == "appearance") name else "$name.$key"

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        root.getSharedPreferences(preferenceName(name), mode)

    override fun deleteSharedPreferences(name: String): Boolean =
        root.deleteSharedPreferences(preferenceName(name))
}

private val Context.accountRoot get() = (applicationContext as? AccountContext)?.root ?: applicationContext
internal val Context.accountKey get() = (applicationContext as? AccountContext)?.key ?: FIRST_ACCOUNT

internal fun Context.forAccount(key: String): Context {
    require(validAccountKey(key))
    val root = accountRoot
    return if (key == FIRST_ACCOUNT) root else AccountContext(root, key)
}

internal val Context.accountDatabase get() = if (accountKey == FIRST_ACCOUNT) "chats.db" else "chats-$accountKey.db"

// Sibling trees keep legacy clear() from recursively removing another account's files.
internal fun Context.accountCache(path: String) =
    File(cacheDir, if (accountKey == FIRST_ACCOUNT) path else "account-$path/$accountKey")

internal data class AccountLabel(val key: String, val site: String, val name: String)

// Only opaque slot IDs go into the index. Server, user and token stay in the same encrypted record.
// A login in progress never becomes the active account until verification and persistence succeed.
internal class AccountStore(context: Context) {
    private val root = context.accountRoot
    private val prefs by lazy { root.getSharedPreferences("account-index", Context.MODE_PRIVATE) }

    fun keys(): List<String> = synchronized(accountIndexLock) {
        val ids = prefs.getString("slots", null)
        if (ids == null) {
            val existing = File(root.noBackupFilesDir, "session.v1")
            if (existing.exists() || File(existing.path + ".bak").exists()) listOf(FIRST_ACCOUNT) else emptyList()
        } else {
            ids.split(',').filter(::validAccountKey).distinct().also(::recoverRegistration)
        }
    }

    private fun recoverRegistration(keys: List<String>) {
        val pending = prefs.getString(REGISTERING, null) ?: return
        if (validAccountKey(pending) && pending !in keys) session(pending).clear()
        // An interrupted cleanup can be repeated, including after the key was already deleted.
        prefs.edit().remove(REGISTERING).apply()
    }

    fun activeKey(): String = synchronized(accountIndexLock) {
        val keys = keys()
        prefs.getString("current", null)?.takeIf { it in keys } ?: keys.firstOrNull() ?: FIRST_ACCOUNT
    }

    fun session(key: String): SessionStore {
        require(validAccountKey(key))
        return SessionStore(root, if (key == FIRST_ACCOUNT) "session.v1" else "session.v1.$key")
    }

    fun chats(key: String): ChatFactory = PhoneChats(root.forAccount(key))

    fun labels(): List<AccountLabel> = keys().map { key ->
        val value = runCatching { session(key).load() }.getOrNull()
        AccountLabel(key, value?.origin.orEmpty(), value?.username.orEmpty())
    }

    private fun index(keys: List<String>, active: String?, registering: String?) = prefs.edit().apply {
        putString("slots", keys.joinToString(","))
        putString("current", active)
        putString(REGISTERING, registering)
    }

    private fun commit(keys: List<String>, active: String?, registering: String? = null) {
        check(index(keys, active, registering).commit())
    }

    fun select(key: String) = synchronized(accountIndexLock) {
        val keys = keys()
        // A background 401 can remove a row while the picker is open. Restore the
        // unchanged active account if a tap still arrives for the expired row.
        if (key in keys) commit(keys, key)
    }

    fun add(value: ServerSession, proposed: String): String {
        val matched = synchronized(accountIndexLock) {
            val all = keys()
            val existing = all.firstOrNull { key ->
                val other = runCatching { session(key).load() }.getOrNull()
                value.userId.isNotEmpty() && other?.origin == value.origin && other.userId == value.userId
            }
            val key = existing ?: proposed.also { require(validAccountKey(it) && it !in all) }
            val previous = prefs.getString("current", null)
            // Persist the old slots (even an empty list) before creating a credential. Otherwise
            // an interrupted first login would look like an unindexed legacy session.v1.
            if (existing == null) commit(all, previous, key)
            try {
                session(key).save(value)
                commit(if (existing == null) all + key else all, key)
            } catch (error: Exception) {
                // A failed SharedPreferences commit can still change the in-memory index.
                index(all, previous, key.takeIf { existing == null }).apply()
                recoverRegistration(all)
                throw error
            }
            if (existing == null) return key
            existing
        }
        TodoReminders.rebind(root.forAccount(matched), value)
        return matched
    }

    fun rememberIdentity(key: String, id: String, name: String) {
        session(key).rememberIdentity(id, name)
    }

    fun forget(key: String): String? = synchronized(accountIndexLock) {
        val remaining = keys() - key
        val next = activeKey().takeIf { it in remaining } ?: remaining.firstOrNull()
        commit(remaining, next)
        next
    }

    fun newKey() = UUID.randomUUID().toString()
}
