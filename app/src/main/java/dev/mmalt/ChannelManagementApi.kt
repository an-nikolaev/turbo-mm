package dev.mmalt

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class BrowseChannel(val id: String, val title: String, val slug: String, val purpose: String)
internal data class ChannelPerson(val id: String, val title: String, val username: String)
internal data class ChannelFile(val attachment: Attachment, val photo: Boolean, val postId: String?)
internal enum class ChannelNotifyField(val key: String, vararg val choices: String) {
    Unread("mark_unread", "all", "mention"),
    Desktop("desktop", "default", "all", "mention", "none"),
    Mobile("push", "default", "all", "mention", "none"),
    Email("email", "default", "true", "false"),
    IgnoreMentions("ignore_channel_mentions", "default", "on", "off"),
}

internal data class ChannelNotifications(
    val channel: String, val user: String, val levels: Map<ChannelNotifyField, String>,
) {
    val muted get() = levels[ChannelNotifyField.Unread] == "mention"
}
internal data class ChannelPage<T>(val rows: List<T>, val more: Boolean = false)
internal class FolderConflict : IOException()
internal class FolderNameTaken : IOException()
internal class ChannelDetailsConflict : IOException()
internal data class ChannelDescription(val id: String, val header: String, val purpose: String) {
    fun valid() = header.length <= 1024 && purpose.length <= 250
}

internal val ChatChannel.hasDescription get() = kind == ChannelKind.Public || kind == ChannelKind.Private
internal val ChatChannel.canLeave get() = hasDescription && threadIdPattern.matches(id) &&
    threadIdPattern.matches(teamId) && channelTarget.matches("~$slug") && !slug.equals("town-square", true)

internal fun ChatChannel.channelUrl(): String? {
    if (!hasDescription || !channelTarget.matches("~$teamSlug") || !channelTarget.matches("~$slug")) return null
    return "$SERVER/$teamSlug/channels/$slug"
}

private val categoryKey = Regex("[A-Za-z0-9_-]+")
private const val PAGE_SIZE = 50
private fun String.id() = apply { require(threadIdPattern.matches(this)) }
private fun JSONObject.label(key: String) = (opt(key) as? String).orEmpty().trim()
private fun JSONArray.ids() = List(length()) { getString(it).id() }
private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
private fun categoriesPath(team: String) = "/users/me/teams/${team.id()}/channels/categories"

internal enum class FolderSort(val wire: String) { Manual("manual"), Recent("recent"), Alphabetical("alpha") }

internal val SidebarFolder.canReorder get() = type == "channels" || type == "custom"

// Only permute visible entries. Pinned sections and chats omitted from the local directory
// retain their original slots in the full server list.
private fun List<String>.replaceSlots(order: List<String>): List<String> {
    val keys = order.toSet()
    require(order.size >= 2 && keys.size == order.size)
    if (size != distinct().size || !toSet().containsAll(keys)) throw FolderConflict()
    val next = order.iterator()
    return map { if (it in keys) next.next() else it }
}

internal fun SidebarFolder.supports(channel: ChatChannel): Boolean {
    if (channel.teamId.isNotEmpty() && channel.teamId != teamId) return false
    val direct = channel.kind == ChannelKind.Direct || channel.kind == ChannelKind.Group
    return type == "favorites" || type == "custom" || type == if (direct) "direct_messages" else "channels"
}

// SidebarFolder is a display projection. Edit the latest raw team response so the server retains
// settings (including sort_order and muted), hidden DMs and channels absent from this device.
private class FolderSnapshot(val team: String, val user: String, val data: String) {
    private val response = JSONObject(data)
    val rows = response.getJSONArray("categories").objects()
    init {
        require(rows.isNotEmpty() && rows.map { it.getString("id") }.distinct().size == rows.size)
        for (row in rows) {
            require(row.optString("team_id", team) == team && row.optString("user_id", user) == user)
            require(categoryKey.matches(row.getString("id")) && row.getString("id") != "order")
            if (!row.isNull("channel_ids")) row.getJSONArray("channel_ids").ids()
        }
    }

    private fun category(folder: SidebarFolder): JSONObject {
        val row = rows.singleOrNull { "$team:${it.getString("id")}" == folder.id } ?: throw FolderConflict()
        if (folder.teamId != team || row.getString("type") != folder.type ||
            folder.type == "custom" && row.label("display_name") != folder.title) throw FolderConflict()
        return row
    }

    fun serverOrder(): List<String> {
        val ids = rows.map { it.getString("id") }
        val array = response.optJSONArray("order") ?: throw FolderConflict()
        val order = List(array.length()) { array.getString(it) }
        if (ids.size != order.size || ids.toSet() != order.toSet()) throw FolderConflict()
        return order
    }

    fun reorder(before: List<SidebarFolder>, order: List<String>): List<String> {
        val keys = before.map { it.id }
        require(before.all { it.canReorder } && keys.size == order.size && keys.toSet() == order.toSet())
        val server = serverOrder()
        val current = sidebarFolders(team, user, data).filter { it.canReorder }
        if (current.map { it.id } != keys) throw FolderConflict()
        val raw = before.associate { it.id to category(it).getString("id") }
        return server.replaceSlots(order.map(raw::getValue))
    }

    fun reorderChats(folder: SidebarFolder, order: List<String>): JSONObject {
        require(folder.canReorder || folder.type == "favorites")
        val row = category(folder)
        val ids = row.optJSONArray("channel_ids")?.ids().orEmpty()
        if (row.optString("sorting") != folder.sorting || ids != folder.channels) throw FolderConflict()
        return row.put("sorting", FolderSort.Manual.wire).put("channel_ids", JSONArray(ids.replaceSlots(order)))
    }

    fun change(channel: ChatChannel, target: SidebarFolder, fromFavorites: Boolean): JSONArray {
        val id = channel.id.id()
        require(target.supports(channel))
        val destination = category(target)
        val changed = JSONArray()
        val source = rows.filter { it.optJSONArray("channel_ids")?.ids()?.contains(id) == true }
        if (source.singleOrNull() === destination) return changed
        if (fromFavorites && source.none { it.optString("type") == "favorites" }) throw FolderConflict()
        for (row in source) {
            if (row === destination) continue
            if (row.optString("type") !in setOf("channels", "favorites", "direct_messages", "custom")) throw FolderConflict()
            changed.put(row.put("channel_ids", JSONArray(row.getJSONArray("channel_ids").ids() - id)))
        }
        if (destination !in source) {
            val ids = destination.optJSONArray("channel_ids")?.ids().orEmpty()
            changed.put(destination.put("channel_ids", JSONArray(listOf(id) + ids)))
        }
        return changed
    }

    fun edit(folder: SidebarFolder): JSONObject {
        require(folder.type == "custom")
        val row = category(folder)
        if (row.optString("sorting") != folder.sorting) throw FolderConflict()
        return row
    }

    fun save(folder: SidebarFolder?, title: String, sort: FolderSort): JSONObject {
        require(title.isNotBlank() && title.length <= 64)
        val row = if (folder == null) {
            JSONObject().put("team_id", team).put("user_id", user).put("type", "custom")
                .put("channel_ids", JSONArray())
        } else edit(folder)
        if (rows.any { it !== row && it.label("display_name").equals(title, true) }) throw FolderNameTaken()
        return row.put("display_name", title).put("sorting", sort.wire)
    }
}

internal class ChannelManagementApi(private val api: AccountApi) {
    private fun ChatChannel.description(data: String): ChannelDescription {
        val row = JSONObject(data)
        val type = if (kind == ChannelKind.Public) "O" else "P"
        if (row.label("id") != id || row.label("team_id") != teamId || row.label("type") != type ||
            row.optLong("delete_at") != 0L) throw ChannelDetailsConflict()
        return ChannelDescription(id, row.get("header") as String, row.get("purpose") as String)
    }

    suspend fun description(channel: ChatChannel): ChannelDescription {
        require(channel.hasDescription && threadIdPattern.matches(channel.teamId))
        return channel.description(api.get("/channels/${channel.id.id()}"))
    }

    suspend fun updateDescription(
        channel: ChatChannel, before: ChannelDescription, after: ChannelDescription,
    ): ChannelDescription {
        require(before.id == channel.id && after.id == channel.id && after != before && after.valid())
        // Do not overwrite another editor's changes to a field we never touched.
        val current = description(channel)
        val body = JSONObject()
        if (before.header != after.header) {
            if (current.header != before.header) throw ChannelDetailsConflict()
            body.put("header", after.header)
        }
        if (before.purpose != after.purpose) {
            if (current.purpose != before.purpose) throw ChannelDetailsConflict()
            body.put("purpose", after.purpose)
        }
        val saved = channel.description(api.put("/channels/${channel.id}/patch", body.toString()))
        if (body.has("header") && saved.header != after.header ||
            body.has("purpose") && saved.purpose != after.purpose) throw IOException("Channel edit not confirmed")
        return saved
    }

    private suspend fun snapshot(team: String, user: String) =
        FolderSnapshot(team, user.id(), api.get(categoriesPath(team)))

    suspend fun folders(team: String, user: String): List<SidebarFolder> =
        sidebarFolders(team, user, snapshot(team, user).data)

    suspend fun reorder(
        team: String, user: String, before: List<SidebarFolder>, order: List<String>,
    ): List<SidebarFolder> {
        val current = snapshot(team, user)
        val ids = current.reorder(before, order)
        if (ids == current.serverOrder()) return sidebarFolders(team, user, current.data)
        api.put("${categoriesPath(team)}/order", JSONArray(ids).toString())
        val saved = snapshot(team, user)
        if (saved.serverOrder() != ids) throw FolderConflict()
        return sidebarFolders(team, user, saved.data)
    }

    suspend fun reorderChats(
        team: String, user: String, folder: SidebarFolder, order: List<String>,
    ): List<SidebarFolder> {
        val current = snapshot(team, user)
        val row = current.reorderChats(folder, order)
        val ids = row.getJSONArray("channel_ids").ids()
        if (folder.sorting == FolderSort.Manual.wire && folder.channels == ids)
            return sidebarFolders(team, user, current.data)
        api.put("${categoriesPath(team)}/${row.getString("id")}", row.toString())
        val saved = folders(team, user)
        if (saved.none { it.id == folder.id && it.sorting == FolderSort.Manual.wire && it.channels == ids })
            throw FolderConflict()
        return saved
    }

    suspend fun move(
        team: String, user: String, channel: ChatChannel, target: SidebarFolder, fromFavorites: Boolean = false,
    ): List<SidebarFolder> {
        val current = snapshot(team, user)
        val changes = current.change(channel, target, fromFavorites)
        if (changes.length() == 0) return sidebarFolders(team, user, current.data)
        api.put(categoriesPath(team), changes.toString())
        val rows = folders(team, user)
        if (rows.none { it.id == target.id && channel.id in it.channels } &&
            !(target.type == "direct_messages" && rows.none { channel.id in it.channels })) throw FolderConflict()
        return rows
    }

    suspend fun save(
        team: String, user: String, folder: SidebarFolder?, name: String, sort: FolderSort,
    ): List<SidebarFolder> {
        val title = name.trim()
        val body = snapshot(team, user).save(folder, title, sort)
        val path = categoriesPath(team)
        if (folder == null) api.post(path, body.toString())
        else api.put("$path/${body.getString("id")}", body.toString())
        val rows = folders(team, user)
        if (rows.none { it.type == "custom" && it.title == title && (folder == null || it.id == folder.id) })
            throw FolderConflict()
        return rows
    }

    suspend fun remove(team: String, user: String, folder: SidebarFolder): List<SidebarFolder> {
        val row = snapshot(team, user).edit(folder)
        if (row.optJSONArray("channel_ids")?.ids().orEmpty().toSet() != folder.channels.toSet()) throw FolderConflict()
        api.delete("${categoriesPath(team)}/${row.getString("id")}")
        val rows = folders(team, user)
        if (rows.any { it.id == folder.id }) throw FolderConflict()
        return rows
    }

    suspend fun mute(channel: String, user: String, muted: Boolean) {
        val path = "/channels/${channel.id()}/members/${user.id()}"
        val member = JSONObject(api.get(path))
        require(member.getString("channel_id") == channel && member.getString("user_id") == user)
        val settings = member.getJSONObject("notify_props")
        val desired = if (muted) "mention" else "all"
        if (settings.optString("mark_unread") == desired) return
        settings.put("mark_unread", desired)
        val result = JSONObject(api.put("$path/notify_props", settings.toString()))
        if (result.optString("status") != "OK") throw IOException("Notification settings not confirmed")
    }

    suspend fun notifications(channel: String, user: String): ChannelNotifications {
        val member = JSONObject(api.get("/channels/${channel.id()}/members/${user.id()}"))
        require(member.label("channel_id") == channel && member.label("user_id") == user)
        val props = member.getJSONObject("notify_props")
        return ChannelNotifications(channel, user, ChannelNotifyField.entries.associateWith { field ->
            props.label(field.key).ifEmpty { field.choices.first() }
        })
    }

    // Mattermost merges partial notify_props. Don't reset other devices' sounds, thread settings,
    // or an unrelated option changed in the browser while this dialog was open.
    suspend fun saveNotifications(before: ChannelNotifications, levels: Map<ChannelNotifyField, String>): ChannelNotifications {
        val edits = levels.filter { (field, value) -> value != before.levels[field] }
        require(edits.isNotEmpty() && edits.all { (field, value) -> value in field.choices })
        val latest = notifications(before.channel, before.user)
        val body = JSONObject()
        edits.forEach { (field, value) ->
            if (latest.levels[field] != value) {
                if (before.levels[field] != latest.levels[field]) throw ChannelDetailsConflict()
                body.put(field.key, value)
            }
        }
        if (body.length() == 0) return latest
        val path = "/channels/${before.channel}/members/${before.user}/notify_props"
        if (JSONObject(api.put(path, body.toString())).optString("status") != "OK")
            throw IOException("Notification settings not confirmed")
        val saved = notifications(before.channel, before.user)
        if (edits.any { (field, level) -> saved.levels[field] != level }) throw ChannelDetailsConflict()
        return saved
    }

    suspend fun browse(team: String, query: String, page: Int): ChannelPage<BrowseChannel> {
        require(page >= 0)
        val path = "/teams/${team.id()}/channels"
        val data = if (query.isBlank()) api.get("$path?page=$page&per_page=$PAGE_SIZE")
            else api.post("$path/search", JSONObject().put("term", query.trim()).toString())
        val rows = JSONArray(data)
        val result = rows.objects().mapNotNull { row ->
            if (row.label("team_id") != team || row.label("type") != "O" || row.optLong("delete_at") != 0L) return@mapNotNull null
            val slug = row.label("name")
            BrowseChannel(row.getString("id").id(), row.label("display_name").ifBlank { slug }, slug, row.label("purpose"))
        }
        return ChannelPage(result, query.isBlank() && rows.length() == PAGE_SIZE)
    }

    suspend fun join(channel: String, user: String) {
        val body = JSONObject().put("user_id", user.id()).put("channel_id", channel.id())
        val response = JSONObject(api.postOnce("/channels/$channel/members", body.toString()))
        if (response.optString("user_id") != user || response.optString("channel_id") != channel)
            throw IOException("Membership not confirmed")
    }

    suspend fun leave(channel: ChatChannel, user: String) {
        require(channel.canLeave)
        val result = JSONObject(api.deleteOnce("/channels/${channel.id}/members/${user.id()}"))
        if (result.optString("status") != "OK") throw IOException("Channel departure not confirmed")
    }

    private fun JSONArray.people() = objects().mapNotNull { row ->
        if (row.optLong("delete_at") != 0L) return@mapNotNull null
        val username = row.label("username")
        if (username.isBlank() || username.any(Char::isBidiControl)) return@mapNotNull null
        val name = listOf(row.label("first_name"), row.label("last_name")).filter(String::isNotBlank)
            .joinToString(" ").withoutBidiControls().trim()
        ChannelPerson(row.getString("id").id(), name.ifBlank { "@$username" }, username)
    }

    suspend fun members(channel: String, page: Int): ChannelPage<ChannelPerson> {
        require(page >= 0)
        val rows = JSONArray(api.get("/users?in_channel=${channel.id()}&page=$page&per_page=$PAGE_SIZE"))
        return ChannelPage(rows.people(), rows.length() == PAGE_SIZE)
    }

    suspend fun findPeople(channel: ChatChannel, term: String, invite: Boolean): ChannelPage<ChannelPerson> {
        val query = term.trim().removePrefix("@").trim()
        require(query.isNotEmpty())
        val body = JSONObject().put("term", query).put("limit", PAGE_SIZE)
        if (invite) {
            require(channel.hasDescription)
            body.put("team_id", channel.teamId.id()).put("not_in_channel_id", channel.id.id())
        } else body.put("in_channel_id", channel.id.id())
        return ChannelPage(JSONArray(api.post("/users/search", body.toString())).people())
    }

    suspend fun changeMember(channel: ChatChannel, self: String, person: String, add: Boolean) {
        require(channel.hasDescription && threadIdPattern.matches(channel.id) && threadIdPattern.matches(channel.teamId))
        require(person.id() != self.id())
        if (add) join(channel.id, person) else {
            require(channel.canLeave)
            val result = JSONObject(api.deleteOnce("/channels/${channel.id}/members/$person"))
            if (result.optString("status") != "OK") throw IOException("Member removal not confirmed")
        }
    }

    suspend fun pins(channel: String): ChannelPage<ChatPost> {
        val data = JSONObject(api.get("/channels/${channel.id()}/pinned"))
        val posts = data.optJSONObject("posts") ?: JSONObject()
        val order = data.optJSONArray("order")?.ids() ?: posts.keys().asSequence().toList()
        return ChannelPage(order.mapNotNull { id ->
            val row = posts.optJSONObject(id) ?: return@mapNotNull null
            if (row.label("id") != id || row.label("channel_id") != channel || row.optLong("delete_at") != 0L) null
            else row.toPost(id.id(), channel)
        })
    }

    suspend fun files(channel: String, team: String?, page: Int): ChannelPage<Attachment> {
        val result = gallery(channel, team, page)
        return ChannelPage(result.rows.map { it.attachment }, result.more)
    }

    suspend fun gallery(channel: String, team: String?, page: Int): ChannelPage<ChannelFile> {
        require(page >= 0)
        val body = JSONObject().put("terms", "channel:${channel.id()}").put("is_or_search", false)
            .put("page", page).put("per_page", PAGE_SIZE)
        val path = if (team == null) "/files/search" else "/teams/${team.id()}/files/search"
        val data = JSONObject(api.post(path, body.toString()))
        val files = data.optJSONObject("file_infos") ?: JSONObject()
        val order = data.optJSONArray("order")?.ids() ?: files.keys().asSequence().toList()
        val results = order.mapNotNull { id ->
            val row = files.optJSONObject(id) ?: return@mapNotNull null
            if (row.label("id") != id || row.label("channel_id") != channel || row.optLong("delete_at") != 0L) null
            else row.channelFile(row.label("post_id").takeIf(threadIdPattern::matches))
        }
        // Some Mattermost search backends use their own page size, independent of per_page.
        return ChannelPage(results, order.size >= PAGE_SIZE)
    }

    // Servers may disable file search. In that case walk uncollapsed posts, including replies.
    suspend fun galleryHistory(channel: String, before: String?): ChannelPage<ChannelPostFiles> {
        val older = before?.let { "&before=${it.id()}" }.orEmpty()
        val data = JSONObject(api.get("/channels/${channel.id()}/posts?per_page=$PAGE_SIZE&collapsedThreads=false$older"))
        val posts = data.getJSONObject("posts")
        val order = data.getJSONArray("order").ids()
        val rows = order.map { id ->
            val post = posts.getJSONObject(id)
            require(post.label("id") == id && post.label("channel_id") == channel)
            val files = post.visibleFileIds()?.let { ids ->
                val allowed = (0 until ids.length()).mapTo(hashSetOf()) { ids.optString(it) }
                post.optJSONObject("metadata")?.optJSONArray("files")?.objects().orEmpty().mapNotNull { row ->
                    if (row.optString("id") !in allowed || row.optLong("delete_at") != 0L ||
                        row.label("channel_id").let { it.isNotEmpty() && it != channel } ||
                        row.label("post_id").let { it.isNotEmpty() && it != id }) null
                    else row.channelFile(id)
                }
            }.orEmpty()
            ChannelPostFiles(id, files)
        }
        return ChannelPage(rows, order.size >= PAGE_SIZE || data.label("prev_post_id").isNotEmpty())
    }
}

internal data class ChannelPostFiles(val id: String, val files: List<ChannelFile>)

private fun JSONObject.channelFile(post: String?): ChannelFile? {
    val attachment = toAttachment() ?: return null
    val type = label("mime_type").substringBefore(';').lowercase()
    val image = when (type) {
        "", "application/octet-stream" -> attachment.name.substringAfterLast('.', "").lowercase() in
            setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "heic", "heif", "avif")
        else -> type.startsWith("image/") && type != "image/svg+xml"
    }
    return ChannelFile(attachment, image, post)
}
