package dev.mmalt

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class CardImagePolicyTest {
    private val origin = "https://chat.example.org:8443/".toHttpUrl()
    private val external = "https://images.example.org/chart.png?start=6&hours=24"

    @Test fun onlyMattermostMayProxyExternalPicturesEvenWhenSenderOverridesAreDisabled() {
        val off = WebhookPolicy.parse("""{"EnablePostIconOverride":true,"HasImageProxy":false}""")
        val on = WebhookPolicy.parse("""{"EnablePostIconOverride":false,"HasImageProxy":"true"}""")
        assertNull(off.cardRequest(external, origin))
        assertNull(on.request(external, origin))
        val proxy = checkNotNull(on.cardRequest(external, origin))
        assertTrue(proxy.url.belongsTo(origin))
        assertTrue(proxy.authenticated)
        assertEquals("/api/v4/image", proxy.url.encodedPath)
        assertEquals(external, proxy.url.queryParameter("url"))
        assertEquals(proxy, on.cardRequest("${proxy.url}&discard=1", origin))
        assertNull(off.cardRequest(proxy.url.toString(), origin))
        assertEquals(external, WebhookPolicy.externalPicture("${proxy.url}&discard=1", origin)?.toString())
    }

    @Test fun onlyExplicitSameOriginImageRoutesGetCredentials() {
        val policy = WebhookPolicy.parse("{}")
        val file = "${origin}api/v4/files/${"a".repeat(26)}/preview"
        val asset = "${origin}plugins/example/public/status.png"
        assertEquals(IconRequest(file.toHttpUrl(), true), policy.cardRequest("$file?redirect=bad", origin))
        assertEquals(IconRequest(asset.toHttpUrl(), false), policy.cardRequest(asset, origin))
        assertNull(policy.cardRequest(asset.replace(":8443", ""), origin))
        assertNull(policy.cardRequest("${origin}api/v4/users/me", origin))
        assertNull(policy.cardRequest("${origin}static/../logout", origin))
    }

    @Test fun invalidOrNestedProxiesHaveNoAutomaticTarget() {
        val policy = WebhookPolicy(false, true)
        for (bad in listOf("http://images.example.org/a.png", "https://evil@images.example.org/a.png",
            "$external#x", "https://example.org/" + "a".repeat(4096), "${origin}api/v4/users/me")) {
            assertNull(policy.cardRequest(bad, origin))
            val wrapped = origin.newBuilder().encodedPath("/api/v4/image").addQueryParameter("url", bad).build()
            assertNull(policy.cardRequest(wrapped.toString(), origin))
            assertNull(WebhookPolicy.externalPicture(wrapped.toString(), origin))
        }
    }
}
