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
)

// Reuse the emoji-java catalog already packaged for Markdown. The small mapping contains
// only names where its primary alias differs from Mattermost's short_name for the same glyph.
internal object EmojiCatalog {
    private val names = checkNotNull(javaClass.getResourceAsStream("/dev/mmalt/reaction-names.txt"))
        .bufferedReader().useLines { rows -> rows.associate { it.substringBefore(' ') to it.substringAfter(' ') } }
    private val popular = quickEmoji.associateBy { it.name }
    private val shortFlags = setOf("cn", "de", "es", "fr", "gb", "it", "jp", "kr", "ru", "us")
    val all = EmojiManager.getAll().mapNotNull { emoji ->
        val alias = emoji.aliases.firstOrNull() ?: return@mapNotNull null
        if (alias.startsWith("regional_indicator_symbol_") || alias == "ustx") return@mapNotNull null
        val glyph = if (alias == "pirate_flag") "🏴‍☠️" else emoji.unicode
        val flag = glyph.length == 4 && glyph.codePointAt(0) in 0x1F1E6..0x1F1FF
        val name = names[alias] ?: if (flag && alias !in shortFlags) "flag-$alias" else alias
        val terms = listOfNotNull(name, glyph, emoji.aliases.joinToString(" "), emoji.description,
            emoji.tags.joinToString(" "), popular[name]?.lookup, extraAliases[name]).joinToString(" ").lowercase()
        EmojiChoice(name, popular[name]?.unicode ?: glyph, terms)
    }.distinctBy { it.name }.sortedBy {
        when {
            it.name.startsWith("flag-") || it.name in shortFlags -> 2
            it.unicode.codePointAt(0) in 0x1F600..0x1F64F -> 0
            else -> 1
        }
    }

    private val byName = all.associateBy { it.name }

    fun label(name: String) = byName[name]?.unicode ?: byName[name.removePrefix("flag-")]?.unicode
        ?: EmojiManager.getForAlias(name)?.unicode ?: ":$name:"

    fun builtIn(name: String) = name in byName

    fun search(query: String): List<EmojiChoice> = CustomEmojiIndex.Empty.search(query)
}
