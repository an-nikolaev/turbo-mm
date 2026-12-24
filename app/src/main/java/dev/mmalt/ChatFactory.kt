package dev.mmalt

import android.content.Context
import kotlinx.coroutines.CoroutineScope

internal interface ChatFactory {
    fun open(account: ServerSession, scope: CoroutineScope, expire: () -> Unit): ChatController
    fun clear()
}

// A failure keeps the slot available for retry. Still remove every independent group of files.
internal class AccountCleanup {
    private var failure: Exception? = null

    fun attempt(remove: () -> Unit) {
        try {
            remove()
        } catch (e: Exception) {
            if (failure == null) failure = e
        }
    }

    fun finish() {
        failure?.let { throw it }
    }
}

internal class ReaderFeatures(
    val sidebar: SidebarReader,
    val threads: ThreadReader,
    val media: ChatMedia,
    val composer: MessageComposer? = null,
    val reactions: ReactionReader? = null,
    val unread: MattermostUnread? = null,
    val bookmarks: BookmarkReader? = null,
    val edits: MattermostEdits? = null,
    val emojis: CustomEmojiReader? = null,
    val search: MessageSearch? = null,
    val scheduled: ScheduledReader? = null,
    val attachments: AttachmentReader? = null,
    val feed: ReactionFeed? = null,
    val workspaces: WorkspaceReader? = null,
    val channelInfo: ChannelInfoReader? = null,
    val people: PeopleReader? = null,
    val channels: ChannelManager? = null,
    val api: AccountApi? = null,
    val webDrafts: WebDrafts? = null,
    val botActions: BotActionTransport? = null,
    val botForms: BotFormTransport? = null,
    val mentions: MentionsReader? = null,
    val openTodos: ((String) -> TodoController)? = null,
)

// One database per account. A switch closes it, only logout or expiry removes it.
internal class PhoneChats(
    private val context: Context,
) : ChatFactory {
    override fun open(account: ServerSession, scope: CoroutineScope, expire: () -> Unit): ChatController {
        val token = account.token
        val server = Mattermost(account.origin)
        val database = ChatDatabase.open(context, context.accountDatabase)
        val cache = RoomChatCache(database)
        val http = server.authenticated(token)
        val receipts = server.receipts(token)
        val typing = TypingSender()
        val api = server.api(token)
        val handles = DirectHandles(cache)
        val chats = ChatApi(http, handles)
        return ChatController(
            scope, chats, cache, expire,
            events = liveEvents(server.client, token, typing).onRoutes(networkRoutes(context)),
            receipts = receipts,
            createFeatures = { session ->
                val workspaces = WorkspaceReader(session, http, cache, expire)
                val media = ChatMedia(context, server.client, token, expire)
                val sidebar = SidebarReader(session, http, cache, expire, canCheck = media::canWarmChats)
                val people = PeopleReader(session, api, typing, expire, directHandles = handles)
                val bookmarks = BookmarkReader(session, server.bookmarks(token), expire, cache = cache)
                val composer = MessageComposer(session, cache, server.sender(token), expire,
                    commands = SlashCommands(api, expire) { id ->
                        people.directory.channels.firstOrNull { it.id == id }?.let(people::team)
                    })
                ReaderFeatures(
                    sidebar,
                    ThreadReader(session, http, cache, expire, receipts = receipts, following = server.following(token),
                        onTotalsChanged = { workspaces.refresh() }),
                    media,
                    composer,
                    ReactionReader(session, server.reactions(token), expire, cache),
                    server.unread(token),
                    bookmarks,
                    server.edits(token),
                    emojis = CustomEmojiReader(session, http, cache, expire),
                    search = MessageSearch(session, server.search(token), expire, profiles = ChatApi(http),
                        localSearch = { query, source ->
                            val live = people.usernames()
                            val names = if (query.contains("in:@", true) || query.contains("from:", true)) {
                                handles.update(source.directory)
                                handles.known(source.directory.selfId, live)
                            } else live
                            cache.searchLocal(query, source, names)
                        },
                        history = cache, bookmarks = bookmarks,
                        usernames = { handles.known(people.directory.selfId, people.usernames()) }),
                    scheduled = ScheduledReader(session, server.scheduled(token), expire),
                    attachments = AttachmentReader(session, context, server.client, token, expire),
                    feed = ReactionFeed(session, http, cache, expire),
                    workspaces = workspaces,
                    channelInfo = ChannelInfoReader(session, http, cache, expire, showMembers = true),
                    people = people,
                    channels = ChannelManager(session, api, sidebar, expire),
                    api = api,
                    webDrafts = WebDrafts(session, DraftApi(api), composer, expire),
                    botActions = server.botActions(token),
                    botForms = server.botForms(token),
                    mentions = MentionsReader(session, api, expire, server.search(token),
                        profileKeys = chats::mentionKeys, preview = RoomMentionPreview(database)),
                    openTodos = { self -> TodoReminders.open(context, account.backgroundOwner(), self, cache::cachedPost) },
                )
            },
            close = { clearMarkdownCache(); database.close() },
        )
    }

    override fun clear() {
        TodoReminders.clear(context)
        BackgroundChecks.disable(context)
        clearFiles()
    }

    fun clearFiles() {
        val cleanup = AccountCleanup()
        cleanup.attempt {
            val name = context.accountDatabase
            if (context.getDatabasePath(name).exists()) check(context.deleteDatabase(name))
        }
        cleanup.attempt { ChatMedia.clear(context) }
        cleanup.attempt { AttachmentReader.clear(context) }
        // Both logout and background expiry arrive here after cancelling reminders and
        // checks. Wait for their queued apply() writes so an empty XML cannot reappear.
        for (name in listOf("media", "todos", "background-checks", "background-check-status")) {
            cleanup.attempt {
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                check(context.deleteSharedPreferences(name))
            }
        }
        cleanup.finish()
    }
}
