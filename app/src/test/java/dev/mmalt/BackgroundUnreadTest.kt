package dev.mmalt

import okhttp3.CookieJar
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalTime

class BackgroundUnreadTest {
    private val me = "m".repeat(26)
    private val dm = "d".repeat(26)
    private val room = "r".repeat(26)

    private fun member(id: String, count: Int, team: String = "", mute: Boolean = false) =
        JSONObject().put("channel_id", id).put("user_id", me).put("team_name", team)
            .put("last_viewed_at", 10).put("last_update_at", 20).put("mention_count", count)
            .put("notify_props", JSONObject().put("mark_unread", if (mute) "mention" else "all"))

    private fun parse(vararg items: JSONObject) = backgroundMemberships(Buffer().apply {
        for (item in items) writeUtf8(item.toString()).writeUtf8("\n")
    })

    @Test fun transportIsSharedOnlyWithinTheBatchAndExactSiteAndNeverStoresCredentials() {
        val created = mutableListOf<String>()
        fun batch() = BackgroundTransport { origin ->
            created.add(origin)
            Mattermost(origin).client.also {
                assertSame(CookieJar.NO_COOKIES, it.cookieJar)
                assertNull(it.cache)
                assertFalse(it.followRedirects)
            }
        }
        val site = "https://background.example.invalid/team"
        val transport = batch()
        repeat(8) { i ->
            val request = transport.newCall(ServerSession(site, "token-$i")).request()
            assertEquals(listOf("Bearer token-$i"), request.headers.values("Authorization"))
            assertNull(request.header("Cookie"))
            assertEquals("$site/api/v4/users/me/channel_members?page=-1", request.url.toString())
        }
        assertEquals(listOf(site), created)
        transport.newCall(ServerSession(site + "2", "other-site"))
        val other = "https://second.example.invalid/team"
        transport.newCall(ServerSession(other, "other-server"))
        batch().newCall(ServerSession(site, "next-job"))
        assertEquals(listOf(site, site + "2", other, site), created)
    }

    @Test fun compactSnapshotMatchesThePreviousJsonFormatIncludingQuietRowsAndLargeTimestamps() {
        val rows = listOf(BackgroundUnread(dm, 0, 0, 0), BackgroundUnread(room, 1, 0, 3, Long.MAX_VALUE, true))
        val legacy = """[["$dm",0,0,0,0,false],["$room",1,0,3,9223372036854775807,true]]"""
        assertEquals(legacy, encodeBackgroundUnread(rows))
        assertEquals(rows, decodeBackgroundUnread(legacy))
        assertEquals("[]", encodeBackgroundUnread(emptyList()))
        assertThrows(IllegalArgumentException::class.java) { BackgroundUnread("\"".repeat(26), 0, 0, 0) }
    }

    @Test fun slowerAccountsSkipUnneededWakesAndRecoverAfterClockChanges() {
        val attempt = 10_000_000L
        assertTrue(backgroundCheckDue(60, 0L, attempt))
        assertFalse(backgroundCheckDue(60, attempt, attempt + 45 * 60_000L))
        assertTrue(backgroundCheckDue(60, attempt, attempt + 60 * 60_000L - 20_000L))
        assertFalse(backgroundCheckDue(30, attempt, attempt + 15 * 60_000L))
        assertTrue(backgroundCheckDue(30, attempt, attempt + 30 * 60_000L))
        assertTrue(backgroundCheckDue(60, attempt, attempt - 1L))
    }

    @Test fun readsOnlyMembershipsWithAnExplicitOriginAndNoGlobalSessionChange() {
        val previous = SERVER
        val session = ServerSession("https://background.example.invalid", "synthetic")
        val request = backgroundRequest(session)
        assertEquals("GET", request.method)
        assertEquals("https://background.example.invalid/api/v4/users/me/channel_members?page=-1", request.url.toString())
        assertEquals("Bearer synthetic", request.header("Authorization"))
        assertEquals("application/x-ndjson", request.header("Accept"))
        assertNull(request.body)
        assertEquals(previous, SERVER)
    }

    @Test fun firstSnapshotIsSilentAndDirectMessagesAreNeverAlsoMentions() {
        val baseline = parse(member(dm, 3), member(room, 1, "space"))
        assertEquals(BackgroundDelta(), backgroundDelta(null, baseline))
        assertEquals(BackgroundDelta(), backgroundDelta(baseline, baseline.reversed()))
        val now = parse(member(dm, 4), member(dm, 4), member(room, 3, "space"))
        assertEquals(BackgroundDelta(1, 2), backgroundDelta(baseline, now))
        val encoded = encodeBackgroundUnread(now)
        assertFalse(encoded.contains(me))
        assertFalse(encoded.contains("space"))
        assertEquals(now, decodeBackgroundUnread(encoded))
        assertEquals(emptyList<BackgroundUnread>(), decodeBackgroundUnread("[]"))
        assertNull(decodeBackgroundUnread(null))
        assertNull(decodeBackgroundUnread("[{}]"))
    }

    @Test fun perChannelDiffHandlesReadProgressDeletionsMuteAndNewChannels() {
        val old = parse(member(dm, 4), member(room, 1, "space"))
        assertEquals(BackgroundDelta(), backgroundDelta(old, emptyList()))
        val changed = parse(member(dm, 2).put("last_viewed_at", 15), member("c".repeat(26), 3, "new"))
        assertEquals(BackgroundDelta(0, 3), backgroundDelta(old, changed))
        val replaced = parse(member(dm, 1).put("last_viewed_at", 21).put("last_update_at", 25))
        assertEquals(BackgroundDelta(1, 0), backgroundDelta(old, replaced))
        val manual = parse(member(dm, 8).put("last_viewed_at", 5))
        assertEquals(BackgroundDelta(), backgroundDelta(old, manual))
        val muted = parse(member(dm, 6, mute = true),
            member(room, 3, "space").put("notify_props", JSONObject().put("push", "none")))
        assertEquals(BackgroundDelta(), backgroundDelta(old, muted))
        assertEquals(BackgroundDelta(), backgroundDelta(muted, parse(member(dm, 6), member(room, 3, "space"))))
    }

    @Test fun partialLegacyOrMixedOwnerResponsesCannotOverwriteTheBaseline() {
        val row = member(dm, 1).toString() + "\n"
        assertEquals(parse(member(dm, 1)), backgroundMemberships(Buffer().writeUtf8(row), me))
        assertTrue(runCatching { backgroundMemberships(Buffer().writeUtf8(row), "b".repeat(26)) }.isFailure)
        assertTrue(runCatching { backgroundMemberships(Buffer(), me) }.isFailure)
        assertTrue(runCatching { backgroundMemberships(Buffer().writeUtf8("[]\n")) }.isFailure)
        assertTrue(runCatching { backgroundMemberships(Buffer().writeUtf8(member(dm, 2).toString())) }.isFailure)
        assertTrue(runCatching { parse(member(dm, 1), member(room, 1).put("user_id", room)) }.isFailure)
        val read = parse(member(dm, 0), member(room, 0, "space"))
        assertEquals(2, read.size)
        assertEquals(BackgroundDelta(), backgroundDelta(read, parse(member(dm, 1).put("last_viewed_at", 5))))
        assertEquals(BackgroundDelta(1, 0), backgroundDelta(read, parse(member(dm, 1))))
    }

    @Test fun quietWindowUsesLocalClockAndIncludesOnlyTheStartBoundary() {
        val off = NotificationOptions()
        assertFalse(off.silent(LocalTime.MIDNIGHT))
        val night = off.copy(quiet = true)
        assertFalse(night.silent(LocalTime.of(21, 59)))
        assertTrue(night.silent(LocalTime.of(22, 0)))
        assertTrue(night.silent(LocalTime.MIDNIGHT))
        assertTrue(night.silent(LocalTime.of(7, 59, 59)))
        assertFalse(night.silent(LocalTime.of(8, 0)))
        val lunch = night.copy(start = 12 * 60 + 30, end = 13 * 60)
        assertTrue(lunch.silent(LocalTime.of(12, 30)))
        assertFalse(lunch.silent(LocalTime.of(13, 0)))
        assertFalse(lunch.silent(LocalTime.MAX))
        assertThrows(IllegalArgumentException::class.java) { lunch.copy(end = lunch.start) }
        assertThrows(IllegalArgumentException::class.java) { lunch.copy(start = -1) }
        assertThrows(IllegalArgumentException::class.java) { lunch.copy(end = 1440) }
        assertThrows(IllegalArgumentException::class.java) { off.copy(direct = false, mentions = false) }
    }

    @Test fun checkIntervalsDoNotChangeWhichDeliveriesAreNew() {
        val baseline = parse(member(dm, 3), member(room, 1, "space"))
        val now = parse(member(dm, 4), member(room, 1, "space"))
        assertEquals(15, NotificationOptions().intervalMinutes)
        for (interval in listOf(15, 30, 60)) {
            val options = NotificationOptions(intervalMinutes = interval)
            assertNull(backgroundNotice(baseline, baseline, options).target)
            assertEquals(BackgroundDelta(1), backgroundNotice(baseline, now, options).delta)
        }
        for (interval in listOf(-1, 0, 14, 16, 90)) {
            assertThrows(IllegalArgumentException::class.java) { NotificationOptions(intervalMinutes = interval) }
        }
    }

    @Test fun partialReadMustLowerTheBaselineBeforeComparingTheNextDelivery() {
        val before = parse(member(dm, 5))
        val read = parse(member(dm, 1).put("last_viewed_at", 18))
        val next = parse(member(dm, 2).put("last_viewed_at", 18).put("last_update_at", 25))
        assertEquals(BackgroundDelta(), backgroundDelta(before, read))
        assertEquals(BackgroundDelta(1), backgroundDelta(read, next))
        val restored = NotificationOptions(intervalMinutes = 60)
        assertNull(backgroundNotice(next, next, restored).target)
    }

    @Test fun routeAndSummaryUseOnlyNewEnabledUnmutedDeliveries() {
        val previous = parse(member(dm, 2), member(room, 4, "space"))
        val latest = parse(member(dm, 4), member(room, 5, "space").put("last_update_at", 21),
            member("q".repeat(26), 9, mute = true).put("last_update_at", 22))
        val both = NotificationOptions()
        val mention = latest[1].copy(lastViewedAt = 20)
        assertEquals(BackgroundNotice(BackgroundDelta(2, 1), mention), backgroundNotice(previous, latest, both))
        assertEquals(BackgroundNotice(BackgroundDelta(2), latest[0]),
            backgroundNotice(previous, latest, both.copy(mentions = false)))
        assertEquals(BackgroundNotice(BackgroundDelta(0, 1), mention),
            backgroundNotice(previous, latest, both.copy(direct = false)))
        assertNull(backgroundNotice(null, latest, both).target)
        assertNull(backgroundNotice(latest, latest, both).target)
        assertNull(backgroundNotice(previous, latest.drop(1), both.copy(mentions = false)).target)
        assertNull(backgroundNotice(previous, latest.map { it.copy(lastViewedAt = 0) }, both).target)
    }

    @Test fun keywordAlertCannotRouteToADirectMentionFromThePreviousSnapshot() {
        val directory = Directory(listOf(ChatChannel(room, ChannelKind.Public, "Example", 1)), me, username = "alex")
        val previous = parse(member(room, 1, "space"))
        val current = parse(member(room, 2, "space").put("last_update_at", 30))
        val notice = backgroundNotice(previous, current, NotificationOptions())
        val target = checkNotNull(notice.target)
        assertEquals(20L, target.lastViewedAt)
        assertEquals(10L, current.single().lastViewedAt)
        val first = "a".repeat(26)
        val second = "b".repeat(26)
        fun post(id: String, time: Long, text: String) = JSONObject().put("id", id).put("channel_id", room)
            .put("create_at", time).put("user_id", "u".repeat(26)).put("message", text)
        val posts = JSONObject().put(first, post(first, 15, "@alex")).put(second, post(second, 29, "important"))
        val page = JSONObject().put("order", org.json.JSONArray(listOf(second, first))).put("posts", posts)
        assertNull(noticeMention(page.toString(), target, directory))
        posts.put(second, post(second, 20, "@alex"))
        assertNull(noticeMention(page.toString(), target, directory))
        posts.put(second, post(second, 29, "@alex"))
        assertEquals(second, noticeMention(page.toString(), target, directory)?.id)
        val missing = backgroundNotice(previous.map { it.copy(lastUpdateAt = 0) }, current, NotificationOptions())
        assertNull(noticeMention(page.toString(), checkNotNull(missing.target), directory))
    }

    @Test fun noticeTapResolvesOnlyVerifiedMentionsInTheSameChannelAndTimeWindow() {
        val directory = Directory(listOf(ChatChannel(room, ChannelKind.Public, "Example", 1)), me, username = "alex")
        val target = parse(member(room, 1, "space")).single()
        val item = "a".repeat(26)
        val post = JSONObject().put("id", item).put("channel_id", room).put("create_at", 20)
            .put("user_id", "u".repeat(26)).put("message", "Hi @Alex").put("root_id", "t".repeat(26))
        val page = JSONObject().put("order", org.json.JSONArray(listOf(item))).put("posts", JSONObject().put(item, post))
        fun hit() = noticeMention(page.toString(), target, directory)
        assertEquals("t".repeat(26), hit()?.rootId)
        assertNull(noticeMention(page.toString(), target, directory.copy(channels = emptyList())))
        assertNull(noticeMention(page.toString(), target, directory.copy(selfId = "u".repeat(26))))
        assertNull(noticeMention(page.toString(), target, directory.copy(username = "alex.smith")))
        for (stamp in listOf(10, 21)) {
            post.put("create_at", stamp)
            assertNull(hit())
        }
        post.put("create_at", 11).put("channel_id", dm)
        assertNull(hit())
        post.put("channel_id", room).put("message", "@alex.smith")
        assertNull(hit())
        post.put("message", "@alex").put("delete_at", 42)
        assertNull(hit())
        post.remove("delete_at")
        assertEquals(item, hit()?.id)
        page.put("order", org.json.JSONArray())
        assertNull(hit())
    }
}
