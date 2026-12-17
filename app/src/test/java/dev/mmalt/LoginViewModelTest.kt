package dev.mmalt

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val state = SavedStateHandle()
    private val store = MemoryStore()
    private val db = TestChats()
    private var cleared = 0
    private val chats = object : ChatFactory {
        override fun open(account: ServerSession, scope: CoroutineScope, expire: () -> Unit) =
            ChatController(scope, db.source, db, expire, dispatcher)

        override fun clear() {
            cleared++
            db.history.clear()
            db.saved = Directory()
        }
    }
    private var result = Verification.Accepted
    private val verified = mutableListOf<String>()
    private val token = "abcdefghijklmnopqrstuvwxyz"
    private val callback = "mmauth://callback?srv=https%3A%2F%2Fchat.example.invalid&MMCSRF=test&MMAUTHTOKEN=$token"

    @Before fun setup() = Dispatchers.setMain(dispatcher)
    @After fun cleanUp() = Dispatchers.resetMain()

    private fun model() = LoginViewModel(state, store, { verified.add(it.token); result }, chats, dispatcher)

    @Test fun pendingLoginSurvivesRecreationAndRejectsAnotherServer() {
        val previous = SERVER
        try {
            val login = model()
            login.expect(LoginPhase.SignedOut)
            assertFalse(login.begin("https://example.org/path"))
            assertTrue(login.begin("server.example.org:8443"))
            useServer(previous)
            val restored = model()
            restored.expect(LoginPhase.OpeningBrowser)
            assertEquals("https://server.example.org:8443", SERVER)
            restored.browserResult(callback)
            restored.expect(LoginPhase.LoginFailed)
            assertTrue(verified.isEmpty())
            assertNull(store.token)
        } finally { useServer(previous) }
    }

    private fun LoginViewModel.expect(expected: LoginPhase) {
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(expected, phase.value)
    }

    @Test fun verifiesBeforeSavingAndOpensLocalSessionWithoutNetworkAfterRestart() {
        val first = model()
        first.expect(LoginPhase.SignedOut)
        assertTrue(first.begin())
        assertFalse(first.begin())
        first.browserResult(callback)
        assertNull(store.token)
        first.expect(LoginPhase.SignedIn)
        assertEquals(token, store.token)
        val restarted = model()
        restarted.expect(LoginPhase.SignedIn)
        assertEquals(listOf(token), verified)
        restarted.signOut()
        restarted.expect(LoginPhase.SignedOut)
        model().expect(LoginPhase.SignedOut)
    }

    @Test fun transientFailureRetainsOnlyAPreviouslyVerifiedSessionOnDisk() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        result = Verification.Unavailable
        login.begin()
        login.browserResult(callback)
        login.expect(LoginPhase.Offline)
        assertNull(store.token)
        result = Verification.Accepted
        login.retry()
        login.expect(LoginPhase.SignedIn)
        result = Verification.Unavailable
        val restarted = model()
        restarted.expect(LoginPhase.SignedIn)
        db.remote = { throw java.io.IOException() }
        restarted.reader!!.resume()
        dispatcher.scheduler.runCurrent()
        assertEquals(SyncIssue.Offline, restarted.reader!!.state.value.directorySync.issue)
        assertEquals(token, store.token)
        db.remote = { throw ChatHttpException(401) }
        restarted.reader!!.refresh()
        restarted.expect(LoginPhase.Expired)
        assertNull(store.token)
        assertNull(restarted.reader)
    }

    @Test fun ignoresUnsolicitedAndCancelledResults() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.browserResult(callback)
        login.expect(LoginPhase.SignedOut)
        login.begin()
        login.cancel()
        login.browserResult(callback)
        login.expect(LoginPhase.Cancelled)
        login.begin()
        login.browserResult("mmauth://callback?error=denied")
        login.expect(LoginPhase.LoginFailed)
        login.begin()
        login.browserResult(null, LoginPhase.BrowserUnavailable)
        login.expect(LoginPhase.BrowserUnavailable)
        assertTrue(verified.isEmpty())
    }

    @Test fun onlyPendingFlagSurvivesActivityRecreation() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.begin()
        val restored = model()
        restored.expect(LoginPhase.OpeningBrowser)
        restored.browserResult(callback)
        restored.expect(LoginPhase.SignedIn)
        assertTrue(state.keys().all { state.get<Any>(it) is Boolean })
    }

    @Test fun rejectedFreshSessionIsNeverStored() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.begin()
        result = Verification.Expired
        login.browserResult(callback)
        login.expect(LoginPhase.Expired)
        assertNull(store.token)
    }

    @Test fun staleRetryCannotRestoreASessionDuringLogout() {
        store.token = token
        db.remote = { awaitCancellation() }
        val login = model()
        login.expect(LoginPhase.SignedIn)
        login.reader!!.resume()
        dispatcher.scheduler.runCurrent()
        assertTrue(login.reader!!.state.value.directory.channels.isNotEmpty())
        login.signOut()
        login.retry()
        login.expect(LoginPhase.SignedOut)
        assertNull(store.token)
        assertTrue(verified.isEmpty())
        assertEquals(1, cleared)
        assertNull(login.reader)
    }

    @Test fun cancellingAFreshCheckStopsVerificationAndDiscardsTheToken() {
        var stopped = false
        val login = LoginViewModel(state, store, {
            try { awaitCancellation() } finally { stopped = true }
        }, chats, dispatcher)
        login.expect(LoginPhase.SignedOut)
        login.begin()
        login.browserResult(callback)
        login.expect(LoginPhase.Checking)
        login.cancel()
        login.expect(LoginPhase.Cancelled)
        assertTrue(stopped)
        assertNull(store.token)
    }

    @Test fun failedSaveCanBeRetriedOrDiscarded() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.begin()
        store.failWrites = true
        login.browserResult(callback)
        login.expect(LoginPhase.StorageError)
        assertNull(store.token)
        store.failWrites = false
        login.retry()
        login.expect(LoginPhase.SignedIn)
        login.signOut()
        login.expect(LoginPhase.SignedOut)
    }

    private class MemoryStore : Sessions {
        var token: String? = null
        var failWrites = false
        override fun load() = token?.let { ServerSession(SERVER, it) }
        override fun save(session: ServerSession) {
            check(!failWrites)
            this.token = session.token
        }
        override fun clear() { token = null }
    }
}
