package dev.mmalt

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal val LocalCustomEmoji = compositionLocalOf { CustomEmojiIndex.Empty }

private val emojiName = Regex("[a-zA-Z0-9_+-]{1,64}")
private val emojiId = Regex("[a-zA-Z0-9]{26}")

/** Immutable per-login snapshot. Scrolling and typing do not trigger catalog requests. */
internal class CustomEmojiIndex(names: Map<String, String>) {
    val byName = buildMap {
        for ((key, id) in names) {
            val name = key.lowercase()
            if (emojiName.matches(key) && emojiId.matches(id) && !EmojiCatalog.builtIn(name)) put(name, id)
        }
    }
    private val custom = byName.map { (name, id) -> EmojiChoice(name, ":$name:", customId = id) }

    operator fun get(name: String) = if (name.equals("mattermost", ignoreCase = true)) MATTERMOST_EMOJI_ID
        else byName[name.lowercase()]

    // Called on a worker. Prefer exact names, then prefixes, then substring and alias matches.
    fun search(query: String, limit: Int = Int.MAX_VALUE): List<EmojiChoice> {
        if (limit <= 0) return emptyList()
        val word = query.trim().trim(':').lowercase()
        if (word.isEmpty()) return (custom.asSequence().take(8) + EmojiCatalog.all.asSequence() +
            custom.asSequence().drop(8)).take(limit).toList()
        val latin = transliterateEmoji(word).takeIf { it.isNotEmpty() && it != word }
        val exact = mutableListOf<EmojiChoice>()
        val prefix = mutableListOf<EmojiChoice>()
        val other = mutableListOf<EmojiChoice>()
        for (choice in custom.asSequence() + EmojiCatalog.all.asSequence()) {
            when {
                choice.name == word || choice.name == latin -> exact.add(choice)
                prefix.size >= limit -> continue
                choice.name.startsWith(word) || latin != null && choice.name.startsWith(latin) -> prefix.add(choice)
                other.size >= limit -> continue
                word in choice.lookup || latin != null && latin in choice.lookup -> other.add(choice)
            }
        }
        return (exact.asSequence() + prefix.asSequence() + other.asSequence()).take(limit).toList()
    }

    companion object {
        val Empty = CustomEmojiIndex(emptyMap())
    }
}

// Phonetic transliteration for shortcodes, e.g. "взху" → "vzhu" and "вжух" → "vzhuh".
private val russianLetters = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя".toList().zip(listOf(
    "a", "b", "v", "g", "d", "e", "yo", "zh", "z", "i", "y", "k", "l", "m", "n", "o", "p",
    "r", "s", "t", "u", "f", "h", "ts", "ch", "sh", "sch", "", "y", "", "e", "yu", "ya",
)).toMap()

private fun transliterateEmoji(word: String) = buildString {
    for (char in word) append(russianLetters[char] ?: char)
}

private const val PAGE_SIZE = 200
private const val CACHE_KEY = "emoji:custom"
private const val REFRESH_INTERVAL = 10 * 60_000L
private const val LIVE_REFRESH_INTERVAL = 60 * 60_000L

/** Fetch sequentially, using one host slot. Only replace a cached index after the last page. */
internal class CustomEmojiReader(
    private val scope: CoroutineScope,
    private val http: ChatHttp,
    private val cache: FeatureCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val changes = MutableStateFlow(CustomEmojiIndex.Empty)
    val index = changes.asStateFlow()
    private var request: Job? = null
    private var restoring: Job? = null
    private var restored = false
    private var dirty = true
    private var needsSave = false
    private var loadedAt: Long? = null
    private var failedAt: Long? = null
    private var retryDelay = 0L
    private var connection: Any? = null
    private var covered = false

    fun pause() {
        disconnected(noNetwork = false)
        cancelFetch()
        restoring?.cancel()
        restoring = null
    }

    fun disconnected(noNetwork: Boolean = true) {
        connection = null
        covered = false
        if (noNetwork) {
            cancelFetch()
            // A cold start without a route still needs the on-device catalog.
            restore()
        }
    }

    private fun cancelFetch() {
        if (request?.isActive == true) dirty = true
        request?.cancel()
        request = null
    }

    private fun restore() {
        if (restored || restoring?.isActive == true) return
        restoring = scope.launch {
            try {
                withContext(io) {
                    val data = cache.read(CACHE_KEY)?.let(::JSONObject) ?: return@withContext null
                    CustomEmojiIndex(data.keys().asSequence().associateWith { data.getString(it) })
                }?.let { changes.value = it }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
            }
            restored = true
        }
    }

    fun refresh(force: Boolean = false, live: Boolean = false) {
        if (live && connection == null) connection = Any()
        if (force) dirty = true
        if (request?.isActive == true) return
        // A failed multi-page download must not restart on every foreground timer tick.
        if (failedAt?.let { now() - it in 0 until retryDelay } == true) return
        // A live connection delivers additions and deletions immediately. A full scan
        // can span many pages, so only run an occasional safety check in between.
        val interval = if (live && covered) LIVE_REFRESH_INTERVAL else REFRESH_INTERVAL
        val last = loadedAt
        if (!dirty && last != null && now() - last in 0 until interval) return
        restore()
        request = scope.launch {
            restoring?.join()
            do {
                dirty = false
                loadedAt = null
                val startedOn = connection
                val fresh = try {
                    withContext(io) { fetch() }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    when ((e as? ChatHttpException)?.status) {
                        401 -> { expired(); return@launch }
                        403, 501 -> CustomEmojiIndex.Empty
                        else -> {
                            failedAt = now()
                            retryDelay = (retryDelay * 2).coerceIn(120_000L, REFRESH_INTERVAL)
                            return@launch
                        }
                    }
                }
                failedAt = null
                retryDelay = 0L
                loadedAt = now()
                // A reconnect during pagination can miss a change to an earlier page.
                covered = startedOn != null && startedOn === connection
                if (withContext(io) { changes.value.byName != fresh.byName }) {
                    changes.value = fresh
                    needsSave = true
                }
                if (!needsSave) continue
                try {
                    withContext(io) { cache.write(CACHE_KEY, JSONObject(fresh.byName).toString()) }
                    needsSave = false
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                }
            } while (dirty)
        }
    }

    private suspend fun fetch(): CustomEmojiIndex {
        val names = linkedMapOf<String, String>()
        var page = 0
        var malformed = false
        do {
            val before = names.size
            val rows = JSONArray(http.request("/emoji?page=$page&per_page=$PAGE_SIZE&sort=name", null))
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i)
                if (row != null && row.optLong("delete_at") != 0L) continue
                val id = row?.opt("id") as? String
                val name = row?.opt("name") as? String
                if (id == null || name == null || !emojiId.matches(id) || !emojiName.matches(name)) {
                    malformed = true
                    continue
                }
                names[name] = id
            }
            if (rows.length() < PAGE_SIZE) {
                if (malformed && names.isEmpty()) throw IOException("Invalid emoji catalog")
                return CustomEmojiIndex(names)
            }
            // Refuse a server that ignores pagination, without publishing an incomplete snapshot.
            if (names.size == before) throw IOException("Repeated emoji page")
            page++
        } while (true)
    }
}
