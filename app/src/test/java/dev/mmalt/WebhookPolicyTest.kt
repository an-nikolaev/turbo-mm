package dev.mmalt

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class WebhookPolicyTest {
    private val origin = "https://chat.example.org:9443/".toHttpUrl()
    private val external = "https://icons.example.org/a.png?size=24&v=5"
    private val asset = "${origin}static/images/icon.png"
    private val user = "${origin}api/v4/users/${"u".repeat(26)}/image"

    @Test fun honorsClientSettingsAndRestrictsBearerToImageRoutes() {
        val absent = WebhookPolicy.parse("{}")
        assertNull(absent.request(asset, origin))
        assertNull(absent.request(user, origin))
        val policy = WebhookPolicy.parse("""{"EnablePostIconOverride":"true","HasImageProxy":false}""")
        assertNull(policy.request(external, origin))
        assertNull(policy.request("${origin}api/v4/users/me", origin))
        assertNull(policy.request("${origin}plugins/example/public/../../login", origin))
        assertNull(policy.request("${origin}static/images/not-an-icon.html", origin))
        assertEquals(IconRequest(asset.toHttpUrl(), false), policy.request(asset, origin))
        assertEquals(IconRequest(user.toHttpUrl(), true), policy.request("$user?redirect=x", origin))
        assertNull(policy.request("https://chat.example.org/static/images/icon.png", origin))
    }

    @Test fun externalImagesOnlyTravelThroughMattermostWhenProxyEnabled() {
        val policy = WebhookPolicy.parse("""{"EnablePostIconOverride":true,"HasImageProxy":"true"}""")
        val request = checkNotNull(policy.request(external, origin))
        assertTrue(request.url.belongsTo(origin))
        assertTrue(request.authenticated)
        assertEquals("/api/v4/image", request.url.encodedPath)
        assertEquals(external, request.url.queryParameter("url"))
        assertEquals(request, policy.request(request.url.toString(), origin))
        assertNull(policy.copy(proxy = false).request(request.url.toString(), origin))
        assertNull(policy.copy(overrides = false).request(external, origin))
        assertNull(policy.request("http://icons.example.org/not-https.png", origin))
        assertNull(policy.request("https://example@icons.example.org/not-valid.png", origin))
        assertNull(policy.request("${origin}api/v4/image?url=invalid", origin))
    }
}
