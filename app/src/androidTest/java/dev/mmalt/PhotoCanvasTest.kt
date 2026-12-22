package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PhotoCanvasTest {
    @get:Rule val compose = createComposeRule()
    private var applied: PhotoEdits? = null
    private var cancelled = false

    private fun open() {
        val photo = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    Box(Modifier.safeDrawingPadding()) {
                        PhotoEditor(photo, PhotoEdits(), { applied = it }, { cancelled = true })
                    }
                }
            }
        }
    }

    private fun tag(name: String) = compose.onNodeWithTag("photo-$name")

    private fun diagonal() = tag("canvas").performTouchInput {
        val d = minOf(center.x, center.y) * .45f
        swipe(center - Offset(d, d), center + Offset(d, d))
    }

    @Test fun exportKeepsSourceIntactAndAlignsMarksWithCropAtEitherResolution() {
        val edits = PhotoEdits(PhotoCrop(.25f, .1f, .75f, .9f), listOf(
            PhotoMark.Shape(PhotoTool.Fill, Offset(.60f, .65f), Offset(.40f, .35f), Color.Black),
            PhotoMark.Shape(PhotoTool.Frame, Offset(.30f, .2f), Offset(.70f, .8f), Color.Blue),
            PhotoMark.Shape(PhotoTool.Arrow, Offset(.32f, .72f), Offset(.68f, .72f), Color.Green),
            PhotoMark.Stroke(listOf(Offset(.34f, .28f), Offset(.66f, .28f)), Color.Red),
        ))
        for (scale in 1..2) {
            val source = Bitmap.createBitmap(800 * scale, 400 * scale, Bitmap.Config.ARGB_8888)
            source.eraseColor(Color.White.toArgb())
            val copy = renderEditedPhoto(source, PhotoEdits())
            assertNotSame(source, copy)
            assertTrue(source.sameAs(copy))
            val output = renderEditedPhoto(source, edits)
            assertEquals(400 * scale, output.width)
            assertEquals(320 * scale, output.height)
            fun pixel(x: Int, y: Int) = output.getPixel(x * scale, y * scale)
            assertEquals(Color.Black.toArgb(), pixel(200, 160))
            assertEquals(Color.Blue.toArgb(), pixel(40, 160))
            assertEquals(Color.Green.toArgb(), pixel(200, 248))
            assertEquals(Color.Red.toArgb(), pixel(200, 72))
            // The top of the fill after cropping is (.35 - .10) * 400 = 100.
            assertEquals(Color.White.toArgb(), pixel(200, 95))
            assertEquals(Color.Black.toArgb(), pixel(200, 105))
            assertTrue(source.sameAs(copy))
        }
    }

    @Test fun brushAndShapesKeepColorsAndOrderAcrossCropUndoAndRedo() {
        open()
        tag("color-0").assertIsSelected()
        diagonal()
        tag("color-7").performClick()
        for (tool in listOf("Arrow", "Frame", "Fill", "Crop")) {
            tag("tool-$tool").performClick()
            diagonal()
        }
        tag("reset-crop").performClick()
        tag("undo").performClick()
        tag("redo").performClick()
        tag("undo").performClick()
        tag("apply").performClick()
        compose.runOnIdle {
            val result = checkNotNull(applied)
            assertTrue(result.changed)
            assertEquals(.45f, result.crop.width, .02f)
            assertEquals(.45f, result.crop.height, .02f)
            assertEquals(Color.Red, (result.marks.first() as PhotoMark.Stroke).color)
            val shapes = result.marks.filterIsInstance<PhotoMark.Shape>()
            assertEquals(listOf(PhotoTool.Arrow, PhotoTool.Frame, PhotoTool.Fill), shapes.map { it.tool })
            assertTrue(shapes.all { it.color == Color.Black })
        }
    }

    @Test fun pinchDoesNotLeaveAStrokeAndCancelNeverAppliesChanges() {
        open()
        tag("canvas").performTouchInput {
            val distance = Offset(minOf(center.x, center.y) * .2f, 0f)
            down(0, center - distance)
            moveTo(0, center - distance * 1.2f)
            down(1, center + distance)
            moveTo(0, center - distance * 2f)
            moveTo(1, center + distance * 2f)
            up(1)
            up(0)
        }
        tag("undo").assertIsNotEnabled()
        diagonal()
        tag("undo").assertIsEnabled()
        tag("cancel").performClick()
        compose.runOnIdle {
            assertTrue(cancelled)
            assertNull(applied)
        }
    }

    @Test fun insertedTextCanBeDraggedWithoutCreatingAnotherLabel() {
        open()
        tag("tool-Text").performClick()
        tag("canvas").performTouchInput { click(center) }
        tag("label-text").performTextReplacement("Note")
        tag("label-save").performClick()
        tag("canvas").performTouchInput { swipe(center, center + Offset(minOf(center.x, center.y) * .4f, 0f)) }
        tag("apply").performClick()
        compose.runOnIdle {
            val label = checkNotNull(applied).marks.single() as PhotoMark.Label
            assertEquals("Note", label.text)
            assertEquals(.7f, label.position.x, .02f)
            assertEquals(.5f, label.position.y, .02f)
        }
    }
}
