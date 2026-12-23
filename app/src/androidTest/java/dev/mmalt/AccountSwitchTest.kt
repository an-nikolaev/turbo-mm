package dev.mmalt

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class AccountSwitchTest {
    @get:Rule val compose = createComposeRule()

    private val root = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = object : ContextWrapper(root) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(if (name == "account-index") "account-index-test" else name, mode)
    }
    private val accounts = AccountStore(app)
    private val site = "https://test.example.invalid/Chat"
    private val channel = "c".repeat(26)
    private val target = MessageTarget(channel)
    private fun session(name: String, host: String = site) =
        ServerSession(host, "credential-$name").apply { identify(name.first().toString().repeat(26), name) }

    private fun clean(test: () -> Unit) {
        assumeTrue(root.packageName.endsWith(".debug") && AccountStore(root).keys().isEmpty())
        val previous = SERVER
        val prefs = app.getSharedPreferences("account-index", 0)
        prefs.edit().clear().commit()
        assumeTrue(accounts.keys().isEmpty())
        try {
            test()
        } finally {
            for (key in accounts.keys()) {
                accounts.session(key).clear()
                accounts.chats(key).clear()
            }
            prefs.edit().clear().commit()
            useServer(previous)
        }
    }

    private fun cache(key: String, block: suspend RoomChatCache.() -> Unit) {
        val scoped = app.forAccount(key)
        val db = ChatDatabase.open(scoped, scoped.accountDatabase)
        try { runBlocking { RoomChatCache(db).block() } } finally { db.close() }
    }

    private fun await(login: LoginViewModel, phase: LoginPhase, key: String? = null) {
        compose.waitUntil(10_000) {
            login.phase.value == phase && (key == null || login.accountKey == key)
        }
    }

    private fun model() = compose.runOnIdle {
        LoginViewModel(SavedStateHandle(), SessionStore(app), { error("No request on account switch") },
            PhoneChats(app), accounts = accounts)
    }

    @Test fun browserAddSurvivesRecreationAndAnUnfinishedUploadCanBlockTheSwitch() = clean {
        val first = accounts.add(session("alice"), accounts.newKey())
        val saved = SavedStateHandle()
        val api = object : LoginApi {
            override suspend fun discover(origin: String) = LoginResult.Success(LoginMethods(openId = true))
            override suspend fun login(origin: String, loginId: String, password: String, code: String) =
                error("Unexpected password")
        }
        fun activity() = compose.runOnIdle {
            LoginViewModel(saved, SessionStore(app), {
                assertEquals(site, it.origin)
                it.identify("b".repeat(26), "bob")
                Verification.Accepted
            }, PhoneChats(app), api = api, accounts = accounts)
        }
        val original = activity()
        await(original, LoginPhase.SignedIn, first)
        compose.runOnIdle { original.addAccount() }
        await(original, LoginPhase.SignedOut)
        compose.runOnIdle {
            assertFalse(original.begin(site, BrowserLogin.OpenId))
            original.discover(site)
        }
        await(original, LoginPhase.Methods)
        compose.runOnIdle {
            assertFalse(original.begin(site, BrowserLogin.Saml))
            assertTrue(original.begin(site, BrowserLogin.OpenId))
        }
        val slot = original.accountKey
        val login = activity()
        await(login, LoginPhase.OpeningBrowser, slot)
        assertEquals(first, accounts.activeKey())
        compose.runOnIdle {
            login.browserResult("mmauth://callback?srv=https%3A%2F%2Ftest.example.invalid%2FChat&MMCSRF=test&MMAUTHTOKEN=" + "b".repeat(26))
        }
        await(login, LoginPhase.SignedIn, slot)
        assertEquals(listOf("alice", "bob"), accounts.labels().map { it.name })
        val features = checkNotNull(login.reader?.features)
        val composer = checkNotNull(features.composer)
        val draft = compose.runOnIdle { composer.open(target) }
        compose.waitUntil(5000) { !draft.value.loading }
        compose.setContent { ConfirmAccountChange(login) {} }
        compose.runOnIdle {
            val unavailable = Uri.parse("content://missing.example.invalid/upload")
            assertTrue(checkNotNull(features.attachments).add(target, listOf(unavailable), composer))
            login.switchAccount(first)
        }
        compose.onNodeWithText("Остаться").performClick()
        assertEquals(slot, accounts.activeKey())
        assertEquals(1, features.attachments!!.pending.value.size)
        compose.runOnIdle { login.switchAccount(first) }
        compose.onNodeWithText("Переключиться").performClick()
        await(login, LoginPhase.SignedIn, first)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedIn, slot)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedOut)
    }

    @Test fun legacyLoginIsAdoptedAndSameServerAccountsKeepSeparateDraftsAndFiles() = clean {
        assumeTrue(!app.getDatabasePath("chats.db").exists() && !app.accountCache("chat-media").exists())
        val first = FIRST_ACCOUNT
        SessionStore(app).save(ServerSession(site, "old-token"))
        assertEquals(listOf(first), accounts.keys())
        accounts.rememberIdentity(first, "a".repeat(26), "alice")
        val second = accounts.add(session("bob"), accounts.newKey())
        val third = accounts.add(session("alice", "$site/other"), accounts.newKey())
        assertEquals(3, accounts.keys().size)
        val appearance = app.getSharedPreferences("appearance", 0).all
        for (key in accounts.keys()) {
            val ctx = app.forAccount(key)
            assertEquals(key, ctx.applicationContext.accountKey)
            assertEquals(first, ctx.forAccount(first).accountKey)
            assertEquals(accounts.keys(), AccountStore(ctx).keys())
            ctx.getSharedPreferences("media", 0).edit().putString("test-owner", key).apply()
            cache(key) {
                val owner = checkNotNull(accounts.session(key).load()).userId
                replaceDirectory(Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Room", 1)), owner, 1))
                write(target.key, key)
                storeOutgoing(Outgoing("same-id", target, key, emptyList(), 1), moveDraft = false)
            }
            val folder = ctx.accountCache("chat-media").apply { mkdirs() }
            File(folder, "same-id").writeText(key)
        }
        assertEquals(first, accounts.add(session("alice"), accounts.newKey()))
        assertEquals(3, accounts.keys().size)
        assertEquals(first, AccountStore(app).activeKey())
        assertFalse(File(app.noBackupFilesDir, "session.v1").readText().contains("alice"))
        val login = model()
        await(login, LoginPhase.SignedIn, first)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedIn, second)
        assertNull(accounts.session(first).load())
        assertFalse(app.getDatabasePath("chats.db").exists())
        assertFalse(app.accountCache("chat-media").exists())
        assertTrue(app.getSharedPreferences("media", 0).all.isEmpty())
        for (key in listOf(second, third)) {
            assertEquals(key, app.forAccount(key).getSharedPreferences("media", 0).getString("test-owner", null))
            cache(key) {
                assertEquals(key, read(target.key))
                assertEquals(key, queued().single().text)
            }
            assertEquals(key, File(app.forAccount(key).accountCache("chat-media"), "same-id").readText())
        }
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedIn, third)
        assertTrue(app.forAccount(second).getSharedPreferences("media", 0).all.isEmpty())
        assertEquals(third, app.forAccount(third).getSharedPreferences("media", 0).getString("test-owner", null))
        assertEquals(appearance, app.getSharedPreferences("appearance", 0).all)
        assertEquals("$site/other", SERVER)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedOut)
        assertTrue(accounts.keys().isEmpty())
    }

    @Test fun failedDraftWriteKeepsReaderAndBlocksSwitchAndAddUntilRetrySucceeds() = clean {
        val first = accounts.add(session("alice"), accounts.newKey())
        val second = accounts.add(session("bob"), accounts.newKey())
        val login = model()
        await(login, LoginPhase.SignedIn, second)
        val reader = checkNotNull(login.reader)
        val composer = checkNotNull(reader.features?.composer)
        val draft = compose.runOnIdle { composer.open(target) }
        compose.waitUntil(5000) { !draft.value.loading }
        compose.setContent { ConfirmAccountChange(login) {} }
        // This channel isn't in the local directory yet. Room must refuse the write.
        compose.runOnIdle {
            composer.edit(target, "keep this")
            login.switchAccount(first)
        }
        repeat(2) { attempt ->
            if (attempt == 1) compose.runOnIdle { login.addAccount() }
            compose.waitUntil(5000) { login.draftSaveFailed }
            assertSame(reader, login.reader)
            assertEquals(second, accounts.activeKey())
            assertEquals(LoginPhase.SignedIn, login.phase.value)
            assertEquals("keep this", draft.value.text)
            compose.onNodeWithText("Понятно").performClick()
        }
        cache(second) {
            replaceDirectory(Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Room", 1)),
                checkNotNull(accounts.session(second).load()).userId, 1))
        }
        compose.runOnIdle { login.switchAccount(first) }
        await(login, LoginPhase.SignedIn, first)
        cache(second) { assertEquals("keep this", readDraft(target)?.draft?.text) }
        cache(first) { assertNull(readDraft(target)) }
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedIn, second)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedOut)
    }

    @Test fun expiredPickerTargetRestoresTheActiveAccount() = clean {
        val first = accounts.add(session("alice"), accounts.newKey())
        val second = accounts.add(session("bob"), accounts.newKey())
        val login = model()
        await(login, LoginPhase.SignedIn, second)
        val old = checkNotNull(login.reader)
        accounts.session(first).clear()
        accounts.forget(first)
        compose.runOnIdle { login.switchAccount(first) }
        compose.waitUntil(5000) { login.reader != null && login.reader !== old }
        await(login, LoginPhase.SignedIn, second)
        assertEquals(second, accounts.activeKey())
        assertFalse(login.multiple)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedOut)
    }

    @Test fun cancelAddAndExplicitShareChoiceBeforeSelectingAChat() = clean {
        val first = accounts.add(session("alice"), accounts.newKey())
        val second = accounts.add(session("bob"), accounts.newKey())
        val login = model()
        await(login, LoginPhase.SignedIn, second)
        val inbox = SharedContentInbox()
        compose.setContent {
            val phase = login.phase.collectAsState().value
            if (phase == LoginPhase.SignedIn && login.reader != null) {
                CompositionLocalProvider(LocalAccounts provides login) {
                    AppTheme { AccountOption() }
                    if (shareForAccount(login, inbox) != null) androidx.compose.material3.Text("ready-${login.accountKey}")
                }
            } else LoginRoute(login, phase) { _, _ -> error("No browser") }
        }
        compose.onNodeWithTag("accounts").performClick()
        compose.onNodeWithTag("add-account").performClick()
        await(login, LoginPhase.SignedOut)
        assertEquals(second, accounts.activeKey())
        compose.onNodeWithTag("return-account").performScrollTo().performClick()
        await(login, LoginPhase.SignedIn, second)
        compose.runOnIdle { inbox.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "shared")) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("@alice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("ready-$second").assertDoesNotExist()
        compose.onNodeWithText("@alice").performClick()
        await(login, LoginPhase.SignedIn, first)
        compose.onNodeWithText("ready-$first").assertExists()
        compose.runOnIdle { login.switchAccount(second) }
        await(login, LoginPhase.SignedIn, second)
        compose.waitUntil(5000) { inbox.pending == null }
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedIn, first)
        compose.runOnIdle { login.signOut() }
        await(login, LoginPhase.SignedOut)
    }
}
