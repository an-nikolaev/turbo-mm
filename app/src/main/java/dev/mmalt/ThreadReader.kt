package dev.mmalt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class ThreadState(
    val visible: Boolean = false,
    val channelId: String? = null,
    val rootId: String? = null,
    val root: ChatPost? = null,
    val replies: List<ChatPost> = emptyList(),
    val entries: List<ThreadEntry> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val fetchedAt: Long = 0,
    val refreshing: Boolean = false,
    val issue: SyncIssue? = null,
    val hasMore: Boolean = false,
    val firstUnreadId: String? = null,
    val readThrough: Long? = null,
    val readFailed: Boolean = false,
    val focusReply: String? = null,
)

internal class ThreadReader(
    private val scope: CoroutineScope,
    http: ChatHttp,
    private val cache: FeatureCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val receipts: ReadReceipts? = null,
    private val following: MattermostFollowing? = null,
    private val onTotalsChanged: () -> Unit = {},
) {
    private val api = ThreadApi(http)
    private val profiles = ChatApi(http)
    private val changes = MutableStateFlow(ThreadState())
    val state = changes.asStateFlow()
    private var view: ThreadState
        get() = changes.value
        set(value) { changes.value = value }

    private var request: Job? = null
    private var history: Job? = null
    private var receipt: Job? = null
    private var fullRead: FullThreadRead? = null
    private var recheckMentionOnLastPage = false
    private var readQueued = false
    private var team: String? = null
    private var sentThrough = 0L
    private var manuallyUnread = false
    private val seen = mutableSetOf<String>()
    private var viewport = IntRange.EMPTY
    private var refreshQueued = false
    private var directory = Directory()
    private var allowed = emptySet<String>()
    private var teams = emptySet<String>()
    private var listTeam: String? = null
    private var workspace: String? = null
    private val pages = mutableMapOf<String, ThreadPage>()
    private val rejectedDetails = mutableSetOf<String>()
    private val pageWrites = Mutex()
    private val marking = mutableMapOf<String, Job>()
    private val followChanges = MutableStateFlow<Map<String, ThreadFollow>>(emptyMap())
    val follows = followChanges.asStateFlow()

    // Activity must never open the thread list, change its cursor or replace a multi-page snapshot.
    suspend fun activityPage(teamId: String?, cached: Boolean): ThreadPage? {
        val team = teamId ?: teams.firstOrNull() ?: return null
        if (team !in teams) return null
        val visible = allowed
        return withContext(io) {
            if (cached) cache.read("thread:list:$team")?.let { parseCachedThread(it, visible, null) }
            else api.followed(team, visible, null, 40)
        }
    }

    private fun teamFor(channel: ChatChannel, fromTeam: String?): String? =
        channel.teamId.takeIf { it in teams } ?: fromTeam?.takeIf { it in teams }
            ?: workspace?.takeIf { it in teams } ?: teams.firstOrNull()

    private fun followTeam(post: ChatPost): String? {
        val channel = directory.channels.firstOrNull { it.id == post.channelId } ?: return null
        val origin = team.takeIf { view.channelId == post.channelId }
            ?: view.entries.firstOrNull { it.post.id == post.id && it.post.channelId == post.channelId }?.teamId
        return teamFor(channel, origin)
    }

    fun canFollow(post: ChatPost) = following != null && !post.deleted && !post.system &&
        threadIdPattern.matches(post.id) && (!post.reply || threadIdPattern.matches(post.rootId)) && followTeam(post) != null

    fun setFollowing(post: ChatPost, enabled: Boolean) {
        val writer = following ?: return
        val origin = followTeam(post) ?: return
        val root = post.rootId.ifBlank { post.id }
        if (!canFollow(post) || follows.value[root]?.pending == true) return
        val submission = ThreadFollow(!enabled, pending = true)
        followChanges.value = follows.value + (root to submission)
        scope.launch {
            try {
                withContext(io) { writer.change(origin, root, enabled) }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is ChatHttpException && error.status == 401) expired()
                if (follows.value[root] === submission) {
                    followChanges.value = follows.value + (root to ThreadFollow(!enabled, failed = true))
                }
                return@launch
            }
            // A socket event may have already acknowledged or superseded this write.
            if (follows.value[root] === submission) followEvent(root, enabled)
        }
    }

    fun followEvent(root: String, enabled: Boolean) {
        if (!threadIdPattern.matches(root)) return
        val active = view.rootId == root
        if (active && !enabled) {
            receipt?.cancel()
            seen.clear()
            sentThrough = 0L
            view = view.copy(firstUnreadId = null, readThrough = null, readFailed = false)
        }
        recordFollow(root, enabled)
        onTotalsChanged()
        if (!enabled) {
            if (view.visible && view.rootId == null) {
                for ((key, page) in pages.toMap()) {
                    if (page.rows.any { it.post.id == root }) {
                        pages[key] = page.copy(rows = page.rows.filterNot { it.post.id == root })
                    }
                }
                rebuildList()
            }
            scope.launch { updateFollowed(root, null, null) }
        }
        if (active || view.visible && view.rootId == null) refresh()
    }

    private fun recordFollow(root: String, enabled: Boolean) {
        val status = ThreadFollow(enabled)
        followChanges.value = follows.value + (root to status)
        view.root?.takeIf { it.id == root }?.let { view = view.copy(root = it.copy(following = enabled)) }
        if (cache is RoomChatCache) scope.launch {
            bestEffort { withContext(io) { cache.saveFollowing(root, enabled) } }
        }
    }

    fun reconcileFollow(post: ChatPost) {
        val status = follows.value[post.id] ?: return
        if (!status.pending && !status.failed && post.following == status.enabled) followChanges.value = follows.value - post.id
    }

    suspend fun checkFollowing(post: ChatPost) {
        val origin = followTeam(post) ?: return
        val root = post.rootId.ifBlank { post.id }
        if (canFollow(post) && root !in follows.value) membership(origin, post.channelId, root)
    }

    fun updateText(channelId: String, postId: String, text: String, rootId: String = "", removed: Boolean = false,
                   attachments: ChatPost? = null) {
        if (channelId !in allowed) return
        val root = rootId.ifEmpty { view.replies.firstOrNull { it.id == postId }?.rootId ?: postId }
        fun ChatPost.updated() = when {
            id != postId || this.channelId != channelId || deleted -> this
            removed -> ChatPost(id, channelId, userId, "", createdAt, deleted = true, rootId = this.rootId, reply = reply)
            else -> applyEdit(text, attachments)
        }
        fun ThreadPage.updated() = copy(rows = rows.map { it.copy(post = it.post.updated()) })
        view = view.copy(root = view.root?.updated(), replies = view.replies.map { it.updated() },
            entries = view.entries.map { it.copy(post = it.post.updated()) })
        val detail = "thread:$channelId:$root"
        val keys = buildList {
            add(detail)
            if (postId == root) for (id in teams) add("thread:list:$id")
        }
        for (key in keys) {
            val page = pages[key] ?: continue
            if (page.rows.any { it.post.id == postId && it.post.channelId == channelId }) pages[key] = page.updated()
        }
        // A channel edit can complete after the user closed the thread. Patch its independent
        // disk snapshots before a subsequent offline open can replace the edited channel seed.
        val visible = allowed
        scope.launch {
            pageWrites.withLock {
                for (key in keys) bestEffort {
                    withContext(io) {
                        val data = cache.read(key) ?: return@withContext
                        val page = if (key == detail) parseCachedThread(data, setOf(channelId), root)
                            else parseCachedThread(data, visible, null)
                        if (page.rows.any { it.post.id == postId && it.post.channelId == channelId }) {
                            cache.write(key, page.updated().serialize())
                        }
                    }
                }
            }
        }
        if (view.refreshing) refresh()
    }

    fun updateDirectory(directory: Directory) {
        val sameAccount = this.directory.selfId == directory.selfId
        if (!sameAccount) {
            followChanges.value = emptyMap()
            rejectedDetails.clear()
            workspace = null
        }
        this.directory = directory
        val ids = directory.channels.mapTo(mutableSetOf()) { it.id }
        // Preserve alphabetical order for teamless threads, including after a workspace rename.
        val updatedTeams = directory.workspaces().map { it.id }.filter(threadIdPattern::matches).toSet()
        val sameMembership = sameAccount && ids == allowed && teams == updatedTeams
        teams = updatedTeams
        if (sameMembership) return
        allowed = ids
        val previous = view
        close()
        if (!previous.visible || !sameAccount && previous.rootId != null) return
        if (previous.channelId != null && previous.rootId != null && previous.focusReply != null) {
            val match = previous.replies.firstOrNull { it.id == previous.focusReply }
            openFromTimeline(previous.channelId, previous.rootId,
                Timeline(listOfNotNull(match), previous.fetchedAt, names = previous.names), focusReply = previous.focusReply)
        } else if (previous.channelId != null && previous.rootId != null) open(previous.channelId, previous.rootId)
        else showList(directory, listTeam?.let { if (it in teams) it else teams.firstOrNull() })
    }

    fun syncListTeam(teamId: String?) {
        workspace = teamId
        if (view.visible && view.rootId == null && teamId != listTeam && teamId in teams) {
            showList(directory, teamId)
        }
    }

    fun showList(directory: Directory, teamId: String? = null) {
        close()
        updateDirectory(directory)
        listTeam = teamId?.takeIf { it in teams }
        view = ThreadState(visible = true)
        refresh()
    }

    fun open(channelId: String, rootId: String) {
        val preview = view.entries.firstOrNull { it.post.id == rootId && it.post.channelId == channelId }
        openFromTimeline(channelId, rootId, Timeline(listOfNotNull(preview?.post), view.fetchedAt, names = view.names),
            preview?.teamId)
    }

    fun openReply(channelId: String, rootId: String, replyId: String) {
        if (!threadIdPattern.matches(replyId) || replyId == rootId) return
        openFromTimeline(channelId, rootId, Timeline(), focusReply = replyId)
    }

    fun openFromTimeline(
        channelId: String, rootId: String, timeline: Timeline, fromTeam: String? = null, focusReply: String? = null,
    ) {
        close()
        if (channelId !in allowed || !threadIdPattern.matches(channelId) || !threadIdPattern.matches(rootId)) {
            view = ThreadState(true, channelId, rootId, issue = SyncIssue.NoAccess, focusReply = focusReply)
            return
        }
        val channel = directory.channels.first { it.id == channelId }
        team = teamFor(channel, fromTeam)
        val local = timeline.posts.filter { it.channelId == channelId && !it.deleted }
        view = ThreadState(
            visible = true, channelId = channelId, rootId = rootId,
            root = local.firstOrNull { it.id == rootId && !it.reply },
            replies = local.filter { it.rootId == rootId }.asReversed(), names = timeline.names,
            fetchedAt = timeline.fetchedAt, focusReply = focusReply,
        )
        refresh()
    }

    fun close() {
        fullRead = null
        recheckMentionOnLastPage = false
        readQueued = false
        request?.cancel()
        history?.cancel()
        receipt?.cancel()
        sentThrough = 0L
        manuallyUnread = false
        seen.clear()
        team = null
        viewport = IntRange.EMPTY
        pages.clear()
        view = ThreadState()
    }

    fun pause() {
        fullRead = null
        readQueued = false
        request?.cancel()
        history?.cancel()
        receipt?.cancel()
        viewport = IntRange.EMPTY
        seen.clear()
        view = view.copy(refreshing = false, readThrough = null)
    }

    suspend fun markUnread(post: ChatPost, api: MattermostUnread) {
        val origin = team ?: throw IOException("No thread team")
        require(view.rootId == post.rootId && view.channelId == post.channelId)
        manuallyUnread = true
        try {
            receipt?.join()
            marking[post.rootId]?.join()
            withContext(io) { api.thread(post, origin) }
            onTotalsChanged()
        } catch (error: Exception) {
            if (view.rootId == post.rootId) manuallyUnread = false
            throw error
        }
        if (view.rootId == post.rootId) {
            manuallyUnread = true
            sentThrough = 0L
            seen.clear()
            view = view.copy(firstUnreadId = post.id, readThrough = null)
        }
        if (view.visible) refresh()
    }

    fun markRead(row: ThreadEntry) {
        val sender = receipts ?: return
        val root = row.post.id
        val channel = row.post.channelId
        if (!view.visible || view.rootId != null || row.teamId !in teams || channel !in allowed ||
            view.entries.none { it == row } || row.activity <= 0 || root in marking) return
        val owner = directory.selfId
        view = view.copy(readFailed = false)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val current = withContext(io) { api.membership(row.teamId, channel, root) }
                if (owner != directory.selfId || channel !in allowed || follows.value[root]?.enabled == false) return@launch
                // A reply may have arrived while the menu was open. Do not clear it.
                if (current.activity != row.activity || current.post.replyCount != row.post.replyCount) {
                    if (view.visible && view.rootId == null) refresh()
                    return@launch
                }
                val through = current.completeReadTime()
                val confirmed = if (current.unread > 0 || current.mentions > 0 || through > (current.viewedAt ?: 0L)) {
                    confirmRead(sender, current, through)
                } else {
                    // A different client may already have cleared the badge while we were offline.
                    if (current.mentions != row.mentions || current.unread != row.unread) onTotalsChanged()
                    current
                }
                if (owner != directory.selfId || channel !in allowed || follows.value[root]?.enabled == false) return@launch
                if (view.visible && view.rootId == null && confirmed.stillUnreadAfter(current)) {
                    view = view.copy(readFailed = true)
                }
                updateFollowed(root, channel, confirmed)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) expired()
                else if (view.visible && view.rootId == null) view = view.copy(readFailed = true)
            } finally {
                marking.remove(root)
            }
        }
        marking[root] = job
        job.start()
    }

    private suspend fun confirmRead(sender: ReadReceipts, marker: ThreadEntry, through: Long): ThreadEntry {
        withContext(io) { sender.thread(marker.teamId, marker.post.id, through) }
        onTotalsChanged()
        // A successful timestamp write does not guarantee that the mention count is zero.
        return withContext(io) { api.membership(marker.teamId, marker.post.channelId, marker.post.id) }
    }

    private fun ThreadEntry.cursorForPage(replies: List<ChatPost>): Long? {
        val newest = pages.values.singleOrNull()?.rows?.getOrNull(1)
        val edit = newest?.takeIf { it.post.id == replies.lastOrNull()?.id }?.activity
        return readCursor(replies, !view.hasMore, edit)
    }

    fun read(rootId: String) {
        if (manuallyUnread) return
        val sender = receipts ?: return
        val channel = view.channelId ?: return
        val origin = team ?: return
        val newest = view.readThrough ?: return
        fun current() = !manuallyUnread && view.visible && view.rootId == rootId && view.readThrough == newest &&
            !view.refreshing && view.issue == null && channel in allowed && !viewport.isEmpty() &&
            view.focusReply == null && view.replies.lastOrNull()?.createdAt == newest
        if (!current()) return
        val replies = view.replies
        // visibleRows reports fully exposed replies in newest-first coordinates.
        for (index in viewport) replies.getOrNull(replies.lastIndex - index)?.let { seen += it.id }
        val full = fullRead
        fun candidate() = if (full != null) newest.takeIf { replies.all { it.id in seen } }
            else threadProgress(replies, sentThrough, seen)
        if (candidate() == null) return
        if (receipt?.isActive == true) {
            readQueued = true
            return
        }
        readQueued = false
        receipt = scope.launch {
            try {
                while (current() && candidate() != null) {
                    // PUT assigns the timestamp verbatim. A newer desktop read wins.
                    val latest = withContext(io) { api.membership(origin, channel, rootId) }
                    if (!current() || replies != view.replies || full !== fullRead) return@launch
                    val through = candidate() ?: return@launch
                    val valid = full?.matches(latest) ?: (latest.cursorForPage(replies)?.let { it < through } == true)
                    if (!valid) {
                        view = view.copy(readThrough = null)
                        updateFollowed(rootId, channel, latest)
                        if (latest.unread > 0 || latest.mentions > 0) refresh()
                        return@launch
                    }
                    if (through == newest && (full != null || latest.mentions > 0)) {
                        val end = full?.through ?: latest.completeReadTime(newest)
                        val confirmed = confirmRead(sender, latest, end)
                        if (full === fullRead && current()) {
                            val unresolved = confirmed.stillUnreadAfter(latest)
                            sentThrough = if (unresolved) 0L else end
                            view = view.copy(readThrough = null, readFailed = unresolved)
                        }
                        updateFollowed(rootId, channel, confirmed)
                        if (confirmed.activity > latest.activity || confirmed.post.replyCount > latest.post.replyCount) refresh()
                        return@launch
                    }
                    val receiptTime = if (through == newest) latest.activity else through
                    withContext(io) { sender.thread(origin, rootId, receiptTime) }
                    onTotalsChanged()
                    sentThrough = receiptTime
                    val remaining = replies.count { it.createdAt > through }
                    if (remaining == 0 && view.readThrough == newest) {
                        view = view.copy(readThrough = null, readFailed = false)
                    }
                    // The server counts mentions with rules beyond the text of the reply.
                    val fresh = if (remaining == 0) null else try {
                        withContext(io) { api.membership(origin, channel, rootId) }
                    } catch (e: IOException) {
                        if (e is ChatHttpException && e.status in listOf(401, 404)) throw e
                        null
                    }
                    val status = fresh?.takeIf { (it.viewedAt ?: 0L) >= through } ?: latest.copy(
                        viewedAt = receiptTime, unread = remaining, mentions = minOf(remaining, latest.mentions),
                    )
                    updateFollowed(rootId, channel, status)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                when {
                    e is ChatHttpException && e.status == 401 -> expired()
                    e is ChatHttpException && e.status == 404 -> {
                        view = view.copy(readThrough = null)
                        updateFollowed(rootId, channel, null)
                    }
                    else -> view = view.copy(readThrough = null, readFailed = true)
                }
            } finally {
                if (readQueued && currentCoroutineContext()[Job] === receipt) {
                    readQueued = false
                    receipt = null
                    if (currentCoroutineContext()[Job]?.isActive == true) read(rootId)
                }
            }
        }
    }

    private suspend fun membership(teamId: String, channel: String, root: String): ThreadEntry? {
        val initial = follows.value[root]
        val entry = try {
            withContext(io) { api.membership(teamId, channel, root) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChatHttpException && e.status == 401) expired()
            if (e !is ChatHttpException || e.status != 404) return null
            null
        }
        if (initial?.pending == true || follows.value[root] !== initial) return null
        if (following != null && initial != ThreadFollow(entry != null)) recordFollow(root, entry != null)
        if (entry == null) updateFollowed(root, channel, null)
        return entry
    }

    private suspend fun updateFollowed(root: String, channel: String?, status: ThreadEntry?) {
        val origin = directory.channels.firstOrNull { it.id == channel }?.teamId
        val keys = if (origin.isNullOrEmpty()) teams else setOf(origin)
        val visible = allowed
        fun ThreadPage.updatedRows() = rows.mapNotNull { entry ->
            if (entry.post.id != root || (channel != null && entry.post.channelId != channel)) entry
            else if (status != null && (entry.activity > status.activity ||
                    entry.activity == status.activity && entry.post.replyCount > status.post.replyCount)) entry
            else status?.copy(post = entry.post.copy(replyCount = status.post.replyCount), teamId = entry.teamId)
        }
        if (view.visible && view.rootId == null) {
            var changed = false
            for ((key, page) in pages.toMap()) {
                val rows = page.updatedRows()
                if (rows != page.rows) {
                    pages[key] = page.copy(rows = rows)
                    changed = true
                }
            }
            if (changed) {
                rebuildList()
                if (view.refreshing) refreshQueued = true
            }
        }
        pageWrites.withLock {
            bestEffort {
                withContext(io) {
                    // Direct and group conversations can appear in more than one team.
                    for (id in keys) {
                        val key = "thread:list:$id"
                        val saved = cache.read(key)?.let { parseCachedThread(it, visible, null) } ?: continue
                        val rows = saved.updatedRows()
                        if (rows != saved.rows) cache.write(key, saved.copy(rows = rows).serialize())
                    }
                }
            }
        }
    }

    fun refresh() {
        if (view.refreshing) refreshQueued = true else fetch(more = false)
    }
    fun loadMore() = fetch(more = true)

    // Newest-first indices without the root or pagination controls. The list may merge several teams.
    fun visibleRows(range: IntRange) {
        if (!view.visible || viewport == range) return
        viewport = range
        if (!view.refreshing) checkViewport()
    }

    private fun checkViewport() {
        history?.cancel()
        if (viewport.isEmpty() || viewport.last < 200 || view.issue != null) return
        history = scope.launch {
            delay(300)
            val root = view.rootId
            val visible = if (root == null) viewport.mapNotNull { view.entries.getOrNull(it)?.post?.id }.toSet()
                else emptySet()
            for ((key, page) in pages.toMap()) {
                val windows = if (root != null) viewport.map { it / 50 }.toSet() else {
                    page.rows.indices.filter { page.rows[it].post.id in visible }.map { it / 50 }.toSet()
                }
                for (window in windows.filter { it >= 4 }) {
                    fetchPage(key, view.channelId, root, more = false, start = window * 50)
                    if (view.issue != null) return@launch
                }
            }
        }
    }

    private fun fetch(more: Boolean) {
        if (!view.visible || view.refreshing || (more && !view.hasMore)) return
        val channel = view.channelId
        val root = view.rootId
        if (channel != null && (channel !in allowed || root == null || !threadIdPattern.matches(root))) return
        val keys = if (channel == null) (listTeam?.let { setOf(it) } ?: teams).map { "thread:list:$it" }
            else listOf("thread:$channel:$root")
        request?.cancel()
        history?.cancel()
        if (keys.isEmpty()) {
            view = view.copy(fetchedAt = directory.fetchedAt)
            return
        }
        view = view.copy(refreshing = true, issue = null)
        request = scope.launch {
            var paging = more
            do {
                // A WebSocket event may have arrived after the request left the phone.
                // Coalesce that burst into a single follow-up read of the latest page.
                refreshQueued = false
                val origin = team
                if (!paging) {
                    fullRead = null
                    recheckMentionOnLastPage = false
                    view = view.copy(readThrough = null, readFailed = false)
                }
                view = view.copy(issue = null)
                var active: ThreadEntry? = null
                coroutineScope {
                    if (!paging && (receipts != null || following != null) && root != null && channel != null &&
                        origin != null && (view.focusReply == null || following != null)) {
                        launch { active = membership(origin, channel, root) }
                    }
                    for (key in keys) {
                        if (paging && pages[key]?.next == null) continue
                        launch { fetchPage(key, channel, root, paging) }
                    }
                }
                // Detail pages may lack is_following. The independent membership read can
                // complete after the page, so fold its result into the offline copy too.
                if (root != null && channel != null) {
                    val key = keys.single()
                    val page = pages[key]
                    val status = follows.value[root]?.enabled ?: view.root?.following
                    if (page != null && status != null && page.rows.first().post.following != status) {
                        val updated = page.withFollowStatus(status)
                        publish(key, updated)
                        persist(key, updated)
                    }
                }
                val focus = view.focusReply
                // A residual mention cannot be acknowledged from the newest page alone.
                // Revalidate once, when the user has loaded the complete thread.
                val marker = if (paging && recheckMentionOnLastPage && !view.hasMore && !manuallyUnread &&
                    focus == null && origin != null && channel != null && root != null &&
                    view.issue == null && !refreshQueued) membership(origin, channel, root) else active
                if (focus != null && channel != null && root != null && !paging) {
                    // The preview from search or bookmarks is not a loaded page. Page using
                    // the actual thread cursor even when that preview is still on screen.
                    val key = keys.single()
                    while (view.issue == null && !refreshQueued) {
                        val page = pages[key] ?: break
                        if (page.rows.any { it.post.id == focus }) break
                        if (page.next == null) {
                            showDetail(page)
                            view = view.copy(issue = SyncIssue.Missing)
                            break
                        }
                        fetchPage(key, channel, root, more = true, batch = 200)
                        val next = pages[key] ?: break
                        if (view.issue == null && !refreshQueued && next.next != null && next.rows.size <= page.rows.size) {
                            view = view.copy(issue = SyncIssue.Server)
                            break
                        }
                    }
                }
                if (focus == null && marker != null && root != null && channel != null && view.issue == null && !refreshQueued) {
                    applyMarker(marker, root, channel, keys.single())
                }
                paging = false
            } while (refreshQueued && view.issue != SyncIssue.Missing && view.issue != SyncIssue.NoAccess)
            view = view.copy(refreshing = false)
            checkViewport()
            // Names are optional. Never block refresh, pagination or navigation on them.
            resolveNames()
        }
    }

    private suspend fun applyMarker(marker: ThreadEntry, root: String, channel: String, key: String) {
        recheckMentionOnLastPage = view.hasMore && marker.unread == 0 && marker.mentions > 0
        val through = view.replies.lastOrNull()?.createdAt
        val full = pages[key]?.let { marker.fullRead(it, view.replies) }
        if (full != null && through != null && !view.hasMore && !manuallyUnread &&
            !refreshQueued && view.issue == null && (sentThrough == 0L || full.through > sentThrough)) {
            fullRead = full
            seen.clear()
            view = view.copy(firstUnreadId = view.replies.first().id, readThrough = through)
            updateFollowed(root, channel, marker)
            return
        }
        if (through != null && marker.activity > sentThrough && marker.viewedAt != null && marker.activity > marker.viewedAt) {
            // A busy thread can have an unread boundary outside the initial page.
            while (view.hasMore && view.replies.size < marker.unread && view.issue == null && !refreshQueued) {
                val count = view.replies.size
                fetchPage(key, channel, root, more = true, batch = 200)
                if (view.replies.size <= count) break
            }
            val cursor = marker.cursorForPage(view.replies)
            if (view.issue == null && cursor != null && !refreshQueued) {
                if (through <= sentThrough && marker.activity > through) {
                    seen.remove(view.replies.last().id)
                    sentThrough = cursor
                } else sentThrough = maxOf(sentThrough, cursor)
                val first = view.replies.first { it.createdAt > cursor }
                view = view.copy(firstUnreadId = view.firstUnreadId ?: first.id, readThrough = through)
            }
        }
        if (view.issue == null && (marker.activity > sentThrough || marker.unread == 0 && marker.mentions == 0)) {
            updateFollowed(root, channel, marker)
        }
    }

    private suspend fun fetchPage(
        key: String, channel: String?, root: String?, more: Boolean, start: Int? = null, batch: Int = 50,
    ) {
        val membership = if (channel == null) allowed else setOf(channel)
        if (pages[key] == null && key !in rejectedDetails) {
            val cached = bestEffort {
                pageWrites.withLock {
                    withContext(io) { cache.read(key)?.let { parseCachedThread(it, membership, root) } }
                }
            }
            if (cached != null) {
                val seed = view.root
                if (seed != null && root != null && view.fetchedAt > cached.fetchedAt) {
                    val status = follows.value[root]?.enabled ?: seed.following ?: cached.rows.first().post.following
                    val updated = cached.copy(rows = listOf(ThreadEntry(seed.copy(following = status))) + cached.rows.drop(1))
                    publish(key, updated)
                    if (status != cached.rows.first().post.following) persist(key, updated)
                } else if (root != null) {
                    // A newer search hit can update an existing row, never add a gap to the cache.
                    val hit = view.focusReply?.takeIf { view.fetchedAt > cached.fetchedAt }
                        ?.let { id -> view.replies.firstOrNull { it.id == id } }
                    val local = if (hit == null || cached.rows.none { it.post.id == hit.id }) cached
                        else cached.copy(rows = cached.rows.map { if (it.post.id == hit.id) it.copy(post = hit) else it })
                    val updated = local.withFollowStatus(follows.value[root]?.enabled ?: seed?.following)
                    publish(key, updated)
                    if (updated !== local) persist(key, updated)
                } else publish(key, cached.withoutUnfollowed())
            } else if (channel != null && root != null && view.root == null && view.focusReply == null &&
                view.replies.isEmpty() && cache is ChatCache) {
                // A reply drafted offline from a channel may have no thread page yet. The channel
                // post can seed the editor, but it is not a fetched page or a pagination cursor.
                val seed = bestEffort { withContext(io) { cache.cachedPost(root) } }
                if (seed != null && seed.id == root && seed.channelId == channel &&
                    !seed.deleted && !seed.reply && seed.rootId.isEmpty()) view = view.copy(root = seed)
            }
        }
        val old = pages[key]
        val size = if (more || start != null) batch else (old?.rows?.size ?: 0).coerceIn(50, 200)
        val boundary = start?.let {
            val index = if (root != null) it else it - 1
            old?.rows?.getOrNull(index)?.post ?: return
        }
        val beforeRequest = follows.value
        val data = try {
            withContext(io) {
                if (channel != null && root != null) {
                    val anchor = if (more) old?.rows?.last()?.post else boundary
                    api.detail(channel, root, anchor, size)
                } else {
                    api.followed(key.substringAfterLast(':'), membership, if (more) old?.next else boundary?.id, size)
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            when {
                e is CancellationException -> throw e
                e is ChatHttpException && e.status == 401 -> expired()
                e is ChatHttpException && e.status in listOf(403, 404) -> {
                    pages.remove(key)
                    if (root != null) {
                        // A retry must not resurrect a rejected root from the separate channel cache.
                        rejectedDetails += key
                        val issue = if (e.status == 404) SyncIssue.Missing else SyncIssue.NoAccess
                        view = ThreadState(true, channel, root, issue = issue, focusReply = view.focusReply)
                    } else {
                        rebuildList()
                        view = view.copy(issue = SyncIssue.NoAccess)
                    }
                    bestEffort {
                        withContext(io) {
                            cache.remove(key)
                            if (root != null) for (team in teams) cache.remove("thread:list:$team")
                        }
                    }
                }
                e is IOException && e !is ChatHttpException -> view = view.copy(issue = SyncIssue.Offline)
                else -> view = view.copy(issue = SyncIssue.Server)
            }
            return
        }
        rejectedDetails.remove(key)
        val current = pages[key]
        // A local edit or unfollow replaced this page while the request was in flight.
        // The queued refresh owns the next merge, including any retained tail past row 200.
        if (current !== old) return
        if (root == null) for (entry in data.rows) {
            // Only a fresh server row (never a retained tail) can restore a subscription
            // changed from another client while this one was offline.
            val id = entry.post.id
            val previous = beforeRequest[id] ?: continue
            if (!previous.pending && !previous.enabled && follows.value[id] === previous) recordFollow(id, true)
        }
        val merged = when {
            start != null -> current?.replaceWindow(start, data, root != null) ?: return
            old == null -> data
            more -> old.append(data, root != null)
            else -> old.refreshWith(data)
        }
        val page = if (root == null) merged.withoutUnfollowed() else merged.withFollowStatus(
            follows.value[root]?.enabled ?: merged.rows.first().post.following ?: view.root?.following,
        )
        publish(key, page)
        persist(key, page)
    }

    private fun ThreadPage.withFollowStatus(enabled: Boolean?): ThreadPage {
        val first = rows.first()
        if (enabled == null || first.post.following == enabled) return this
        return copy(rows = listOf(first.copy(post = first.post.copy(following = enabled))) + rows.drop(1))
    }

    private fun ThreadPage.withoutUnfollowed(): ThreadPage {
        val statuses = follows.value
        if (statuses.isEmpty()) return this
        return copy(rows = rows.filterNot { statuses[it.post.id]?.enabled == false })
    }

    private fun publish(key: String, page: ThreadPage) {
        pages[key] = page
        if (view.rootId == null) rebuildList()
        else {
            // Hold the known reply while seeking its page. Never splice it into pagination
            // or persist a discontinuous thread. A denial or confirmed deletion clears it.
            val focus = view.focusReply
            val lostFocus = focus != null && view.replies.any { it.id == focus } && page.rows.none { it.post.id == focus }
            if (lostFocus && view.refreshing) return
            showDetail(page)
            // Revalidating a visible window deep in the thread runs outside a full refresh.
            if (lostFocus && page.next == null) view = view.copy(issue = SyncIssue.Missing)
        }
    }

    private fun showDetail(page: ThreadPage) {
        view = view.copy(
            root = page.rows.first().post, replies = page.rows.drop(1).map { it.post }.asReversed(),
            names = view.names + page.names, fetchedAt = page.fetchedAt, hasMore = page.next != null,
        )
    }

    private fun rebuildList() {
        val rows = pages.values.flatMap { it.rows }.sortedByDescending { it.activity }.distinctBy { it.post.id }
        view = view.copy(
            entries = rows, names = pages.values.flatMap { it.names.entries }.associate { it.toPair() },
            fetchedAt = pages.values.minOfOrNull { it.fetchedAt } ?: 0L,
            hasMore = pages.values.any { it.next != null },
        )
    }

    private suspend fun resolveNames() {
        val missing = pages.values.flatMap { it.rows }.map { it.post.userId }
            .filter(threadIdPattern::matches).distinct() - view.names.keys - directory.names.keys - directory.selfId
        for (ids in missing.chunked(100)) {
            val found = try {
                withContext(io) { profiles.names(ids) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) expired()
                return
            }
            view = view.copy(names = view.names + found)
            for (key in pages.keys.toList()) {
                val page = pages[key] ?: continue
                val updated = page.copy(names = page.names + found)
                pages[key] = updated
                persist(key, updated)
            }
        }
    }

    private suspend fun persist(key: String, page: ThreadPage) {
        pageWrites.withLock {
            if (pages[key] === page) bestEffort { withContext(io) { cache.write(key, page.serialize()) } }
        }
    }

    private suspend fun <T> bestEffort(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
}
