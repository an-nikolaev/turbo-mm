package dev.mmalt

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class SupportOptionsTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = context.getSharedPreferences("test-" + UUID.randomUUID(), Context.MODE_PRIVATE)

    @Test fun staleReminderDoesNotResurfaceAfterAnOfflineUpgrade() = runBlocking<Unit> {
        prefs.edit().putBoolean("enabled", true).putString("installed", "0.30.0")
            .putString("new", "0.31.1").apply()
        val monitor = UpdateMonitor(prefs)
        try {
            monitor.checkDue(1_000) { error("offline") }
            assertNull(UpdateMonitor(prefs).available)
        } finally { prefs.edit().clear().apply() }
    }

    @Test fun upgradeKeepsOptInButChecksTheNewRepositoryWithoutWaitingForTheOldTimer() = runBlocking<Unit> {
        prefs.edit().putBoolean("enabled", true).putString("installed", "0.55.0")
            .putString("new", "0.56.0").putLong("next", 21_600_000L).apply()
        try {
            val monitor = UpdateMonitor(prefs)
            assertTrue(monitor.enabled)
            assertNull(monitor.available)
            assertEquals(0L, monitor.remaining(1_000))
            assertEquals("3.0.0", monitor.checkDue(1_000) { PublicRelease("3.0.0", "v3.0.0", 1, "0".repeat(64)) })
            assertEquals("3.0.0", UpdateMonitor(prefs).available)
        } finally { prefs.edit().clear().apply() }
    }

    @Test fun checkIsOptInThrottledAndForgettable() = runBlocking<Unit> {
        val monitor = UpdateMonitor(prefs)
        val check = suspend { PublicRelease("3.0.0", "v3.0.0", 1, "0".repeat(64)) }
        try {
            assertNull(monitor.checkDue(100) { error("Must not call GitHub") })
            assertFalse(prefs.contains("next"))
            monitor.enable(true)
            assertEquals("3.0.0", monitor.checkDue(200, check))
            val reopened = UpdateMonitor(prefs)
            assertEquals("3.0.0", reopened.available)
            assertEquals(21_599_900L, reopened.remaining(300))
            var calls = 0
            reopened.checkDue(300) { calls++; null }
            assertEquals(0, calls)
            reopened.checkDue(21_600_200) { calls++; error("offline") }
            assertEquals(1, calls)
            assertEquals(3_600_000L, reopened.remaining(21_600_200))
            assertEquals("3.0.0", reopened.available)
            reopened.checkDue(100_000_000) { reopened.enable(false); check() }
            assertFalse(UpdateMonitor(prefs).enabled)
            assertNull(UpdateMonitor(prefs).available)
            assertEquals(0L, reopened.remaining(100_000_001))
        } finally { prefs.edit().clear().apply() }
    }

    @Test fun updateDotsFollowAnAvailableReleaseAndDisappearOnCurrentVersion() {
        val monitor = UpdateMonitor(prefs)
        val identity = Directory(selfId = "u".repeat(26))
        compose.setContent {
            CompositionLocalProvider(LocalUpdates provides monitor) {
                androidx.compose.foundation.layout.Column {
                    BottomTabs(MainTab.Chats, identity) {}
                    ProfileOption("Settings", "settings", onClick = {})
                    ReleaseUpdates()
                }
            }
        }
        val dots = listOf("profile-update-dot", "settings-update-dot", "release-update-dot")
        dots.forEach { compose.onNodeWithTag(it, true).assertDoesNotExist() }
        compose.runOnIdle { monitor.checked(PublicRelease("9.0.0", "v9.0.0", 1, "0".repeat(64))) }
        dots.forEach { compose.onNodeWithTag(it, true).assertIsDisplayed() }
        compose.runOnIdle { monitor.checked(PublicRelease("0.31.1", "v0.31.1", 1, "0".repeat(64))) }
        dots.forEach { compose.onNodeWithTag(it, true).assertDoesNotExist() }
    }

    @Test fun offlineNotesAndDiagnosticsDoNotExposeChatContent() {
        val settings = ThemePreferences(prefs)
        val monitor = UpdateMonitor(prefs)
        val state = ChatState(directory = Directory(selfId = "hidden-user", username = "hidden-name"),
            selected = ChatChannel("hidden-channel", ChannelKind.Direct, "hidden-title", 0),
            timeline = Timeline(listOf(ChatPost("p","c","u","hidden-body",1)), 1))
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides settings, LocalUpdates provides monitor,
                LocalDiagnostics provides { state }, LocalStrings provides UiStrings.English) {
                MaterialTheme { SettingsPage({}) {} }
            }
        }
        compose.onNodeWithTag("whats-new").performScrollTo().performClick()
        compose.onNodeWithTag("whats-new-dialog").assertIsDisplayed()
        compose.onNode(hasText(BuildConfig.VERSION_NAME) and hasAnyAncestor(hasTestTag("whats-new-dialog")))
            .assertIsDisplayed()
        compose.onNodeWithText(UiStrings.English.close).performClick()
        compose.onNodeWithTag("auto-update-check").performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("diagnostics").performScrollTo().performClick()
        compose.onNodeWithTag("diagnostic-preview").assertTextContains("Turbo MM", substring = true)
            .assert(!hasText("hidden-", substring = true))
        prefs.edit().clear().apply()
    }

    @Test fun diagnosticSnapshotUsesOnlyCountersFlagsAndFixedStates() {
        val room = ChatChannel("private-channel", ChannelKind.Public, "private-title", 123, teamName = "private-team")
        val state = ChatState(
            directory = Directory(listOf(room), "private-person", names = mapOf("private-person" to "private-name")),
            timeline = Timeline(listOf(ChatPost("private-post", room.id, "private-person",
                "https://private.example.org/chat?token=private-token", 123))),
            pendingReads = mapOf(room.id to ChatBadge(10)),
            failedReads = setOf(room.id),
            timelineSync = SyncState(issue = SyncIssue.Offline),
        )
        val report = supportReport(context, state)
        assertFalse(report.contains("private"))
        assertTrue(report.contains("Sync directory=busy, timeline=Offline"))
        assertTrue(report.contains("Read receipts pending=1, failed=1"))
        assertEquals(9, report.lines().size)
        val withoutChat = supportReport(context, null)
        assertFalse(withoutChat.contains("Read receipts"))
        assertEquals(6, withoutChat.lines().size)
    }

    @Test fun diagnosticsFollowAccountWithoutExposingItsKeyOrUnexpectedResultText() {
        val one = context.forAccount(UUID.randomUUID().toString())
        val two = context.forAccount(UUID.randomUUID().toString())
        var active by mutableStateOf(one)
        try {
            BackgroundChecks.prefs(one).edit().putString("result", CheckResult.Quiet.name).apply()
            BackgroundChecks.prefs(two).edit().putString("result", "private-server-error").apply()
            compose.setContent {
                CompositionLocalProvider(LocalAccountContext provides active) {
                    MaterialTheme { DiagnosticDialog {} }
                }
            }
            val report = compose.onNodeWithTag("diagnostic-preview")
            report.assertTextContains("last=Quiet", substring = true)
                .assert(!hasText(one.accountKey, substring = true))
            compose.runOnIdle { active = two }
            report.assertTextContains("last=-", substring = true)
                .assert(!hasText("private-", substring = true))
                .assert(!hasText(two.accountKey, substring = true))
        } finally {
            listOf(one, two).forEach { BackgroundChecks.prefs(it).edit().clear().apply() }
        }
    }

    @Test fun threadMenuUnfollowsAndMarksTheSelectedRowWithoutOpeningIt() {
        val room = ChatChannel("c".repeat(26), ChannelKind.Public, "Chat", 1, teamId = "t".repeat(26))
        val directory = Directory(listOf(room), "u".repeat(26), 1)
        val root = "r".repeat(26)
        val viewed = java.util.concurrent.atomic.AtomicLong(10L)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val receipts = object : ReadReceipts {
            override suspend fun channel(channelId: String): Long = error("Unexpected channel read")
            override suspend fun thread(teamId: String, rootId: String, through: Long) {
                assertEquals(root, rootId)
                assertEquals(20L, through)
                viewed.set(through)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val following = java.util.concurrent.atomic.AtomicBoolean(true)
        val reader = ThreadReader(scope, ChatHttp { path, _ ->
            val cursor = viewed.get()
            val entry = """{"id":"$root","post":{"id":"$root","channel_id":"${room.id}","user_id":"${directory.selfId}","create_at":1,"message":"Topic"},"unread_replies":${if (cursor < 20) 1 else 0},"last_reply_at":20,"last_viewed_at":$cursor}"""
            when {
                !path.contains("threads?") -> entry
                following.get() -> """{"threads":[$entry]}"""
                else -> """{"threads":[]}"""
            }
        }, cache, {}, receipts = receipts, following = MattermostFollowing("fake") {
            assertEquals("DELETE", it.method)
            following.set(false)
            """{"status":"OK"}"""
        })
        try {
            compose.setContent {
                val state by reader.state.collectAsState()
                CompositionLocalProvider(LocalThreadReader provides reader) {
                    ThreadScreen(state, directory, {}, {}, { _, _ -> error("Unexpected open") }, { _, _ -> }, {})
                }
            }
            compose.runOnIdle { reader.showList(directory) }
            compose.waitUntil(5000) { reader.state.value.entries.singleOrNull()?.unread == 1 }
            val row = compose.onNodeWithTag("thread-$root")
            row.performTouchInput { longClick() }
            compose.onNodeWithTag("thread-follow").assertIsDisplayed()
            compose.onNodeWithTag("thread-mark-read").performClick()
            compose.waitUntil(5000) { reader.state.value.entries.singleOrNull()?.unread == 0 }
            assertEquals(20L, reader.state.value.entries.single().viewedAt)
            row.performTouchInput { longClick() }
            compose.onNodeWithTag("thread-follow").performClick()
            compose.waitUntil(5000) { !following.get() && reader.follows.value[root] == ThreadFollow(false) }
            row.assertDoesNotExist()
        } finally { scope.cancel() }
    }
}
