package dev.mmalt

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
    Discovering, DiscoveryFailed, Methods, Submitting,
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

private val loginButton = Modifier.fillMaxWidth().heightIn(min = 52.dp)

@Composable
internal fun LoginScreen(
    phase: LoginPhase,
    onSignIn: (String, BrowserLogin) -> Unit,
    onRetry: () -> Unit,
    onSignOut: () -> Unit,
    onCancel: () -> Unit,
    initialAddress: String,
    methods: LoginMethods?,
    issue: LoginIssue?,
    mfaRequired: Boolean,
    onDiscover: (String) -> Unit,
    onPassword: (String, String, String, String) -> Unit,
    onChangeServer: () -> Unit,
    onReturn: (() -> Unit)? = null,
) {
    val ui = LocalStrings.current
    val browserEnded = phase == LoginPhase.Cancelled || phase == LoginPhase.BrowserUnavailable ||
        phase == LoginPhase.LoginFailed
    val choose = phase == LoginPhase.Methods || phase == LoginPhase.Submitting || (browserEnded && methods != null)
    val failed = phase == LoginPhase.DiscoveryFailed || (browserEnded && methods == null && issue?.canTrySaml == true)
    val edit = phase == LoginPhase.SignedOut || phase == LoginPhase.Expired || (browserEnded && !choose && !failed)
    val waiting = phase == LoginPhase.Discovering || phase == LoginPhase.OpeningBrowser || phase == LoginPhase.Checking
    BackHandler(enabled = waiting || failed) { if (waiting) onCancel() else onChangeServer() }
    val canReturn = onReturn != null && !waiting && phase != LoginPhase.UpdatingStore && phase != LoginPhase.Submitting
    BackHandler(enabled = canReturn && !failed && !choose) { onReturn?.invoke() }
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
                val compact = choose && methods?.password == true
                if (!compact) {
                    ChatMark()
                    Spacer(Modifier.height(20.dp))
                }
                Text(
                    androidx.compose.ui.res.stringResource(R.string.app_name), color = colors.onBackground,
                    style = if (compact) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold, letterSpacing = if (compact) (-1).sp else (-2).sp,
                )
                if (!edit && initialAddress.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(initialAddress, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(20.dp))
                if (phase != LoginPhase.Methods && phase != LoginPhase.Submitting) {
                    LoginStatus(phase, issue)
                    Spacer(Modifier.height(16.dp))
                }
                when {
                    edit -> ServerAddress(initialAddress, onDiscover)
                    failed -> {
                        Button(onClick = onRetry, modifier = loginButton) { Text(ui.retry) }
                        if (issue?.canTrySaml == true) {
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { onSignIn(initialAddress, BrowserLogin.Saml) },
                                modifier = loginButton.testTag("server-sign-in")) {
                                Text(ui.signIn)
                            }
                        }
                    }
                    choose && methods != null -> key(initialAddress) {
                        SignInMethods(initialAddress, methods, issue, mfaRequired, phase == LoginPhase.Submitting,
                            onPassword, onSignIn, onCancel, onChangeServer)
                    }
                    waiting -> OutlinedButton(onClick = onCancel, modifier = loginButton.testTag("login-cancel")) {
                        Text(ui.cancelSignIn)
                    }
                    phase == LoginPhase.SignedIn || phase == LoginPhase.Offline || phase == LoginPhase.StorageError -> {
                        if (phase != LoginPhase.SignedIn) {
                            Button(onClick = onRetry, modifier = loginButton) { Text(ui.retry) }
                        }
                        if (onReturn == null) TextButton(onClick = onSignOut, modifier = loginButton) {
                            Text(ui.signOutDevice, textAlign = TextAlign.Center)
                        }
                    }
                }
                if (failed || (choose && phase != LoginPhase.Submitting)) {
                    TextButton(onClick = onChangeServer, modifier = loginButton.testTag("change-server")) {
                        Text(ui.loginText("Изменить адрес сервера", "Change server address"))
                    }
                }
                if (canReturn) {
                    TextButton(onClick = { onReturn?.invoke() }, modifier = loginButton.testTag("return-account")) {
                        Text(ui.loginText("Вернуться к аккаунту", "Return to account"))
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerAddress(initialAddress: String, onDiscover: (String) -> Unit) {
    val ui = LocalStrings.current
    var address by remember(initialAddress) { mutableStateOf(initialAddress) }
    val origin = remember(address) { parseOrigin(address) }
    val problem = if (address.isNotBlank() && origin == null) addressIssue(address) else null
    OutlinedTextField(
        value = address, onValueChange = { address = it }, label = { Text(ui.serverAddress) },
        placeholder = { Text("https://example.org/chat") }, singleLine = true, isError = problem != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { origin?.let(onDiscover) }),
        modifier = Modifier.fillMaxWidth().testTag("server-address"),
    )
    if (problem != null) {
        Text(ui.addressHint(problem), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp).testTag("address-error"))
    }
    Spacer(Modifier.height(16.dp))
    Button(onClick = { origin?.let(onDiscover) }, enabled = origin != null, modifier = loginButton.testTag("server-continue")) {
        Text(ui.loginText("Продолжить", "Continue"))
    }
}

@Composable
private fun SignInMethods(
    origin: String,
    methods: LoginMethods,
    issue: LoginIssue?,
    mfaRequired: Boolean,
    submitting: Boolean,
    onPassword: (String, String, String, String) -> Unit,
    onSignIn: (String, BrowserLogin) -> Unit,
    onCancel: () -> Unit,
    onChangeServer: () -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    // This form is keyed to the confirmed origin. Keep secrets only while this composition is alive.
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember(mfaRequired) { mutableStateOf("") }
    fun clearSecrets() {
        password = ""
        code = ""
    }
    fun cancel() {
        clearSecrets()
        onCancel()
    }
    BackHandler { if (submitting || mfaRequired) cancel() else onChangeServer() }
    if (methods.saml) {
        Button(
            onClick = { clearSecrets(); onSignIn(origin, BrowserLogin.Saml) }, enabled = !submitting,
            modifier = loginButton.testTag("server-sign-in"),
        ) { Text(ui.signIn, textAlign = TextAlign.Center) }
    }
    if (methods.openId) {
        if (methods.saml) Spacer(Modifier.height(8.dp))
        Button(
            onClick = { clearSecrets(); onSignIn(origin, BrowserLogin.OpenId) }, enabled = !submitting,
            modifier = loginButton.testTag("server-openid"),
        ) { Text(ui.loginText("Войти через OpenID Connect", "Sign in with OpenID Connect"), textAlign = TextAlign.Center) }
    }
    if (methods.saml || methods.openId) {
        Text(
            if (methods.password) ui.loginText("или", "or") else ui.browserPrompt,
            color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
            modifier = Modifier.padding(vertical = 12.dp),
        )
    }
    if (!methods.password) {
        if (!methods.saml && !methods.openId) Text(
            if (methods.other) ui.loginText(
                "Приложение пока не поддерживает способы входа на этом сервере.",
                "This app does not yet support the sign-in options on this server.",
            ) else ui.loginText(
                "На сервере недоступны пароль, SAML и OpenID Connect. Обратитесь к администратору.",
                "This server does not offer password sign-in, SAML or OpenID Connect. Contact your administrator.",
            ),
            color = colors.onBackground, textAlign = TextAlign.Center, modifier = Modifier.testTag("login-unsupported"),
        )
        return
    }

    val ready = !submitting && login.isNotBlank() && password.isNotEmpty() && (!mfaRequired || code.length == 6)
    fun submit() {
        if (!ready) return
        onPassword(origin, login.trim(), password, code)
        code = ""
    }
    val emailOnly = methods.email && !methods.username && !methods.ldap
    OutlinedTextField(
        value = login, onValueChange = {
            if (mfaRequired && login.trim() != it.trim()) cancel()
            login = it
        },
        label = { Text(ui.loginIdLabel(methods)) },
        enabled = !submitting, singleLine = true, keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false, keyboardType = if (emailOnly) KeyboardType.Email else KeyboardType.Text,
            imeAction = ImeAction.Next,
        ),
        modifier = Modifier.fillMaxWidth().testTag("login-id"),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = password, onValueChange = { password = it }, enabled = !submitting, singleLine = true,
        label = { Text(ui.loginText("Пароль", "Password")) }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false,
            imeAction = if (mfaRequired) ImeAction.Next else ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { submit() }),
        modifier = Modifier.fillMaxWidth().testTag("login-password"),
    )
    if (mfaRequired) {
        val focus = remember { FocusRequester() }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = code, onValueChange = { value ->
                val digits = value.filterNot(Char::isWhitespace)
                if (digits.length <= 6 && digits.all { it in '0'..'9' }) code = digits
            },
            label = { Text(ui.loginText("Одноразовый код", "One-time code")) },
            enabled = !submitting, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("login-code"),
        )
        LaunchedEffect(submitting) {
            // Recreating the activity discards the original credentials. Start a new login
            // instead of asking for a code for an account we can no longer identify.
            if (!submitting) {
                if (login.isBlank() || password.isEmpty()) cancel() else focus.requestFocus()
            }
        }
    }
    if (issue != null && !submitting) {
        Text(ui.loginError(issue), color = if (issue == LoginIssue.MfaRequired) colors.onSurfaceVariant else colors.error,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
    Spacer(Modifier.height(16.dp))
    Button(onClick = { submit() }, enabled = ready, modifier = loginButton.testTag("login-submit")) {
        if (submitting) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(ui.loginText("Входим…", "Signing in…"), modifier = Modifier.padding(start = 12.dp))
        } else Text(ui.loginText("Войти", "Sign in"))
    }
    if (submitting || mfaRequired) {
        TextButton(onClick = { cancel() }, modifier = loginButton.testTag("login-cancel")) { Text(ui.cancelSignIn) }
    }
}

@Composable
private fun LoginStatus(phase: LoginPhase, issue: LoginIssue?) {
    val ui = LocalStrings.current
    val message = when (phase) {
        LoginPhase.SignedOut -> ui.loginText("Укажите адрес вашего сервера Mattermost", "Enter your Mattermost server address")
        LoginPhase.Discovering -> ui.loginText("Проверяем способы входа…", "Checking sign-in options…")
        LoginPhase.DiscoveryFailed -> issue?.let { ui.loginError(it) } ?: ui.signInFailed
        LoginPhase.Methods, LoginPhase.Submitting -> return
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
        if (phase == LoginPhase.Discovering || phase == LoginPhase.Checking || phase == LoginPhase.OpeningBrowser ||
            phase == LoginPhase.UpdatingStore) {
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
