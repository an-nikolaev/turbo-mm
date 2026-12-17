package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelManagementTest {
    private val user = "u".repeat(26)
    private val team = "t".repeat(26)
    private val other = "z".repeat(26)
    private val room = "r".repeat(26)
    private val dm = "d".repeat(26)
    private val channel = ChatChannel(room, ChannelKind.Public, "Room", 1, teamId = team, totalCount = 30)
    private val direct = ChatChannel(dm, ChannelKind.Direct, "DM", 2)
    private val directory = Directory(listOf(channel, direct), user, 1)
    private val path = "/users/me/teams/$team/channels/categories"
    private val data = """{"categories":[
        {"id":"fav","type":"favorites","display_name":"Favorites","channel_ids":["$dm"]},
        {"id":"direct","type":"direct_messages","channel_ids":["$dm","$other"]},
        {"id":"normal","type":"channels","channel_ids":["$room"]},
        {"id":"my","type":"custom","display_name":"Work","channel_ids":["$other"],"sorting":"recent",
         "collapsed":true,"sort_order":22,"muted":true,"future_key":5}
    ]}"""
    private val folders = sidebarFolders(team, user, data)
    private val history = mutableListOf<String>()
    private var handle: suspend (String, String, String) -> String = { _, _, _ -> error("Unexpected request") }
    private val api = AccountApi("test") { req: Request ->
        assertEquals("Bearer test", req.header("Authorization"))
        val target = req.url.encodedPath.removePrefix("/api/v4") + (req.url.encodedQuery?.let { "?$it" } ?: "")
        history += "${req.method} $target"
        val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
        handle(req.method, target, body)
    }
    private val server = ChannelManagementApi(api)

    @Test fun onlyNamedChannelsHaveLinksAndOnlyTheEditedFieldsAreSent() = runTest {
        val named = channel.copy(teamSlug = "space", slug = "room")
        assertEquals("$SERVER/space/channels/room", named.channelUrl())
        assertNull(named.copy(kind = ChannelKind.Direct).channelUrl())
        assertNull(named.copy(teamSlug = "../").channelUrl())
        val row = JSONObject().put("id", room).put("type", "O").put("team_id", team)
            .put("header", "Old").put("purpose", "Original")
        handle = { method, url, body ->
            if (method == "GET") {
                assertEquals("/channels/$room", url)
            } else {
                assertEquals("PUT", method)
                assertEquals("/channels/$room/patch", url)
                val patch = JSONObject(body)
                assertEquals(1, patch.length())
                assertEquals("New", patch.getString("header"))
                row.put("header", "New")
            }
            row.toString()
        }
        val before = server.description(named)
        val after = before.copy(header = "New")
        row.put("purpose", "Concurrent edit")
        assertEquals(after.copy(purpose = "Concurrent edit"), server.updateDescription(named, before, after))
        assertTrue(runCatching { server.updateDescription(named, before, after) }.exceptionOrNull() is ChannelDetailsConflict)
        assertTrue(runCatching { server.updateDescription(named, before, before.copy(header = "x".repeat(1025))) }.isFailure)
        assertTrue(runCatching { server.description(direct) }.isFailure)
        row.put("team_id", other)
        assertTrue(runCatching { server.description(named) }.isFailure)
        assertEquals(1, history.count { it.startsWith("PUT ") })
    }

    @Test fun movePreservesHiddenRowsUnknownFieldsAndOtherFolders() = runTest {
        var rows = data
        handle = { method, url, body ->
            assertEquals(path, url)
            if (method == "GET") rows else {
                assertEquals("PUT", method)
                val sent = JSONArray(body)
                assertEquals(2, sent.length())
                assertEquals("normal", sent.getJSONObject(0).getString("id"))
                assertEquals(0, sent.getJSONObject(0).getJSONArray("channel_ids").length())
                val changed = sent.getJSONObject(1)
                assertTrue(changed.getBoolean("muted"))
                assertTrue(changed.getBoolean("collapsed"))
                assertEquals(5, changed.getInt("future_key"))
                assertEquals(22, changed.getInt("sort_order"))
                val ids = changed.getJSONArray("channel_ids")
                assertEquals(listOf(room, other), List(ids.length()) { ids.getString(it) })
                val copy = JSONObject(rows)
                copy.getJSONArray("categories").put(2, sent.getJSONObject(0)).put(3, changed)
                rows = copy.toString()
                body
            }
        }
        val moved = server.move(team, user, channel, folders.last())
        assertEquals(listOf(room, other), moved.last().channels)
        assertEquals("Work", moved.last().title)
        assertEquals(folders.take(2), moved.take(2))
        assertEquals(moved, server.move(team, user, channel, folders.last()))
        assertEquals(1, history.count { it.startsWith("PUT ") })
        assertTrue(runCatching { server.move(team, user, channel, folders[1]) }.isFailure)
        assertTrue(runCatching { server.move(team, user, direct, folders[2]) }.isFailure)
        assertTrue(runCatching { server.move(team, user, channel.copy(teamId = other), folders[0]) }.isFailure)
        assertEquals(1, history.count { it.startsWith("PUT ") })
    }

    @Test fun unfavoritingDirectAlreadyInDefaultFolderTouchesOnlyFavorites() = runTest {
        var rows = data
        handle = { method, _, body ->
            if (method == "GET") rows else {
                val changes = JSONArray(body)
                assertEquals(1, changes.length())
                assertEquals("fav", changes.getJSONObject(0).getString("id"))
                val copy = JSONObject(rows)
                copy.getJSONArray("categories").put(0, changes.getJSONObject(0))
                rows = copy.toString()
                body
            }
        }
        val result = server.move(team, user, direct, folders[1], fromFavorites = true)
        assertTrue(result.first().channels.isEmpty())
        assertEquals(listOf(dm, other), result[1].channels)
    }

    @Test fun createRenameSortAndDeleteAreScopedToCustomFolders() = runTest {
        val rows = JSONObject(data)
        handle = { method, url, body ->
            val categories = rows.getJSONArray("categories")
            when (method) {
                "GET" -> rows.toString()
                "POST" -> {
                    assertEquals(path, url)
                    val row = JSONObject(body).put("id", "created")
                    assertEquals(user, row.getString("user_id"))
                    assertEquals(team, row.getString("team_id"))
                    assertEquals("custom", row.getString("type"))
                    categories.put(row)
                    row.toString()
                }
                "PUT" -> {
                    assertEquals("$path/created", url)
                    categories.put(4, JSONObject(body))
                    body
                }
                else -> {
                    assertEquals("DELETE", method)
                    assertEquals("$path/created", url)
                    categories.remove(4)
                    ""
                }
            }
        }
        val created = server.save(team, user, null, "  New  ", FolderSort.Manual).single { it.id == "$team:created" }
        assertEquals("New", created.title)
        val edited = server.save(team, user, created, "Renamed", FolderSort.Alphabetical).single { it.id == created.id }
        assertEquals("Renamed", edited.title)
        assertEquals("alpha", edited.sorting)
        assertTrue(runCatching { server.remove(team, user, created) }.exceptionOrNull() is FolderConflict)
        assertTrue(runCatching { server.remove(team, user, folders.first()) }.isFailure)
        assertTrue(runCatching { server.save(team, user, null, "work", FolderSort.Recent) }.exceptionOrNull() is FolderNameTaken)
        assertEquals(folders, server.remove(team, user, edited))
        assertEquals(listOf("POST $path", "PUT $path/created", "DELETE $path/created"),
            history.filterNot { it.startsWith("GET ") })
    }

    @Test fun malformedOrForeignFoldersNeverBecomeWrites() = runTest {
        for (invalid in listOf(
            data.replace("\"my\"", "\"../my\""),
            data.replace("\"my\"", "\"my\",\"user_id\":\"$other\""),
            data.replace("\"my\"", "\"my\",\"team_id\":\"$other\""),
            data.replace("[\"$room\"]", "\"bad\""),
        )) {
            handle = { method, _, _ -> assertEquals("GET", method); invalid }
            assertTrue(runCatching { server.move(team, user, channel, folders.last()) }.isFailure)
        }
    }

    @Test fun folderOrderPreservesOtherSlotsAndRequiresServerConfirmation() = runTest {
        val rows = JSONObject(data)
        rows.getJSONArray("categories").put(JSONObject().put("type", "future").put("id", "readonly"))
        rows.put("order", JSONArray(listOf("fav", "my", "direct", "readonly", "normal")))
        val before = sidebarFolders(team, user, rows.toString()).filter { it.canReorder }
        assertEquals(listOf("$team:my", "$team:normal"), before.map { it.id })
        val order = before.reversed().map { it.id }
        var persist = false
        handle = { method, url, body ->
            if (method == "GET") {
                assertEquals(path, url)
                rows.toString()
            } else {
                assertEquals("PUT", method)
                assertEquals("$path/order", url)
                assertEquals("""["fav","normal","direct","readonly","my"]""", body)
                if (persist) rows.put("order", JSONArray(body))
                body
            }
        }
        assertTrue(runCatching { server.reorder(team, user, before, order) }.exceptionOrNull() is FolderConflict)
        persist = true
        val saved = server.reorder(team, user, before, order)
        assertEquals(order, saved.filter { it.canReorder }.map { it.id })
        // A retry based on an earlier list cannot overwrite another setup.
        assertTrue(runCatching { server.reorder(team, user, before, order) }.exceptionOrNull() is FolderConflict)
        assertEquals(saved, server.reorder(team, user, before.reversed(), order))
        assertEquals(2, history.count { it.startsWith("PUT ") })
    }

    @Test fun staleMalformedOrPinnedFolderOrderStopsBeforeWriting() = runTest {
        val rows = JSONObject(data)
        val before = folders.filter { it.canReorder }
        val order = before.reversed().map { it.id }
        handle = { method, _, _ -> assertEquals("GET", method); rows.toString() }
        for (invalid in listOf(
            listOf("fav", "direct", "my"), listOf("fav", "normal", "direct", "direct"),
            listOf("fav", "normal", "direct", "../missing"), listOf("fav", "my", "direct", "normal"),
        )) {
            rows.put("order", JSONArray(invalid))
            assertTrue(runCatching { server.reorder(team, user, before, order) }.isFailure)
        }
        rows.put("order", JSONArray(listOf("fav", "direct", "normal", "my")))
        for (invalid in listOf(listOf(order.first()), listOf(order.first(), order.first()),
            listOf(order.first(), "$team:fav"), listOf(order.first(), "$other:normal"))) {
            assertTrue(runCatching { server.reorder(team, user, before, invalid) }.isFailure)
        }
        assertTrue(runCatching { server.reorder(team, user, folders, folders.map { it.id }.reversed()) }.isFailure)
        assertTrue(runCatching { server.reorder(team, user, before.dropLast(1), order) }.isFailure)
        assertTrue(runCatching { server.reorder(team, user, listOf(before.first(), before.last().copy(title = "New")),
            order) }.exceptionOrNull() is FolderConflict)
    }

    @Test fun manualOrderPreservesAbsentChatsAndIndependentServerFields() = runTest {
        val rows = JSONObject(data)
        val categories = rows.getJSONArray("categories")
        val original = listOf(dm, other, room)
        categories.getJSONObject(3).put("channel_ids", JSONArray(original))
        val target = sidebarFolders(team, user, rows.toString()).last()
        val order = listOf(room, dm)
        var persist = false
        handle = { method, url, body ->
            if (method == "GET") rows.toString() else {
                assertEquals("PUT", method)
                assertEquals("$path/my", url)
                val changed = JSONObject(body)
                assertEquals("manual", changed.getString("sorting"))
                assertEquals(JSONArray(listOf(room, other, dm)).toString(), changed.getJSONArray("channel_ids").toString())
                assertTrue(changed.getBoolean("muted"))
                assertTrue(changed.getBoolean("collapsed"))
                assertEquals(5, changed.getInt("future_key"))
                if (persist) categories.put(3, changed)
                body
            }
        }
        assertTrue(runCatching { server.reorderChats(team, user, target, order) }.exceptionOrNull() is FolderConflict)
        persist = true
        val saved = server.reorderChats(team, user, target, order)
        assertEquals(listOf(room, other, dm), saved.last().channels)
        assertEquals(saved, server.reorderChats(team, user, saved.last(), order))
        assertTrue(runCatching { server.reorderChats(team, user, target, order) }.exceptionOrNull() is FolderConflict)
        assertEquals(2, history.count { it.startsWith("PUT ") })
    }

    @Test fun changingMembershipRejectsStaleDeletesAndChannelOrders() = runTest {
        val rows = JSONObject(data)
        val chats = listOf(room, other)
        rows.getJSONArray("categories").getJSONObject(3).put("channel_ids", JSONArray(chats))
        handle = { method, _, _ -> assertEquals("GET", method); rows.toString() }
        val target = folders.last()
        assertTrue(runCatching { server.remove(team, user, target) }.exceptionOrNull() is FolderConflict)
        assertTrue(runCatching { server.reorderChats(team, user, target, chats) }.exceptionOrNull() is FolderConflict)
        for (invalid in listOf(listOf(room, room), listOf(room, dm), emptyList())) {
            assertTrue(runCatching { server.reorderChats(team, user, target.copy(channels = chats), invalid) }.isFailure)
        }
        assertTrue(runCatching { server.reorderChats(team, user, folders[1], listOf(dm, other)) }.isFailure)
    }

    @Test fun muteKeepsUnrelatedNotificationSettingsAndChecksTheSubject() = runTest {
        val settings = JSONObject().put("mark_unread", "all").put("desktop", "default").put("push", "all")
        val current = JSONObject().put("channel_id", room).put("user_id", user).put("notify_props", settings)
        handle = { method, url, body ->
            if (method == "GET") current.toString() else {
                assertEquals("PUT", method)
                assertEquals("/channels/$room/members/$user/notify_props", url)
                val props = JSONObject(body)
                assertEquals("default", props.getString("desktop"))
                assertEquals("all", props.getString("push"))
                settings.put("mark_unread", props.getString("mark_unread"))
                """{"status":"OK"}"""
            }
        }
        server.mute(room, user, true)
        assertEquals("mention", settings.getString("mark_unread"))
        server.mute(room, user, true)
        server.mute(room, user, false)
        assertEquals("all", settings.getString("mark_unread"))
        current.put("user_id", other)
        assertTrue(runCatching { server.mute(room, user, true) }.isFailure)
        assertEquals(2, history.count { it.startsWith("PUT ") })
    }

    @Test fun publicSearchAndJoinPreserveTeamUserAndChannel() = runTest {
        val result = """[
            {"id":"$room","type":"O","name":"work","team_id":"$team"},
            {"id":"$other","type":"O","name":"work","team_id":"$other"},
            {"id":"$other","type":"P","name":"private","team_id":"$team"},
            {"id":"$dm","type":"O","name":"archived","team_id":"$team","delete_at":3}
        ]"""
        handle = { method, url, body ->
            when (url) {
                "/teams/$team/channels?page=0&per_page=50" -> { assertEquals("GET", method); result }
                "/teams/$team/channels/search" -> {
                    assertEquals("POST", method)
                    assertEquals("work", JSONObject(body).getString("term"))
                    result
                }
                else -> {
                    assertEquals("POST", method)
                    assertEquals("/channels/$room/members", url)
                    assertEquals(user, JSONObject(body).getString("user_id"))
                    body
                }
            }
        }
        val public = server.browse(team, "", 0)
        assertFalse(public.more)
        assertEquals(room, public.rows.single().id)
        assertEquals(public, server.browse(team, " work ", 0))
        server.join(room, user)
        handle = { _, _, _ -> """{"channel_id":"$other","user_id":"$user"}""" }
        assertTrue(runCatching { server.join(room, user) }.isFailure)
    }

    @Test fun channelDetailsRejectForeignPinsFilesAndInactiveMembers() = runTest {
        val items = """{"$user":{"id":"$user","channel_id":"$room","message":"Here","create_at":5,"name":"notes.txt"},
            "$other":{"id":"$other","channel_id":"$team","message":"Foreign","create_at":7,"name":"secret.txt"}}"""
        handle = { _, url, body ->
            when (url) {
                "/users?in_channel=$room&page=1&per_page=50" -> """[{"id":"$user","username":"u","last_name":"X"},
                    {"id":"$other","username":"old","delete_at":1}]"""
                "/channels/$room/pinned" -> """{"posts":$items,"order":["$other","$user"]}"""
                "/teams/$team/files/search" -> {
                    val terms = JSONObject(body)
                    assertEquals("channel:$room", terms.getString("terms"))
                    assertEquals(1, terms.getInt("page"))
                    """{"file_infos":$items,"order":["$user","$other"]}"""
                }
                else -> error(url)
            }
        }
        assertEquals("X", server.members(room, 1).rows.single().title)
        assertEquals("Here", server.pins(room).rows.single().text)
        assertEquals("notes.txt", server.files(room, team, 1).rows.single().name)
    }

    private val memory = object : FeatureCache {
        override suspend fun read(key: String): String? = null
        override suspend fun write(key: String, data: String) {}
        override suspend fun remove(key: String) {}
    }

    @Test fun leaveIsOneShotAndRejectsDefaultChannelsDirectMessagesAndInvalidTargets() = runTest {
        val named = channel.copy(slug = "public-channel")
        var calls = 0
        val remote = ChannelManagementApi(AccountApi("test") { req ->
            calls++
            assertEquals("DELETE", req.method)
            assertEquals("/api/v4/channels/$room/members/$user", req.url.encodedPath)
            assertEquals("Bearer test", req.header("Authorization"))
            assertTrue(req.body!!.isOneShot())
            assertEquals(0L, req.body!!.contentLength())
            """{"status":"OK"}"""
        })
        for (invalid in listOf(channel, named.copy(slug = "town-square"), named.copy(slug = "TOWN-SQUARE"),
            named.copy(id = "../"), named.copy(teamId = ""), named.copy(kind = ChannelKind.Direct),
            named.copy(kind = ChannelKind.Group))) {
            assertFalse(invalid.canLeave)
            assertTrue(runCatching { remote.leave(invalid, user) }.isFailure)
        }
        assertTrue(runCatching { remote.leave(named, "../") }.isFailure)
        assertEquals(0, calls)
        remote.leave(named, user)
        remote.leave(named.copy(kind = ChannelKind.Private), user)
        assertEquals(2, calls)
    }

    @Test fun onlyConfirmedLeaveRemovesAChannelAndClosesItsOwnInfoPanel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sidebar = SidebarReader(backgroundScope, ChatHttp { _, _ -> throw IOException() }, memory, {}, dispatcher)
        val manager = ChannelManager(backgroundScope, api, sidebar, {}, dispatcher)
        val named = channel.copy(slug = "room")
        val current = directory.copy(channels = listOf(named, direct))
        val departed = mutableListOf<String>()
        val notices = mutableListOf<ChannelNotice>()
        backgroundScope.launch { manager.left.collect { departed += it } }
        backgroundScope.launch { manager.feedback.collect { notices += it } }
        manager.bind(current, team)
        manager.info(room)
        manager.requestLeave(named)
        manager.cancelLeave()
        manager.confirmLeave()
        manager.requestLeave(named)
        manager.bind(current.copy(channels = listOf(direct)), team)
        assertNull(manager.leaving)
        manager.confirmLeave()
        manager.bind(current, team)
        manager.requestLeave(named)
        manager.bind(current.copy(selfId = other), team)
        assertNull(manager.leaving)
        manager.confirmLeave()
        runCurrent()
        assertTrue(history.isEmpty())

        manager.bind(current, team)
        manager.info(room)
        handle = { _, _, _ -> """{"status":"FAIL"}""" }
        manager.requestLeave(named)
        manager.confirmLeave()
        runCurrent()
        assertEquals(ChannelNotice.Failed, notices.single())
        assertTrue(departed.isEmpty())
        assertEquals(ChannelPanel.Info(room), manager.panel)

        val ack = CompletableDeferred<String>()
        handle = { _, _, _ -> ack.await() }
        manager.requestLeave(named)
        manager.bind(current.copy(channels = listOf(named.copy(updatedAt = 50), direct)), team)
        repeat(2) { manager.confirmLeave() }
        runCurrent()
        assertTrue(manager.busy)
        assertNull(manager.leaving)
        assertTrue(departed.isEmpty())
        assertEquals(ChannelPanel.Info(room), manager.panel)
        ack.complete("""{"status":"OK"}""")
        runCurrent()
        assertEquals(listOf(room), departed)
        assertEquals(ChannelNotice.Left, notices.last())
        assertNull(manager.panel)
        assertFalse(manager.busy)
        assertEquals(List(2) { "DELETE /channels/$room/members/$user" }, history)
    }

    @Test fun leaveCannotAffectAnotherAccountOrDismissAnUnrelatedPanel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sidebar = SidebarReader(backgroundScope, ChatHttp { _, _ -> throw IOException() }, memory, {}, dispatcher)
        val manager = ChannelManager(backgroundScope, api, sidebar, {}, dispatcher)
        val named = channel.copy(slug = "room", kind = ChannelKind.Private)
        val current = directory.copy(channels = listOf(named, direct))
        val departed = mutableListOf<String>()
        backgroundScope.launch { manager.left.collect { departed += it } }
        for (switch in listOf(true, false)) {
            val ack = CompletableDeferred<String>()
            manager.bind(current, team)
            manager.info(room)
            handle = { _, _, _ -> ack.await() }
            manager.requestLeave(named)
            manager.confirmLeave()
            runCurrent()
            if (switch) manager.bind(current.copy(selfId = other), team)
            manager.info(dm)
            ack.complete("""{"status":"OK"}""")
            runCurrent()
            assertEquals(ChannelPanel.Info(dm), manager.panel)
            assertEquals(if (switch) emptyList<String>() else listOf(room), departed)
        }
    }

    @Test fun earlierSidebarReadsCannotRollBackConfirmedChanges() = runTest {
        val request = CompletableDeferred<Unit>()
        val sidebar = SidebarReader(backgroundScope, ChatHttp { url, _ ->
            request.await()
            if (url == path) data else """[{"channel_id":"$room","msg_count":24,"notify_props":{"mark_unread":"all"}}]"""
        }, memory, {}, StandardTestDispatcher(testScheduler))
        sidebar.refresh(directory)
        runCurrent()
        val changed = folders.last().copy(title = "Renamed")
        sidebar.confirmedFolders(user, team, folders.dropLast(1) + changed)
        sidebar.confirmedMute(user, room, true)
        request.complete(Unit)
        runCurrent()
        assertEquals(changed, sidebar.state.value.folders.last())
        assertEquals(ChatBadge(6, muted = true, includesReplies = true), sidebar.state.value.badges[room])
        sidebar.confirmedMute(other, room, false)
        assertTrue(sidebar.state.value.badges.getValue(room).muted)
        sidebar.refresh(directory)
        runCurrent()
        assertFalse(sidebar.state.value.badges.getValue(room).muted)
        assertEquals(folders, sidebar.state.value.folders)
    }

    @Test fun orderSurvivesOfflineRestoreAndStaysScopedToTheOwner() = runTest {
        val persisted = mutableMapOf<String, String>()
        val storage = object : FeatureCache {
            override suspend fun read(key: String) = persisted[key]
            override suspend fun write(key: String, data: String) { persisted[key] = data }
            override suspend fun remove(key: String) { persisted.remove(key) }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun offline() = SidebarReader(backgroundScope, ChatHttp { _, _ -> error("Unexpected network request") },
            storage, {}, dispatcher)
        val sidebar = offline()
        sidebar.restore(directory)
        val ordered = folders.reversed().map {
            if (it.type == "custom") it.copy(channels = listOf(dm, other, room), sorting = "manual") else it
        }
        backgroundScope.launch { sidebar.confirmedFolders(user, team, ordered) }
        runCurrent()
        val restored = offline()
        restored.restore(directory)
        runCurrent()
        assertEquals(ordered, restored.state.value.folders)
        restored.restore(directory.copy(selfId = other))
        runCurrent()
        assertTrue(restored.state.value.folders.isEmpty())
    }

    @Test fun busyJoinCannotDuplicateOrNavigateAfterDialogDismissal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sidebar = SidebarReader(backgroundScope, ChatHttp { _, _ -> throw IOException() }, memory, {}, dispatcher)
        var expired = 0
        val manager = ChannelManager(backgroundScope, api, sidebar, { expired++ }, dispatcher)
        manager.bind(directory, team)
        val wait = CompletableDeferred<Unit>()
        var opened = ""
        manager.browse()
        handle = { _, _, body -> wait.await(); body }
        repeat(2) { manager.join(other) { opened = it; true } }
        runCurrent()
        assertTrue(manager.busy)
        assertEquals(1, history.size)
        manager.close()
        wait.complete(Unit)
        runCurrent()
        assertFalse(manager.busy)
        assertEquals("", opened)
        manager.browse()
        val updating = CompletableDeferred<Unit>()
        manager.openExisting(other) { updating.await(); opened = it; true }
        runCurrent()
        assertEquals(1, history.size) // A stale Open button must never rejoin a channel.
        manager.close()
        updating.complete(Unit)
        runCurrent()
        assertEquals("", opened)
        assertFalse(manager.busy)
        manager.browse()
        handle = { _, _, _ -> throw ChatHttpException(401) }
        manager.join(other) { error("Expired session cannot navigate") }
        runCurrent()
        assertEquals(1, expired)
    }
}
