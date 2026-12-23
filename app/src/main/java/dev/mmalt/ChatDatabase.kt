package dev.mmalt

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

@Entity(tableName = "directory")
internal data class DirectoryRow(val selfId: String, val fetchedAt: Long, @PrimaryKey val slot: Int = 0, val username: String = "")

@Entity(tableName = "channels", primaryKeys = ["id"])
internal data class ChannelRow(@Embedded val channel: ChatChannel)

@Entity(tableName = "profiles")
internal data class ProfileRow(@PrimaryKey val id: String, val name: String)

@Entity(
    tableName = "timelines",
    foreignKeys = [ForeignKey(ChannelRow::class, ["id"], ["channelId"], onDelete = ForeignKey.CASCADE)],
)
internal data class TimelineRow(@PrimaryKey val channelId: String, val fetchedAt: Long, val cursor: String?)

@Entity(
    tableName = "posts",
    primaryKeys = ["channelId", "id"],
    indices = [Index("channelId", "ordinal")],
    foreignKeys = [ForeignKey(ChannelRow::class, ["id"], ["channelId"], onDelete = ForeignKey.CASCADE)],
)
internal data class PostRow(@Embedded val post: ChatPost, val ordinal: Long)

internal class ImageIdConverter {
    @TypeConverter fun encode(ids: List<String>): String = ids.joinToString(",")
    @TypeConverter fun decode(data: String): List<String> =
        if (data.isEmpty()) emptyList() else data.split(',')

    @TypeConverter fun encodeFiles(files: List<Attachment>): String =
        if (files.isEmpty()) "" else JSONArray(files.map { it.toJson() }).toString()

    @TypeConverter fun decodeFiles(data: String): List<Attachment> =
        if (data.isEmpty()) emptyList() else JSONArray(data).attachments()
}

internal fun JSONArray.attachments(): List<Attachment> =
    (0 until length()).mapNotNull { optJSONObject(it)?.toAttachment() }

@Entity(tableName = "extras", primaryKeys = ["cacheKey", "part"])
internal data class ExtraRow(val cacheKey: String, val part: Int, val data: ByteArray)

@Dao
internal interface ChatDao {
    @Query("SELECT * FROM directory WHERE slot = 0")
    fun directory(): DirectoryRow?

    @Query("SELECT * FROM channels ORDER BY updatedAt DESC, title COLLATE NOCASE, id")
    fun channels(): List<ChatChannel>

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE id = :id)")
    fun joined(id: String): Boolean

    @Query("SELECT * FROM read_positions")
    fun positions(): List<ReadPosition>

    @Upsert fun savePosition(position: ReadPosition)

    @Query("DELETE FROM read_positions WHERE channelId = :channelId")
    fun forgetPosition(channelId: String)

    @Query("DELETE FROM channels WHERE id IN (:ids)")
    fun remove(ids: List<String>)

    @Query("SELECT * FROM timelines WHERE channelId = :channelId")
    fun timeline(channelId: String): TimelineRow?

    @Query("SELECT * FROM posts WHERE channelId = :channelId AND deleted = 0 ORDER BY ordinal")
    fun posts(channelId: String): List<PostRow>

    // Use the channel/ordinal index to skip long histories without decoding any bodies.
    @Query("SELECT EXISTS(SELECT 1 FROM posts WHERE channelId = :channelId LIMIT 1 OFFSET :limit)")
    fun exceedsLimit(channelId: String, limit: Int): Boolean

    @Query("SELECT * FROM posts WHERE id = :id AND deleted = 0 LIMIT 1")
    fun cachedPost(id: String): PostRow?

    // Include tombstones so an older thread snapshot cannot resurrect a deleted post in search.
    @Query("SELECT rowid AS cursor, * FROM posts WHERE rowid > :after ORDER BY rowid LIMIT 150")
    fun searchBatch(after: Long): List<SearchRow>

    // CROSS JOIN keeps the small list outermost. Use the channel/ordinal index before inspecting text.
    @Query("""SELECT p.* FROM (SELECT channelId FROM timelines ORDER BY fetchedAt DESC, channelId LIMIT 16) recent
        CROSS JOIN posts p
        WHERE (SELECT selfId FROM directory WHERE slot = 0) = :owner
          AND p.rowid IN (SELECT rowid FROM posts WHERE channelId = recent.channelId ORDER BY ordinal LIMIT 100)
          AND p.deleted = 0 AND p.system = 0 AND instr(lower(p.text), :handle) > 0
          AND (p.rootId = '' OR NOT EXISTS (SELECT 1 FROM posts r WHERE r.channelId = p.channelId
            AND r.id = p.rootId AND (r.deleted = 1 OR r.caption = 'Disappearing')))
        ORDER BY p.createdAt DESC, p.id DESC LIMIT 48""")
    suspend fun recentMentions(owner: String, handle: String): List<PostRow>

    // Bound both the number of conversations and the window within each history.
    @Query("""SELECT p.* FROM (SELECT t.channelId FROM timelines t JOIN channels c ON c.id = t.channelId
        WHERE c.kind IN ('Direct', 'Group') ORDER BY t.fetchedAt DESC, t.channelId LIMIT 24) recent
        CROSS JOIN posts p
        WHERE (SELECT selfId FROM directory WHERE slot = 0) = :owner
          AND p.rowid IN (SELECT rowid FROM posts WHERE channelId = recent.channelId ORDER BY ordinal LIMIT 32)
          AND p.deleted = 0 AND p.system = 0 AND p.userId != :owner AND p.reply = 0 AND p.rootId = ''
          AND (p.caption IS NULL OR p.caption != 'Disappearing')
        ORDER BY p.createdAt DESC, p.id DESC LIMIT 80""")
    fun recentDirectPosts(owner: String): List<PostRow>

    @Query("""SELECT p.* FROM posts p WHERE p.channelId = :channel
        AND (SELECT selfId FROM directory WHERE slot = 0) = :owner
        AND (p.rootId = '' OR NOT EXISTS (SELECT 1 FROM posts r WHERE r.channelId = p.channelId
            AND r.id = p.rootId AND (r.deleted = 1 OR r.caption = 'Disappearing')))
        ORDER BY p.ordinal LIMIT 32""")
    fun previewPosts(owner: String, channel: String): List<PostRow>

    @Query("SELECT * FROM profiles WHERE id IN (:ids)")
    fun previewNames(ids: List<String>): List<ProfileRow>

    @Query("SELECT * FROM profiles")
    fun profileNames(): List<ProfileRow>

    @Query("SELECT cacheKey FROM extras WHERE part = 0 AND cacheKey GLOB 'thread:*:*' AND length(cacheKey) = 60")
    fun threadKeys(): List<String>

    @Query("UPDATE posts SET reactions = :value WHERE id = :id AND channelId = :channel AND deleted = 0")
    fun updateReactions(channel: String, id: String, value: String)

    @Query("UPDATE posts SET following = :following WHERE id = :id AND deleted = 0")
    fun updateFollowing(id: String, following: Boolean)

    @Query("UPDATE posts SET text = :text, edited = 1, linkPreview = NULL WHERE id = :postId AND channelId = :channelId AND deleted = 0")
    fun updateText(channelId: String, postId: String, text: String)

    @Query("""UPDATE posts SET deleted = 1, text = '', imageIds = '', files = '', reactions = '', authorOverride = '',
        linkPreview = NULL, cardsJson = NULL, webhook = 0, iconUrl = NULL, priority = NULL WHERE id = :id AND channelId = :channel""")
    fun clearPost(channel: String, id: String)

    @Query("SELECT ordinal FROM posts WHERE channelId = :channelId AND id = :id")
    fun position(channelId: String, id: String): Long?

    @Query("SELECT EXISTS(SELECT 1 FROM posts WHERE channelId = :channelId AND ordinal > :position)")
    fun hasOlder(channelId: String, position: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM posts WHERE channelId = :channelId AND ordinal <= :anchor AND id IN (:ids))")
    fun overlapsPrefix(channelId: String, anchor: Long, ids: List<String>): Boolean

    @Query("DELETE FROM posts WHERE channelId = :channelId AND ordinal > :after AND ordinal <= :through")
    fun dropRange(channelId: String, after: Long, through: Long)

    @Query("UPDATE posts SET ordinal = ordinal + :delta WHERE channelId = :channelId AND ordinal > :through")
    fun shiftTail(channelId: String, through: Long, delta: Long)

    @Query("SELECT * FROM profiles WHERE id IN (SELECT peerId FROM channels) OR id IN (SELECT selfId FROM directory)")
    fun peers(): List<ProfileRow>

    @Query("SELECT * FROM profiles WHERE id IN (SELECT userId FROM posts WHERE channelId = :channelId AND deleted = 0)")
    fun authors(channelId: String): List<ProfileRow>

    @Query("DELETE FROM profiles")
    fun clearProfiles()

    @Query("SELECT * FROM extras WHERE cacheKey = :key ORDER BY part")
    fun parts(key: String): List<ExtraRow>

    @Query("SELECT cacheKey FROM extras WHERE part = 0 AND cacheKey GLOB 'thread:*:draft:*' ORDER BY cacheKey")
    fun draftKeys(): List<String>

    @Query("SELECT cacheKey FROM extras WHERE part = 0 AND cacheKey GLOB 'thread:*:outbox:*' ORDER BY rowid")
    fun outboxKeys(): List<String>

    @Query("SELECT * FROM extras WHERE part = 0 AND cacheKey GLOB 'thread:*:album:*'")
    fun albumRows(): List<ExtraRow>

    @Query("DELETE FROM extras WHERE cacheKey = :key")
    fun removeExtra(key: String)

    @Query("DELETE FROM extras")
    fun clearExtras()

    @Query("DELETE FROM extras WHERE cacheKey GLOB 'thread:list:*' OR cacheKey GLOB 'thread:' || :id || ':*'")
    fun forgetThreads(id: String)

    @Upsert fun savePart(row: ExtraRow)
    @Upsert fun saveDirectory(row: DirectoryRow)
    @Upsert fun saveChannels(rows: List<ChannelRow>)
    @Upsert fun saveProfiles(rows: List<ProfileRow>)
    @Upsert fun saveTimeline(row: TimelineRow)
    @Upsert fun savePosts(rows: List<PostRow>)
}

@Database(
    entities = [DirectoryRow::class, ChannelRow::class, ProfileRow::class, TimelineRow::class, PostRow::class, ExtraRow::class, ReadPosition::class],
    version = 12,
    exportSchema = false,
)
@TypeConverters(ImageIdConverter::class)
internal abstract class ChatDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao

    companion object {
        private val upgrade = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN teamId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE channels ADD COLUMN totalCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE channels ADD COLUMN totalRootCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE posts ADD COLUMN rootId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE posts ADD COLUMN replyCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE posts ADD COLUMN imageIds TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE TABLE extras (cacheKey TEXT NOT NULL, part INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY(cacheKey, part))")
            }
        }
        private val addAccountLabels = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE directory ADD COLUMN username TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE channels ADD COLUMN teamSlug TEXT NOT NULL DEFAULT ''")
            }
        }
        private val addReadingProgress = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN slug TEXT NOT NULL DEFAULT ''")
                db.execSQL("""CREATE TABLE read_positions (
                    channelId TEXT NOT NULL PRIMARY KEY, postId TEXT NOT NULL, readAt INTEGER NOT NULL,
                    serverAt INTEGER NOT NULL, seen INTEGER NOT NULL,
                    FOREIGN KEY(channelId) REFERENCES channels(id) ON DELETE CASCADE
                )""")
            }
        }
        private val addReactions = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE posts ADD COLUMN reactions TEXT NOT NULL DEFAULT ''")
            }
        }
        private val addFollowing = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE posts ADD COLUMN following INTEGER")
            }
        }
        private val addCaptions = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN generatedTitle TEXT")
                db.execSQL("ALTER TABLE posts ADD COLUMN caption TEXT")
                db.execSQL("ALTER TABLE posts ADD COLUMN otherFiles INTEGER NOT NULL DEFAULT 0")
            }
        }
        private val addAttachmentsAndParticipants = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE posts ADD COLUMN files TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE posts ADD COLUMN participantIds TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE posts ADD COLUMN participantCount INTEGER NOT NULL DEFAULT 0")
            }
        }
        private val linkPreviews = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE posts ADD COLUMN linkPreview TEXT")
            }
        }
        private val botCards = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE posts ADD COLUMN cardsJson TEXT")
                db.execSQL("ALTER TABLE posts ADD COLUMN webhook INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE posts ADD COLUMN iconUrl TEXT")
            }
        }
        private val membershipPosts = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Legacy system rows lack the original type. Only a server refresh can classify them.
                db.execSQL("ALTER TABLE posts ADD COLUMN membership INTEGER NOT NULL DEFAULT 0")
            }
        }
        private val messagePriority = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE posts ADD COLUMN priority TEXT")
            }
        }
        fun open(context: Context, name: String): ChatDatabase =
            Room.databaseBuilder(context.applicationContext, ChatDatabase::class.java, name)
                .addMigrations(upgrade, addAccountLabels, addReadingProgress, addReactions, addFollowing,
                    addCaptions, addAttachmentsAndParticipants, linkPreviews, botCards, membershipPosts, messagePriority).build()
    }
}

internal class RoomChatCache(private val db: ChatDatabase) : ChatCache, FeatureCache, OutboxStore, SentAlbumStore {
    private val dao = db.chatDao()
    private val albums = MutableStateFlow<Map<String, SentAlbum>>(emptyMap())
    override val sentAlbums = albums.asStateFlow()
    private var restoredAlbums = false

    // All accesses to the index are serialized by Room transactions. Keep the original
    // server order in posts and thread snapshots, including when the receipt arrives late.
    private fun restoreAlbums(owner: String) {
        if (restoredAlbums) return
        albums.value = buildMap {
            for (row in dao.albumRows()) {
                val key = row.cacheKey.split(':')
                if (key.size != 4 || !threadIdPattern.matches(key[1]) || !threadIdPattern.matches(key[3])) continue
                val parts = row.data.decodeToString().split(',')
                if (parts.first() != owner) continue
                val album = SentAlbum(key[1], owner, parts.drop(1))
                if (album.valid()) put(key[3], album)
            }
        }
        restoredAlbums = true
    }

    private fun storeAlbum(postId: String, album: SentAlbum) {
        if (!threadIdPattern.matches(postId) || !threadIdPattern.matches(album.channelId) ||
            dao.directory()?.selfId != album.userId || !dao.joined(album.channelId)) return
        restoreAlbums(album.userId)
        if (album.fileIds.size < 2) return forgetAlbum(album.channelId, postId)
        if (!album.valid()) return
        val data = album.fileIds.joinToString(",", prefix = "${album.userId},").toByteArray()
        dao.savePart(ExtraRow("thread:${album.channelId}:album:$postId", 0, data))
        albums.value = albums.value + (postId to album)
    }

    private fun forgetAlbum(channel: String, id: String) {
        dao.removeExtra("thread:$channel:album:$id")
        if (albums.value[id]?.channelId == channel) albums.value = albums.value - id
    }

    override suspend fun setSentAlbum(postId: String, album: SentAlbum) = db.withTransaction {
        storeAlbum(postId, album)
    }

    override suspend fun delivered(item: Outgoing, postId: String, owner: String) = db.withTransaction {
        dao.removeExtra(item.key)
        storeAlbum(postId, SentAlbum(item.target.channelId, owner, item.files.map { it.id }))
    }

    suspend fun highlights(owner: String, channel: String? = null) = db.withTransaction {
        val rows = if (channel == null) dao.recentDirectPosts(owner) else dao.previewPosts(owner, channel)
        val names = dao.previewNames(rows.map { it.post.userId }.distinct()).associate { it.id to it.name }
        Timeline(rows.map { it.post }, names = names)
    }

    suspend fun searchLocal(query: String, directory: Directory, usernames: Map<String, String> = emptyMap()) =
        searchLocal(query, LocalSearchSource(directory), usernames)

    suspend fun searchLocal(query: String, source: LocalSearchSource, usernames: Map<String, String> = emptyMap()) =
        searchCache(dao, this, query, source, usernames)

    override suspend fun queued() = db.withTransaction {
        if (!restoredAlbums) dao.directory()?.let { restoreAlbums(it.selfId) }
        dao.outboxKeys().mapNotNull { key ->
            val data = read(key) ?: return@mapNotNull null
            try { Outgoing.decode(key, data) } catch (_: org.json.JSONException) { null }
        }
    }

    override suspend fun storeOutgoing(item: Outgoing, moveDraft: Boolean) = db.withTransaction {
        check(dao.joined(item.target.channelId))
        val payload = item.encode()
        check(payload.toByteArray().size <= 4 * 1024 * 1024)
        write(item.key, payload)
        if (moveDraft) dao.removeExtra(item.target.key)
    }

    override suspend fun discard(item: Outgoing) = db.withTransaction { dao.removeExtra(item.key) }

    suspend fun clearPost(channel: String, id: String) = db.withTransaction {
        dao.clearPost(channel, id)
        forgetAlbum(channel, id)
    }

    override suspend fun cachedPost(id: String) = db.withTransaction { dao.cachedPost(id)?.post }
    suspend fun saveFollowing(root: String, following: Boolean) = db.withTransaction {
        dao.updateFollowing(root, following)
    }
    override suspend fun updateText(channelId: String, postId: String, text: String) = db.withTransaction {
        dao.updateText(channelId, postId, text)
    }
    suspend fun updateAttachments(edited: ChatPost) = db.withTransaction {
        val row = dao.cachedPost(edited.id)?.takeIf { it.post.channelId == edited.channelId } ?: return@withTransaction
        dao.savePosts(listOf(row.copy(post = row.post.applyEdit(edited.text, edited))))
    }
    suspend fun saveReaction(channel: String, id: String, key: String, add: Boolean) = db.withTransaction {
        val post = dao.cachedPost(id)?.post?.takeIf { it.channelId == channel } ?: return@withTransaction
        val updated = post.reactions.changedReaction(key, add)
        dao.updateReactions(channel, id, ImageIdConverter().encode(updated))
    }
    override suspend fun positions() = db.withTransaction { dao.positions() }
    override suspend fun savePosition(position: ReadPosition) = db.withTransaction {
        if (dao.joined(position.channelId)) dao.savePosition(position)
    }
    override suspend fun forgetPosition(channelId: String) = db.withTransaction { dao.forgetPosition(channelId) }

    override suspend fun draftKeys() = db.withTransaction { dao.draftKeys() }

    override suspend fun read(key: String): String? = db.withTransaction {
        val parts = dao.parts(key)
        if (parts.isEmpty()) return@withTransaction null
        val bytes = ByteArrayOutputStream()
        for (part in parts) bytes.write(part.data)
        bytes.toString("UTF-8")
    }

    override suspend fun write(key: String, data: String) = db.withTransaction {
        val channel = key.takeIf { it.startsWith("thread:") }?.substringAfter(':')?.substringBefore(':')
        // Best-effort cache entries may be dropped. A draft must report a failed write
        // to the editor, which keeps the unsaved text alive during an account switch.
        if (channel != null && channel != "list" && !dao.joined(channel)) {
            check(":draft:" !in key)
            return@withTransaction
        }
        // Split bytes, not UTF-16 characters. A large thread must fit even on old CursorWindow sizes.
        val bytes = data.toByteArray()
        check(bytes.size <= 4 * 1024 * 1024 || ":draft:" !in key)
        dao.removeExtra(key)
        if (bytes.size > 4 * 1024 * 1024) return@withTransaction
        val block = 256 * 1024
        for (i in 0 until bytes.size.coerceAtLeast(1) step block) {
            dao.savePart(ExtraRow(key, i / block, bytes.copyOfRange(i, minOf(i + block, bytes.size))))
        }
    }

    override suspend fun remove(key: String) = db.withTransaction { dao.removeExtra(key) }

    override suspend fun directory(): Directory = db.withTransaction {
        val meta = dao.directory() ?: return@withTransaction Directory()
        restoreAlbums(meta.selfId)
        Directory(dao.channels(), meta.selfId, meta.fetchedAt, dao.peers().associate { it.id to it.name }, meta.username)
    }

    // A socket event cannot add a channel or advance the timestamp of a full sync.
    suspend fun saveActivity(owner: String, changed: List<ChatChannel>): Boolean = db.withTransaction {
        if (dao.directory()?.selfId != owner || changed.any { !dao.joined(it.id) }) return@withTransaction false
        dao.saveChannels(changed.map(::ChannelRow))
        true
    }

    override suspend fun smallTimeline(channelId: String, limit: Int): Timeline? = db.withTransaction {
        if (dao.exceedsLimit(channelId, limit)) null else timeline(channelId)
    }

    override suspend fun timeline(channelId: String): Timeline = db.withTransaction {
        val meta = dao.timeline(channelId) ?: return@withTransaction Timeline()
        Timeline(
            dao.posts(channelId).map { it.post },
            meta.fetchedAt,
            meta.cursor,
            dao.authors(channelId).associate { it.id to it.name },
        )
    }

    override suspend fun replaceDirectory(directory: Directory) = db.withTransaction {
        val previous = dao.channels().associateBy { it.id }
        val sameAccount = dao.directory()?.selfId == directory.selfId
        val keep = if (sameAccount) directory.channels.mapTo(mutableSetOf()) { it.id } else emptySet()
        // A membership loss drops both posts and cursors by cascade. Bound the bind count on Android 8.
        val removed = previous.keys - keep
        removed.chunked(500).forEach(dao::remove)
        if (!sameAccount) {
            dao.clearProfiles()
            dao.clearExtras()
        } else removed.forEach(dao::forgetThreads)
        dao.saveChannels(directory.channels.filter { !sameAccount || previous[it.id] != it }.map(::ChannelRow))
        dao.saveDirectory(DirectoryRow(directory.selfId, directory.fetchedAt, username = directory.username))
        storeNames(directory.names)
        if (!sameAccount || removed.isNotEmpty()) albums.value = albums.value.filterValues { it.channelId in keep }
    }

    override suspend fun savePage(channelId: String, page: PostPage, before: String?, fetchedAt: Long) =
        db.withTransaction {
            if (!dao.joined(channelId)) return@withTransaction
            val old = dao.timeline(channelId)
            val meta = if (before == null) {
                TimelineRow(channelId, fetchedAt, old?.cursor)
            } else {
                if (old == null || old.cursor != before) return@withTransaction
                old
            }
            replaceWindow(meta, page, before)
        }

    override suspend fun revalidatePage(channelId: String, page: PostPage, before: String) =
        db.withTransaction {
            val old = dao.timeline(channelId) ?: return@withTransaction
            replaceWindow(old, page, before)
        }

    private fun replaceWindow(meta: TimelineRow, page: PostPage, before: String?) {
        val channelId = meta.channelId
        val anchor = before?.let { dao.position(channelId, it) ?: return }
        require(page.posts.all { it.channelId == channelId })
        require(page.before == null || page.before == page.posts.lastOrNull()?.id)
        // A delayed response cannot move an already newer post past its own anchor.
        if (anchor != null && page.posts.isNotEmpty() &&
            dao.overlapsPrefix(channelId, anchor, page.posts.map { it.id })) return

        // Use server order, even for tied timestamps. A matching last post joins the page
        // to the cached tail. Otherwise the older range is disconnected or history ended.
        val overlap = page.before?.let { dao.position(channelId, it) }
        val keepTail = overlap != null && dao.hasOlder(channelId, overlap)
        val through = overlap ?: Long.MAX_VALUE
        dao.dropRange(channelId, anchor ?: Long.MIN_VALUE, through)
        val start = if (anchor == null) (overlap ?: 0L) - page.posts.size + 1 else anchor + 1
        val end = start + page.posts.size - 1
        if (keepTail && end > through) dao.shiftTail(channelId, through, end - through)

        // A tombstone can itself be the next cursor, but its content must not be retained.
        dao.savePosts(page.posts.mapIndexed { index, post ->
            if ((post.deleted || post.caption == PostCaption.Disappearing) &&
                (!restoredAlbums || post.id in albums.value)) forgetAlbum(channelId, post.id)
            PostRow(post.withoutHiddenContent(), start + index)
        })
        dao.saveTimeline(meta.copy(cursor = if (keepTail) meta.cursor else page.before))
    }

    override suspend fun saveNames(names: Map<String, String>) = db.withTransaction { storeNames(names) }

    private fun storeNames(names: Map<String, String>) {
        if (names.isNotEmpty()) dao.saveProfiles(names.map { (id, name) -> ProfileRow(id, name) })
    }

    override suspend fun removeChannel(channelId: String) = db.withTransaction {
        dao.remove(listOf(channelId))
        dao.forgetThreads(channelId)
        albums.value = albums.value.filterValues { it.channelId != channelId }
    }
}
