package dev.mmalt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class PhotoRotationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val added = mutableListOf<List<Uri>>()

    private fun pastedPhoto(): Uri {
        val directory = File(context.cacheDir, "opened-attachments").apply { mkdirs() }
        val file = File.createTempFile("rotation-test-", ".png", directory)
        try {
            val image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.BLUE)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", file)
            return runBlocking { copyPastedPhoto(context, uri) }
        } finally {
            file.delete()
        }
    }

    private fun ComponentActivity.host(source: Uri) {
        setContent {
            MaterialTheme {
                val preview = rememberPhotoPreview(true, 1) { added += it; true }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Button(onClick = { check(preview(listOf(source))) }) { Text("Pick photo") }
                }
            }
        }
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled()
    }

    @Test fun recreationPreservesUnappliedDrawingAndThenPreviewUntilAttached() {
        val source = pastedPhoto()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        // Install the same composition before the first frame of every instance. Only the test
        // clicks Pick, so a new Activity cannot silently reopen the original image.
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is ComponentActivity &&
                activity.javaClass == ComponentActivity::class.java) activity.host(source)
        }
        try {
            monitor.addLifecycleCallback(callback)
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                compose.onNodeWithText("Pick photo").performClick()
                ready("photo-edit").performClick()
                compose.onNodeWithTag("photo-tool-Fill").performClick()
                compose.onNodeWithTag("photo-canvas").performTouchInput {
                    val d = minOf(center.x, center.y) * .4f
                    swipe(center - Offset(d, d), center + Offset(d, d))
                }
                compose.onNodeWithTag("photo-undo").assertIsEnabled()

                scenario.recreate()
                ready("photo-editor")
                ready("photo-undo")
                compose.runOnIdle { assertTrue(added.isEmpty()) }
                ready("photo-apply").performClick()
                ready("photo-attach")

                scenario.recreate()
                ready("photo-attach")
                compose.onNodeWithTag("photo-editor").assertDoesNotExist()
                compose.runOnIdle { assertTrue(added.isEmpty()) }
                compose.onNodeWithTag("photo-attach").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("photo-preview").fetchSemanticsNodes().isEmpty() }
                val copy = compose.runOnIdle { added.single().single() }
                assertNotEquals(source, copy)
                val result = checkNotNull(context.contentResolver.openInputStream(copy)).use {
                    checkNotNull(BitmapFactory.decodeStream(it))
                }
                assertEquals(Color.RED, result.getPixel(128, 128))
                assertEquals(Color.BLUE, result.getPixel(0, 0))
                result.recycle()
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            context.deleteEditedPhoto(source)
            added.flatten().forEach { context.deleteEditedPhoto(it) }
        }
    }
}
