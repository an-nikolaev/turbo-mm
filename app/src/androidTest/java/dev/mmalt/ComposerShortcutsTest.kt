package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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

    @Test fun narrowLargeTypeComposerKeepsSendAndFormattingReachable() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val target = MessageTarget("c".repeat(26))
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No sending") }, {})
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer, LocalStrings provides UiStrings.English,
                        LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                        Box(Modifier.size(240.dp, 148.dp).consumeWindowInsets(WindowInsets.ime)) {
                            MessageInput(target.channelId)
                        }
                    }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            compose.runOnIdle { composer.edit(target, "Note") }
            val toggle = compose.onNodeWithTag("format-toggle")
            val send = compose.onNodeWithTag("send-message")
            toggle.assertContentDescriptionEquals("Formatting").performClick()
            val preview = compose.onNodeWithTag("format-preview")
                .assertContentDescriptionEquals("Preview").assertIsDisplayed().assertIsEnabled()
            fun center(tag: SemanticsNodeInteraction) = tag.fetchSemanticsNode().boundsInRoot.center
            assertEquals(center(toggle).y, center(preview).y, 1f)
            val position = center(send.assertIsDisplayed().assertIsEnabled())
            val block = compose.onNodeWithTag("format-Block").performScrollTo()
                .assertContentDescriptionEquals("Code block").assertIsDisplayed()
            assertEquals(position, center(send.assertIsDisplayed()))
            block.performClick()
            compose.runOnIdle { assertTrue(draft.value.text.contains("```")) }
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            toggle.performClick()
            compose.onNodeWithTag("message-emoji").assertIsDisplayed()
        } finally { scope.cancel() }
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
                MaterialTheme(colorScheme = Night) {
                    CompositionLocalProvider(LocalComposer provides composer, LocalScheduled provides scheduled,
                        LocalPeople provides people, LocalPrioritySupport provides supported,
                        LocalContentColor provides Color.Black, LocalStrings provides UiStrings.English) {
                        Box(Modifier.background(Night.background)) { MessageInput(target.channelId, root) }
                    }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            val field = compose.onNodeWithTag("message-input")
            val command = compose.onNodeWithTag("message-command")
            fun iconBrightness(tag: String): Float {
                val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                var brightest = 0f
                for (y in 0 until pixels.height) for (x in 0 until pixels.width)
                    brightest = maxOf(brightest, pixels[x, y].luminance())
                return brightest
            }
            for (tag in listOf("message-mention", "message-command", "message-emoji"))
                assertTrue(tag, iconBrightness(tag) > .45f)
            assertTrue(iconBrightness("message-schedule") in .04f..0.4f)
            command.performClick()
            field.assertIsFocused().assertTextContains("/").performTextClearance()
            compose.onNodeWithTag("message-mention").performClick()
            field.assertIsFocused().assertTextContains("@").performTextReplacement("Note")
            command.assertIsNotEnabled()
            val schedule = compose.onNodeWithTag("message-schedule")
            schedule.assertIsEnabled()
            assertTrue(iconBrightness("message-schedule") > .45f)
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
