package dev.mmalt

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AttachmentNetworkTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = ByteArray(2 * 1024 * 1024 + 13) { (it * 17 + it / 257).toByte() }
    private val file = Attachment("x".repeat(26), "large.pdf", bytes.size.toLong())
    private val cache get() = File(folder.root, "incomplete")
    private val target get() = File(folder.root, "verified")
    private val requests = CopyOnWriteArrayList<Triple<String, String?, String?>>()

    private fun withServer(
        respond: HttpExchange.(Int) -> Unit, test: suspend (AttachmentApi) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val headers = exchange.requestHeaders
            requests.add(Triple(exchange.requestMethod, headers.getFirst("Range"), headers.getFirst("If-Range")))
            exchange.responseHeaders.add("Connection", "close")
            try {
                exchange.respond(requests.size)
            } finally {
                // Closing before Content-Length bytes are written simulates a broken connection.
                exchange.close()
            }
        }
        server.start()
        try {
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .url("http://127.0.0.1:${server.address.port}${chain.request().url.encodedPath}")
                    .removeHeader("Authorization").build()
                chain.proceed(request)
            }.build()
            runBlocking { test(AttachmentApi(client, "test-only")) }
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.sendBytes(start: Int, end: Int = bytes.size, until: Int = end, tag: String? = "\"v1\"") {
        if (tag != null) responseHeaders.add("ETag", tag)
        if (start > 0) responseHeaders.add("Content-Range", "bytes $start-${end - 1}/${bytes.size}")
        sendResponseHeaders(if (start > 0) 206 else 200, (end - start).toLong())
        responseBody.write(bytes, start, until - start)
        responseBody.flush()
    }

    @Test fun brokenConnectionAndCappedRangesProduceOneVerifiedFile() {
        val first = 1024 * 1024
        val second = first + 256 * 1024
        withServer({ n ->
            when (n) {
                1 -> sendBytes(0, until = first)
                2 -> sendBytes(first, end = second)
                3 -> sendBytes(second)
                else -> sendResponseHeaders(400, -1)
            }
        }) { api ->
            val events = mutableListOf<TransferProgress>()
            api.downloadTo(file, cache, target) {
                assertFalse(target.exists())
                events.add(it)
            }
            assertEquals(listOf(null, "bytes=$first-", "bytes=$second-"), requests.map { it.second })
            assertEquals(listOf(null, "\"v1\"", "\"v1\""), requests.map { it.third })
            assertTrue(events.all { it.total == file.size })
            assertTrue(events.zipWithNext().all { (a, b) -> a.bytes <= b.bytes })
            assertEquals(file.size, events.last().bytes)
            assertArrayEquals(bytes, target.readBytes())
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun closedSocketBeforeRangeHeadersRetriesTheSameOffsetOnce() = withServer({ n ->
        when (n) {
            1 -> sendBytes(0, until = 12345)
            2 -> Unit // close before any headers
            else -> sendBytes(12345)
        }
    }) { api ->
        api.downloadTo(file, cache, target) {}
        assertEquals(listOf(null, "bytes=12345-", "bytes=12345-"), requests.map { it.second })
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun repeatedHeaderEofDoesNotLoopOrPublishPartialFile() = withServer({ n ->
        if (n == 1) sendBytes(0, until = 12345)
    }) { api ->
        assertTrue(runCatching { api.downloadTo(file, cache, target) {} }.exceptionOrNull() is IOException)
        assertEquals(3, requests.size)
        assertFalse(target.exists())
    }

    @Test fun earlyEndWithoutContentLengthResumesUsingKnownFileSize() = withServer({ n ->
        if (n == 1) {
            responseHeaders.add("ETag", "\"v1\"")
            sendResponseHeaders(200, 0)
            responseBody.use { it.write(bytes, 0, 12345) }
        } else sendBytes(12345)
    }) { api ->
        api.downloadTo(file, cache, target) {}
        assertEquals(listOf(null, "bytes=12345-"), requests.map { it.second })
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun repeatedBreaksRequireManualResumeAndRefusedRangeRestartsFromZero() {
        withServer({ n ->
            when (n) {
                1 -> sendBytes(0, until = 10000)
                2 -> sendBytes(10000, until = 20000)
                3 -> sendResponseHeaders(416, -1)
                4 -> sendBytes(0, tag = "\"v2\"")
                else -> sendResponseHeaders(400, -1)
            }
        }) { api ->
            assertTrue(runCatching { api.downloadTo(file, cache, target) {} }.exceptionOrNull() is IOException)
            assertEquals(2, requests.size)
            assertFalse(target.exists())
            api.downloadTo(file, cache, target) {}
            assertEquals(listOf(null, "bytes=10000-", "bytes=20000-", null), requests.map { it.second })
            assertNull(requests.last().third)
            assertArrayEquals(bytes, target.readBytes())
        }
    }

    @Test fun unvalidatedBrokenResponseIsNotRetried() = withServer({
        sendBytes(0, until = 10000, tag = null)
    }) { api ->
        assertTrue(runCatching { api.downloadTo(file, cache, target) {} }.exceptionOrNull() is IOException)
        assertEquals(1, requests.size)
        assertFalse(target.exists())
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun droppedUploadAcknowledgementDoesNotReplayThePost() {
        val received = AtomicInteger()
        val opened = AtomicInteger()
        withServer({
            received.set(requestBody.use { it.readBytes().size })
            // The entire multipart POST arrived, but the response never did.
        }) { api ->
            val failure = runCatching {
                api.upload("c".repeat(26), file.name, file.size, open = {
                    opened.incrementAndGet()
                    bytes.inputStream()
                }) {}
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(received.get() > bytes.size)
            assertEquals(1, opened.get())
            assertEquals(listOf("POST"), requests.map { it.first })
        }
    }
}
