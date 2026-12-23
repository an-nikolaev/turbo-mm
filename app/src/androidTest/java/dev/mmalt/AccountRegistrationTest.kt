package dev.mmalt

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.UUID

class AccountRegistrationTest {
    private val root = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "registration-${UUID.randomUUID()}"
    private val directory = File(root.noBackupFilesDir, name)
    private val index = root.getSharedPreferences(name, Context.MODE_PRIVATE)
    private var intercept: ((SharedPreferences.Editor) -> Boolean)? = null
    private val app = object : ContextWrapper(root) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = directory.apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name != "account-index") return super.getSharedPreferences(name, mode)
            return object : SharedPreferences by index {
                override fun edit(): SharedPreferences.Editor {
                    val edit = index.edit()
                    return object : SharedPreferences.Editor by edit {
                        override fun commit() = intercept?.invoke(edit) ?: edit.commit()
                    }
                }
            }
        }
    }
    private val accounts = AccountStore(app)
    private val slots = mutableSetOf<String>()
    private fun fresh() = accounts.newKey().also { slots.add(it) }
    private fun session(user: String) = ServerSession("https://example.invalid", "test-$user").apply {
        identify(user.first().toString().repeat(26), user)
    }

    private fun hasAlias(slot: String): Boolean {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.containsAlias(if (slot == FIRST_ACCOUNT) "session.v1" else "session.v1.$slot")
    }

    // The index and files are isolated, but the legacy Android Keystore alias is app-wide.
    private fun reserveDefault() {
        assumeTrue(root.packageName.endsWith(".debug") && !hasAlias(FIRST_ACCOUNT))
        slots.add(FIRST_ACCOUNT)
    }

    @After fun cleanup() {
        slots.forEach { accounts.session(it).clear() }
        root.deleteSharedPreferences(name)
        directory.deleteRecursively()
    }

    // Stop between a durable encrypted write and publishing its slot. Skip normal exception cleanup.
    private class ProcessStopped : Error()

    private fun interruptRegistration(slot: String) {
        intercept = { edit ->
            if (index.getString("registering", null) == slot) throw ProcessStopped()
            edit.commit()
        }
        val failure = runCatching { accounts.add(session("bob"), slot) }.exceptionOrNull()
        intercept = null
        assertTrue(failure is ProcessStopped)
        assertTrue(hasAlias(slot))
        assertNotNull(accounts.session(slot).load())
    }

    @Test fun interruptedFirstLoginIsNotAdoptedAsALegacySession() {
        reserveDefault()
        interruptRegistration(FIRST_ACCOUNT)
        val reopened = AccountStore(app)
        assertTrue(reopened.keys().isEmpty())
        assertNull(reopened.session(FIRST_ACCOUNT).load())
        assertFalse(hasAlias(FIRST_ACCOUNT))
        assertFalse(File(directory, "session.v1").exists())
        assertFalse(index.contains("registering"))
    }

    @Test fun interruptedAdditionPreservesAnUnindexedLegacySession() {
        reserveDefault()
        accounts.session(FIRST_ACCOUNT).save(ServerSession("https://example.invalid", "legacy"))
        val slot = fresh()
        interruptRegistration(slot)
        val reopened = AccountStore(app)
        assertEquals(listOf(FIRST_ACCOUNT), reopened.keys())
        assertEquals("legacy", reopened.session(FIRST_ACCOUNT).load()?.token)
        assertFalse(hasAlias(slot))
        assertFalse(File(directory, "session.v1.$slot").exists())
    }

    @Test fun failedPublicationRollsBackTheInMemoryIndexAndAllowsRetry() {
        val first = accounts.add(session("alice"), fresh())
        val active = accounts.add(session("chris"), fresh())
        val slot = fresh()
        intercept = { edit ->
            if (index.contains("registering")) {
                edit.apply() // SharedPreferences can change its in-memory snapshot before returning false.
                false
            } else edit.commit()
        }
        val failure = runCatching { accounts.add(session("bob"), slot) }.exceptionOrNull()
        intercept = null
        assertTrue(failure is IllegalStateException)
        assertFalse(hasAlias(slot))
        val reopened = AccountStore(app)
        assertEquals(listOf(first, active), reopened.keys())
        assertEquals(active, reopened.activeKey())
        assertEquals(slot, reopened.add(session("bob"), slot))
        assertEquals(slot, AccountStore(app).activeKey())
        assertFalse(index.contains("registering"))
    }

    @Test fun failedJournalWriteDoesNotCreateCredentials() {
        val slot = fresh()
        intercept = { false }
        assertTrue(runCatching { accounts.add(session("alice"), slot) }.isFailure)
        assertFalse(hasAlias(slot))
        assertTrue(accounts.keys().isEmpty())
    }

    @Test fun failedReauthenticationCommitNeverClearsAnExistingAccount() {
        val first = accounts.add(session("alice"), fresh())
        val second = accounts.add(session("bob"), fresh())
        intercept = { it.apply(); false }
        assertTrue(runCatching { accounts.add(session("alice"), fresh()) }.isFailure)
        val reopened = AccountStore(app)
        assertEquals(second, reopened.activeKey())
        assertEquals(listOf("alice", "bob"), reopened.labels().map { it.name })
        assertTrue(hasAlias(first))
    }
}
