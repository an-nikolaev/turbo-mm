package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

// One reader per login. REST calls run in the background, serialized to use at most one host slot.
internal class ReactionFeed(
    private val scope: CoroutineScope,
    http: ChatHttp,
    private val cache: FeatureCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val api = ReactionFeedApi(http)
    private val profiles = ChatApi(http)
    private val network = Mutex()
    private val changes = MutableStateFlow(ReactionFeedState())
    val state = changes.asStateFlow()
    private var current: ReactionFeedState
        get() = changes.value
        set(value) { changes.value = value }
    private var directory = Directory()
    private var allowed = emptySet<String>()
    private var active = false
    private var visible = false
    var position = 0 to 0
    private var restoring: Job? = null
    private var search: Job? = null
    private var batch: Job? = null
    private var actors: Job? = null
    private var lastAttempt = 0L
    private var lastBatch = 0L
    private var lastSearchIds = emptySet<String>()
    private val writes = Mutex()
    private val mine = linkedMapOf<String, ChatPost>()
    private val foreign = linkedSetOf<String>()
    private val pending = linkedMapOf<String, MutableSet<String>>()
    private var changedDuringRequest: MutableSet<String>? = null
    private val removedThreads = mutableSetOf<String>()

    fun fetchedAt(id: String) = current.entries.firstOrNull { it.post.id == id }?.fetchedAt ?: 0L

    fun updateDirectory(value: Directory) {
        if (value.selfId.isEmpty()) return
        val ids = value.channels.mapTo(hashSetOf()) { it.id }
        directory = value
        if (ids != allowed) {
            allowed = ids
            mine.values.removeAll { it.channelId !in allowed }
            val retained = current.entries.filter { it.post.channelId in allowed }
            if (retained.size != current.entries.size) publish(retained)
        }
        if (restoring == null) restoring = scope.launch {
            val saved = try {
                withContext(io) { cache.read(FEED_KEY)?.let { decodeFeed(it, value.selfId, ids) } }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
            if (saved != null) {
                val retained = saved.entries.filter { it.post.channelId in allowed }
                val actors = retained.mapTo(hashSetOf()) { it.actor }
                current = saved.copy(entries = retained, names = saved.names.filterKeys { it in actors })
                if (retained.size != saved.entries.size) save()
                retained.forEach { rememberMine(it.post) }
            }
            if (visible) loadNames()
        }
        refresh()
    }

    fun resume() {
        active = true
        refresh()
        checkPending()
        if (visible) loadNames()
    }

    fun pause() {
        active = false
        if (search?.isActive == true) lastAttempt = 0L
        search?.cancel()
        batch?.cancel()
        actors?.cancel()
        current = current.copy(sync = current.sync.copy(refreshing = false))
    }

    fun show() {
        visible = true
        refresh(checkSaved = true)
        loadNames()
    }

    fun hide() { visible = false }

    fun refresh(force: Boolean = false, checkSaved: Boolean = false) {
        val user = directory
        if (!active || user.username.isBlank() || search?.isActive == true) return
        val interval = if (visible) 60_000L else 5 * 60_000L
        val fetchRecent = force || lastAttempt == 0L || clock() - lastAttempt !in 0 until interval ||
            checkSaved && current.sync.issue != null
        if (!fetchRecent && (!checkSaved || current.entries.none { it.post.id !in lastSearchIds })) return
        search = scope.launch {
            restoring?.join()
            // Let the channel list and open conversation start loading first on slow connections.
            if (!visible && !force) delay(1_500)
            current = current.copy(sync = SyncState(refreshing = true))
            try {
                if (fetchRecent) {
                    lastAttempt = clock()
                    lastSearchIds = network.withLock { reconcile(null) { api.recent(user.username, user.selfId) } }
                    val retained = current.entries.mapTo(hashSetOf()) { it.post.id }
                    mine.keys.retainAll(retained + lastSearchIds)
                    current = current.copy(fetchedAt = lastAttempt)
                    save()
                }
                if (visible || force) verifySaved()
                current = current.copy(sync = SyncState())
                loadNames()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) return@launch expired()
                val issue = if (e is IOException && e !is ChatHttpException) SyncIssue.Offline else SyncIssue.Server
                current = current.copy(sync = SyncState(issue = issue))
            }
        }
    }

    // A search miss can mean an older post, a deletion or a loss of access. Only a successful
    // ID lookup can remove the row. Rotate through the oldest snapshots in one bounded batch.
    private suspend fun verifySaved(): Unit = network.withLock {
        val ids = current.entries.asSequence().filter { it.post.id !in lastSearchIds }.distinctBy { it.post.id }
            .sortedBy { it.fetchedAt }.take(20).associate { it.post.id to emptySet<String>() }
        if (ids.isNotEmpty()) reconcile(ids) { api.batch(ids.keys, directory.selfId) }
    }

    fun onChange(event: LiveEvent.Change) {
        if (!active || event.channelId !in allowed) return
        val change = event.postChange
        if (change != null && change.author.isNotEmpty() && change.author != directory.selfId && !change.deleted) {
            rememberForeign(change.id)
            return
        }
        if (event.reaction == null && change?.deleted != true && change?.edited != true) return
        if (restoring?.isActive == true) scope.launch { restoring?.join(); applyChange(event) }
        else applyChange(event)
    }

    private fun applyChange(event: LiveEvent.Change) {
        if (event.channelId !in allowed) return
        event.postChange?.let { change ->
            changedDuringRequest?.add(change.id)
            if (change.deleted) {
                if (changedDuringRequest != null) removedThreads.add(change.id)
                pending.remove(change.id)
                rememberForeign(change.id)
                mine.values.removeAll { it.id == change.id || it.rootId == change.id }
                if (current.entries.any { it.post.id == change.id || it.post.rootId == change.id }) {
                    publish(current.entries.filterNot { it.post.id == change.id || it.post.rootId == change.id })
                }
            } else if (change.edited && (change.id in mine || current.entries.any { it.post.id == change.id })) {
                enqueue(change.id, null)
            }
        }
        val reaction = event.reaction ?: return
        val id = reaction.postId
        if (id in foreign || reaction.key.substringAfter(':') == directory.selfId) return
        changedDuringRequest?.add(id)
        val old = mine[id] ?: current.entries.firstOrNull { it.post.id == id }?.post
        if (old == null) {
            if (reaction.added) enqueue(id, reaction.key)
            else pending[id]?.let { if (it.remove(reaction.key) && it.isEmpty()) pending.remove(id) }
            return
        }
        if (old.channelId != event.channelId) return
        val existing = current.entries.firstOrNull { it.post.id == id && it.key == reaction.key }
        if (existing != null && reaction.at > 0 && reaction.at < existing.at) return
        if (reaction.added && existing != null && reaction.at == existing.at) return
        val post = old.copy(reactions = old.reactions.changedReaction(reaction.key, reaction.added))
        rememberMine(post)
        val kept = current.entries.filterNot { it === existing }.map {
            if (it.post.id == id) it.copy(post = post) else it
        }
        // An emoji event doesn't supply a newer copy of the message text.
        val snapshotAt = current.entries.firstOrNull { it.post.id == id }?.fetchedAt ?: clock()
        val rows = if (reaction.added) kept + ReceivedReaction(post, reaction.key, reaction.at, true, snapshotAt) else kept
        publish(rows)
        if (reaction.added) loadNames()
    }

    // Live frames identify the actor, not the post author. Avoid per-event network traffic.
    private fun enqueue(id: String, key: String?) {
        val keys = pending.getOrPut(id) { mutableSetOf() }
        if (key != null) keys.add(key)
        if (pending.size > 20) pending.remove(pending.keys.first())
        checkPending()
    }

    private fun checkPending() {
        if (!active || pending.isEmpty() || batch?.isActive == true) return
        batch = scope.launch {
            while (pending.isNotEmpty()) {
                val elapsed = clock() - lastBatch
                delay(if (elapsed in 0..30_000 && lastBatch > 0) maxOf(1_500, 30_000 - elapsed) else 1_500)
                network.withLock {
                    if (pending.isEmpty()) return@withLock
                    val requested = pending.toMap()
                    pending.clear()
                    lastBatch = clock()
                    try {
                        reconcile(requested) { api.batch(requested.keys, directory.selfId) }
                        loadNames()
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (e is ChatHttpException && e.status == 401) return@launch expired()
                        // The next recent-post check covers missed events without a retry loop.
                    }
                }
            }
        }
    }

    private suspend fun reconcile(
        requested: Map<String, Set<String>>?,
        fetch: suspend () -> List<ReactionSnapshot>,
    ): Set<String> {
        val changed = mutableSetOf<String>()
        changedDuringRequest = changed
        removedThreads.clear()
        val fetchedAt = clock()
        val snapshots = try {
            withContext(io) { fetch() }
        } finally {
            changedDuringRequest = null
        }
        val valid = snapshots.filter { it.post.channelId in allowed && it.post.id !in changed && it.post.rootId !in removedThreads }
        removedThreads.clear()
        val checked = requested?.keys?.minus(changed) ?: valid.mapTo(hashSetOf()) { it.post.id }
        val previous = current.entries.associateBy { it.id }
        // A newer search does not cover older posts outside its window.
        val checkedAt = current.entries.associate { it.post.id to it.fetchedAt }
        val entries = current.entries.filterNot { it.post.id in checked }.toMutableList()
        for ((post, times) in valid) {
            rememberMine(post)
            val liveKeys = requested?.get(post.id) ?: pending[post.id].orEmpty()
            val baseline = checkedAt[post.id] ?: current.fetchedAt
            if (requested == null && times.keys.containsAll(liveKeys)) pending.remove(post.id)
            for ((key, at) in times) {
                val old = previous["${post.id}:$key"]
                // The very first search seeds history silently. Preserve explicit reads across refreshes.
                val unread = if (old != null && at <= old.at) old.unread
                    else key in liveKeys || baseline > 0L && at > baseline
                entries.add(ReceivedReaction(post, key, at, unread, fetchedAt))
            }
        }
        if (requested != null) {
            val found = valid.mapTo(hashSetOf()) { it.post.id }
            for (id in checked - found) {
                mine.remove(id)
                rememberForeign(id)
            }
        }
        publish(entries, saveNow = requested != null)
        return checked + changed
    }

    private fun rememberForeign(id: String) {
        foreign.add(id)
        if (foreign.size > 1024) foreign.remove(foreign.first())
    }

    private fun rememberMine(post: ChatPost) {
        mine.remove(post.id)
        mine[post.id] = post
        if (mine.size > FEED_LIMIT) mine.remove(mine.keys.first())
    }

    fun updateText(channelId: String, postId: String, text: String, attachments: ChatPost? = null) {
        val post = mine[postId] ?: current.entries.firstOrNull { it.post.id == postId }?.post ?: return
        if (post.channelId != channelId) return
        changedDuringRequest?.add(postId)
        val updated = post.applyEdit(text, attachments)
        rememberMine(updated)
        publish(current.entries.map { if (it.post.id == postId) it.copy(post = updated) else it })
    }

    fun markSeen(ids: Set<String>) {
        if (current.entries.none { it.unread && it.id in ids }) return
        publish(current.entries.map { if (it.unread && it.id in ids) it.copy(unread = false) else it })
    }

    fun markAllSeen(directory: Directory, teamId: String?) {
        if (directory.selfId != this.directory.selfId || current.unread == 0) return
        val included = directory.inWorkspace(teamId).channels.mapTo(hashSetOf()) { it.id }
        markSeen(current.entries.filter { it.unread && it.post.channelId in included }.mapTo(hashSetOf()) { it.id })
    }

    private fun publish(entries: List<ReceivedReaction>, saveNow: Boolean = true) {
        val rows = entries.sortedByDescending { it.at }.distinctBy { it.id }.take(FEED_LIMIT)
        val users = rows.mapTo(hashSetOf()) { it.actor }
        val updated = current.copy(entries = rows, names = current.names.filterKeys { it in users })
        if (updated == current) return
        current = updated
        if (saveNow) save()
    }

    private fun save() {
        val snapshot = current
        val user = directory.selfId
        scope.launch {
            writes.withLock {
                if (snapshot.entries !== current.entries || snapshot.names !== current.names) return@withLock
                try {
                    withContext(io) { cache.write(FEED_KEY, snapshot.encodeFeed(user)) }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    current = current.copy(sync = current.sync.copy(issue = SyncIssue.Storage))
                }
            }
        }
    }

    private fun loadNames() {
        if (!visible || !active || actors?.isActive == true) return
        val missing = current.entries.map { it.actor }.distinct() - directory.names.keys - current.names.keys
        if (missing.isEmpty()) return
        actors = scope.launch {
            try {
                val names = network.withLock { withContext(io) { profiles.names(missing.take(100)) } }
                val retained = current.entries.mapTo(hashSetOf()) { it.actor }
                current = current.copy(names = current.names + names.filterKeys { it in retained })
                save()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) expired()
            }
        }
    }
}
