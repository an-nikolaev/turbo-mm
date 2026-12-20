package dev.mmalt

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class UploadPickerTest {
    @get:Rule val compose = createComposeRule()
    private val first = Uri.parse("content://test.invalid/1")
    private val second = Uri.parse("content://test.invalid/2")
    private val added = mutableListOf<List<Uri>>()

    // Run the actual result parsers without opening the device gallery or accessing real files.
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
                        UploadPicker(enabled = enabled, remaining = remaining) { added += it; true }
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

    @Test fun mediaRequestsUseRemainingSlotsAndSeparateFiltersAndIgnoreCancellation() {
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

    @Test fun oneSlotUsesSingleMediaPickerAndReturnsOneUri() {
        show(remaining = 1, language = UiStrings.Russian) { contract, input ->
            assertTrue(contract is PickVisualMedia)
            val request = input as PickVisualMediaRequest
            assertEquals(PickVisualMedia.ImageOnly, request.mediaType)
            assertFalse(request.isOrderedSelection)
            listOf(first)
        }
        choose("photo", "Фото")
        compose.runOnIdle { assertEquals(listOf(listOf(first)), added) }
    }

    @Test fun fileAllowsAnyDocumentAndUnavailableGalleryFallsBackToFilteredDocuments() {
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
        choose("video", "Видео")
        compose.runOnIdle {
            assertEquals(2, attempts)
            assertEquals(listOf("*/*", "image/*", "video/*"), mimeTypes)
            assertEquals(List(3) { listOf(first, second) }, added)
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
