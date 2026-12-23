package dev.mmalt

import com.vdurmont.emoji.EmojiManager

internal data class EmojiChoice(
    val name: String, val unicode: String, val lookup: String = name, val customId: String? = null,
)

internal val quickEmoji = listOf(
    EmojiChoice("+1", "👍", "thumbsup отлично лайк да спасибо"),
    EmojiChoice("heart", "❤️", "любовь сердце"),
    EmojiChoice("joy", "😂", "смех слезы радость"),
    EmojiChoice("tada", "🎉", "праздник поздравляю"),
    EmojiChoice("eyes", "👀", "глаза смотрю"),
    EmojiChoice("fire", "🔥", "огонь"),
)

private val extraAliases = mapOf(
    "-1" to "дизлайк нет", "rocket" to "ракета", "ok_hand" to "ок хорошо",
    "pray" to "спасибо прошу", "grin" to "улыбка", "smile" to "улыбка",
    "sob" to "плачу", "cry" to "слеза", "wave" to "привет", "clap" to "аплодисменты",
    "thinking_face" to "думаю", "white_check_mark" to "готово галочка", "x" to "крестик",
    "laughing" to "смех", "sunglasses" to "очки", "wink" to "подмигивание", "cat" to "кот",
    "dog" to "собака", "coffee" to "кофе", "100" to "сто", "bee" to "пчела",
    "smiling_face_with_tear" to "улыбка слеза", "ninja" to "ниндзя",
)

// The only built-in bitmap. This local key cannot be a server file ID.
internal const val MATTERMOST_EMOJI_ID = "local:mattermost"

internal object EmojiCatalog {
    // Each row contains a complete Unicode sequence, the name sent to Mattermost, then aliases.
    private val byName = buildMap {
        val stream = checkNotNull(EmojiCatalog::class.java.getResourceAsStream("/dev/mmalt/reaction-names.txt"))
        stream.bufferedReader().forEachLine { line ->
            val fields = line.split(' ')
            val choice = EmojiChoice(fields[1], fields[0], line)
            for (i in 1 until fields.size) put(fields[i], choice)
        }
        put("mattermost", EmojiChoice("mattermost", ":mattermost:", customId = MATTERMOST_EMOJI_ID))
    }

    // Build the extra search terms on the picker worker only. Never derive a wire name from
    // emoji-java: some aliases there refer to a different emoji (e.g. beetle vs ladybug).
    val all by lazy {
        val keywords = EmojiManager.getAll().associateBy { it.unicode.replace("\uFE0F", "") }
        val popular = quickEmoji.associateBy { it.name }
        byName.mapNotNull { (name, choice) ->
            if (choice.name != name) return@mapNotNull null
            val old = keywords[choice.unicode.replace("\uFE0F", "")]
            val terms = listOfNotNull(choice.lookup, old?.aliases?.joinToString(" "), old?.description,
                old?.tags?.joinToString(" "), popular[name]?.lookup, extraAliases[name])
            if (terms.size == 1) choice else choice.copy(lookup = terms.joinToString(" ").lowercase())
        }
    }

    // A search keyword from another emoji set can be a custom shortcode on this server.
    fun label(name: String) = byName[name]?.unicode ?: ":$name:"

    fun builtIn(name: String) = name in byName

    fun search(query: String): List<EmojiChoice> = CustomEmojiIndex.Empty.search(query)
}
