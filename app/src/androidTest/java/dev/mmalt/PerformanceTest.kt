package dev.mmalt

import android.os.Bundle
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** UI-only trend sample. No network or disk I/O, and no hardware-dependent pass threshold. */
class PerformanceTest {
    @get:Rule val compose = createComposeRule()
    private data class Switch(val id: String?, val start: Long)

    @Test fun logLayoutCost() {
        lateinit var measurer: TextMeasurer
        compose.setContent { measurer = rememberTextMeasurer(cacheSize = 0) }
        val full = "A synthetic log entry with a timestamp and a module name.\n".repeat(1100)
        val prefix = full.foldPrefix()
        val limits = Constraints(maxWidth = 900)
        fun sample(text: String) = compose.runOnIdle {
            val start = elapsedRealtimeNanos()
            val result = measurer.measure(text, constraints = limits, skipCache = true)
            check(result.lineCount > 10)
            elapsedRealtimeNanos() - start
        }
        val pairs = List(13) { sample(full) to sample(prefix) }.drop(2)
        val before = pairs.map { it.first }.sorted()[5] / 1_000_000.0
        val after = pairs.map { it.second }.sorted()[5] / 1_000_000.0
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "Log text layout p50 ms (n=11, width=900px, ${full.length} chars) full=$before prefix=$after\n")
        })
    }

    @Test fun cachedNavigationAndHistoryScroll() = benchmark(false)
    @Test fun cachedInteractiveCards() = benchmark(true)
    @Test fun cachedPermalinks() = benchmark(false, links = true)

    private fun benchmark(cards: Boolean, links: Boolean = false) {
        val now = 1_700_000_000_000L
        val channels = List(600) { ChatChannel("room$it", ChannelKind.Public, "Project $it", now - it) }
        val list = ChatState(directory = Directory(channels, "me", now), directorySync = SyncState())
        val linked = ChatPost("p".repeat(26), "room1", "peer", "Latest **design** with the new icon.", now)
        val previews = if (links) PostPreviews { flowOf(PostPreview(linked, "Alex")) } else null
        val sidebar = SidebarState(badges = channels.mapIndexed { i, channel ->
            // The two benchmark targets must stay above the muted group.
            channel.id to ChatBadge((i % 6).toLong(), muted = i % 7 == 3)
        }.toMap())
        val chats = channels.take(2).associate { channel ->
            val posts = List(150) { i ->
                val notification = if (cards) """[{"title":"Report $i","color":"warning","text":"Latency **$i ms**",
                    "actions":[{"id":"inspect","name":"Inspect"},{"id":"status","name":"Status",
                    "type":"select","options":[{"text":"Closed","value":"closed"}]}]}]""" else null
                ChatPost("${channel.id}-$i", channel.id, "peer${i / 3}",
                    if (links) "[See discussion $i]($SERVER/demo/pl/${linked.id})"
                    else if (cards) "" else "Synthetic message $i in ${channel.title}", now - i * 10_000L,
                    replyCount = if (i % 9 == 0) 3 else 0, cardsJson = notification, webhook = cards)
            }
            channel.id to list.copy(selected = channel, timeline = Timeline(posts, now))
        }
        val pending = AtomicReference<Switch?>()
        val open = mutableListOf<Long>()
        val back = mutableListOf<Long>()
        val scroll = mutableListOf<Long>()
        var state by mutableStateOf(list)
        fun show(next: ChatState) {
            pending.set(Switch(next.selected?.id, elapsedRealtimeNanos()))
            state = next
        }

        compose.setContent {
            val frame = state
            val id = frame.selected?.id
            Box(Modifier.fillMaxSize().drawWithContent {
                drawContent()
                val transition = pending.get()
                if (transition != null && transition.id == id) {
                    (if (id == null) back else open).add(elapsedRealtimeNanos() - transition.start)
                    pending.set(null)
                }
            }) {
                CompositionLocalProvider(LocalPostPreviews provides previews, LocalBotDirectory provides list.directory) {
                    ChatScreen(frame, { show(chats.getValue(it.id)) }, { show(list) }, {}, {}, {}, sidebar = sidebar)
                }
            }
        }
        val warmup = 2
        val count = 20
        repeat(warmup + count) { n ->
            val id = channels[n % 2].id
            compose.onNodeWithTag("channel-$id").performClick()
            compose.onNodeWithTag("post-$id-0").assertIsDisplayed()
            compose.waitUntil(10_000) { pending.get() == null }
            val index = if (n % 2 == 0) 70 else 115
            val timeline = compose.onNodeWithTag("timeline")
            val start = elapsedRealtimeNanos()
            timeline.performScrollToIndex(index)
            compose.onNodeWithTag("post-$id-$index").assertIsDisplayed()
            scroll.add(elapsedRealtimeNanos() - start)
            compose.onNodeWithTag("chat-back").performClick()
            compose.onNodeWithTag("channel-$id").assertIsDisplayed()
            compose.waitUntil(10_000) { pending.get() == null }
        }

        fun summary(all: List<Long>): String {
            val samples = all.drop(warmup).sorted()
            assertEquals(count, samples.size)
            fun percentile(p: Int) = samples[(p * samples.size + 99) / 100 - 1] / 1_000_000.0
            return String.format(Locale.ROOT, "%.1f/%.1f", percentile(50), percentile(95))
        }
        val kind = if (links) "permalinks" else if (cards) "interactive cards" else "posts"
        val report = "Synthetic Compose UI (600 chats, 150 $kind, n=$count, p50/p95 ms): " +
            "handler-to-draw open=${summary(open)} back=${summary(back)} " +
            "scroll-to-index including harness=${summary(scroll)}"
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("stream", "$report\n") })
    }
}
