package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SidebarTest {
    private val team = "a".repeat(26)
    private val other = "b".repeat(26)
    private val first = ChatChannel("c1", ChannelKind.Public, "Alpha", 1, teamName = "One", teamId = team,
        totalCount = 100, totalRootCount = 50)
    private val second = first.copy(id = "c2", kind = ChannelKind.Private, title = "Beta", updatedAt = 2)
    private val third = first.copy(id = "c3", title = "Gamma", updatedAt = 3)
    private val direct = ChatChannel("dm", ChannelKind.Direct, "Chat", 7, "peer", totalCount = 30)
    private val group = ChatChannel("gm", ChannelKind.Group, "Group", 8)
    private val directory = Directory(listOf(first, third, second, direct, group), "me", 10)
    private val endpoint = "/users/me/teams/$team/channels"
    private val categories = """{
        "order":["fav","custom","normal","direct"],
        "categories":[
            {"id":"direct","type":"direct_messages","channel_ids":["dm","gm"]},
            {"id":"normal","type":"channels","channel_ids":["c1","c2","c3"]},
            {"id":"custom","type":"custom","sorting":"manual","collapsed":true,
                "display_name":"My folder","channel_ids":["c2","c1","gone","c2"]},
            {"id":"fav","type":"favorites","channel_ids":["dm"]}
        ]
    }"""
    private val memberships = """[
        {"channel_id":"c1","user_id":"me","msg_count":80,"msg_count_root":44,
            "mention_count":8,"mention_count_root":3,"notify_props":{"secret":"private"}},
        {"channel_id":"dm","msg_count":27,"mention_count":1}
    ]"""

    @Test fun targetedActivityChecksIdentityAndDoesNotOverwriteNewerReadOrMute() = runTest {
        val user = "u".repeat(26)
        val id = "c".repeat(26)
        val channel = first.copy(id = id)
        val initial = Directory(listOf(channel, second), user, 1)
        val storage = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val calls = mutableListOf<String>()
        val member = JSONObject("""{"channel_id":"$id","user_id":"$user","msg_count":99,"msg_count_root":49,
            "mention_count":3,"mention_count_root":1,"last_viewed_at":60,"notify_props":{}}""")
        val http = ChatHttp { path, _ ->
            calls += path
            when (path) {
                "/channels/$id" -> """{"id":"$id","team_id":"$team","total_msg_count":104,
                    "total_msg_count_root":51,"last_post_at":90}"""
                "/channels/$id/members/$user" -> member.toString()
                else -> error("Unexpected request")
            }
        }
        val sidebar = SidebarReader(backgroundScope, http, storage, {}, StandardTestDispatcher(testScheduler))
        sidebar.restore(initial)
        runCurrent()
        sidebar.markRead(second.id, 70)
        val stream = sidebar.streamRevision
        assertNull(sidebar.activity(initial, listOf("x".repeat(26))))
        val rows = sidebar.activity(initial, listOf(id))!!
        assertEquals(listOf("/channels/$id", "/channels/$id/members/$user"), calls)
        val updated = initial.copy(channels = listOf(rows.single().channel, second))
        assertEquals(channel.copy(updatedAt = 90, totalCount = 104, totalRootCount = 51), rows.single().channel)
        assertTrue(sidebar.applyActivity(updated, rows, stream))
        assertEquals(ChatBadge(2, 1, 60), sidebar.state.value.badges[id])
        assertEquals(70L, sidebar.state.value.badges[second.id]?.lastViewedAt)
        val stale = sidebar.activity(updated, listOf(id))!!
        sidebar.markRead(id, 90)
        assertFalse(sidebar.applyActivity(updated, stale, stream))
        assertEquals(0L, sidebar.state.value.badges[id]?.unread)
        val afterRead = sidebar.activity(updated, listOf(id))!!
        sidebar.confirmedMute(user, id, true)
        assertFalse(sidebar.applyActivity(updated, afterRead, stream))
        assertTrue(sidebar.state.value.badges.getValue(id).muted)
        val beforeRewind = sidebar.activity(updated, listOf(id))!!
        sidebar.markUnread(rows.single().channel, UnreadEvent(user, 40, msgCountRoot = 47, mentionCountRoot = 2))
        assertFalse(sidebar.applyActivity(updated, beforeRewind, stream))
        assertEquals(4L, sidebar.state.value.badges[id]?.unread)
        val beforeDisconnect = sidebar.activity(updated, listOf(id))!!
        sidebar.resetStream()
        assertFalse(sidebar.applyActivity(updated, beforeDisconnect, stream))
        member.put("user_id", "other")
        assertNull(sidebar.activity(updated, listOf(id)))
        member.put("user_id", user).remove("mention_count_root")
        assertNull(sidebar.activity(updated, listOf(id)))
    }

    @Test fun manualOrderAndFavoritesTakePriorityOverDefaults() {
        val state = SidebarState(folders = sidebarFolders(team, "me", categories))
        val sections = sidebarSections(directory, state)
        assertEquals(listOf("Избранное", "My folder", "Каналы", "Личные сообщения"), sections.map { it.title })
        assertEquals(listOf(listOf(direct), listOf(second, first), listOf(third), listOf(group)),
            sections.map { it.channels })
        assertTrue(sections[1].folded)
        val expanded = state.copy(folds = mapOf(sections[1].id to false))
        assertFalse(sidebarSections(directory, expanded)[1].folded)
    }

    @Test fun otherTeamCannotAdoptPublicChannelsOrDuplicateDirectMessages() {
        val cross = first.copy(id = "c4", teamName = "Two", teamId = other)
        val data = """{"categories":[
            {"id":"work","type":"custom","display_name":"Work","channel_ids":["dm","c4","c1"]},
            {"id":"invalid","user_id":"different","type":"favorites","channel_ids":["gm"]}
        ]}"""
        val folders = sidebarFolders(team, "me", categories.replace("""["dm"]""", "[]")) +
            sidebarFolders(other, "me", data)
        val all = directory.copy(channels = directory.channels + cross)
        val sections = sidebarSections(all, SidebarState(folders = folders))
        val workspace = sections.single { it.workspace }
        assertTrue(workspace.folded)
        assertEquals("Two", workspace.title)
        assertEquals(listOf(direct, cross), workspace.channels)
        assertEquals(all.channels.map { it.id }.sorted(), sections.flatMap { it.channels }.map { it.id }.sorted())
        val expanded = sidebarSections(all, SidebarState(folders = folders, folds = mapOf(workspace.id to false)))
        assertEquals(listOf(direct, cross), expanded.single { it.title == "Work" && it.parentId == workspace.id }.channels)
        assertEquals(all.channels.map { it.id }.sorted(),
            expanded.filterNot { it.workspace }.flatMap { it.channels }.map { it.id }.sorted())
    }

    @Test fun alphabeticalTeamsFollowMergedFavoritesAndDirects() {
        val primaryChannels = directory.channels.map {
            if (it.teamId == team) it.copy(teamSlug = "zebra", teamName = "acme") else it
        }
        val beta = first.copy(id = "c4", title = "Sketches", teamId = other, teamName = "Beta", teamSlug = "designers")
        val alpha = first.copy(id = "c5", title = "Engineering", teamId = "third", teamName = "Alpha")
        val extra = beta.copy(id = "c6", title = "Pinned")
        val all = directory.copy(channels = listOf(beta, alpha, extra) + primaryChannels)
        val folders = sidebarFolders(other, "me", """{"categories":[
            {"id":"work","type":"custom","display_name":"Team folder","collapsed":true,"channel_ids":["c4"]},
            {"id":"secondary","type":"favorites","channel_ids":["c6","dm"]}
        ]}""") + sidebarFolders(team, "me", categories.replace(
            """["fav","custom","normal","direct"]""", """["direct","custom","normal","fav"]"""
        ))
        val state = SidebarState(folders = folders)
        val sections = sidebarSections(all, state)
        assertEquals(listOf("Избранное", "My folder", "Каналы", "Личные сообщения", "Alpha", "Beta"),
            sections.map { it.title })
        assertEquals(listOf("dm", "c6"), sections.first().channels.map { it.id })
        assertEquals(listOf("c2", "c1"), sections[1].channels.map { it.id })
        assertTrue(sections.takeLast(2).all { it.workspace && it.folded })
        assertEquals(all.channels.map { it.id }.sorted(), sections.flatMap { it.channels }.map { it.id }.sorted())

        for (query in listOf("SKETCH", "Team folder")) {
            val results = sidebarSections(all, state, query)
            assertEquals(listOf("Beta", "Team folder"), results.map { it.title })
            assertTrue(results.none { it.folded })
            assertEquals(listOf(beta), results.last().channels)
        }
        assertEquals(listOf("Избранное", "Beta", "Team folder"), sidebarSections(all, state, "designers").map { it.title })
        assertEquals(emptyList<SidebarSection>(), sidebarSections(all, state, "unmatched"))
        assertEquals(sections, sidebarSections(all, state))
    }

    @Test fun alphabeticalAndRecentModesUseCurrentProfileNamesAndLocalActivity() {
        val data = """{"categories":[
            {"id":"custom","type":"custom","sorting":"alpha","display_name":"Work","channel_ids":["c2","dm"]},
            {"id":"normal","type":"channels","sorting":"recent","channel_ids":null}
        ]}"""
        val state = SidebarState(folders = sidebarFolders(team, "me", data))
        val sections = sidebarSections(directory.copy(names = mapOf("peer" to "ada")), state)
        assertEquals(listOf(direct, second), sections[0].channels)
        assertEquals(listOf(third, first), sections[1].channels)
        assertEquals(listOf(group), sections[2].channels)
        val fallback = sidebarSections(directory, SidebarState())
        assertEquals(listOf("Public", "Private", "Direct"), fallback.map { it.id })
        assertEquals(listOf(third, first), fallback[0].channels)
        assertEquals(listOf(group, direct), fallback.last().channels)
    }

    @Test fun muteChangesOnlyExpandedChannelPreviewsAndKeepsServerOrderWithinEachGroup() {
        val fourth = first.copy(id = "c4", title = "Delta", updatedAt = 4)
        val chats = directory.copy(channels = listOf(first, second, third, fourth))
        val manual = listOf(second, first, fourth, third)
        val folder = SidebarFolder("work", team, "custom", "Work", "manual", false, manual.map { it.id })
        val badges = mapOf(
            second.id to ChatBadge(4, 1, muted = true), third.id to ChatBadge(muted = true),
            fourth.id to ChatBadge(2, 1),
        )
        for ((sorting, order) in listOf(
            "manual" to manual,
            "alpha" to listOf(first, second, fourth, third),
            "recent" to listOf(fourth, third, second, first),
        )) {
            val state = SidebarState(listOf(folder.copy(sorting = sorting)), badges)
            val section = sidebarSections(chats, state).single()
            val (muted, active) = order.partition { it == second || it == third }
            assertEquals(active + muted, section.preview(badges))
            assertEquals(order, section.channels)
            assertEquals(order, section.preview(emptyMap()))
            assertEquals(listOf(fourth), section.preview(badges, expanded = false))
            assertEquals(ChatBadge(2, 1), section.channels.totalBadge(badges))
            assertEquals(order, sidebarSections(chats, state, "Work").single().preview(badges))
        }
        val favorite = folder.copy(type = "favorites")
        assertEquals(manual, sidebarSections(chats, SidebarState(listOf(favorite))).single().preview(badges))
    }

    @Test fun onlyPublicAndPrivateChannelsMoveInDefaultFallbackAndMixedFolders() {
        val badges = mapOf(third.id to ChatBadge(muted = true), direct.id to ChatBadge(muted = true),
            group.id to ChatBadge(2, muted = true))
        val fallback = sidebarSections(directory, SidebarState())
        assertEquals(listOf(first, third), fallback.first().preview(badges))
        assertEquals(listOf(group, direct), fallback.last().preview(badges))
        val folder = SidebarFolder("normal", team, "channels", "", "manual", false, listOf(third.id, second.id, first.id))
        val normal = sidebarSections(directory, SidebarState(listOf(folder))).first()
        assertEquals(listOf(second, first, third), normal.preview(badges))
        val mixed = folder.copy(type = "custom", channels = listOf(direct.id, third.id, group.id, first.id))
        val custom = sidebarSections(directory, SidebarState(listOf(mixed))).first()
        assertEquals(listOf(direct, group, first, third), custom.preview(badges))
    }

    @Test fun directLimitCombinesGroupsAndPeopleAndPreservesUnreadAndSearch() {
        val chats = (1..556).map {
            val template = if (it % 2 == 0) direct else group
            template.copy(id = "chat-$it", title = "Contact $it", updatedAt = it.toLong())
        }
        val all = directory.copy(channels = chats + first)
        val server = SidebarFolder("personal", team, "direct_messages", "Личные сообщения", "alpha", false,
            listOf("chat-2", "chat-555"))
        val badges = mapOf(
            "chat-555" to ChatBadge(1), "chat-3" to ChatBadge(4, muted = true), "chat-2" to ChatBadge(mentions = 1),
        )
        for (folders in listOf(emptyList(), listOf(server))) {
            val sidebar = SidebarState(folders = folders, badges = badges)
            val section = sidebarSections(all, sidebar).single { it.recentDirects }
            assertEquals(chats.asReversed(), section.channels)
            assertEquals(chats.takeLast(15).asReversed() + chats[2], section.preview(badges))
            assertEquals(listOf(chats[554]), section.preview(badges, expanded = false))
            assertEquals(chats.asReversed(), sidebarSections(all, sidebar, "Contact").single().preview(badges))
        }
        val favorite = server.copy(type = "favorites", id = "fav", title = "Избранное", sorting = "manual",
            channels = chats.take(20).map { it.id })
        val custom = favorite.copy(type = "custom", id = "work", title = "Команда",
            channels = chats.slice(20 until 40).map { it.id })
        val sections = sidebarSections(all, SidebarState(listOf(server, favorite, custom), badges))
        assertEquals(chats.take(20), sections.first().preview(badges))
        assertEquals(chats.slice(20 until 40), sections[1].preview(badges))
        assertEquals(chats.takeLast(15).asReversed(), sections.last().preview(badges))
    }

    @Test fun implicitMentionsAreNotDisplayedOrCountedAfterLocalProgress() {
        val raw = SidebarState(badges = mapOf(
            direct.id to ChatBadge(4, 4, 3), group.id to ChatBadge(2, 2, 3, muted = true),
            first.id to ChatBadge(0, 1), second.id to ChatBadge(1, 1),
        ))
        val updated = raw.withProgress(mapOf(
            direct.id to ReadPosition(direct.id, "p5", 5, 3, 2),
            group.id to ReadPosition(group.id, "p8", 8, 3, 2),
        ))
        assertEquals(ChatBadge(2, 0, 3), direct.listBadge(updated.badges))
        assertNull(group.listBadge(updated.badges))
        assertEquals(ChatBadge(0, 1), first.listBadge(updated.badges))
        assertEquals(ChatBadge(1, 1), second.listBadge(updated.badges))
        assertEquals(ChatBadge(4, 4, 3), raw.badges[direct.id])
        assertEquals(ChatBadge(0, 2, 3, muted = true), updated.badges[group.id])
    }

    @Test fun foldedFolderShowsOnlyUnmutedUnreadAndPreservesMuteOffline() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val cache = MemorySidebarCache()
        val response = """[
            {"channel_id":"c1","msg_count_root":48,"notify_props":{"mark_unread":"mention","extra":"private"}},
            {"channel_id":"c2","msg_count_root":50,"mention_count_root":1,"notify_props":{"mark_unread":"all"}},
            {"channel_id":"c3","msg_count_root":50,"notify_props":{"mark_unread":"mention"}}
        ]"""
        val http = ChatHttp { path, _ -> if (path.endsWith("categories")) categories else response }
        val reader = SidebarReader(backgroundScope, http, cache, {}, io)
        reader.refresh(directory)
        runCurrent()
        val state = reader.state.value
        assertEquals(ChatBadge(2, muted = true), state.badges["c1"])
        assertEquals(ChatBadge(muted = true), state.badges["c3"])
        val folder = sidebarSections(directory, state)[1]
        assertEquals(listOf(second), folder.preview(state.badges))
        assertEquals(listOf(second, first), folder.preview(state.badges, expanded = true))
        assertTrue(folder.preview(emptyMap()).isEmpty())
        assertTrue(folder.copy(workspace = true).preview(state.badges).isEmpty())
        assertFalse(cache.data.values.any { it.contains("private") })
        val offline = SidebarReader(backgroundScope, http, cache, {}, io)
        offline.restore(directory)
        runCurrent()
        assertEquals(state, offline.state.value)
        offline.markRead("c1", 5)
        assertEquals(ChatBadge(lastViewedAt = 5, muted = true), offline.state.value.badges["c1"])
    }

    @Test fun badgesCountRootPostsAndExcludeOtherAccountsAndAbsentChannels() {
        assertEquals(mapOf("c1" to ChatBadge(6, 3), "dm" to ChatBadge(3, 1)),
            sidebarBadges(team, directory, memberships))
        val mismatches = """[
            {"channel_id":"c1","msg_count_root":51,"mention_count_root":0,"mention_count":3},
            {"channel_id":"c2","msg_count":99,"mention_count":2},
            {"channel_id":"dm","user_id":"other","msg_count":0,"mention_count":2},
            {"channel_id":"unknown","msg_count":0,"mention_count":8}
        ]"""
        assertEquals(mapOf("c2" to ChatBadge(1, 2, includesReplies = true)), sidebarBadges(team, directory, mismatches))
        val seen = """[{"channel_id":"c1","msg_count_root":50,"last_viewed_at":101},
                      {"channel_id":"c2","msg_count_root":49,"last_viewed_at":84}]"""
        assertEquals(mapOf("c1" to ChatBadge(lastViewedAt = 101), "c2" to ChatBadge(1, 0, 84)),
            sidebarBadges(team, directory, seen))
    }

    @Test fun explicitUnreadBeatsOlderRestAndReadReceiptButAllowsNextReconciliation() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val cache = MemorySidebarCache()
        cache.data["sidebar:me:data"] = """{"folders":[],"badges":{"c1":[0,0,40,true]}}"""
        val wait = CompletableDeferred<Unit>()
        val http = ChatHttp { path, _ ->
            if (path.endsWith("categories")) categories else {
                wait.await()
                """[{"channel_id":"c1","msg_count_root":50,"last_viewed_at":40},
                    {"channel_id":"c2","msg_count_root":49,"last_viewed_at":30}]"""
            }
        }
        val reader = SidebarReader(backgroundScope, http, cache, {}, io)
        reader.refresh(directory)
        runCurrent()
        val before = reader.state.value.badges.getValue("c1")
        val rewind = UnreadEvent("me", 20, 95, 48, 3, 1)
        reader.markUnread(first, rewind)
        val badge = ChatBadge(2, 1, 20, muted = true)
        assertEquals(badge, reader.state.value.badges["c1"])
        reader.markRead("c1", 50, expected = before)
        wait.complete(Unit)
        runCurrent()
        assertEquals(badge, reader.state.value.badges["c1"])
        assertEquals(ChatBadge(1, 0, 30), reader.state.value.badges["c2"])
        val offline = SidebarReader(backgroundScope, http, cache, {}, io)
        offline.restore(directory)
        runCurrent()
        assertEquals(badge, offline.state.value.badges["c1"])
        reader.refresh(directory)
        runCurrent()
        assertEquals(ChatBadge(lastViewedAt = 40), reader.state.value.badges["c1"])
    }

    @Test fun readReceiptChecksCountsAndCursorIndependentlyAndKeepsMute() = runTest {
        val cache = MemorySidebarCache()
        cache.data["sidebar:me:data"] = """{"folders":[],"badges":{"c1":[0,0,40,true]}}"""
        val reader = SidebarReader(backgroundScope, ChatHttp { _, _ -> error("Unexpected network") },
            cache, {}, StandardTestDispatcher(testScheduler))
        reader.restore(directory)
        reader.markUnread(first, UnreadEvent(null, 20, msgCountRoot = 48, mentionCountRoot = 1))
        runCurrent()
        val badge = ChatBadge(2, 1, 20, muted = true)
        reader.markRead("c1", 50, expected = badge.copy(lastViewedAt = 21))
        assertEquals(badge, reader.state.value.badges["c1"])
        reader.markRead("c1", 50, expected = badge.copy(unread = 1, mentions = 0))
        assertEquals(ChatBadge(1, 1, 50, muted = true), reader.state.value.badges["c1"])
        reader.markUnread(first, UnreadEvent(null, 20, msgCountRoot = 48, mentionCountRoot = 1))
        reader.markRead("c1", 50, expected = badge.copy(unread = 1))
        assertEquals(ChatBadge(1, 0, 50, muted = true), reader.state.value.badges["c1"])
        reader.markUnread(first, UnreadEvent(null, 20, msgCountRoot = 48, mentionCountRoot = 1))
        reader.markRead("c1", 50, expected = badge.copy(muted = false))
        assertEquals(ChatBadge(lastViewedAt = 50, muted = true), reader.state.value.badges["c1"])
    }

    @Test fun rootAndTotalCountersStayPairedForRestAndSocket() = runTest {
        val reader = SidebarReader(backgroundScope, ChatHttp { _, _ -> error("Unexpected network") },
            MemorySidebarCache(), {}, StandardTestDispatcher(testScheduler))
        reader.restore(directory)
        runCurrent()
        val data = """[{"channel_id":"c1","msg_count":99,"msg_count_root":49,
            "mention_count":1,"mention_count_root":0,"last_viewed_at":20}]"""
        val rewind = UnreadEvent("me", 20, 99, 49, 1, 0)
        for (channel in listOf(first, first.copy(totalRootCount = 0))) {
            val expected = ChatBadge(1, if (channel.totalRootCount > 0) 0 else 1, 20,
                includesReplies = channel.totalRootCount == 0L)
            val single = directory.copy(channels = listOf(channel))
            assertEquals(expected, sidebarBadges(team, single, data)[channel.id])
            reader.markUnread(channel, rewind)
            assertEquals(expected, reader.state.value.badges[channel.id])
        }
        reader.markUnread(first, rewind.copy(userId = "other"))
        reader.markUnread(first, rewind.copy(mentionCountRoot = null))
        assertEquals(ChatBadge(1, 1, 20, includesReplies = true), reader.state.value.badges[first.id])
    }

    @Test fun checkMembershipDoesNotReadPostsOrLeakBodiesAndSurvivesAnOfflineRestart() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val cache = MemorySidebarCache()
        val id = "c".repeat(26)
        val post = "p".repeat(26)
        val room = first.copy(id = id, updatedAt = 14)
        val known = directory.copy(channels = listOf(room))
        val calls = mutableListOf<String>()
        val http = ChatHttp { path, _ ->
            calls += path
            when {
                path.endsWith("/categories") -> """{"categories":[]}"""
                path.endsWith("/members") -> """[{"channel_id":"$id","msg_count_root":49,"last_viewed_at":12}]"""
                path.startsWith("/channels/$id/posts?per_page=3&") ->
                    """{"order":["$post"],"posts":{"$post":{"id":"$post","channel_id":"$id",
                        "create_at":14,"type":"system_add_to_channel","message":"private body"}},"prev_post_id":""}"""
                else -> error("Unexpected endpoint")
            }
        }
        val reader = SidebarReader(backgroundScope, http, cache, {}, io) { true }
        reader.refresh(known, false)
        runCurrent()
        assertEquals(1L, reader.state.value.badges[id]?.unread)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(setOf("$endpoint/categories", "$endpoint/members",
            "/channels/$id/posts?per_page=3&collapsedThreads=true&skipFetchThreads=true"), calls.toSet())
        assertEquals(3, calls.size)
        assertEquals(1L, reader.state.value.badges[id]?.unread)
        assertFalse(reader.state.value.forList(known).badges.getValue(id).hasUnread())
        assertFalse(cache.data.values.any { it.contains("private body") })
        val offline = SidebarReader(backgroundScope, http, cache, {}, io) { false }
        offline.restore(known)
        runCurrent()
        assertFalse(offline.state.value.forList(known).badges.getValue(id).hasUnread())
        offline.markUnread(room, UnreadEvent(null, 11, msgCountRoot = 48, mentionCountRoot = 0))
        assertEquals(2L, offline.state.value.forList(known).badges[id]?.unread)
        assertEquals(3, calls.size)
    }

    @Test fun confirmedReadWinsAgainstInflightMembershipButNextExplicitUnreadIsAuthoritative() = runTest {
        val wait = CompletableDeferred<Unit>()
        val cache = MemorySidebarCache()
        val io = StandardTestDispatcher(testScheduler)
        var lastViewed = 11
        var calls = 0
        val http = ChatHttp { path, _ ->
            if (path.endsWith("categories")) categories else {
                calls++
                if (calls == 2) wait.await()
                """[{"channel_id":"c1","msg_count_root":49,"last_viewed_at":$lastViewed,"mention_count_root":1},
                    {"channel_id":"c2","msg_count_root":48,"last_viewed_at":$lastViewed}]"""
            }
        }
        val reader = SidebarReader(backgroundScope, http, cache, {}, io)
        reader.refresh(directory)
        runCurrent()
        assertEquals(ChatBadge(1, 1, 11), reader.state.value.badges["c1"])
        lastViewed = 12
        reader.refresh(directory)
        runCurrent()
        assertEquals(2, calls)
        reader.markRead("c1", 21)
        assertEquals(ChatBadge(lastViewedAt = 21), reader.state.value.badges["c1"])
        reader.markRead("c1", 20)
        wait.complete(Unit)
        runCurrent()
        assertEquals(ChatBadge(lastViewedAt = 21), reader.state.value.badges["c1"])
        assertEquals(ChatBadge(2, 0, 12), reader.state.value.badges["c2"])
        val offline = SidebarReader(backgroundScope, http, cache, {}, io)
        offline.restore(directory)
        runCurrent()
        assertEquals(reader.state.value, offline.state.value)
        assertEquals(2, calls)
        lastViewed = 9
        reader.refresh(directory)
        runCurrent()
        assertEquals(ChatBadge(1, 1, 9), reader.state.value.badges["c1"])
    }

    @Test fun resumePreservesWorkspaceFoldAndReadsOldSnapshotsWithNoTimestamp() = runTest {
        val all = directory.copy(channels = directory.channels + first.copy(id = "new", teamId = other, teamName = "Two"))
        val cache = MemorySidebarCache()
        cache.data["sidebar:me:data"] = """{"folders":[],"badges":{"c1":[3,1]}}"""
        val io = StandardTestDispatcher(testScheduler)
        val http = ChatHttp { _, _ -> error("Unexpected network") }
        val reader = SidebarReader(backgroundScope, http, cache, {}, io)
        reader.restore(all)
        runCurrent()
        assertEquals(ChatBadge(3, 1), reader.state.value.badges.getValue("c1"))
        val workspace = sidebarSections(all, reader.state.value).single { it.workspace }
        assertTrue(workspace.folded)
        reader.toggle(workspace.id)
        runCurrent()
        val reopened = SidebarReader(backgroundScope, http, cache, {}, io)
        reopened.restore(all)
        runCurrent()
        val sections = sidebarSections(all, reopened.state.value)
        assertFalse(sections.single { it.workspace }.folded)
        assertEquals("new", sections.single { it.parentId == workspace.id }.channels.single().id)
    }

    @Test fun cacheAndLocalOverridesSurviveOfflineAndNeverSendWrites() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val cache = MemorySidebarCache()
        val calls = mutableListOf<String>()
        val http = ChatHttp { path, body ->
            assertNull(body)
            calls += path
            when (path) {
                "$endpoint/categories" -> categories
                "$endpoint/members" -> memberships
                else -> error("Unexpected path")
            }
        }
        val reader = SidebarReader(backgroundScope, http, cache, { error("Expired") }, io)
        reader.refresh(directory)
        runCurrent()
        assertEquals(listOf("$endpoint/categories", "$endpoint/members"), calls.sorted())
        val folder = sidebarSections(directory, reader.state.value)[1]
        assertTrue(folder.folded)
        reader.toggle(folder.id)
        assertFalse(sidebarSections(directory, reader.state.value)[1].folded)
        runCurrent()
        assertEquals(2, calls.size)
        assertTrue(cache.data.values.none { it.contains("private") })

        var offlineCalls = 0
        val offline = SidebarReader(backgroundScope, ChatHttp { _, _ ->
            offlineCalls++
            throw IOException()
        }, cache, { error("Expired") }, io)
        offline.restore(directory)
        runCurrent()
        assertEquals(0, offlineCalls)
        assertEquals(reader.state.value, offline.state.value)
        offline.refresh(directory)
        runCurrent()
        assertEquals(2, offlineCalls)
        assertEquals(reader.state.value, offline.state.value)
        offline.restore(directory.copy(selfId = "someone-else"))
        runCurrent()
        assertEquals(SidebarState(), offline.state.value)
    }

    @Test fun pendingRestorationAndUpdatesCannotOverwriteRecentToggles() = runTest {
        val cache = MemorySidebarCache()
        cache.data["sidebar:me:folds"] = """{"Private":true,"Public":false}"""
        val wait = CompletableDeferred<Unit>()
        val reader = SidebarReader(backgroundScope, ChatHttp { _, _ ->
            wait.await()
            throw IOException()
        }, cache, {}, StandardTestDispatcher(testScheduler))
        reader.refresh(directory)
        reader.toggle("Public")
        runCurrent()
        assertEquals(mapOf("Private" to true, "Public" to true), reader.state.value.folds)
        reader.toggle("Public")
        reader.toggle("Public")
        wait.complete(Unit)
        runCurrent()
        assertTrue(reader.state.value.folds.getValue("Public"))
        assertTrue(JSONObject(cache.data.getValue("sidebar:me:folds")).getBoolean("Public"))
    }

    @Test fun slowMembershipsAndBackgroundingCannotPreventCachingVisibleFolders() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val save = CompletableDeferred<Unit>()
        val cache = MemorySidebarCache(save)
        val http = ChatHttp { path, _ -> if (path.endsWith("categories")) categories else awaitCancellation() }
        val reader = SidebarReader(backgroundScope, http, cache, {}, io)
        reader.refresh(directory)
        runCurrent()
        assertEquals(4, reader.state.value.folders.size)
        assertTrue(cache.data.isEmpty())
        reader.pause()
        save.complete(Unit)
        runCurrent()
        val reopened = SidebarReader(backgroundScope, http, cache, {}, io)
        reopened.restore(directory)
        runCurrent()
        assertEquals(reader.state.value, reopened.state.value)
    }

    @Test fun partialRefreshAndPauseKeepCachedValuesAndHonorUnauthorizedResponse() = runTest {
        var mode = 0
        var expired = 0
        var categoryCalls = 0
        val http = ChatHttp { path, _ ->
            if (path.endsWith("categories")) {
                categoryCalls++
                if (mode == 1) throw IOException()
                categories
            } else when (mode) {
                1 -> "[]"
                2 -> awaitCancellation()
                3 -> throw ChatHttpException(401)
                else -> memberships
            }
        }
        val reader = SidebarReader(backgroundScope, http, MemorySidebarCache(), { expired++ },
            StandardTestDispatcher(testScheduler))
        reader.refresh(directory)
        runCurrent()
        val folders = reader.state.value.folders
        assertTrue(reader.state.value.badges.isNotEmpty())
        mode = 1
        reader.refresh(directory)
        runCurrent()
        assertEquals(folders, reader.state.value.folders)
        assertTrue(reader.state.value.badges.isEmpty())
        mode = 2
        reader.refresh(directory, includeFolders = false)
        runCurrent()
        reader.pause()
        mode = 3
        reader.refresh(directory, includeFolders = false)
        runCurrent()
        assertEquals(2, categoryCalls)
        assertEquals(1, expired)
    }

    private class MemorySidebarCache(private val save: CompletableDeferred<Unit>? = null) : FeatureCache {
        val data = mutableMapOf<String, String>()
        override suspend fun read(key: String) = data[key]
        override suspend fun write(key: String, data: String) {
            save?.await()
            this.data[key] = data
        }
        override suspend fun remove(key: String) { data.remove(key) }
    }
}
