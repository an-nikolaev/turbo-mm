package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PostToolsTest {
    private val channel = "a".repeat(26)
    private val me = "m".repeat(26)
    private val post = ChatPost("p".repeat(26), channel, me, "one\ntwo", 1)

    @Test fun selfIsFirstAndExistingDirectChatsAndSearchHitsDoNotDuplicatePeople() {
        val user = Person("u".repeat(26), "Ada", "ada")
        val chats = listOf(
            ChatChannel(channel, ChannelKind.Public, "Ada", 40, slug = "dev"),
            ChatChannel("g", ChannelKind.Group, "Ada", 30),
            ChatChannel("d", ChannelKind.Direct, "Ada", 20, peerId = user.id),
            ChatChannel("s", ChannelKind.Direct, "", 10, generatedTitle = GeneratedTitle.Self),
        )
        val directory = Directory(chats, me, username = "tester")
        val rows = directory.forwardRecipients("", UiStrings.English, listOf(user), true)
        assertEquals(listOf("s", "d", channel, "g"), rows.map { it.channel })
        assertEquals("You", rows.first().title)
        assertEquals("@tester", rows.first().detail)
        val hits = directory.forwardRecipients("@AdA", UiStrings.English, listOf(user, user), true)
        assertEquals(user.id, hits.single().peer)
        assertEquals("d", hits.single().channel)
        assertEquals(channel, directory.forwardRecipients("dev", UiStrings.English, emptyList(), true).single().channel)
        assertEquals(me, directory.forwardRecipients("@test", UiStrings.Russian, emptyList(), true).single().peer)
    }

    @Test fun selfWithoutAnyConversationAndRemoteOnlyUserAreValidTargets() {
        val directory = Directory(selfId = me)
        val self = directory.forwardRecipients("", UiStrings.Russian, emptyList(), true).single()
        assertEquals("Вы", self.title)
        assertEquals(me, self.peer)
        assertNull(self.channel)
        assertTrue(directory.forwardRecipients("", UiStrings.English, emptyList(), false).isEmpty())
        val person = Person("b".repeat(26), "Ben", "ben")
        val found = directory.forwardRecipients("@ben", UiStrings.English, listOf(person), true)
        assertEquals(person.id, found.single().peer)
        assertNull(found.single().channel)
    }

    @Test fun exactHandlesWinEvenWithoutAFullNameAndIdenticalChannelTitlesShowSlugs() {
        val directory = Directory(listOf(
            ChatChannel("a", ChannelKind.Public, "Help", 3, teamName = "Demo", slug = "help-desk"),
            ChatChannel("b", ChannelKind.Private, "Help", 2, teamName = "Demo", slug = "help-project"),
        ), me)
        val users = listOf(Person("x", "Alex Smith", "alexander"), Person("y", "@alex", "alex"))
        assertEquals("y", directory.forwardRecipients("@alex", UiStrings.English, users, true).first().peer)
        assertEquals(listOf("~help-desk · Demo", "~help-project · Demo"),
            directory.forwardRecipients("help", UiStrings.English, emptyList(), true).map { it.detail })
    }

    @Test fun losingAccessWhileLoadingDestinationDoesNotLeaveForwardPending() = runTest {
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = awaitCancellation()
            override suspend fun write(key: String, data: String) = error("Unexpected write")
            override suspend fun remove(key: String) = Unit
        }
        val composer = MessageComposer(backgroundScope, cache, MessageSender { _, _, _ -> error("Unexpected send") },
            {}, StandardTestDispatcher(testScheduler))
        val forward = async { composer.appendText(MessageTarget(channel), "text") }
        runCurrent()
        assertFalse(forward.isCompleted)
        composer.forget(channel)
        runCurrent()
        assertTrue(forward.isCompleted)
        assertFalse(forward.await())
    }

    @Test fun quotingRestoresExistingDraftAndDoesNotSendOrCopySourceFiles() = runTest {
        val target = MessageTarget(channel)
        val disk = mutableMapOf(target.key to """{"text":"draft"}""")
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = disk[key]
            override suspend fun write(key: String, data: String) { disk[key] = data }
            override suspend fun remove(key: String) { disk.remove(key) }
        }
        val composer = MessageComposer(backgroundScope, cache, MessageSender { _, _, _ -> error("Unexpected send") },
            {}, StandardTestDispatcher(testScheduler))
        val quote = quotedMessage("Alice\n[Bot]", post.text, "$SERVER/team/pl/${post.id}", UiStrings.English)
        assertTrue(composer.appendText(target, quote))
        runCurrent()
        val restored = cache.readDraft(target)!!.draft
        assertTrue(restored.text.startsWith("draft\n\n> Alice"))
        assertTrue(restored.text.endsWith("\n> one\n> two\n\n"))
        assertTrue(restored.files.isEmpty())
        assertNull(restored.pendingId)
    }

    @Test fun deletionPreflightRejectsAnotherAuthorAndAnAlreadyDeletedPost() = runTest {
        for ((owner, deleted) in listOf("x".repeat(26) to 0, me to 10)) {
            val api = MattermostEdits("test") {
                assertEquals("GET", it.method)
                """{"id":"${post.id}","channel_id":"$channel","message":"one","user_id":"$owner","delete_at":$deleted}"""
            }
            assertFalse(api.allowed(post.copy(userId = "other"), me))
            assertTrue(runCatching { api.original(post, me) }.exceptionOrNull() is java.io.IOException)
        }
    }
}
