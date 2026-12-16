package io.github.xrh0905.telesip.ui

import android.content.ClipData
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.xrh0905.telesip.core.parseDial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Uses only in-memory text fields, formatting metadata and a private test clipboard. */
@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class DialFormatterTest {
    @get:Rule val compose = createComposeRule()

    @Test fun localNumbersFollowRegionChangesAndLanguageOnlyFallbacks() {
        val languages = mutableStateOf("en-US")
        val selected = AtomicReference<String?>()
        compose.setContent {
            val config = Configuration(LocalConfiguration.current).apply {
                setLocales(LocaleList.forLanguageTags(languages.value))
            }
            CompositionLocalProvider(LocalConfiguration provides config) {
                val formatter = rememberDialFormatter()
                SideEffect { selected.set(formatter?.region) }
            }
        }
        for ((tags, region) in listOf("en-US" to "US", "zh,en-GB" to "GB", "fr" to "ZZ", "zh-CN" to "CN")) {
            compose.runOnIdle { languages.value = tags }
            compose.waitUntil(5000) { selected.get() == region }
        }
    }

    private fun assertGroups(formatter: DialFormatter, expected: String) {
        val raw = expected.replace(" ", "")
        val display = formatter.format(raw)
        // Android metadata revisions can use hyphens or parentheses for the same groups.
        assertEquals(expected, display.replace(Regex("[^+0-9]+"), " ").trim())
        assertEquals(raw, parseDial(display).main)
    }

    @Test fun countryCallingCodeChoosesTheGroupingAsTheNumberGrows() {
        val formatter = DialFormatter("US")
        assertGroups(formatter, "+1 202 555 0167")
        assertGroups(formatter, "+44 20 7946 0018")
        assertGroups(formatter, "+86 138 0013 8000")
        assertGroups(formatter, "+33 1 42 34 56 78")
        assertGroups(formatter, "+81 3 1234 5678")
        assertGroups(formatter, "+49 30 123456")
        val partial = "+44207946"
        assertTrue(formatter.format(partial).startsWith("+44 "))
        for (count in 1..partial.length) {
            val raw = partial.take(count)
            assertEquals(raw, formatter.format(raw).filter { it == '+' || it.isDigit() })
        }
    }

    @Test fun nationalNumbersKeepTheirTrunkPrefixesAndLocalGrouping() {
        assertGroups(DialFormatter("US"), "202 555 0167")
        assertGroups(DialFormatter("GB"), "020 7946 0018")
        assertGroups(DialFormatter("CN"), "138 0013 8000")
        assertGroups(DialFormatter("FR"), "01 42 34 56 78")
        assertGroups(DialFormatter("JP"), "03 1234 5678")
    }

    @Test fun neverReformatsExtensionsServiceCodesAddressesOrManualSpacing() {
        val formatter = DialFormatter("US")
        for (raw in listOf(
            "", "+", "911", "1000", "123456", "*97", "*21*2025550167#", "2025550167#",
            "1000PP23W4#", "sip:p.w@pbx.invalid;transport=tls", "sips:2025550167@pbx.invalid",
            "2025550167@pbx.invalid", "2025550167;transport=udp", "+1 (202) 555-0167",
            "(202) 555-0167", "1".repeat(1024), "+1234567890123456",
        )) {
            assertEquals(raw, formatter.format(raw))
        }
    }

    @Test fun onlyTheMainNumberIsGroupedAndExtraKeysStayByteForByteIntact() {
        val formatter = DialFormatter("JP")
        val main = "+442079460018"
        val formatted = formatter.format(main)
        assertTrue(formatted != main)
        for (tail in listOf("PP23W4#", ",23;4#", "p12w34", "W*0;2", "P")) {
            val raw = "tel:" + main + tail
            val display = formatter.format(raw)
            assertEquals("tel:" + formatted + tail, display)
            assertEquals(parseDial(raw), parseDial(display))
        }
    }

    @Test fun visualSelectionMapsToDigitsAndBackspaceSkipsSyntheticSeparators() {
        val formatter = DialFormatter("CN")
        val raw = "+8613812345678"
        val display = formatter.format(raw)
        val start = display.indexOf("1234")
        assertTrue(start > raw.indexOf("1234"))
        val input = DialInput().apply { loadExternal(raw) }
        compose.setContent { TeleSipTheme { NumberEntry(input, formatter) } }
        val field = compose.onNode(hasSetTextAction())
        field.assert(hasText(display)).performClick()
        field.performTextInputSelection(TextRange(start, start + 4), false)
        compose.runOnIdle { assertEquals(TextRange(6, 10), input.state.selection) }
        field.performTextInput("8765")
        compose.runOnIdle { assertEquals("+8613887655678", input.text) }
        field.performTextInputSelection(TextRange(start), false)
        compose.runOnIdle {
            input.erase()
            assertEquals("+861387655678", input.text)
            assertEquals(TextRange(5), input.state.selection)
            input.insert('8')
            assertEquals("+8613887655678", input.text)
        }
    }

    private class TestClipboard(text: String) : Clipboard {
        var entry: ClipEntry? = ClipEntry(ClipData.newPlainText("test", text))
        override suspend fun getClipEntry() = entry
        override suspend fun setClipEntry(clipEntry: ClipEntry?) { entry = clipEntry }
        override val nativeClipboard: android.content.ClipboardManager
            get() = error("This test must not access the system clipboard")
    }

    @Test fun pasteAndCopyPreserveTheNumberAndPostDialSequence() {
        val formatter = DialFormatter("GB")
        val raw = "+12025550167P2W3#"
        val clipboard = TestClipboard(raw)
        val input = DialInput()
        compose.setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                TeleSipTheme { NumberEntry(input, formatter) }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        field.performClick().performSemanticsAction(SemanticsActions.PasteText)
        compose.runOnIdle {
            assertEquals(raw, input.text)
            assertFalse(input.imported)
            clipboard.entry = null
        }
        field.assert(hasText(formatter.format(raw)))
        field.performTextInputSelection(TextRange(0, raw.length), true)
        field.performSemanticsAction(SemanticsActions.CopyText)
        compose.runOnIdle {
            val copy = checkNotNull(clipboard.entry).clipData.getItemAt(0).text.toString()
            assertEquals(parseDial(raw), parseDial(copy))
            assertTrue(copy.endsWith("P2W3#"))
            assertEquals(raw, input.text)
        }
    }
}
