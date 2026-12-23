package dev.mmalt

import android.widget.Toast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ReaderScreen(reader: ChatController, state: ChatState, signOut: () -> Unit) {
    val features = checkNotNull(reader.features)
    val folders by features.sidebar.state.collectAsStateWithLifecycle()
    val threads = features.threads
    val thread by threads.state.collectAsStateWithLifecycle()
    val bookmarks = features.bookmarks
    val search = features.search
    val feed = features.feed
    val workspace = features.workspaces?.state?.collectAsStateWithLifecycle()?.value ?: WorkspaceState()
    val received = feed?.state?.collectAsStateWithLifecycle()?.value
    val reactionCount = remember(received, workspace.selected, state.directory.channels) {
        received?.unread(state.directory, workspace.selected) ?: 0
    }
    val scheduled = features.scheduled
    val info = features.channelInfo?.state?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(threads, workspace.selected) { threads.syncListTeam(workspace.selected) }
    var showDrafts by rememberSaveable { mutableStateOf(false) }
    var scheduledTab by rememberSaveable { mutableStateOf(false) }
    val draftScreen = showDrafts && !thread.visible && state.selected == null
    var showFeed by rememberSaveable { mutableStateOf(false) }
    var extra by rememberSaveable(reader) { mutableStateOf<HomeShortcut?>(null) }
    val feedScreen = showFeed && feed != null && !thread.visible && state.selected == null
    val mentions = features.mentions
    val hasTabs = search != null && bookmarks != null && mentions != null
    var tab by rememberSaveable(reader) { mutableStateOf(MainTab.Chats) }
    val tabStates = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    val atRoot = state.selected == null && !thread.visible && !draftScreen && !feedScreen && extra == null
    fun closeExtra() {
        extra?.let { tabStates.removeState(it.tag) }
        extra = null
    }
    val active = !thread.visible && (state.selected != null || atRoot && tab == MainTab.Chats)
    fun selectTab(destination: MainTab) {
        if (destination == tab) return
        focus.clearFocus(force = true)
        tab = destination
    }
    val selected = state.selected?.id
    val motion = remember(reader) { ReaderMotion() }
    fun destination(channel: String?, detail: ThreadState): ReaderPage = when {
        detail.visible -> detail.rootId?.let { ReaderPage.Thread(it) } ?: ReaderPage.Section(HomeShortcut.Threads)
        channel != null -> ReaderPage.Chat(channel)
        showDrafts -> ReaderPage.Section(HomeShortcut.Drafts)
        showFeed && feed != null -> ReaderPage.Section(HomeShortcut.Reactions)
        else -> extra?.let { ReaderPage.Section(it) } ?: ReaderPage.Tab(tab)
    }
    fun returning() {
        motion.returningTo(destination(reader.state.value.selected?.id, threads.state.value))
    }
    val counted = remember(folders, state.directory.channels) { folders.forList(state.directory) }
    val rawBadges = remember(counted.badges, state.pendingReads) {
        if (state.pendingReads.isEmpty()) counted.badges else counted.badges - state.pendingReads.keys
    }
    val badge = rawBadges[selected]
    // The list stays composed behind the conversation. Don't recompute its badges on each scroll frame.
    val visibleFolders = if (selected != null) counted else {
        remember(counted, folders.badges, state.positions, state.pendingReads, state.failedReads) {
            counted.withProgress(state.positions, state.pendingReads, state.failedReads, raw = folders.badges)
        }
    }
    val follow = rememberChatNavigation(reader, selected, state.focusPost, thread)
    val links = reader.linkHistory
    LaunchedEffect(reader, selected, state.focusPost, thread.rootId, thread.focusReply) {
        links.reconcile(reader.state.value, threads.state.value)
    }
    val postActions = remember(reader) { PostActions(reader) }
    val context = LocalContext.current
    val ui = LocalStrings.current
    LaunchedEffect(bookmarks, ui) {
        bookmarks?.feedback?.collect { Toast.makeText(context, it.text(ui), Toast.LENGTH_SHORT).show() }
    }
    LaunchedEffect(reader, ui) {
        reader.feedback.collect { Toast.makeText(context, it.text(ui), Toast.LENGTH_SHORT).show() }
    }
    LaunchedEffect(reader, state.selected, badge, state.contextView, state.timeline) {
        if (state.selected != null && badge != null && !state.contextView) {
            features.sidebar.observe(state.selected, state.timeline)
            reader.initialBadge(state.selected.id, badge)
        }
    }
    fun openResult(post: ChatPost, fetchedAt: Long, names: Map<String, String> = state.directory.names) {
        if (post.rootId.isEmpty()) reader.original(post, names, fetchedAt)
        else threads.openFromTimeline(post.channelId, post.rootId,
            Timeline(listOf(post), fetchedAt, names = names), focusReply = post.id)
    }
    CompositionLocalProvider(LocalMedia provides features.media, LocalUsername provides state.directory.username,
        LocalNoticeEditors provides (LocalNoticeEditors.current ?: remember(reader) { androidx.compose.runtime.mutableIntStateOf(0) }),
        LocalCustomEmoji provides (features.emojis?.index?.collectAsStateWithLifecycle()?.value ?: CustomEmojiIndex.Empty),
        LocalBookmarks provides bookmarks, LocalThreadReader provides threads,
        LocalPeople provides features.people, LocalChannelManager provides features.channels,
        LocalPrioritySupport provides remember(features) { features.api?.let { features.media::supportsPriority } },
        LocalWebDrafts provides features.webDrafts,
        LocalTodos provides rememberTodos(reader, state.directory.selfId),
        LocalPostPreviews provides reader.postPreviews,
        LocalPostLinkHistory provides links,
        LocalRecentChats provides reader.visits,
        LocalBotActions provides reader.botActions, LocalBotDirectory provides state.directory,
        LocalSentAlbums provides features.composer?.sentAlbums?.collectAsStateWithLifecycle(),
        LocalGallery provides {
            if (thread.visible) listOfNotNull(thread.root) + thread.replies
            else state.displayed.posts.asReversed()
        },
        LocalChatLink provides follow, LocalPostActions provides postActions,
        LocalScheduled provides scheduled, LocalAttachments provides features.attachments,
        LocalComposer provides features.composer, LocalReactions provides features.reactions,
        LocalReactorNames provides (if (thread.visible) thread.names else state.displayed.names),
        LocalReactionUser provides state.directory.selfId) {
        scheduled?.let { ScheduledFeedback(it) }
        BotResponseHost(reader.botActions, state.directory, if (thread.visible) thread.channelId else selected)
        PostToolHost(postActions.tools, state.directory)
        TodoHost(state.directory)
        PeopleHost(state.directory, workspace.selected, reader::openById)
        ChannelManagementHost(state.directory, workspace.selected, onJoin = reader::openById)
        NoticeTap(reader, tab, showFeed, showDrafts) { channel, post ->
            features.channels?.let { if (it.panel is ChannelPanel.Info) it.close() }
            features.people?.let { if (it.dialog is PeopleDialog.Profile) it.dialog = null }
            selectTab(MainTab.Chats)
            closeExtra()
            showFeed = false
            showDrafts = false
            threads.close()
            links.clear()
            if (selected == channel.id) reader.back()
            if (post == null || post.reply) reader.open(channel)
            if (post != null) openResult(post, System.currentTimeMillis(), reader.state.value.directory.names)
        }
        SharedContentDialog(state.directory, reader::resolveChannel) { channel ->
            selectTab(MainTab.Chats)
            closeExtra()
            links.clear()
            showFeed = false
            showDrafts = false
            threads.close()
            reader.open(channel)
        }
        val drafts = rememberDrafts(state.directory)
        TabLayout(hasTabs && atRoot, tab, state.directory, ::selectTab, motion, destination(selected, thread)) {
            val chat = if (!active) Modifier.clearAndSetSemantics {} else Modifier
            // Keep scroll positions, selection and the local filter under the discussion.
            Box(chat.layout { measurable, constraints ->
                val content = measurable.measure(constraints)
                layout(content.width, content.height) { if (active) content.place(0, 0) }
            }) {
                CompositionLocalProvider(LocalAnimatedEmoji provides (active && LocalAnimatedEmoji.current),
                    LocalPreviewsVisible provides active) {
                    ChatScreen(
                        state, reader::open, {
                            if (!links.back(reader)) reader.back()
                            returning()
                        },
                        reader::refresh, reader::loadOlder, signOut, reader::visibleHistory,
                        sidebar = visibleFolders, onToggleFolder = features.sidebar::toggle,
                        workspace = workspace, onWorkspace = { features.workspaces?.select(it) },
                        onThreads = { threads.showList(state.directory, workspace.selected) },
                        onExtra = { extra = it },
                        onReactions = if (feed != null) ({ showFeed = true }) else null,
                        reactionCount = reactionCount,
                        onMarkReactionsRead = if (feed != null) ({ feed.markAllSeen(state.directory, workspace.selected) }) else null,
                        onScheduled = if (scheduled != null) ({ scheduledTab = true; showDrafts = true }) else null,
                        onDrafts = if (features.composer != null) ({ scheduledTab = false; showDrafts = true }) else null,
                        draftCount = drafts.count, channelInfo = info,
                        onThread = { id ->
                            state.selected?.let { threads.openFromTimeline(it.id, id, state.displayed) }
                        },
                        onLatest = reader::latestMessages, onContinue = reader::continueUnread,
                        onMarkRead = reader::markRead, active = active, rawBadges = rawBadges,
                        hasTabs = hasTabs,
                        onBookmarks = if (bookmarks != null) ({ selectTab(MainTab.Bookmarks) }) else null,
                        onSearchMessages = if (search != null) ({ selectTab(MainTab.Search) }) else null,
                        onRead = if (!thread.visible && badge?.hasUnread() == true) { id, post, manual ->
                            reader.read(id, post, manual, state.readRevision)
                        } else null,
                        onProgress = if (!thread.visible && badge?.hasUnread() == true) reader::progress else null,
                    )
                }
            }
            // Save list positions, not entire off-screen compositions or their effects.
            if (atRoot && tab != MainTab.Chats) tabStates.SaveableStateProvider(tab.name) {
                val home = { selectTab(MainTab.Chats) }
                when (tab) {
                    MainTab.Chats -> Unit
                    MainTab.Search -> if (search != null) MessageSearchScreen(search, state.directory, onBack = {
                        tabStates.removeState(MainTab.Search.name)
                        home()
                    }, onOpen = { post ->
                        val results = search.state.value
                        openResult(post, results.fetchedAt, results.names + state.directory.names)
                    })
                    MainTab.Mentions -> if (mentions != null) MentionsScreen(mentions, state.directory,
                        onBack = home, activeTeam = workspace.selected, onOpen = ::openResult)
                    MainTab.Bookmarks -> if (bookmarks != null) BookmarkScreen(bookmarks, state.directory, onBack = home,
                        onOpen = { openResult(it, bookmarks.state.value.fetchedAt) })
                    MainTab.Profile -> {
                        BackHandler(onBack = home)
                        ProfileScreen(state.directory, signOut)
                    }
                }
            }
            if (draftScreen) DraftsScreen(drafts, state.directory, scheduledTab,
                onTab = { scheduledTab = it }, onBack = { showDrafts = false },
                onOpen = { target ->
                    val channel = state.directory.channels.firstOrNull { it.id == target.channelId }
                    if (channel == null) Toast.makeText(context, ui.noChannel, Toast.LENGTH_SHORT).show()
                    else if (target.rootId.isEmpty()) reader.open(channel)
                    else threads.open(channel.id, target.rootId)
                })
            if (feedScreen) ReactionFeedScreen(feed, state.directory, onBack = { showFeed = false },
                onOpen = { openResult(it, feed.fetchedAt(it.id)) }, teamId = workspace.selected)
            if (state.selected == null && !thread.visible) extra?.let { screen ->
                tabStates.SaveableStateProvider(screen.tag) {
                    when (screen) {
                        HomeShortcut.CatchUp -> CatchUpScreen(reader, state.directory, visibleFolders, workspace.selected,
                            ::closeExtra, reader::open)
                        HomeShortcut.Activity -> ActivityScreen(reader, state.directory, workspace.selected,
                            ::closeExtra, ::openResult) { threads.open(it.channelId, it.id) }
                        else -> Unit
                    }
                }
            }
            reader.editor?.let { editor -> AppTheme(active = false) { EditPostDialog(editor, state.directory) } }
            if (thread.visible) AppTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
                    ThreadScreen(
                        thread, state.directory,
                        onBack = {
                            if (!links.back(reader)) {
                                if (tab == MainTab.Chats && extra == null && !showFeed && !showDrafts &&
                                    thread.rootId != null && thread.focusReply == null && state.selected == null)
                                    threads.showList(state.directory, workspace.selected)
                                else threads.close()
                            }
                            returning()
                        },
                        onRefresh = threads::refresh, onOpen = threads::open,
                        onOriginal = { channel, id ->
                            val snapshot = thread
                            snapshot.root?.takeIf { it.channelId == channel && it.id == id }?.let {
                                threads.close()
                                reader.original(it, snapshot.names, snapshot.fetchedAt)
                            }
                        },
                        onMore = threads::loadMore, onVisible = threads::visibleRows, onRead = threads::read,
                    )
                }
            }
        }
    }
}

@Composable
private fun TabLayout(
    visible: Boolean, tab: MainTab, directory: Directory, select: (MainTab) -> Unit,
    motion: ReaderMotion, page: ReaderPage, content: @Composable () -> Unit,
) {
    // Keep the chat subtree at the same composition location when opening a conversation.
    Column(Modifier.fillMaxSize().then(if (visible) Modifier.imePadding() else Modifier)) {
        val bottom = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)
        val viewport = Modifier.weight(1f).fillMaxWidth().then(if (visible) Modifier.consumeWindowInsets(bottom) else Modifier)
        Box(with(motion) { viewport.animatePage(page) }) {
            content()
        }
        if (visible) AppTheme(active = false) {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
                BottomTabs(tab, directory, select)
            }
        }
    }
}
