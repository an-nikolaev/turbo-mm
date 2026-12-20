package dev.mmalt

import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChannelToolsTest {
    private val user = "u".repeat(26)
    private val other = "z".repeat(26)
    private val team = "t".repeat(26)
    private val room = "r".repeat(26)
    private val photo = "p".repeat(26)
    private val note = "n".repeat(26)
    private val channel = ChatChannel(room, ChannelKind.Public, "Room", 1, teamId = team, slug = "room")

    private fun server(handle: (Request, String) -> String) = ChannelManagementApi(AccountApi("test") { request ->
        assertEquals("Bearer test", request.header("Authorization"))
        handle(request, Buffer().also { request.body?.writeTo(it) }.readUtf8())
    })

    @Test fun searchesRestrictMembersAndCandidatesToTheCorrectScope() = runTest {
        val bodies = mutableListOf<JSONObject>()
        val api = server { request, body ->
            assertEquals("POST", request.method)
            assertEquals("/api/v4/users/search", request.url.encodedPath)
            bodies += JSONObject(body)
            """[{"id":"$other","username":"alex","first_name":"Alex","last_name":"Doe"},
                {"id":"$room","username":"deleted","delete_at":1}]"""
        }
        for (invite in listOf(false, true)) {
            val result = api.findPeople(channel, " @alex ", invite)
            assertEquals(ChannelPerson(other, "Alex Doe", "alex"), result.rows.single())
            val body = bodies.last()
            assertEquals("alex", body.getString("term"))
            assertEquals(room, body.getString(if (invite) "not_in_channel_id" else "in_channel_id"))
            assertFalse(body.has(if (invite) "in_channel_id" else "not_in_channel_id"))
            if (invite) assertEquals(team, body.getString("team_id"))
        }
        assertTrue(runCatching { api.findPeople(channel.copy(kind = ChannelKind.Direct), "u", true) }.isFailure)
        assertTrue(runCatching { api.findPeople(channel, "@", false) }.isFailure)
        assertEquals(2, bodies.size)
    }

    @Test fun changingOthersIsOneShotAndCannotRemoveSelfOrMembersOfDefaultOrDirectChats() = runTest {
        val methods = mutableListOf<String>()
        val api = server { request, body ->
            methods += request.method
            assertTrue(request.body!!.isOneShot())
            if (request.method == "POST") {
                assertEquals("/api/v4/channels/$room/members", request.url.encodedPath)
                assertEquals(other, JSONObject(body).getString("user_id"))
                body
            } else {
                assertEquals("/api/v4/channels/$room/members/$other", request.url.encodedPath)
                """{"status":"OK"}"""
            }
        }
        for (add in listOf(true, false)) {
            assertTrue(runCatching { api.changeMember(channel, user, user, add) }.isFailure)
            assertTrue(runCatching { api.changeMember(channel, user, "../", add) }.isFailure)
            assertTrue(runCatching { api.changeMember(channel.copy(kind = ChannelKind.Group), user, other, add) }.isFailure)
            api.changeMember(channel.copy(kind = ChannelKind.Private), user, other, add)
        }
        assertTrue(runCatching { api.changeMember(channel.copy(slug = "town-square"), user, other, false) }.isFailure)
        assertEquals(listOf("POST", "DELETE"), methods)
        val unconfirmed = server { _, _ -> """{"channel_id":"$room","user_id":"$user","status":"FAIL"}""" }
        assertTrue(runCatching { unconfirmed.changeMember(channel, user, other, true) }.isFailure)
        assertTrue(runCatching { unconfirmed.changeMember(channel, user, other, false) }.isFailure)
    }

    @Test fun onlyChangedNotificationFieldsAreSentAndConfirmedOnTheSameMembership() = runTest {
        val settings = JSONObject("""{"push":"default","desktop":"none","mark_unread":"all","thread_flag":"custom"}""")
        var writes = 0
        val api = server { request, data ->
            val path = "/api/v4/channels/$room/members/$user"
            if (request.method == "GET") {
                assertEquals(path, request.url.encodedPath)
                """{"user_id":"$user","channel_id":"$room","notify_props":$settings}"""
            } else {
                assertEquals("$path/notify_props", request.url.encodedPath)
                assertEquals("PUT", request.method)
                val patch = JSONObject(data)
                assertEquals(setOf("push", "mark_unread"), patch.keys().asSequence().toSet())
                assertEquals("none", patch.getString("push"))
                assertEquals("mention", patch.getString("mark_unread"))
                patch.keys().forEach { settings.put(it, patch.getString(it)) }
                writes++
                """{"status":"OK"}"""
            }
        }
        val before = api.notifications(room, user)
        settings.put("desktop", "mention")
        val levels = before.levels + (ChannelNotifyField.Mobile to "none") + (ChannelNotifyField.Unread to "mention")
        val saved = api.saveNotifications(before, levels)
        assertTrue(saved.muted)
        assertEquals("mention", saved.levels[ChannelNotifyField.Desktop])
        assertEquals("none", saved.levels[ChannelNotifyField.Mobile])
        assertEquals(saved, api.saveNotifications(before, levels))
        assertEquals(1, writes)
    }

    @Test fun notificationConflictsAndForeignMembershipsAreRejectedBeforeWriting() = runTest {
        var push = "default"
        var writes = 0
        val api = server { request, _ ->
            if (request.method != "GET") writes++
            """{"user_id":"$user","channel_id":"$room","notify_props":{"push":"$push"}}"""
        }
        val before = api.notifications(room, user)
        push = "all"
        val result = runCatching { api.saveNotifications(before, mapOf(ChannelNotifyField.Mobile to "none")) }
        assertTrue(result.exceptionOrNull() is ChannelDetailsConflict)
        assertTrue(runCatching { api.saveNotifications(before, mapOf(ChannelNotifyField.Email to "none")) }.isFailure)
        assertTrue(runCatching { api.notifications(room, other) }.isFailure)
        assertTrue(runCatching { api.notifications(other, user) }.isFailure)
        assertEquals(0, writes)
    }

    @Test fun galleryOrdersFilesUsesMimeAndFiltersOtherChannelsAndDeletedFiles() = runTest {
        val api = server { request, data ->
            assertEquals("/api/v4/teams/$team/files/search", request.url.encodedPath)
            assertEquals(1, JSONObject(data).getInt("page"))
            assertEquals("channel:$room", JSONObject(data).getString("terms"))
            """{"order":["$photo","$note","$user","$other"],"file_infos":{
                "$note":{"id":"$note","channel_id":"$room","name":"x.png","mime_type":"text/plain"},
                "$photo":{"id":"$photo","channel_id":"$room","post_id":"$user","name":"image","mime_type":"image/jpeg"},
                "$user":{"id":"$user","channel_id":"$team","name":"wrong.png"},
                "$other":{"id":"$other","channel_id":"$room","delete_at":1,"name":"deleted.png"}
            }}"""
        }
        val result = api.libraryBatch(room, team, LibraryCursor(page = 1), emptySet())
        assertEquals(listOf(photo, note), result.files.map { it.attachment.id })
        assertTrue(result.files.first().photo)
        assertEquals(user, result.files.first().postId)
        assertFalse(result.files.last().photo)
        assertNull(result.next)
    }

    @Test fun galleryFallsBackOnDisabledOrRepeatedSearchAndPagesByLastPost() = runTest {
        for (disabled in listOf(true, false)) {
            var searches = 0
            var history = 0
            val api = server { request, _ ->
                if (request.method == "POST") {
                    searches++
                    if (disabled) throw ChatHttpException(501)
                    """{"order":["$note"],"file_infos":{"$note":{"id":"$note","channel_id":"$room","name":"a.pdf"}}}"""
                } else {
                    assertEquals("/api/v4/channels/$room/posts", request.url.encodedPath)
                    assertEquals("false", request.url.queryParameter("collapsedThreads"))
                    if (history++ == 0) {
                        assertNull(request.url.queryParameter("before"))
                        """{"order":["$user"],"prev_post_id":"$other","posts":{"$user":{
                            "id":"$user","channel_id":"$room","root_id":"$team","metadata":{"files":[
                                {"id":"$photo","name":"photo.PNG"},{"id":"$note","name":"private","channel_id":"$team"}
                            ]}}}}"""
                    } else {
                        assertEquals(user, request.url.queryParameter("before"))
                        """{"order":["$other"],"posts":{"$other":{"id":"$other","channel_id":"$room","delete_at":10,
                            "metadata":{"files":[{"id":"$team","name":"gone.jpg"}]}}}}"""
                    }
                }
            }
            val first = api.libraryBatch(room, null, LibraryCursor(page = 1), setOf(note))
            assertTrue(first.history)
            assertTrue(first.files.single().photo)
            assertEquals(photo, first.files.single().attachment.id)
            val second = api.libraryBatch(room, null, first.next!!, setOf(note, photo))
            assertTrue(second.files.isEmpty())
            assertNull(second.next)
            assertEquals(1, searches)
            assertEquals(2, history)
        }
    }

    @Test fun galleryDoesNotTreatDeniedSearchAsAnInvitationToScanHistory() = runTest {
        var calls = 0
        val api = server { _, _ -> calls++; throw ChatHttpException(403) }
        val failure = runCatching { api.libraryBatch(room, team, LibraryCursor(), emptySet()) }.exceptionOrNull()
        assertEquals(403, (failure as ChatHttpException).status)
        assertEquals(1, calls)
    }

    @Test fun historyGalleryRespectsTheSameAttachmentVisibilityAsTheTimeline() = runTest {
        val metadata = JSONObject().put("files", JSONArray()
            .put(JSONObject().put("id", photo).put("name", "preview.jpg").put("mime_type", "image/jpeg"))
            .put(JSONObject().put("id", note).put("name", "notes.txt")))
        val post = JSONObject().put("id", other).put("channel_id", room).put("create_at", 1).put("metadata", metadata)
        val api = server { request, _ ->
            if (request.method == "POST") throw ChatHttpException(501)
            JSONObject().put("order", JSONArray().put(other)).put("posts", JSONObject().put(other, post)).toString()
        }
        suspend fun verify(vararg expected: String) {
            val timeline = post.toPost(other, room)
            assertEquals(expected.toList(), timeline.imageIds + timeline.files.map { it.id })
            val gallery = api.libraryBatch(room, null, LibraryCursor(), emptySet())
            assertEquals(expected.toList(), gallery.files.map { it.attachment.id })
        }
        verify(photo, note)
        metadata.put("redacted_file_count", 1)
        verify()
        post.put("file_ids", JSONArray(listOf(note, photo)))
        verify()
        metadata.remove("redacted_file_count")
        post.put("file_ids", JSONArray().put(note))
        verify(note)
        post.put("file_ids", JSONArray().put(photo))
        verify(photo)
        post.put("type", "burn_on_read")
        verify()
        post.remove("type")
        post.put("file_ids", JSONArray())
        verify()
        post.put("file_ids", JSONObject.NULL)
        verify()
    }

    @Test fun customBackendPageSizesDoNotHideTheNextPage() = runTest {
        val ids = (0..59).map { it.toString().padStart(26, 'f') }
        val api = server { _, _ ->
            val rows = JSONObject()
            ids.forEach { rows.put(it, JSONObject().put("id", it).put("name", "f.jpg").put("channel_id", room)) }
            JSONObject().put("file_infos", rows).put("order", JSONArray(ids)).toString()
        }
        val result = api.libraryBatch(room, team, LibraryCursor(), emptySet())
        assertEquals(60, result.files.size)
        assertEquals(LibraryCursor(1), result.next)
    }
}
