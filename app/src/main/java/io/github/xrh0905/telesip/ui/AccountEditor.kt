package io.github.xrh0905.telesip.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.core.Account
import kotlinx.coroutines.launch

private enum class Panel { SIP, ROUTING, NETWORK, AUDIO, MAILBOX }

private fun panelFor(field: String): Panel = when (field) {
    "proxy", "route", "authId" -> Panel.ROUTING
    "nat", "stunServer", "stunUser", "stunPassword" -> Panel.NETWORK
    "dtmf", "codecs", "encryption" -> Panel.AUDIO
    "voicemail", "mwiTarget", "mwiPassive" -> Panel.MAILBOX
    else -> Panel.SIP
}

private fun Account.normalized() = copy(
    server = server.trim(),
    username = username.trim(),
    displayName = displayName.trim(),
    lineName = lineName.trim(),
    shortDescription = shortDescription.trim(),
    authId = authId.trim(),
    port = port.trim(),
    ignoreTlsErrors = transport == "tls" && ignoreTlsErrors,
    proxy = proxy.trim(),
    route = route.trim(),
    stunServer = if (nat == "none") "" else stunServer.trim(),
    stunUser = if (nat == "none") "" else stunUser.trim(),
    stunPassword = if (nat == "none") "" else stunPassword,
    voicemail = voicemail.trim(),
    mwiTarget = if (mwi && !mwiPassive) mwiTarget.trim() else "",
    mwiPassive = mwi && mwiPassive,
)

@Composable
internal fun AccountEditor(
    account: Account,
    credentials: Credentials,
    creating: Boolean,
    openMailbox: Boolean,
    onChange: (Account) -> Unit,
    onBack: () -> Unit,
    onSave: (Account) -> Unit,
) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val initial = if (openMailbox) Panel.MAILBOX else Panel.SIP
    val list = rememberLazyListState(initialFirstVisibleItemIndex = initial.ordinal)
    var expanded by rememberSaveable { mutableStateOf(initial) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmException by remember(account.server, account.port, account.proxy, account.route, account.transport) {
        mutableStateOf(false)
    }

    fun save() {
        focus.clearFocus()
        val clean = credentials.fill(account).normalized()
        val invalid = clean.validate()
        if (invalid == null) {
            onSave(clean)
            return
        }
        error = invalid
        expanded = panelFor(invalid)
        scope.launch { list.animateScrollToItem(expanded.ordinal) }
    }

    fun toggle(panel: Panel) {
        focus.clearFocus()
        expanded = if (expanded == panel) Panel.SIP else panel
    }

    val change: (Account) -> Unit = { updated ->
        error = null
        // An exception must never follow a server or routing change, even if the edit is undone.
        val sameEndpoint = updated.transport == "tls" && updated.transport == account.transport &&
            updated.server == account.server && updated.port == account.port &&
            updated.proxy == account.proxy && updated.route == account.route
        onChange(if (updated.ignoreTlsErrors && !sameEndpoint) updated.copy(ignoreTlsErrors = false) else updated)
    }
    if (confirmException) {
        Question(
            title = stringResource(R.string.ignore_tls_title),
            confirm = stringResource(R.string.ignore_tls_confirm),
            destructive = true,
            yes = {
                confirmException = false
                change(account.copy(ignoreTlsErrors = true, mwiPassive = false))
            },
            no = { confirmException = false },
        ) {
            Text(stringResource(R.string.ignore_tls_risk))
            if (account.mwi && account.mwiPassive) Text(stringResource(R.string.ignore_tls_subscription))
        }
    }
    Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 10.dp)) {
        PageHeader(stringResource(if (creating) R.string.add_account else R.string.account), onBack) {
            Button(onClick = ::save) { Text(stringResource(R.string.save)) }
        }
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
        ) {
            item {
                Section {
                    SectionTitle(stringResource(R.string.sip_details))
                    Field(
                        R.string.server, account.server, "server", error,
                        hint = R.string.server_example,
                    ) { change(account.copy(server = it)) }
                    Field(R.string.username, account.username, "username", error) {
                        change(account.copy(username = it))
                    }
                    Password(R.string.password, credentials.sip, error == "password")
                    Field(R.string.display_name, account.displayName, "displayName", error,
                        hint = R.string.display_name_hint) {
                        change(account.copy(displayName = it))
                    }
                    Field(R.string.line_name, account.lineName, "lineName", error,
                        hint = R.string.line_name_hint) {
                        change(account.copy(lineName = it))
                    }
                    Field(R.string.line_description, account.shortDescription, "shortDescription", error,
                        hint = R.string.line_description_hint) {
                        change(account.copy(shortDescription = it))
                    }
                    Field(R.string.port, account.port, "port", error, number = true, hint = R.string.auto) {
                        change(account.copy(port = it))
                    }
                    Choice(
                        R.string.transport, account.transport,
                        mapOf("auto" to stringResource(R.string.auto), "udp" to "UDP", "tcp" to "TCP", "tls" to "TLS"),
                    ) { change(account.copy(transport = it)) }
                    if (account.transport == "tls") {
                        SwitchRow(
                            title = stringResource(R.string.ignore_tls_errors),
                            detail = stringResource(
                                if (account.ignoreTlsErrors) R.string.tls_verification_off else R.string.verify_tls,
                            ),
                            checked = account.ignoreTlsErrors,
                        ) { ignore ->
                            focus.clearFocus()
                            if (ignore) confirmException = true else change(account.copy(ignoreTlsErrors = false))
                        }
                    } else {
                        Detail(stringResource(R.string.transport_hint))
                    }
                }
            }
            item {
                Expandable(R.string.routing, expanded == Panel.ROUTING, { toggle(Panel.ROUTING) }) {
                    Field(R.string.auth_id, account.authId, "authId", error, hint = R.string.auth_hint) {
                        change(account.copy(authId = it))
                    }
                    Field(R.string.proxy, account.proxy, "proxy", error, hint = R.string.proxy_example) {
                        change(account.copy(proxy = it))
                    }
                    Field(R.string.route, account.route, "route", error, hint = R.string.route_example) {
                        change(account.copy(route = it))
                    }
                }
            }
            item {
                Expandable(R.string.nat, expanded == Panel.NETWORK, { toggle(Panel.NETWORK) }) {
                    Choice(
                        R.string.nat_mode, account.nat,
                        mapOf("none" to stringResource(R.string.none), "ice" to "ICE", "stun" to "STUN", "turn" to "TURN"),
                    ) { change(account.copy(nat = it)) }
                    if (account.nat != "none") {
                        Field(
                            R.string.stun_server, account.stunServer, "stunServer", error,
                            hint = if (account.nat == "turn") R.string.turn_example else R.string.stun_example,
                        ) { change(account.copy(stunServer = it)) }
                        Detail(stringResource(when (account.nat) {
                            "turn" -> R.string.turn_hint
                            "ice" -> R.string.ice_hint
                            else -> R.string.stun_hint
                        }))
                        Field(R.string.stun_user, account.stunUser, "stunUser", error) {
                            change(account.copy(stunUser = it))
                        }
                        Password(R.string.stun_password, credentials.relay, error == "stunPassword")
                    }
                }
            }
            item {
                Expandable(R.string.audio, expanded == Panel.AUDIO, { toggle(Panel.AUDIO) }) {
                    Choice(
                        R.string.media_security, account.encryption,
                        mapOf(
                            "none" to stringResource(R.string.none),
                            "srtp" to stringResource(R.string.srtp_optional),
                            "srtp-mand" to stringResource(R.string.srtp_required),
                            "dtls_srtp" to "DTLS-SRTP",
                        ),
                    ) { change(account.copy(encryption = it)) }
                    Choice(
                        R.string.dtmf, account.dtmf,
                        mapOf(
                            "auto" to stringResource(R.string.auto),
                            "rtp" to "RTP · RFC 4733",
                            "info" to "SIP INFO",
                            "inband" to stringResource(R.string.audio_inband),
                        ),
                    ) { change(account.copy(dtmf = it)) }
                    SwitchRow(
                        stringResource(R.string.remote_tones),
                        stringResource(R.string.remote_tones_detail),
                        account.playRemoteTones,
                    ) { change(account.copy(playRemoteTones = it)) }
                    SectionTitle(stringResource(R.string.codecs))
                    Detail(stringResource(R.string.codecs_detail))
                    CodecOrder(account.codecs) { change(account.copy(codecs = it)) }
                    SwitchRow(
                        stringResource(R.string.video_calling),
                        stringResource(R.string.video_calling_detail),
                        account.video,
                    ) { change(account.copy(video = it)) }
                }
            }
            item {
                Expandable(R.string.voicemail, expanded == Panel.MAILBOX, { toggle(Panel.MAILBOX) }) {
                    Field(R.string.mailbox_number, account.voicemail, "voicemail", error) {
                        change(account.copy(voicemail = it))
                    }
                    Detail(stringResource(R.string.mailbox_hint))
                    SwitchRow(
                        stringResource(R.string.mwi),
                        stringResource(R.string.mwi_hint),
                        account.mwi,
                    ) { change(account.copy(mwi = it)) }
                    if (account.mwi) {
                        val verifiedTls = account.transport == "tls" && !account.ignoreTlsErrors
                        SwitchRow(
                            stringResource(R.string.mwi_passive),
                            stringResource(
                                if (account.ignoreTlsErrors) R.string.mwi_unverified else R.string.mwi_passive_hint,
                            ),
                            checked = account.mwiPassive,
                            // A later transport change must still let the user turn this off.
                            enabled = verifiedTls || account.mwiPassive,
                        ) { change(account.copy(mwiPassive = it)) }
                        if (account.mwiPassive && !verifiedTls) {
                            Text(
                                stringResource(R.string.mwi_passive_transport),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (!account.mwiPassive) {
                            Field(
                                R.string.mwi_target, account.mwiTarget, "mwiTarget", error,
                                hint = R.string.auth_hint,
                            ) { change(account.copy(mwiTarget = it)) }
                            Detail(stringResource(R.string.mwi_target_hint))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Expandable(
    @StringRes label: Int,
    expanded: Boolean,
    toggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val state = stringResource(if (expanded) R.string.expanded else R.string.collapsed)
    Section {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = toggle)
                .semantics { stateDescription = state }.heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SectionTitle(stringResource(label))
            Glyph(if (expanded) R.drawable.ic_expand else R.drawable.ic_next, size = 20.dp)
        }
        if (expanded) content()
    }
}

@Composable
private fun Field(
    @StringRes label: Int,
    value: String,
    field: String,
    error: String?,
    @StringRes hint: Int? = null,
    number: Boolean = false,
    onInput: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onInput,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        placeholder = if (hint == null) null else ({ Text(stringResource(hint)) }),
        singleLine = true,
        isError = error == field,
        supportingText = if (error != field) null else ({
            Text(
                stringResource(
                    when (field) {
                        "server" -> R.string.invalid_host
                        "username", "mwiTarget" -> R.string.invalid_user
                        "displayName" -> R.string.invalid_display_name
                        "lineName" -> R.string.invalid_line_name
                        "shortDescription" -> R.string.invalid_line_description
                        "port" -> R.string.invalid_port
                        "proxy", "route" -> R.string.invalid_route
                        "stunServer" -> R.string.invalid_stun
                        "voicemail" -> R.string.invalid_voicemail
                        else -> R.string.invalid_field
                    },
                ),
            )
        }),
        shape = RoundedCornerShape(14.dp),
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = when {
                number -> KeyboardType.Number
                field == "displayName" || field == "lineName" || field == "shortDescription" -> KeyboardType.Text
                else -> KeyboardType.Uri
            },
            imeAction = if (field == "voicemail") ImeAction.Done else ImeAction.Next,
        ),
    )
}

@Composable
private fun Choice(
    @StringRes label: Int,
    value: String,
    choices: Map<String, String>,
    update: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    Box {
        Surface(
            onClick = { focus.clearFocus(); visible = true },
            border = BorderStroke(1.dp, colors.outline),
            shape = RoundedCornerShape(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(choices[value] ?: value)
                }
                Glyph(R.drawable.ic_expand, size = 20.dp)
            }
        }
        DropdownMenu(expanded = visible, onDismissRequest = { visible = false }) {
            choices.forEach { (id, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    trailingIcon = if (id == value) ({ Glyph(R.drawable.ic_check, size = 18.dp) }) else null,
                    onClick = { visible = false; update(id) },
                )
            }
        }
    }
}

@Composable
private fun CodecOrder(codecs: String, update: (String) -> Unit) {
    val selected = codecs.split(',').filter { it.isNotEmpty() }
    val all = selected + (listOf("opus", "G722", "PCMA", "PCMU") - selected.toSet())

    fun move(from: Int, to: Int) {
        val items = selected.toMutableList()
        items.add(to, items.removeAt(from))
        update(items.joinToString(","))
    }

    Column {
        all.forEachIndexed { index, codec ->
            val enabled = index < selected.size
            val name = when (codec) {
                "opus" -> "Opus"
                "G722" -> "G.722"
                else -> codec
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).heightIn(min = 48.dp).toggleable(
                        value = enabled,
                        enabled = !enabled || selected.size > 1,
                        role = Role.Checkbox,
                    ) { on -> update((if (on) selected + codec else selected - codec).joinToString(",")) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(enabled, onCheckedChange = null)
                    Text(name)
                }
                if (enabled) {
                    IconButton(onClick = { move(index, index - 1) }, enabled = index > 0) {
                        Glyph(R.drawable.ic_arrow_up, stringResource(R.string.raise_codec, name), 20.dp)
                    }
                    IconButton(onClick = { move(index, index + 1) }, enabled = index < selected.lastIndex) {
                        Glyph(R.drawable.ic_arrow_down, stringResource(R.string.lower_codec, name), 20.dp)
                    }
                }
            }
        }
    }
}
