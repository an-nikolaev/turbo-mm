package dev.mmalt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHighlightsTest {
    private val channel = ChatChannel("here", ChannelKind.Public, "Here", 100, teamId = "first")
    private val dm = ChatChannel("dm", ChannelKind.Direct, "DM", 101)
    private val group = ChatChannel("group", ChannelKind.Group, "Group", 102)
    private val other = channel.copy(id = "other", teamId = "second")
    private val muted = channel.copy(id = "mute")
    private val directory = Directory(listOf(channel, other, dm, group, muted), "me")

    @Test fun unreadCardsMatchTheWorkspaceBadgeAfterLocalProgressAndPendingReads() {
        val badge = ChatBadge(2, lastViewedAt = 8)
        val sidebar = SidebarState(badges = mapOf(
            "here" to badge, "other" to badge, "mute" to badge.copy(muted = true),
            "dm" to badge.copy(mentions = 2), "group" to badge,
        )).withProgress(
            mapOf("dm" to ReadPosition("dm", "post", 10, 8, 1)),
            pending = mapOf("group" to badge),
        )
        val rows = directory.unreadChats(sidebar, "first")
        assertEquals(listOf(channel, dm), rows.map { it.channel })
        assertEquals(1L, rows.last().badge.unread)
        assertEquals(0L, rows.last().badge.mentions)
        assertEquals(listOf(other, dm), directory.unreadChats(sidebar, "second").map { it.channel })
    }

    private fun post(id: Int, room: String = "here") = ChatPost("p$id", room, "user", "message", id.toLong())

    @Test fun previewShowsOnlyLastThreeEligibleUnreadMessagesInReadingOrder() {
        val page = Timeline(listOf(post(12, "other"), post(11).copy(deleted = true),
            post(10).copy(caption = PostCaption.Disappearing), post(9).copy(membership = true, system = true),
            post(8).copy(reply = true, rootId = "root"), post(7), post(6), post(5), post(4), post(3)))
        assertEquals(listOf(post(5), post(6), post(7)), page.unreadPreview("here", 3, false).posts)
        assertEquals(listOf("p7", "p8"), page.unreadPreview("here", 6, true).posts.map { it.id })
        assertTrue(page.unreadPreview("here", 7, false).posts.isEmpty())
    }

    @Test fun activityUsesEventTimeKeepsDistinctReactionsAndFiltersInaccessiblePosts() {
        val channels = directory.inWorkspace("first").channels.associateBy { it.id }
        val direct = post(8, "dm")
        val mine = post(3, "group").copy(userId = "me")
        val incoming = post(5, "group")
        val snapshot = ActivitySnapshot(
            Timeline(listOf(direct, mine, incoming, post(6, "here"))),
            ThreadPage(listOf(ThreadEntry(post(1), activity = 30), ThreadEntry(post(2), activity = 50),
                ThreadEntry(post(3, "other"), activity = 100))),
        )
        val hits = listOf(direct, post(9), post(10).copy(deleted = true), post(11, "other"),
            post(12).copy(reply = true, rootId = "gone"), post(13).copy(caption = PostCaption.Disappearing))
        val mentions = MentionsState(hits.map { MentionHit(it, "@me", "hello @me", 6) })
        val feed = ReactionFeedState(listOf(ReceivedReaction(mine, "smile:alex", 25, false, 30),
            ReceivedReaction(mine, "smile:bob", 15, true, 20)))
        fun events(filter: ActivityFilter) = activityEvents(filter, channels, "me", snapshot, mentions, feed,
            mapOf("p2" to ThreadFollow(false)), setOf("gone"))
        val all = events(ActivityFilter.All)
        assertEquals(listOf(30L, 25L, 15L, 9L, 8L, 5L), all.map { it.at })
        assertEquals(all.size, all.distinctBy { it.key }.size)
        assertEquals(listOf(direct, incoming), events(ActivityFilter.Direct).map { it.post })
        assertEquals(listOf(post(9), direct), events(ActivityFilter.Mentions).map { it.post })
        assertEquals(listOf(post(1)), events(ActivityFilter.Threads).map { it.post })
        assertEquals(listOf("alex", "bob"), events(ActivityFilter.Reactions).map { it.reaction?.actor })
    }
}
