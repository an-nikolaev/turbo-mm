package dev.mmalt

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UploadStripTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val target = MessageTarget("c".repeat(26))

    @Test fun overflowAndRetryCancelQueuedDecodesButHandoffKeepsThePreview() {
        val cache = UploadThumbnails()
        val first = List(MAX_ATTACHMENTS) { CompletableDeferred<Bitmap?>() }
        first.forEachIndexed { index, task -> cache.put("pending-$index", task) }
        val second = List(MAX_ATTACHMENTS) { CompletableDeferred<Bitmap?>() }
        second.forEachIndexed { index, task -> cache.put("pending-${index + MAX_ATTACHMENTS}", task) }
        assertTrue(first.all { it.isCancelled })
        assertTrue(second.all { it.isActive })
        val retry = CompletableDeferred<Bitmap?>()
        cache.put("pending-$MAX_ATTACHMENTS", retry)
        assertTrue(second.first().isCancelled)
        cache.attached(MAX_ATTACHMENTS.toLong(), "file")
        assertSame(retry, cache.get("file"))
        assertTrue(retry.isActive)
        cache.evictAll()
        assertTrue(retry.isCancelled)
    }

    @Test fun existingFileWithoutMetadataIsNotStillLoading() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, OkHttpClient(), "test-only") {}
        val ui = UiStrings.English
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides ui) {
                    UploadStrip(reader, listOf(Attachment("file", "")), emptyList(), false, {}) {}
                }
            }
            compose.onNodeWithText(ui.attachment).assertExists()
            compose.onNodeWithText(ui.loading).assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    private fun TouchInjectionScope.holdAndDrag(distance: Float) {
        down(percentOffset(.5f, .8f))
        advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
        moveBy(Offset(distance, 0f))
    }

    @Test fun mixedWidthDragCommitsOnlyOnDropAndKeepsAccessibilityAndRemoval() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, OkHttpClient(), "test-only") {}
        val a = Attachment("a", "a.png")
        val b = Attachment("b", "b.pdf")
        val c = Attachment("c", "c.png")
        val files = mutableStateOf(listOf(a, b, c))
        val moves = mutableListOf<List<Attachment>>()
        var removed = ""
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    Box(Modifier.safeDrawingPadding()) {
                        UploadStrip(reader, files.value, emptyList(), false, { removed = it },
                            onReorder = { moves += it; files.value = it }) {}
                    }
                }
            }
            val tile = compose.onNodeWithTag("upload-tile-a")
            tile.performTouchInput { holdAndDrag(184.dp.toPx()); cancel() }
            compose.runOnIdle { assertTrue(moves.isEmpty()) }
            tile.performTouchInput { holdAndDrag(184.dp.toPx()); up() }
            compose.runOnIdle { assertEquals(listOf(listOf(b, c, a)), moves) }
            val earlier = tile.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
            assertEquals("Move earlier", earlier.label)
            compose.runOnIdle { assertTrue(earlier.action()) }
            compose.runOnIdle { assertEquals(listOf(b, a, c), files.value) }
            compose.onNodeWithTag("detach-a").performTouchInput { click() }
            compose.runOnIdle {
                assertEquals("a", removed)
                assertEquals(2, moves.size)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun holdingAtEdgeScrollsToLastTileAndOrdinarySwipeOnlyScrolls() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, OkHttpClient(), "test-only") {}
        val original = List(6) { Attachment("file$it", "$it.png") }
        val files = mutableStateOf(original)
        try {
            compose.setContent {
                Box(Modifier.safeDrawingPadding().width(188.dp)) {
                    UploadStrip(reader, files.value, emptyList(), false, {}, onReorder = { files.value = it }) {}
                }
            }
            val first = compose.onNodeWithTag("upload-tile-file0")
            val strip = compose.onNodeWithTag("upload-strip")
            // Start inside the right edge and move slightly towards the middle.
            strip.performTouchInput {
                down(Offset(172.dp.toPx(), 54.dp.toPx()))
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                moveBy(Offset(-6.dp.toPx(), 0f))
            }
            compose.mainClock.advanceTimeBy(1000)
            strip.performTouchInput { up() }
            first.assertIsDisplayed()
            compose.runOnIdle { assertEquals(original, files.value) }
            first.performTouchInput { holdAndDrag(144.dp.toPx()) }
            compose.mainClock.advanceTimeBy(2000)
            compose.runOnIdle { assertEquals(original, files.value) }
            strip.performTouchInput { up() }
            val expected = original.drop(1) + original.first()
            compose.runOnIdle { assertEquals(expected, files.value) }
            first.assertIsDisplayed()
            strip.performTouchInput { swipeRight() }
            first.assertIsNotDisplayed()
            compose.runOnIdle { assertEquals(expected, files.value) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun pendingTilesRetainTheirPlaceAndReorderingRequiresUnlockedReadyFiles() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, OkHttpClient(), "test-only") {}
        val files = listOf(Attachment("a", "a.png"), Attachment("b", "b.png"))
        val items = mutableStateOf(listOf(PendingUpload(1, target, Uri.EMPTY, precedingIds = setOf("a"))))
        val locked = mutableStateOf(false)
        try {
            compose.setContent {
                Box(Modifier.safeDrawingPadding()) {
                    UploadStrip(reader, files, items.value, locked.value, {}, onReorder = { error("Unexpected move") }) {}
                }
            }
            fun left(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.left
            assertTrue(left("detach-a") < left("cancel-upload-1"))
            assertTrue(left("cancel-upload-1") < left("detach-b"))
            val tile = compose.onNodeWithTag("upload-tile-a")
            assertFalse(SemanticsActions.CustomActions in tile.fetchSemanticsNode().config)
            tile.performTouchInput { holdAndDrag(144.dp.toPx()); up() }
            compose.runOnIdle { items.value = emptyList(); locked.value = true }
            assertFalse(SemanticsActions.CustomActions in tile.fetchSemanticsNode().config)
            tile.performTouchInput { holdAndDrag(74.dp.toPx()); up() }
            compose.onNodeWithTag("detach-a").assertIsNotEnabled()
        } finally {
            scope.cancel()
        }
    }

    @Test fun localPicturesStaySquareFromQueueToDraftAndCanBeRemoved() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val bytes = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        val file = Attachment("a".repeat(26), "a-very-long-photo-file-name.png", bytes.size.toLong())
        val release = CountDownLatch(1)
        val uploads = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val result = if (request.method == "POST") {
                request.body!!.writeTo(Buffer())
                uploads.incrementAndGet()
                release.await(15, TimeUnit.SECONDS)
                """{"file_infos":[${file.toJson()}]}""".toResponseBody()
            } else bytes.toResponseBody()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("Synthetic").body(result).build()
        }.build()
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val draft = compose.runOnIdle { composer.open(target) }
        try {
            compose.setContent {
                MaterialTheme {
                    Box(Modifier.safeDrawingPadding()) {
                        UploadStrip(reader, draft.collectAsState().value.files, reader.pending.collectAsState().value,
                            false, { composer.detach(target, it) }) { reader.upload(it, composer) }
                    }
                }
            }
            compose.waitUntil(5000) { !draft.value.loading }
            reader.view(file, {}) { _, first ->
                reader.view(file, {}) { _, second ->
                    val uris = listOf(first, second).map {
                        FileProvider.getUriForFile(context, "${context.packageName}.attachments", it, file.name)
                    }
                    compose.runOnIdle { assertTrue(reader.add(target, uris, composer)) }
                    val (active, queued) = reader.pending.value
                    compose.waitUntil(5000) {
                        uploads.get() == 1 && listOf(active, queued).all {
                            compose.onAllNodesWithTag("upload-photo-pending-${it.key}").fetchSemanticsNodes().isNotEmpty()
                        }
                    }
                    val thumbnail = checkNotNull(reader.thumbnail("pending-${active.key}")?.await())
                    assertTrue(maxOf(thumbnail.width, thumbnail.height) <= 192)
                    compose.onNodeWithTag("upload-progress-${active.key}").assertIsDisplayed()
                    compose.onNodeWithTag("cancel-upload-${queued.key}").performClick()
                    compose.onNodeWithTag("cancel-upload-${queued.key}").assertDoesNotExist()
                    release.countDown()
                    compose.waitUntil(5000) { reader.pending.value.isEmpty() }
                    assertSame(thumbnail, reader.thumbnail(file.id)?.await())
                    compose.onNodeWithTag("upload-photo-${file.id}").assertIsDisplayed()
                        .assertWidthIsEqualTo(68.dp).assertHeightIsEqualTo(68.dp)
                    compose.onNodeWithTag("upload-progress-${active.key}").assertDoesNotExist()
                    compose.onNodeWithTag("detach-${file.id}").performClick()
                    compose.onNodeWithTag("upload-strip").assertDoesNotExist()
                    assertEquals(1, uploads.get())
                }
            }
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun offscreenUploadScrollsIntoViewAndFailedFileOffersRetry() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, OkHttpClient(), "test-only") {}
        val ready = (1..4).map { Attachment("file$it", "report-with-a-long-name-$it.pdf") }
        val pending = mutableStateOf(PendingUpload(7, target, Uri.EMPTY, "long-document-name.pdf", TransferProgress(3, 10),
            precedingIds = ready.map { it.id }.toSet()))
        var retried = 0L
        try {
            compose.setContent {
                MaterialTheme {
                    Box(Modifier.safeDrawingPadding().width(200.dp)) {
                        UploadStrip(reader, ready, listOf(pending.value), false, {}) { retried = it }
                    }
                }
            }
            compose.waitUntil(5000) { compose.onNodeWithTag("upload-progress-7").isDisplayed() }
            compose.onNodeWithTag("cancel-upload-7").assertIsDisplayed()
            compose.runOnIdle { pending.value = pending.value.copy(issue = TransferIssue.Failed) }
            compose.waitUntil(5000) { compose.onNodeWithTag("cancel-upload-7").isDisplayed() }
            compose.onNodeWithTag("retry-upload-7").assertIsDisplayed().performClick()
            assertEquals(7L, retried)
        } finally {
            scope.cancel()
        }
    }
}
