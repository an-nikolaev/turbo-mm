package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

internal data class ChatPreview(
    val timeline: Timeline = Timeline(),
    val cached: Boolean = true,
    val loading: Boolean = true,
    val denied: Boolean = false,
)

internal fun Timeline.unreadPreview(channel: String, after: Long, includeReplies: Boolean): Timeline {
    val hidden = posts.filter { it.deleted || it.caption == PostCaption.Disappearing }.mapTo(hashSetOf()) { it.id }
    return copy(posts = posts.asSequence().filter {
        it.channelId == channel && it.createdAt > after && !it.membership && it.id !in hidden &&
            it.rootId !in hidden && (includeReplies || !it.reply)
    }.take(3).toList().asReversed())
}

internal data class ActivitySnapshot(
    val direct: Timeline = Timeline(),
    val threads: ThreadPage? = null,
    val sync: SyncState = SyncState(),
)

// Owned by the login. Neither preview path can select a conversation or submit a read receipt.
internal class ChatHighlights(
    private val source: ChatSource,
    private val cache: ChatCache,
    private val threads: ThreadReader?,
    private val io: CoroutineDispatcher,
    private val expired: () -> Unit,
) {
    private val deletions = MutableStateFlow(emptySet<String>())
    val hidden = deletions.asStateFlow()

    fun hide(id: String) {
        deletions.value = deletions.value + id
    }

    private suspend fun cached(owner: String, channel: String? = null): Timeline {
        return try {
            withContext(io) { (cache as? RoomChatCache)?.highlights(owner, channel) ?: Timeline() }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            Timeline()
        }
    }

    fun preview(directory: Directory, channel: ChatChannel, after: Long, replies: Boolean) = flow {
        val local = cached(directory.selfId, channel.id).unreadPreview(channel.id, after, replies)
        val stale = local.posts.isEmpty() || local.posts.last().createdAt < channel.updatedAt
        emit(ChatPreview(local, loading = stale))
        if (!stale) return@flow
        // A quick series of skips should not start one request per card.
        delay(350)
        val fresh = try {
            withContext(io) {
                val page = source.posts(channel.id, null)
                Timeline(page.posts, names = local.names).unreadPreview(channel.id, after, replies)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            when ((e as? ChatHttpException)?.status) {
                401 -> expired()
                403, 404 -> emit(ChatPreview(loading = false, denied = true))
                else -> emit(ChatPreview(local, loading = false))
            }
            return@flow
        }
        val visible = ChatPreview(fresh, cached = false, loading = false)
        emit(visible)
        // Resolve all unknown authors in one optional batch, only for a card still on screen.
        val ids = fresh.posts.map { it.userId }.distinct() - local.names.keys - directory.names.keys - directory.selfId
        if (ids.isEmpty()) return@flow
        delay(350)
        val names = try {
            withContext(io) { source.names(ids) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChatHttpException && e.status == 401) expired()
            return@flow
        }
        emit(visible.copy(timeline = fresh.copy(names = fresh.names + names)))
    }

    private data class Saved(val owner: String, val team: String?, val snapshot: ActivitySnapshot)
    private var previous: Saved? = null

    fun lastActivity(owner: String, team: String?) =
        previous?.takeIf { it.owner == owner && it.team == team }?.snapshot

    fun activity(owner: String, team: String?, force: Boolean) = flow {
        val direct = cached(owner)
        val last = lastActivity(owner, team)
        val saved = if (last != null) last.threads else try {
            threads?.activityPage(team, cached = true)?.let { it.copy(rows = it.rows.take(40)) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        val loading = force || saved == null || System.currentTimeMillis() - saved.fetchedAt !in 0L..59_999L
        val local = ActivitySnapshot(direct, saved, SyncState(refreshing = loading))
        previous = Saved(owner, team, local)
        emit(local)
        if (!loading) return@flow
        val result = try {
            val fresh = threads?.activityPage(team, cached = false)
            ActivitySnapshot(direct, fresh?.copy(names = saved?.names.orEmpty() + fresh.names))
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            when ((e as? ChatHttpException)?.status) {
                401 -> { expired(); return@flow }
                403, 404 -> ActivitySnapshot(direct, sync = SyncState(issue = SyncIssue.NoAccess))
                else -> ActivitySnapshot(direct, saved, SyncState(issue = SyncIssue.Server))
            }
        }
        previous = Saved(owner, team, result)
        emit(result)
    }
}
