package dev.mmalt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WebDraftUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun headerButtonSurfacesTheHttpStatusWithoutMisreportingAnEmptyComparison() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val directory = Directory(listOf(ChatChannel("c".repeat(26), ChannelKind.Public, "Room", 1,
            teamId = "t".repeat(26))), "m".repeat(26))
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) = error("No writes")
            override suspend fun remove(key: String) = error("No removal")
        }
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val sync = WebDrafts(scope, DraftApi(AccountApi("test") { throw ChatHttpException(501) }), composer, {})
        try {
            sync.updateDirectory(directory)
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalComposer provides composer,
                    LocalWebDrafts provides sync) {
                    DraftsScreen(rememberDrafts(directory), directory, false, {}, {}, {})
                }
            }
            compose.waitUntil(5000) { !composer.drafts.value.loading }
            val button = compose.onNodeWithTag("web-drafts").assertIsDisplayed().assertIsEnabled()
            val tab = compose.onNodeWithTag("drafts-unsent")
            assertTrue(button.fetchSemanticsNode().boundsInRoot.center.y < tab.fetchSemanticsNode().boundsInRoot.top)
            compose.onNodeWithText("On this device").assertDoesNotExist()
            button.performClick()
            compose.waitUntil(5000) { sync.state.value.issue == WebIssue.Unsupported }
            compose.onNodeWithTag("web-draft-diagnostic").assertTextContains("HTTP 501", substring = true)
            compose.onNodeWithText("No differences").assertDoesNotExist()
            compose.onNodeWithText("Update failed").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test fun evenWhenRemoteIsEmptyUploadRequiresConfirmationAndFreshRead() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val target = MessageTarget("a".repeat(26))
        val self = "m".repeat(26)
        val directory = Directory(listOf(ChatChannel(target.channelId, ChannelKind.Public, "Room", 1,
            teamId = "t".repeat(26))), self)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        val api = AccountApi("fake") { request ->
            if (request.method == "GET") {
                reads.incrementAndGet()
                "[]"
            } else {
                writes.incrementAndGet()
                """{"user_id":"$self","channel_id":"${target.channelId}","message":"Example","update_at":100}"""
            }
        }
        val sync = WebDrafts(scope, DraftApi(api), composer, {})
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    Box(Modifier.padding(40.dp)) { WebDraftControls(sync, directory, true) }
                }
            }
            val draft = compose.runOnIdle {
                sync.updateDirectory(directory)
                composer.loadDrafts(setOf(target.channelId))
                composer.open(target)
            }
            compose.waitUntil(5000) { !draft.value.loading && !composer.drafts.value.loading }
            compose.runOnIdle { composer.edit(target, "Example") }
            compose.onNodeWithTag("web-drafts").performClick()
            compose.waitUntil(5000) { sync.state.value.differences.size == 1 }
            val upload = compose.onNodeWithTag("web-upload-${target.key}")
            upload.performClick()
            compose.onNodeWithTag("web-confirm").assertIsDisplayed()
            compose.onNodeWithText(UiStrings.English.cancel).performClick()
            assertEquals(1, reads.get())
            assertEquals(0, writes.get())
            upload.performClick()
            compose.onNodeWithTag("web-confirm").performClick()
            compose.waitUntil(5000) { !sync.state.value.busy && sync.state.value.differences.isEmpty() }
            assertEquals(2, reads.get())
            assertEquals(1, writes.get())
        } finally {
            scope.cancel()
        }
    }
}
