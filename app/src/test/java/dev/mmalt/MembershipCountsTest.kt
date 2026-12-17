package dev.mmalt

import org.junit.Assert.*
import org.junit.Test

class MembershipCountsTest {
    private val room = ChatChannel("room", ChannelKind.Public, "Room", 13, teamId = "team",
        totalCount = 23, totalRootCount = 19)
    private val badge = ChatBadge(unread = 3, lastViewedAt = 10)
    private val directory = Directory(listOf(room))
    private fun event(at: Long, channel: ChatChannel = room) =
        ChatPost("${channel.id}-$at", channel.id, "member", "joined", at, system = true, membership = true)
    private val events = Timeline(listOf(event(13), event(12), event(11)))
    private val message = ChatPost("message", room.id, "author", "Hello", 12)
    private val mixed = Timeline(listOf(event(13), message, event(11)))

    @Test fun liveMembershipNeedsAnUninterruptedBaselineAndKeepsOrdinaryMessages() {
        val stream = LiveMembership()
        val incoming = mapOf(room.id to badge)
        fun send(time: Long, member: Boolean) {
            stream.record(LiveEvent.Change(room.id, posts = true, membership = member, rootCreatedAt = time,
                postChange = FeedPostChange("post$time", "author", false, false)))
        }
        send(13, true)
        assertTrue(stream.limits(directory, incoming).isEmpty())
        stream.baseline(Directory(listOf(room.copy(updatedAt = 9))))
        send(11, true)
        send(12, false)
        send(13, true)
        stream.baseline(directory)
        assertEquals(1L, stream.limits(directory, incoming)[room.id]?.count)
        assertTrue(stream.limits(directory, mapOf(room.id to badge.copy(lastViewedAt = 7))).isEmpty())
        stream.clear()
        assertTrue(stream.limits(directory, incoming).isEmpty())
        stream.baseline(Directory(listOf(room.copy(updatedAt = 10))))
        for (t in 11L..13L) send(t, true)
        assertEquals(0L, stream.limits(directory, incoming)[room.id]?.count)
        stream.record(LiveEvent.Change(room.id, postChange = FeedPostChange("post13", "author", true, false)))
        assertTrue(stream.limits(directory, incoming).isEmpty())
    }

    @Test fun membershipOnlyDisappearsFromCollapsedPreviewAndTotalsWithoutChangingServerBadges() {
        val other = room.copy(id = "other", title = "Other", kind = ChannelKind.Private)
        val chats = Directory(listOf(room, other))
        val highlighted = badge.copy(mentions = 1)
        val activity = mixed.copy(posts = mixed.posts.map { it.copy(channelId = other.id) })
        val folder = SidebarFolder("folder", "team", "custom", "Work", "manual", true, listOf(room.id, other.id))
        val onlyEvents = checkNotNull(events.membershipLimit(room, badge))
        val withMessage = checkNotNull(activity.membershipLimit(other, highlighted))
        assertEquals(0L, onlyEvents.count)
        assertEquals(1L, withMessage.count)
        val raw = SidebarState(folders = listOf(folder), badges = mapOf(room.id to badge, other.id to highlighted),
            membership = mapOf(room.id to onlyEvents, other.id to withMessage))
        val display = raw.forList(chats)
        val section = sidebarSections(chats, display).single { it.id == folder.id }
        assertTrue(section.folded)
        assertNull(room.listBadge(display.badges))
        assertEquals(highlighted.copy(unread = 1), other.listBadge(display.badges))
        assertEquals(ChatBadge(unread = 1, mentions = 1), section.channels.totalBadge(display.badges))
        assertEquals(listOf(other), section.preview(display.badges))
        assertEquals(chats.channels, section.preview(display.badges, expanded = true))
        assertEquals(ChatBadge(unread = 6, mentions = 1), chats.channels.totalBadge(raw.badges))
    }

    @Test fun ordinaryMessageIsNotDiscountedTwiceWhenTheServerAlreadySkippedMembership() {
        val counted = badge.copy(unread = 1, mentions = 1)
        assertNull(mixed.membershipLimit(room, counted))
        val old = checkNotNull(mixed.membershipLimit(room, counted.copy(unread = 3)))
        val sidebar = SidebarState(badges = mapOf(room.id to counted), membership = mapOf(room.id to old))
        assertEquals(counted, room.listBadge(sidebar.forList(directory).badges))
        val system = mixed.copy(posts = listOf(event(13), message.copy(system = true), event(11)))
        assertEquals(1L, checkNotNull(system.membershipLimit(room, badge)).count)
    }

    @Test fun unknownThreadCountsMentionsAndNewArrivalDuringAReceiptStayVisible() {
        assertNull(events.membershipLimit(room, badge.copy(includesReplies = true)))
        assertNull(events.membershipLimit(room, badge.copy(unread = 0, mentions = 1)))
        val cap = checkNotNull(mixed.membershipLimit(room, badge))
        val raw = SidebarState(badges = mapOf(room.id to badge), membership = mapOf(room.id to cap))
        val pending = mapOf(room.id to badge.copy(unread = 2))
        val display = raw.forList(directory).withProgress(emptyMap(), pending, raw = raw.badges)
        assertEquals(1L, display.badges[room.id]?.unread)
    }

    @Test fun progressConsumesTheCorrectedCountAndLeavesMentionsUnderServerControl() {
        for (mentions in listOf(0L, 1L)) {
            val incoming = badge.copy(mentions = mentions)
            val limit = checkNotNull(mixed.membershipLimit(room, incoming))
            val sidebar = SidebarState(badges = mapOf(room.id to incoming), membership = mapOf(room.id to limit))
            val position = checkNotNull(mixed.advance(incoming, null, listOf(message)))
            assertEquals(1L, position.seen)
            val display = sidebar.forList(directory).withProgress(mapOf(room.id to position))
            assertEquals(incoming.copy(unread = 0), display.badges[room.id])
            assertEquals(ChatBadge(mentions = mentions), directory.channels.totalBadge(display.badges))
        }
    }

    @Test fun incompleteHistoryNeedsARowAtOrBeforeTheReadBoundary() {
        val partial = events.copy(before = events.posts.last().id)
        assertNull(partial.membershipLimit(room, badge))
        for (at in listOf(10L, 9L)) {
            val seen = message.copy(createdAt = at)
            val complete = Timeline(events.posts + seen, before = seen.id)
            assertEquals(0L, checkNotNull(complete.membershipLimit(room, badge)).count)
        }
        assertNull(events.membershipLimit(room, badge.copy(unread = 4)))
        assertNull(mixed.copy(posts = mixed.posts.reversed()).membershipLimit(room, badge))
        assertNull(mixed.copy(posts = listOf(event(13), message.copy(channelId = "foreign"), event(11)))
            .membershipLimit(room, badge))
    }

    @Test fun changedHeadStatsOrReadBoundaryInvalidateACachedLimit() {
        val limit = checkNotNull(events.membershipLimit(room, badge))
        val raw = SidebarState(badges = mapOf(room.id to badge), membership = mapOf(room.id to limit))
        for (head in listOf(12L, 14L)) {
            assertNull(events.membershipLimit(room.copy(updatedAt = head), badge))
        }
        for (channel in listOf(room.copy(updatedAt = 14), room.copy(totalCount = 24), room.copy(totalRootCount = 20))) {
            assertEquals(badge, raw.forList(Directory(listOf(channel))).badges[room.id])
        }
        for (changed in listOf(badge.copy(lastViewedAt = 9), badge.copy(lastViewedAt = 11),
            badge.copy(unread = 2), badge.copy(mentions = 1))) {
            val latest = raw.copy(badges = mapOf(room.id to changed))
            assertEquals(changed, latest.forList(directory).badges[room.id])
        }
    }
}
