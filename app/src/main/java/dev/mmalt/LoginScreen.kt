package dev.mmalt

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class LoginPhase {
    SignedOut, OpeningBrowser, Checking, UpdatingStore, SignedIn, Offline,
    BrowserUnavailable, Cancelled, LoginFailed, Expired, StorageError,
}

private val Blue = Color(0xFF1958CB)
internal val Day = lightColorScheme(
    primary = Blue, background = Color(0xFFF7F9FE),
    onBackground = Color(0xFF101F38), onSurfaceVariant = Color(0xFF52617A),
)
internal val Night = darkColorScheme(
    primary = Color(0xFFACC8FF), onPrimary = Color(0xFF0C2A5A),
    background = Color(0xFF0D1422), onBackground = Color(0xFFF0F5FF),
    onSurfaceVariant = Color(0xFFAFBED5),
)

@Composable
fun LoginScreen(
    phase: LoginPhase,
    onSignIn: (String) -> Unit,
    onRetry: () -> Unit,
    onSignOut: () -> Unit,
    onCancel: () -> Unit,
    initialAddress: String = "",
) {
    var address by remember { mutableStateOf(initialAddress) }
    val origin = remember(address) { parseOrigin(address) }
    val canEdit = phase in setOf(LoginPhase.SignedOut, LoginPhase.Cancelled, LoginPhase.BrowserUnavailable,
        LoginPhase.LoginFailed, LoginPhase.Expired)
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Box(
            Modifier.fillMaxSize().background(colors.background).safeDrawingPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.widthIn(max = 448.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ChatMark()
                Spacer(Modifier.height(20.dp))
                Text(
                    androidx.compose.ui.res.stringResource(R.string.app_name), color = colors.onBackground,
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold, letterSpacing = (-2).sp,
                )
                Spacer(Modifier.height(24.dp))
                if (canEdit) {
                    OutlinedTextField(
                        value = address, onValueChange = { address = it },
                        label = { Text(LocalStrings.current.serverAddress) },
                        placeholder = { Text("https://chat.example.org") },
                        singleLine = true, isError = address.isNotBlank() && origin == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth().testTag("server-address"),
                    )
                    if (address.isNotBlank() && origin == null) {
                        Text(LocalStrings.current.invalidAddress, color = colors.error, style = MaterialTheme.typography.bodySmall)
                    }
                } else if (initialAddress.isNotEmpty()) {
                    Text(initialAddress, color = colors.onSurfaceVariant)
                }
                Spacer(Modifier.height(20.dp))
                LoginStatus(phase)
                Spacer(Modifier.height(20.dp))

                val button = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                when (phase) {
                    LoginPhase.UpdatingStore -> Spacer(Modifier.height(56.dp))
                    LoginPhase.OpeningBrowser, LoginPhase.Checking ->
                        OutlinedButton(onClick = onCancel, modifier = button) { Text(LocalStrings.current.cancelSignIn) }
                    LoginPhase.SignedIn, LoginPhase.Offline, LoginPhase.StorageError -> {
                        if (phase != LoginPhase.SignedIn) {
                            Button(onClick = onRetry, modifier = button) { Text(LocalStrings.current.retry) }
                        }
                        TextButton(onClick = onSignOut, modifier = button) {
                            Text(LocalStrings.current.signOutDevice, textAlign = TextAlign.Center)
                        }
                    }
                    else -> Button(onClick = { origin?.let(onSignIn) }, enabled = origin != null,
                        modifier = button.testTag("server-sign-in")) {
                        Text(LocalStrings.current.signIn, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun LoginStatus(phase: LoginPhase) {
    val message = when (phase) {
        LoginPhase.SignedOut -> LocalStrings.current.browserPrompt
        LoginPhase.OpeningBrowser -> LocalStrings.current.browserContinue
        LoginPhase.Checking -> LocalStrings.current.checkingSession
        LoginPhase.UpdatingStore -> LocalStrings.current.openingStorage
        LoginPhase.SignedIn -> LocalStrings.current.signedIn
        LoginPhase.Offline -> LocalStrings.current.sessionOffline
        LoginPhase.BrowserUnavailable -> LocalStrings.current.browserUnavailable
        LoginPhase.Cancelled -> LocalStrings.current.signInCancelled
        LoginPhase.LoginFailed -> LocalStrings.current.signInFailed
        LoginPhase.Expired -> LocalStrings.current.sessionExpired
        LoginPhase.StorageError -> LocalStrings.current.storageUnavailable
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (phase == LoginPhase.Checking || phase == LoginPhase.OpeningBrowser || phase == LoginPhase.UpdatingStore) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        Text(
            message, color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center, style = if (phase == LoginPhase.SignedIn) {
                MaterialTheme.typography.titleLarge
            } else {
                MaterialTheme.typography.bodyLarge
            },
        )
    }
}

@Composable
private fun ChatMark() {
    Canvas(Modifier.size(80.dp).background(Blue, RoundedCornerShape(24.dp))) {
        val stroke = 6.dp.toPx()
        drawLine(Color.White, Offset(21.dp.toPx(), 31.dp.toPx()), Offset(59.dp.toPx(), 31.dp.toPx()), stroke, StrokeCap.Round)
        drawLine(Color.White, Offset(21.dp.toPx(), 49.dp.toPx()), Offset(42.dp.toPx(), 49.dp.toPx()), stroke, StrokeCap.Round)
        drawCircle(Color(0xFF6AF0C3), 5.dp.toPx(), Offset(57.dp.toPx(), 49.dp.toPx()))
    }
}
