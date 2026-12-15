package io.github.xrh0905.telesip.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.xrh0905.telesip.PhoneState
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.core.parseDial

// An unreadable profile is still a saved profile. Keep the editor and call actions inaccessible.
@Composable
internal fun AccountGate(
    state: PhoneState,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (state.loaded && !state.loadFailed) {
        content()
        return
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (!state.loaded) {
            CircularProgressIndicator()
            return@Box
        }
        var confirm by remember { mutableStateOf(false) }
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        ) {
            Section {
                SectionTitle(stringResource(R.string.account_unreadable))
                Detail(stringResource(R.string.account_unlock))
                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.retry))
                }
                TextButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.remove_account), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (confirm) {
            Question(
                title = stringResource(R.string.remove_title),
                confirm = stringResource(R.string.remove),
                destructive = true,
                yes = { confirm = false; onRemove() },
                no = { confirm = false },
            ) { Text(stringResource(R.string.remove_unreadable_detail)) }
        }
    }
}

@Composable
internal fun Prompts(
    state: PhoneState,
    ui: UiSession,
    onPermissionSettings: () -> Unit,
    onConfirmCall: (Request.Dial) -> Unit,
    onPostDial: (String, Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    if (!state.loaded || state.loadFailed) return
    val wait = state.waiting.entries.firstOrNull()
    val denied = ui.denied
    val review = ui.review
    when {
        wait != null -> key(wait.key) {
            Question(
                title = stringResource(R.string.send_digits),
                confirm = stringResource(R.string.send),
                dismiss = stringResource(R.string.cancel_remaining),
                yes = { onPostDial(wait.key, true) },
                no = { onPostDial(wait.key, false) },
            ) {
                val display = rememberDialFormatter()?.format(wait.value) ?: wait.value
                Text(stringResource(R.string.wait_message, display))
            }
        }
        denied != null -> Question(
            title = stringResource(R.string.access_needed, stringResource(denied.label)),
            confirm = stringResource(R.string.app_settings),
            yes = { ui.denied = null; onPermissionSettings() },
            no = { ui.denied = null },
        ) {
            Text(stringResource(denied.explanation))
            if (denied == Access.HISTORY) Text(stringResource(R.string.history_restricted))
        }
        ui.discardDraft -> Question(
            title = stringResource(R.string.discard_title),
            confirm = stringResource(R.string.discard),
            dismiss = stringResource(R.string.keep_editing),
            destructive = true,
            yes = { ui.closeEditor() },
            no = { ui.discardDraft = false },
        ) { Text(stringResource(R.string.discard_detail)) }
        ui.removeAccount -> Question(
            title = stringResource(R.string.remove_title),
            confirm = stringResource(R.string.remove),
            destructive = true,
            yes = { ui.removeAccount = false; onRemove() },
            no = { ui.removeAccount = false },
        ) { Text(stringResource(R.string.remove_detail)) }
        review != null -> {
            val target = parseDial(review.number)
            Question(
                title = stringResource(R.string.review_call),
                confirm = stringResource(R.string.call),
                yes = { ui.review = null; onConfirmCall(review) },
                no = { ui.review = null },
            ) {
                val display = rememberDialFormatter()?.format(target.main) ?: target.main
                Text(display, style = MaterialTheme.typography.titleLarge)
                state.account?.let {
                    Text(stringResource(R.string.via, "${it.username}@${it.server}"))
                }
                if (target.postDial.isNotEmpty()) {
                    Text(stringResource(R.string.post_dial_warning), color = MaterialTheme.colorScheme.tertiary)
                }
            }
        }
        ui.page == Page.HOME && ui.pickNumbers.isNotEmpty() -> AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { ui.pickNumbers = emptyList() },
            title = { Text(stringResource(R.string.choose_number)) },
            text = {
                val formatter = rememberDialFormatter()
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ui.pickNumbers.forEach { original ->
                        val target = parseDial(original)
                        Column(
                            Modifier.fillMaxWidth().clickable {
                                ui.dial.loadExternal(original)
                                ui.pickNumbers = emptyList()
                            }.padding(vertical = 14.dp),
                        ) {
                            Text(formatter?.format(target.main) ?: target.main, style = MaterialTheme.typography.titleMedium)
                            if (target.postDial.isNotEmpty()) {
                                Text(stringResource(R.string.post_dial), color = MaterialTheme.colorScheme.tertiary)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { ui.pickNumbers = emptyList() }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
internal fun Question(
    title: String,
    confirm: String,
    dismiss: String = stringResource(R.string.cancel),
    destructive: Boolean = false,
    yes: () -> Unit,
    no: () -> Unit,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = no,
        title = { Text(title) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { content() }
        },
        confirmButton = {
            TextButton(onClick = yes) {
                Text(
                    confirm,
                    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = { TextButton(onClick = no) { Text(dismiss) } },
    )
}
