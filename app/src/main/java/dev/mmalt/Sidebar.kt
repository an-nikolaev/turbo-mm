package dev.mmalt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class ChatBadge(
    val unread: Long = 0,
    val mentions: Long = 0,
    val lastViewedAt: Long = 0,
    val muted: Boolean = false,
    val includesReplies: Boolean = false,
) {
    fun afterViewing(submitted: ChatBadge) = copy(
        unread = (unread - submitted.unread).coerceAtLeast(0),
        mentions = (mentions - submitted.mentions).coerceAtLeast(0),
    )
}

internal data class SidebarFolder(
    val id: String,
    val teamId: String,
    val type: String,
    val title: String,
    val sorting: String,
    val collapsed: Boolean,
    val channels: List<String>,
)

internal data class SidebarState(
    val folders: List<SidebarFolder> = emptyList(),
    val badges: Map<String, ChatBadge> = emptyMap(),
    val folds: Map<String, Boolean> = emptyMap(),
    val membership: Map<String, MembershipLimit> = emptyMap(),
)

// Mattermost counts incoming direct and group posts as mentions even without an explicit @.
// Filter only for presentation, after local reading progress and including cached memberships.
internal fun ChatChannel.listBadge(badges: Map<String, ChatBadge>): ChatBadge? {
    val badge = badges[id] ?: return null
    if ((kind == ChannelKind.Direct || kind == ChannelKind.Group) && badge.mentions > 0) {
        return if (badge.unread > 0) badge.copy(mentions = 0) else null
    }
    return badge.takeIf { it.hasUnread() }
}

internal fun List<ChatChannel>.totalBadge(badges: Map<String, ChatBadge>): ChatBadge {
    var unread = 0L
    var mentions = 0L
    for (channel in this) {
        val badge = channel.listBadge(badges) ?: continue
        if (badge.muted) continue
        unread += badge.unread
        mentions += badge.mentions
    }
    return ChatBadge(unread, mentions)
}

internal data class SidebarSection(
    val id: String,
    val title: String,
    val channels: List<ChatChannel>,
    val folded: Boolean,
    val parentId: String? = null,
    val workspace: Boolean = false,
    val recentDirects: Boolean = false,
    val mutedLast: Boolean = false,
) {
    fun preview(badges: Map<String, ChatBadge>, expanded: Boolean = !folded): List<ChatChannel> = when {
        workspace -> emptyList() // The workspace's own child sections render the rows.
        !expanded -> channels.filter { it.listBadge(badges)?.muted == false }
        recentDirects && channels.size > RECENT_DIRECT_COUNT -> channels.filterIndexed { index, channel ->
            index < RECENT_DIRECT_COUNT || channel.listBadge(badges) != null
        }
        mutedLast && channels.size > 1 && badges.isNotEmpty() -> channels.mutedChannelsLast(badges)
        else -> channels
    }
}

// Keep the cached folder in server order. Only the expanded preview follows live mute changes.
private fun List<ChatChannel>.mutedChannelsLast(badges: Map<String, ChatBadge>): List<ChatChannel> {
    fun ChatChannel.moveToEnd() = (kind == ChannelKind.Public || kind == ChannelKind.Private) && badges[id]?.muted == true
    val first = indexOfFirst { it.moveToEnd() }
    if (first < 0 || indexOfLast { !it.moveToEnd() } < first) return this
    val result = ArrayList<ChatChannel>(size)
    val muted = ArrayList<ChatChannel>()
    forEachIndexed { index, channel ->
        if (index >= first && channel.moveToEnd()) muted.add(channel) else result.add(channel)
    }
    result.addAll(muted)
    return result
}

private fun fallbackTitles(ui: UiStrings) = mapOf(
    ChannelKind.Public to ui.channels,
    ChannelKind.Private to ui.privateChannels,
    ChannelKind.Direct to ui.directs,
)

private const val TEAM_HEADER = "workspace:"
private const val RECENT_DIRECT_COUNT = 15

internal fun sidebarSections(
    directory: Directory,
    sidebar: SidebarState,
    query: String = "",
    ui: UiStrings = UiStrings.Russian,
): List<SidebarSection> {
    val remaining = directory.channels.associateByTo(linkedMapOf()) { it.id }
    val orderedTeams = directory.workspaces()
    val teams = orderedTeams.mapTo(hashSetOf()) { it.id }
    val primary = orderedTeams.firstOrNull()?.id.orEmpty()
    val folders = sidebar.folders.filter { it.teamId in teams }.map { folder ->
        when (folder.type) {
            "favorites" -> folder.copy(title = ui.favorites)
            "channels" -> folder.copy(title = ui.channels)
            "direct_messages" -> folder.copy(title = ui.directs)
            else -> folder
        }
    }.sortedBy { it.teamId != primary }

    // Membership is global for DMs. A favorite wins over a custom folder, which wins over defaults.
    val assigned = mutableMapOf<String, MutableList<ChatChannel>>()
    val ordered = folders.sortedBy {
        when (it.type) {
            "favorites" -> 0
            "channels", "direct_messages" -> 2
            else -> 1
        }
    }
    for (folder in ordered) {
        val rows = mutableListOf<ChatChannel>()
        for (id in folder.channels) {
            val channel = remaining[id] ?: continue
            if (channel.teamId.isNotEmpty() && channel.teamId != folder.teamId) continue
            rows += channel
            remaining.remove(id)
        }
        assigned[folder.id] = rows
    }
    // New channels may arrive before their category, and the server may omit inactive DMs.
    val defaults = folders.filter { it.type == "channels" }.associateBy { it.teamId }
    val direct = folders.firstOrNull { it.type == "direct_messages" }
    val fallback = mutableMapOf<Pair<String, ChannelKind>, MutableList<ChatChannel>>()
    for (channel in remaining.values) {
        val target = when (channel.kind) {
            ChannelKind.Direct, ChannelKind.Group -> direct
            else -> defaults[channel.teamId]
        }
        if (target != null) assigned.getValue(target.id).add(channel)
        else {
            val kind = if (channel.kind == ChannelKind.Group) ChannelKind.Direct else channel.kind
            fallback.getOrPut(channel.teamId.ifEmpty { primary } to kind) { mutableListOf() }.add(channel)
        }
    }
    for (folder in folders) {
        val rows = assigned.getValue(folder.id)
        when (folder.sorting) {
            "recent" -> rows.sortByDescending { it.updatedAt }
            "alpha" -> rows.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) {
                it.label(directory, ui)
            })
        }
    }

    val search = query.trim()
    val favorites = folders.filter { it.type == "favorites" }
    val directs = folders.filter { it.type == "direct_messages" }
    val byTeam = folders.filter { it.type != "favorites" && it.type != "direct_messages" }.groupBy { it.teamId }
    fun section(
        id: String, title: String, rows: List<ChatChannel>, collapsed: Boolean = false, messages: Boolean = false,
        mutedLast: Boolean = !messages,
    ): SidebarSection? {
        val matches = if (search.isEmpty() || title.contains(search, true)) rows else rows.filter {
            val name = it.label(directory, ui)
            name.contains(search, true) || it.slug.contains(search, true) ||
                it.generatedTitle == GeneratedTitle.Self && directory.username.isNotBlank() &&
                    "@${directory.username}".contains(search, true) ||
                it.teamName.contains(search, true) || it.teamSlug.contains(search, true)
        }
        if (matches.isEmpty()) return null
        return SidebarSection(id, title, matches, search.isEmpty() && (sidebar.folds[id] ?: collapsed),
            recentDirects = messages && search.isEmpty(), mutedLast = mutedLast && search.isEmpty())
    }
    fun combined(group: List<SidebarFolder>): SidebarSection? {
        val first = group.firstOrNull() ?: return null
        val rows = group.flatMap { assigned.getValue(it.id) }
        val messages = first.type == "direct_messages"
        val orderedRows = if (messages || group.size > 1 && first.sorting == "recent") {
            rows.sortedByDescending { it.updatedAt }
        } else rows
        return section(first.id, first.title, orderedRows, first.collapsed, messages, mutedLast = false)
    }
    fun teamSections(teamId: String): List<SidebarSection> = buildList {
        for (folder in byTeam[teamId].orEmpty()) {
            section(folder.id, folder.title, assigned.getValue(folder.id), folder.collapsed)?.let(::add)
        }
        for ((kind, title) in fallbackTitles(ui)) {
            val rows = fallback[teamId to kind] ?: continue
            val id = if (teamId == primary) kind.name else "$teamId:${kind.name}"
            section(id, title, rows.sortedByDescending { it.updatedAt }, messages = kind == ChannelKind.Direct)?.let(::add)
        }
    }
    return buildList {
        combined(favorites)?.let(::add)
        addAll(teamSections(primary))
        combined(directs)?.let(::add)
        for (team in orderedTeams.drop(1)) {
            val children = teamSections(team.id)
            if (children.isEmpty()) continue
            val id = TEAM_HEADER + team.id
            val folded = search.isEmpty() && (sidebar.folds[id] ?: true)
            add(SidebarSection(id, team.name, children.flatMap { it.channels }, folded, workspace = true))
            if (!folded) children.forEach { add(it.copy(parentId = id)) }
        }
    }
}

private val teamIdPattern = Regex("[a-zA-Z0-9]{26}")

internal fun sidebarFolders(team: String, user: String, data: String): List<SidebarFolder> {
    val response = JSONObject(data)
    val categories = response.getJSONArray("categories")
    val order = response.optJSONArray("order")
    val ids = if (order == null) emptyList() else List(order.length()) { order.getString(it) }
    val ranks = ids.withIndex().associate { it.value to it.index }
    return List(categories.length()) { categories.getJSONObject(it) }
        .sortedWith(compareBy({ ranks[it.getString("id")] ?: Int.MAX_VALUE }, { it.optLong("sort_order") }))
        .mapNotNull { row ->
            if (row.optString("team_id", team) != team || row.optString("user_id", user) != user) {
                return@mapNotNull null
            }
            val type = row.getString("type")
            val title = when (type) {
                "favorites" -> UiStrings.Russian.favorites
                "channels" -> UiStrings.Russian.channels
                "direct_messages" -> UiStrings.Russian.directs
                else -> (row.opt("display_name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
            }
            val channels = row.optJSONArray("channel_ids")
            val sorting = row.optString("sorting").ifEmpty { if (type == "direct_messages") "recent" else "" }
            SidebarFolder(
                "$team:${row.getString("id")}", team, type, title, sorting, row.optBoolean("collapsed"),
                if (channels == null) emptyList() else List(channels.length()) { channels.getString(it) },
            )
        }.distinctBy { it.id }
}

// The timeline is collapsed. Count the same set of posts for both badges.
private fun ChatChannel.useRoots(hasRootCount: Boolean) =
    hasRootCount && (totalRootCount > 0 || totalCount == 0L)

internal fun sidebarBadges(team: String, directory: Directory, data: String): Map<String, ChatBadge> =
    sidebarBadges(team, directory, JSONArray(data))

private fun sidebarBadges(team: String, directory: Directory, members: JSONArray): Map<String, ChatBadge> {
    val channels = directory.channels.associateBy { it.id }
    return buildMap {
        for (i in 0 until members.length()) {
            val member = members.getJSONObject(i)
            if (member.optString("user_id", directory.selfId) != directory.selfId) continue
            val channel = channels[member.getString("channel_id")] ?: continue
            if (channel.teamId.isNotEmpty() && channel.teamId != team) continue
            val roots = channel.useRoots(!member.isNull("msg_count_root"))
            val total = if (roots) channel.totalRootCount else channel.totalCount
            val read = member.optLong(if (roots) "msg_count_root" else "msg_count", total)
            val mentions = if (roots) member.optLong("mention_count_root", member.optLong("mention_count"))
                else member.optLong("mention_count")
            val count = (total - read.coerceAtLeast(0)).coerceAtLeast(0)
            val viewed = member.optLong("last_viewed_at").coerceAtLeast(0)
            val muted = member.optJSONObject("notify_props")?.optString("mark_unread") == "mention"
            if (count > 0 || mentions > 0 || viewed > 0 || muted) {
                val allPosts = !roots && channel.totalCount > channel.totalRootCount && channel.kind != ChannelKind.Direct
                put(channel.id, ChatBadge(count, mentions.coerceAtLeast(0), viewed, muted, allPosts))
            }
        }
    }
}

internal data class ChannelActivity(val channel: ChatChannel, val badge: ChatBadge?, val before: ChatBadge?)

/** All mutable state is confined to the session's main scope. Network and storage are independent. */
internal class SidebarReader(
    private val scope: CoroutineScope,
    private val http: ChatHttp,
    private val cache: FeatureCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val canCheck: (suspend () -> Boolean)? = null,
) {
    private val changes = MutableStateFlow(SidebarState())
    val state = changes.asStateFlow()
    private val requests = Semaphore(3)
    private val writes = Mutex()
    private var account = ""
    private var startup: Job? = null
    private var refreshJob: Job? = null
    private var pending: Directory? = null
    private var needFolders = false
    private val viewedDuringFetch = mutableSetOf<String>()
    private val unreadDuringFetch = mutableSetOf<String>()
    private val mutedDuringFetch = mutableSetOf<String>()
    private val foldersDuringFetch = mutableSetOf<String>()
    private var checking: Job? = null
    private var checkedAt = 0L
    private val verified = mutableMapOf<String, Pair<Long, ChatBadge>>()
    private val signalled = linkedSetOf<String>()
    private val live = LiveMembership()
    var streamRevision = 0L
        private set

    fun resetStream() {
        streamRevision++
        live.clear()
        signalled.clear()
    }

    fun baseline(directory: Directory, revision: Long) {
        if (revision == streamRevision && directory.selfId == account) live.baseline(directory)
    }

    // For a small burst in known channels, fetch just the two halves of each badge.
    // A missing membership, incomplete response or unknown channel needs the full snapshot.
    suspend fun activity(directory: Directory, ids: List<String>): List<ChannelActivity>? {
        val user = directory.selfId
        if (user != account || !teamIdPattern.matches(user) || ids.size !in 1..2) return null
        val channels = ids.map { id ->
            if (!teamIdPattern.matches(id)) return null
            directory.channels.firstOrNull { it.id == id } ?: return null
        }
        startup?.join()
        refreshJob?.join()
        val before = changes.value.badges
        return withContext(io) {
            channels.map { channel ->
                async {
                    val id = channel.id
                    val updated = request("/channels/$id") { body ->
                        val row = JSONObject(body)
                        require(row.getString("id") == id && row.optLong("delete_at") == 0L)
                        require(row.optString("team_id") == channel.teamId)
                        val all = row.getLong("total_msg_count")
                        val roots = if (channel.totalRootCount > 0) row.getLong("total_msg_count_root")
                            else row.optLong("total_msg_count_root")
                        val last = row.getLong("last_post_at")
                        require(all >= 0 && roots >= 0 && last >= 0)
                        channel.copy(updatedAt = last.takeIf { it > 0 } ?: row.getLong("create_at"),
                            totalCount = all, totalRootCount = roots)
                    } ?: return@async null
                    request("/channels/$id/members/$user") { body ->
                        val member = JSONObject(body)
                        require(member.getString("user_id") == user && member.getString("channel_id") == id)
                        require(member.optJSONObject("notify_props") != null && member.getLong("last_viewed_at") >= 0)
                        require(member.getLong("msg_count") >= 0 && member.getLong("mention_count") >= 0)
                        if (updated.totalRootCount > 0 || member.has("msg_count_root") || member.has("mention_count_root")) {
                            require(member.getLong("msg_count_root") >= 0 && member.getLong("mention_count_root") >= 0)
                        }
                        val badge = sidebarBadges(channel.teamId, Directory(listOf(updated), user), JSONArray().put(member))[id]
                        ChannelActivity(updated, badge, before[id])
                    }
                }
            }.awaitAll().filterNotNull().takeIf { it.size == channels.size }
        }
    }

    fun applyActivity(directory: Directory, rows: List<ChannelActivity>, revision: Long): Boolean {
        val old = changes.value
        if (revision != streamRevision || account != directory.selfId || refreshJob?.isActive == true ||
            rows.any { old.badges[it.channel.id] != it.before }) return false
        val badges = old.badges.toMutableMap()
        for ((channel, badge) in rows) {
            if (badge == null) badges.remove(channel.id) else badges[channel.id] = badge
        }
        val limits = rows.fold(old.membership) { result, (channel, badge) ->
            val proof = result[channel.id]
            if (proof != null && (badge == null || !proof.applies(channel, badge))) result - channel.id else result
        } + live.limits(directory, badges)
        if (badges != old.badges || limits != old.membership) publish(old.copy(badges = badges, membership = limits))
        checkMembership(directory)
        return true
    }

    fun restore(directory: Directory) {
        if (directory.selfId.isBlank() || directory.selfId == account) return
        pause()
        startup?.cancel()
        account = directory.selfId
        verified.clear()
        signalled.clear()
        checkedAt = 0
        changes.value = SidebarState()
        startup = scope.launch {
            val stored = withContext(io) {
                val snapshot = cached { readSnapshot(cache.read("sidebar:${directory.selfId}:data"), directory) }
                val folded = cached {
                    val json = JSONObject(cache.read("sidebar:${directory.selfId}:folds") ?: "{}")
                    json.keys().asSequence().associateWith { json.getBoolean(it) }
                }
                (snapshot ?: SidebarState()).copy(folds = folded.orEmpty())
            }
            changes.value = stored.copy(
                folds = stored.folds + changes.value.folds,
                badges = stored.badges + changes.value.badges.mapValues { (id, badge) ->
                    if (stored.badges[id]?.muted == true) badge.copy(muted = true) else badge
                },
            )
        }
    }

    fun toggle(sectionId: String) {
        val old = changes.value
        val folded = old.folds[sectionId] ?: old.folders.find { it.id == sectionId }?.collapsed
            ?: sectionId.startsWith(TEAM_HEADER)
        changes.value = old.copy(folds = old.folds + (sectionId to !folded))
        val user = account
        scope.launch {
            startup?.join()
            writes.withLock {
                if (user != account || user.isBlank()) return@withLock
                val folds = changes.value.folds
                withContext(io) { cached { cache.write("sidebar:$user:folds", JSONObject(folds).toString()) } }
            }
        }
    }

    // A successful edit can race both initial Room restoration and older server reads.
    suspend fun confirmedMute(user: String, id: String, muted: Boolean) {
        startup?.join()
        if (user != account || user.isBlank()) return
        if (refreshJob?.isActive == true) mutedDuringFetch += id
        val old = changes.value
        val badge = (old.badges[id] ?: ChatBadge()).copy(muted = muted)
        if (badge != old.badges[id]) publish(old.copy(badges = old.badges + (id to badge)))
    }

    suspend fun confirmedFolders(user: String, team: String, folders: List<SidebarFolder>) {
        startup?.join()
        if (user != account || user.isBlank() || folders.any { it.teamId != team }) return
        if (refreshJob?.isActive == true) foldersDuringFetch += team
        val old = changes.value
        val rows = old.folders.filterNot { it.teamId == team } + folders
        if (old.folders != rows) publish(old.copy(folders = rows))
    }

    /** Called after the server confirms a view. A later explicit "mark unread" can move this back. */
    fun markRead(channelId: String, through: Long, expected: ChatBadge? = null) {
        val old = changes.value
        val current = old.badges[channelId] ?: ChatBadge()
        if (account.isBlank() || through <= 0 || current.lastViewedAt > through) return
        if (expected != null && current.lastViewedAt != expected.lastViewedAt) return
        unreadDuringFetch.remove(channelId)
        if (refreshJob?.isActive == true) viewedDuringFetch += channelId
        val read = current.afterViewing(expected ?: current).copy(lastViewedAt = through)
        if (old.badges[channelId] != read) publish(old.copy(badges = old.badges + (channelId to read)))
    }

    fun markUnread(channel: ChatChannel, event: UnreadEvent) {
        if (account.isBlank() || event.userId != null && event.userId != account || event.lastViewedAt <= 0) return
        val roots = channel.useRoots(event.msgCountRoot != null || event.mentionCountRoot != null)
        val total = if (roots) channel.totalRootCount else channel.totalCount
        val read = (if (roots) event.msgCountRoot else event.msgCount) ?: return
        val mentions = (if (roots) event.mentionCountRoot else event.mentionCount) ?: return
        if (read < 0 || mentions < 0) return
        val old = changes.value
        val current = old.badges[channel.id]
        val badge = ChatBadge((total - read).coerceAtLeast(0), mentions, event.lastViewedAt, current?.muted == true,
            includesReplies = !roots && channel.totalCount > channel.totalRootCount && channel.kind != ChannelKind.Direct)
        if (refreshJob?.isActive == true) unreadDuringFetch += channel.id
        if (current != badge) publish(old.copy(badges = old.badges + (channel.id to badge), membership = old.membership - channel.id))
    }

    fun pause() {
        resetStream()
        checking?.cancel()
        refreshJob?.cancel()
        pending = null
        needFolders = false
        viewedDuringFetch.clear()
        unreadDuringFetch.clear()
        mutedDuringFetch.clear()
        foldersDuringFetch.clear()
    }

    fun refresh(directory: Directory, includeFolders: Boolean = true) {
        if (directory.selfId.isBlank()) return
        restore(directory)
        pending = directory
        needFolders = needFolders || includeFolders
        // Coalesce websocket bursts without starving a slow request with repeated cancellation.
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            startup?.join()
            while (true) {
                val next = pending ?: break
                val categories = needFolders
                pending = null
                needFolders = false
                try {
                    update(next, categories)
                } catch (e: ChatHttpException) {
                    if (e.status == 401) expired()
                    break
                }
            }
        }
    }

    private suspend fun update(directory: Directory, includeFolders: Boolean) = coroutineScope<Unit> {
        viewedDuringFetch.clear()
        unreadDuringFetch.clear()
        mutedDuringFetch.clear()
        foldersDuringFetch.clear()
        val previous = changes.value
        val teams = withContext(io) {
            directory.channels.map { it.teamId }.distinct().filter(teamIdPattern::matches).sorted()
        }
        // Large membership responses must not postpone a folder update, or vice versa.
        launch {
            val folders = withContext(io) {
                val old = previous.folders.groupBy { it.teamId }
                teams.map { team ->
                    async {
                        val fresh = if (includeFolders || team !in old) {
                            request("/users/me/teams/$team/channels/categories") {
                                sidebarFolders(team, directory.selfId, it)
                            }
                        } else null
                        fresh ?: old[team].orEmpty()
                    }
                }.awaitAll().flatten()
            }
            val current = changes.value
            val merged = if (foldersDuringFetch.isEmpty()) folders else {
                folders.filterNot { it.teamId in foldersDuringFetch } +
                    current.folders.filter { it.teamId in foldersDuringFetch && it.teamId in teams }
            }
            if (current.folders != merged) publish(current.copy(folders = merged))
        }
        val badges = withContext(io) {
            val known = directory.channels.associateBy { it.id }
            val responses = teams.map { team ->
                async {
                    request("/users/me/teams/$team/channels/members") { sidebarBadges(team, directory, it) }
                }
            }.awaitAll()
            val failed = teams.filterIndexed { index, _ -> responses[index] == null }.toSet()
            val retained = previous.badges.filterKeys { id ->
                val team = known[id]?.teamId
                team != null && (team in failed || team == "" && failed.size == teams.size)
            }
            retained.toMutableMap().apply { responses.filterNotNull().forEach { putAll(it) } }
        }
        // A response started before the read receipt may still include unread counts for that channel.
        for (id in viewedDuringFetch) {
            val read = changes.value.badges[id] ?: continue
            val fresh = badges[id]
            if ((fresh?.lastViewedAt ?: 0) <= read.lastViewedAt) {
                badges[id] = read.copy(muted = fresh?.muted ?: read.muted)
            }
        }
        // A rewind is newer than an in-flight REST response even though its lastViewedAt is older.
        for (id in unreadDuringFetch) changes.value.badges[id]?.let { badges[id] = it }
        for (id in mutedDuringFetch) changes.value.badges[id]?.let {
            badges[id] = (badges[id] ?: it).copy(muted = it.muted)
        }
        val old = changes.value
        val retained = if (old.membership.isEmpty()) emptyMap() else {
            val channels = directory.channels.associateBy { it.id }
            old.membership.filter { (id, proof) ->
                val row = channels[id] ?: return@filter false
                proof.applies(row, badges[id] ?: return@filter false)
            }
        }
        val limits = retained + live.limits(directory, badges)
        if (old.badges != badges || old.membership != limits) publish(old.copy(badges = badges, membership = limits))
        checkMembership(directory)
    }

    fun posted(event: LiveEvent.Change) {
        val id = event.channelId ?: return
        live.record(event)
        if (event.membership) signalled.add(id)
        verified.remove(id)
    }

    // Reuse history already loaded by the user. Only a complete interval can
    // tighten a badge. A partial, stale or detached page proves nothing.
    fun observe(channel: ChatChannel, timeline: Timeline) {
        val old = changes.value
        val badge = old.badges[channel.id] ?: return
        val cap = timeline.membershipLimit(channel, badge) ?: return
        if (old.membership[channel.id] != cap)
            publish(old.copy(membership = old.membership + (channel.id to cap)))
    }

    private fun checkMembership(directory: Directory) {
        val allowed = canCheck ?: return
        if (checking?.isActive == true) return
        verified.keys.retainAll(changes.value.badges.keys)
        val now = System.currentTimeMillis()
        // Prioritize a membership signal. Otherwise sample at most two recently
        // active channels a minute. A directory can contain hundreds of chats.
        val checkOther = now - checkedAt !in 0L..59_999L
        if (!checkOther && signalled.isEmpty()) return
        val candidates = directory.channels.filter { channel ->
            val id = channel.id
            val badge = changes.value.badges[id] ?: return@filter false
            (id in signalled || checkOther) && channel.kind != ChannelKind.Direct &&
                badge.unread in 1L..48L && !badge.includesReplies && threadIdPattern.matches(id) &&
                channel.updatedAt > badge.lastViewedAt && id !in changes.value.membership &&
                verified[id] != (channel.updatedAt to badge)
        }.sortedByDescending { it.id in signalled }.take(2)
        signalled.retainAll(changes.value.badges.filterValues { it.hasUnread() }.keys)
        if (candidates.isEmpty()) return
        checking = scope.launch {
            delay(900)
            for (channel in candidates) {
                val id = channel.id
                val badge = changes.value.badges[id] ?: continue
                if (badge.unread !in 1L..48L || badge.includesReplies || id in changes.value.membership) continue
                try {
                    if (!allowed()) break
                    checkedAt = System.currentTimeMillis()
                    val page = withContext(io) { http.badgeWindow(id, badge.unread) }
                    if (account != directory.selfId || changes.value.badges[id] != badge) continue
                    verified[id] = channel.updatedAt to badge
                    signalled.remove(id)
                    observe(channel, page)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error is ChatHttpException && error.status == 401) expired()
                    break
                }
            }
        }
    }

    private fun publish(updated: SidebarState) {
        changes.value = updated
        val user = account
        // A lifecycle pause cancels network requests, not a pending write of already-displayed data.
        scope.launch {
            startup?.join()
            writes.withLock {
                if (user != account) return@withLock
                val latest = changes.value
                withContext(io) { cached { cache.write("sidebar:$user:data", snapshot(latest)) } }
            }
        }
    }

    private suspend fun <T> request(path: String, parse: (String) -> T): T? = requests.withPermit {
        try {
            parse(http.request(path, null))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ChatHttpException && e.status == 401) throw e
            null // Optional endpoints can fail independently. Retain the last successful value.
        }
    }
}

private inline fun <T> cached(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null // Storage errors must not block navigation or online data.
}

// Only persist the presentation fields, never raw membership or notification settings.
private fun snapshot(state: SidebarState): String {
    val folders = JSONArray()
    state.folders.forEach {
        folders.put(JSONObject().put("id", it.id).put("team", it.teamId).put("type", it.type)
            .put("title", it.title).put("sort", it.sorting).put("collapsed", it.collapsed)
            .put("channels", JSONArray(it.channels)))
    }
    val badges = JSONObject()
    state.badges.forEach { (id, counts) ->
        badges.put(id, JSONArray().put(counts.unread).put(counts.mentions).put(counts.lastViewedAt)
            .put(counts.muted).put(counts.includesReplies))
    }
    val limits = JSONObject()
    state.membership.forEach { (id, proof) -> limits.put(id, proof.encode()) }
    return JSONObject().put("folders", folders).put("badges", badges).put("membership", limits).toString()
}

private fun readSnapshot(data: String?, directory: Directory): SidebarState {
    if (data == null) return SidebarState()
    val json = JSONObject(data)
    val teams = directory.channels.mapTo(hashSetOf()) { it.teamId }
    val known = directory.channels.mapTo(hashSetOf()) { it.id }
    val rows = json.getJSONArray("folders")
    val folders = List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        val ids = row.getJSONArray("channels")
        SidebarFolder(
            row.getString("id"), row.getString("team"), row.getString("type"), row.getString("title"),
            row.getString("sort"), row.getBoolean("collapsed"), List(ids.length()) { ids.getString(it) },
        )
    }.filter { it.teamId in teams }
    val badges = json.getJSONObject("badges")
    val limits = json.optJSONObject("membership")
    val membership = buildMap {
        if (limits != null) for (id in limits.keys()) {
            if (id in known) MembershipLimit.decode(limits.optJSONArray(id) ?: continue)?.let { put(id, it) }
        }
    }
    return SidebarState(folders, badges.keys().asSequence().filter { it in known }.associateWith {
        val pair = badges.getJSONArray(it)
        ChatBadge(pair.getLong(0), pair.getLong(1), pair.optLong(2), pair.optBoolean(3), pair.optBoolean(4))
    }, membership = membership)
}
