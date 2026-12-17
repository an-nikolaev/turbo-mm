package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.Request
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ChannelManagementUiTest {
    @get:Rule val compose = createComposeRule()
    private val team = "t".repeat(26)
    private val user = "u".repeat(26)
    private val room = "r".repeat(26)
    private val other = "o".repeat(26)
    private val channel = ChatChannel(room, ChannelKind.Public, "Room", 1, teamId = team)
    private val directory = Directory(listOf(channel), user, 1)
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val cache = object : FeatureCache {
        override suspend fun read(key: String): String? = null
        override suspend fun write(key: String, data: String) = Unit
        override suspend fun remove(key: String) = Unit
    }
    private var categories = """{"categories":[{"id":"favorite","type":"favorites","channel_ids":[]},
        {"id":"work","type":"custom","display_name":"Work","channel_ids":[]},
        {"id":"normal","type":"channels","channel_ids":["$room"]}]}"""
    private val sidebar = SidebarReader(scope, ChatHttp { url, _ ->
        if (url.endsWith("/categories")) categories else "[]"
    }, cache, {}, Dispatchers.Main.immediate)
    private val writes = mutableListOf<String>()
    private var opened = ""
    private var followed: ChatLink? = null
    private var invited = false
    private val alerts = JSONObject()
    private val manager = ChannelManager(scope, AccountApi("test") { request: Request ->
        val path = request.url.encodedPath.removePrefix("/api/v4")
        val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
        if (request.method != "GET" && !path.endsWith("/search")) writes += path
        when {
            path == "/teams/$team/channels" -> "[]"
            path == "/teams/$team/channels/search" ->
                """[{"id":"$other","team_id":"$team","name":"test","type":"O","display_name":"Test room"}]"""
            path == "/channels/$other/members" -> body
            path == "/channels/$room/members/$user" && request.method == "DELETE" -> """{"status":"OK"}"""
            path == "/channels/$room/members/$user" -> """{"user_id":"$user","channel_id":"$room","notify_props":$alerts}"""
            path.endsWith("/notify_props") -> {
                val patch = JSONObject(body)
                patch.keys().forEach { alerts.put(it, patch.getString(it)) }
                """{"status":"OK"}"""
            }
            path == "/channels/$room/members" && request.method == "POST" -> {
                assertEquals(other, JSONObject(body).getString("user_id"))
                invited = true
                body
            }
            path == "/channels/$room/members/$other" && request.method == "DELETE" -> {
                invited = false
                """{"status":"OK"}"""
            }
            path.endsWith("/categories/order") -> {
                categories = JSONObject(categories).put("order", org.json.JSONArray(body)).toString()
                body
            }
            path.endsWith("/categories/work") -> {
                val data = JSONObject(categories)
                data.getJSONArray("categories").put(1, JSONObject(body))
                categories = data.toString()
                body
            }
            path.endsWith("/categories") -> {
                if (request.method == "PUT") {
                    val data = JSONObject(categories)
                    val changes = org.json.JSONArray(body)
                    data.getJSONArray("categories").put(2, changes.getJSONObject(0)).put(1, changes.getJSONObject(1))
                    categories = data.toString()
                }
                categories
            }
            path == "/users/search" -> {
                val params = JSONObject(body)
                if (params.optString("not_in_channel_id") == room && !invited ||
                    params.optString("in_channel_id") == room && invited)
                    """[{"id":"$other","username":"alex"}]""" else "[]"
            }
            path == "/users" -> if (invited) """[{"id":"$user","username":"test"},{"id":"$other","username":"alex"}]"""
                else """[{"id":"$user","username":"test"}]"""
            path == "/channels/$room" || path == "/channels/$room/patch" -> {
                val header = if (request.method == "GET") "Original" else JSONObject(body).getString("header")
                """{"id":"$room","team_id":"$team","type":"O","header":"$header","purpose":"For testing"}"""
            }
            path == "/channels/$room/pinned" -> """{"order":["$other"],"posts":{"$other":
                {"id":"$other","channel_id":"$room","message":"Pinned note","create_at":2}}}"""
            path == "/teams/$team/files/search" -> """{"order":["$other","$team"],"file_infos":{"$other":
                {"id":"$other","channel_id":"$room","post_id":"$team","name":"test.pdf"},
                "$team":{"id":"$team","channel_id":"$room","name":"shot.jpg"}}}"""
            else -> error("Unexpected route $path")
        }
    }, sidebar, {}, Dispatchers.Main.immediate)

    @After fun finish() { scope.cancel() }

    private fun show(row: ChatChannel = channel, ui: UiStrings = UiStrings.English, extra: List<ChatChannel> = emptyList()) {
        val data = directory.copy(channels = listOf(row) + extra)
        compose.runOnIdle { sidebar.refresh(data) }
        compose.setContent {
            CompositionLocalProvider(LocalChannelManager provides manager, LocalStrings provides ui,
                LocalChatLink provides { followed = it }) {
                val state by sidebar.state.collectAsStateWithLifecycle()
                ChannelManagementHost(data, team) { opened = it; true }
                ChatScreen(ChatState(data, directorySync = SyncState()), {}, {}, {}, {}, {},
                    sidebar = state, onMarkRead = { error("Unexpected channel view") })
            }
        }
    }

    @Test fun leaveRequiresConfirmationFromMenuAndInfo() {
        show(channel.copy(slug = "room"))
        val row = compose.onNodeWithTag("channel-$room")
        row.performTouchInput { longClick() }
        compose.onNodeWithTag("channel-leave").performClick()
        compose.onNodeWithText("Leave channel?").assertIsDisplayed()
        compose.onNodeWithText("Drafts and queued messages", substring = true).assertIsDisplayed()
        compose.onNodeWithText("invitation", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        row.performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("channel-info-leave").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithTag("confirm-channel-leave").assertIsDisplayed().performClick()
        compose.onNodeWithTag("confirm-channel-leave").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("/channels/$room/members/$user"), writes) }
    }

    @Test fun privateChannelWarnsAboutRejoiningAndCancelKeepsInfoOpen() {
        show(channel.copy(kind = ChannelKind.Private, slug = "private"), UiStrings.Russian)
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("channel-info-leave").assertTextContains("Выйти из канала").performClick()
        compose.onNodeWithText("понадобится приглашение", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Черновики и очередь", substring = true).assertExists()
        compose.onNodeWithText(UiStrings.Russian.cancel).performClick()
        compose.onNodeWithTag("channel-info-leave").assertIsDisplayed()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test fun defaultChannelDoesNotOfferLeaveInMenuOrInfo() {
        show(channel.copy(slug = "town-square"))
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-leave").assertDoesNotExist()
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("channel-panel").assertIsDisplayed()
        compose.onNodeWithTag("channel-info-leave").assertDoesNotExist()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test fun joinNeedsConfirmationAndOpensOnlyTheChosenPublicRoom() {
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("browse-channels").performClick()
        compose.onNodeWithTag("browse-query").performTextInput("test")
        // The debounce runs on the injected network dispatcher, outside the Compose frame clock.
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("browse-$other").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("browse-$other").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithTag("browse-$other").performClick()
        compose.onNodeWithTag("confirm-channel-join").performClick()
        compose.onNodeWithTag("channel-panel").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(other, opened)
            assertEquals(listOf("/channels/$other/members"), writes)
        }
    }

    @Test fun muteAndMoveUpdateTheSidebarWithoutOpeningTheChannel() {
        show()
        val row = compose.onNodeWithTag("channel-$room")
        row.performTouchInput { longClick() }
        compose.onNodeWithTag("channel-favorite").assertIsEnabled()
        compose.onNodeWithTag("channel-mute").performClick()
        row.assert(hasStateDescription(UiStrings.English.muted))
        row.performTouchInput { longClick() }
        compose.onNodeWithTag("channel-mute").assertTextContains("Unmute")
        compose.onNodeWithTag("channel-move").performClick()
        compose.onNodeWithTag("folder-$team:normal").assertIsNotEnabled()
        compose.onNodeWithTag("folder-$team:work").performClick()
        compose.onNodeWithTag("section-$team:work").assertTextContains("Work")
        compose.onNodeWithTag("section-$team:normal").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("/channels/$room/members/$user/notify_props", "/users/me/teams/$team/channels/categories"), writes)
            assertEquals("", opened)
        }
    }

    @Test fun channelAboutNeedsExplicitSaveAndRendersServerConfirmation() {
        show()
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("channel-tab-3").performClick()
        compose.onNodeWithText("Original").assertExists()
        compose.onNodeWithTag("channel-edit-details").performClick()
        compose.onNodeWithTag("channel-save-details").assertIsNotEnabled()
        compose.onNodeWithTag("channel-edit-header").performTextReplacement("Changed")
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithTag("channel-edit-details").performClick()
        compose.onNodeWithTag("channel-edit-header").performTextReplacement("Saved")
        compose.onNodeWithTag("channel-save-details").performClick()
        compose.onNodeWithText("Saved").assertExists()
        compose.runOnIdle { assertEquals(listOf("/channels/$room/patch"), writes) }
    }

    @Test fun infoTabsLoadOnDemandAndPinnedPostsUseInternalNavigation() {
        show()
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithText("@test").assertIsDisplayed()
        compose.onNodeWithTag("copy-member-$user").assertContentDescriptionEquals("Copy @test").assertHasClickAction()
        compose.onNodeWithTag("channel-tab-2").performClick()
        compose.onNodeWithText("test.pdf").assertIsDisplayed()
        compose.onNodeWithTag("channel-tab-1").performClick()
        compose.onNodeWithTag("pin-$other").performClick()
        compose.onNodeWithTag("channel-panel").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(ChatLink.Post(other), followed)
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun switchingToPhotosFiltersTheFileListAndAnOriginalOpensInsideTheApp() {
        show()
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("channel-tab-2").performClick()
        compose.onNodeWithText("test.pdf").assertIsDisplayed()
        compose.onNodeWithTag("library-photos").performClick()
        compose.onNodeWithText("test.pdf").assertDoesNotExist()
        // The fixture has no media client. The gallery keeps the attachment name as a fallback.
        compose.onNodeWithText("shot.jpg").assertIsDisplayed()
        compose.onNodeWithTag("library-all").performClick()
        compose.onNodeWithTag("file-post-$other").performClick()
        compose.runOnIdle {
            assertEquals(ChatLink.Post(team), followed)
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun notificationDialogOnlyWritesOnSaveAndKeepsOtherSettings() {
        alerts.put("desktop", "all")
        show()
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("channel-notifications").performClick()
        compose.onNodeWithTag("channel-save-notifications").assertIsNotEnabled()
        compose.onNodeWithTag("channel-level-mark_unread").performScrollTo().performClick()
        compose.onNodeWithTag("channel-level-mark_unread-mention").performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithTag("channel-save-notifications").assertIsEnabled().performClick()
        compose.onNodeWithTag("channel-save-notifications").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("/channels/$room/members/$user/notify_props"), writes)
            assertEquals("mention", alerts.getString("mark_unread"))
            assertEquals("all", alerts.getString("desktop"))
        }
    }

    @Test fun changingAnotherMembersAccessAlwaysRequiresConfirmation() {
        show(channel.copy(slug = "room"))
        compose.onNodeWithTag("channel-$room").performTouchInput { longClick() }
        compose.onNodeWithTag("channel-info").performClick()
        compose.onNodeWithTag("change-member-$user").assertDoesNotExist()
        compose.onNodeWithTag("invite-mode").performClick()
        compose.onNodeWithTag("member-search").performTextInput("@alex")
        val target = "change-member-$other"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(target).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(target).performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithTag("confirm-member-change").performClick()
        compose.onNodeWithTag("copy-member-$other").assertIsDisplayed()
        compose.onNodeWithTag("member-search").performTextInput("alex")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(target).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(target).performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("/channels/$room/members"), writes) }
        compose.onNodeWithTag(target).performClick()
        compose.onNodeWithTag("confirm-member-change").performClick()
        compose.runOnIdle {
            assertEquals(listOf("/channels/$room/members", "/channels/$room/members/$other"), writes)
            assertFalse(invited)
        }
    }

    @Test fun emptyFoldersCanBeManagedAndCancelingChangesIsReadOnly() {
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithTag("manage-folders").performScrollTo().performClick()
        compose.onNodeWithTag("create-folder").performClick()
        compose.onNodeWithTag("save-folder").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("folder-$team:work").performClick()
        compose.onNodeWithTag("folder-title").assertTextContains("Work")
        compose.onNodeWithTag("delete-folder").performClick()
        compose.onNodeWithTag("confirm-delete-folder").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("close-channel-panel").performClick()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test fun reorderFoldersAndChatsOnlyWritesOnSave() {
        val rows = JSONObject(categories).put("order", org.json.JSONArray(listOf("favorite", "work", "normal")))
        rows.getJSONArray("categories").getJSONObject(1)
            .put("sorting", "manual").put("channel_ids", org.json.JSONArray(listOf(room, other)))
        rows.getJSONArray("categories").getJSONObject(2).put("channel_ids", org.json.JSONArray())
        categories = rows.toString()
        show(extra = listOf(channel.copy(id = other, title = "Other")))
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("folder-shortcut").performClick()
        compose.onNodeWithTag("folder-order").performClick()
        compose.onNodeWithTag("order-up-$team:work").assertIsNotEnabled()
        compose.onNodeWithTag("order-down-$team:work").performClick()
        compose.onNodeWithTag("order-down-$team:work").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithTag("save-order").performClick()
        compose.onNodeWithTag("order-chats-$team:work").performClick()
        compose.onNodeWithTag("order-up-$other").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("order-chats-$team:work").performClick()
        compose.onNodeWithTag("save-order").assertIsNotEnabled()
        compose.onNodeWithTag("order-up-$other").performClick()
        compose.onNodeWithTag("save-order").performClick()
        compose.runOnIdle {
            val path = "/users/me/teams/$team/channels/categories"
            assertEquals(listOf("$path/order", "$path/work"), writes)
            val folders = sidebar.state.value.folders
            assertEquals(listOf("favorite", "normal", "work"), folders.map { it.id.substringAfter(':') })
            assertEquals(listOf(other, room), folders.last().channels)
        }
    }
}
