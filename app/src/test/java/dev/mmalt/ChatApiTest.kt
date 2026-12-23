package dev.mmalt

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ChatApiTest {
    private val me = "a".repeat(26)
    private val peer = "b".repeat(26)
    private val channel = "c".repeat(26)
    private val first = "d".repeat(26)
    private val second = "e".repeat(26)
    private val third = "f".repeat(26)

    @Test fun desktopAlbumSortsByUploadTimeThenNumericNameWithoutChangingLocalOrWireOrder() {
        fun photo(id: String, time: Long, name: String) = JSONObject().put("id", id)
            .put("mime_type", "image/jpeg").put("create_at", time).put("name", name)
        val metadata = JSONArray().put(photo(third, 30, "image1.jpg")).put(photo(second, 20, "image10.jpg"))
            .put(photo(first, 20, "image2.jpg")).put(photo(peer, 1, "hidden.jpg"))
        val wire = listOf(second, first, third)
        val row = JSONObject().put("create_at", 100L).put("user_id", me)
            .put("metadata", JSONObject().put("files", metadata)).put("file_ids", JSONArray(wire))
        val post = row.toPost(me, channel)
        assertEquals(listOf(first, second, third), post.imageIds)
        val saved = ThreadPage(listOf(ThreadEntry(post))).serialize()
        assertEquals(post.imageIds, parseCachedThread(saved, setOf(channel), me).rows.single().post.imageIds)
        assertEquals(wire, post.orderedImages(mapOf(me to SentAlbum(channel, me, wire))))
        assertEquals(wire, row.receiptFiles()?.toList())
        assertEquals(listOf(third, second, first), row.filesInDisplayOrder(wire.toSet(), desktop = false).keys.toList())
        metadata.getJSONObject(2).remove("create_at")
        assertEquals(listOf(third, second, first), row.toPost(me, channel).imageIds)
    }

    @Test fun photoOrderFollowsMetadataWithinVisibleIdsAndSurvivesThreadCache() {
        fun photo(id: String) = JSONObject().put("id", id).put("mime_type", "image/jpeg")
        val metadata = JSONArray().put(photo(third)).put(photo(peer))
            .put(JSONObject().put("id", me).put("name", "report.pdf"))
            .put(photo(first)).put(photo(third)).put(photo(second))
        val row = JSONObject().put("create_at", 1L).put("metadata", JSONObject().put("files", metadata))
            .put("file_ids", JSONArray(listOf(first, me, second, third, first)))
        val post = row.toPost(first, channel)
        assertEquals(listOf(third, first, second), post.imageIds)
        assertEquals(listOf(Attachment(me, "report.pdf")), post.files)
        assertEquals(1, post.otherFiles)
        val saved = ThreadPage(listOf(ThreadEntry(post))).serialize()
        assertEquals(post.imageIds, parseCachedThread(saved, setOf(channel), first).rows.single().post.imageIds)

        for (empty in listOf(JSONArray(), JSONObject.NULL)) {
            assertTrue(row.put("file_ids", empty).toPost(first, channel).imageIds.isEmpty())
        }
        row.put("file_ids", JSONArray(listOf(first, third)))
        assertTrue(row.put("type", "burn_on_read").toPost(first, channel).imageIds.isEmpty())
        assertTrue(row.put("type", "").put("delete_at", 1).toPost(first, channel).imageIds.isEmpty())
    }

    @Test fun incompletePhotoMetadataDoesNotLoseUnknownFilesOrTrustHiddenOnes() {
        val files = JSONArray().put(JSONObject().put("id", second).put("mime_type", "image/png"))
            .put(JSONObject().put("id", peer).put("mime_type", "image/jpeg"))
        val row = JSONObject().put("create_at", 1L).put("file_ids", JSONArray(listOf(third, second, first)))
            .put("metadata", JSONObject().put("files", files))
        val post = row.toPost(first, channel)
        assertEquals(listOf(second), post.imageIds)
        assertEquals(listOf(third, first), post.files.map { it.id })
        row.remove("file_ids")
        assertEquals(listOf(second, peer), row.toPost(first, channel).imageIds)
        row.getJSONObject("metadata").put("redacted_file_count", 1)
        assertTrue(row.toPost(first, channel).imageIds.isEmpty())
        row.put("file_ids", JSONArray(listOf(second, third)))
        val hidden = row.toPost(first, channel)
        assertTrue(hidden.imageIds.isEmpty())
        assertTrue(hidden.files.isEmpty())
        assertEquals(0, hidden.otherFiles)
    }

    @Test fun priorityIsOnlyRenderedForVisibleRootPosts() {
        val priority = JSONObject().put("priority", "important")
        val row = JSONObject().put("create_at", 3L).put("message", "Plan")
            .put("metadata", JSONObject().put("priority", priority))
        assertEquals(MessagePriority.Important, row.toPost(first, channel).priority)
        priority.put("priority", "urgent")
        assertEquals(MessagePriority.Urgent, row.toPost(first, channel).priority)
        assertNull(row.put("root_id", second).toPost(first, channel).priority)
        assertNull(row.put("root_id", "").put("type", "burn_on_read").toPost(first, channel).priority)
        assertNull(row.put("type", "").put("delete_at", 4).toPost(first, channel).priority)
        priority.put("priority", "other")
        assertNull(row.put("delete_at", 0).toPost(first, channel).priority)
    }

    @Test fun selfChatUsesTheExistingProfileAndKeepsItsNameOnRefresh() = runTest {
        var profiles = 0
        val api = ChatApi { path, _ ->
            when (path) {
                "/users/me" -> {
                    profiles++
                    """{"id":"$me","username":"alex","first_name":" Alex ","last_name":" Smith "}"""
                }
                "/users/me/channels?include_deleted=false" ->
                    """[{"id":"$channel","type":"D","name":"${me}__$me"}]"""
                else -> error("No extra requests expected")
            }
        }
        repeat(2) {
            val directory = api.directory()
            val self = directory.channels.single()
            assertEquals("Alex Smith", directory.names[me])
            assertEquals("Alex Smith (вы)", self.label(directory, UiStrings.Russian))
            assertEquals("Alex Smith (you)", self.label(directory, UiStrings.English))
            assertEquals("@alex (you)", self.label(directory.copy(names = emptyMap()), UiStrings.English))
            assertEquals("You", self.label(directory.copy(names = emptyMap(), username = ""), UiStrings.English))
            assertEquals("You", UiStrings.English.you)
            for (query in listOf("Smith", "@alex", "вЫ")) {
                assertEquals(self, sidebarSections(directory, SidebarState(), query).flatMap { it.channels }.single())
            }
            assertEquals("Alex Smith (you)", directory.searchChannels(directory.channels, null, "smith",
                false, UiStrings.English).single().label)
        }
        assertEquals(1, profiles)
    }

    @Test fun membershipNoticesUseExactTypesAndNeverTheMessageOrSystemFlagAlone() {
        val row = JSONObject().put("create_at", 10).put("message", "@alex left the channel")
        for (type in listOf("system_join_channel", "system_leave_channel", "system_join_leave",
            "system_add_to_channel", "system_remove_from_channel", "system_add_remove",
            "system_join_team", "system_leave_team", "system_add_to_team", "system_remove_from_team",
            "system_guest_join_channel", "system_add_guest_to_chan")) {
            val post = row.put("type", type).toPost(first, channel)
            assertTrue(type, post.membership)
            assertTrue(type, post.system)
            assertEquals("@alex left the channel", post.text)
        }
        for (type in listOf("", "system_header_change", "system_channel_deleted", "system_channel_restored",
            "system_add_to_channel_extra", "system_add_guest_to_channel", "SYSTEM_JOIN_CHANNEL", "system_join_channel ")) {
            val post = row.put("type", type).toPost(first, channel)
            assertFalse(type, post.membership)
            assertEquals(type.startsWith("system_"), post.system)
        }
        row.remove("type")
        assertFalse(row.toPost(first, channel).membership)
    }

    @Test fun newestPageOffersMediaReceiptsWithoutExposingRedactedOrDisappearingFiles() = runTest {
        val data = JSONObject().put("id", first).put("channel_id", channel).put("user_id", me)
            .put("create_at", 1234L).put("message", "caption")
        val metadata = JSONObject().put("files", JSONArray().put(
            JSONObject().put("id", second).put("mime_type", "image/png")))
        data.put("metadata", metadata)
        val api = ChatApi { _, _ ->
            JSONObject().put("order", JSONArray().put(first)).put("posts", JSONObject().put(first, data)).toString()
        }
        val page = api.posts(channel, null)
        assertEquals(listOf(second), page.posts.single().imageIds)
        assertEquals(setOf(second), page.receipts.single().files)
        assertTrue(api.posts(channel, third).receipts.isEmpty())
        metadata.put("redacted_file_count", 1)
        val redacted = api.posts(channel, null)
        assertTrue(redacted.receipts.isEmpty())
        assertTrue(redacted.posts.single().imageIds.isEmpty())
        metadata.remove("redacted_file_count")
        data.put("type", "burn_on_read")
        val hidden = api.posts(channel, null)
        assertTrue(hidden.receipts.isEmpty())
        assertTrue(hidden.posts.single().imageIds.isEmpty())
    }

    @Test fun joinedChannelsAreOrderedWithDirectSelfGroupAndTeamNames() = runTest {
        val requests = mutableListOf<String>()
        val api = ChatApi { path, body ->
            assertNull(body)
            requests += path
            when (path) {
                "/users/me" -> """{"id":"$me","username":"tester"}"""
                "/users/me/teams" -> """[{"id":"$first","display_name":"A","name":"alpha"},{"id":"$second","name":"B"}]"""
                "/users/me/channels?include_deleted=false" -> """[
                    {"id":"$channel","type":"O","team_id":"$first","name":"town-square","create_at":9},
                    {"id":"$first","type":"D","name":"${peer}__$me","last_post_at":70},
                    {"id":"$second","type":"P","team_id":"$second","display_name":"Team","last_post_at":5},
                    {"id":"$third","type":"G","name":"hash","display_name":"Ann, Bob","last_post_at":40},
                    {"id":"$me","type":"D","name":"${me}__$me","last_post_at":11},
                    {"id":"$peer","type":"P","display_name":"Archived","delete_at":2}
                ]"""
                else -> error("Unexpected request")
            }
        }
        val directory = api.directory()
        assertEquals(me, directory.selfId)
        assertEquals("tester", directory.username)
        assertEquals(listOf(first, third, me, channel, second), directory.channels.map { it.id })
        assertEquals(70L, directory.channels.first().updatedAt)
        assertEquals(peer, directory.channels.first().peerId)
        assertEquals("Ann, Bob", directory.channels[1].title)
        assertEquals("Вы", directory.channels[2].title)
        assertNull(directory.channels[2].peerId)
        assertEquals("town-square", directory.channels[3].title)
        assertEquals("A", directory.channels[3].teamName)
        assertEquals("alpha", directory.channels[3].teamSlug)
        assertEquals("B", directory.channels[4].teamName)
        api.directory()
        assertEquals(1, requests.count { it == "/users/me" })
        assertEquals(1, requests.count { it == "/users/me/teams" })
        assertEquals(2, requests.count { it.startsWith("/users/me/channels") })
    }

    @Test fun teamMetadataIsOptionalExceptWhenSessionExpires() = runTest {
        var failure: IOException = IOException()
        val api = ChatApi { path, _ ->
            when (path) {
                "/users/me" -> """{"id":"$me"}"""
                "/users/me/teams" -> throw failure
                else -> """[{"id":"$first","type":"O","name":"one","team_id":"$first"},
                            {"id":"$second","type":"P","name":"two","team_id":"$second"}]"""
            }
        }
        assertEquals(2, api.directory().channels.size)
        failure = ChatHttpException(401)
        assertEquals(failure, runCatching { api.directory() }.exceptionOrNull())
    }

    @Test fun singleTeamPermalinkResolvesUsingSlugInsteadOfTranslatedTitle() = runTest {
        val api = ChatApi { path, _ ->
            when (path) {
                "/users/me" -> """{"id":"$me"}"""
                "/users/me/teams" -> """[{"id":"$first","name":"alpha"}]"""
                "/users/me/channels?include_deleted=false" ->
                    """[{"id":"$channel","name":"room","display_name":"Общий","type":"O","team_id":"$first"}]"""
                "/posts/$second?collapsedThreads=true" ->
                    """{"id":"$second","channel_id":"$channel","create_at":20,"root_id":"$third"}"""
                else -> error("Unexpected path")
            }
        }
        val directory = api.directory()
        assertEquals(channel, directory.destination(ChatLink.Channel("room", "alpha"), null)?.id)
        assertEquals(third, api.post(second).rootId)
    }

    @Test fun partialStreamCannotReplaceTheChannelList() = runTest {
        val api = ChatApi { path, _ ->
            if (path == "/users/me") """{"id":"$me"}"""
            else """[{"id":"$channel","type":"O","name":"private-name"},"""
        }
        val failure = runCatching { api.directory() }.exceptionOrNull()
        assertTrue(failure is JSONException)
        assertFalse(failure.toString().contains("private-name"))
    }

    @Test fun namesAreFetchedInOneReadOnlyBatch() = runTest {
        var calls = 0
        val api = ChatApi { path, body ->
            calls++
            assertEquals("/users/ids", path)
            assertEquals(JSONArray(listOf(me, peer, third)).toString(), body)
            """[
                {"id":"$me","first_name":"Анна","last_name":"Смирнова","username":"anna"},
                {"id":"$peer","first_name":null,"username":"bob"},
                {"id":"$second","username":"not-requested"}
            ]"""
        }
        assertTrue(api.names(emptyList()).isEmpty())
        assertEquals(mapOf(me to "Анна Смирнова", peer to "@bob"), api.names(listOf(me, peer, peer, third)))
        assertEquals(1, calls)
    }

    @Test fun timelineUsesOrderAndBeforeExcludesExactlyTheLastLoadedRow() = runTest {
        val api = ChatApi { path, body ->
            assertNull(body)
            val base = "/channels/$channel/posts?per_page=50&collapsedThreads=true&skipFetchThreads=true"
            when (path) {
                base -> """{
                    "order":["$second","$first"],"prev_post_id":"$third",
                    "posts":{
                        "$first":{"id":"$first","channel_id":"$channel","user_id":"$me",
                            "create_at":1,"message":"hello","file_ids":["file"]},
                        "$second":{"id":"$second","channel_id":"$channel","user_id":"$peer",
                            "create_at":2,"edit_at":3,"message":"edited","root_id":"$third",
                            "props":{"from_webhook":"true","override_username":"build"}},
                        "$third":{"id":"$third","create_at":0}
                    }
                }"""
                "$base&before=$first" -> """{
                    "order":["$third"],"prev_post_id":"","posts":{
                        "$third":{"id":"$third","channel_id":"$channel","create_at":1,
                            "delete_at":3,"message":"removed"}
                    }
                }"""
                else -> error("Unexpected request")
            }
        }
        val latest = api.posts(channel, null)
        assertEquals(listOf(second, first), latest.posts.map { it.id })
        assertEquals("hello", latest.posts.last().text)
        assertEquals("hello\nВложения · 1", latest.posts.last().displayText(UiStrings.Russian))
        assertEquals("hello\nAttachments · 1", latest.posts.last().displayText(UiStrings.English))
        assertEquals("build", latest.posts.first().authorOverride)
        assertTrue(latest.posts.first().edited && latest.posts.first().reply)
        assertEquals(first, latest.before)
        val older = api.posts(channel, latest.before)
        assertNull(older.before)
        assertTrue(older.posts.single().deleted)
        assertEquals("", older.posts.single().text)
    }

    @Test fun ephemeralBodiesAndUntrustedDisplayOverridesAreNotCached() = runTest {
        val api = ChatApi { _, _ -> """{
            "order":["$first","$second"],"posts":{
                "$first":{"id":"$first","channel_id":"$channel","create_at":2,
                    "type":"burn_on_read","message":"sensitive","file_ids":["file"]},
                "$second":{"id":"$second","channel_id":"$channel","create_at":1,
                    "type":"system_join_channel","props":{"override_username":"bad","attachments":[{}]}}
            }
        }""" }
        val posts = api.posts(channel, null).posts
        assertEquals("", posts.first().text)
        assertEquals("Исчезающее сообщение", posts.first().displayText(UiStrings.Russian))
        assertEquals("Disappearing message", posts.first().displayText(UiStrings.English))
        assertTrue(posts.last().system)
        assertEquals("", posts.last().authorOverride)
        assertEquals("Вложение", posts.last().displayText(UiStrings.Russian))
        assertEquals("Attachment", posts.last().displayText(UiStrings.English))
    }

    @Test fun rejectIncompleteAndCrossChannelPostsInsteadOfClearingHistory() = runTest {
        val item = """{"id":"$first","channel_id":"$channel","create_at":2}"""
        val page = """{"order":["$first"],"posts":{"$first":$item}}"""
        for (response in listOf(
            """{"order":["$first"],"posts":{}}""", """{"posts":{}}""", "null",
            page.replace(channel, second), page.replace(":$item", ":" + item.replace(first, third)),
            page.replace("""["$first"]""", """["$first","$first"]"""),
        )) {
            val api = ChatApi { _, _ -> response }
            assertTrue(runCatching { api.posts(channel, null) }.exceptionOrNull() is JSONException)
        }
        val empty = ChatApi { _, _ -> """{"order":[],"posts":{}}""" }
        assertEquals(PostPage(emptyList(), null), empty.posts(channel, null))
    }

    @Test fun invalidPreviousPostCannotBeMistakenForEndOfHistory() = runTest {
        val item = """{"id":"$first","channel_id":"$channel","create_at":2}"""
        val page = """"order":["$first"],"posts":{"$first":$item}"""
        for (previous in listOf("null", "123", "false", "\"invalid\"", "\"$first\"", "\"$second\"")) {
            val api = ChatApi { _, _ -> """{$page,"prev_post_id":$previous}""" }
            assertTrue(runCatching { api.posts(channel, second) }.exceptionOrNull() is JSONException)
        }
        val sparse = ChatApi { _, _ -> """{"order":[],"posts":{},"prev_post_id":"$third"}""" }
        assertTrue(runCatching { sparse.posts(channel, null) }.exceptionOrNull() is JSONException)
        val terminal = ChatApi { _, _ -> """{"order":[],"posts":{},"prev_post_id":"","next_post_id":"$second"}""" }
        assertEquals(PostPage(emptyList(), null), terminal.posts(channel, second))
    }

    @Test fun explicitEndOfHistoryTakesPrecedenceOverPageSize() = runTest {
        val ids = List(50) { it.toString().padStart(26, 'a') }
        val posts = ids.joinToString { id ->
            """"$id":{"id":"$id","channel_id":"$channel","create_at":1}"""
        }
        val page = """"order":${JSONArray(ids)},"posts":{$posts}"""
        val terminal = ChatApi { _, _ -> """{$page,"prev_post_id":""}""" }
        assertNull(terminal.posts(channel, null).before)
        val omitted = ChatApi { _, _ -> """{$page}""" }
        assertEquals(ids.last(), omitted.posts(channel, null).before)
    }
}
