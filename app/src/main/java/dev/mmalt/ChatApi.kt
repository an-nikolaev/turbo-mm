package dev.mmalt

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.text.Collator

// One instance per session. All calls, including JSON parsing, run on a worker dispatcher.
internal class ChatApi(private val http: ChatHttp, private val handles: DirectHandles?) : ChatSource {
    constructor(http: ChatHttp) : this(http, null)

    @Volatile private var lastDirectory: Directory? = null
    private var selfId: String? = null
    private var username = ""
    private var selfName = ""
    private var teams = emptyMap<String, String>()
    private var slugs = emptyMap<String, String>()
    @Volatile private var mentionProfile: Pair<String, MentionKeys>? = null

    fun mentionKeys(self: String): MentionKeys? = mentionProfile?.takeIf { it.first == self }?.second

    override suspend fun directory(): Directory = coroutineScope {
        val me = async {
            selfId ?: json {
                val profile = JSONObject(http.request("/users/me", null))
                username = profile.text("username")
                selfName = listOf("first_name", "last_name").map { profile.text(it).withoutBidiControls().trim() }
                    .filter(String::isNotEmpty).joinToString(" ")
                val id = profile.id()
                // Keep only rules from this login. Optional notification settings must never block the directory.
                mentionProfile = try {
                    id to MentionKeys(profile, id)
                } catch (_: JSONException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                id
            }.also { selfId = it }
        }
        // Mattermost streams all joined channels in a single array, across all teams.
        val rows = json { JSONArray(http.request("/users/me/channels?include_deleted=false", null)) }
        val userId = me.await()
        val teamIds = json {
            (0 until rows.length()).mapNotNullTo(mutableSetOf()) {
                rows.getJSONObject(it).text("team_id").takeIf(String::isNotEmpty)
            }
        }
        if (!teams.keys.containsAll(teamIds)) loadTeamNames()
        val channels = json {
            (0 until rows.length()).mapNotNull { index ->
                rows.getJSONObject(index).toChannel(userId, teams, slugs)
            }.sortedWith(compareByDescending<ChatChannel> { it.updatedAt }.thenBy { it.title })
        }
        val names = if (channels.any { it.generatedTitle == GeneratedTitle.Self }) {
            val label = selfName.ifBlank { username.trim().takeIf { it.isNotEmpty() }?.let { "@$it" }.orEmpty() }
            if (label.isBlank()) emptyMap() else mapOf(userId to label)
        } else emptyMap()
        Directory(channels, userId, System.currentTimeMillis(), names, username, rows.channelBanners()).also {
            if (handles != null) lastDirectory = it
        }
    }

    private suspend fun loadTeamNames() {
        // A missing team label should not block reading the channel list.
        try {
            val body = withTimeoutOrNull(2_000) { http.request("/users/me/teams", null) } ?: return
            val rows = JSONArray(body)
            teams = (0 until rows.length()).associate {
                val team = rows.getJSONObject(it)
                team.id() to team.text("display_name").ifBlank { team.text("name") }
            }
            slugs = (0 until rows.length()).associate {
                val team = rows.getJSONObject(it)
                team.id() to team.text("name")
            }
        } catch (e: IOException) {
            if (e is ChatHttpException && e.status == 401) throw e
        } catch (_: JSONException) {
            // Preserve previously known team names on an invalid optional response.
        }
    }

    override suspend fun names(userIds: List<String>): Map<String, String> {
        val ids = userIds.filterTo(linkedSetOf(), ID::matches)
        if (ids.isEmpty()) return emptyMap()
        val body = http.request("/users/ids", JSONArray(ids).toString())
        val logins = mutableMapOf<String, String>()
        val names = json {
            val rows = JSONArray(body)
            buildMap<String, String> {
                for (index in 0 until rows.length()) {
                    val user = rows.getJSONObject(index)
                    val id = user.id()
                    if (id !in ids) continue
                    val fullName = "${user.text("first_name")} ${user.text("last_name")}".withoutBidiControls().trim()
                    val username = user.text("username").withoutBidiControls().trim()
                    if (handles != null) logins[id] = user.text("username")
                    if (fullName.isNotBlank()) put(id, fullName)
                    else if (username.isNotBlank()) put(id, "@$username")
                }
            }
        }
        lastDirectory?.let { handles?.update(it, logins) }
        return names
    }

    override suspend fun posts(channelId: String, before: String?): PostPage {
        require(ID.matches(channelId) && (before == null || ID.matches(before)))
        val path = "/channels/$channelId/posts?per_page=$POSTS_PER_PAGE&collapsedThreads=true&skipFetchThreads=true" +
            (before?.let { "&before=$it" } ?: "")
        val body = http.request(path, null)
        return json {
            val response = JSONObject(body)
            val order = response.getJSONArray("order")
            val entries = response.getJSONObject("posts")
            val seen = mutableSetOf<String>()
            val receipts = mutableListOf<DeliveryReceipt>()
            // The map can also contain parent posts outside this page. Only order is authoritative.
            val posts = List(order.length()) { index ->
                val id = order.getString(index)
                if (id == before || !seen.add(id)) throw JSONException("Invalid cursor")
                val post = entries.getJSONObject(id)
                if (post.id() != id || post.text("channel_id") != channelId) throw JSONException("Invalid post")
                if (before == null && (post.has("pending_post_id") || !post.isNull("file_ids") ||
                        post.optJSONObject("metadata")?.has("files") == true)) {
                    post.receipt()?.let(receipts::add)
                }
                post.toPost(id, channelId)
            }
            // prev_post_id identifies the first *unloaded* post. Using it as "before" skips a row.
            val previous = response.opt("prev_post_id")
            val more = when {
                !response.has("prev_post_id") -> posts.size >= POSTS_PER_PAGE
                previous == "" -> false
                previous !is String || !ID.matches(previous) || posts.isEmpty() ||
                    previous == before || previous in seen -> throw JSONException("Invalid previous post")
                else -> true
            }
            PostPage(posts, if (more) posts.last().id else null, receipts)
        }
    }

    override suspend fun unread(channelId: String, after: String?): List<ChatPost> {
        require(ID.matches(channelId) && (after == null || ID.matches(after)))
        val path = if (after == null) {
            "/users/me/channels/$channelId/posts/unread?limit_before=8&limit_after=50"
        } else "/channels/$channelId/posts?after=$after&per_page=$POSTS_PER_PAGE"
        val body = http.request("$path&collapsedThreads=true&skipFetchThreads=true", null)
        return json {
            val response = JSONObject(body)
            val order = response.getJSONArray("order")
            val posts = response.getJSONObject("posts")
            List(order.length()) { index ->
                val id = order.getString(index)
                val post = posts.getJSONObject(id)
                if (post.id() != id || post.text("channel_id") != channelId || id == after) {
                    throw JSONException("Invalid unread window")
                }
                post.toPost(id, channelId)
            }.filterNot { it.deleted }.distinctBy { it.id }.sortedByDescending { it.createdAt }
        }
    }

    override suspend fun post(id: String): ChatPost {
        require(ID.matches(id))
        val body = http.request("/posts/$id?collapsedThreads=true", null)
        return json {
            val row = JSONObject(body)
            val channel = row.text("channel_id")
            if (row.id() != id || !ID.matches(channel) || row.optLong("delete_at") > 0) throw ChatHttpException(404)
            row.toPost(id, channel)
        }
    }

    override suspend fun around(channelId: String, root: ChatPost): List<ChatPost> = coroutineScope {
        require(ID.matches(channelId) && ID.matches(root.id) && root.channelId == channelId)
        suspend fun side(direction: String): List<ChatPost> {
            val path = "/channels/$channelId/posts?per_page=20&collapsedThreads=true&$direction=${root.id}"
            val response = json { JSONObject(http.request(path, null)) }
            return json {
                val order = response.getJSONArray("order")
                val posts = response.getJSONObject("posts")
                List(order.length()) { index ->
                    val id = order.getString(index)
                    val post = posts.getJSONObject(id)
                    if (post.id() != id || post.text("channel_id") != channelId) throw JSONException("Invalid context")
                    post.toPost(id, channelId)
                }
            }
        }
        val newer = async { side("after") }
        val older = async { side("before") }
        val original = post(root.id)
        if (original.channelId != channelId) throw ChatHttpException(404)
        (listOf(original) + newer.await() + older.await()).filterNot { it.deleted }
            .distinctBy { it.id }.sortedByDescending { it.createdAt }
    }
}

private val ID = Regex("[a-zA-Z0-9]{26}")

// Android's JSONException may contain the complete response, including private messages.
private inline fun <T> json(parse: () -> T): T = try {
    parse()
} catch (_: JSONException) {
    throw JSONException("Invalid Mattermost response")
}

private fun JSONObject.text(key: String) = opt(key) as? String ?: ""
private fun JSONObject.id() = text("id").takeIf(ID::matches) ?: throw JSONException("Invalid ID")

// Only use metadata as a fallback when the server omitted file_ids entirely.
// An explicit empty list must never resurrect a removed or hidden attachment.
internal fun JSONObject.visibleFileIds(): JSONArray? = when {
    optLong("delete_at") != 0L || text("type") == "burn_on_read" -> null
    (optJSONObject("metadata")?.optInt("redacted_file_count") ?: 0) > 0 -> null
    has("file_ids") -> optJSONArray("file_ids")
    else -> receiptFiles()?.takeIf { it.isNotEmpty() }?.let { JSONArray(it) }
}

// The desktop gallery orders by creation time, then by filename with numeric collation.
// A display sort must never be mistaken for a server acknowledgement of a manual reorder.
internal fun JSONObject.filesInDisplayOrder(visible: Set<String>, desktop: Boolean = true): Map<String, JSONObject?> {
    if (visible.isEmpty()) return emptyMap()
    val ordered = linkedMapOf<String, JSONObject?>()
    val files = optJSONObject("metadata")?.optJSONArray("files")
    if (files != null) for (i in 0 until files.length()) {
        val file = files.optJSONObject(i) ?: continue
        val id = file.opt("id") as? String ?: continue
        if (id in visible) ordered[id] = file
    }
    if (desktop && ordered.size > 1 && ordered.values.all { it != null && it.optLong("create_at") > 0 }) {
        val byTime = ordered.values.filterNotNull().sortedBy { it.getLong("create_at") }
        val collator by lazy(LazyThreadSafetyMode.NONE) { Collator.getInstance() }
        ordered.clear()
        for (group in byTime.groupBy { it.getLong("create_at") }.values) {
            val sorted = if (group.size == 1 || group.any { it.text("name").isBlank() }) group else {
                val names = group.associateWith { it.text("name").take(255) }
                val width = names.values.maxOf { it.length }
                val keys = names.mapValues { (_, name) ->
                    collator.getCollationKey(fileDigits.replace(name) { it.value.padStart(width, '0') })
                }
                group.sortedBy { keys.getValue(it) }
            }
            for (file in sorted) ordered[file.getString("id")] = file
        }
    }
    // Keep files with missing metadata as placeholders in their original relative order.
    for (id in visible) ordered.putIfAbsent(id, null)
    return ordered
}

private val fileDigits = Regex("[0-9]+")

private fun JSONObject.toChannel(selfId: String, teams: Map<String, String>, slugs: Map<String, String>): ChatChannel? {
    if (optLong("delete_at") != 0L) return null
    val kind = when (getString("type")) {
        "O" -> ChannelKind.Public
        "P" -> ChannelKind.Private
        "D" -> ChannelKind.Direct
        "G" -> ChannelKind.Group
        else -> return null
    }
    val id = id()
    val name = text("name")
    val display = text("display_name").trim()
    var peerId: String? = null
    var generated: GeneratedTitle? = null
    val title = when (kind) {
        ChannelKind.Direct -> {
            val members = name.split("__")
            if (members.size == 2 && selfId in members && members.all(ID::matches)) {
                peerId = members.firstOrNull { it != selfId }
            }
            if (name == "${selfId}__$selfId") {
                generated = GeneratedTitle.Self
                UiStrings.Russian.selfChat
            } else display.ifBlank {
                generated = GeneratedTitle.Direct
                "${UiStrings.Russian.directChat} · ${(peerId ?: id).take(6)}"
            }
        }
        ChannelKind.Group -> display.ifBlank {
            generated = GeneratedTitle.Group
            "${UiStrings.Russian.groupChat} · ${id.take(6)}"
        }
        else -> display.ifBlank { name.ifBlank { throw JSONException("Missing channel name") } }
    }
    val activity = optLong("last_post_at").takeIf { it > 0 } ?: optLong("create_at")
    val teamId = text("team_id").takeIf(ID::matches).orEmpty()
    return ChatChannel(id, kind, title, activity, peerId, teams[teamId].orEmpty(),
        teamId, optLong("total_msg_count"), optLong("total_msg_count_root"), slugs[teamId].orEmpty(),
        if (kind == ChannelKind.Public || kind == ChannelKind.Private) name else "", generated)
}

internal fun JSONObject.toPost(id: String, channelId: String): ChatPost {
    val deleted = optLong("delete_at") > 0
    val type = text("type")
    val props = optJSONObject("props")
    val message = text("message")
    val hidden = deleted || type == "burn_on_read"
    val webhook = !hidden && props?.optBoolean("from_webhook") == true
    val author = text("user_id")
    val icon = when {
        !webhook -> null
        props?.optBoolean("use_user_icon") == true -> if (ID.matches(author)) "$SERVER/api/v4/users/$author/image" else null
        else -> webhookIconUrl(props?.text("override_icon_url").orEmpty())
    }
    val files = visibleFileIds()
    val images = mutableListOf<String>()
    val documents = mutableListOf<Attachment>()
    var unknownFiles = 0
    if (files != null) {
        val visible = linkedSetOf<String>()
        for (i in 0 until files.length()) {
            val fileId = files.opt(i) as? String
            if (fileId != null && ID.matches(fileId)) visible += fileId else unknownFiles++
        }
        for ((fileId, file) in filesInDisplayOrder(visible)) {
            if (file != null && (file.text("mime_type").startsWith("image/") ||
                    file.text("mime_type").isBlank() && file.optBoolean("has_preview_image"))) {
                images += fileId
            } else documents += file?.toAttachment() ?: Attachment(fileId, "")
        }
    }
    val otherFiles = documents.size + unknownFiles
    val caption = when {
        deleted -> null
        hidden -> PostCaption.Disappearing
        otherFiles > 0 || images.isNotEmpty() || message.isNotBlank() -> null
        (props?.optJSONArray("attachments")?.length() ?: 0) > 0 -> PostCaption.Attachment
        else -> PostCaption.Empty
    }
    return ChatPost(
        id, channelId, author, if (hidden || caption != null) "" else message, getLong("create_at"),
        caption = caption, otherFiles = otherFiles, files = documents,
        cardsJson = if (hidden) null else props?.optJSONArray("attachments")?.botCardsJson(),
        webhook = webhook, iconUrl = icon,
        linkPreview = if (hidden) null else linkPreviewJson(),
        edited = optLong("edit_at") > 0,
        reply = text("root_id").isNotEmpty(),
        deleted = deleted,
        system = type.startsWith("system_"),
        membership = isMembershipPost(type),
        priority = if (hidden || text("root_id").isNotEmpty()) null
            else when (optJSONObject("metadata")?.optJSONObject("priority")?.optString("priority")) {
                "important" -> MessagePriority.Important
                "urgent" -> MessagePriority.Urgent
                else -> null
            },
        authorOverride = if (webhook) props?.text("override_username").orEmpty() else "",
        rootId = text("root_id").takeIf(ID::matches).orEmpty(),
        replyCount = optInt("reply_count").coerceAtLeast(0),
        imageIds = images,
        reactions = if (deleted || type == "burn_on_read") emptyList()
            else optJSONObject("metadata")?.optJSONArray("reactions")?.reactionKeys(id).orEmpty(),
        following = if (deleted || text("root_id").isNotEmpty()) null else opt("is_following") as? Boolean,
    ).withParticipants(if (hidden) null else optJSONArray("participants"))
}

// Membership notices stay in the timeline. Other system posts, including channel edits, are distinct.
internal fun isMembershipPost(type: String): Boolean = when (type) {
    "system_join_channel", "system_leave_channel", "system_add_to_channel", "system_remove_from_channel",
    "system_join_leave", "system_add_remove", "system_guest_join_channel", "system_add_guest_to_chan",
    "system_join_team", "system_leave_team", "system_add_to_team", "system_remove_from_team" -> true
    else -> false
}

// The collapsed API already supplies the user IDs, oldest to newest. Do not request each thread.
internal fun ChatPost.withParticipants(users: JSONArray?): ChatPost {
    if (users == null || replyCount == 0 || deleted || caption == PostCaption.Disappearing) return this
    val unique = linkedSetOf<String>()
    for (i in users.length() - 1 downTo 0) {
        val user = users.optJSONObject(i)?.text("id") ?: users.optString(i)
        if (ID.matches(user)) unique += user
    }
    return if (unique.isEmpty()) this else copy(participantIds = unique.take(3), participantCount = unique.size)
}
