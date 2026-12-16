package io.github.xrh0905.telesip.ui

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.xrh0905.telesip.CALL_CHANNEL
import io.github.xrh0905.telesip.LineStatus
import io.github.xrh0905.telesip.PhoneState
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.STANDBY_CHANNEL
import io.github.xrh0905.telesip.core.RegistrationState

@StringRes
internal fun lineLabel(line: LineStatus) = when (line) {
    LineStatus.ENABLED -> R.string.line_enabled
    LineStatus.DISABLED -> R.string.line_disabled
    LineStatus.UNAVAILABLE -> R.string.line_unavailable
    LineStatus.UNKNOWN -> R.string.line_unknown
}

@StringRes
internal fun registrationLabel(status: RegistrationState) = when (status) {
    RegistrationState.OFFLINE -> R.string.offline
    RegistrationState.CONNECTING -> R.string.connecting
    RegistrationState.REGISTERED -> R.string.registered
    RegistrationState.RETRYING -> R.string.retrying
    RegistrationState.AUTH_FAILED -> R.string.auth_failed
    RegistrationState.FAILED -> R.string.registration_failed
    RegistrationState.NO_NETWORK -> R.string.no_network
}

@Composable
internal fun mailboxState(state: PhoneState): String {
    state.mwiError?.let { code ->
        val reason = if (code in 300..699) R.string.mwi_error else R.string.mwi_closed
        return stringResource(reason, code)
    }
    val count = state.voicemail.count
    return when (state.voicemail.waiting) {
        null -> stringResource(R.string.mwi_unknown)
        false -> stringResource(R.string.mwi_none)
        true -> if (count == null) stringResource(R.string.mwi_new) else stringResource(R.string.mwi_count, count)
    }
}

@Composable
internal fun SettingsPage(
    state: PhoneState,
    access: Set<Access>,
    blockedChannels: Set<String>,
    batteryLimited: Boolean,
    onChannelSettings: (String) -> Unit,
    onDoNotDisturb: (Boolean) -> Unit,
    onBatterySettings: () -> Unit,
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onRemove: () -> Unit,
    onStandby: (Boolean) -> Unit,
    onRetry: () -> Unit,
    onPhoneAccounts: () -> Unit,
    onPermission: (Access) -> Unit,
    onAppSettings: () -> Unit,
) {
    val account = state.account
    val colors = MaterialTheme.colorScheme
    val hiddenChannel = STANDBY_CHANNEL in blockedChannels && Access.ALERT in access
    val needsMicrophone = state.standby && Access.MIC !in access
    Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 10.dp)) {
        PageHeader(stringResource(R.string.settings), onBack)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 8.dp, end = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SimNotice(state.sim)
            Section {
                if (account == null) {
                    Text(stringResource(R.string.connect_provider))
                    state.error?.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = colors.error, style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(onClick = onAccount) { Text(stringResource(R.string.add_account)) }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                account.lineName.ifBlank { account.username },
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (account.lineName.isBlank()) account.authority else "${account.username}@${account.authority}",
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = onAccount, enabled = state.calls == 0) {
                            Glyph(R.drawable.ic_edit, size = 18.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.edit_account))
                        }
                    }
                    if (account.shortDescription.isNotBlank()) Detail(account.shortDescription)
                    if (account.displayName.isNotBlank()) Detail(stringResource(R.string.runtime_from_name, account.displayName))
                    if (account.ignoreTlsErrors) TlsWarning()
                    if (state.calls > 0) Detail(stringResource(R.string.edit_after_call))
                    HorizontalDivider(color = colors.outlineVariant)
                    Status(R.string.phone_account, stringResource(lineLabel(state.line)), state.line == LineStatus.ENABLED)
                    Status(
                        R.string.registration, stringResource(registrationLabel(state.registration)),
                        state.registration == RegistrationState.REGISTERED,
                    )
                    if (account.mwi) {
                        Status(
                            R.string.voicemail, mailboxState(state),
                            state.mwiError == null && state.voicemail.waiting == true,
                        )
                        if (state.mwiError != null) {
                            val hint = if (account.voicemail.isBlank()) R.string.mwi_setup else R.string.mwi_manual
                            Detail(stringResource(hint))
                        }
                    }
                    state.error?.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = colors.error, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (state.line != LineStatus.ENABLED) {
                        Detail(stringResource(R.string.enable_instructions))
                        if (state.line == LineStatus.UNKNOWN && Access.READ !in access) {
                            TextButton(onClick = { onPermission(Access.READ) }) {
                                Text(stringResource(R.string.check_permission))
                            }
                        }
                        Button(onClick = onPhoneAccounts, modifier = Modifier.fillMaxWidth()) {
                            PhoneAccountsLabel()
                        }
                    } else {
                        OutlinedButton(onClick = onPhoneAccounts, modifier = Modifier.fillMaxWidth()) {
                            PhoneAccountsLabel()
                        }
                    }
                }
            }

            if (account != null) {
                Section {
                    SwitchRow(
                        title = stringResource(R.string.background_calls),
                        detail = stringResource(
                            when {
                                !state.standby -> R.string.standby_off
                                needsMicrophone -> R.string.standby_needs_mic
                                !state.running -> R.string.standby_stopped
                                else -> R.string.standby_on
                            },
                        ),
                        checked = state.standby,
                        onChanged = onStandby,
                    )
                    if (needsMicrophone) {
                        Button(onClick = { onStandby(true) }) {
                            Text(stringResource(R.string.standby_restore_mic))
                        }
                    } else if (state.standby && (!state.running || state.registration != RegistrationState.REGISTERED)) {
                        OutlinedButton(
                            onClick = if (state.running) onRetry else ({ onStandby(true) }),
                            enabled = state.registration != RegistrationState.CONNECTING || !state.running,
                        ) { Text(stringResource(R.string.retry)) }
                    }
                    if (state.standby && (Access.ALERT !in access || hiddenChannel)) {
                        val reason = if (hiddenChannel) R.string.channel_hidden else R.string.notifications_missing
                        Text(
                            stringResource(reason),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.tertiary,
                        )
                        if (hiddenChannel) {
                            TextButton(onClick = { onChannelSettings(STANDBY_CHANNEL) }) {
                                Text(stringResource(R.string.channel_settings))
                                Spacer(Modifier.width(8.dp))
                                Glyph(R.drawable.ic_out, size = 16.dp)
                            }
                        } else {
                            TextButton(onClick = { onPermission(Access.ALERT) }) {
                                Text(stringResource(R.string.allow_notifications))
                            }
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    SwitchRow(
                        title = stringResource(R.string.runtime_dnd),
                        detail = stringResource(R.string.runtime_dnd_detail),
                        checked = state.doNotDisturb,
                        onChanged = onDoNotDisturb,
                    )
                    if (state.standby && batteryLimited) {
                        Text(
                            stringResource(R.string.battery_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.tertiary,
                        )
                        TextButton(onClick = onBatterySettings) {
                            Text(stringResource(R.string.battery_settings))
                        }
                    }
                }
            }

            Section {
                SectionTitle(stringResource(R.string.permissions))
                Access.entries.filter { permission ->
                    when (permission) {
                        Access.LOCAL -> Build.VERSION.SDK_INT >= 37
                        Access.READ -> Build.VERSION.SDK_INT < 35 || state.line == LineStatus.UNKNOWN && account != null
                        else -> true
                    }
                }.forEach { permission ->
                    val allowed = permission in access
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) {
                            if (allowed) onAppSettings() else onPermission(permission)
                        }.padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(permission.label), style = MaterialTheme.typography.titleSmall)
                            Detail(stringResource(permission.explanation))
                        }
                        if (allowed) {
                            Glyph(R.drawable.ic_check, stringResource(R.string.allowed), 22.dp, colors.primary)
                        } else {
                            Text(
                                stringResource(R.string.allow),
                                color = colors.primary,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
                TextButton(onClick = onAppSettings) {
                    Text(stringResource(R.string.app_settings))
                    Spacer(Modifier.width(8.dp))
                    Glyph(R.drawable.ic_out, size = 16.dp)
                }
            }

            Section {
                SectionTitle(stringResource(R.string.runtime_channels))
                if (Access.ALERT !in access) Detail(stringResource(R.string.runtime_app_notifications_off))
                for ((id, label) in listOf(
                    STANDBY_CHANNEL to R.string.runtime_channel,
                    CALL_CHANNEL to R.string.runtime_call_channel,
                )) {
                    val blocked = id in blockedChannels
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { onChannelSettings(id) }
                            .padding(vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(if (blocked) R.string.runtime_channel_off else R.string.runtime_channel_on),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (blocked) colors.tertiary else colors.primary,
                        )
                        Glyph(R.drawable.ic_out, size = 16.dp)
                    }
                }
            }

            if (account != null) {
                TextButton(
                    onClick = onRemove,
                    enabled = state.calls == 0,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Text(
                        stringResource(R.string.remove_account),
                        color = if (state.calls == 0) colors.error else colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun TlsWarning() {
    Text(
        stringResource(R.string.tls_verification_off),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun PhoneAccountsLabel() {
    Text(stringResource(R.string.manage_line))
    Spacer(Modifier.width(8.dp))
    Glyph(R.drawable.ic_out, size = 16.dp)
}

@Composable
private fun Status(@StringRes name: Int, value: String, positive: Boolean) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(name), Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            modifier = Modifier.weight(1.4f, fill = false),
            style = MaterialTheme.typography.labelLarge,
            color = if (positive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun Section(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(24.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
internal fun SectionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Detail(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
internal fun SwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChanged: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(
            value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChanged,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            SectionTitle(title)
            Detail(detail)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
