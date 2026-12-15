package io.github.xrh0905.telesip.ui

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.core.Account

// Apply to the entire form and dial pad. Post-dial input can also contain a PIN.
internal val privateKeyboard = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod(
        PlatformTextInputMethodRequest { info ->
            val connection = request.createInputConnection(info)
            info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI
            if ((info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT) {
                info.inputType = info.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            connection
        },
    )
}

// Explicit in-memory state avoids putting secrets in the saved-state bundle when a form scrolls away.
internal class Credentials(account: Account) {
    val sip = TextFieldState(account.password)
    val relay = TextFieldState(account.stunPassword)

    fun fill(draft: Account) = draft.copy(password = sip.text.toString(), stunPassword = relay.text.toString())

    fun clear() {
        listOf(sip, relay).forEach {
            it.clearText()
            it.undoState.clearHistory()
        }
    }
}

@Composable
internal fun Password(
    @StringRes label: Int,
    state: TextFieldState,
    error: Boolean,
) {
    var revealed by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { revealed = false }
    OutlinedSecureTextField(
        state = state,
        modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.hasFocus) revealed = false },
        label = { Text(stringResource(label)) },
        isError = error,
        supportingText = if (error) ({ Text(stringResource(R.string.invalid_field)) }) else null,
        shape = RoundedCornerShape(14.dp),
        textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Next,
        ),
        trailingIcon = {
            IconButton(onClick = { revealed = !revealed }) {
                Glyph(
                    if (revealed) R.drawable.ic_eye_off else R.drawable.ic_eye,
                    stringResource(if (revealed) R.string.hide_password else R.string.show_password),
                )
            }
        },
    )
}
