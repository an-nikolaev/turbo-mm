package dev.mmalt

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PeopleTest {
    private val me = "m".repeat(26)
    private val alex = "a".repeat(26)
    private val bob = "b".repeat(26)
    private val team = "t".repeat(26)
    private val room = "r".repeat(26)
    private val root = "p".repeat(26)
    private val channel = ChatChannel(room, ChannelKind.Public, "Разработка", 0, teamId = team, slug = "mobile")
    private val directory = Directory(listOf(channel), selfId = me)
    private val user = JSONObject().put("id", alex).put("username", "alex").put("first_name", "Александр")
    private val requests = mutableListOf<Request>()

    private fun Request.json() = Buffer().also { body!!.writeTo(it) }.readUtf8()
    private fun account(response: suspend (Request) -> String) = AccountApi("local") {
        requests += it
        response(it)
    }

    @Test fun openingAMentionResolvesAnExactActiveUsernameOnly() = runTest {
        var response = user.toString()
        val reader = PeopleReader(backgroundScope, account { response }, TypingSender(), {},
            StandardTestDispatcher(testScheduler))
        reader.update(directory, team)
        for (invalid in listOf("", "here", "all", "channel", "../users", "alex?x")) reader.mention(invalid)
        assertNull(reader.dialog)
        assertTrue(requests.isEmpty())

        reader.mention("alex")
        val lookup = reader.dialog as PeopleDialog.Mention
        response = user.put("username", "alexander").toString()
        assertFalse(reader.resolveMention(lookup))
        response = user.put("username", "alex").put("delete_at", 1).toString()
        assertFalse(reader.resolveMention(lookup))
        assertNull(reader.cached(alex))
        response = user.put("delete_at", 0).toString()
        assertTrue(reader.resolveMention(lookup))
        assertEquals(PeopleDialog.Profile(alex, "Александр", loaded = true), reader.dialog)
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.method == "GET" && it.url.encodedPath == "/api/v4/users/username/alex" })
    }

    @Test fun reassignedMentionNeverEnablesChatWithTheCachedOwner() = runTest {
        var response = user.toString()
        val reader = PeopleReader(backgroundScope, account { response }, TypingSender(), {},
            StandardTestDispatcher(testScheduler))
        reader.update(directory, team)
        reader.mention("alex")
        assertTrue(reader.resolveMention(reader.dialog as PeopleDialog.Mention))
        assertEquals(alex, reader.usernames()["alex"])
        reader.dialog = null
        reader.mention("alex")
        val next = reader.dialog as PeopleDialog.Mention
        response = user.put("username", "bob").toString()
        assertFalse(reader.resolveMention(next))
        assertSame(next, reader.dialog)
        response = user.put("id", bob).put("username", "alex").put("first_name", "New owner").toString()
        assertTrue(reader.resolveMention(next))
        assertEquals(PeopleDialog.Profile(bob, "New owner", loaded = true), reader.dialog)
        assertEquals(bob, reader.usernames()["alex"])
        assertNull(reader.cached(alex))
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.url.encodedPath == "/api/v4/users/username/alex" })
    }

    @Test fun dismissedMentionCannotOpenOverANewDialogOrReplaceANewerStatus() = runTest {
        var gate = CompletableDeferred<Unit>()
        var time = 100L
        val reader = PeopleReader(backgroundScope, account { gate.await(); user.toString() }, TypingSender(), {},
            StandardTestDispatcher(testScheduler)) { time }
        reader.update(directory, team)
        reader.mention("alex")
        val first = reader.dialog as PeopleDialog.Mention
        launch { assertFalse(reader.resolveMention(first)) }
        runCurrent()
        reader.dialog = null
        reader.mention("alex")
        val next = reader.dialog as PeopleDialog.Mention
        gate.complete(Unit)
        runCurrent()
        assertSame(next, reader.dialog)
        assertNull(reader.cached(alex))
        val status = UserStatus("wave", "New", null)
        reader.slot(alex)
        gate = CompletableDeferred()
        launch { assertTrue(reader.resolveMention(next)) }
        runCurrent()
        time++
        reader.onEvent(PeopleEvent.Profile(alex, status))
        gate.complete(Unit)
        runCurrent()
        assertEquals(PeopleDialog.Profile(alex, "Александр", loaded = true), reader.dialog)
        assertEquals(status, reader.cached(alex)?.customStatus)
        // A profile fetched a minute later can reflect a change missed while disconnected.
        time += 60_000
        reader.mention("alex")
        assertTrue(reader.resolveMention(reader.dialog as PeopleDialog.Mention))
        assertNull(reader.cached(alex)?.customStatus)
    }

    @Test fun profileEditKeepsManagedFieldsAndRechecksConcurrentChanges() = runTest {
        val profile = JSONObject().put("id", me).put("username", "user").put("auth_service", "saml")
            .put("nickname", "Before").put("position", "Managed")
        var config = """{"SamlNicknameAttributeSet":"false","LdapNicknameAttributeSet":false,
            "SamlPositionAttributeSet":true,"LdapPositionAttributeSet":false}"""
        val api = PeopleApi(account { req ->
            when (req.url.encodedPath.removePrefix("/api/v4")) {
                "/users/me" -> profile.toString()
                "/config/client" -> config
                "/users/me/patch" -> {
                    assertEquals("PUT", req.method)
                    val body = JSONObject(req.json())
                    assertEquals(1, body.length())
                    assertEquals("After", body.getString("nickname"))
                    profile.put("nickname", "After").toString()
                }
                else -> error("Unexpected endpoint")
            }
        })
        val settings = api.profileSettings(me)
        assertTrue(settings.canChangeNickname)
        assertFalse(settings.canChangePosition)
        val change = ProfileChange.Fields(settings, "After", "Managed")
        assertFalse(change.copy(position = "").valid())
        assertFalse(change.copy(nickname = "A".repeat(65)).valid())
        assertTrue(runCatching { api.patchProfile(alex, change) }.isFailure)
        assertEquals("After", api.patchProfile(me, change).nickname)
        assertTrue(runCatching { api.patchProfile(me, change) }.exceptionOrNull() is ProfileConflict)
        config = "{}"
        assertFalse(api.profileSettings(me).canChangeNickname)
        assertEquals(1, requests.count { it.method == "PUT" })
    }

    @Test fun clearingNicknameRequiresAnExplicitEmptyStringInTheResponse() = runTest {
        val profile = JSONObject().put("id", me).put("username", "user").put("auth_service", "")
            .put("nickname", "Original")
        val api = PeopleApi(account { req ->
            if (req.method == "GET") profile.toString() else profile.put("nickname", true).toString()
        })
        val change = ProfileChange.Fields(api.profileSettings(me), "", "")
        assertTrue(runCatching { api.patchProfile(me, change) }.exceptionOrNull() is IOException)
    }

    @Test fun customStatusUsesLocalMidnightAndOmitsExpiryForIndefiniteStatus() = runTest {
        val now = Instant.parse("2026-03-29T00:30:00Z")
        val zone = java.time.ZoneId.of("Europe/Berlin")
        assertEquals(Instant.parse("2026-03-29T21:59:59.999Z"), StatusExpiry.Today.until(null, now, zone))
        val api = PeopleApi(account { """{"status":"OK"}""" })
        val until = StatusExpiry.Hour.until(null, Instant.now())
        val status = UserStatus("my_emoji", "Coffee", until)
        api.customStatus(ProfileChange.Custom(status, StatusExpiry.Hour))
        api.customStatus(ProfileChange.Custom(status.copy(until = null)))
        api.customStatus(ProfileChange.Custom(null))
        assertEquals(listOf("PUT", "PUT", "DELETE"), requests.map { it.method })
        assertTrue(requests.all { it.url.encodedPath == "/api/v4/users/me/status/custom" })
        val body = JSONObject(requests.first().json())
        assertEquals("my_emoji", body.getString("emoji"))
        assertEquals("one_hour", body.getString("duration"))
        assertEquals(until.toString(), body.getString("expires_at"))
        assertFalse(JSONObject(requests[1].json()).has("expires_at"))
        assertFalse(ProfileChange.Custom(status.copy(text = "x".repeat(101)), StatusExpiry.Hour).valid())
        assertFalse(ProfileChange.Custom(status.copy(until = now), StatusExpiry.Keep).valid(now))
    }

    @Test fun thisWeekEndsAtNextLocalMondayEvenAcrossMonthAndClockChanges() {
        fun expiry(now: String, zone: String) =
            StatusExpiry.ThisWeek.until(null, Instant.parse(now), java.time.ZoneId.of(zone))

        // Monday 00:00 in Moscow starts a new week, even though UTC is still Sunday.
        assertEquals(Instant.parse("2026-09-06T21:00:00Z"), expiry("2026-08-30T21:00:00Z", "Europe/Moscow"))
        assertEquals(Instant.parse("2026-03-29T22:00:00Z"), expiry("2026-03-29T00:30:00Z", "Europe/Berlin"))
        assertEquals(Instant.parse("2026-11-02T05:00:00Z"), expiry("2026-11-01T05:00:00Z", "America/New_York"))
    }

    @Test fun thisWeekSendsMattermostDurationAndAnExplicitExpiry() = runTest {
        val api = PeopleApi(account { """{"status":"OK"}""" })
        val until = StatusExpiry.ThisWeek.until(null, Instant.parse("2099-01-01T00:00:00Z"), java.time.ZoneOffset.UTC)
        api.customStatus(ProfileChange.Custom(UserStatus("wave", "Away", until), StatusExpiry.ThisWeek))
        val body = JSONObject(requests.single().json())
        assertEquals("this_week", body.getString("duration"))
        assertEquals(until.toString(), body.getString("expires_at"))
    }

    @Test fun selfChangesOnlyAfterConfirmationAndDoNotReplaceNewerEvents() = runTest {
        val gate = CompletableDeferred<Unit>()
        var response: suspend () -> String = { gate.await(); """{"status":"OK"}""" }
        var expired = 0
        val reader = PeopleReader(backgroundScope, account { response() },
            TypingSender(), { expired++ }, StandardTestDispatcher(testScheduler))
        reader.update(directory, team)
        val results = mutableListOf<ProfileWrite>()
        val update = ProfileChange.Availability(Presence.Away)
        reader.saveProfile(alex, update) { error("Other account") }
        repeat(2) { reader.saveProfile(me, update) { results += it } }
        runCurrent()
        assertNull(reader.slot(me).presence)
        assertTrue(reader.savingProfile)
        assertEquals("/api/v4/users/$me/status", requests.single().url.encodedPath)
        val body = JSONObject(requests.single().json())
        assertEquals("away", body.getString("status"))
        assertEquals(me, body.getString("user_id"))
        reader.onEvent(PeopleEvent.Status(me, Presence.DoNotDisturb))
        gate.complete(Unit)
        runCurrent()
        assertEquals(Presence.DoNotDisturb, reader.slot(me).presence)
        val status = UserStatus("wave", "Hello", null)
        reader.saveProfile(me, ProfileChange.Custom(status)) { results += it }
        runCurrent()
        assertEquals(status, reader.slot(me).custom)
        response = { throw ChatHttpException(403) }
        reader.saveProfile(me, ProfileChange.Custom(null)) { results += it }
        runCurrent()
        assertEquals(status, reader.slot(me).custom)
        response = { throw ChatHttpException(401) }
        reader.saveProfile(me, update) { results += it }
        runCurrent()
        assertEquals(1, expired)
        assertFalse(reader.savingProfile)
        assertEquals(listOf(ProfileWrite.Saved, ProfileWrite.Saved, ProfileWrite.Denied), results)
    }

    @Test fun cursorReplacementRespectsMailUrlsPunctuationAndAnotherToken() {
        fun prefix(text: String, at: Int = text.length) = peoplePrefix(TextFieldValue(text, TextRange(at)))
        for (text in listOf("alex@example.org", "https://host/~alex", "~~strike", "two@@alex", "@alex.", " @a b"))
            assertNull(text, prefix(text))
        assertNull(peoplePrefix(TextFieldValue("@alice", TextRange(1, 2))))
        val raw = "ping @al.old, ~dev"
        val mention = prefix(raw, 8)!!
        assertEquals("al", mention.query)
        assertEquals("ping @alex, ~dev", mention.replace(raw, "alex").text)
        val target = prefix(raw)!!.replace(raw, "mobile")
        assertEquals("ping @al.old, ~mobile ", target.text)
        assertEquals(TextRange(target.text.length), target.selection)
        assertEquals("Але", prefix("(@Але")?.query)
        assertEquals("", prefix("~")?.query)
        assertNull(prefix("x~invalid"))
    }

    @Test fun localChannelSuggestionsIncludePrivateAndRespectTheCurrentTeam() {
        val local = directory.copy(channels = listOf(
            channel.copy(id = alex, title = "Mobile QA", slug = "qa", kind = ChannelKind.Private),
            channel, channel.copy(id = bob, teamId = "other"), channel.copy(id = me, kind = ChannelKind.Direct),
        ))
        assertEquals(listOf(room, alex), local.suggestChannels(team, "MOB").map { it.id })
        assertEquals(listOf(channel), local.suggestChannels(team, "разр"))
        assertTrue(local.suggestChannels("third", "").isEmpty())
    }

    @Test fun queryEncodingFilteringAndExplicitConversationCreationMatchMattermost() = runTest {
        val response = JSONArray().put(user).put(JSONObject(user.toString()).put("id", bob).put("delete_at", 1))
        val remote = PeopleApi(account { request ->
            when (request.url.encodedPath.removePrefix("/api/v4")) {
                "/users/autocomplete" -> {
                    assertEquals("GET", request.method)
                    assertEquals("ал.ех", request.url.queryParameter("name"))
                    assertEquals(room, request.url.queryParameter("in_channel"))
                    assertEquals(team, request.url.queryParameter("in_team"))
                    JSONObject().put("users", response).put("out_of_channel", response).toString()
                }
                "/users/search" -> {
                    assertEquals("Александр", JSONObject(request.json()).getString("term"))
                    response.toString()
                }
                "/users/$alex" -> user.toString()
                "/channels/direct" -> {
                    assertEquals(JSONArray(listOf(me, alex)).toString(), request.json())
                    """{"id":"$room","type":"D","name":"${alex}__$me"}"""
                }
                "/channels/group" -> {
                    assertEquals(JSONArray(listOf(me, alex, bob)).toString(), request.json())
                    """{"id":"$room","type":"G"}"""
                }
                else -> error("Unexpected endpoint")
            }
        })
        val expected = Person(alex, "Александр", "alex")
        assertEquals(listOf(expected), remote.mentions("ал.ех", channel, team))
        assertEquals(expected, remote.profile(alex))
        assertEquals(listOf(expected), remote.search("Александр"))
        assertEquals(room, remote.conversation(me, listOf(alex)))
        assertEquals(room, remote.conversation(me, listOf(alex, bob)))
        for (users in listOf(emptyList(), listOf(me, bob), listOf(alex, alex), listOf("../"), List(8) { alex })) {
            assertTrue(runCatching { remote.conversation(me, users) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(5, requests.size)
    }

    @Test fun existingDirectOpensOfflineAndMismatchedResponsesAreNeverUsed() = runTest {
        var expired = 0
        val local = directory.copy(channels = listOf(channel.copy(kind = ChannelKind.Direct, peerId = alex)))
        val reader = PeopleReader(backgroundScope, account {
            if (it.method == "GET") throw ChatHttpException(401)
            """{"id":"$room","type":"D","name":"${me}__$alex"}"""
        }, TypingSender(), { expired++ }, StandardTestDispatcher(testScheduler))
        reader.update(local, null)
        assertEquals(room, reader.conversation(listOf(alex)))
        assertTrue(requests.isEmpty())
        assertNull(reader.conversation(listOf(bob)))
        assertNull(reader.load(bob))
        assertEquals(1, expired)
        val wrong = PeopleApi(account { user.toString() })
        assertTrue(runCatching { wrong.profile(bob) }.exceptionOrNull() is IOException)
    }

    @Test fun agentsAndBotsAreOnlySuggestedForMatchingPrefixesIncludingCachedResults() = runTest {
        val agent = JSONObject().put("id", bob).put("username", "helper")
        val bot = JSONObject().put("id", me).put("username", "robot").put("is_bot", true)
        val reader = PeopleReader(backgroundScope, account {
            JSONObject().put("users", JSONArray().put(user).put(agent))
                .put("out_of_channel", JSONArray().put(bot)).put("agents", JSONArray().put(agent)).toString()
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler))
        fun cached(prefix: String) = reader.recent(prefix, mentions = true).map { it.id }
        assertEquals(listOf(alex, bob), reader.search("HELP", channel)!!.map { it.id })
        assertEquals(listOf(alex, me), reader.search("rob", channel)!!.map { it.id })
        assertEquals(listOf(bob), cached("hel"))
        assertEquals(listOf(alex), cached(""))
        assertEquals(listOf(alex), cached("le"))
        assertEquals(listOf(alex), reader.search("", channel)!!.map { it.id })
        assertEquals(listOf(alex), reader.search("al", channel)!!.map { it.id })
    }

    @Test fun profileParsesMattermostCustomStatusAndIgnoresInvalidOrEmptyValues() = runTest {
        val status = JSONObject().put("emoji", ":palm_tree:").put("text", "On vacation")
            .put("expires_at", "2030-01-14T11:00:00+03:00")
        val props = JSONObject().put("customStatus", status.toString())
        user.put("props", props)
        val remote = PeopleApi(account { user.toString() })
        val parsed = remote.profile(alex).customStatus!!
        val until = Instant.parse("2030-01-14T08:00:00Z")
        assertEquals(UserStatus("palm_tree", "On vacation", until), parsed)
        assertTrue(parsed.active(until.minusMillis(1)))
        assertFalse(parsed.active(until))
        props.put("customStatus", status.put("expires_at", "0001-01-01T00:00:00Z"))
        assertEquals(parsed.copy(until = null), remote.profile(alex).customStatus)
        for (invalid in listOf("bad", JSONObject(), status.put("expires_at", "invalid"))) {
            props.put("customStatus", invalid)
            assertEquals(Person(alex, "Александр", "alex"), remote.profile(alex))
        }
        props.put("customStatus", JSONObject().put("text", "Remote"))
        assertEquals(UserStatus("speech_balloon", "Remote", null), remote.profile(alex).customStatus)
        user.put("is_bot", true)
        assertNull(remote.profile(alex).customStatus)
    }

    @Test fun directWithoutWorkspaceOmitsChannelRestrictionRequiringTeam() = runTest {
        val api = PeopleApi(account { request ->
            assertNull(request.url.queryParameter("in_channel"))
            assertNull(request.url.queryParameter("in_team"))
            """{"users":[$user]}"""
        })
        val direct = channel.copy(kind = ChannelKind.Direct, teamId = "")
        assertEquals(alex, api.mentions("al", direct, null).single().id)
    }

    @Test fun customStatusesAreBatchedCachedAndRespectWebSocketUpdatesDuringRequests() = runTest {
        val response = CompletableDeferred<String>()
        val reader = PeopleReader(backgroundScope, account { request ->
            assertEquals("/api/v4/users/ids", request.url.encodedPath)
            assertEquals(JSONArray(listOf(alex, bob)).toString(), request.json())
            response.await()
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val a = reader.slot(alex)
        val b = reader.slot(bob)
        reader.observe(alex, a, custom = true)
        reader.observe(alex, a, custom = true)
        reader.observe(bob, b, custom = true)
        reader.observe(me, reader.slot(me)) // Avatar only
        reader.observe(root, reader.slot(root), custom = true)
        backgroundScope.launch { reader.refreshProfiles() }
        advanceTimeBy(200)
        reader.release(reader.slot(root), custom = true)
        assertTrue(requests.isEmpty())
        advanceTimeBy(200)
        assertEquals(1, requests.size)
        fun update(props: JSONObject) {
            val data = JSONObject().put("user", JSONObject().put("id", alex).put("props", props))
            val event = liveEvent("""{"event":"user_updated","data":$data}""") as LiveEvent.Change
            reader.onEvent(event.people!!)
        }
        update(JSONObject().put("customStatus", """{"emoji":"coffee"}"""))
        val old = JSONObject().put("customStatus", JSONObject().put("emoji", "palm_tree"))
        val profiles = JSONArray().put(user.put("props", old)).put(JSONObject(user.toString()).put("id", bob))
        response.complete(profiles.toString())
        runCurrent()
        assertEquals("coffee", a.custom?.emoji)
        assertEquals("palm_tree", b.custom?.emoji)
        update(JSONObject())
        assertNull(a.custom)
        reader.release(a, custom = true)
        reader.release(a, custom = true)
        reader.observe(alex, a, custom = true)
        advanceTimeBy(240_000)
        assertEquals(1, requests.size)
        reader.release(a, custom = true)
        reader.release(b, custom = true)
        advanceTimeBy(120_000)
        assertEquals(1, requests.size)
    }

    @Test fun statusEventsBeforeAndDuringFirstBatchDoNotHideBotsOrLoseNewerStatuses() = runTest {
        val response = CompletableDeferred<String>()
        val reader = PeopleReader(backgroundScope, account { request ->
            assertEquals("/api/v4/users/ids", request.url.encodedPath)
            assertEquals(JSONArray(listOf(alex, bob, me)).toString(), request.json())
            response.await()
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        fun update(id: String, props: String = "{}") {
            val event = liveEvent("""{"event":"user_updated","data":{"user":{"id":"$id","props":$props}}}""")
            reader.onEvent((event as LiveEvent.Change).people!!)
        }
        for (id in listOf(alex, bob, me)) reader.observe(id, reader.slot(id), custom = true, presence = false)
        update(alex)
        update(me, """{"customStatus":{"emoji":"coffee"}}""")
        backgroundScope.launch { reader.refreshProfiles() }
        advanceTimeBy(400)
        assertEquals(1, requests.size)
        update(bob)
        response.complete("""[
            {"id":"$alex","username":"one","is_bot":true},
            {"id":"$bob","username":"two","is_bot":true},
            {"id":"$me","username":"user","is_bot":false}
        ]""")
        runCurrent()
        assertTrue(reader.slot(alex).bot)
        assertTrue(reader.slot(bob).bot)
        assertEquals("coffee", reader.slot(me).custom?.emoji)
        advanceTimeBy(240_000)
        assertEquals(1, requests.size)
    }

    @Test fun groupedRowsShareAProfileWithoutPollingPresenceOrEvictingAnObservedSlot() = runTest {
        val reader = PeopleReader(backgroundScope, account { request ->
            assertEquals("/api/v4/users/ids", request.url.encodedPath)
            assertEquals(JSONArray(listOf(alex)).toString(), request.json())
            JSONArray().put(user.put("is_bot", true)).toString()
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        repeat(2) { reader.observe(alex, slot, custom = true, presence = false) }
        backgroundScope.launch { reader.refreshWhileVisible() }
        backgroundScope.launch { reader.refreshProfiles() }
        repeat(260) { reader.slot("inactive$it") }
        reader.release(slot, custom = true, presence = false)
        assertSame(slot, reader.slot(alex))
        advanceTimeBy(2_000)
        assertTrue(slot.bot)
        assertEquals(1, requests.size)
        reader.release(slot, custom = true, presence = false)
        assertEquals(0, slot.observers)
        assertEquals(0, slot.customObservers)
        advanceTimeBy(360_000)
        assertEquals(1, requests.size)
    }

    @Test fun lastOnlineUsesElapsedTimeRussianCasesAndLocalCalendarDates() {
        val zone = java.time.ZoneId.of("Europe/Moscow")
        val now = Instant.parse("2026-01-01T09:00:00Z").toEpochMilli()
        fun ago(minutes: Int, ui: UiStrings = UiStrings.Russian) =
            ui.lastOnlineLabel(now - minutes * 60_000L, now, zone)
        assertNull(ago(-5))
        assertNull(ago(0))
        assertNull(UiStrings.English.lastOnlineLabel(0, now, zone))
        for ((minutes, suffix) in mapOf(1 to "1 минуту", 2 to "2 минуты", 5 to "5 минут", 11 to "11 минут",
            14 to "14 минут", 21 to "21 минуту", 24 to "24 минуты", 60 to "1 час", 120 to "2 часа", 300 to "5 часов"))
            assertEquals("Был в сети $suffix назад", ago(minutes))
        assertEquals("Last online 1 minute ago", ago(1, UiStrings.English))
        assertEquals("Last online 2 hours ago", ago(120, UiStrings.English))
        assertEquals("Был в сети вчера в 18:30", ago(1050))
        assertEquals("Last online yesterday at 18:30", ago(1050, UiStrings.English))
        assertEquals("Был в сети 30 декабря 2025 в 12:00", ago(2880))
        val berlin = java.time.ZoneId.of("Europe/Berlin")
        val early = Instant.parse("2026-10-25T00:30:00Z")
        assertEquals("Last online 1 hour ago",
            UiStrings.English.lastOnlineLabel(early.toEpochMilli(), early.plusSeconds(3600).toEpochMilli(), berlin))
    }

    @Test fun presenceHonoursProfilePrivacyAndNewerEventsWithoutAnExtraPoll() = runTest {
        val at = 1_800_000_000_000L
        val reader = PeopleReader(backgroundScope, account { req ->
            if (req.method == "GET") user.toString() else """[
                {"user_id":"$alex","status":"away","last_activity_at":$at},
                {"user_id":"$bob","status":"offline","manual":true,"last_activity_at":$at}
            ]"""
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        reader.observe(alex, slot)
        reader.observe(bob, reader.slot(bob))
        backgroundScope.launch { reader.refreshWhileVisible() }
        advanceTimeBy(500)
        assertEquals(1, requests.size)
        assertEquals(at, slot.lastActivityAt)
        assertNull(reader.slot(bob).lastActivityAt)
        assertEquals(Presence.Offline, reader.slot(bob).presence)
        assertTrue(reader.load(alex)!!.showLastActive)
        for (hidden in listOf(false, "false", "invalid")) {
            user.put("props", JSONObject().put("show_last_active", hidden))
            assertFalse(reader.load(alex)!!.showLastActive)
            assertFalse(slot.showLastActive)
        }
        user.put("props", JSONObject().put("show_last_active", "true"))
        assertTrue(reader.load(alex)!!.showLastActive)
        val event = liveEvent("""{"event":"user_updated","data":{"user":{"id":"$alex","props":{"show_last_active":"false"}}}}""")
        reader.onEvent((event as LiveEvent.Change).people!!)
        assertFalse(slot.showLastActive)
        assertFalse(reader.cached(alex)!!.showLastActive)
        user.put("is_bot", true)
        assertFalse(reader.load(alex)!!.showLastActive)
        reader.onEvent(PeopleEvent.Status(alex, Presence.Online))
        assertNull(slot.lastActivityAt)
        for (invalid in listOf(0, -1, "NaN", JSONObject.NULL)) {
            val data = JSONObject().put("user_id", alex).put("status", "away").put("last_activity_at", invalid)
            assertNull(data.presenceEvent()!!.lastActivityAt)
        }
    }

    @Test fun visibleUsersAreBatchedAndWebSocketUpdateBeatsSlowStatusResponse() = runTest {
        val response = CompletableDeferred<String>()
        val reader = PeopleReader(backgroundScope, account { request ->
            assertEquals("/api/v4/users/status/ids", request.url.encodedPath)
            assertEquals(JSONArray(listOf(alex, bob)).toString(), request.json())
            response.await()
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val a = reader.slot(alex)
        reader.observe(alex, a)
        reader.observe(alex, a)
        val b = reader.slot(bob)
        reader.observe(bob, b)
        val hidden = reader.slot(me)
        reader.observe(me, hidden)
        reader.release(hidden)
        backgroundScope.launch { reader.refreshWhileVisible() }
        advanceTimeBy(300)
        assertEquals(1, requests.size)
        val event = liveEvent("""{"event":"status_change","data":{"user_id":"$alex","status":"online"}}""") as LiveEvent.Change
        reader.onEvent(event.people!!)
        response.complete("""[{"user_id":"$alex","status":"offline","last_activity_at":1800000000000},{"user_id":"$bob","status":"dnd"}]""")
        runCurrent()
        assertEquals(Presence.Online, a.presence)
        assertNull(a.lastActivityAt)
        assertEquals(Presence.DoNotDisturb, b.presence)
        reader.release(a)
        reader.release(a)
        reader.release(b)
        advanceTimeBy(65_000)
        assertEquals(1, requests.size)
        assertNull(liveEvent("""{"event":"status_change","data":{"user_id":"$me","status":"invalid"}}"""))
    }

    @Test fun directTypingIsVisibleOnlyForPeerAndClearsOnPostPauseOrExpiry() = runTest {
        val reader = PeopleReader(backgroundScope, account { error("no network") }, TypingSender(), {},
            StandardTestDispatcher(testScheduler))
        reader.update(Directory(listOf(channel.copy(kind = ChannelKind.Direct, peerId = alex)), me), team)
        val slot = reader.slot(alex)
        reader.observe(alex, slot)
        val target = MessageTarget(room)
        val signal = PeopleEvent.Typing(alex, target, true)
        reader.onEvent(signal.copy(target = MessageTarget(room, root)))
        assertFalse(slot.typingInDirect)
        reader.onEvent(signal)
        assertTrue(slot.typingInDirect)
        reader.posted(room, alex, root)
        assertTrue(slot.typingInDirect)
        reader.posted(room, alex, "")
        assertFalse(slot.typingInDirect)
        reader.watch(target)
        reader.onEvent(signal)
        reader.clearTyping()
        assertTrue(reader.typists.isEmpty())
        reader.onEvent(signal)
        assertEquals(listOf(alex), reader.typists)
        advanceTimeBy(5001)
        assertFalse(slot.typingInDirect)
        assertTrue(reader.typists.isEmpty())
    }

    @Test fun liveConnectionUsesPushAndOccasionalSafetyChecksForVisibleUsers() = runTest {
        val reader = PeopleReader(backgroundScope, account {
            when (it.url.encodedPath) {
                "/api/v4/users/status/ids" -> """[{"user_id":"$alex","status":"online"}]"""
                "/api/v4/users/ids" -> "[$user]"
                else -> error("Unexpected request")
            }
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        fun counts() = requests.count { it.url.encodedPath.endsWith("/status/ids") } to
            requests.count { it.url.encodedPath.endsWith("/users/ids") }
        val slot = reader.slot(alex)
        reader.observe(alex, slot, custom = true)
        backgroundScope.launch { reader.refreshWhileVisible() }
        backgroundScope.launch { reader.refreshProfiles() }
        advanceTimeBy(1_000)
        assertEquals(1 to 1, counts())
        reader.reconnected()
        val status = UserStatus("coffee", "Break", null)
        reader.onEvent(PeopleEvent.Profile(alex, status))
        reader.onEvent(PeopleEvent.Status(alex, Presence.Away))
        advanceTimeBy(119_000)
        assertEquals(1 to 1, counts())
        assertEquals(Presence.Away, slot.presence)
        assertEquals(status, slot.custom)
        advanceTimeBy(2_000)
        assertEquals(2 to 1, counts())
        assertEquals(Presence.Online, slot.presence)
        advanceTimeBy(775_000)
        assertEquals(8 to 1, counts())
        advanceTimeBy(6_000)
        assertEquals(8 to 2, counts())
        assertNull(slot.custom)
    }

    @Test fun quickReturnDoesNotExtendPrePauseStatusesAsLive() = runTest {
        var profiles = 0
        var presence = 0
        val reader = PeopleReader(backgroundScope, account {
            if (it.url.encodedPath.endsWith("/status/ids")) {
                val value = if (++presence == 1) "online" else "away"
                """[{"user_id":"$alex","status":"$value"}]"""
            } else {
                val emoji = if (++profiles == 1) "coffee" else "wave"
                """[{"id":"$alex","username":"alex","props":{"customStatus":{"emoji":"$emoji"}}}]"""
            }
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        reader.observe(alex, slot, custom = true)
        reader.reconnected()
        backgroundScope.launch { reader.refreshWhileVisible() }
        backgroundScope.launch { reader.refreshProfiles() }
        advanceTimeBy(2_000)
        reader.disconnected(true)
        advanceTimeBy(5_000)
        reader.disconnected(false)
        reader.reconnected()
        advanceTimeBy(2_000)
        assertEquals(1 to 1, presence to profiles)
        assertEquals(Presence.Online, slot.presence)
        assertEquals("coffee", slot.custom?.emoji)
        advanceTimeBy(23_000)
        assertEquals(Presence.Away, slot.presence)
        assertEquals(2 to 1, presence to profiles)
        advanceTimeBy(270_000)
        assertEquals(2, profiles)
        assertEquals("wave", slot.custom?.emoji)
    }

    @Test fun lostRouteSuspendsBothReadersAndRestRecoveryDoesNotRequireHello() = runTest {
        val reader = PeopleReader(backgroundScope, account {
            if (it.url.encodedPath.endsWith("/status/ids")) """[{"user_id":"$alex","status":"online"}]"""
            else "[$user]"
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        reader.observe(alex, slot, custom = true)
        reader.reconnected()
        backgroundScope.launch { reader.refreshWhileVisible() }
        backgroundScope.launch { reader.refreshProfiles() }
        advanceTimeBy(2_000)
        assertEquals(2, requests.size)
        reader.disconnected(true)
        advanceTimeBy(2_000)
        reader.disconnected(false)
        reader.disconnected(false)
        reader.reconnected()
        advanceTimeBy(2_000)
        assertEquals(2, requests.size)
        assertEquals(Presence.Online, slot.presence)
        reader.disconnected(true)
        advanceTimeBy(920_000)
        assertEquals(2, requests.size)
        assertNull(slot.presence)
        reader.disconnected(false)
        advanceTimeBy(2_000)
        assertEquals(4, requests.size)
        assertEquals(Presence.Online, slot.presence)
        advanceTimeBy(31_000)
        assertEquals(5, requests.size)
        reader.reconnected()
        advanceTimeBy(2_000)
        assertEquals(5, requests.size)
    }

    @Test fun reconnectCoalescesRefreshAndUpdatesStaleVisibleSlots() = runTest {
        val reader = PeopleReader(backgroundScope, account {
            val value = if (requests.size == 1) "online" else "away"
            """[{"user_id":"$alex","status":"$value"}]"""
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        reader.observe(alex, slot)
        backgroundScope.launch { reader.refreshWhileVisible() }
        advanceTimeBy(2_000)
        reader.reconnected()
        advanceTimeBy(10_000)
        assertEquals(1, requests.size)
        reader.reconnected()
        advanceTimeBy(500)
        assertEquals(2, requests.size)
        assertEquals(Presence.Away, slot.presence)
        reader.release(slot)
        advanceTimeBy(90_000)
        assertEquals(2, requests.size)
    }

    @Test fun helloKeepsOnlyRecentInflightStatusBatches() = runTest {
        val recent = CompletableDeferred<Unit>()
        val old = CompletableDeferred<Unit>()
        val reader = PeopleReader(backgroundScope, account {
            val status = when (requests.size) {
                1 -> "online"
                2 -> { recent.await(); "away" }
                3 -> { old.await(); "offline" }
                else -> "dnd"
            }
            """[{"user_id":"$alex","status":"$status"}]"""
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        reader.observe(alex, slot)
        backgroundScope.launch { reader.refreshWhileVisible() }
        advanceTimeBy(32_000)
        assertEquals(2, requests.size)
        reader.reconnected()
        recent.complete(Unit)
        advanceTimeBy(2_000)
        assertEquals(Presence.Away, slot.presence)
        assertEquals(2, requests.size)
        reader.disconnected(false)
        advanceTimeBy(45_000)
        assertEquals(3, requests.size)
        reader.reconnected()
        old.complete(Unit)
        runCurrent()
        assertEquals(Presence.Away, slot.presence)
        advanceTimeBy(1_000)
        assertEquals(Presence.DoNotDisturb, slot.presence)
        assertEquals(4, requests.size)
    }

    @Test fun failedPresencePollBacksOffDespiteRemountingAndRecoversOnReconnect() = runTest {
        val reader = PeopleReader(backgroundScope, account {
            if (requests.size == 2) throw IOException()
            """[{"user_id":"$alex","status":"online"}]"""
        }, TypingSender(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val slot = reader.slot(alex)
        reader.observe(alex, slot)
        backgroundScope.launch { reader.refreshWhileVisible() }
        advanceTimeBy(32_000)
        assertEquals(2, requests.size)
        repeat(4) {
            reader.release(slot)
            reader.observe(alex, slot)
            advanceTimeBy(10_000)
        }
        assertEquals(2, requests.size)
        reader.reconnected()
        advanceTimeBy(2_000)
        assertEquals(3, requests.size)
    }

    @Test fun typingIsTransientScopedToThreadAndDoesNotLeakInputOrReplayOnReconnect() = runTest {
        val target = MessageTarget(room, root)
        val sender = TypingSender { testScheduler.currentTime }
        val reader = PeopleReader(backgroundScope, account { error("No network") },
            sender, {}, StandardTestDispatcher(testScheduler))
        reader.update(directory, team)
        reader.watch(target)
        reader.typing(target)
        val sent = mutableListOf<MessageTarget>()
        backgroundScope.launch { sender.events.collect { sent += it } }
        runCurrent()
        assertTrue(sent.isEmpty())
        reader.typing(MessageTarget(room))
        reader.typing(target)
        runCurrent()
        reader.typing(target)
        advanceTimeBy(3001)
        reader.typing(target)
        runCurrent()
        assertEquals(listOf(target, target), sent)
        val frame = JSONObject(target.typingFrame(5))
        assertEquals("user_typing", frame.getString("action"))
        assertEquals(5L, frame.getLong("seq"))
        assertEquals(2, frame.getJSONObject("data").length())
        assertEquals(root, frame.getJSONObject("data").getString("parent_id"))
        fun signal(user: String, parent: String, name: String = "typing") {
            val event = liveEvent("""{"event":"$name","broadcast":{"channel_id":"$room"},
                "data":{"user_id":"$user","parent_id":"$parent"}}""") as LiveEvent.Change
            reader.onEvent(event.people!!)
        }
        signal(alex, "")
        signal(me, root)
        assertTrue(reader.typists.isEmpty())
        signal(alex, root)
        signal(bob, root)
        advanceTimeBy(4000)
        signal(bob, root)
        advanceTimeBy(1001)
        assertEquals(listOf(bob), reader.typists)
        signal(bob, root, "stop_typing")
        assertTrue(reader.typists.isEmpty())
        signal(alex, root)
        reader.watch(MessageTarget(room))
        assertTrue(reader.typists.isEmpty())
    }
}
