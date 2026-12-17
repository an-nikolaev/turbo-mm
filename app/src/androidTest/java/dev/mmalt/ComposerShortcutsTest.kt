package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ComposerShortcutsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mentionInTheMiddleDoesNotConsumeTheNextWord() {
        val field = TextFieldValue("alphaomega", TextRange(5)).insertMention()
        assertEquals("alpha @ omega", field.text)
        val token = checkNotNull(peoplePrefix(field))
        assertEquals("", token.query)
        assertEquals("alpha @alex omega", token.replace(field.text, "alex").text)
        assertEquals("a @ b", TextFieldValue("a old b", TextRange(5, 2)).insertMention().text)
    }

    @Test fun toolbarInsertsTokensAndHonoursServerCapabilityAndThreadBoundary() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val api = AccountApi("fake") { request ->
            when (request.url.encodedPath.removePrefix("/api/v4")) {
                "/users/autocomplete" -> """{"users":[]}"""
                else -> "[]"
            }
        }
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val target = MessageTarget("c".repeat(26))
        val people = PeopleReader(scope, api, TypingSender(), {})
        val scheduled = ScheduledReader(scope, ScheduledApi("fake") { error("No sending") }, {})
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No sending") }, {},
            commands = SlashCommands(api, {}) { "t".repeat(26) })
        var root by mutableStateOf("")
        val supported: suspend () -> Boolean = { true }
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer, LocalScheduled provides scheduled,
                        LocalPeople provides people, LocalPrioritySupport provides supported,
                        LocalStrings provides UiStrings.English) { MessageInput(target.channelId, root) }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            val field = compose.onNodeWithTag("message-input")
            val command = compose.onNodeWithTag("message-command")
            command.performClick()
            field.assertIsFocused().assertTextContains("/").performTextClearance()
            compose.onNodeWithTag("message-mention").performClick()
            field.assertIsFocused().assertTextContains("@").performTextReplacement("Note")
            command.assertIsNotEnabled()
            val schedule = compose.onNodeWithTag("message-schedule")
            schedule.assertIsEnabled()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("message-priority").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-priority").performClick()
            compose.onNodeWithTag("priority-Urgent").performClick()
            compose.onNodeWithTag("priority-label").assertTextContains("Urgent")
            schedule.assertIsNotEnabled()
            compose.onNodeWithTag("clear-priority").performClick()
            schedule.assertIsEnabled().performClick()
            compose.onNodeWithText("Custom date and time…").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle { root = "r".repeat(26) }
            compose.onNodeWithTag("message-priority").assertDoesNotExist()
        } finally { scope.cancel() }
    }
}
