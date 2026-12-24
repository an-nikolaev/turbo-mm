package dev.mmalt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** One instance per login. Only state transitions run on Main. No network call holds the cache lock. */
internal class ChatController(
    parent: CoroutineScope,
    private val source: ChatSource,
    private val cache: ChatCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val events: Flow<LiveEvent>? = null,
    private val receipts: ReadReceipts? = null,
    createFeatures: ((CoroutineScope) -> ReaderFeatures)? = null,
    close: () -> Unit = {},
) {
    private val session = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + session)
    val features = createFeatures?.invoke(scope)
    val postPreviews = PostPreviewReader(scope, source, io, expired)
    val highlights = ChatHighlights(source, cache, features?.threads, io, expired)
    val editor = features?.edits?.let { api ->
        PostEditor(scope, api, io, expired, features.attachments, albums = cache as? SentAlbumStore,
            savedFiles = { edited(it, it.text, it) }) { post, text -> edited(post, text, null) }
    }
    private val changes = MutableStateFlow(ChatState())
    val state = changes.asStateFlow()
    private val notices = MutableSharedFlow<Notice>(extraBufferCapacity = 4)
    private val sentChannels = MutableSharedFlow<String>()
    val feedback: Flow<Notice> = notices
    private val rewinding = mutableSetOf<String>()
    private var current: ChatState
        get() = changes.value
        set(value) { changes.value = value }

    private val database = Mutex()
    private var polling: Job? = null
    private var noNetwork = false
    private var directoryJob: Job? = null
    private var partialDirectory = false
    private var peers: Job? = null
    private var latest: Job? = null
    private var older: Job? = null
    private var profiles: Job? = null
    private var history: Job? = null
    private var locating: Job? = null
    private val receipt = mutableMapOf<String, Job>()
    private val acknowledgements get() = current.pendingReads
    private var manuallyUnread = false
    private var readHead: String? = null
    private var openPositionKnown = false
    private var visiblePages = IntRange.EMPTY
    private val recent = linkedMapOf<String, Timeline>()
    private val warmLimit = 6 * POSTS_PER_PAGE
    val visits = RecentChats(scope, cache as? FeatureCache, io)
    private var warming: Job? = null
    private val attempted = mutableMapOf<String, Long>()
    val linkHistory = PostLinkHistory()
    val botActions = features?.botActions?.let { api ->
        BotActionReader(scope, api, expired, features.botForms, io, ::activeCardChannel, ::refreshCardChannel)
    }

    suspend fun editHistory(post: ChatPost): List<PostRevision> {
        val api = checkNotNull(features?.api)
        val self = current.directory.selfId
        return try {
            withContext(io) { api.editHistory(post, self) }
        } catch (e: ChatHttpException) {
            currentCoroutineContext().ensureActive()
            if (e.status == 401) expired()
            throw e
        }
    }

    private fun activeCardChannel(id: String): Boolean {
        val thread = features?.threads?.state?.value
        if (thread?.visible == true) return thread.rootId != null && thread.channelId == id
        return current.selected?.id == id
    }

    internal fun refreshCardChannel(target: BotActionTarget) {
        if (polling?.isActive != true) return
        val id = target.channel
        if (!activeCardChannel(id)) return
        if (features?.threads?.state?.value?.visible == true) features.threads.refresh()
        // A detached unread range has no overlap with the latest Room page. Refresh just
        // this row without disturbing the two cursors or discarding concurrent pagination.
        val previous = current.unreadWindow?.posts?.firstOrNull { it.id == target.post && it.channelId == id }
        if (previous != null) scope.launch {
            val post = try {
                withContext(io) { source.post(target.post) }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is ChatHttpException && error.status == 401) expired()
                return@launch
            }
            val window = current.unreadWindow ?: return@launch
            if (current.selected?.id != id || post.channelId != id || post.id != target.post ||
                window.posts.none { it === previous }) return@launch
            current = current.copy(unreadWindow = window.copy(posts = window.posts.map {
                if (it === previous) post else it
            }))
        }
        if (current.selected?.id == id) scope.launch {
            latest?.join()
            if (current.selected?.id == id && polling?.isActive == true) refreshPosts(id)
        }
    }

    init {
        features?.channels?.let { channels ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                channels.left.collect { id -> channelLeft(id) }
            }
            scope.launch {
                channels.detailsChanged.collect { id ->
                    features.channelInfo?.refresh(id)
                    directoryJob?.join()
                    refreshDirectory(includeFolders = false, quiet = true)
                }
            }
        }
        features?.threads?.let { threads ->
            scope.launch {
                threads.state.collect { thread ->
                    val root = thread.rootId ?: return@collect
                    if (thread.issue != SyncIssue.NoAccess && thread.issue != SyncIssue.Missing) return@collect
                    val missing = listOfNotNull(thread.focusReply, root.takeIf { thread.root == null })
                    for (id in missing) {
                        postPreviews.invalidate(id, deleted = true)
                        highlights.hide(id)
                        linkHistory.invalidate(thread.channelId, id)
                    }
                }
            }
        }
        features?.media?.let { media ->
            scope.launch {
                var previous = media.revision.value
                media.revision.collect { revision ->
                    if (revision != previous) postPreviews.clear()
                    previous = revision
                }
            }
        }
        features?.composer?.let { composer ->
            composer.commands?.dialogs = botActions
            scope.launch {
                composer.sent.collect { sent ->
                    val target = sent.target
                    if (polling?.isActive != true || noNetwork) return@collect
                    val threads = features.threads
                    if (threads.state.value.rootId == target.rootId) threads.refresh()
                    if (current.selected?.id == target.channelId && !current.contextView) {
                        latest?.join()
                        if (current.selected?.id == target.channelId && !current.contextView &&
                            polling?.isActive == true && !noNetwork && !ownPostLoaded(sent.postId)) {
                            refreshPosts(target.channelId)
                        }
                    }
                    if (polling?.isActive != true || noNetwork) return@collect
                    // The socket echo and the HTTP receipt describe the same activity.
                    // Keep refreshing the open conversation immediately, but batch the sidebar.
                    if (current.connected) sentChannels.emit(target.channelId)
                    else refreshDirectory(includeFolders = false, quiet = true)
                }
            }
        }
        session.invokeOnCompletion {
            try { features?.media?.close() } finally { close() }
        }
    }

    fun resume() {
        if (polling?.isActive == true) return
        noNetwork = false
        features?.people?.disconnected(false)
        features?.search?.resume()
        features?.feed?.resume()
        // Cached rows stay interactive. On a warm return let a fast socket connect before
        // taking the REST snapshot, so we need only one pass to cover the time away.
        val warm = events != null && current.directory.selfId.isNotBlank() && current.directorySync.issue == null
        if (!warm) syncOnResume()
        polling = scope.launch {
            if (events != null) launch { listen(events, warm) }
            var ticks = 0
            while (true) {
                delay(15_000)
                if (noNetwork) continue
                val minute = ++ticks % 4 == 0
                val live = current.connected
                val reconcile = if (live) ticks % 20 == 0 else minute
                if (minute) {
                    features?.emojis?.refresh(live = live)
                    features?.feed?.refresh()
                }
                if (reconcile) features?.channelInfo?.refresh()
                if (reconcile || !live) features?.workspaces?.refresh()
                if (!live || reconcile || current.timelineSync.issue != null) {
                    if (!current.contextView) current.selected?.let { refreshPosts(it.id) }
                }
                if (!live || reconcile || (minute && features?.threads?.state?.value?.issue != null)) {
                    features?.threads?.refresh()
                }
                if (reconcile || current.directorySync.issue != null) refreshDirectory()
            }
        }
    }

    private fun syncOnResume() {
        refreshDirectory()
        features?.threads?.refresh()
        features?.bookmarks?.refresh()
        features?.channelInfo?.refresh()
        features?.workspaces?.resume()
        features?.emojis?.refresh(live = current.connected)
        current.selected?.let { refreshPosts(it.id, readCache = current.timeline.fetchedAt == 0L) }
    }

    private fun ownPostLoaded(id: String) = current.timelineSync.issue == null &&
        current.timeline.posts.any { it.id == id && it.userId == current.directory.selfId && !it.deleted }

    private suspend fun listen(events: Flow<LiveEvent>, warm: Boolean) = kotlinx.coroutines.coroutineScope {
        var fallback: Job? = null
        var directoryUpdate: Job? = null
        val dirty = mutableSetOf<String?>()
        var cooldown: Job? = null
        var postsUpdate: Job? = null
        var postsChannel: String? = null
        var threadUpdate: Job? = null
        var folders = false

        fun cancelPendingUpdates() {
            directoryUpdate?.cancel()
            cooldown?.cancel()
            postsUpdate?.cancel()
            threadUpdate?.cancel()
            dirty.clear()
            folders = false
        }

        var postSignals = 0L
        fun schedulePosts(channel: String, pending: Job? = null, echo: String? = null) {
            val signal = ++postSignals
            if (postsUpdate?.isActive == true && postsChannel == channel) return
            postsUpdate?.cancel()
            postsChannel = channel
            postsUpdate = launch {
                if (pending == null) delay(180)
                if (channel != current.selected?.id) return@launch
                (pending ?: latest)?.join()
                if (pending != null && pending !== latest) return@launch
                // Only a lone creation echo can be satisfied by the send refresh.
                // Another event (edit, reaction, deletion, etc.) always needs a new read.
                if (echo != null && signal == postSignals && ownPostLoaded(echo)) return@launch
                if (!noNetwork && (pending != null || !current.contextView) && channel == current.selected?.id)
                    refreshPosts(channel)
            }
        }

        fun reconcile() {
            // A local send may have queued another refresh while waiting for hello.
            cancelPendingUpdates()
            // Requests already running may still return a snapshot from the previous
            // route. Only follow up the reads that syncOnResume could not start.
            val oldDirectory = directoryJob?.takeIf { it.isActive }
            val oldPage = latest?.takeIf { it.isActive }
            val selected = current.selected?.id
            syncOnResume()
            if (oldDirectory != null && directoryJob === oldDirectory) directoryUpdate = launch {
                oldDirectory.join()
                if (!noNetwork && directoryJob === oldDirectory) {
                    dirty.clear()
                    folders = false
                    refreshDirectory(quiet = true)
                }
            }
            if (oldPage != null && selected != null && latest === oldPage) schedulePosts(selected, oldPage)
        }

        fun waitForHello() {
            // As on warm resume, share one REST pass with a fast hello. Do not
            // postpone REST indefinitely on rapid handovers or a blocked socket.
            if (fallback?.isActive != true) fallback = launch {
                delay(500)
                if (!noNetwork) reconcile()
            }
        }
        if (warm) waitForHello()
        var routeSeen = false
        fun scheduleDirectory(channelId: String?) {
            if (dirty.size < 3) dirty += channelId
            if (directoryUpdate?.isActive == true) return
            directoryUpdate = launch {
                // A busy server may produce hundreds of signals between two slow REST responses.
                if (!folders && cooldown?.isActive == true) cooldown?.join() else delay(2_500)
                directoryJob?.join()
                if (noNetwork) {
                    dirty.clear()
                    folders = false
                    return@launch
                }
                val targets = if (!folders && null !in dirty && dirty.size <= 2) dirty.filterNotNull() else emptyList()
                dirty.clear()
                refreshDirectory(includeFolders = folders, quiet = true, targets = targets)
                folders = false
                cooldown?.cancel()
                // The cooldown belongs to the connection. A child of directoryUpdate would
                // keep that job active and swallow all signals until the cooldown ended.
                cooldown = this@coroutineScope.launch { delay(12_000) }
            }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            sentChannels.collect { if (!noNetwork) scheduleDirectory(it) }
        }
        events.collect { event ->
            val change = when (event) {
                LiveEvent.Expired -> {
                    fallback?.cancel()
                    cancelPendingUpdates()
                    expired()
                    return@collect
                }
                is LiveEvent.OpenDialog -> { botActions?.receive(event.form); return@collect }
                is LiveEvent.Ephemeral -> {
                    if (event.recipient == null || event.recipient == current.directory.selfId)
                        features?.composer?.commands?.receive(event)
                    return@collect
                }
                LiveEvent.Offline, is LiveEvent.Route -> {
                    if (event is LiveEvent.Route) {
                        val restored = routeSeen && event.available
                        routeSeen = true
                        noNetwork = !event.available
                        if (noNetwork || restored) {
                            cancelPendingUpdates()
                            features?.emojis?.disconnected(noNetwork)
                        }
                        if (noNetwork) {
                            warming?.cancel()
                            features?.feed?.pause()
                            features?.composer?.outbox?.pause()
                            if (fallback?.isActive == true)
                                current = current.copy(directorySync = SyncState(issue = SyncIssue.Offline))
                            fallback?.cancel()
                        }
                        if (restored) {
                            features?.feed?.resume()
                            waitForHello()
                        }
                    } else features?.emojis?.disconnected(noNetwork)
                    features?.people?.disconnected(noNetwork)
                    features?.sidebar?.resetStream()
                    current = current.copy(connected = false)
                    return@collect
                }
                LiveEvent.Ready -> {
                    noNetwork = false
                    features?.people?.reconnected()
                    features?.sidebar?.resetStream()
                    postPreviews.clear()
                    linkHistory.invalidate(null, null)
                    current = current.copy(connected = true)
                    if (fallback?.isActive == true) {
                        fallback?.cancel()
                        reconcile()
                        return@collect
                    }
                    features?.emojis?.refresh(live = true)
                    features?.feed?.refresh()
                    // Changes between starting the initial REST request and receiving hello
                    // were not delivered to this socket. Reconcile on the first hello too.
                    LiveEvent.Change(null, posts = true, folders = true, threads = true)
                }
                is LiveEvent.Change -> event
            }
            change.delivery?.let { features?.composer?.outbox?.confirm(it) }
            if (change.people != null) {
                features?.people?.onEvent(change.people)
                return@collect
            }
            if (change.scheduled) {
                features?.scheduled?.onChanged()
                return@collect
            }
            if (event == LiveEvent.Ready) features?.channelInfo?.refresh()
            if (change.channelInfo) {
                features?.channelInfo?.refresh(change.channelId)
                return@collect
            }
            features?.feed?.onChange(change)
            if (change.postChange != null && change.channelId != null)
                features?.sidebar?.posted(change)
            change.postChange?.let { post ->
                if (!post.edited && !post.deleted && change.channelId != null) {
                    features?.people?.posted(change.channelId, post.author, change.threadId?.takeUnless { it == post.id }.orEmpty())
                }
                if (post.edited || post.deleted) {
                    postPreviews.invalidate(post.id, post.deleted)
                    linkHistory.invalidate(change.channelId, post.id)
                    val channel = change.channelId
                    if (channel != null) recent.remove(channel)
                    if (post.deleted) {
                        highlights.hide(post.id)
                        features?.bookmarks?.hidePost(post.id)
                        features?.search?.hidePost(post.id)
                        features?.mentions?.hidePost(post.id)
                        if (channel != null && current.directory.channels.any { it.id == channel }) {
                            warming?.cancel()
                            if (current.selected?.id == channel) {
                                fun Timeline.withoutDeleted() = copy(posts = posts.filterNot { it.id == post.id })
                                current = current.copy(timeline = current.timeline.withoutDeleted(),
                                    unreadWindow = current.unreadWindow?.withoutDeleted())
                            }
                            scope.launch {
                                try {
                                    local { (this as? RoomChatCache)?.clearPost(channel, post.id) }
                                } catch (error: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    notices.tryEmit(Notice.EditedOffline)
                                }
                            }
                        }
                    }
                }
            }
            if (change.threads && (!change.posts || event == LiveEvent.Ready)) {
                features?.workspaces?.refresh(coalesce = true)
            }
            if (change.emojis) {
                features?.emojis?.refresh(force = true)
                return@collect
            }
            if (change.preferences || event == LiveEvent.Ready) features?.bookmarks?.refresh()
            if (change.following != null && change.threadId != null) {
                features?.threads?.followEvent(change.threadId, change.following)
            }
            // Coalesce bursts without postponing the first event indefinitely. If a request
            // was sent before the event, follow it with one fresh read.
            folders = folders || change.folders
            if (change.folders || change.unread != null) cooldown?.cancel()
            if (change.unread != null && change.channelId != null) {
                markedUnread(change.channelId, change.unread)
            }
            // A reaction changes the post, not channel membership, ordering or unread
            // counters. Keep processing it for the feed, open timeline and thread.
            val refreshList = change.reaction == null || change.folders || change.unread != null || change.postChange != null
            if (refreshList) scheduleDirectory(change.channelId)
            val selected = current.selected?.id
            if (change.posts && selected != null && !current.contextView &&
                (change.channelId == null || selected == change.channelId)) {
                val echo = change.postChange?.takeIf {
                    change.channelId == selected && !it.edited && !it.deleted && it.author == current.directory.selfId
                }?.id
                schedulePosts(selected, echo = echo)
            }
            val threads = features?.threads
            if (threads != null && (change.following == null || change.threadId == null) &&
                change.affects(threads.state.value) && threadUpdate?.isActive != true) {
                threadUpdate = launch {
                    delay(if (threads.state.value.rootId == null) 2_500 else 500)
                    if (!noNetwork) threads.refresh()
                }
            }
        }
    }

    fun trimMemory() {
        warming?.cancel()
        recent.clear()
        features?.media?.trimMemory()
    }

    fun pause() {
        rememberScroll()
        warming?.cancel()
        polling?.cancel()
        features?.people?.disconnected(true)
        features?.sidebar?.pause()
        features?.threads?.pause()
        features?.bookmarks?.pause()
        features?.channelInfo?.pause()
        features?.composer?.outbox?.pause()
        features?.search?.pause()
        features?.feed?.pause()
        features?.workspaces?.pause()
        features?.emojis?.pause()
        directoryJob?.cancel()
        peers?.cancel()
        cancelTimeline()
        current = current.copy(loadingOlder = false, historySync = SyncState(), connected = false, locatingUnread = false)
    }

    suspend fun stop() {
        session.cancelAndJoin()
        visits.update(Directory())
        postPreviews.updateDirectory(Directory())
        linkHistory.clear()
        recent.clear()
        current = ChatState()
    }

    fun onClosed(block: () -> Unit) {
        session.invokeOnCompletion { block() }
    }

    fun refresh() {
        val channel = current.selected
        if (current.readFailed) current = current.copy(readFailed = false)
        if (channel == null) {
            refreshDirectory()
            features?.feed?.refresh(force = true)
            features?.workspaces?.refresh()
        } else {
            refreshPosts(channel.id)
            features?.channelInfo?.refresh(channel.id)
            // Banner changes normally arrive with the directory after a channel_updated event.
            if (!current.connected && features?.channelInfo != null) refreshDirectory(includeFolders = false, quiet = true)
        }
    }

    suspend fun openById(id: String): Boolean {
        val channel = resolveChannel(id) ?: return false
        features?.threads?.close()
        open(channel)
        return true
    }

    // A new DM must also be present in the local directory before Room can store its draft.
    suspend fun resolveChannel(id: String): ChatChannel? {
        fun find() = current.directory.channels.firstOrNull { it.id == id }
        if (find() == null) {
            directoryJob?.join()
            if (find() == null) {
                refreshDirectory()
                directoryJob?.join()
            }
        }
        return find()
    }

    fun open(channel: ChatChannel) {
        val selected = current.directory.channels.firstOrNull { it.id == channel.id } ?: return
        if (current.selected?.id == selected.id && !current.contextView) return
        back()
        warming?.cancel()
        visits.opened(selected.id)
        val badge = features?.sidebar?.state?.value?.forList(current.directory)?.badges?.get(selected.id)
            ?.takeUnless { selected.id in acknowledgements }
        openPositionKnown = badge?.hasUnread() == true
        // Avoid a blank loading frame on a warm switch. Still check Room for writes completed during navigation.
        current = current.copy(
            selected = selected, timeline = recent.remove(selected.id) ?: Timeline(),
            timelineSync = SyncState(refreshing = true),
            unreadStart = badge?.takeIf { it.hasUnread() },
            openingPosition = current.positions[selected.id]?.takeIf { it.matches(badge) },
        )
        refreshPosts(selected.id, readCache = true)
        features?.channelInfo?.open(selected.id, current.directory)
    }

    // Membership may finish loading after a user has already opened a cached chat.
    fun initialBadge(channelId: String, badge: ChatBadge) {
        if (current.selected?.id != channelId || current.contextView || openPositionKnown || channelId in acknowledgements) return
        if (badge.hasUnread()) {
            openPositionKnown = true
            current = current.copy(unreadStart = badge,
                openingPosition = current.positions[channelId]?.takeIf { it.matches(badge) })
            locateUnread()
        }
    }

    private fun locateUnread() {
        val marker = current.unreadStart ?: return
        if (current.unreadWindow != null || current.timelineSync != SyncState() || current.contextView) return
        // Once the end has been seen, refreshing a failed acknowledgement must not jump back.
        if (readHead != null || manuallyUnread || current.readFailed || current.selected?.id in acknowledgements) return
        val latest = current.timeline
        if (latest.before == null || latest.posts.isEmpty()) return
        val boundary = current.openingPosition?.readAt ?: marker.lastViewedAt
        val earlier = if (boundary > 0) latest.posts.last().createdAt > boundary
            else marker.unread > latest.posts.size
        if (earlier) continueUnread()
    }

    fun continueUnread() {
        val id = current.selected?.id ?: return
        if (current.unreadStart == null || current.locatingUnread || current.contextView) return
        val window = current.unreadWindow
        val after = window?.posts?.firstOrNull()?.id ?: current.openingPosition?.postId
        val previousHistory = older
        locating?.cancel()
        current = current.copy(locatingUnread = true, unreadIssue = false)
        locating = scope.launch {
            try {
                val next = withContext(io) { source.unread(id, after) }
                if (next.isEmpty() || window?.posts?.any { it.id == next.first().id } == true) {
                    throw IOException("Unread page did not advance")
                }
                // Scrolling in both directions can overlap on a slow connection. Retain any
                // history appended while the forward request was in flight.
                previousHistory?.join()
                val visibleWindow = current.unreadWindow
                val rows = (next + visibleWindow?.posts.orEmpty()).distinctBy { it.id }
                val before = if (visibleWindow == null) rows.last().id else visibleWindow.before
                // Attach only the missing tail to the still-current Room cursor. A disconnected
                // range stays separate so neither scrolling nor a receipt can skip the gap.
                val joined = local {
                    val latest = timeline(id)
                    val indices = rows.indices.associateBy { rows[it].id }
                    // A deleted pagination cursor is absent from /unread. Join at the oldest
                    // shared visible row instead, never by timestamp (posts can be tied).
                    val anchor = latest.posts.lastOrNull { it.id in indices }?.id ?: return@local null
                    val index = indices.getValue(anchor)
                    if (index == rows.lastIndex) return@local latest
                    val page = PostPage(rows.drop(index + 1), if (before == null) null else rows.last().id)
                    if (anchor == latest.before) savePage(id, page, anchor, latest.fetchedAt)
                    else revalidatePage(id, page, anchor)
                    timeline(id).takeIf { joined -> joined.posts.any { it.id == rows.last().id } }
                }
                if (joined != null) {
                    current = current.copy(timeline = joined, unreadWindow = null, locatingUnread = false)
                } else {
                    val detached = Timeline(rows, System.currentTimeMillis(), before,
                        current.timeline.names + visibleWindow?.names.orEmpty())
                    current = current.copy(unreadWindow = detached, locatingUnread = false)
                }
                val visible = current.displayed
                resolve(next.map { it.userId }.distinct() - visible.names.keys - current.directory.names.keys)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (classify(error) == null) return@launch
                if (error is ChatHttpException && error.status == 403) denied(id)
                else current = current.copy(locatingUnread = false, unreadIssue = true)
            }
        }
    }

    fun latestMessages() {
        val channel = current.selected ?: return
        if (current.contextView) open(channel)
        locating?.cancel()
        older?.cancel()
        openPositionKnown = true
        current = current.copy(unreadWindow = null, unreadStart = null, openingPosition = null,
            locatingUnread = false, unreadIssue = false, loadingOlder = false, olderFailed = false)
        refreshPosts(channel.id)
    }

    private fun badge(id: String) = features?.sidebar?.state?.value?.badges?.get(id) ?: current.unreadStart

    suspend fun linkPost(id: String): ChatPost? {
        // A card and its underlying link must agree, including while a request is pending.
        // Keep offline navigation for ordinary links outside the preview renderer.
        if (!postPreviews.needsValidation(id)) {
            val generation = postPreviews.generation
            val saved = current.displayed.posts.firstOrNull { it.id == id } ?: local { cachedPost(id) }
            if (saved != null && generation == postPreviews.generation && !postPreviews.needsValidation(id)) {
                return saved.takeIf { it.id == id && !it.deleted && it.caption != PostCaption.Disappearing &&
                    current.directory.channels.any { row -> row.id == it.channelId } }
            }
        }
        return postPreviews.open(id)
    }

    fun progress(visible: List<ChatPost>) {
        val id = current.selected?.id ?: return
        if (current.contextView || manuallyUnread || id in acknowledgements || id in rewinding ||
            ((current.locatingUnread || current.unreadIssue) && current.unreadWindow == null) ||
            features?.threads?.state?.value?.visible == true || polling?.isActive != true) return
        val marker = badge(id) ?: return
        val position = current.displayed.advance(marker, current.positions[id], visible,
            knownBoundary = current.unreadWindow != null) ?: return
        if (position.channelId == id) {
            // A process can die before the server replies. Only persist the partial prefix
            // so a failed or interrupted view cannot hide all unread posts after restart.
            val limit = features?.sidebar?.state?.value?.membership?.get(id)
                ?.takeIf { it.applies(current.selected ?: return, marker) }?.count
            val reachedHead = current.unreadWindow == null && current.timeline.posts.firstOrNull()?.id == position.postId
            savePosition(id, position, persist = !reachedHead && position.seen < (limit ?: marker.unread))
        }
    }

    private fun savePosition(id: String, value: ReadPosition?, persist: Boolean = true) {
        if (current.positions[id] == value) return
        current = current.copy(positions = if (value == null) current.positions - id else current.positions + (id to value))
        if (!persist) return
        scope.launch {
            try {
                local { if (value == null) forgetPosition(id) else savePosition(value) }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (current.selected?.id == id) current = current.copy(historySync = SyncState(issue = SyncIssue.Storage))
            }
        }
    }

    // The channel API marks the whole channel, so only a freshly fetched, visible head qualifies.
    fun read(channelId: String, postId: String, manualEnd: Boolean = false, revision: Long = current.readRevision) {
        if (revision != current.readRevision) return
        val head = current.timeline.posts.firstOrNull() ?: return
        if (!openPositionKnown || current.selected?.id != channelId || current.contextView || current.locatingUnread ||
            current.unreadIssue || current.unreadWindow != null ||
            head.id != postId || current.timelineSync != SyncState() || current.timeline.fetchedAt == 0L ||
            features?.threads?.state?.value?.visible == true || polling?.isActive != true) return
        val liveBadge = features?.sidebar?.state?.value?.badges?.get(channelId)
        val badge = liveBadge ?: current.unreadStart ?: return
        if (!badge.hasUnread()) return
        if (head.membership && current.timeline.firstUnread(badge) < 0) return
        // A successful view clears the live badge. If it returns for the same last post
        // (e.g. marked unread on desktop), require a new gesture, never an automatic retry.
        if (readHead == postId && channelId !in current.failedReads && !(manualEnd && liveBadge != null)) return
        // A manual scroll to the end may skip rows between frames. Automatic positioning
        // and the jump button still require a contiguous range of fully displayed posts.
        if (!manualEnd) {
            if (manuallyUnread || current.readFailed) return
            val cursor = current.positions[channelId] ?: return
            if (!cursor.matches(badge) || cursor.postId != postId) return
        }
        submitRead(channelId, badge, head.createdAt, postId)
    }

    fun markRead(channel: ChatChannel) {
        if (current.selected != null || polling?.isActive != true || features?.threads?.state?.value?.visible == true) return
        if (channel.id in rewinding) {
            notices.tryEmit(Notice.Pending)
            return
        }
        val row = current.directory.channels.firstOrNull { it.id == channel.id } ?: return
        val badge = features?.sidebar?.state?.value?.badges?.get(row.id) ?: return
        if (badge.hasUnread()) submitRead(row.id, badge, row.updatedAt, null)
    }

    // A submitted view belongs to this login. Switching chats or pausing must not cancel it.
    private fun submitRead(channelId: String, badge: ChatBadge, fallback: Long, postId: String?) {
        val api = receipts ?: return
        if (channelId in acknowledgements || channelId in rewinding) return
        if (postId != null) readHead = postId
        current = current.copy(
            pendingReads = acknowledgements + (channelId to badge),
            failedReads = current.failedReads - channelId, readFailed = false,
        )
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val through = withContext(io) { api.channel(channelId) }
                currentCoroutineContext().ensureActive()
                features?.sidebar?.markRead(channelId, maxOf(through, fallback, badge.lastViewedAt, 1L), badge)
                savePosition(channelId, null)
                if (current.selected?.id == channelId) {
                    readHead = postId
                    manuallyUnread = false
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (classify(error) == null) return@launch
                current = current.copy(
                    readFailed = current.selected == null || current.selected?.id == channelId || current.readFailed,
                    failedReads = current.failedReads + channelId,
                )
            } finally {
                if (receipt[channelId] === currentCoroutineContext()[Job]) {
                    receipt.remove(channelId)
                    current = current.copy(pendingReads = acknowledgements - channelId)
                }
            }
        }
        receipt[channelId] = job
        job.start()
    }

    private fun cancelRead(id: String) {
        receipt.remove(id)?.cancel()
        current = current.copy(pendingReads = acknowledgements - id, failedReads = current.failedReads - id)
    }

    fun markUnread(post: ChatPost) {
        val api = features?.unread ?: return
        val threads = features.threads
        val thread = threads.state.value
        val id = post.channelId
        val user = current.directory.selfId
        if (post.deleted || polling?.isActive != true || current.directory.channels.none { it.id == id }) return
        val visible = if (thread.visible) thread.channelId == id &&
            (thread.root?.id == post.id || thread.replies.any { it.id == post.id })
        else current.selected?.id == id && current.displayed.posts.any { it.id == post.id }
        if (!visible) return
        val key = if (post.rootId.isEmpty()) id else "thread:${post.rootId}"
        if (!rewinding.add(key)) {
            notices.tryEmit(Notice.Pending)
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Serialize opposite mutations, even if the user immediately leaves the chat.
                if (post.rootId.isEmpty()) {
                    receipt[id]?.join()
                    if (user != current.directory.selfId || current.directory.channels.none { it.id == id }) return@launch
                    val event = withContext(io) { api.channel(post, user) }
                    markedUnread(id, event)
                    refreshDirectory(includeFolders = false, quiet = true)
                } else {
                    threads.markUnread(post, api)
                }
                notices.tryEmit(Notice.Unread)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (classify(error) != null) notices.tryEmit(Notice.UnreadFailed)
            } finally {
                rewinding.remove(key)
            }
        }
    }

    private fun markedUnread(id: String, event: UnreadEvent) {
        if (event.userId != null && event.userId != current.directory.selfId) return
        val channel = current.directory.channels.firstOrNull { it.id == id } ?: return
        cancelRead(id)
        savePosition(id, null)
        features?.sidebar?.markUnread(channel, event)
        if (current.selected?.id == id) {
            // The post may still be on screen. Only a new gesture may undo an explicit unread.
            manuallyUnread = true
            readHead = null
            val updated = features?.sidebar?.state?.value?.badges?.get(id)
            current = current.copy(readFailed = false, readRevision = current.readRevision + 1,
                openingPosition = null, unreadStart = if (current.contextView) null else updated ?: current.unreadStart)
        }
    }

    fun original(root: ChatPost, names: Map<String, String>, fetchedAt: Long) {
        val channel = current.directory.channels.firstOrNull { it.id == root.channelId } ?: return
        if (root.deleted || root.reply) return
        back()
        warming?.cancel()
        val saved = recent[channel.id]?.takeIf { it.posts.any { post -> post.id == root.id } }
        current = current.copy(
            selected = channel, contextView = true, focusPost = root.id,
            timeline = saved?.copy(before = null, names = saved.names + names,
                posts = if (fetchedAt < saved.fetchedAt) saved.posts else saved.posts.map {
                    if (it.id == root.id) root else it
                })
                ?: Timeline(listOf(root), fetchedAt, names = names),
        )
        refreshPosts(channel.id)
        features?.channelInfo?.open(channel.id, current.directory)
    }

    fun restoreConversation(channel: ChatChannel, focus: String?, window: Timeline?) {
        if (focus != null && window != null && window.posts.any { it.id == focus && !it.deleted }) {
            back()
            warming?.cancel()
            current = current.copy(selected = channel, contextView = true, focusPost = focus, timeline = window)
            refreshPosts(channel.id)
            features?.channelInfo?.open(channel.id, current.directory)
        } else {
            open(channel)
            if (focus == null && window != null && current.unreadStart != null) {
                current = current.copy(unreadWindow = window)
            }
        }
    }

    private suspend fun refreshOriginal(id: String) {
        val sourcePost = current.timeline.posts.firstOrNull { it.id == current.focusPost } ?: return
        try {
            val generation = postPreviews.generation
            val posts = withContext(io) { source.around(id, sourcePost) }
            postPreviews.seed(posts, generation)
            val context = Timeline(posts, System.currentTimeMillis(), names = current.timeline.names)
            current = current.copy(timeline = context, timelineSync = SyncState())
            profiles?.cancel()
            profiles = scope.launch {
                resolve(posts.map { it.userId }.distinct() - context.names.keys - current.directory.names.keys)
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val issue = classify(error) ?: return
            when {
                error is ChatHttpException && error.status == 403 -> denied(id)
                error is ChatHttpException && error.status == 404 -> {
                    postPreviews.invalidate(sourcePost.id, deleted = true)
                    highlights.hide(sourcePost.id)
                    linkHistory.invalidate(id, sourcePost.id)
                    recent.remove(id)
                    current = current.copy(timeline = Timeline(), timelineSync = SyncState(issue = SyncIssue.Missing))
                }
                else -> current = current.copy(timelineSync = SyncState(issue = issue))
            }
        }
    }

    private fun cancelTimeline() {
        locating?.cancel()
        latest?.cancel()
        older?.cancel()
        profiles?.cancel()
        history?.cancel()
    }

    private fun rememberScroll() {
        val id = current.selected?.id ?: return
        if (current.contextView || current.unreadWindow != null) return
        val row = linkHistory.chat.capture(id) ?: return
        val atBottom = row.index == 0 && row.pixels == 0 && linkHistory.chat.channel == id
        if (atBottom || current.timeline.posts.any { it.id == row.key }) visits.rememberPlace(id, row)
    }

    private fun retainPage(id: String, page: Timeline) {
        recent.remove(id)
        if (page.fetchedAt == 0L || page.posts.size > warmLimit ||
            page.posts.sumOf { it.text.length + (it.cardsJson?.length ?: 0) } > 512_000) return
        recent[id] = page
        if (recent.size > 4) recent.remove(recent.keys.first())
    }

    fun back() {
        rememberScroll()
        cancelTimeline()
        features?.channelInfo?.close()
        readHead = null
        manuallyUnread = false
        openPositionKnown = false
        val previous = current.selected
        val timeline = current.timeline
        if (!current.contextView && previous != null &&
            current.directory.channels.any { it.id == previous.id }) {
            retainPage(previous.id, timeline)
        }
        visiblePages = IntRange.EMPTY
        current = current.copy(
            selected = null, timeline = Timeline(), timelineSync = SyncState(),
            loadingOlder = false, olderFailed = false, historySync = SyncState(), focusPost = null, contextView = false,
            unreadStart = null, openingPosition = null, unreadWindow = null, locatingUnread = false, unreadIssue = false, readFailed = false,
        )
        warmRecent()
    }

    fun visibleHistory(pages: IntRange) {
        if (visiblePages == pages || current.selected == null || current.contextView || current.unreadWindow != null) return
        visiblePages = pages
        history?.cancel()
        current = current.copy(historySync = SyncState())
        if (!current.timelineSync.refreshing) refreshHistory()
    }

    private fun refreshHistory() {
        val id = current.selected?.id ?: return
        if (visiblePages.isEmpty() || history?.isActive == true || polling?.isActive != true) return
        current = current.copy(historySync = SyncState(refreshing = true))
        history = scope.launch {
            // Avoid issuing requests for pages passed during a fling.
            delay(300)
            for (index in visiblePages) {
                val posts = current.timeline.posts
                val start = index * POSTS_PER_PAGE
                if (start !in 1..posts.lastIndex) continue
                val anchor = posts[start - 1].id
                try {
                    val page = withContext(io) { source.posts(id, anchor) }
                    val updated = local {
                        revalidatePage(id, page, anchor)
                        timeline(id)
                    }
                    current = current.copy(timeline = updated)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    val issue = classify(e) ?: return@launch
                    if (e is ChatHttpException && e.status == 403) {
                        denied(id)
                    } else {
                        // A deleted pagination anchor is not a channel access denial.
                        val status = if (issue == SyncIssue.NoAccess) SyncIssue.Server else issue
                        current = current.copy(historySync = SyncState(issue = status))
                    }
                    return@launch
                }
            }
            current = current.copy(historySync = SyncState())
        }
    }

    fun loadOlder() {
        val id = current.selected?.id ?: return
        val window = current.unreadWindow
        val cursor = current.displayed.before ?: return
        if (older?.isActive == true || current.locatingUnread || current.contextView || polling?.isActive != true) return
        current = current.copy(loadingOlder = true, olderFailed = false)
        older = scope.launch {
            if (window == null) fetchPage(id, cursor) else fetchOlderUnread(id, cursor)
        }
    }

    // The unread range is not contiguous with the latest Room page yet. Its older
    // cursor belongs exclusively to this range until continueUnread finds an overlap.
    private suspend fun fetchOlderUnread(id: String, cursor: String) {
        try {
            val page = withContext(io) { source.posts(id, cursor) }
            val window = current.unreadWindow ?: return
            if (page.before != null && (page.before == cursor || window.posts.any { it.id == page.before })) {
                throw IOException("History cursor did not advance")
            }
            val posts = (window.posts + page.posts.filterNot { it.deleted }).distinctBy { it.id }
            current = current.copy(unreadWindow = window.copy(posts = posts, before = page.before),
                loadingOlder = false, olderFailed = false)
            profiles?.cancel()
            profiles = scope.launch {
                resolve(posts.map { it.userId }.distinct() - window.names.keys - current.directory.names.keys)
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (classify(error) == null) return
            if (error is ChatHttpException && error.status == 403) denied(id)
            else current = current.copy(loadingOlder = false, olderFailed = true)
        }
    }

    // Only run while the foreground directory is idle. Do not open a chat, resolve
    // avatars, or send read receipts in order to warm its first page.
    private fun warmRecent() {
        val media = features?.media ?: return
        if (polling?.isActive != true || warming?.isActive == true || current.selected != null) return
        val owner = current.directory.selfId
        warming = scope.launch {
            delay(1_500)
            for ((id) in visits.visits.value.take(2)) {
                if (current.selected != null || current.directory.selfId != owner) break
                val channel = current.directory.channels.firstOrNull { it.id == id } ?: continue
                val now = System.currentTimeMillis()
                if (now - (attempted[id] ?: 0) in 0L..45_000L) continue
                try {
                    if (!media.canWarmChats()) break
                    attempted[id] = now
                    val cached = recent[id] ?: local { smallTimeline(id, warmLimit) } ?: continue
                    if (cached.fetchedAt > 0 && channel.updatedAt <= cached.fetchedAt) {
                        if (id !in recent) retainPage(id, cached)
                        continue
                    }
                    val page = withContext(io) { source.posts(id, null) }
                    if (current.directory.selfId != owner || visits.visits.value.none { it.channel == id } ||
                        current.directory.channels.none { it.id == id }) continue
                    // A gap in the most recent page must not evict a saved, older
                    // reading position until the user actually opens the channel.
                    if (page.before != null && cached.posts.isNotEmpty() && cached.posts.none { it.id == page.before }) continue
                    val fresh = local {
                        savePage(id, page, null, now)
                        smallTimeline(id, warmLimit)
                    }
                    if (fresh == null) recent.remove(id)
                    else if (current.directory.channels.any { it.id == id }) {
                        retainPage(id, fresh)
                        features.sidebar.observe(channel, fresh)
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error is ChatHttpException && error.status == 403) denied(id)
                    else classify(error)
                    break
                }
            }
        }
    }

    private fun updateReaders(directory: Directory, online: Boolean = false) {
        visits.update(directory)
        attempted.keys.retainAll(visits.visits.value.map { it.channel }.toSet())
        if (online) warmRecent()
        postPreviews.updateDirectory(directory)
        linkHistory.retain(directory)
        features?.webDrafts?.updateDirectory(directory)
        features?.composer?.outbox?.directory(directory.channels.mapTo(hashSetOf()) { it.id }, online && !noNetwork, directory.selfId)
        features?.threads?.updateDirectory(directory)
        features?.bookmarks?.updateDirectory(directory)
        features?.search?.updateDirectory(directory)
        features?.mentions?.updateDirectory(directory)
        features?.scheduled?.updateDirectory(directory)
        features?.workspaces?.updateDirectory(directory)
        features?.feed?.updateDirectory(directory)
    }

    private suspend fun refreshActivity(ids: List<String>, stream: Long): Boolean {
        val sidebar = features?.sidebar ?: return false
        val directory = current.directory
        val rows = sidebar.activity(directory, ids) ?: return false
        if (sidebar.streamRevision != stream) return false
        val byId = rows.associate { it.channel.id to it.channel }
        val changed = directory.channels.mapNotNull { old -> byId[old.id]?.takeIf { it != old } }
        if (changed.isNotEmpty()) {
            val channels = directory.channels.map { byId[it.id] ?: it }
                .sortedWith(compareByDescending<ChatChannel> { it.updatedAt }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
                    .thenBy { it.id })
            val saved = local {
                if (this is RoomChatCache) saveActivity(directory.selfId, changed)
                else {
                    replaceDirectory(directory.copy(channels = channels))
                    true
                }
            }
            if (!saved) return false
            val updated = current.directory.copy(channels = channels)
            current = current.copy(directory = updated, selected = byId[current.selected?.id] ?: current.selected)
            updateReaders(updated, online = true)
        }
        return sidebar.applyActivity(current.directory, rows, stream)
    }

    private fun refreshDirectory(
        includeFolders: Boolean = true, quiet: Boolean = false, targets: List<String> = emptyList(),
    ) {
        // Manual refresh and reconnect must not be swallowed by a targeted request.
        if (directoryJob?.isActive == true) {
            if (!partialDirectory || targets.isNotEmpty()) return
            directoryJob?.cancel()
        }
        partialDirectory = targets.isNotEmpty() && !includeFolders && current.directorySync.issue == null
        if (!quiet) current = current.copy(directorySync = SyncState(refreshing = true))
        directoryJob = scope.launch {
            try {
                if (current.directory.fetchedAt == 0L) {
                    val cached = local { directory() }
                    val progress = local { positions().associateBy { it.channelId } }
                    current = current.copy(directory = cached, positions = progress)
                    if (cached.selfId.isNotEmpty()) {
                        features?.sidebar?.restore(cached)
                        updateReaders(cached)
                    }
                }
                val stream = features?.sidebar?.streamRevision?.takeIf { current.connected }
                if (partialDirectory && stream != null && refreshActivity(targets, stream)) return@launch
                partialDirectory = false
                val fresh = withContext(io) { source.directory() }
                val updated = local {
                    replaceDirectory(fresh)
                    directory().copy(banners = fresh.banners)
                }
                val selected = current.selected
                val retained = selected?.let { updated.channels.firstOrNull { row -> row.id == it.id } }
                val removed = selected != null && retained == null
                if (removed) back()
                val available = updated.channels.mapTo(mutableSetOf()) { it.id }
                val keep = if (current.directory.selfId != updated.selfId) emptySet() else available
                recent.keys.retainAll(keep)
                if (current.directory.selfId != updated.selfId) features?.composer?.retain(emptySet())
                features?.composer?.retain(available)
                features?.attachments?.retain(keep)
                (receipt.keys - keep).forEach(::cancelRead)
                current = current.copy(
                    directory = updated, selected = retained,
                    failedReads = current.failedReads.intersect(keep),
                    positions = current.positions.filterKeys { it in keep },
                    directorySync = SyncState(issue = if (removed) SyncIssue.NoAccess else null),
                )
                if (stream != null) features?.sidebar?.baseline(updated, stream)
                features?.sidebar?.refresh(updated, includeFolders)
                features?.channelInfo?.directory(updated)
                updateReaders(updated, online = true)
                // Make every row clickable before looking up any optional display names.
                peers?.cancel()
                peers = scope.launch {
                    val missing = updated.channels.mapNotNull { it.peerId }.distinct() - updated.names.keys
                    resolve(missing)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val issue = classify(e) ?: return@launch
                current = current.copy(directorySync = SyncState(issue = issue))
            }
        }
    }

    private fun refreshPosts(id: String, readCache: Boolean = false) {
        if (latest?.isActive == true) return
        if (current.contextView && current.timeline.posts.none { it.id == current.focusPost }) return
        current = current.copy(timelineSync = SyncState(refreshing = true))
        latest = scope.launch {
            if (current.contextView) refreshOriginal(id) else fetchPage(id, null, readCache)
        }
    }

    private suspend fun fetchPage(id: String, cursor: String?, readCache: Boolean = false) {
        try {
            if (readCache) {
                val saved = local { timeline(id) }
                visits.awaitInitialRead()
                current = current.copy(timeline = saved)
            }
            val generation = postPreviews.generation
            val page = withContext(io) { source.posts(id, cursor) }
            postPreviews.seed(page.posts, generation)
            features?.composer?.outbox?.let { box -> page.receipts.forEach(box::confirm) }
            val updated = local {
                savePage(id, page, cursor, System.currentTimeMillis())
                timeline(id)
            }
            current.selected?.takeIf { it.id == id }?.let { features?.sidebar?.observe(it, updated) }
            current = if (cursor == null) {
                current.copy(timeline = updated, timelineSync = SyncState())
            } else {
                current.copy(timeline = updated, loadingOlder = false, olderFailed = false)
            }
            if (cursor == null) {
                locateUnread()
                if (current.unreadWindow == null) refreshHistory()
            }
            profiles?.cancel()
            profiles = scope.launch {
                val missing = updated.posts.map { it.userId }.filter(String::isNotEmpty).distinct() -
                    updated.names.keys - current.directory.names.keys
                resolve(missing)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val issue = classify(e) ?: return
            if (cursor != null && cursor != current.timeline.before) {
                current = current.copy(loadingOlder = false, olderFailed = false)
            } else if (cursor != null && e is ChatHttpException && e.status == 404) {
                // A missing history anchor does not mean access to the channel was revoked.
                current = current.copy(loadingOlder = false, olderFailed = true)
                refreshPosts(id)
            } else if (issue == SyncIssue.NoAccess) {
                denied(id)
            } else if (cursor == null) {
                current = current.copy(timelineSync = SyncState(issue = issue))
            } else {
                current = current.copy(loadingOlder = false, olderFailed = true)
            }
        }
    }

    suspend fun deletePost(post: ChatPost): Boolean {
        val api = features?.api ?: return false
        val edits = features.edits ?: return false
        val me = current.directory.selfId
        if (!edits.allowed(post, me) || current.directory.channels.none { it.id == post.channelId }) return false
        try {
            withContext(io) {
                edits.original(post, me)
                val response = org.json.JSONObject(api.delete("/posts/${post.id}"))
                if (response.optString("status") != "OK") throw IOException("Deletion not confirmed")
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is ChatHttpException && error.status == 401) expired()
            return false
        }
        if (current.directory.selfId != me) return false
        val channel = post.channelId
        postPreviews.invalidate(post.id, deleted = true)
        linkHistory.invalidate(channel, post.id)
        latest?.takeIf { current.selected?.id == channel }?.cancel()
        fun Timeline.withoutPost() = copy(posts = posts.filterNot { it.id == post.id })
        recent.remove(channel)
        if (current.selected?.id == channel) {
            if (current.focusPost == post.id) back()
            else current = current.copy(timeline = current.timeline.withoutPost(),
                unreadWindow = current.unreadWindow?.withoutPost(), timelineSync = SyncState())
        }
        features.threads.updateText(channel, post.id, "", post.rootId, removed = true)
        highlights.hide(post.id)
        if (features.threads.state.value.rootId == post.id) features.threads.close() else features.threads.refresh()
        features.bookmarks?.hidePost(post.id)
        features.search?.hidePost(post.id)
        features.mentions?.hidePost(post.id)
        features.feed?.onChange(LiveEvent.Change(channel, posts = true, postChange = FeedPostChange(post.id, me, true, false)))
        try {
            local { (this as? RoomChatCache)?.clearPost(channel, post.id) }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            notices.tryEmit(Notice.EditedOffline)
        }
        if (current.selected?.id == channel) refreshPosts(channel)
        return true
    }

    private fun edited(post: ChatPost, text: String, attachments: ChatPost?) {
        val channel = post.channelId
        if (current.directory.channels.none { it.id == channel }) return
        postPreviews.invalidate(post.id, deleted = false)
        linkHistory.invalidate(channel, post.id)
        fun Timeline.updated() = copy(posts = posts.map {
            if (it.id == post.id && it.channelId == channel && !it.deleted) it.applyEdit(text, attachments) else it
        })
        recent[channel]?.let { recent[channel] = it.updated() }
        if (current.selected?.id == channel) {
            current = current.copy(timeline = current.timeline.updated(), unreadWindow = current.unreadWindow?.updated())
        }
        features?.threads?.updateText(channel, post.id, text, post.rootId, attachments = attachments)
        features?.bookmarks?.updateText(channel, post.id, text, attachments)
        features?.search?.updateText(channel, post.id, text, attachments)
        features?.mentions?.updateText(channel, post.id, text, attachments)
        features?.feed?.updateText(channel, post.id, text, attachments)
        scope.launch {
            try {
                local {
                    if (attachments != null && this is RoomChatCache) updateAttachments(attachments)
                    else updateText(channel, post.id, text)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                notices.tryEmit(Notice.EditedOffline)
            }
        }
    }

    internal fun channelLeft(id: String) {
        if (current.directory.channels.none { it.id == id }) return
        warming?.cancel()
        removeMembership(id, null)
        features?.sidebar?.refresh(current.directory)
    }

    private fun denied(id: String) = removeMembership(id, SyncIssue.NoAccess)

    private fun removeMembership(id: String, issue: SyncIssue?) {
        cancelRead(id)
        features?.composer?.forget(id)
        features?.attachments?.forget(id)
        // A directory request started before the membership change must not restore access.
        directoryJob?.cancel()
        peers?.cancel()
        val filtered = current.directory.let { dir ->
            dir.copy(channels = dir.channels.filterNot { it.id == id }, banners = dir.banners - id)
        }
        current = current.copy(directory = filtered, positions = current.positions - id,
            directorySync = SyncState(issue = issue))
        features?.channelInfo?.directory(filtered)
        if (features?.threads?.state?.value?.channelId == id) features.threads.close()
        updateReaders(filtered)
        scope.launch {
            try {
                local { removeChannel(id) }
            } catch (failure: Exception) {
                current = current.copy(directorySync = SyncState(issue = classify(failure)))
            }
        }
        recent.remove(id)
        if (current.selected?.id == id) back()
    }

    private suspend fun resolve(ids: List<String>) {
        for (batch in ids.chunked(100)) {
            val names = try {
                withContext(io) { source.names(batch) }
            } catch (e: Exception) {
                classify(e) // Expire a revoked session even for an optional profile request.
                return
            }
            if (names.isEmpty()) continue
            try {
                local { saveNames(names) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Names are optional. Keep the resolved batch in memory even when storage is full.
            }
            val dir = current.directory
            val timeline = current.timeline
            current = current.copy(
                directory = dir.copy(names = dir.names + names),
                timeline = timeline.copy(names = timeline.names + names),
                unreadWindow = current.unreadWindow?.let { it.copy(names = it.names + names) },
            )
        }
    }

    private suspend fun <T> local(block: suspend ChatCache.() -> T): T =
        database.withLock { withContext(io) { cache.block() } }

    private fun classify(error: Exception): SyncIssue? = when (error) {
        is CancellationException -> throw error
        is ChatHttpException -> when (error.status) {
            401 -> { expired(); null }
            403, 404 -> SyncIssue.NoAccess
            else -> SyncIssue.Server
        }
        is IOException -> SyncIssue.Offline
        is org.json.JSONException -> SyncIssue.Server
        else -> SyncIssue.Storage
    }
}
