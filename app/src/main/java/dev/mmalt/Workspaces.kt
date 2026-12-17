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
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Workspace(val id: String, val name: String)

internal fun Directory.workspaces() = channels.asSequence().filter { it.teamId.isNotEmpty() }
    .distinctBy { it.teamId }
    .map { Workspace(it.teamId, it.teamName.ifBlank { it.teamSlug.ifBlank { it.teamId.take(6) } }) }
    .sortedWith(compareBy({ it.name.lowercase() }, { it.id })).toList()

internal fun Directory.inWorkspace(id: String?) = if (id == null) this else copy(
    channels = channels.filter { it.teamId == id || it.kind == ChannelKind.Group || it.kind == ChannelKind.Direct },
)

internal data class WorkspaceState(
    val teams: List<Workspace> = emptyList(),
    val selected: String? = null,
    val totals: Map<String, ChatBadge> = emptyMap(),
) {
    val current get() = teams.firstOrNull { it.id == selected }
    val threads get() = totals[selected] ?: ChatBadge()
}

// The server counts all followed threads in the requested team, including DMs.
// Never derive this badge by summing a partially paged list or adding teams together.
internal class WorkspaceReader(
    private val scope: CoroutineScope,
    private val http: ChatHttp,
    private val cache: FeatureCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val changes = MutableStateFlow(WorkspaceState())
    val state = changes.asStateFlow()
    private var account = ""
    private var request: Job? = null
    private var restore: Job? = null
    private var chosenDuringRestore = false
    private var saving: Job? = null
    private var pending = false
    private var active = false
    private val current get() = changes.value

    fun updateDirectory(directory: Directory) {
        val teams = directory.workspaces()
        if (account == directory.selfId && teams == current.teams) return
        val changed = account != directory.selfId
        if (changed) {
            account = directory.selfId
            saving?.cancel()
        }
        val ids = teams.map { it.id }
        val selected = current.selected?.takeIf { !changed && it in ids }
        changes.value = WorkspaceState(teams, selected ?: ids.firstOrNull(),
            if (changed) emptyMap() else current.totals.filterKeys { it in ids })
        // An updated team label can arrive while the local selection is still loading.
        if (!changed && restore?.isActive == true && ids.isNotEmpty()) return
        restore?.cancel()
        if (selected != null) return
        request?.cancel()
        if (ids.isEmpty()) return
        val user = account
        chosenDuringRestore = false
        restore = scope.launch {
            val saved = try {
                withContext(io) { cache.read("workspace:$user")?.let(::JSONObject) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
            if (saved != null) {
                val available = current.teams.map { it.id }
                val chosen = saved.optString("selected").takeIf { !chosenDuringRestore && it in available }
                val totals = available.mapNotNull { id ->
                    val value = saved.optJSONObject(id) ?: return@mapNotNull null
                    id to ChatBadge(value.optLong("unread").coerceAtLeast(0), value.optLong("mentions").coerceAtLeast(0))
                }.toMap()
                changes.value = current.copy(selected = chosen ?: current.selected, totals = totals + current.totals)
            }
            restore = null
            if (chosenDuringRestore) save()
            refresh()
        }
    }

    fun select(id: String) {
        if (current.teams.none { it.id == id }) return
        request?.cancel()
        changes.value = current.copy(selected = id)
        if (restore?.isActive == true) {
            chosenDuringRestore = true
            return
        }
        save()
        refresh()
    }

    private fun save() {
        val snapshot = current
        val user = account
        val previous = saving
        saving = scope.launch {
            previous?.join()
            try {
                withContext(io) {
                    val data = JSONObject().put("selected", snapshot.selected)
                    snapshot.totals.forEach { (id, badge) ->
                        data.put(id, JSONObject().put("unread", badge.unread).put("mentions", badge.mentions))
                    }
                    cache.write("workspace:$user", data.toString())
                }
            } catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
    }

    fun resume() {
        active = true
        if (restore?.isActive != true) refresh()
    }

    fun pause() {
        active = false
        request?.cancel()
    }

    fun refresh(coalesce: Boolean = false) {
        val id = current.selected ?: return
        if (!active || restore?.isActive == true || !threadIdPattern.matches(id)) return
        if (request?.isActive == true) {
            pending = true
            return
        }
        request = scope.launch {
            var wait = coalesce
            do {
                if (wait) delay(650)
                pending = false
                val badge = try {
                    withContext(io) {
                        val result = JSONObject(http.request("/users/me/teams/$id/threads?totalsOnly=true&unread=true", null))
                        ChatBadge(result.getLong("total_unread_threads").coerceAtLeast(0),
                            result.getLong("total_unread_mentions").coerceAtLeast(0))
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error is ChatHttpException && error.status == 401) expired()
                    null
                }
                if (id != current.selected || !active) return@launch
                if (badge != null && current.totals[id] != badge) {
                    changes.value = current.copy(totals = current.totals + (id to badge))
                    save()
                }
                wait = true
            } while (pending)
        }
    }
}
