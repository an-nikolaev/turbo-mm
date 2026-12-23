package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** README fixtures. Capture only the test composition, never the device screen or a signed-in session. */
class PublicScreenshotsTest {
    @get:Rule val compose = createComposeRule()

    private val now = LocalDate.now().atTime(10, 24).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val me = "m".repeat(26)
    private val sky = "s".repeat(26)
    private val kit = "k".repeat(26)
    private val fox = "f".repeat(26)
    private val team = Workspace("north", "Northstar")
    private val design = ChatChannel("d".repeat(26), ChannelKind.Public, "design", now,
        teamName = team.name, teamId = team.id)
    private val planning = design.copy(id = "plan", title = "trip-planning")
    private val directory = Directory(
        listOf(design, planning, design.copy(id = "ops", title = "crew", kind = ChannelKind.Private),
            design.copy(id = "news", title = "announcements"), design.copy(id = "daily", title = "daily"),
            design.copy(id = "photo", title = "photography"), design.copy(id = "cafe", title = "coffee-break"),
            ChatChannel("dm1", ChannelKind.Direct, "Sky", now, peerId = sky),
            ChatChannel("dm2", ChannelKind.Direct, "Kit", now - 60000, peerId = kit)),
        me, now, mapOf(sky to "Sky", kit to "Kit", fox to "Fox", me to "Sam"), "sam",
    )
    private val prefs = ThemePreferences().apply {
        update(Appearance(mode = ThemeMode.Light))
        setUnreadCounts(true)
    }
    private val trip = UnreadChat(planning, ChatBadge(3, 1))

    private fun capture(name: String, visibleTag: String) {
        compose.onNodeWithTag(visibleTag).assertIsDisplayed()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "public-screenshots")
        folder.mkdirs()
        File(folder, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun chats() {
        val sidebar = SidebarState(
            listOf(SidebarFolder("top", team.id, "favorites", "Favorites", "manual", false,
                listOf(design.id, planning.id, "ops"))),
            mapOf(planning.id to trip.badge, "daily" to ChatBadge(7), "dm1" to ChatBadge(2)),
        )
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalThemePreferences provides prefs) {
                Column {
                    Box(Modifier.weight(1f)) {
                        ChatScreen(ChatState(directory, directorySync = SyncState(), connected = true), {}, {}, {}, {}, {},
                            sidebar = sidebar, workspace = WorkspaceState(listOf(team), team.id,
                                mapOf(team.id to ChatBadge(3, 1))), onThreads = {}, onReactions = {},
                            reactionCount = 6, onDrafts = {}, draftCount = 2, onExtra = {}, hasTabs = true)
                    }
                    BottomTabs(MainTab.Chats, directory) {}
                }
            }
        }
        capture("chats", "channel-" + design.id)
    }

    @Test fun conversation() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) = Unit
            override suspend fun remove(key: String) = Unit
        }
        val api = AccountApi("fake") { "[]" }
        val people = PeopleReader(scope, api, TypingSender(), {})
        people.update(directory, team.id)
        val scheduled = ScheduledReader(scope, ScheduledApi("fake") { error("Offline") }, {})
        val client = OkHttpClient.Builder().addInterceptor { error("Offline") }.build()
        val attachments = AttachmentReader(scope, InstrumentationRegistry.getInstrumentation().targetContext,
            client, "fake") {}
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Offline") }, {},
            commands = SlashCommands(api, {}) { team.id })
        val reactions = ReactionReader(scope, MattermostReactions("fake") { error("Offline") }, {})
        fun line(minutes: Int, author: String, text: String) =
            ChatPost(minutes.toString().padStart(26, 'p'), design.id, author, text, now - minutes * 60000L)
        val posts = listOf(
            line(0, sky, "Perfect. See you all at the trailhead! 🌲"),
            line(3, kit, "I’ll bring the printed maps.").copy(reactions = listOf("heart:$fox", "heart:$me")),
            line(5, me, "Done! The new map is in ~trip-planning."),
            line(8, fox, "Can we add a stop at **Mirror Lake**? The view there is worth the detour.")
                .copy(replyCount = 3, following = true),
            line(13, sky, "**Trail map update**\n\nThe new route is ready for Saturday. I marked the water stops in blue and the lookout points in green.")
                .copy(reactions = listOf("tada:$me", "tada:$kit", "tada:$fox", "heart:$kit")),
        )
        posts.forEach { readMarkdown(it.text) }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalThemePreferences provides prefs,
                    LocalPeople provides people, LocalScheduled provides scheduled, LocalAttachments provides attachments,
                    LocalPrioritySupport provides { true },
                    LocalComposer provides composer, LocalReactions provides reactions, LocalReactionUser provides me) {
                    ChatScreen(ChatState(directory, design, Timeline(posts, now), SyncState(), connected = true),
                        {}, {}, {}, {}, {})
                }
            }
            compose.waitUntil(5000) { compose.onAllNodesWithTag("message-priority").fetchSemanticsNodes().isNotEmpty() }
            capture("conversation", "post-" + posts.first().id)
        } finally {
            scope.cancel()
        }
    }

    @Test fun catchUp() {
        prefs.update(Appearance(mode = ThemeMode.Dark))
        val posts = listOf(
            ChatPost("a", planning.id, sky, "**Saturday hike**\n\nMeet at the north gate at **08:30**. We’ll follow the ridge to Mirror Lake and have lunch by the water.", now - 500000),
            ChatPost("b", planning.id, kit, "I’ve printed the maps and packed a first aid kit. Who’s bringing the camera?", now - 400000),
            ChatPost("c", planning.id, fox, "I’ve got one! @sam can you bring the tripod?\n\nForecast looks great. Bring a hat and plenty of water. ☀️", now),
        )
        posts.forEach { readMarkdown(it.text) }
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalThemePreferences provides prefs) {
                AppTheme {
                    val colors = MaterialTheme.colorScheme
                    Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
                        CompactHeader("Catch up", SyncState(), now, {}, {}, "catch-up-back", "catch-up-refresh")
                        HorizontalDivider()
                        Text("Chats left · 3", Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                        CatchUpCard(trip, directory, ChatPreview(Timeline(posts), loading = false), emptySet(),
                            Modifier.weight(1f), onSkip = {}, onRead = {}, onOpen = {})
                    }
                }
            }
        }
        capture("catch-up", "catch-up-card")
    }
}
