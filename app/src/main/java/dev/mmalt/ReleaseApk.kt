package dev.mmalt

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

internal const val APK_TYPE = "application/vnd.android.package-archive"

// Share a single checked, app-private file. The document picker is an export target only.
internal class ReleaseApk(
    val permitted: (Context) -> Boolean = { it.packageManager.canRequestPackageInstalls() },
    private val download: suspend (PublicRelease, File, (Int) -> Unit) -> Unit = ReleaseCheck::download,
    private val verify: (Context, File, PublicRelease) -> Unit = { ctx, file, item ->
        ctx.packageManager.verifyRelease(file, item)
    },
) {
    suspend fun prepare(
        context: Context, item: PublicRelease, cachedOnly: Boolean, progress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        require(item.digest.matches(Regex("[a-f0-9]{64}")))
        val dir = File(context.cacheDir, "updates")
        require(dir.isDirectory || dir.mkdirs())
        val apk = File(dir, "${item.digest}.apk")
        val stale = System.currentTimeMillis() - 86_400_000L
        dir.listFiles()?.filter { it != apk && it.lastModified() < stale }?.forEach { it.delete() }
        if (apk.isFile) {
            // Recheck after the app has left the foreground, even across process recreation.
            try {
                progress(100)
                apk.inputStream().use { copyRelease(it, discard, item) {} }
                verify(context, apk, item)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                apk.delete()
                throw e
            }
        } else {
            check(!cachedOnly)
            val temp = File.createTempFile("release-", ".apk", dir)
            try {
                download(item, temp, progress) // copyRelease checks size and SHA-256 during transfer.
                verify(context, temp, item)
                currentCoroutineContext().ensureActive()
                check(temp.renameTo(apk))
            } finally {
                temp.delete()
            }
        }
        apk
    }

    private val discard = object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }
}

internal fun Context.releaseInstaller(file: File, item: PublicRelease): Intent {
    val uri = FileProvider.getUriForFile(this, "$packageName.attachments", file, item.name)
    return Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, APK_TYPE)
        clipData = ClipData.newRawUri(item.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
