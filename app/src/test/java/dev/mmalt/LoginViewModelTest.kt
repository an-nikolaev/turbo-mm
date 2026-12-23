package dev.mmalt

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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
    private val origin = "https://chat.example.invalid"
    private val token = "abcdefghijklmnopqrstuvwxyz"
    private val callback = "mmauth://callback?srv=https%3A%2F%2Fchat.example.invalid&MMCSRF=test&MMAUTHTOKEN=$token"
    private var config: suspend (String) -> LoginResult<LoginMethods> = {
        LoginResult.Success(LoginMethods(username = true, saml = true))
    }
    private var submit: suspend (String, String, String, String) -> LoginResult<ServerSession> = { _, _, _, _ ->
        throw AssertionError("Unexpected password submission")
    }
    private val api = object : LoginApi {
        override suspend fun discover(origin: String) = config(origin)
        override suspend fun login(origin: String, loginId: String, password: String, code: String) =
            submit(origin, loginId, password, code)
    }

    @Before fun setup() = Dispatchers.setMain(dispatcher)
    @After fun cleanUp() = Dispatchers.resetMain()

    private fun model() = LoginViewModel(state, store, { verified.add(it.token); result }, chats, dispatcher, api)

    @Test fun pendingLoginSurvivesRecreationAndRejectsAnotherServer() {
        val previous = SERVER
        try {
            val login = model()
            login.expect(LoginPhase.SignedOut)
            assertFalse(login.begin("https://example.org/../path"))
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

    @Test fun passwordLoginVerifiesTheBoundSessionAndRetryDoesNotRepeatThePost() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        var posts = 0
        submit = { host, id, password, code ->
            assertEquals(origin, host)
            assertEquals("test", id)
            assertEquals(" pass ", password)
            assertEquals("", code)
            posts++
            LoginResult.Success(ServerSession(host, token))
        }
        result = Verification.Unavailable
        login.discover("Chat.example.invalid/")
        login.expect(LoginPhase.Methods)
        assertEquals(origin, login.address)
        login.password(origin, " test ", " pass ", "123456")
        assertEquals(LoginPhase.Submitting, login.phase.value)
        login.password(origin, "duplicate", "ignored", "")
        assertFalse(login.begin(origin))
        login.expect(LoginPhase.Offline)
        assertNull(store.token)
        assertEquals(listOf(token), verified)
        result = Verification.Accepted
        login.retry()
        login.expect(LoginPhase.SignedIn)
        assertEquals(1, posts)
        assertEquals(listOf(token, token), verified)
        assertEquals(token, store.token)
        assertNull(login.methods)
        config = { throw AssertionError("No discovery on cold start") }
        model().expect(LoginPhase.SignedIn)
        assertEquals(1, posts)
        assertEquals(2, verified.size)
    }

    @Test fun mfaNeedsAnExplicitSecondSubmissionAndHandlesRejectedCodes() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.discover(origin)
        login.expect(LoginPhase.Methods)
        val sent = mutableListOf<String>()
        submit = { host, _, _, code ->
            sent.add(code)
            when (code) {
                "" -> LoginResult.Failure(LoginIssue.MfaRequired)
                "000001" -> LoginResult.Failure(LoginIssue.InvalidCode)
                "000002" -> LoginResult.Failure(LoginIssue.Network)
                else -> LoginResult.Success(ServerSession(host, token))
            }
        }
        login.password(origin, "test", "pass", "")
        login.expect(LoginPhase.Methods)
        assertTrue(login.mfaRequired)
        login.password(origin, "test", "pass", "")
        login.password(origin, "test", "pass", "000001")
        login.expect(LoginPhase.Methods)
        assertEquals(LoginIssue.InvalidCode, login.issue)
        login.password(origin, "test", "pass", "000002")
        login.expect(LoginPhase.Methods)
        assertEquals(LoginIssue.Network, login.issue)
        assertTrue(login.mfaRequired)
        assertTrue(verified.isEmpty())
        assertNull(store.token)
        assertEquals(listOf(origin), state.keys().map { state.get<Any>(it) })
        login.password(origin, "test", "pass", " 000003 ")
        login.expect(LoginPhase.SignedIn)
        assertEquals(listOf("", "000001", "000002", "000003"), sent)
        assertEquals(token, store.token)
        assertFalse(login.mfaRequired)
        assertNull(login.issue)
    }

    @Test fun backFromMfaAndSwitchingToSamlBothResetTheChallenge() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.discover(origin)
        login.expect(LoginPhase.Methods)
        submit = { _, _, _, _ -> LoginResult.Failure(LoginIssue.MfaRequired) }
        login.password(origin, "test", "pass", "")
        login.expect(LoginPhase.Methods)
        login.cancel()
        assertFalse(login.mfaRequired)
        assertNull(login.issue)
        login.password(origin, "test", "pass", "")
        login.expect(LoginPhase.Methods)
        assertTrue(login.begin(origin))
        assertFalse(login.mfaRequired)
        assertNull(login.issue)
        login.browserResult(null, LoginPhase.BrowserUnavailable)
        login.expect(LoginPhase.BrowserUnavailable)
        submit = { _, _, _, _ -> LoginResult.Failure(LoginIssue.Credentials) }
        login.password(origin, "test", "wrong", "")
        login.expect(LoginPhase.Methods)
        assertEquals(LoginIssue.Credentials, login.issue)
        assertNull(store.token)
        assertTrue(verified.isEmpty())
    }

    @Test fun blockedConfigAllowsOnlySamlAndRetryNeverSendsAPassword() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        config = { LoginResult.Failure(LoginIssue.Unavailable) }
        login.discover(origin)
        login.expect(LoginPhase.DiscoveryFailed)
        login.password(origin, "test", "pass", "")
        assertFalse(login.begin("other.example.org"))
        assertTrue(login.begin(origin))
        login.cancel()
        login.expect(LoginPhase.Cancelled)
        config = { LoginResult.Failure(LoginIssue.Tls) }
        login.retry()
        login.expect(LoginPhase.DiscoveryFailed)
        assertEquals(LoginIssue.Tls, login.issue)
        assertFalse(login.begin(origin))
        config = { LoginResult.Success(LoginMethods(saml = true)) }
        login.retry()
        login.expect(LoginPhase.Methods)
        login.password(origin, "test", "pass", "")
        assertTrue(login.begin(origin))
        login.browserResult(callback)
        login.expect(LoginPhase.SignedIn)
    }

    @Test fun cancelledDiscoveryCannotEnableCredentialsOnANewServer() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        val release = CompletableDeferred<Unit>()
        config = {
            withContext(NonCancellable) { release.await() }
            LoginResult.Success(LoginMethods(email = true))
        }
        login.discover("old.example.org")
        login.expect(LoginPhase.Discovering)
        login.cancel()
        config = { LoginResult.Success(LoginMethods(other = true)) }
        login.discover(origin)
        login.expect(LoginPhase.Methods)
        release.complete(Unit)
        login.expect(LoginPhase.Methods)
        assertEquals(LoginMethods(other = true), login.methods)
        assertFalse(login.begin(origin))
        login.password(origin, "test", "pass", "")
        login.expect(LoginPhase.Methods)
        login.changeServer()
        login.expect(LoginPhase.SignedOut)
        assertNull(login.methods)
    }

    @Test fun staleFormAndCancelledLoginCannotSwitchTheSelectedOrigin() {
        val login = model()
        login.expect(LoginPhase.SignedOut)
        login.discover(origin)
        login.expect(LoginPhase.Methods)
        val release = CompletableDeferred<Unit>()
        var posts = 0
        submit = { host, _, _, _ ->
            posts++
            withContext(NonCancellable) { release.await() }
            LoginResult.Success(ServerSession(host, token))
        }
        login.password(origin, "test", "pass", "")
        login.expect(LoginPhase.Submitting)
        login.cancel()
        login.changeServer()
        login.discover("new.example.org")
        login.expect(LoginPhase.Methods)
        login.password(origin, "test", "pass", "")
        release.complete(Unit)
        login.expect(LoginPhase.Methods)
        assertEquals("https://new.example.org", login.address)
        assertEquals(1, posts)
        assertNull(store.token)
        assertTrue(verified.isEmpty())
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
