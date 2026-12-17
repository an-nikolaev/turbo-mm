package dev.mmalt

import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.mmalt.ReleaseCheckResult as CheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

private const val RELEASE_CERT = "a56a213c5d9028382639065f5e57d595dc753cad023893f429a343af732a9a15"

@Suppress("DEPRECATION")
internal fun PackageManager.verifyRelease(file: File, release: PublicRelease) {
    val modern = Build.VERSION.SDK_INT >= 28
    val flags = if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val info = requireNotNull(getPackageArchiveInfo(file.path, flags))
    require(info.packageName == "dev.mmalt.turbo" && info.versionName == release.version)
    val code = if (modern) info.longVersionCode else info.versionCode.toLong()
    require(code > BuildConfig.VERSION_CODE)
    val signatures = if (modern) info.signingInfo?.apkContentsSigners else info.signatures
    val key = requireNotNull(signatures?.singleOrNull())
    require(MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).releaseHash() == RELEASE_CERT)
}

private enum class ReleaseCheckResult { Idle, Checking, Absent, Current, Available, Error, Downloading, Saving, Failed, Saved }

@Composable
internal fun ReleaseUpdates(check: suspend () -> PublicRelease? = { ReleaseCheck.latest() }) {
    val ui = LocalStrings.current
    val monitor = LocalUpdates.current
    val context = LocalContext.current
    val external = rememberExternalLink()
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf(CheckResult.Idle) }
    var release by remember { mutableStateOf<PublicRelease?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var verified by rememberSaveable { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { uri ->
        val name = verified
        verified = null
        if (name != null && name.startsWith("release-") && '/' !in name && name.endsWith(".apk")) {
            result = CheckResult.Saving
            task = scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val file = File(context.cacheDir, name)
                        try {
                            if (uri != null) {
                                require(uri.scheme == "content")
                                file.inputStream().use { input ->
                                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { input.copyTo(it) }
                                }
                            }
                        } finally {
                            file.delete()
                        }
                    }
                    result = if (uri != null) CheckResult.Saved else if (release != null) CheckResult.Available else CheckResult.Idle
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    result = CheckResult.Failed
                }
            }
        }
    }

    val busy = result == CheckResult.Checking || result == CheckResult.Downloading
    // A six-hour check can finish while the settings screen is still open.
    // Leave in-flight transfers alone, but never offer a superseded download.
    val announced = monitor?.available
    LaunchedEffect(announced, result, verified) {
        if (monitor == null || busy || verified != null || result == CheckResult.Saving) return@LaunchedEffect
        if (release?.version != announced && (release != null || result != CheckResult.Error)) {
            release = null
            result = CheckResult.Idle
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).testTag("release-updates")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(ui.peopleText("Updates", "Обновления") + " · " + BuildConfig.VERSION_NAME, Modifier.weight(1f))
            UpdateDot("release-update-dot")
            if (result == CheckResult.Saving || verified != null) CircularProgressIndicator(Modifier.size(20.dp))
            else if (busy) TextButton(onClick = {
                task?.cancel()
                result = if (release != null) CheckResult.Available else CheckResult.Idle
            }) { Text(ui.cancel) }
            else TextButton(modifier = Modifier.testTag("release-check"), onClick = {
                release = null
                result = CheckResult.Checking
                task = scope.launch {
                    try {
                        val found = check()
                        monitor?.checked(found)
                        result = when {
                            found == null -> CheckResult.Absent
                            !found.newerThan(BuildConfig.VERSION_NAME) -> CheckResult.Current
                            else -> {
                                release = found
                                CheckResult.Available
                            }
                        }
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        result = CheckResult.Error
                    }
                }
            }) { Text(ui.peopleText("Check", "Проверить")) }
        }
        val label = when (result) {
            CheckResult.Idle -> monitor?.available?.let {
                ui.channelText("Доступна версия $it. Нажмите «Проверить» для загрузки.",
                    "Version $it is available. Tap Check to download.")
            } ?: if (monitor?.enabled == true) ui.channelText("Источник обновлений — GitHub Releases", "Updates from GitHub Releases")
            else ui.peopleText("Check GitHub Releases manually", "Проверка GitHub Releases вручную")
            CheckResult.Checking -> ui.peopleText("Checking GitHub…", "Проверяем GitHub…")
            CheckResult.Absent -> ui.peopleText("No public releases found", "Публичных релизов пока нет")
            CheckResult.Current -> ui.peopleText("Up to date", "Установлена актуальная версия")
            CheckResult.Available -> {
                val hint = if (BuildConfig.APPLICATION_ID == "dev.mmalt.turbo") ""
                    else ui.peopleText(" · Installs as a separate app", " · Установится отдельным приложением")
                ui.peopleText("New version", "Новая версия") + " " + release?.version + hint
            }
            CheckResult.Error -> ui.peopleText("Could not check for updates", "Не удалось проверить обновления")
            CheckResult.Downloading -> if (progress == 100) ui.peopleText("Verifying APK…", "Проверка APK…")
                else ui.peopleText("Downloading", "Загрузка") + " $progress%"
            CheckResult.Saving -> ui.peopleText("Saving APK…", "Сохранение APK…")
            CheckResult.Failed -> ui.peopleText("Could not download, verify or save the APK", "Не удалось скачать, проверить или сохранить APK")
            CheckResult.Saved -> ui.peopleText("Verified and saved. Open the APK to install.", "APK проверен и сохранён. Откройте файл для установки.")
        }
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (result == CheckResult.Downloading) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
        if (result == CheckResult.Available || result == CheckResult.Failed || result == CheckResult.Error) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                release?.let { item ->
                    TextButton(onClick = {
                        progress = 0
                        result = CheckResult.Downloading
                        task = scope.launch {
                            var pending: File? = null
                            try {
                                val name = withContext(Dispatchers.IO) {
                                    val dir = context.cacheDir
                                    val stale = System.currentTimeMillis() - 86_400_000L
                                    dir.listFiles()?.filter { it.name.startsWith("release-") && it.name.endsWith(".apk") &&
                                        it.lastModified() < stale }?.forEach { it.delete() }
                                    val file = File.createTempFile("release-", ".apk", dir)
                                    pending = file
                                    ReleaseCheck.download(item, file) { progress = it }
                                    context.packageManager.verifyRelease(file, item)
                                    file.name
                                }
                                verified = name
                                save.launch(item.name)
                                pending = null
                            } catch (_: Exception) {
                                currentCoroutineContext().ensureActive()
                                verified = null
                                result = CheckResult.Failed
                            } finally {
                                pending?.delete()
                            }
                        }
                    }, modifier = Modifier.testTag("release-download")) {
                        Text(ui.peopleText("Download APK", "Скачать APK"))
                    }
                }
                TextButton(onClick = { external(RELEASES_PAGE) }) { Text("GitHub") }
            }
        }
    }
}
