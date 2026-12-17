package dev.mmalt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalChannelManager = staticCompositionLocalOf<ChannelManager?> { null }

internal sealed interface ChannelPanel {
    data class Info(val id: String) : ChannelPanel
    data class Browse(val team: String) : ChannelPanel
    data class Folders(val team: String, val channelId: String?) : ChannelPanel
}

internal enum class ChannelNotice { Saved, Denied, Conflict, DetailsConflict, Failed, Duplicate, Reload, Left }

// One session owns all edits. Closing a dialog never retries a write or cancels the confirmation.
internal class ChannelManager(
    private val scope: CoroutineScope,
    api: AccountApi,
    private val sidebar: SidebarReader,
    private val expire: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val remote = ChannelManagementApi(api)
    private val notices = MutableSharedFlow<ChannelNotice>(extraBufferCapacity = 4)
    val feedback = notices.asSharedFlow()
    private val changed = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val detailsChanged = changed.asSharedFlow()
    private val departures = MutableSharedFlow<String>()
    val left = departures.asSharedFlow()
    val state = sidebar.state
    private var directory = Directory()
    private var navigation: Job? = null
    var team by mutableStateOf<String?>(null)
        private set
    var panel by mutableStateOf<ChannelPanel?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var membershipRevision by mutableIntStateOf(0)
        private set
    var leaving by mutableStateOf<ChatChannel?>(null)
        private set

    fun bind(value: Directory, selected: String?) {
        if (value.selfId != directory.selfId) close()
        directory = value
        leaving?.let { if (!canLeaveNow(it)) cancelLeave() }
        team = selected ?: value.workspaces().firstOrNull()?.id
        val valid = when (val current = panel) {
            is ChannelPanel.Info -> value.channels.any { it.id == current.id }
            is ChannelPanel.Browse -> current.team == team
            is ChannelPanel.Folders -> current.team == team &&
                (current.channelId == null || value.channels.any { it.id == current.channelId })
            null -> true
        }
        if (!valid) close()
    }

    fun info(id: String) { panel = ChannelPanel.Info(id) }
    fun browse() { team?.let { panel = ChannelPanel.Browse(it) } }
    fun folders(channelId: String? = null) { team?.let { panel = ChannelPanel.Folders(it, channelId) } }
    fun close() {
        panel = null
        cancelLeave()
        // Cancel only the wait for the refreshed directory, never an in-flight membership write.
        navigation?.cancel()
    }

    suspend fun <T> load(read: suspend ChannelManagementApi.() -> T): T {
        try {
            return withContext(io) { remote.read() }
        } catch (e: ChatHttpException) {
            currentCoroutineContext().ensureActive()
            if (e.status == 401) expire()
            throw e
        }
    }

    fun refreshFolders() = sidebar.refresh(directory)

    private fun submit(
        success: ChannelNotice? = ChannelNotice.Saved,
        action: suspend (user: String) -> Unit,
    ) {
        val user = directory.selfId
        if (busy || user.isBlank()) return
        busy = true
        scope.launch {
            try {
                action(user)
                if (success != null && directory.selfId == user) notices.tryEmit(success)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (directory.selfId != user) return@launch
                val notice = when {
                    error is ChatHttpException && error.status == 401 -> return@launch expire()
                    error is ChatHttpException && error.status == 403 -> ChannelNotice.Denied
                    error is FolderConflict -> ChannelNotice.Conflict
                    error is ChannelDetailsConflict -> ChannelNotice.DetailsConflict
                    error is FolderNameTaken -> ChannelNotice.Duplicate
                    else -> ChannelNotice.Failed
                }
                notices.tryEmit(notice)
                if (notice != ChannelNotice.Duplicate) sidebar.refresh(directory)
            } finally {
                busy = false
            }
        }
    }

    fun saveDescription(before: ChannelDescription, after: ChannelDescription, done: (ChannelDescription) -> Unit) {
        val current = panel as? ChannelPanel.Info ?: return
        val channel = directory.channels.firstOrNull { it.id == current.id && it.hasDescription } ?: return
        if (channel.id != before.id || after.id != before.id || before == after || !after.valid()) return
        submit { user ->
            val saved = withContext(io) { remote.updateDescription(channel, before, after) }
            if (directory.selfId == user && directory.channels.any { it.id == channel.id }) {
                changed.tryEmit(channel.id)
                if (panel === current) done(saved)
            }
        }
    }

    private fun editFolders(
        targetTeam: String, complete: () -> Unit,
        change: suspend ChannelManagementApi.(String) -> List<SidebarFolder>,
    ) {
        if (targetTeam != team) return
        val current = panel
        submit { user ->
            val rows = withContext(io) { remote.change(user) }
            if (directory.selfId == user && directory.channels.any { it.teamId == targetTeam }) {
                sidebar.confirmedFolders(user, targetTeam, rows)
                if (current === panel) complete()
            }
        }
    }

    fun move(channel: ChatChannel, folder: SidebarFolder, fromFavorites: Boolean = false) {
        if (directory.channels.none { it.id == channel.id }) return
        editFolders(folder.teamId, { close() }) { user ->
            move(folder.teamId, user, channel, folder, fromFavorites)
        }
    }

    fun save(targetTeam: String, folder: SidebarFolder?, title: String, sort: FolderSort, done: () -> Unit) =
        editFolders(targetTeam, done) { save(targetTeam, it, folder, title, sort) }

    fun remove(folder: SidebarFolder, done: () -> Unit) =
        editFolders(folder.teamId, done) { remove(folder.teamId, it, folder) }

    fun reorderFolders(targetTeam: String, before: List<SidebarFolder>, order: List<String>, done: () -> Unit) {
        if (panel != ChannelPanel.Folders(targetTeam, null)) return
        editFolders(targetTeam, done) { reorder(targetTeam, it, before, order) }
    }

    fun reorderChats(folder: SidebarFolder, order: List<String>, done: () -> Unit) {
        if (panel != ChannelPanel.Folders(folder.teamId, null)) return
        val available = directory.channels.filter { folder.supports(it) }.mapTo(hashSetOf()) { it.id }
        if (!available.containsAll(order)) {
            notices.tryEmit(ChannelNotice.Conflict)
            return
        }
        editFolders(folder.teamId, done) { reorderChats(folder.teamId, it, folder, order) }
    }

    fun mute(id: String, muted: Boolean) {
        if (directory.channels.none { it.id == id }) return
        submit { user ->
            withContext(io) { remote.mute(id, user, muted) }
            if (directory.channels.any { it.id == id }) sidebar.confirmedMute(user, id, muted)
        }
    }

    fun saveNotifications(before: ChannelNotifications, levels: Map<ChannelNotifyField, String>, done: () -> Unit) {
        val current = panel as? ChannelPanel.Info ?: return
        if (current.id != before.channel || before.user != directory.selfId ||
            directory.channels.none { it.id == before.channel } || before.levels == levels) return
        submit { user ->
            val saved = withContext(io) { remote.saveNotifications(before, levels) }
            if (user == directory.selfId && directory.channels.any { it.id == saved.channel }) {
                sidebar.confirmedMute(user, saved.channel, saved.muted)
                if (panel === current) done()
            }
        }
    }

    fun changeMember(channel: ChatChannel, person: ChannelPerson, add: Boolean, done: () -> Unit) {
        val current = panel as? ChannelPanel.Info ?: return
        if (current.id != channel.id || person.id == directory.selfId || !channel.hasDescription ||
            !add && !channel.canLeave || directory.channels.none {
                it.id == channel.id && it.kind == channel.kind && it.teamId == channel.teamId &&
                    it.title == channel.title && it.slug == channel.slug
            }) return
        submit { user ->
            withContext(io) { remote.changeMember(channel, user, person.id, add) }
            // The user may have switched tabs, or closed and reopened the same channel,
            // before the server acknowledged the write. Refresh any active copy of its list.
            if (user == directory.selfId && (panel as? ChannelPanel.Info)?.id == channel.id) {
                membershipRevision++
                if (panel === current) done()
            }
        }
    }

    fun join(id: String, open: suspend (String) -> Boolean) = select(id, true, open)

    private fun canLeaveNow(channel: ChatChannel) = threadIdPattern.matches(directory.selfId) &&
        channel.canLeave && directory.channels.any {
            it.id == channel.id && it.teamId == channel.teamId && it.kind == channel.kind &&
                it.slug == channel.slug && it.title == channel.title
        }

    fun requestLeave(channel: ChatChannel) {
        if (!busy && leaving == null && canLeaveNow(channel)) leaving = channel
    }

    fun cancelLeave() { leaving = null }

    fun confirmLeave() {
        val channel = leaving ?: return
        cancelLeave()
        submit(success = null) { user ->
            if (directory.selfId != user || !canLeaveNow(channel)) return@submit
            withContext(io) { remote.leave(channel, user) }
            if (directory.selfId == user) {
                if ((panel as? ChannelPanel.Info)?.id == channel.id) close()
                departures.emit(channel.id)
                notices.tryEmit(ChannelNotice.Left)
            }
        }
    }

    fun openExisting(id: String, open: suspend (String) -> Boolean) = select(id, false, open)

    private fun select(id: String, confirmedJoin: Boolean, open: suspend (String) -> Boolean) {
        val current = panel as? ChannelPanel.Browse ?: return
        submit(success = null) { user ->
            if (confirmedJoin && directory.channels.none { it.id == id }) withContext(io) { remote.join(id, user) }
            if (panel === current && directory.selfId == user) {
                navigation = currentCoroutineContext().job
                val opened = try { open(id) } finally { navigation = null }
                if (panel === current) close()
                if (!opened) notices.tryEmit(ChannelNotice.Reload)
            }
        }
    }
}
