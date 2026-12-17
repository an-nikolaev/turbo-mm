package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BotFormUiTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val channel = ChatChannel("c".repeat(26), ChannelKind.Public, "Operations", 1, teamId = "t".repeat(26))
    private val post = ChatPost("p".repeat(26), channel.id, "u".repeat(26), "Status", 1000)
    private val form = BotForm("trigger", channel.id, "https://example.org/private", "Plan",
        callback = "hidden-callback", state = "hidden-state", introduction = "Choose an owner",
        submitLabel = "Create", fields = listOf(
            BotFormField("title", "Title", "text", min = 3, max = 7),
            BotFormField("notes", "Notes", "textarea", optional = true, help = "Visible to the team"),
            BotFormField("notify", "Notify", "bool", initial = "false"),
            BotFormField("owner", "Owner", "select", initial = "me", options = listOf(
                BotOption("Myself", "me"), BotOption("Teammate", "other"))),
        ))
    private val requests = mutableListOf<Map<String, String>>()

    @After fun stop() { scope.cancel() }

    // The immediate dispatcher also exercises multiple equal rejections with no frame in between.
    private fun show(model: BotForm = form, ui: UiStrings = UiStrings.English,
        result: suspend () -> BotFormResult = { BotFormResult(BotActionResult.Success) }): BotActionReader {
        val transport = object : BotActionTransport {
            override suspend fun submit(post: ChatPost, action: BotAction, option: String?) = BotActionResult.Success
            override suspend fun perform(post: ChatPost, action: BotAction, option: String?) =
                BotActionReceipt(BotActionResult.Success, trigger = model.trigger)
        }
        val reader = BotActionReader(scope, transport, expired = {}, forms = BotFormTransport { sent, teamId, values ->
            assertEquals(model, sent)
            assertEquals(channel.teamId, teamId)
            requests.add(values)
            result()
        }, io = Dispatchers.Main.immediate)
        compose.setContent {
            MaterialTheme(colorScheme = if (ui === UiStrings.English) Day else Night) {
                CompositionLocalProvider(LocalStrings provides ui) {
                    BotResponseHost(reader, Directory(listOf(channel)), channel.id)
                }
            }
        }
        compose.runOnIdle {
            reader.submit(post, BotAction("plan", "New task"))
            reader.receive(model)
        }
        compose.onNodeWithTag("bot-form").assertIsDisplayed()
        return reader
    }

    private fun field(index: Int) = compose.onNodeWithTag("bot-form-field-$index").performScrollTo()
    private fun send() = compose.onNodeWithTag("bot-form-send")
    private fun close() = compose.onNodeWithTag("bot-form-close")

    @Test fun requiresExplicitSubmitValidatesFieldsAndDoesNotRepeatWhileBusy() {
        val reply = CompletableDeferred<BotFormResult>()
        val reader = show { reply.await() }
        compose.onNodeWithText("Action “New task”").assertExists()
        compose.onNodeWithText("Never enter passwords", substring = true).assertExists()
        listOf(form.url, form.trigger, form.callback, form.state).forEach {
            compose.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
        send().assertIsNotEnabled()
        field(0).performTextReplacement("ab")
        send().assertIsNotEnabled()
        field(0).performTextReplacement("too long")
        send().assertIsNotEnabled()
        field(0).performTextReplacement("Valid")
        field(1).performTextReplacement("one\ntwo")
        field(2).assertIsOff().performClick().assertIsOn()
        field(3).assertTextContains("Myself", substring = true).performClick()
        compose.onNodeWithText("Teammate").performClick()
        assertTrue(requests.isEmpty())
        send().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { click ->
            click()
            click()
        }
        send().assertIsNotEnabled()
        close().assertIsNotEnabled()
        assertEquals(listOf(mapOf("title" to "Valid", "notes" to "one\ntwo", "notify" to "true",
            "owner" to "other")), requests)
        reply.complete(BotFormResult(BotActionResult.Success))
        compose.waitUntil(5000) { reader.prompt.value == null }
        compose.onNodeWithTag("bot-form").assertDoesNotExist()
    }

    @Test fun repeatedImmediateRejectionKeepsInputAndAllowsCorrection() {
        val rejected = BotFormResult(BotActionResult.Rejected, "Try a new title", mapOf("title" to "Already used"))
        show { if (requests.size <= 2) rejected else BotFormResult(BotActionResult.Success) }
        field(0).performTextReplacement("First")
        repeat(2) {
            send().assertIsEnabled().performClick()
            compose.onNodeWithText("Try a new title", substring = true).assertExists()
            compose.onNodeWithText("Already used").assertExists()
            field(0).assertTextContains("First")
        }
        field(0).performTextReplacement("Second")
        compose.onNodeWithText("Already used").assertDoesNotExist()
        send().assertIsEnabled().performClick()
        compose.onNodeWithTag("bot-form").assertDoesNotExist()
        assertEquals(listOf("First", "First", "Second"), requests.map { it["title"] })
        assertEquals("", requests.last()["notes"])
        assertEquals("false", requests.last()["notify"])
        assertEquals("me", requests.last()["owner"])
    }

    @Test fun unconfirmedFormOffersCloseOnly() {
        show(ui = UiStrings.Russian) { BotFormResult(BotActionResult.Unconfirmed) }
        field(0).performTextReplacement("Valid")
        send().performClick()
        compose.onNodeWithText("Нет подтверждения", substring = true).assertExists()
        send().assertDoesNotExist()
        close().performClick()
        compose.onNodeWithTag("bot-form").assertDoesNotExist()
        assertEquals(1, requests.size)
    }

    @Test fun unsupportedFormCannotBeSubmittedAndDoesNotExposeMetadata() {
        show(form.copy(supported = false))
        compose.onNodeWithText("This form is not supported", substring = true).assertExists()
        compose.onNodeWithText(form.introduction).assertDoesNotExist()
        compose.onNodeWithTag("bot-form-field-0").assertDoesNotExist()
        send().assertDoesNotExist()
        close().performClick()
        compose.onNodeWithTag("bot-form").assertDoesNotExist()
        assertTrue(requests.isEmpty())
    }

    @Test fun cancellingTheDialogDoesNotContactTheIntegration() {
        show()
        field(0).performTextReplacement("Valid")
        close().performClick()
        compose.onNodeWithTag("bot-form").assertDoesNotExist()
        assertTrue(requests.isEmpty())
    }
}
