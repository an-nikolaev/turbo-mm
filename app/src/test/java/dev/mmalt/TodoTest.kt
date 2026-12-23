package dev.mmalt

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class TodoTest {
    private val row = Todo("p".repeat(26), "c".repeat(26), 1234, dueAt = 5000)

    @Test fun localRoundTripAndDamagedRecord() {
        val saved = row.edit("    Прочитать завтра   ", 5000)
        assertEquals("Прочитать завтра", saved.note)
        assertEquals(saved, Todo.decode(row.postId, saved.encode()))
        assertNull(Todo.decode(row.postId, "{}"))
        assertNull(Todo.decode("not-a-post-id", saved.encode()))
        assertNull(Todo.decode(row.postId, saved.copy(dueAt = -9).encode()))
        assertEquals(200, row.edit("a".repeat(300), 0).note.length)
    }

    @Test fun tomorrowFollowsWallClockWhenDaylightSavingChanges() {
        val now = ZonedDateTime.parse("2026-03-28T23:00:00+01:00[Europe/Berlin]")
        val expected = ZonedDateTime.parse("2026-03-29T09:00:00+02:00[Europe/Berlin]")
        assertEquals(expected.toInstant().toEpochMilli(), todoTomorrow(now))
    }

    @Test fun reopeningAfterTheDeadlinePassedInTheEditorClearsOnlyTheExpiredReminder() {
        val completed = row.toggle(4000)
        val reopened = completed.edit("changed", completed.dueAt, now = 5000)
        assertFalse(reopened.done)
        assertEquals(0L, reopened.dueAt)
        assertNotEquals(completed.key, reopened.key)
        assertTrue(listOf(reopened).pendingReminders(emptySet()).isEmpty())
        assertEquals(6000L, completed.edit("changed", 6000, now = 5000).dueAt)
        assertEquals(row.key, row.edit("changed", 5000, now = 5000).key)
        assertEquals(5000L, row.edit("changed", 5000, now = 5000).dueAt)
    }

    @Test fun onlyPendingRemindersAreScheduledAndReschedulingInvalidatesOldTap() {
        val completed = row.toggle(4000)
        val tomorrow = row.edit("", 8000)
        assertEquals(row.key, row.edit("note", 5000).key)
        assertNotEquals(row.key, tomorrow.key)
        assertTrue(completed.done)
        assertEquals(5000L, completed.toggle(4001).dueAt)
        assertEquals(0L, completed.toggle(5000).dueAt)
        val early = row.edit("", 2000)
        val items = listOf(row, completed, tomorrow, row.edit("", 0), early)
        assertEquals(listOf(early, tomorrow), items.pendingReminders(setOf(row.key)))
    }

    @Test fun oneTaskPerPostAndTapRequiresAnOutstandingLocalReminder() {
        val valid = mutableSetOf(row.key)
        val todos = TodoController(emptyList(), { _, _ -> true }, valid::remove)
        todos.save(row)
        todos.save(row.edit("replace", row.dueAt))
        assertEquals(1, todos.activeCount)
        todos.openReminder(row.postId)
        assertFalse(todos.listVisible)
        todos.openReminder(row.key)
        assertTrue(todos.listVisible)
        assertEquals("replace", todos.editing?.note)
        todos.editing = null
        todos.openReminder(row.key)
        assertNull(todos.editing)
        todos.save(row.toggle(50))
        assertEquals(0, todos.activeCount)
        todos.save(row, delete = true)
        assertTrue(todos.items.isEmpty())
    }

    @Test fun privatePreviewRequiresBothReplyAndVisibleParentInSameChannel() = runTest {
        val root = ChatPost("r".repeat(26), row.channelId, "peer", "root", 10)
        val post = root.copy(id = row.postId, text = "answer", reply = true, rootId = root.id)
        val cache = mutableMapOf(post.id to post)
        val todos = TodoController(listOf(row), { _, _ -> true }, { false }) { cache[it] }
        assertNull(todos.cachedPreview(row, UiStrings.English))
        cache[root.id] = root.copy(deleted = true)
        assertNull(todos.cachedPreview(row, UiStrings.English))
        cache[root.id] = root.copy(caption = PostCaption.Disappearing)
        assertNull(todos.cachedPreview(row, UiStrings.English))
        cache[root.id] = root
        assertEquals(post.text, todos.cachedPreview(row, UiStrings.English))
        assertNull(todos.cachedPreview(row.copy(channelId = "other"), UiStrings.English))
    }
}
