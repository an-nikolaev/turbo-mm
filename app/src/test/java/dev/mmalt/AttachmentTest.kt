package dev.mmalt

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class AttachmentTest {
    private val id = "f".repeat(26)
    private val channel = "c".repeat(26)
    private val file = Attachment(id, "отчёт.pdf", 4)

    private fun transport(reply: (Request) -> Pair<Int, String>) = AttachmentApi(
        OkHttpClient.Builder().addInterceptor { call ->
            val request = call.request()
            val (status, payload) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Synthetic")
                .body(payload.toResponseBody()).build()
        }.build(), "test-only",
    )

    @Test fun transfersKeepThePathSelectedAtCreation() = runBlocking {
        val previous = SERVER
        val site = "https://chat.example.invalid/Org/chat"
        try {
            useServer(site)
            val calls = mutableListOf<String>()
            val api = transport {
                calls += it.url.toString()
                200 to file.toJson().toString()
            }
            useServer("https://chat.example.invalid/Org/other")
            assertEquals(file, api.info(id))
            assertEquals(listOf("$site/api/v4/files/$id/info"), calls)
        } finally {
            useServer(previous)
        }
    }

    @Test fun metadataIsValidatedAndDisplayNamesAreBounded() {
        assertEquals(file, file.toJson().toAttachment())
        assertNull(file.toJson().put("id", "../etc/passwd").toAttachment())
        assertEquals(Attachment(id, ""), JSONObject().put("id", id).toAttachment())
        assertEquals("one_two_._png", attachmentName("one/two\r.\u202epng"))
        val long = attachmentName("🚀".repeat(180) + ".pdf")
        assertTrue(long.toByteArray().size <= 240)
        assertTrue(long.endsWith(".pdf"))
        assertEquals(long, long.toByteArray().decodeToString())
    }

    @Test fun multipartUploadsOnlyToSelectedChannelWithNoNameInUrl() = runBlocking {
        lateinit var request: Request
        lateinit var body: String
        val progress = mutableListOf<TransferProgress>()
        val api = transport {
            request = it
            body = Buffer().also { buffer -> it.body!!.writeTo(buffer) }.readUtf8()
            201 to """{"file_infos":[${file.toJson()}]}"""
        }
        assertEquals(file, api.upload(channel, "отчёт.pdf", -1, { "data".byteInputStream() }, progress::add))
        assertEquals("$SERVER/api/v4/files", request.url.toString())
        assertEquals("Bearer test-only", request.header("Authorization"))
        assertEquals("POST", request.method)
        assertTrue(body.indexOf("name=\"channel_id\"") >= 0 && body.indexOf(channel) < body.indexOf("name=\"files\""))
        assertTrue(body.contains("filename=\"отчёт.pdf\""))
        assertTrue(body.contains("data"))
        assertEquals(4L, progress.last().bytes)
    }

    @Test fun incompleteUploadOrStrayMetadataCannotSupplyAFileId() = runBlocking {
        val api = transport { 201 to """{"file_infos":[{"id":"../bad"}]}""" }
        assertTrue(runCatching { api.upload(channel, "x", 4, { "data".byteInputStream() }) {} }.exceptionOrNull() is IOException)
        val wrong = transport { 200 to file.toJson().put("id", "p".repeat(26)).toString() }
        assertTrue(runCatching { wrong.info(id) }.exceptionOrNull() is IOException)
    }

    @Test fun metadataThenVerifiedDownloadAndNoRedirects() = runBlocking {
        val requests = mutableListOf<String>()
        val api = transport {
            val path = it.url.encodedPath
            requests.add(path)
            when (path) {
                "/api/v4/files/$id/info" -> 200 to file.toJson().toString()
                "/api/v4/files/$id" -> 200 to "data"
                else -> 302 to "not a file"
            }
        }
        val out = ByteArrayOutputStream()
        val values = mutableListOf<TransferProgress>()
        api.download(api.info(id), { out }, values::add)
        assertEquals("data", out.toString("UTF-8"))
        assertEquals(1f, values.last().fraction)
        val wrongSize = runCatching { api.download(file.copy(size = 1), { out }) {} }
        assertTrue(wrongSize.exceptionOrNull() is IOException)
        val redirected = runCatching { api.download(file.copy(id = "r".repeat(26)), { out }) {} }
        assertEquals(302, (redirected.exceptionOrNull() as ChatHttpException).status)
        assertEquals("data", out.toString("UTF-8"))
        assertTrue(runCatching { api.info("../$id") }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(4, requests.size)
    }

    @Test fun streamingCopyVerifiesExactLengthAndSupportsUnknownSizes() {
        val data = ByteArray(300_000) { (it % 243).toByte() }
        for (size in listOf(-1L, data.size.toLong())) {
            val out = ByteArrayOutputStream()
            copyAttachment(data.inputStream(), out, size) {}
            assertArrayEquals(data, out.toByteArray())
        }
        for (size in listOf(2L, 500_000L)) {
            assertThrows(IOException::class.java) {
                copyAttachment(data.inputStream(), ByteArrayOutputStream(), size) {}
            }
        }
    }
}
