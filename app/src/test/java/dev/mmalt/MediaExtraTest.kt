package dev.mmalt

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MediaExtraTest {
    private val channel = "c".repeat(26)
    private val post = "p".repeat(26)
    private val url = "https://example.org/docs"
    private fun sample(target: String = url): JSONObject {
        val data = JSONObject().put("title", "Title").put("description", "X".repeat(1000))
            .put("url", "https://ignored.invalid").put("images", JSONArray().put("https://pixel.invalid"))
        val embed = JSONObject().put("type", "opengraph").put("url", target).put("data", data)
        return JSONObject().put("create_at", 10L).put("message", target).put("user_id", "u".repeat(26))
            .put("metadata", JSONObject().put("embeds", JSONArray().put(embed)))
    }

    @Test fun openGraphKeepsOnlyBoundedTextAndOriginalDestinationInThreadCache() {
        val original = sample().toPost(post, channel)
        val card = JSONObject(requireNotNull(original.linkPreview))
        assertEquals(3, card.length())
        assertEquals(url, card.getString("url"))
        assertEquals("Title", card.getString("title"))
        assertEquals(480, card.getString("description").length)
        val encoded = ThreadPage(listOf(ThreadEntry(original))).serialize()
        assertFalse(encoded.contains("pixel.invalid"))
        assertFalse(encoded.contains("ignored.invalid"))
        assertEquals(original, parseCachedThread(encoded, setOf(channel), post).rows.single().post)
    }

    @Test fun hiddenOrUnsafeEmbedsNeverCreateACard() {
        for (target in listOf("file:///private", "https://user:pass@example.org", "javascript:alert(0)", " ", "//example.org")) {
            assertNull(sample(target).linkPreviewJson())
        }
        assertNull(sample().put("type", "burn_on_read").toPost(post, channel).linkPreview)
        assertNull(sample().put("delete_at", 1L).toPost(post, channel).linkPreview)
        val invalid = sample()
        invalid.getJSONObject("metadata").getJSONArray("embeds").getJSONObject(0).put("type", "image")
        assertNull(invalid.linkPreviewJson())
    }

    @Test fun playerAcceptsKnownLocalContainersAndRejectsPlaylistsWithVideoExtensions() {
        assertTrue(isVideo("clip.MP4"))
        assertFalse(isVideo("archive.mp4.txt"))
        val file = File.createTempFile("synthetic", ".mp4")
        try {
            file.writeText("#EXTM3U\nhttps://example.org/external.ts")
            assertFalse(localVideo(file))
            file.writeBytes(byteArrayOf(0, 0, 0, 20) + "ftypisom".toByteArray())
            assertTrue(localVideo(file))
            file.writeBytes(byteArrayOf(0x1a, 0x45, -33, -93) + ByteArray(10))
            assertTrue(localVideo(file))
        } finally {
            file.delete()
        }
    }
}
