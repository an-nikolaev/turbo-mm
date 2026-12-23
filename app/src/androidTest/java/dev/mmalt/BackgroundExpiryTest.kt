package dev.mmalt

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class BackgroundExpiryTest {
    private val root = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = object : ContextWrapper(root) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(if (name == "account-index") "expiry-test-index" else name, mode)
    }
    private val accounts = AccountStore(app)
    private val first = accounts.newKey()
    private val second = accounts.newKey()
    private val todo = Todo("p".repeat(26), "c".repeat(26), 1, dueAt = 2)
    private fun media(key: String) = File(app.forAccount(key).accountCache("chat-media"), "cached")
    private fun db(key: String) = app.getDatabasePath(app.forAccount(key).accountDatabase)

    private fun fixture(test: suspend (LoginViewModel) -> Unit) = runBlocking<Unit> {
        assumeTrue(root.packageName.endsWith(".debug") && BackgroundChecks.allowed(root))
        assumeTrue(AccountStore(root).keys().isEmpty() && !BackgroundChecks.enabled(root))
        val previous = SERVER
        val index = app.getSharedPreferences("account-index", Context.MODE_PRIVATE)
        index.edit().clear().commit()
        val keys = listOf(first, second)
        var model: LoginViewModel? = null
        try {
            for ((i, key) in keys.withIndex()) {
                val session = ServerSession("https://chat.example.invalid/site$i", "test-$i").apply {
                    identify("u".repeat(26), "user")
                }
                accounts.add(session, key)
                val scope = app.forAccount(key)
                media(key).apply { parentFile!!.mkdirs() }.writeText(key)
                scope.getSharedPreferences("media", 0).edit().putString("test-owner", key).apply()
                db(key).apply { parentFile!!.mkdirs() }.createNewFile()
                scope.getSharedPreferences("todos", 0).edit().putString("owner", session.backgroundOwner())
                    .putString("self", session.userId).putString("post:${todo.postId}", todo.encode())
                    .putString("sent:${todo.key}", "new").apply()
            }
            val login = withContext(Dispatchers.Main) {
                LoginViewModel(SavedStateHandle(), SessionStore(app), { error("Unexpected verification") },
                    PhoneChats(app), accounts = accounts)
            }
            model = login
            withTimeout(10_000) { login.phase.first { it == LoginPhase.SignedIn } }
            assertEquals(second, login.accountKey)
            test(login)
        } finally {
            withContext(Dispatchers.Main) {
                model?.reader?.stop()
                model?.viewModelScope?.cancel()
            }
            for (key in keys) {
                accounts.session(key).clear()
                accounts.chats(key).clear()
            }
            index.edit().clear().commit()
            useServer(previous)
        }
    }

    private suspend fun check(key: String, status: Int = 401, duringFetch: () -> Unit = {}) {
        BackgroundChecks.prefs(app.forAccount(key)).edit()
            .putString("generation", UUID.randomUUID().toString()).apply()
        BackgroundChecks.runBatch(app, null) {
            duringFetch()
            throw ChatHttpException(status)
        }
    }

    private fun assertCleared(key: String, other: String) {
        val scope = app.forAccount(key)
        assertNull(accounts.session(key).load())
        assertFalse(BackgroundChecks.enabled(scope))
        for (name in listOf("media", "todos", "background-checks")) {
            assertTrue(scope.getSharedPreferences(name, 0).all.isEmpty())
            assertFalse(File(root.dataDir, "shared_prefs/$name.$key.xml").exists())
        }
        assertEquals(other, app.forAccount(other).getSharedPreferences("media", 0).getString("test-owner", null))
        assertFalse(db(key).exists())
        assertFalse(media(key).exists())
        assertEquals(listOf(other), accounts.keys())
        assertEquals(other, accounts.activeKey())
        assertTrue(TodoReminders.acceptsTap(app.forAccount(other), todo.key))
        assertTrue(db(other).exists())
        assertEquals(other, media(other).readText())
    }

    @Test fun inactiveExpiryRemovesOnlyThatAccount() = fixture { login ->
        val original = login.reader
        check(first) { BackgroundChecks.disable(app.forAccount(first)) }
        assertCleared(first, second)
        assertFalse(login.multiple)
        assertSame(original, login.reader)
    }

    @Test fun pausedReaderClosesAndReturnsToOtherAccountOffline() = fixture { login ->
        check(second)
        withTimeout(10_000) { login.phase.first { it == LoginPhase.SignedIn && login.accountKey == first } }
        assertCleared(second, first)
        assertNotNull(login.reader)
        check(first)
        withTimeout(10_000) { login.phase.first { it == LoginPhase.Expired } }
        assertNull(login.reader)
        assertTrue(accounts.keys().isEmpty())
    }

    @Test fun accessDeniedAndLateExpiryLeaveReplacementIntact() = fixture {
        check(first, 403)
        assertNotNull(accounts.session(first).load())
        val fresh = ServerSession("https://chat.example.invalid/site0", "replacement").apply {
            identify("u".repeat(26), "user")
        }
        check(first) { assertEquals(first, accounts.add(fresh, accounts.newKey())) }
        assertEquals(fresh.token, accounts.session(first).load()?.token)
        assertTrue(TodoReminders.acceptsTap(app.forAccount(first), todo.key))
        assertTrue(BackgroundChecks.enabled(app.forAccount(first)))
        assertTrue(media(first).exists())
        assertEquals(first, app.forAccount(first).getSharedPreferences("media", 0).getString("test-owner", null))
    }

    @Test fun oldCleanupCannotStopReopenedReaderOrDropItsReminder() = fixture { login ->
        val current = login.reader
        val old = ServerSession("https://chat.example.invalid/site1", "old-token")
        BackgroundExpiry.finish(app.forAccount(second), old.backgroundOwner())
        assertEquals(LoginPhase.SignedIn, login.phase.value)
        assertSame(current, login.reader)
        assertTrue(TodoReminders.acceptsTap(app.forAccount(second), todo.key))
        assertTrue(media(second).exists())
    }
}
