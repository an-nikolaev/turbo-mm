package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException

internal enum class ScheduledIssue { Load, Unavailable, Save, Changed }
internal enum class ScheduledEvent { Created, Updated, Sending, Removed }

internal data class ScheduledState(
    val posts: List<ScheduledPost> = emptyList(),
    val loading: Boolean = false,
    val saving: Boolean = false,
    val issue: ScheduledIssue? = null,
    val fetchedAt: Long = 0L,
)

/** The list belongs to this login. Never persist responses or issue sends from refresh or live events. */
internal class ScheduledReader(
    private val scope: CoroutineScope,
    private val api: ScheduledApi,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val changes = MutableStateFlow(ScheduledState())
    val state = changes.asStateFlow()
    private var current: ScheduledState
        get() = changes.value
        set(value) { changes.value = value }
    private val events = MutableSharedFlow<ScheduledEvent>(extraBufferCapacity = 4)
    val feedback = events.asSharedFlow()
    private var self = ""
    private var channels = emptyMap<String, String>()
    private var active = false
    private var fetch: Job? = null
    private var dirty = false
    private var pendingChange: ScheduledPost? = null

    fun updateDirectory(value: Directory) {
        val teams = value.channels.associate { it.id to it.teamId }
        if (self == value.selfId && channels == teams) return
        fetch?.cancel()
        pendingChange = pendingChange?.takeIf { self == value.selfId && it.target.channelId in teams }
        current = if (self != value.selfId) ScheduledState()
            else current.copy(posts = current.posts.filter { it.target.channelId in teams }, loading = false)
        self = value.selfId
        channels = teams
        reload(pendingChange)
    }

    fun visible(show: Boolean) {
        active = show
        if (show) reload(pendingChange) else {
            fetch?.cancel()
            current = current.copy(loading = false)
        }
    }

    fun onChanged() {
        if (fetch?.isActive == true || current.saving) dirty = true else reload(pendingChange)
    }

    fun refresh() = reload(null)

    private fun reload(unconfirmed: ScheduledPost?) {
        if (!active || self.isBlank() || current.saving) return
        val user = self
        val teams = channels.values.filter(String::isNotEmpty).distinct()
        if (teams.isEmpty()) {
            current = current.copy(loading = false, issue = ScheduledIssue.Load)
            return
        }
        fetch?.cancel()
        current = current.copy(loading = true, issue = if (unconfirmed == null) null else ScheduledIssue.Save)
        fetch = scope.launch {
            do {
                dirty = false
                try {
                    val posts = withContext(io) {
                        val permits = Semaphore(2)
                        coroutineScope {
                            teams.mapIndexed { i, team -> async {
                                permits.withPermit { api.list(user, team, i == 0) }
                            } }.awaitAll().flatten().distinctBy { it.id }.sortedBy { it.at }
                        }
                    }
                    // A read replica can briefly return the old payload after a timed-out PUT.
                    // Keep actions locked until the change appears or the user explicitly refreshes.
                    val unresolved = unconfirmed != null && posts.any {
                        it.id == unconfirmed.id && it.message == unconfirmed.message && it.at == unconfirmed.at
                    }
                    if (!unresolved) pendingChange = null
                    current = current.copy(posts = posts.filter { it.target.channelId in channels },
                        fetchedAt = System.currentTimeMillis(),
                        issue = if (unresolved) ScheduledIssue.Save else null, loading = false)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    val issue = when ((e as? ChatHttpException)?.status) {
                        401 -> { expired(); return@launch }
                        400, 404, 501 -> ScheduledIssue.Unavailable
                        else -> ScheduledIssue.Load
                    }
                    current = current.copy(loading = false, issue = issue)
                }
            } while (dirty)
        }
    }

    /** Called inside the individual editor's cancellable job. A lost response only permits a GET. */
    suspend fun schedule(target: MessageTarget, draft: MessageDraft, pending: String, at: Long) {
        val user = self
        val team = channels[target.channelId] ?: throw ChatHttpException(403)
        val check = draft.scheduledAt != null
        val lookup = team.ifEmpty { channels.values.firstOrNull(String::isNotEmpty).orEmpty() }
        val post = withContext(io) {
            if (!check) {
                if (at <= System.currentTimeMillis()) throw ChatHttpException(400)
                api.create(user, target, draft, pending, at)
            } else {
                api.list(user, lookup, team.isEmpty()).firstOrNull {
                    it.id == pending && it.target == target && it.at == at && it.message == draft.text &&
                        it.fileIds == draft.fileIds && it.error.isEmpty()
                } ?: throw IOException("Schedule unconfirmed")
            }
        }
        if (user != self || target.channelId !in channels) return
        upsert(post)
        events.tryEmit(ScheduledEvent.Created)
        onChanged()
    }

    private fun upsert(post: ScheduledPost) {
        current = current.copy(posts = (current.posts.filterNot { it.id == post.id } + post).sortedBy { it.at })
    }

    fun save(post: ScheduledPost, text: String, at: Long, sendNow: Boolean = false) {
        mutate(post, if (sendNow) ScheduledEvent.Sending else ScheduledEvent.Updated) { user ->
            if (!sendNow && at <= System.currentTimeMillis()) throw ChatHttpException(400)
            // Move this same server record to 'now'. A delete followed by a normal post can lose
            // the message or duplicate it when a request times out or a worker races the client.
            // HTTP calls time out after 15s. Mattermost rejects timestamps over 5s in the past.
            api.update(user, post, text, if (sendNow) System.currentTimeMillis() + 10_000 else at)
        }
    }

    fun remove(post: ScheduledPost) = mutate(post, ScheduledEvent.Removed) { user ->
        api.remove(user, post)
        null
    }

    private fun mutate(post: ScheduledPost, event: ScheduledEvent, action: suspend (String) -> ScheduledPost?) {
        if (current.saving || current.loading || current.issue != null) return
        if (post.target.channelId !in channels || post !in current.posts) {
            current = current.copy(issue = ScheduledIssue.Changed)
            return
        }
        val user = self
        fetch?.cancel()
        current = current.copy(saving = true, loading = false, issue = null)
        scope.launch {
            try {
                val updated = withContext(io) { action(user) }
                if (user != self) return@launch
                if (updated != null && post.target.channelId in channels) upsert(updated)
                else current = current.copy(posts = current.posts.filterNot { it.id == post.id })
                current = current.copy(saving = false)
                events.tryEmit(event)
                if (dirty) refresh()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (user != self) return@launch
                if (e is ChatHttpException && e.status == 401) return@launch expired()
                current = current.copy(saving = false, issue = ScheduledIssue.Save)
                // Never replay an ambiguous write. A refresh also absorbs events received while saving.
                pendingChange = post
                reload(post)
            }
        }
    }
}
