package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class BotCardActionsUiTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = CopyOnWriteArrayList<Pair<String, String?>>()
    private val self = "s".repeat(26)
    private val peer = "u".repeat(26)
    private val channel = ChatChannel("c".repeat(26), ChannelKind.Public, "Operations", 1,
        teamId = "t".repeat(26), teamName = "Example")
    private val postId = "p".repeat(26)
    private var content by mutableStateOf("")
    private val destination = channel.copy(id = "a".repeat(26), title = "Alerts", kind = ChannelKind.Private)
    private val direct = ChatChannel("d".repeat(26), ChannelKind.Direct, "Alice", 1, peerId = peer)
    private var directory by mutableStateOf(Directory(listOf(channel, destination, direct,
        channel.copy(id = "b".repeat(26), teamId = "q".repeat(26), title = "Elsewhere")), self, 1))

    @After fun stop() { scope.cancel() }

    private fun action(id: String) = compose.onNodeWithTag("bot-action-$postId-$id")
    private fun confirm() = compose.onNodeWithTag("bot-action-confirm")
    private fun awaitStatus(text: String) {
        compose.waitUntil(5000) {
            compose.onAllNodes(hasTestTag("bot-action-status-$postId") and hasText(text, substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun show(vararg actions: BotAction, ui: UiStrings = UiStrings.English,
        result: suspend () -> BotActionResult = { BotActionResult.Success }) {
        val reader = BotActionReader(scope, BotActionTransport { post, action, option ->
            assertEquals(postId, post.id)
            requests += action.id to option
            result()
        }, expired = {})
        val card = JSONObject().put("actions", JSONArray(actions.map { it.encode() }))
        val post = JSONObject().put("create_at", 1000L).put("user_id", peer)
            .put("props", JSONObject().put("attachments", JSONArray().put(card))).toPost(postId, channel.id)
        compose.setContent {
            MaterialTheme(colorScheme = if (ui === UiStrings.English) Day else Night) {
                CompositionLocalProvider(LocalBotActions provides reader, LocalBotDirectory provides directory,
                    LocalStrings provides ui) {
                    Column(Modifier.safeDrawingPadding()) { BotCards(post.copy(text = content)) }
                }
            }
        }
    }

    @Test fun buttonRequiresConfirmationAndDoubleTapOnlyIssuesOneRequest() {
        val reply = CompletableDeferred<BotActionResult>()
        show(BotAction("go", "Run", "primary"), BotAction("stop", "Stop", "danger"),
            BotAction("off", "Locked", disabled = true)) { reply.await() }
        action("off").assertIsNotEnabled()
        action("go").performClick()
        compose.onNodeWithText("Operations · Example").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(requests.isEmpty())
        action("go").performClick()
        confirm().performSemanticsAction(SemanticsActions.OnClick) { click ->
            click()
            click()
        }
        compose.waitUntil(5000) { requests.isNotEmpty() }
        assertEquals(listOf("go" to null), requests.toList())
        action("go").assertIsNotEnabled()
        action("stop").assertIsNotEnabled()
        reply.complete(BotActionResult.Success)
        awaitStatus("Server accepted the action")
        action("stop").assertIsEnabled()
        action("off").assertIsNotEnabled()
    }

    @Test fun fixedSelectShowsDefaultAndSendsValueOnlyAfterConfirmation() {
        show(BotAction("level", "Приоритет", "warning", listOf(BotOption("Средний", "normal"),
            BotOption("Высокий", "high")), select = true, defaultOption = "normal"),
            ui = UiStrings.Russian) { BotActionResult.Unconfirmed }
        action("level").assertTextContains("Приоритет · Средний").performClick()
        compose.onNodeWithText("Высокий").performClick()
        compose.onNodeWithText("Выполнить действие бота?").assertIsDisplayed()
        assertTrue(requests.isEmpty())
        confirm().performClick()
        awaitStatus("Нет подтверждения")
        assertEquals(listOf("level" to "high"), requests.toList())
    }

    @Test fun editingThePostInvalidatesAnOpenConfirmation() {
        show(BotAction("go", "Go"))
        action("go").performClick()
        confirm().assertIsEnabled()
        compose.runOnIdle { content = "Changed instructions" }
        confirm().assertDoesNotExist()
        assertTrue(requests.isEmpty())
    }

    @Test fun channelSelectorFiltersByTeamAndDirectoryChangesInvalidateSelection() {
        show(BotAction("target", "Channel", select = true, dataSource = "channels"))
        action("target").performClick()
        compose.onNodeWithText("Elsewhere", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithTag("bot-action-filter").performTextInput("alert")
        compose.onNodeWithText("Operations · Example").assertDoesNotExist()
        compose.onNodeWithText("Alerts · Example").performClick()
        compose.runOnIdle { directory = directory.copy(channels = listOf(channel)) }
        confirm().assertIsNotEnabled()
        compose.onNodeWithText("This option is no longer available").assertIsDisplayed()
        assertTrue(requests.isEmpty())
    }

    @Test fun userSelectorIncludesSelfAndCachedPeersAndOfflineDoesNotAutoRetry() {
        show(BotAction("assignee", "Assign", select = true, dataSource = "users")) { BotActionResult.Offline }
        action("assignee").performClick()
        compose.onNodeWithText("You").assertIsDisplayed()
        compose.onNodeWithTag("bot-action-filter").performTextInput("ali")
        compose.onNodeWithText("Alice").performClick()
        assertTrue(requests.isEmpty())
        confirm().performClick()
        awaitStatus("Offline. Action not sent.")
        compose.mainClock.advanceTimeBy(5000)
        assertEquals(listOf("assignee" to peer), requests.toList())
    }

    @Test fun copyFallsBackToCardTextAndExcludesPrivateActionData() {
        val action = BotAction("choose", "Assign", select = true, options = listOf(BotOption("Team", "secret")))
            .encode().put("integration", JSONObject().put("url", "https://example.org/private"))
        val card = JSONObject().put("title", "Job").put("text", "Done").put("actions", JSONArray().put(action))
        val post = ChatPost(postId, channel.id, peer, "", 1, cardsJson = JSONArray().put(card).toString())
        assertEquals("Job\nDone", post.copyableText())
        assertEquals("Intro", post.copy(text = "Intro").copyableText())
        assertEquals("", post.copy(caption = PostCaption.Disappearing).copyableText())
        assertEquals("", post.copy(deleted = true).copyableText())
    }
}
