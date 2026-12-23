package dev.mmalt

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class UploadPickerTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtures = mutableListOf<File>()
    private val added = mutableListOf<List<Uri>>()
    private val loading = mutableStateOf(false)
    private val occupied = mutableStateOf(0)

    private fun photo(color: Int): Uri {
        val directory = File(context.cacheDir, "picker-fixtures").apply { mkdirs() }
        val file = File.createTempFile("picker-test-", ".png", directory)
        fixtures += file
        val image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
        return FileProvider.getUriForFile(context, "${context.packageName}.pickerfixtures", file)
    }

    private fun decode(uri: Uri): Bitmap = checkNotNull(context.contentResolver.openInputStream(uri)).use {
        checkNotNull(BitmapFactory.decodeStream(it))
    }

    @After fun cleanUp() {
        added.flatten().forEach { context.deleteEditedPhoto(it) }
        fixtures.forEach { it.delete() }
    }

    // Run the actual result parsers without opening the device gallery.
    private fun show(
        remaining: Int = 3, enabled: Boolean = true, language: UiStrings = UiStrings.English,
        select: (ActivityResultContract<*, *>, Any?) -> List<Uri>,
    ) {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
                ) {
                    val files = select(contract, input)
                    if (files.isEmpty()) {
                        dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                        return
                    }
                    val result = Intent().apply {
                        if (files.size == 1) data = files.first()
                        else clipData = ClipData.newRawUri("test", files.first()).apply {
                            files.drop(1).forEach { addItem(ClipData.Item(it)) }
                        }
                    }
                    dispatchResult(requestCode, Activity.RESULT_OK, result)
                }
            }
        }
        compose.setContent {
            val base = LocalContext.current
            val context = remember(base) {
                object : ContextWrapper(base) {
                    override fun getSystemService(name: String): Any? =
                        if (name == Context.CLIPBOARD_SERVICE) null else super.getSystemService(name)
                }
            }
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner,
                LocalContext provides context, LocalStrings provides language) {
                MaterialTheme {
                    Box(Modifier.safeDrawingPadding()) {
                        val ready = enabled && !loading.value
                        val slots = remaining - occupied.value
                        val preview = rememberPhotoPreview(ready, slots) { added += it; true }
                        UploadPicker(ready, slots, preview) { added += it; true }
                    }
                }
            }
        }
    }

    private fun choose(tag: String, label: String) {
        compose.onNodeWithTag("attach").performClick()
        compose.onNodeWithTag("paste-image").assertDoesNotExist()
        compose.onNodeWithTag("attach-$tag").assertIsDisplayed().assertTextEquals(label).performClick()
        compose.onNodeWithTag("attach-$tag").assertDoesNotExist()
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled()
    }

    private fun attachPhotos() {
        ready("photo-attach").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("photo-preview").fetchSemanticsNodes().isEmpty() }
    }

    // The app copies the exact validated bytes from an external picker before enqueueing.
    private fun assertCopies(originals: List<Uri>, uploaded: List<Uri>) {
        fun read(uri: Uri) = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        assertEquals(originals.size, uploaded.size)
        originals.zip(uploaded).forEach { (source, copy) ->
            assertEquals("${context.packageName}.attachments", copy.authority)
            assertArrayEquals(read(source), read(copy))
        }
    }

    private fun brushSecondPhoto() {
        ready("photo-thumb-1").performClick()
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        ready("photo-edit").performClick()
        compose.onNodeWithTag("photo-editor").assertIsDisplayed()
        compose.onNodeWithTag("photo-tool-Brush").performClick()
        compose.onNodeWithTag("photo-canvas").performTouchInput {
            swipe(percentOffset(.35f, .5f), percentOffset(.65f, .5f), 300L)
        }
        compose.onNodeWithTag("photo-apply").performClick()
        compose.onNodeWithTag("photo-editor").assertDoesNotExist()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    @Test fun mediaRequestsUseRemainingSlotsAndSeparateFiltersAndIgnoreCancellation() {
        val first = photo(Color.BLUE)
        val second = photo(Color.GREEN)
        val filters = mutableListOf<PickVisualMedia.VisualMediaType>()
        show { contract, input ->
            assertTrue(contract is PickMultipleVisualMedia)
            val request = input as PickVisualMediaRequest
            assertEquals(3, request.maxItems)
            assertTrue(request.isOrderedSelection)
            filters += request.mediaType
            if (filters.size == 1) emptyList() else listOf(second, first)
        }
        choose("photo", "Photo")
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        choose("video", "Video")
        compose.runOnIdle {
            assertEquals(listOf(PickVisualMedia.ImageOnly, PickVisualMedia.VideoOnly), filters)
            assertEquals(listOf(listOf(second, first)), added)
        }
    }

    @Test fun mixedSelectionWithAPrivateUriNeverPreviewsOrQueuesAnyFiles() {
        val external = photo(Color.GREEN)
        val own = Uri.parse("content://10@${context.packageName}.attachments/photo-edits/test.png")
        show { _, _ -> listOf(external, own) }
        choose("photo", "Photo")
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        choose("video", "Video")
        choose("file", "File")
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    @Test fun singlePrivatePhotoIsRejectedBeforePreview() {
        show(remaining = 1) { _, _ ->
            listOf(Uri.parse("content://${context.packageName}.attachments/photo-edits/test.png"))
        }
        choose("photo", "Photo")
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    @Test fun oneSlotUsesSingleMediaPickerAndReturnsOneUri() {
        val first = photo(Color.BLUE)
        show(remaining = 1, language = UiStrings.Russian) { contract, input ->
            assertTrue(contract is PickVisualMedia)
            val request = input as PickVisualMediaRequest
            assertEquals(PickVisualMedia.ImageOnly, request.mediaType)
            assertFalse(request.isOrderedSelection)
            listOf(first)
        }
        choose("photo", "Фото")
        ready("photo-attach").assertTextEquals("Прикрепить")
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        attachPhotos()
        assertCopies(listOf(first), compose.runOnIdle { added.single() })
    }

    @Test fun galleryUsesRestoredDraftForOneThreeAndTenPhotos() {
        val files = List(10) { photo(Color.rgb(it * 25, 0, 255)) }
        val counts = listOf(1, 3, 10)
        loading.value = true
        show(remaining = 10) { contract, _ ->
            assertTrue(contract is PickMultipleVisualMedia)
            files.take(counts[added.size])
        }
        compose.onNodeWithTag("attach").assertIsNotEnabled()
        compose.runOnIdle { loading.value = false }
        for (count in counts) {
            choose("photo", "Photo")
            compose.onNodeWithTag("photo-preview").assertIsDisplayed()
            attachPhotos()
            assertCopies(files.take(count), compose.runOnIdle { added.last() })
        }
    }

    @Test fun oversizedSelectionIsRejectedUntilAnotherSlotIsFreed() {
        val files = List(3) { photo(Color.GREEN) }
        val limits = mutableListOf<Int>()
        show(remaining = 10) { _, input ->
            limits += (input as PickVisualMediaRequest).maxItems
            files
        }
        compose.runOnIdle { occupied.value = 8 }
        choose("photo", "Photo")
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(added.isEmpty())
            occupied.value = 7
        }
        choose("photo", "Photo")
        attachPhotos()
        compose.runOnIdle { assertEquals(listOf(2, 3), limits) }
        assertCopies(files, compose.runOnIdle { added.single() })
    }

    @Test fun photoFallbackAlsoUsesRestoredDraft() {
        val file = photo(Color.GREEN)
        loading.value = true
        show { contract, _ ->
            if (contract is PickMultipleVisualMedia) throw ActivityNotFoundException()
            assertTrue(contract is OpenMultipleDocuments)
            listOf(file)
        }
        compose.onNodeWithTag("attach").assertIsNotEnabled()
        compose.runOnIdle { loading.value = false }
        choose("photo", "Photo")
        compose.onNodeWithTag("photo-preview").assertIsDisplayed()
        attachPhotos()
        assertCopies(listOf(file), compose.runOnIdle { added.single() })
    }

    @Test fun cancellingPreviewDoesNotAttachOrChangePhoto() {
        val original = photo(Color.BLUE)
        show { _, _ -> listOf(original) }
        choose("photo", "Photo")
        ready("photo-attach")
        compose.onNodeWithTag("photo-cancel").performClick()
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        assertEquals(Color.BLUE, decode(original).getPixel(128, 128))
    }

    @Test fun editedCopyAndUntouchedOriginalAttachTogetherInSelectionOrder() {
        val first = photo(Color.BLUE)
        val second = photo(Color.GREEN)
        show { _, _ -> listOf(second, first) }
        choose("photo", "Photo")
        brushSecondPhoto()
        attachPhotos()
        val result = compose.runOnIdle { added.single() }
        assertEquals(2, result.size)
        assertCopies(listOf(second), result.take(1))
        assertNotEquals(first, result[1])
        val copy = decode(result[1])
        assertEquals(Color.BLUE, copy.getPixel(0, 0))
        assertNotEquals(Color.BLUE, copy.getPixel(128, 128))
        assertEquals(Color.BLUE, decode(first).getPixel(128, 128))
    }

    @Test fun unreadablePhotoBlocksAttachUntilRemoved() {
        val broken = photo(Color.BLUE)
        fixtures.single().writeBytes(byteArrayOf(0))
        val valid = photo(Color.GREEN)
        show { _, _ -> listOf(broken, valid) }
        choose("photo", "Photo")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Could not open photo").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("photo-attach").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        compose.onNodeWithTag("photo-remove").performClick()
        attachPhotos()
        assertCopies(listOf(valid), compose.runOnIdle { added.single() })
    }

    @Test fun confirmationValidatesEvenAnUnopenedSecondPhoto() {
        val first = photo(Color.GREEN)
        val second = photo(Color.BLUE)
        fixtures.last().writeText("%PDF-1.7")
        show { _, _ -> listOf(first, second) }
        choose("photo", "Photo")
        ready("photo-attach").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Could not attach photos. Check the draft and try again.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        ready("photo-cancel").performClick()
    }

    @Test fun failedExportKeepsPreviewAndDoesNotAttachPartialAlbum() {
        val first = photo(Color.GREEN)
        val second = photo(Color.BLUE)
        show { _, _ -> listOf(first, second) }
        choose("photo", "Photo")
        brushSecondPhoto()
        // Simulate losing access to the original after editing the in-memory preview.
        assertTrue(fixtures.last().delete())
        ready("photo-attach").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Could not attach photos. Check the draft and try again.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        ready("photo-cancel").performClick()
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
    }

    @Test fun fileAllowsAnyDocumentAndUnavailableGalleryFallsBackToFilteredDocuments() {
        val first = photo(Color.BLUE)
        val second = photo(Color.GREEN)
        val mimeTypes = mutableListOf<String>()
        var attempts = 0
        show(language = UiStrings.Russian) { contract, input ->
            if (contract is PickMultipleVisualMedia) {
                attempts++
                throw ActivityNotFoundException()
            }
            assertTrue(contract is OpenMultipleDocuments)
            mimeTypes += (input as Array<*>).single() as String
            listOf(first, second)
        }
        choose("file", "Файл")
        choose("photo", "Фото")
        compose.runOnIdle { assertEquals(listOf(listOf(first, second)), added) }
        attachPhotos()
        assertCopies(listOf(first, second), compose.runOnIdle { added[1] })
        choose("video", "Видео")
        compose.runOnIdle {
            assertEquals(2, attempts)
            assertEquals(listOf("*/*", "image/*", "video/*"), mimeTypes)
            assertEquals(3, added.size)
            assertEquals(listOf(first, second), added.last())
        }
    }

    @Test fun cancellingFilePickerKeepsComposerEmpty() {
        var launches = 0
        show { contract, input ->
            assertTrue(contract is OpenMultipleDocuments)
            assertEquals(listOf("*/*"), (input as Array<*>).toList())
            launches++
            emptyList()
        }
        choose("file", "File")
        compose.runOnIdle {
            assertEquals(1, launches)
            assertTrue(added.isEmpty())
        }
    }

    @Test fun noRemainingSlotsDisablesAttachmentMenu() {
        show(remaining = 0) { _, _ -> error("Unexpected picker launch") }
        compose.onNodeWithTag("attach").assertIsNotEnabled()
    }

    @Test fun lockedComposerDisablesAttachmentMenu() {
        show(enabled = false) { _, _ -> error("Unexpected picker launch") }
        compose.onNodeWithTag("attach").assertIsNotEnabled()
        compose.onNodeWithTag("attach-photo").assertDoesNotExist()
    }
}
