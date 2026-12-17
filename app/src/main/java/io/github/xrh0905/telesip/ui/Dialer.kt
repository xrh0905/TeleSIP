package io.github.xrh0905.telesip.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xrh0905.telesip.LineStatus
import io.github.xrh0905.telesip.PhoneState
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.core.RegistrationState
import io.github.xrh0905.telesip.core.parseDial
import io.github.xrh0905.telesip.platform.SimActivity

@Stable
internal class DialInput {
    val state = TextFieldState()
    val text get() = state.text.toString()
    private var external by mutableStateOf<String?>(null)
    val imported get() = external != null && state.text.toString() == external
    val target by derivedStateOf { runCatching { parseDial(text) }.getOrNull() }
    val hasSuffix get() = !target?.postDial.isNullOrEmpty()

    /** External app dial requests still require review; edits and pasted replacements do not. */
    fun loadExternal(number: String) = load(number, review = true)

    fun load(number: String, review: Boolean = false) {
        external = if (review) number else null
        state.setTextAndPlaceCursorAtEnd(number)
        state.undoState.clearHistory()
    }

    fun clear() {
        external = null
        state.clearText()
        state.undoState.clearHistory()
    }

    fun insert(digit: Char) {
        state.edit {
            if (length >= 1024 && selection.collapsed) return@edit
            val start = selection.min
            replace(start, selection.max, digit.toString())
            selection = TextRange(start + 1)
        }
    }

    fun erase() {
        state.edit {
            val end = selection.max
            val start = if (selection.collapsed) (end - 1).coerceAtLeast(0) else selection.min
            replace(start, end, "")
            selection = TextRange(start)
        }
        if (state.text.isEmpty()) state.undoState.clearHistory()
    }
}

@Composable
internal fun Dialer(
    state: PhoneState,
    input: DialInput,
    onDoNotDisturb: (Boolean) -> Unit,
    onRecents: () -> Unit,
    onSettings: () -> Unit,
    onAddAccount: () -> Unit,
    onContacts: () -> Unit,
    onDial: () -> Unit,
    onVideoCall: () -> Unit,
    onMailbox: () -> Unit,
) {
    val focus = LocalFocusManager.current
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        // A keyboard changes the available height. Keep the editor in the same pane while typing.
        val wide = maxWidth >= 620.dp
        val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val height = maxHeight
        val gap = if (height < 650.dp) 6.dp else 10.dp
        val extra = (if (state.account != null) 48.dp else 0.dp) +
            (if (!state.account?.lineName.isNullOrBlank()) 20.dp else 0.dp) +
            (if (state.account?.ignoreTlsErrors == true) 20.dp else 0.dp) +
            (if (state.sim == SimActivity.RINGING || state.sim == SimActivity.OFFHOOK) 48.dp else 0.dp)
        val fixedHeight = (if (wide) 85.dp else 319.dp + extra) + gap * 4
        val keyHeight = ((height - fixedHeight) / 4).coerceIn(54.dp, 86.dp)
        val header: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth()) {
                HomeHeader(state, onSettings, onMailbox, onRecents)
                LineCard(state, if (state.account == null) onAddAccount else onSettings)
                if (state.account != null) LineQuietSwitch(state.doNotDisturb, onDoNotDisturb)
                SimNotice(state.sim, Modifier.padding(top = 8.dp))
            }
        }
        val entry: @Composable () -> Unit = { NumberEntry(input) }
        val pad: @Composable () -> Unit = {
            Column(Modifier.widthIn(max = 410.dp).fillMaxWidth()) {
                if (!keyboardVisible || height > 560.dp || wide) {
                    Keypad(
                        keyHeight, gap,
                        onDigit = { focus.clearFocus(); input.insert(it) },
                        onMailbox = onMailbox,
                    )
                    Spacer(Modifier.height(gap + 5.dp))
                }
                DialActions(
                    canCall = state.account != null && input.text.isNotBlank(),
                    canErase = input.text.isNotEmpty(),
                    showVideo = state.account?.video == true,
                    onContacts = onContacts,
                    onDial = { focus.clearFocus(); onDial() },
                    onVideoCall = { focus.clearFocus(); onVideoCall() },
                    onErase = input::erase,
                    onClear = input::clear,
                )
            }
        }

        if (wide) {
            Row(
                Modifier.widthIn(max = 1000.dp).fillMaxWidth().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).heightIn(min = height),
                    verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                ) {
                    header()
                    entry()
                }
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) { pad() }
            }
        } else {
            Column(
                Modifier.widthIn(max = 462.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .heightIn(min = height).padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                header()
                entry()
                pad()
            }
        }
    }
}

@Composable
private fun HomeHeader(state: PhoneState, settings: () -> Unit, mailbox: () -> Unit, recents: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.app_name),
            Modifier.weight(1f),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.7).sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = recents) { HistoryIcon() }
        if (state.account != null) {
            val hasMwi = state.account.mwi
            val name = stringResource(R.string.voicemail)
            val status = if (hasMwi) mailboxState(state) else ""
            IconButton(onClick = mailbox) {
                BadgedBox(badge = {
                    if (hasMwi && (state.mwiError != null || state.voicemail.waiting != false)) {
                        val count = state.voicemail.count
                        when {
                            state.mwiError != null -> Badge(
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            ) { Text("!") }
                            state.voicemail.waiting == null ->
                                Badge(containerColor = MaterialTheme.colorScheme.secondary) { Text("?") }
                            count == null || count <= 0 -> Badge()
                            else -> Badge { Text(if (count > 99) "99+" else count.toString()) }
                        }
                    }
                }) {
                    Glyph(R.drawable.ic_voicemail, "$name $status", 27.dp)
                }
            }
        }
        IconButton(onClick = settings) {
            Glyph(R.drawable.ic_settings, stringResource(R.string.settings))
        }
    }
}

@Composable
internal fun SimNotice(activity: SimActivity, modifier: Modifier = Modifier) {
    val label = when (activity) {
        SimActivity.RINGING -> R.string.sim_ringing
        SimActivity.OFFHOOK -> R.string.sim_active
        else -> return
    }
    Surface(
        modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Row(
            Modifier.padding(vertical = 10.dp, horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Glyph(R.drawable.ic_stat_call, size = 18.dp)
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun LineQuietSwitch(enabled: Boolean, onChanged: (Boolean) -> Unit) {
    val accent = if (enabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(18.dp))
            .toggleable(value = enabled, role = Role.Switch, onValueChange = onChanged)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Glyph(R.drawable.ic_dnd, size = 20.dp, tint = accent)
        Text(stringResource(R.string.runtime_dnd), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        if (enabled) {
            Text(stringResource(R.string.runtime_reply_busy), color = accent, style = MaterialTheme.typography.labelMedium)
        }
        Switch(checked = enabled, onCheckedChange = null)
    }
}

@Composable
private fun LineCard(state: PhoneState, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val account = state.account
    val registered = state.network && state.line == LineStatus.ENABLED &&
        state.registration == RegistrationState.REGISTERED
    val warning = !state.network || state.line != LineStatus.ENABLED ||
        state.registration in setOf(RegistrationState.FAILED, RegistrationState.AUTH_FAILED, RegistrationState.NO_NETWORK) ||
        (state.standby && !state.running)
    val tint = when {
        account == null || registered -> colors.primary
        warning -> colors.tertiary
        else -> colors.onSurfaceVariant
    }
    Surface(
        onClick = action,
        shape = RoundedCornerShape(22.dp),
        color = if (account == null) colors.primaryContainer else colors.surface,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(42.dp).background(
                    when {
                        account == null -> colors.primary
                        registered -> colors.primaryContainer
                        warning -> colors.tertiaryContainer
                        else -> colors.surfaceVariant
                    },
                    CircleShape,
                ),
                contentAlignment = Alignment.Center,
            ) {
                if (account == null) Glyph(R.drawable.ic_plus, tint = colors.onPrimary)
                else Glyph(R.drawable.ic_stat_call, size = 22.dp, tint = tint)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (account == null) stringResource(R.string.add_account)
                    else account.lineName.ifBlank { "${account.username}@${account.authority}" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (account == null) colors.onPrimaryContainer else colors.onSurface,
                )
                if (account != null && account.lineName.isNotBlank()) {
                    Text(
                        "${account.username}@${account.authority}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    when {
                        account == null -> stringResource(R.string.connect_provider)
                        state.reconnecting -> stringResource(R.string.media_reconnecting)
                        state.line != LineStatus.ENABLED -> stringResource(lineLabel(state.line))
                        !state.network -> stringResource(R.string.no_network)
                        state.standby && !state.running -> stringResource(R.string.standby_stopped)
                        !state.standby && state.registration == RegistrationState.OFFLINE ->
                            stringResource(R.string.outgoing_only)
                        else -> stringResource(registrationLabel(state.registration))
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = tint,
                )
                if (account?.ignoreTlsErrors == true) TlsWarning()
            }
            Glyph(R.drawable.ic_next, size = 18.dp, tint = tint)
        }
    }
}

@Composable
internal fun NumberEntry(input: DialInput, formatter: DialFormatter? = rememberDialFormatter()) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.dial_hint)
    val raw = input.text
    val display = remember(formatter, raw) { formatter?.format(raw) ?: raw }
    val size = when (display.length) {
        in 0..11 -> 40.sp
        in 12..15 -> 32.sp
        in 16..22 -> 25.sp
        else -> 21.sp
    }
    Column(
        Modifier.fillMaxWidth().heightIn(min = 94.dp).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        BasicTextField(
            state = input.state,
            outputTransformation = formatter,
            inputTransformation = InputTransformation {
                if (length > 1024 || asCharSequence().any(Char::isISOControl)) revertAllChanges()
            },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            textStyle = MaterialTheme.typography.headlineMedium.copy(
                color = colors.onSurface,
                textAlign = TextAlign.Center,
                textDirection = TextDirection.Ltr,
                fontSize = size,
                lineHeight = size * 1.25f,
                fontWeight = FontWeight.Medium,
                letterSpacing = (-0.5).sp,
            ),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
                autoCorrectEnabled = false,
            ),
            onKeyboardAction = { focus.clearFocus() },
            decorator = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = 52.dp), contentAlignment = Alignment.Center) {
                    if (input.text.isEmpty()) {
                        Text(label, style = MaterialTheme.typography.titleLarge, color = colors.onSurfaceVariant)
                    }
                    inner()
                }
            },
        )
        val target = input.target
        val caption = when {
            target != null && target.postDial.isNotEmpty() ->
                stringResource(R.string.dial_main, formatter?.format(target.main) ?: target.main)
            input.imported -> stringResource(R.string.review_before_call)
            input.text.isEmpty() -> stringResource(R.string.dial_help)
            else -> null
        }
        Text(
            caption.orEmpty(),
            color = if (input.hasSuffix) colors.tertiary else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val keys = listOf(
    '1' to "", '2' to "ABC", '3' to "DEF",
    '4' to "GHI", '5' to "JKL", '6' to "MNO",
    '7' to "PQRS", '8' to "TUV", '9' to "WXYZ",
    '*' to "P", '0' to "+", '#' to "W",
).chunked(3)

@Composable
private fun Keypad(height: Dp, gap: Dp, onDigit: (Char) -> Unit, onMailbox: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        keys.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { (digit, letters) ->
                    val longPress: (() -> Unit)? = when (digit) {
                        '1' -> onMailbox
                        '*', '#', '0' -> ({ onDigit(letters.first()) })
                        else -> null
                    }
                    val longLabel = when (digit) {
                        '1' -> stringResource(R.string.voicemail)
                        '*' -> stringResource(R.string.pause)
                        '#' -> stringResource(R.string.wait)
                        '0' -> stringResource(R.string.plus)
                        else -> null
                    }
                    Column(
                        Modifier.weight(1f).testTag("dial.$digit")
                            .clip(RoundedCornerShape(28.dp)).background(colors.surface)
                            .combinedClickable(
                                role = Role.Button,
                                onLongClick = longPress,
                                onLongClickLabel = longLabel,
                                onClick = { onDigit(digit) },
                            )
                            .heightIn(min = height).padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        val big = height >= 70.dp
                        Text(
                            digit.toString(),
                            fontWeight = FontWeight.Medium,
                            fontSize = if (big) 32.sp else 27.sp,
                            lineHeight = if (big) 36.sp else 30.sp,
                        )
                        if (digit == '1') {
                            Glyph(R.drawable.ic_voicemail, size = 16.dp, tint = colors.primary)
                        } else {
                            Text(
                                letters,
                                color = if (longPress == null) colors.onSurfaceVariant else colors.primary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = if (longPress == null) 10.sp else 12.sp,
                                lineHeight = 14.sp,
                                letterSpacing = 1.4.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DialActions(
    canCall: Boolean,
    canErase: Boolean,
    showVideo: Boolean,
    onContacts: () -> Unit,
    onDial: () -> Unit,
    onVideoCall: () -> Unit,
    onErase: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            IconButton(onClick = onContacts, modifier = Modifier.size(56.dp)) {
                Glyph(R.drawable.ic_contacts, stringResource(R.string.contacts), 27.dp)
            }
        }
        if (showVideo) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                IconButton(
                    onClick = onVideoCall,
                    enabled = canCall,
                    modifier = Modifier.size(56.dp).testTag("dial.video"),
                ) {
                    Glyph(
                        R.drawable.ic_video,
                        stringResource(R.string.video_call),
                        27.dp,
                        if (canCall) colors.primary else colors.onSurface.copy(alpha = 0.35f),
                    )
                }
            }
        }
        Button(
            onClick = onDial,
            enabled = canCall,
            modifier = Modifier.weight(1.85f).heightIn(min = 62.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Glyph(R.drawable.ic_stat_call, size = 23.dp)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.call), style = MaterialTheme.typography.titleMedium)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(56.dp).clip(CircleShape).combinedClickable(
                    enabled = canErase,
                    role = Role.Button,
                    onClick = onErase,
                    onLongClick = onClear,
                    onLongClickLabel = stringResource(R.string.clear),
                ),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(
                    R.drawable.ic_backspace, stringResource(R.string.erase), 27.dp,
                    if (canErase) colors.onSurface else colors.onSurface.copy(alpha = 0.35f),
                )
            }
        }
    }
}
