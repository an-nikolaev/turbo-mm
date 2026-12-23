package dev.mmalt

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalAccountContext = staticCompositionLocalOf<Context?> { null }
internal val LocalAccounts = staticCompositionLocalOf<LoginViewModel?> { null }

@Composable
internal fun currentAccountContext(): Context = LocalAccountContext.current ?: LocalContext.current

@Composable
internal fun AccountOption() {
    val login = LocalAccounts.current ?: return
    val ui = LocalStrings.current
    var visible by remember { mutableStateOf(false) }
    ProfileOption(ui.peopleText("Accounts", "Аккаунты"), "accounts", onClick = { visible = true }) {
        Text(SERVER)
    }
    if (visible) AccountPicker(login, sharing = false, dismiss = { visible = false }) {
        visible = false
        login.switchAccount(it)
    }
}

// A share stays in memory until the user has selected both an account and a recipient.
// On expiry or notification-driven navigation never fall through to another account.
@Composable
internal fun shareForAccount(login: LoginViewModel, inbox: SharedContentInbox): SharedContentInbox? {
    val pending = inbox.pending ?: return null
    val key = login.accountKey
    if (inbox.account == key) return inbox
    if (login.interruptedUpload != null) return null
    if (inbox.account != null) {
        LaunchedEffect(pending, key) { if (inbox.pending === pending) inbox.clearPending() }
    } else if (login.multiple) {
        AppTheme {
            AccountPicker(login, sharing = true, dismiss = inbox::clearPending) {
                if (inbox.pending === pending) {
                    inbox.select(it)
                    login.switchAccount(it)
                }
            }
        }
    } else {
        LaunchedEffect(pending, key) { if (inbox.pending === pending) inbox.select(key) }
    }
    return null
}

@Composable
internal fun ConfirmAccountChange(login: LoginViewModel, stay: () -> Unit) {
    val ui = LocalStrings.current
    if (login.draftSaveFailed) {
        fun dismiss() {
            stay()
            login.dismissDraftError()
        }
        AppTheme {
            AlertDialog(
                onDismissRequest = ::dismiss,
                title = { Text(ui.peopleText("Couldn’t save draft", "Не удалось сохранить черновик")) },
                text = { Text(ui.peopleText(
                    "You’re still in the same account. Your draft is open. Check available storage and try switching again.",
                    "Вы остались в текущем аккаунте. Черновик остался в памяти. Проверьте свободное место и повторите переключение.",
                )) },
                confirmButton = { TextButton(onClick = ::dismiss) { Text(ui.peopleText("OK", "Понятно")) } },
            )
        }
        return
    }
    val change = login.interruptedUpload ?: return
    fun cancel() {
        login.finishChange(change, false)
        stay()
    }
    AppTheme {
        AlertDialog(
            onDismissRequest = ::cancel,
            title = { Text(ui.peopleText("Switch accounts?", "Сменить аккаунт?")) },
            text = { Text(ui.peopleText(
                "Unfinished uploads will stop. You’ll need to attach those files again.",
                "Незавершённые загрузки прервутся. Эти файлы придётся прикрепить заново.",
            )) },
            confirmButton = {
                TextButton(onClick = { login.finishChange(change, true) }) {
                    Text(ui.peopleText("Switch", "Переключиться"))
                }
            },
            dismissButton = { TextButton(onClick = ::cancel) { Text(ui.peopleText("Stay", "Остаться")) } },
        )
    }
}

@Composable
private fun AccountPicker(login: LoginViewModel, sharing: Boolean, dismiss: () -> Unit, choose: (String) -> Unit) {
    val store = login.accounts ?: return
    val ui = LocalStrings.current
    val entries by produceState<List<AccountLabel>?>(null, store, login.accountRevision) {
        value = null
        value = withContext(Dispatchers.IO) { store.labels() }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (sharing) ui.peopleText("Share with account", "Выберите аккаунт")
            else ui.peopleText("Accounts", "Аккаунты")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (entries == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                entries?.forEachIndexed { index, account ->
                    val current = account.key == login.accountKey
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("account-$index")
                        .clickable { choose(account.key) }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            if (account.name.isNotBlank()) Text("@${account.name}", style = MaterialTheme.typography.titleMedium)
                            Text(account.site.ifEmpty { ui.loadFailed }, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (current) Text("✓", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            if (!sharing) TextButton(onClick = { dismiss(); login.addAccount() },
                modifier = Modifier.testTag("add-account")) {
                Text(ui.peopleText("Add account", "Добавить аккаунт"))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(ui.cancel) } },
    )
}
