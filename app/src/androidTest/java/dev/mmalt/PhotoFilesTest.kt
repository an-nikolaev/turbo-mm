package dev.mmalt

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.geometry.Offset
import androidx.core.content.FileProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.math.BigInteger
import java.security.MessageDigest
import java.util.UUID

class PhotoFilesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val inputs = File(context.cacheDir, "opened-attachments").apply { mkdirs() }
    private val outputs = File(context.cacheDir, "photo-edits")
    private val files = mutableListOf<File>()
    private val crop = PhotoEdits(PhotoCrop(bottom = .5f))

    @After fun cleanup() {
        files.forEach { it.delete() }
    }

    private fun input(suffix: String) = File.createTempFile("test-", suffix, inputs).also { files += it }
    private fun File.uri() = FileProvider.getUriForFile(context, "${context.packageName}.attachments", this)
    private fun Uri.output() = File(outputs, requireNotNull(lastPathSegment)).also { files += it }
    private fun Uri.bitmap() = context.contentResolver.openInputStream(this)!!.use { BitmapFactory.decodeStream(it)!! }

    @Test fun cropUsesUprightCoordinatesAndRemovesOriginalExif() = runBlocking<Unit> {
        val file = input(".jpg")
        val pixels = IntArray(120 * 80) { if (it % 120 < 60) Color.RED else Color.BLUE }
        val bitmap = Bitmap.createBitmap(pixels, 120, 80, Bitmap.Config.ARGB_8888)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
        bitmap.recycle()
        ExifInterface(file.absolutePath).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Test Camera")
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val original = file.readBytes()
        val source = file.uri()
        assertTrue(canEditPhoto(context, source))
        val (preview, editable, hash) = loadEditablePhoto(context, source)
        assertEquals(BigInteger(1, MessageDigest.getInstance("SHA-256").digest(original)).toString(16).padStart(64, '0'), hash)
        assertTrue(editable)
        assertEquals(80, preview.width)
        assertEquals(120, preview.height)
        assertTrue(Color.red(preview.getPixel(40, 30)) > 230)
        assertTrue(Color.blue(preview.getPixel(40, 90)) > 230)
        preview.recycle()
        assertEquals(source, exportPhoto(context, source, PhotoEdits(), hash))

        val saved = exportPhoto(context, source, crop, hash)
        val output = saved.output()
        assertEquals("image/jpeg", context.contentResolver.getType(saved))
        val result = saved.bitmap()
        assertEquals(80, result.width)
        assertEquals(60, result.height)
        assertTrue(Color.red(result.getPixel(40, 45)) > 230)
        result.recycle()
        val exif = ExifInterface(output.absolutePath)
        assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        assertNotEquals(ExifInterface.ORIENTATION_ROTATE_90, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun replacingAValidImageAtTheSameUriCannotApplyEditsToTheWrongPhoto() = runBlocking<Unit> {
        val file = input(".png")
        val uri = file.uri()
        fun replace(color: Int) {
            val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
        }
        replace(Color.RED)
        val (preview, _, hash) = loadEditablePhoto(context, uri)
        preview.recycle()
        loadEditablePhoto(context, uri, hash).first.recycle()
        replace(Color.BLUE)
        assertTrue(canEditPhoto(context, uri))
        assertTrue(runCatching { loadEditablePhoto(context, uri, hash) }.isFailure)
        assertTrue(runCatching { exportPhoto(context, uri, crop, hash) }.isFailure)
        assertTrue(runCatching { exportPhoto(context, uri, PhotoEdits(), hash) }.isFailure)
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun uneditedExternalImageIsFrozenBeforeUpload() = runBlocking<Unit> {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_gphone"))
        val resolver = context.contentResolver
        val bytes = instrumentation.context.assets.open("preview.gif").use { it.readBytes() }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "test-${UUID.randomUUID()}.gif")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/gif")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        val copy = try {
            resolver.openOutputStream(uri)!!.use { it.write(bytes) }
            val thumbnail = loadPhotoPreview(context, uri, 96)
            assertNotEquals(Bitmap.Config.HARDWARE, thumbnail.config)
            thumbnail.recycle()
            exportPhoto(context, uri, PhotoEdits()).also { it.output() }
        } finally {
            resolver.delete(uri, null, null)
        }
        assertEquals("${context.packageName}.attachments", copy.authority)
        assertArrayEquals(bytes, resolver.openInputStream(copy)!!.use { it.readBytes() })
    }

    @Test fun previewIsSampledButExportKeepsScreenshotResolutionAndAlpha() = runBlocking<Unit> {
        val file = input(".png")
        val bitmap = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val source = file.uri()
        for (size in listOf(96, 1600)) {
            val preview = loadPhotoPreview(context, source, size)
            assertTrue(preview.width in 1..size)
            assertTrue(kotlin.math.abs(preview.width - 2 * preview.height) <= 1)
            assertNotEquals(Bitmap.Config.HARDWARE, preview.config)
            preview.recycle()
        }
        val fill = PhotoMark.Shape(PhotoTool.Fill, Offset(.2f, .2f), Offset(.8f, .8f), androidx.compose.ui.graphics.Color.Red)
        val saved = exportPhoto(context, source, PhotoEdits(marks = listOf(fill)))
        saved.output()
        assertEquals("image/png", context.contentResolver.getType(saved))
        val result = saved.bitmap()
        assertEquals(2000, result.width)
        assertEquals(1000, result.height)
        assertEquals(Color.TRANSPARENT, result.getPixel(0, 0))
        assertEquals(Color.RED, result.getPixel(1000, 500))
        result.recycle()
    }

    @Test fun pastedAnimationRemainsByteIdenticalAndCannotBeFlattenedEvenWithWrongName() = runBlocking<Unit> {
        val bytes = instrumentation.context.assets.open("preview.gif").use { it.readBytes() }
        val source = input(".jpg").apply { writeBytes(bytes) }.uri()
        val pasted = copyPastedPhoto(context, source)
        val file = pasted.output()
        assertEquals("image/gif", context.contentResolver.getType(pasted))
        assertArrayEquals(bytes, file.readBytes())
        assertFalse(canEditPhoto(context, source))
        val (preview, editable) = loadEditablePhoto(context, pasted)
        assertFalse(editable)
        preview.recycle()
        assertEquals(pasted, exportPhoto(context, pasted, PhotoEdits()))
        assertTrue(runCatching { exportPhoto(context, pasted, crop) }.isFailure)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun invalidAndOversizeFilesAreRejectedBeforeCopying() = runBlocking<Unit> {
        val fake = input(".png")
        val pdf = PdfDocument()
        try {
            pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(32, 32, 1).create()))
            fake.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        val huge = input(".gif").apply {
            instrumentation.context.assets.open("preview.gif").use { writeBytes(it.readBytes()) }
            RandomAccessFile(this, "rw").use { it.setLength(33L * 1024 * 1024) }
        }
        for (file in listOf(fake, huge)) {
            val uri = file.uri()
            assertFalse(canEditPhoto(context, uri))
            assertTrue(runCatching { loadPhotoPreview(context, uri) }.isFailure)
            assertTrue(runCatching { copyPastedPhoto(context, uri) }.isFailure)
            assertTrue(runCatching { exportPhoto(context, uri, PhotoEdits()) }.isFailure)
            assertTrue(runCatching { exportPhoto(context, uri, crop) }.isFailure)
        }
    }

    @Test fun cleanupOnlyTouchesExactPrivateUrisAndExpiredCopies() = runBlocking<Unit> {
        val original = input(".gif")
        instrumentation.context.assets.open("preview.gif").use { original.writeBytes(it.readBytes()) }
        val source = original.uri()
        val pasted = copyPastedPhoto(context, source)
        val recent = pasted.output()
        val stale = copyPastedPhoto(context, source).output()
        val unrelated = File.createTempFile("unrelated-", ".jpg", outputs).also { files += it }
        val old = System.currentTimeMillis() - 2L * 86_400_000
        assertTrue(stale.setLastModified(old))
        assertTrue(unrelated.setLastModified(old))
        context.trimEditedPhotos()
        assertFalse(stale.exists())
        context.deleteEditedPhoto(source)
        context.deleteEditedPhoto(unrelated.uri())
        context.deleteEditedPhoto(pasted.buildUpon().authority("other.provider").build())
        context.deleteEditedPhoto(pasted.buildUpon().appendQueryParameter("name", "wrong").build())
        assertTrue(original.exists())
        assertTrue(unrelated.exists())
        assertTrue(recent.exists())
        context.deleteEditedPhoto(pasted)
        assertFalse(recent.exists())
    }
}
