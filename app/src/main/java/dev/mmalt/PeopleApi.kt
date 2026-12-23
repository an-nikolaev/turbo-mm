package dev.mmalt

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException

internal const val MAX_PEERS = 7
internal const val MENTION_USERNAME = "[a-z0-9][a-z0-9._-]{0,63}"
private val usernamePattern = Regex(MENTION_USERNAME)

internal fun String.isPersonalUsername() =
    this != "channel" && this != "here" && this != "all" && usernamePattern.matches(this)

internal data class Person(
    val id: String,
    val name: String,
    val username: String = "",
    val nickname: String = "",
    val position: String = "",
    val email: String = "",
    val bot: Boolean = false,
    val customStatus: UserStatus? = null,
    val agent: Boolean = false,
    val showLastActive: Boolean = !bot,
) {
    fun matches(query: String): Boolean = name.contains(query, true) ||
        username.contains(query, true) || nickname.contains(query, true)

    // The server can include agents unconditionally. Allow explicit mentions of
    // bots and agents while preserving fuzzy matching for ordinary users.
    fun suggestedFor(query: String) = !bot && !agent || query.isNotBlank() && (
        username.startsWith(query, true) || name.startsWith(query, true) || nickname.startsWith(query, true))
}

internal enum class Presence(val wire: String) {
    Online("online"), Away("away"), DoNotDisturb("dnd"), OutOfOffice("ooo"), Offline("offline");

    companion object {
        fun parse(value: String) = entries.firstOrNull { it.wire == value }
    }
}

private fun JSONObject.label(key: String) = (opt(key) as? String).orEmpty().trim()

// An absent preference uses the server default. An explicit opt-out must win.
internal fun JSONObject.showLastActive(): Boolean {
    if (optBoolean("is_bot")) return false
    val props = optJSONObject("props") ?: return isNull("props")
    return !props.has("show_last_active") || props.optBoolean("show_last_active")
}

internal data class UserStatus(val emoji: String, val text: String, val until: Instant?) {
    fun active(at: Instant) = until == null || at < until
}

// Mattermost stores a JSON string in props.customStatus. A broken optional value must
// never prevent the profile or the rest of the batch from being displayed.
internal fun JSONObject.userStatus(): UserStatus? {
    if (optBoolean("is_bot")) return null
    val data = when (val raw = optJSONObject("props")?.opt("customStatus")) {
        is JSONObject -> raw
        is String -> try { JSONObject(raw) } catch (_: JSONException) { return null }
        else -> return null
    }
    val emoji = data.label("emoji").trim(':')
    val text = data.label("text")
    if (emoji.isBlank() && text.isBlank()) return null
    val expiry = data.label("expires_at")
    val until = when {
        expiry.isEmpty() || expiry == "0001-01-01T00:00:00Z" -> null
        expiry.getOrNull(4) != '-' -> return null // RFC 3339 year, safe for epoch milliseconds.
        else -> try { Instant.parse(expiry) } catch (_: DateTimeParseException) { return null }
    }
    return UserStatus(emoji.ifBlank { "speech_balloon" }, text, until)
}

private fun JSONObject.person(): Person? {
    val id = label("id").takeIf(threadIdPattern::matches) ?: return null
    if (optLong("delete_at") != 0L) return null
    val username = label("username")
    if (username.isBlank() || username.any { it.isWhitespace() || it.isISOControl() || it.isBidiControl() }) return null
    val name = "${label("first_name")} ${label("last_name")}".withoutBidiControls().trim().ifBlank { "@$username" }
    return Person(id, name, username, label("nickname"), label("position"), label("email"), optBoolean("is_bot"),
        userStatus(), showLastActive = showLastActive())
}

private fun JSONArray.people() = (0 until length()).mapNotNull { optJSONObject(it)?.person() }

internal class PeopleApi(private val api: AccountApi) {
    suspend fun profiles(ids: Set<String>): List<Person> {
        require(ids.size in 1..25 && ids.all(threadIdPattern::matches))
        return JSONArray(api.post("/users/ids", JSONArray(ids).toString())).people().filter { it.id in ids }
    }

    suspend fun search(query: String): List<Person> {
        require(query.isNotBlank())
        val body = JSONObject().put("term", query).put("limit", 25).put("allow_inactive", false)
        return JSONArray(api.post("/users/search", body.toString())).people().distinctBy { it.id }.take(25)
    }

    suspend fun mentions(query: String, channel: ChatChannel, teamId: String?): List<Person> {
        require(threadIdPattern.matches(channel.id))
        val url = SERVER.toHttpUrl().newBuilder().addQueryParameter("name", query).addQueryParameter("limit", "12")
        // Mattermost rejects in_channel without in_team, e.g. a DM with no current workspace.
        if (teamId != null && threadIdPattern.matches(teamId)) {
            url.addQueryParameter("in_channel", channel.id).addQueryParameter("in_team", teamId)
        }
        val result = JSONObject(api.get("/users/autocomplete?${url.build().encodedQuery}"))
        val agents = result.optJSONArray("agents")?.people().orEmpty().associate { it.id to it.copy(agent = true) }
        val users = result.optJSONArray("users")?.people().orEmpty() + result.optJSONArray("out_of_channel")?.people().orEmpty()
        return (users + agents.values).map { agents[it.id] ?: it }.filter { it.suggestedFor(query) }
            .distinctBy { it.id }.take(12)
    }

    suspend fun profile(id: String): Person {
        require(threadIdPattern.matches(id))
        return JSONObject(api.get("/users/$id")).person()?.takeIf { it.id == id }
            ?: throw IOException("Profile unavailable")
    }

    suspend fun profileByUsername(username: String): Person {
        require(username.isPersonalUsername())
        return JSONObject(api.get("/users/username/$username")).person()?.takeIf {
            it.username.equals(username, ignoreCase = true)
        } ?: throw IOException("Profile unavailable")
    }

    suspend fun profileSettings(id: String): ProfileSettings {
        require(threadIdPattern.matches(id))
        val row = JSONObject(api.get("/users/me"))
        val person = row.person()?.takeIf { it.id == id && !it.bot } ?: throw IOException("Invalid account")
        val service = row.opt("auth_service") as? String
        // Match the official client's joint LDAP + SAML locks. Unknown policies are read-only.
        val config = if (service == "saml" || service == "ldap")
            JSONObject(api.get("/config/client?format=old")) else null
        fun unlocked(field: String) = service == "" || config != null &&
            config.opt("Ldap${field}AttributeSet")?.toString() == "false" &&
            config.opt("Saml${field}AttributeSet")?.toString() == "false"
        return ProfileSettings(person, unlocked("Nickname"), unlocked("Position"))
    }

    suspend fun patchProfile(id: String, edit: ProfileChange.Fields): Person {
        require(edit.before.person.id == id && edit.valid())
        val current = profileSettings(id)
        val body = JSONObject()
        if (edit.nickname != edit.before.person.nickname) {
            if (!current.canChangeNickname || current.person.nickname != edit.before.person.nickname) throw ProfileConflict()
            body.put("nickname", edit.nickname)
        }
        if (edit.position != edit.before.person.position) {
            if (!current.canChangePosition || current.person.position != edit.before.person.position) throw ProfileConflict()
            body.put("position", edit.position)
        }
        val result = JSONObject(api.put("/users/me/patch", body.toString()))
        val saved = result.person()
        if (saved == null || saved.id != id || saved.bot ||
            body.has("nickname") && result.opt("nickname") != edit.nickname ||
            body.has("position") && result.opt("position") != edit.position) throw IOException("Profile edit not confirmed")
        return saved
    }

    suspend fun availability(id: String, value: Presence) {
        require(threadIdPattern.matches(id) && value != Presence.OutOfOffice)
        val body = JSONObject().put("user_id", id).put("status", value.wire)
        val result = JSONObject(api.put("/users/$id/status", body.toString()))
        if (result.label("status") != "OK" &&
            (result.label("status") != value.wire || result.label("user_id") != id)) throw IOException("Status not confirmed")
    }

    suspend fun customStatus(edit: ProfileChange.Custom) {
        val path = "/users/me/status/custom"
        val status = edit.value
        val response = if (status == null) api.delete(path) else {
            require(edit.valid())
            val body = JSONObject().put("emoji", status.emoji).put("text", status.text)
                .put("duration", edit.expiry.wire)
            status.until?.let { body.put("expires_at", it.toString()) }
            api.put(path, body.toString())
        }
        if (JSONObject(response).label("status") != "OK") throw IOException("Custom status not confirmed")
    }

    suspend fun statuses(ids: Set<String>): Map<String, PeopleEvent.Status> {
        require(ids.size in 1..200 && ids.all(threadIdPattern::matches))
        val data = JSONArray(api.post("/users/status/ids", JSONArray(ids).toString()))
        return buildMap {
            for (index in 0 until data.length()) {
                val row = data.optJSONObject(index) ?: continue
                val status = row.presenceEvent() ?: continue
                if (status.user in ids) put(status.user, status)
            }
        }
    }

    suspend fun conversation(self: String, peers: List<String>): String {
        require(threadIdPattern.matches(self) && peers.size in 1..MAX_PEERS)
        require(peers.all(threadIdPattern::matches) && peers.distinct().size == peers.size)
        val direct = peers.size == 1
        require(direct || self !in peers)
        val members = listOf(self) + peers
        val endpoint = if (direct) "/channels/direct" else "/channels/group"
        val row = JSONObject(api.post(endpoint, JSONArray(members).toString()))
        val id = row.label("id")
        val kind = if (direct) "D" else "G"
        if (!threadIdPattern.matches(id) || row.label("type") != kind || row.optLong("delete_at") != 0L ||
            direct && row.label("name").split("__").sorted() != members.sorted()
        ) throw IOException("Invalid conversation")
        return id
    }
}
