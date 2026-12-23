package dev.mmalt

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ReleaseCheckTest {
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val sample = """{"tag_name":"v0.100.1","prerelease":false,"draft":false,"assets":[
        {"name":"release.txt"},
        {"name":"turbo-mm-0.100.1.apk","size":3,"digest":"sha256:$digest",
        "browser_download_url":"https://github.com/an-nikolaev/turbo-mm/releases/download/v0.100.1/turbo-mm-0.100.1.apk"}]}"""

    @Test fun onlyStableExactAssetsFromProjectAndNoDowngrades() {
        val release = parsePublicRelease(sample)
        assertTrue(release.newerThan("0.99.20"))
        assertFalse(release.newerThan("0.100.1"))
        assertFalse(release.newerThan("1.0.0"))
        assertTrue(release.url.toHttpUrl().isReleaseHost())
        for (url in listOf("http://github.com/", "https://github.com.example.org/", "https://github.com:444/",
            "https://x@github.com/")) assertFalse(url.toHttpUrl().isReleaseHost())
        for (bad in listOf(sample.replace(PROJECT_PAGE, "https://github.com/example/turbo-mm"),
            sample.replace(PROJECT_PAGE, "https://github.com/iBljad/turbo-mm"),
            sample.replace("false", "true"), sample.replace("v0.", "v../0."),
            sample.replace("0.100.1", "0.100.1-rc"), sample.replace("github.com", "example.org"),
            sample.replace("sha256:", "sha1:"), sample.replace("size\":3", "size\":999999999"))) {
            assertThrows(IllegalArgumentException::class.java) { parsePublicRelease(bad) }
        }
    }

    @Test fun wrongSizeAndTamperingAreRejected() {
        val release = parsePublicRelease(sample)
        fun copy(value: String) = ByteArrayOutputStream().apply {
            copyRelease(value.byteInputStream(), this, release) {}
        }.toString()
        assertEquals("abc", copy("abc"))
        for (bad in listOf("", "ab", "abd", "abcd")) assertThrows(IllegalArgumentException::class.java) { copy(bad) }
    }
}
