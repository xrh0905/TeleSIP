// Android keeps its offline as-you-type metadata behind this public wrapper.
@file:Suppress("DEPRECATION")

package io.github.xrh0905.telesip.ui

import android.telephony.PhoneNumberFormattingTextWatcher
import android.text.Selection
import android.text.SpannableStringBuilder
import androidx.annotation.WorkerThread
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun rememberDialFormatter(): DialFormatter? {
    val locales = LocalConfiguration.current.locales
    val region = (0 until locales.size()).firstNotNullOfOrNull { locales[it].country.ifEmpty { null } } ?: "ZZ"
    // The platform may load numbering metadata on construction. The keypad remains usable meanwhile.
    val formatter by produceState<DialFormatter?>(null, region) {
        value = withContext(Dispatchers.Default) { runCatching { DialFormatter(region) }.getOrNull() }
    }
    return formatter?.takeIf { it.region == region }
}

internal class DialFormatter @WorkerThread constructor(val region: String) : OutputTransformation {
    private val watcher = PhoneNumberFormattingTextWatcher(region.uppercase(Locale.ROOT))

    fun format(raw: String): String {
        val start = if (raw.startsWith("tel:", ignoreCase = true)) 4 else 0
        val end = raw.indexOfAny(charArrayOf('P', 'p', 'W', 'w', ',', ';'), start)
            .let { if (it < 0) raw.length else it }
        val international = raw.getOrNull(start) == '+'
        val firstDigit = if (international) start + 1 else start
        // Leave short PBX extensions, service codes, SIP URIs and user-provided spacing untouched.
        if (end - firstDigit !in (if (international) 3..15 else 7..17)) return raw
        for (i in firstDigit until end) if (raw[i] !in '0'..'9') return raw
        for (i in end until raw.length) if (raw[i] !in "0123456789*#PpWw,; ().-\u00a0") return raw

        // Never pass post-dial data to a formatter or attach the watcher to the editable field.
        val main = raw.substring(start, end)
        val formatted = try {
            val copy = SpannableStringBuilder(main)
            Selection.setSelection(copy, copy.length)
            watcher.afterTextChanged(copy)
            copy.toString()
        } catch (_: RuntimeException) {
            return raw
        }
        // Only accept insertions of separators that our parser can also handle after copy/paste.
        if (formatted == main || formatted.filterNot { it in " ().-\u00a0" } != main) return raw
        return raw.replaceRange(start, end, formatted)
    }

    override fun TextFieldBuffer.transformOutput() {
        val raw = asCharSequence().toString()
        val display = format(raw)
        if (display == raw) return
        // One insertion per run makes e.g. ") " a single cursor boundary. Replacing the entire
        // buffer would prevent Compose from mapping taps and selections back to raw digit offsets.
        var input = 0
        var output = 0
        while (output < display.length) {
            if (display[output] == raw.getOrNull(input)) {
                input++
                output++
            } else {
                val start = output
                while (output < display.length && display[output] != raw.getOrNull(input)) output++
                replace(start, start, display.substring(start, output))
            }
        }
    }
}
