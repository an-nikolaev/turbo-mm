package dev.mmalt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AuthBrowserTest {
    @Test fun onlyTheDefaultOrChromeCanHandleLoginAndOnlyWithAuthTab() {
        val checked = mutableListOf<String>()
        fun supported(name: String): Boolean {
            checked += name
            return name in setOf("browser", "chrome", "unrelated")
        }
        assertEquals("browser", authBrowser("browser", "chrome", ::supported))
        assertEquals(listOf("browser"), checked)
        checked.clear()
        assertEquals("chrome", authBrowser("unsupported", "chrome", ::supported))
        assertEquals(listOf("unsupported", "chrome"), checked)
        assertEquals("chrome", authBrowser(null, "chrome", ::supported))
        assertEquals("chrome", authBrowser("android", "chrome", ::supported))
        checked.clear()
        assertNull(authBrowser("chrome", "chrome") { checked += it; false })
        assertEquals(listOf("chrome"), checked)
        assertNull(authBrowser(null, "chrome") { it == "unrelated" })
    }
}
