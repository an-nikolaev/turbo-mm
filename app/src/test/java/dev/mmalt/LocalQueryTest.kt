package dev.mmalt

import kotlinx.coroutines.test.runTest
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

    @Test fun ownLoginMatchesOnlyExplicitSelfChatWithoutUsingNullPeersAsSelf() {
        val self = dm.copy(id = "s".repeat(26), peerId = null, generatedTitle = GeneratedTitle.Self)
        val unknown = dm.copy(id = "d".repeat(26), peerId = null, generatedTitle = GeneratedTitle.Direct)
        val chats = directory.copy(channels = directory.channels + self + unknown)
        assertEquals(setOf(self.id), LocalQuery("in:@TEST", chats, mapOf("test" to user)).allowed)
        assertTrue(LocalQuery("in:@", chats).allowed.isEmpty())
        assertTrue(LocalQuery("in:@other", chats).allowed.isEmpty())
        assertEquals(setOf(dm.id), LocalQuery("in:@alice", chats.copy(names = mapOf(user to "@Alice"))).allowed)
    }

    @Test fun typedDirectFilterSurvivesColdCacheAndRejectsObsoleteHandleOrAccount() = runTest {
        val owner = "m".repeat(26)
        val other = "z".repeat(26)
        val storage = mutableMapOf<String, String>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = storage[key]
            override suspend fun write(key: String, data: String) { storage[key] = data }
            override suspend fun remove(key: String) { storage.remove(key) }
        }
        val api = ChatApi(ChatHttp { path, _ ->
            when (path) {
                "/users/me" -> """{"id":"$owner","username":"test"}"""
                "/users/me/channels?include_deleted=false" ->
                    """[{"id":"${dm.id}","type":"D","name":"${owner}__$user"}]"""
                "/users/ids" -> """[{"id":"$user","username":"alice","first_name":"Alice","last_name":"Smith"},
                    {"id":"$other","username":"bob","first_name":"Bob"}]"""
                else -> error("Unexpected request")
            }
        }, DirectHandles(cache))
        val chats = api.directory().copy(names = api.names(listOf(user, other)))
        assertEquals("Alice Smith", chats.names[user])
        val index = DirectHandles(cache)
        index.update(chats)
        assertEquals(mapOf("alice" to user), index.known(owner))
        assertEquals(setOf(dm.id), LocalQuery("in:@Alice", chats, index.known(owner)).allowed)
        assertTrue(index.known(other).isEmpty())
        assertTrue("alice" !in index.known(owner, mapOf("renamed" to user)))
        index.update(chats, mapOf(user to "renamed"))
        assertEquals(mapOf("renamed" to user), index.known(owner))
        index.update(chats.copy(channels = emptyList()))
        assertTrue(index.known(owner).isEmpty())
    }
}
