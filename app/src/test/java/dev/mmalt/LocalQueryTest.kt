package dev.mmalt

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class LocalQueryTest {
    private val user = "u".repeat(26)
    private val dev = ChatChannel("a".repeat(26), ChannelKind.Public, "Dev", 10, slug = "dev")
    private val dm = ChatChannel("b".repeat(26), ChannelKind.Direct, "Developer", 20, peerId = user)
    private val directory = Directory(listOf(dev, dm), "me", username = "test")
    private val time = LocalDate.parse("2026-06-07").atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val row = ChatPost("p", dev.id, user, "Ищем точное совпадение from:alice", time)

    @Test fun restrictsAuthorsAndChannelsBeforeScanningText() {
        val handles = mapOf("alice" to user)
        val filter = LocalQuery("from:@alice in:~dev \"ТОЧНОЕ совпадение\"", directory, handles)
        assertTrue(filter.matches(row, null))
        assertFalse(filter.matches(row.copy(channelId = dm.id), null))
        assertFalse(filter.matches(row.copy(userId = "other"), "alice"))
        assertEquals(setOf(dm.id), LocalQuery("in:@alice", directory, handles).allowed)
        assertTrue(LocalQuery("from:$user in:${dev.id}", directory).matches(row, null))
        assertFalse(LocalQuery("from:me", directory).matches(row, "Somebody"))
        assertTrue(LocalQuery("\"from:alice\"", directory).matches(row, null))
        assertFalse(LocalQuery("from:alice", directory).matches(row, null))
    }

    @Test fun dateBoundsAreLocalAndHiddenPostsStayHidden() {
        val filter = LocalQuery("after:2026-06-07 before:2026-06-08 ищем", directory)
        assertTrue(filter.matches(row, null))
        assertFalse(filter.matches(row.copy(createdAt = time - 1), null))
        assertFalse(LocalQuery("before:2026-06-07", directory).matches(row, null))
        assertFalse(filter.matches(row.copy(deleted = true), null))
        assertFalse(filter.matches(row.copy(caption = PostCaption.Disappearing), null))
        assertFalse(filter.matches(row.copy(channelId = "left"), null))
    }
}
