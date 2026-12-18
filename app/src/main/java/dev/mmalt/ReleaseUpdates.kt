package dev.mmalt

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import dev.mmalt.ReleaseCheckResult as CheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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

private enum class ReleaseCheckResult {
    Idle, Checking, Absent, Current, Available, Error, Downloading, Saving, Failed, Saved,
    Ready, PermissionDenied, InstallerUnavailable,
}

private enum class ApkStep { Install, Permission, AfterPermission, Save, Destination }

@Composable
internal fun ReleaseUpdates(
    apk: ReleaseApk = remember { ReleaseApk() }, check: suspend () -> PublicRelease? = { ReleaseCheck.latest() },
) {
    val ui = LocalStrings.current
    val monitor = LocalUpdates.current
    val context = LocalContext.current
    val external = rememberExternalLink()
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var release by rememberSaveable { mutableStateOf<PublicRelease?>(null) }
    var step by rememberSaveable { mutableStateOf<ApkStep?>(null) }
    var result by remember { mutableStateOf(if (release == null) CheckResult.Idle else CheckResult.Available) }
    var task by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Some Android versions return RESULT_CANCELED even after the switch was enabled.
        if (step == ApkStep.Permission) step = ApkStep.AfterPermission
    }
    val install = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Hand-off to the installer does not imply that the user installed the update.
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(APK_TYPE)) { uri ->
        if (step == ApkStep.Destination) {
            // Consume the picker result once. Never truncate the document a second time on rotation.
            step = null
            val item = release
            if (uri == null || item == null) result = CheckResult.Ready
            else {
                result = CheckResult.Saving
                scope.launch {
                    try {
                        withContext(Dispatchers.IO + NonCancellable) {
                            require(uri.scheme == "content")
                            val file = apk.prepare(context, item, cachedOnly = true) {}
                            file.inputStream().use { input ->
                                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { input.copyTo(it) }
                            }
                        }
                        result = CheckResult.Saved
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        result = CheckResult.Failed
                    }
                }
            }
        }
    }
    // Only a user action arms this flow. Waiting for an external activity must survive recreation.
    LaunchedEffect(step) {
        val action = step ?: return@LaunchedEffect
        if (action == ApkStep.Permission || action == ApkStep.Destination) return@LaunchedEffect
        val item = release ?: run { step = null; return@LaunchedEffect }
        progress = 0
        result = CheckResult.Downloading
        try {
            val file = apk.prepare(context, item, action == ApkStep.AfterPermission) {
                progress = it
            }
            lifecycle.withResumed {
                if (step != action) return@withResumed
                check(file.isFile && file.length() == item.bytes)
                result = CheckResult.Ready
                when {
                    action == ApkStep.Save -> {
                        step = ApkStep.Destination
                        save.launch(item.name)
                    }
                    apk.permitted(context) -> {
                        step = null
                        install.launch(context.releaseInstaller(file, item))
                    }
                    action == ApkStep.AfterPermission -> {
                        step = null
                        result = CheckResult.PermissionDenied
                    }
                    else -> {
                        step = ApkStep.Permission
                        permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", context.packageName, null)))
                    }
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            result = if (result == CheckResult.Ready && action != ApkStep.Save) CheckResult.InstallerUnavailable
                else CheckResult.Failed
            step = null
        }
    }

    val busy = result == CheckResult.Checking || result == CheckResult.Downloading
    // A six-hour check can finish while the settings screen is still open.
    // Leave in-flight transfers alone, but never offer a superseded download.
    val announced = monitor?.available
    LaunchedEffect(announced, result, step) {
        if (monitor == null || busy || step != null || result == CheckResult.Saving) return@LaunchedEffect
        if (!monitor.enabled && announced == null && release != null) return@LaunchedEffect
        if (release?.version != announced && (release != null || result != CheckResult.Error)) {
            release = null
            result = CheckResult.Idle
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).testTag("release-updates")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(ui.peopleText("Updates", "Обновления") + " · " + BuildConfig.VERSION_NAME, Modifier.weight(1f))
            UpdateDot("release-update-dot")
            if (result == CheckResult.Saving || step != null && !busy) CircularProgressIndicator(Modifier.size(20.dp))
            else if (busy) TextButton(onClick = {
                task?.cancel()
                step = null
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
            CheckResult.Saved -> ui.channelText("Копия APK сохранена.", "APK copy saved.")
            CheckResult.Ready -> ui.channelText("APK проверен и готов к установке.", "APK verified and ready to install.")
            CheckResult.PermissionDenied -> ui.channelText(
                "Установка из Turbo MM не разрешена. Разрешите её при повторной попытке или сохраните APK.",
                "Turbo MM cannot install apps yet. Try again to grant access or save the APK.")
            CheckResult.InstallerUnavailable -> ui.channelText(
                "Не удалось открыть установщик. Можно сохранить APK и открыть файл вручную.",
                "Could not open the installer. Save the APK and open it manually.")
        }
        Text(label, modifier = if (result == CheckResult.Failed) Modifier.testTag("release-failed") else Modifier,
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (result == CheckResult.Downloading) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
        if (!busy && step == null && (release != null || result == CheckResult.Error)) {
            if (release != null) {
                val ready = result != CheckResult.Available && result != CheckResult.Failed
                Button(onClick = { step = ApkStep.Install }, modifier = Modifier.testTag("release-download")) {
                    Text(if (ready) ui.channelText("Установить", "Install")
                        else ui.channelText("Скачать и установить", "Download and install"))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (release != null) TextButton(onClick = { step = ApkStep.Save },
                    modifier = Modifier.testTag("release-save")) {
                    Text(ui.channelText("Сохранить APK", "Save APK"))
                }
                TextButton(onClick = { external(RELEASES_PAGE) }) { Text("GitHub") }
            }
        }
    }
}
