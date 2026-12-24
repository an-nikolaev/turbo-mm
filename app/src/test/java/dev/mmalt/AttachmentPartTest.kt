package dev.mmalt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AttachmentPartTest {
    @get:Rule val folder = TemporaryFolder()
    private val file = Attachment("x".repeat(26), "report.pdf", 6)
    private val cache get() = File(folder.root, "incomplete")
    private val target get() = File(folder.root, "verified")
    private val requests = mutableListOf<Request>()

    private fun api(
        status: Int, content: String, length: Long = content.length.toLong(), tag: String? = "\"v1\"",
        range: String? = null, token: String = "first", date: String? = null, acceptsRanges: Boolean = true,
    ) = AttachmentApi(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Synthetic")
            .apply {
                if (tag != null) header("ETag", tag)
                if (range != null) header("Content-Range", range)
                if (!acceptsRanges) header("Accept-Ranges", "none")
                if (date != null) {
                    header("Date", date)
                    header("Last-Modified", "Thu, 17 Dec 2026 01:02:03 GMT")
                }
            }
            .body(object : ResponseBody() {
                private val bytes = Buffer().writeUtf8(content)
                override fun contentType() = null
                override fun contentLength() = length
                override fun source() = bytes
            }).build()
    }.build(), token)

    private suspend fun incomplete(api: AttachmentApi) {
        val failure = runCatching { api.downloadTo(file, cache, target) {} }.exceptionOrNull()
        assertTrue(failure is IOException || failure is ChatHttpException)
        assertFalse(target.exists())
    }

    @Test fun interruptedBodySurvivesReaderRecreationAndOnlyPublishesVerifiedBytes() = runBlocking {
        incomplete(api(200, "abc", 6))
        val events = mutableListOf<TransferProgress>()
        api(206, "def", range = "bytes 3-5/6").downloadTo(file, cache, target, progress = events::add)
        assertEquals(listOf(null, "bytes=3-"), requests.map { it.header("Range") })
        assertTrue(requests.all { it.header("Accept-Encoding") == "identity" })
        assertEquals("\"v1\"", requests.last().header("If-Range"))
        assertEquals(TransferProgress(3, 6, true), events.first())
        assertEquals(TransferProgress(6, 6, true), events.last())
        assertEquals("abcdef", target.readText())
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun fullBodyAfterIfRangeReplacesThePartialFile() = runBlocking {
        incomplete(api(200, "abc", 6))
        api(200, "DEFGHI", tag = "\"v2\"").downloadTo(file, cache, target) {}
        assertEquals("bytes=3-", requests.last().header("Range"))
        assertEquals("DEFGHI", target.readText())
    }

    @Test fun pausingCancelsTheCallAndReleasesTheWriterBeforeResume() = runBlocking {
        val started = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                .header("ETag", "\"v1\"").body(object : ResponseBody() {
                    private val bytes = object : ForwardingSource(Buffer().writeUtf8("abc")) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            val n = super.read(sink, byteCount)
                            if (n >= 0) return n
                            started.countDown()
                            repeat(500) {
                                if (chain.call().isCanceled()) throw IOException("Paused")
                                Thread.sleep(10)
                            }
                            throw AssertionError("Cancellation did not reach the call")
                        }
                    }.buffer()
                    override fun contentType() = null
                    override fun contentLength() = 6L
                    override fun source() = bytes
                }).build()
        }.build()
        val transfer = launch(Dispatchers.IO) { AttachmentApi(client, "first").downloadTo(file, cache, target) {} }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        transfer.cancelAndJoin()
        assertFalse(target.exists())
        api(206, "def", range = "bytes 3-5/6").downloadTo(file, cache, target) {}
        assertEquals("bytes=3-", requests.single().header("Range"))
        assertEquals("abcdef", target.readText())
    }

    @Test fun staleOrOversizedPartialsAreEvicted() = runBlocking {
        incomplete(api(200, "abc", 6))
        val data = File(cache.listFiles()!!.single(), "part")
        assertTrue(data.setLastModified(System.currentTimeMillis() - 25L * 60 * 60 * 1000))
        incomplete(api(200, "abc", 6))
        assertNull(requests.last().header("Range"))
        java.io.RandomAccessFile(data, "rw").use { it.setLength(257L * 1024 * 1024) }
        AttachmentPart.trim(cache)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun malformedRangesChangedValidatorsAndRefusalsAreNeverExposedOrAppended() = runBlocking {
        for (broken in listOf(
            api(206, "def", range = "bytes 2-4/6"),
            api(206, "def", range = "bytes 3-5/7"),
            api(206, "defg", range = "bytes 3-6/6"),
            api(206, "", range = "bytes 3-2/6"),
            api(206, "d", range = "bytes 3-99999999999999999999999/6"),
            api(206, "def", range = "bytes 3-5/6", tag = "\"v2\""),
            api(206, "de", range = "bytes 3-5/6"),
            api(403, ""),
        )) {
            incomplete(api(200, "abc", 6))
            assertNull(requests.last().header("Range"))
            incomplete(broken)
            assertEquals("bytes=3-", requests.last().header("Range"))
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        }
        incomplete(api(206, "abcdef", range = "bytes 0-5/6"))
        incomplete(api(200, "abcdef", range = "bytes 0-5/6"))
    }

    @Test fun refusedRangeRetriesOnlyOnceAndWithoutRangeHeaders() = runBlocking {
        incomplete(api(200, "abc", 6))
        incomplete(api(416, ""))
        assertEquals(listOf(null, "bytes=3-", null), requests.map { it.header("Range") })
        assertNull(requests.last().header("If-Range"))
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun networkPolicyIsRecheckedBetweenRangesWithoutLosingThePartialFile() = runBlocking {
        incomplete(api(200, "abc", 6))
        val blocked = IOException("Metered")
        var checks = 0
        val failure = runCatching {
            api(206, "d", range = "bytes 3-3/6").downloadTo(file, cache, target, beforeRequest = {
                if (++checks == 2) throw blocked
            }) {}
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(blocked.message, failure?.message)
        assertFalse(target.exists())
        api(206, "ef", range = "bytes 4-5/6").downloadTo(file, cache, target) {}
        assertEquals(listOf(null, "bytes=3-", "bytes=4-"), requests.map { it.header("Range") })
        assertEquals("abcdef", target.readText())
    }

    @Test fun aDifferentSessionOrUntrustworthyValidatorNeverReusesBytes() = runBlocking {
        incomplete(api(200, "abc", 6, tag = "W/\"old\""))
        incomplete(api(200, "abc", 6, acceptsRanges = false))
        incomplete(api(200, "abc", 6, tag = null))
        incomplete(api(200, "abc", 6, tag = null, date = "Thu, 17 Dec 2026 01:02:22 GMT"))
        incomplete(api(200, "abc", 6))
        api(200, "DEFGHI", token = "second").downloadTo(file, cache, target) {}
        assertTrue(requests.all { it.header("Range") == null })
        assertEquals("DEFGHI", target.readText())
        AttachmentPart.trim(cache, clear = true)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun safelyDatedLastModifiedAlsoSupportsResuming() = runBlocking {
        val date = "Thu, 17 Dec 2026 01:03:33 GMT"
        incomplete(api(200, "abc", 6, tag = null, date = date))
        api(206, "def", tag = null, date = date, range = "bytes 3-5/6").downloadTo(file, cache, target) {}
        assertEquals("Thu, 17 Dec 2026 01:02:03 GMT", requests.last().header("If-Range"))
        assertEquals("abcdef", target.readText())
    }

    @Test fun aTruncatedUploadCannotAttachEvenWithAValidId() = runBlocking {
        val api = api(201, """{"file_infos":[${file.toJson()}]}""")
        val error = runCatching {
            api.upload("c".repeat(26), "report.pdf", 7, { "abcdefg".byteInputStream() }) {}
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(requests.single().body!!.isOneShot())
    }
}
