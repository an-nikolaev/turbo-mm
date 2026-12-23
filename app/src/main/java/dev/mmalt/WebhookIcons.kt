package dev.mmalt

import okhttp3.HttpUrl
import org.json.JSONObject

internal data class IconRequest(val url: HttpUrl, val authenticated: Boolean)

internal data class WebhookPolicy(val overrides: Boolean, val proxy: Boolean) {
    companion object {
        fun parse(data: String): WebhookPolicy {
            val config = JSONObject(data)
            return WebhookPolicy(config.optBoolean("EnablePostIconOverride"), config.optBoolean("HasImageProxy"))
        }

        private val apiImage = Regex("/api/v4/(?:users|emoji)/[A-Za-z0-9]{26}/image|/api/v4/files/[A-Za-z0-9]{26}(?:/(?:preview|thumbnail))?")
        private val asset = Regex("/(?:static/|plugins/[A-Za-z0-9_.-]+/public/)[A-Za-z0-9._/-]+\\.(?:gif|png|jpe?g|webp)", RegexOption.IGNORE_CASE)

        private fun imageUrl(raw: String) = if (raw.length > 4096) null else
            safeUrl(raw)?.takeIf { it.isHttps && it.fragment == null }

        // Unwrap a URL that Mattermost has already rewritten. Never send the
        // wrapper's query parameters to the browser or forward nested proxies.
        private fun HttpUrl.externalTarget(origin: HttpUrl): HttpUrl? {
            if (!sameEndpoint(origin)) return this
            if (sitePath(origin) != "/api/v4/image") return null
            val raw = queryParameter("url") ?: return null
            return imageUrl(raw)?.takeUnless { it.sameEndpoint(origin) }
        }

        fun externalPicture(raw: String, origin: HttpUrl) = imageUrl(raw)?.externalTarget(origin)
    }

    // Treat the icon from a post as untrusted, including after a cache restore.
    // Never send a token to a URL simply because it shares the app's hostname.
    fun request(raw: String, origin: HttpUrl): IconRequest? =
        if (overrides) cardRequest(raw, origin) else null

    // EnablePostIconOverride only controls the sender avatar. Content images follow
    // the image-proxy setting, regardless of whether the sender was a webhook.
    fun cardRequest(raw: String, origin: HttpUrl): IconRequest? {
        val url = imageUrl(raw) ?: return null
        val path = url.sitePath(origin)
        if (path != null) {
            if (apiImage.matches(path)) {
                val stripped = url.newBuilder().query(null).build()
                return IconRequest(stripped, true)
            }
            if (asset.matches(path)) return IconRequest(url, false)
        }
        return if (proxy) url.externalTarget(origin)?.let { proxied(it, origin) } else null
    }

    private fun proxied(url: HttpUrl, origin: HttpUrl) = IconRequest(
        origin.newBuilder().addPathSegments("api/v4/image").addQueryParameter("url", url.toString()).build(),
        authenticated = true,
    )
}
