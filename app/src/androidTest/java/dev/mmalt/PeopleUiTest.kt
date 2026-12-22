package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class PeopleUiTest {
    @get:Rule val compose = createComposeRule()

    private val self = "m".repeat(26)
    private val alex = "a".repeat(26)
    private val bob = "b".repeat(26)
    private val room = "r".repeat(26)
    private val dm = "d".repeat(26)
    private val group = "g".repeat(26)
    private val team = "t".repeat(26)
    private val directory = Directory(listOf(
        ChatChannel(room, ChannelKind.Public, "Mobile", 4, teamId = team, slug = "mobile"),
        ChatChannel(dm, ChannelKind.Direct, "Alex", 3, peerId = alex),
        ChatChannel("e".repeat(26), ChannelKind.Direct, "Bob", 2, peerId = bob)),
        self, names = mapOf(alex to "Alex", bob to "Bob"))
    private val requests = CopyOnWriteArrayList<String>()
    private val profile = """{"id":"$alex","username":"alex","first_name":"Alex",
        "props":{"customStatus":{"emoji":"palm_tree","text":"On vacation","expires_at":"2099-12-20T12:00:00Z"}}}"""
    private val api = AccountApi("fake") { request ->
        val path = request.url.encodedPath.removePrefix("/api/v4")
        requests += path
        when (path) {
            "/users/$alex" -> profile
            "/users/ids" -> "[$profile]"
            "/users/autocomplete" -> """{"users":[$profile]}"""
            "/users/status/ids" -> """[{"user_id":"$alex","status":"online"}]"""
            "/channels/group" -> """{"id":"$group","type":"G"}"""
            else -> error("Unexpected test request")
        }
    }

    @Test fun myProfileRequiresConfirmationAndRespectsManagedFields() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val selfProfile = """{"id":"$self","username":"user","auth_service":"saml","position":"Managed"}"""
        val writes = mutableListOf<String>()
        val account = AccountApi("test") { request ->
            val path = request.url.encodedPath.removePrefix("/api/v4")
            if (request.method == "PUT" || request.method == "DELETE") writes += "${request.method} $path"
            when (path) {
                "/users/$self", "/users/me" -> selfProfile
                "/users/status/ids" -> """[{"user_id":"$self","status":"online"}]"""
                "/config/client" -> """{"SamlNicknameAttributeSet":"false","LdapNicknameAttributeSet":"false",
                    "SamlPositionAttributeSet":"true","LdapPositionAttributeSet":"false"}"""
                "/users/me/status/custom", "/users/$self/status" -> """{"status":"OK"}"""
                else -> error("Unexpected request")
            }
        }
        val people = PeopleReader(scope, account, TypingSender(), {}, Dispatchers.Main.immediate)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    PeopleHost(directory, team) { true }
                    Column(Modifier.padding(40.dp)) { PeopleMenuItem {} }
                }
            }
            compose.onNodeWithTag("my-profile").performClick()
            compose.onNodeWithTag("edit-profile").performScrollTo().performClick()
            compose.onNodeWithTag("profile-position").assertIsNotEnabled()
            compose.onNodeWithTag("profile-nickname").assertIsEnabled()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithTag("edit-availability").performScrollTo().performClick()
            compose.onNodeWithTag("presence-away").performScrollTo().performClick()
            compose.runOnIdle { assertTrue(writes.isEmpty()) }
            compose.onNodeWithTag("profile-confirm").performClick()
            compose.onNodeWithTag("edit-status").performScrollTo().performClick()
            compose.onNodeWithTag("status-expiry").performScrollTo().performClick()
            compose.onNodeWithText("End of this week").performScrollTo().performClick()
            compose.onNodeWithTag("status-expiry").assertTextContains("End of this week")
            compose.onNodeWithTag("status-text").performTextInput("Coffee")
            compose.onNodeWithTag("profile-confirm").performClick()
            compose.onNodeWithTag("profile-status").assertExists()
            compose.onNodeWithTag("edit-status").performScrollTo().performClick()
            compose.onNodeWithTag("status-clear").performScrollTo().performClick()
            compose.runOnIdle { people.onEvent(PeopleEvent.Profile(self, UserStatus("wave", "Changed", null))) }
            compose.onNodeWithTag("profile-confirm").performClick()
            compose.onNodeWithText("Profile changed. Reopen the editor.").assertExists()
            compose.runOnIdle { assertEquals(2, writes.size) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithTag("edit-status").performScrollTo().performClick()
            compose.onNodeWithTag("status-clear").performScrollTo().performClick()
            compose.onNodeWithTag("profile-confirm").performClick()
            compose.onNodeWithTag("profile-status").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf("PUT /users/$self/status", "PUT /users/me/status/custom",
                    "DELETE /users/me/status/custom"), writes)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun lastOnlineRequiresServerOptInAndSharesTheComposerConfig() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (config in listOf("{}", """{"EnableLastActiveTime":"false"}""", """{"EnableLastActiveTime":true}""")) {
            requests.clear()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests += chain.request().url.encodedPath
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("Synthetic").body(config.toResponseBody()).build()
            }.build()
            val media = ChatMedia(context, client, "test-only") {}
            try {
                media.supportsPriority()
                assertEquals(config.contains("true"), media.allowsLastActiveTime())
                assertEquals(listOf("/api/v4/config/client"), requests.toList())
            } finally { media.close() }
        }
    }

    @Test fun mentionProfileShowsLastOnlineAndHidesItOnPresenceOrPrivacyChanges() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val at = System.currentTimeMillis() - 5 * 60_000L
        val account = AccountApi("fake") { request ->
            val path = request.url.encodedPath.removePrefix("/api/v4")
            requests += path
            when (path) {
                "/users/username/alex" -> profile
                "/users/status/ids" -> """[{"user_id":"$alex","status":"away","last_activity_at":$at}]"""
                else -> error("Unexpected request")
            }
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            requests += path
            val config = path == "/api/v4/config/client"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (config) 200 else 404).message("Synthetic")
                .body((if (config) """{"EnableLastActiveTime":"true"}""" else "").toResponseBody()).build()
        }.build()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val media = ChatMedia(context, client, "test-only") {}
        val people = PeopleReader(scope, account, TypingSender(), {})
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalMedia provides media, LocalStrings provides UiStrings.English) {
                    PeopleHost(directory, team) { true }
                }
            }
            compose.runOnIdle { people.mention("alex") }
            val label = compose.onNodeWithTag("profile-last-online")
            fun awaitLabel() = compose.waitUntil(5000) {
                compose.onAllNodesWithTag("profile-last-online").fetchSemanticsNodes().isNotEmpty()
            }
            awaitLabel()
            label.assertIsDisplayed().assertTextEquals("Last online 5 minutes ago")
            compose.onNodeWithText("Away").assertIsDisplayed()
            compose.onNodeWithText("On vacation").assertIsDisplayed()
            compose.runOnIdle { people.onEvent(PeopleEvent.Status(alex, Presence.Online)) }
            label.assertDoesNotExist()
            compose.runOnIdle { people.onEvent(PeopleEvent.Status(alex, Presence.Offline, at)) }
            awaitLabel()
            compose.runOnIdle { people.onEvent(PeopleEvent.Profile(alex, null, showLastActive = false)) }
            label.assertDoesNotExist()
            assertEquals(1, requests.count { it == "/users/username/alex" })
            assertFalse(requests.contains("/users/$alex"))
            assertEquals(1, requests.count { it == "/api/v4/config/client" })
            assertEquals(1, requests.count { it == "/users/status/ids" })
        } finally {
            scope.cancel()
            media.close()
        }
    }

    @Test fun profilePhotoOpensFullScreenAndReturnsToTheSamePerson() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, api, TypingSender(), {})
        val instrument = InstrumentationRegistry.getInstrumentation()
        val image = instrument.context.assets.open("preview.gif").use { it.readBytes() }
        val photos = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            photos += request.url.encodedPath
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("Synthetic").body(image.toResponseBody()).build()
        }.build()
        ChatMedia.clear(instrument.targetContext)
        val media = ChatMedia(instrument.targetContext, client, "fake") { error("Unexpected expiry") }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalMedia provides media, LocalStrings provides UiStrings.English) {
                    PeopleHost(directory, team) { error("Unexpected chat open") }
                    PersonAvatar(alex, "Alex")
                }
            }
            compose.onNodeWithTag("profile-photo").assertDoesNotExist()
            compose.onNodeWithTag("profile-$alex").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("profile-photo").fetchSemanticsNodes().isNotEmpty() }
            val photo = compose.onNodeWithTag("profile-photo")
            val size = photo.getUnclippedBoundsInRoot()
            photo.performClick()
            val viewer = compose.onNodeWithTag("media-viewer").assertIsDisplayed()
            val bounds = viewer.getUnclippedBoundsInRoot()
            assertTrue(bounds.right - bounds.left > (size.right - size.left) * 2)
            assertTrue(bounds.bottom - bounds.top > (size.bottom - size.top) * 2)
            compose.onNodeWithTag("gallery").assertDoesNotExist()
            compose.onNode(hasText("Close") and hasAnyAncestor(hasTestTag("media-viewer"))).performClick()
            viewer.assertDoesNotExist()
            compose.onNodeWithText("@alex").assertIsDisplayed()
            photo.performClick()
            viewer.performTouchInput { swipeDown() }
            viewer.assertDoesNotExist()
            compose.onNodeWithText("@alex").assertIsDisplayed()
            assertEquals(listOf("/api/v4/users/$alex/image"), photos.toList())
            assertFalse(requests.contains("/channels/direct"))
        } finally {
            scope.cancel()
            media.close()
            ChatMedia.clear(instrument.targetContext)
        }
    }

    @Test fun profileOpensExistingDirectAndOnlyExplicitConfirmationCreatesGroup() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, api, TypingSender(), {})
        val open = CopyOnWriteArrayList<String>()
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    PeopleHost(directory, team) { open += it; true }
                    Column(Modifier.padding(40.dp)) {
                        PersonAvatar(alex, "Alex")
                        PeopleMenuItem {}
                    }
                }
            }
            compose.onNodeWithTag("profile-$alex").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithText("@alex").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("profile-photo").assertDoesNotExist()
            compose.onNodeWithText("On vacation").assertIsDisplayed()
            compose.onNodeWithTag("edit-profile").assertDoesNotExist()
            compose.onNodeWithText("Until ", substring = true).assertIsDisplayed()
            compose.onNodeWithTag("start-conversation").performClick()
            compose.waitUntil(5000) { open.contains(dm) }
            assertFalse(requests.contains("/channels/direct"))
            compose.onNodeWithTag("new-chat").performClick()
            compose.onNodeWithTag("peer-$alex").performClick()
            compose.onNodeWithTag("peer-$bob").performClick()
            assertFalse(requests.contains("/channels/group"))
            compose.onNodeWithTag("start-conversation").performClick()
            compose.waitUntil(5000) { open.contains(group) }
            assertEquals(listOf(dm, group), open.toList())
            assertEquals(1, requests.count { it == "/channels/group" })
        } finally {
            scope.cancel()
        }
    }

    @Test fun directRowOwnsTheAvatarAndTheBeginningOfTheName() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, api, TypingSender(), {})
        val taps = mutableListOf<String>()
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    ChatScreen(ChatState(directory = directory), { taps += it.id }, {}, {}, {}, {},
                        onMarkRead = { error("Unexpected mark") })
                }
            }
            val row = compose.onNodeWithTag("channel-$dm")
            val title = compose.onNodeWithText("Alex", useUnmergedTree = true)
            val avatar = with(compose.density) { 30.dp.toPx() }
            title.performTouchInput { click(centerLeft.copy(x = 1f)) }
            row.performTouchInput { click(center.copy(x = avatar)) }
            row.performTouchInput { longClick(center.copy(x = avatar)) }
            compose.onNodeWithTag("mark-read").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(dm, dm), taps)
                assertNull(people.dialog)
            }
        } finally { scope.cancel() }
    }

    @Test fun customStatusAppearsBesideDirectNameAndMessageAuthorAndSelfShowsAsYou() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, api, TypingSender(), {})
        val first = ChatPost("p".repeat(26), dm, alex, "hello", 1_700_000_000_000L)
        val reply = first.copy(id = "q".repeat(26), userId = self, text = "hi", createdAt = first.createdAt + 1000)
        var selected by mutableStateOf<ChatChannel?>(null)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    PeopleHost(directory, team) { true }
                    ChatScreen(
                        ChatState(directory, selected, Timeline(listOf(reply, first), reply.createdAt,
                            names = mapOf(self to "My full name")), directorySync = SyncState()),
                        { selected = it }, {}, {}, {}, {},
                    )
                }
            }
            fun awaitStatus(row: String) {
                val matcher = hasTestTag("custom-status-$alex") and hasAnyAncestor(hasTestTag(row))
                compose.waitUntil(5000) { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(matcher, useUnmergedTree = true).assertContentDescriptionEquals("On vacation")
            }
            awaitStatus("channel-$dm")
            compose.onNodeWithTag("channel-$dm").performClick()
            awaitStatus("message-body-${first.id}")
            compose.onNodeWithText("You").assertIsDisplayed()
            compose.onNodeWithText("My full name").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test fun composerSuggestsMembersAndLocalChannelsAndShowsTyping() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, api, TypingSender(), {})
        val target = MessageTarget(room)
        var text by mutableStateOf(TextFieldValue("~mo", TextRange(3)))
        try {
            people.update(directory, team)
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    Column(Modifier.padding(40.dp)) {
                        TypingIndicator(target)
                        PeopleSuggestions(room, text) { text = it }
                    }
                }
            }
            compose.onNodeWithTag("suggest-~mobile").performClick()
            compose.runOnIdle {
                assertEquals("~mobile ", text.text)
                text = TextFieldValue("@al", TextRange(3))
                people.onEvent(PeopleEvent.Typing(alex, target, true))
            }
            compose.onNodeWithTag("typing").assertTextContains("Alex is typing…")
            compose.waitUntil(5000) { compose.onAllNodesWithTag("suggest-@alex").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("suggest-@alex").performClick()
            compose.runOnIdle {
                assertEquals("@alex ", text.text)
                people.onEvent(PeopleEvent.Typing(alex, target, false))
            }
            compose.onNodeWithTag("typing").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }
}
