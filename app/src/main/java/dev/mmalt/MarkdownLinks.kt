package dev.mmalt

// Unicode Bidi_Control only. Do not strip combining marks, emoji joiners or RTL text.
internal fun Char.isBidiControl() = this == '\u061c' || this in '\u200e'..'\u200f' ||
    this in '\u202a'..'\u202e' || this in '\u2066'..'\u2069'

internal fun String.withoutBidiControls() =
    if (any(Char::isBidiControl)) filterNot(Char::isBidiControl) else this

private val versionLabel = Regex("[vV]?[0-9]+(?:[.][0-9]+){1,2}")

internal fun needsLinkConfirmation(label: String, destination: String): Boolean {
    if (label.any(Char::isBidiControl)) return true
    if ('.' !in label && "://" !in label) return false
    val actual = safeUrl(destination) ?: return true
    // Compare parsed hosts (including IDNs), not prefixes, paths or query parameters.
    // Ignore ordinary captions, but don't let a trailing word hide a URL label.
    return label.splitToSequence(' ', '\t', '\r', '\n').any { part ->
        val word = part.trim('(', ')', '<', '>', '«', '»', ',', ';', '"', '\'').trimEnd('.')
        val explicit = word.startsWith("https://", true) || word.startsWith("http://", true)
        if (!explicit && versionLabel.matches(word)) return@any false
        val bare = word.removePrefix("//")
        val authority = bare.substringBefore('/').substringBefore('?').substringBefore('#')
        if (!explicit && ('.' !in authority || '@' in authority)) return@any false
        val shown = safeUrl(if (explicit) word else "${actual.scheme}://$bare")
            ?: return@any explicit
        shown.host.trimEnd('.') != actual.host.trimEnd('.') || shown.isHttps && !actual.isHttps ||
            shown.port != actual.port && !(shown.port == 80 && !shown.isHttps && actual.isHttps && actual.port == 443)
    }
}
