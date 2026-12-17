package io.github.xrh0905.telesip.ui

import android.content.Intent
import android.net.Uri
import android.provider.CallLog.Calls
import android.text.InputType
import android.text.format.DateUtils
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xrh0905.telesip.CALL_CHANNEL
import io.github.xrh0905.telesip.LineStatus
import io.github.xrh0905.telesip.PhoneState
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.STANDBY_CHANNEL
import io.github.xrh0905.telesip.core.Account
import io.github.xrh0905.telesip.core.RegistrationState
import io.github.xrh0905.telesip.core.VoicemailState
import io.github.xrh0905.telesip.platform.CallSource
import io.github.xrh0905.telesip.platform.RecentCall
import io.github.xrh0905.telesip.platform.RecentPage
import io.github.xrh0905.telesip.platform.SimActivity
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Exercises the production composables with in-memory callbacks. No calls or account changes. */
@RunWith(AndroidJUnit4::class)
class DialerTest {
    @get:Rule val compose = createComposeRule()
    private val session = UiSession()
    private val requests = mutableListOf<String>()
    private val requestVideos = mutableListOf<Boolean>()
    private val warnings = mutableListOf<Int>()
    private var openedSystem = false
    private val channelVisits = mutableListOf<String>()
    private var loadRetries = 0
    private var profileRemovals = 0
    private val historyLoads = mutableListOf<Int>()
    private var history = emptyList<RecentCall>()
    private var historyUnavailable = false
    private var systemHistoryVisits = 0
    private var appSettingsVisits = 0
    private var batteryLimited = false
    private var batteryVisits = 0
    private var saved: Account? = null
    private var phone by mutableStateOf(
        PhoneState(
            loaded = true,
            network = true,
            line = LineStatus.ENABLED,
            registration = RegistrationState.REGISTERED,
            account = Account(server = "pbx.invalid", username = "fixture", voicemail = "8000", mwi = true, video = true),
            voicemail = VoicemailState(waiting = true, count = 3),
        ),
    )

    private fun label(res: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(res)
    private fun text(res: Int) = compose.onNodeWithText(label(res))
    private fun action(res: Int) = compose.onNodeWithContentDescription(label(res))
    private fun dialogAction(res: Int) =
        compose.onNode(hasText(label(res)) and hasAnyAncestor(isDialog()))

    private fun digit(value: Char, hold: Boolean = false) {
        // A voicemail badge can have the same text as a key.
        val node = compose.onNodeWithTag("dial.$value").assert(hasText(value.toString()))
        node.performScrollTo()
        if (hold) node.performTouchInput { longClick() } else node.performClick()
    }

    private fun record(request: Request.Dial) {
        requests.add(request.number)
        requestVideos.add(request.video)
    }

    private fun recent(
        id: Int,
        number: String? = "${7000 + id}",
        type: Int = Calls.INCOMING_TYPE,
        source: CallSource = CallSource.SIM,
    ) = RecentCall(
        id = id.toLong(),
        name = "Entry $id",
        number = number,
        type = type,
        timeMillis = 1_700_000_000_000L - 60_000L * id,
        durationSeconds = 83,
        line = "Fixture",
        source = source,
    )

    private fun render() {
        compose.setContent {
            TeleSipTheme {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    AccountGate(
                        phone,
                        onRetry = { loadRetries++ },
                        onRemove = {
                            profileRemovals++
                            phone = phone.copy(loadFailed = false, account = null)
                        },
                    ) {
                        when (session.page) {
                            Page.HOME -> Dialer(
                                phone, session.dial,
                                onDoNotDisturb = { phone = phone.copy(doNotDisturb = it) },
                                onRecents = { session.page = Page.RECENTS },
                                onSettings = { session.page = Page.SETTINGS },
                                onAddAccount = { session.edit(null) },
                                onContacts = {
                                    session.importNumbers(listOf("7000", "8001,3;4"), warnings::add, review = false)
                                },
                                onDial = { session.prepareCall(phone, warnings::add, ::record) },
                                onVideoCall = { session.prepareCall(phone, warnings::add, ::record, video = true) },
                                onMailbox = { session.prepareCall(phone, warnings::add, ::record, mailbox = true) },
                            )
                            Page.RECENTS -> RecentsPage(
                                allowed = Access.HISTORY in session.granted,
                                onBack = { session.back(phone.account) },
                                onPermission = { session.denied = Access.HISTORY },
                                onAppSettings = { appSettingsVisits++ },
                                onSystemHistory = { systemHistoryVisits++ },
                                onPreview = session::previewRecent,
                                load = { limit ->
                                    historyLoads.add(limit)
                                    RecentPage(history.take(limit), history.size > limit, historyUnavailable)
                                },
                            )
                            Page.SETTINGS -> SettingsPage(
                                phone, session.granted,
                                blockedChannels = session.blockedChannels,
                                batteryLimited = batteryLimited,
                                onChannelSettings = { channelVisits.add(it) },
                                onDoNotDisturb = { phone = phone.copy(doNotDisturb = it) },
                                onBatterySettings = { batteryVisits++ },
                                onBack = { session.back(phone.account) },
                                onAccount = { session.edit(phone.account) },
                                onRemove = { error("No removal in this fixture") },
                                onStandby = {
                                    if (it) session.granted += Access.MIC
                                    phone = phone.copy(standby = it, running = it)
                                },
                                onRetry = {},
                                onPhoneAccounts = { openedSystem = true },
                                onPermission = { session.denied = it },
                                onAppSettings = {},
                            )
                            Page.ACCOUNT -> AccountEditor(
                                session.draft, session.credentials,
                                creating = phone.account == null,
                                openMailbox = session.editingMailbox,
                                onChange = { session.draft = it },
                                onBack = { session.back(phone.account) },
                                onSave = { saved = it; session.closeEditor(saved = true) },
                            )
                        }
                    }
                }
                Prompts(
                    phone, session,
                    onPermissionSettings = {},
                    onConfirmCall = ::record,
                    onRemove = { error("No removal in this fixture") },
                )
            }
        }
    }

    @Test fun shortLongPressAndMailboxAreDistinct() {
        render()
        text(R.string.call).assertIsNotEnabled()
        digit('0', hold = true)
        digit('*')
        digit('#')
        compose.runOnIdle { assertEquals("+*#", session.dial.text) }
        action(R.string.erase).performClick()
        compose.runOnIdle { assertEquals("+*", session.dial.text) }
        action(R.string.erase).performTouchInput { longClick() }
        digit('1', hold = true)
        compose.runOnIdle {
            assertTrue(session.dial.text.isEmpty())
            assertEquals(listOf("8000"), requests)
        }
    }

    @Test fun optionalPermissionsStayOutOfCallAndStandbyRequests() {
        val required = setOf(Access.CALL, Access.MIC)
        assertTrue(Request.Dial("7000").missing(phone, required).isEmpty())
        assertTrue(Request.EnableStandby.missing(phone, required).isEmpty())
        render()
        action(R.string.settings).performClick()
        text(R.string.call_history).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Access.HISTORY, session.denied) }
        dialogAction(R.string.cancel).performClick()
        text(R.string.sim_state).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Access.SIM, session.denied) }
        dialogAction(R.string.cancel).performClick()
        compose.runOnIdle { assertTrue(historyLoads.isEmpty()) }
    }

    @Test fun videoCallsRequestCameraWhileVoiceCallsDoNot() {
        val base = setOf(Access.CALL, Access.MIC)
        assertTrue(Request.Dial("7000").missing(phone, base).isEmpty())
        assertEquals(setOf(Access.CAMERA), Request.Dial("7000", video = true).missing(phone, base))
        assertTrue(Request.Dial("7000", video = true).missing(phone, base + Access.CAMERA).isEmpty())
        render()
        digit('7')
        action(R.string.video_call).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("7"), requests)
            assertEquals(listOf(true), requestVideos)
            session.dial.clear()
        }
        digit('8')
        text(R.string.call).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("7", "8"), requests)
            assertEquals(listOf(true, false), requestVideos)
        }
    }

    @Test fun accountEditorTogglesVideoCalling() {
        render()
        action(R.string.settings).performClick()
        text(R.string.edit_account).performScrollTo().performClick()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(label(R.string.audio)))
        text(R.string.audio).performClick()
        list.performScrollToNode(hasText(label(R.string.video_calling)))
        text(R.string.video_calling).assertIsOn().performClick()
        text(R.string.video_calling).assertIsOff()
        text(R.string.save).performClick()
        compose.runOnIdle { assertEquals(false, saved?.video) }
    }

    @Test fun videoActionIsHiddenWhenAccountVideoIsOff() {
        phone = phone.copy(account = checkNotNull(phone.account).copy(video = false))
        render()
        action(R.string.video_call).assertDoesNotExist()
        digit('7')
        text(R.string.call).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("7"), requests)
            assertEquals(listOf(false), requestVideos)
        }
    }

    @Test fun historyAccessRequiresExplicitPermissionAndOffersSystemFallback() {
        render()
        action(R.string.recent_calls).performClick()
        text(R.string.history_restricted).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(historyLoads.isEmpty() && session.denied == null) }
        text(R.string.allow_history).performScrollTo().performClick()
        dialogAction(R.string.app_settings).assertIsDisplayed()
        dialogAction(R.string.cancel).performClick()
        text(R.string.system_history).performScrollTo().performClick()
        text(R.string.app_settings).performScrollTo().performClick()
        action(R.string.back).performClick()
        compose.runOnIdle {
            assertEquals(1, systemHistoryVisits)
            assertEquals(1, appSettingsVisits)
            assertTrue(historyLoads.isEmpty() && requests.isEmpty())
        }
    }

    @Test fun providerRestrictionIsVisibleEvenAfterPermissionGrant() {
        historyUnavailable = true
        session.granted = setOf(Access.HISTORY)
        render()
        action(R.string.recent_calls).performClick()
        text(R.string.history_unavailable).performScrollTo().assertIsDisplayed()
        text(R.string.allow_history).assertDoesNotExist()
        text(R.string.system_history).performScrollTo().performClick()
        compose.runOnIdle {
            historyUnavailable = false
            assertEquals(1, systemHistoryVisits)
        }
        text(R.string.refresh_history).performClick()
        text(R.string.history_empty).assertIsDisplayed()
    }

    @Test fun simCallHistoryShowsOnlyTheMainNumberAndDialsDirectly() {
        history = listOf(recent(1, "7001PP12W34", Calls.OUTGOING_TYPE))
        session.granted = setOf(Access.HISTORY)
        render()
        compose.runOnIdle { assertTrue(historyLoads.isEmpty()) }
        action(R.string.recent_calls).performClick()
        compose.onNodeWithText("Entry 1").assertIsDisplayed()
        compose.onNodeWithText("7001PP12W34").assertDoesNotExist()
        compose.onNodeWithText(DateUtils.formatElapsedTime(83)).assertIsDisplayed()
        val line = InstrumentationRegistry.getInstrumentation().targetContext.getString(
            R.string.history_line, label(R.string.sim_line), "Fixture",
        )
        compose.onNodeWithText(line).assertIsDisplayed()
        text(R.string.call_outgoing).assertIsDisplayed()
        compose.onNodeWithText("7001").performClick()
        compose.runOnIdle {
            assertEquals(Page.HOME, session.page)
            assertTrue(requests.isEmpty() && !session.dial.imported)
            assertEquals("7001", session.dial.text)
        }
        text(R.string.review_before_call).assertDoesNotExist()
        text(R.string.call).performClick()
        text(R.string.review_call).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("7001"), requests) }
    }

    @Test fun privateHistoryEntryCannotExposeCachedNameOrBeSelected() {
        history = listOf(recent(1, null, Calls.MISSED_TYPE, CallSource.OTHER))
        session.granted = setOf(Access.HISTORY)
        render()
        action(R.string.recent_calls).performClick()
        text(R.string.number_private).assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        compose.onNodeWithText("Entry 1").assertDoesNotExist()
        text(R.string.call_missed).assertIsDisplayed()
        action(R.string.back).performClick()
        compose.runOnIdle { assertTrue(session.dial.text.isEmpty() && requests.isEmpty()) }
    }

    @Test fun historyLoadsMoreOnScrollAndRefreshRestartsAtTheNewestCall() {
        history = (1..51).map { recent(it, source = CallSource.TELESIP) }
        session.granted = setOf(Access.HISTORY)
        render()
        action(R.string.recent_calls).performClick()
        compose.onNodeWithText("Entry 1").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(50), historyLoads) }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(50)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Entry 51"))
        compose.onNodeWithText("Entry 51").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(50, 100), historyLoads) }
        text(R.string.refresh_history).performClick()
        compose.onNodeWithText("Entry 1").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(50, 100, 50), historyLoads)
            session.granted = emptySet()
        }
        compose.onNodeWithText("Entry 1").assertDoesNotExist()
        text(R.string.allow_history).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(50, 100, 50), historyLoads)
            session.granted = setOf(Access.HISTORY)
        }
        compose.onNodeWithText("Entry 1").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(50, 100, 50, 50), historyLoads) }
    }

    @Test fun simStatusIsInformationalOnBothPages() {
        session.granted = setOf(Access.SIM)
        phone = phone.copy(sim = SimActivity.RINGING)
        render()
        text(R.string.sim_ringing).assertIsDisplayed()
        digit('7')
        text(R.string.call).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("7"), requests)
            phone = phone.copy(sim = SimActivity.OFFHOOK)
        }
        text(R.string.sim_active).performScrollTo().assertIsDisplayed()
        action(R.string.settings).performScrollTo().performClick()
        text(R.string.sim_active).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { phone = phone.copy(sim = SimActivity.IDLE) }
        text(R.string.sim_active).assertDoesNotExist()
        text(R.string.sim_ringing).assertDoesNotExist()
    }

    @Test fun postDialSequenceDialsWithoutApproval() {
        render()
        "1000".forEach { digit(it) }
        repeat(2) { digit('*', hold = true) }
        digit('2')
        digit('3')
        digit('#', hold = true)
        digit('4')
        digit('#')
        compose.runOnIdle { assertEquals("1000PP23W4#", session.dial.text) }
        text(R.string.call).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("1000PP23W4#"), requests) }
        text(R.string.review_call).assertDoesNotExist()
        text(R.string.post_dial_warning).assertDoesNotExist()
    }

    @Test fun pastedOrTypedNumberDialsWithoutApproval() {
        render()
        compose.onNode(hasSetTextAction()).performTextInput("7000P1W2#")
        compose.runOnIdle { assertTrue(!session.dial.imported) }
        text(R.string.call).performClick()
        compose.runOnIdle { assertEquals(listOf("7000P1W2#"), requests) }
        text(R.string.review_call).assertDoesNotExist()
        text(R.string.review_before_call).assertDoesNotExist()
    }

    @Test fun browserTelAndSipLinksLoadNumberForReview() {
        session.receiveIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("tel:%2B10086%2C12")).addCategory(Intent.CATEGORY_BROWSABLE),
            warnings::add,
        )
        render()
        compose.runOnIdle {
            assertEquals("+10086,12", session.dial.text)
            assertTrue(session.dial.imported)
        }
        text(R.string.call).performClick()
        text(R.string.review_call).assertIsDisplayed()
        dialogAction(R.string.cancel).performClick()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }

        compose.runOnIdle { session.dial.clear() }
        session.receiveIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("sip:alice@pbx.invalid;transport=tcp"))
                .addCategory(Intent.CATEGORY_BROWSABLE),
            warnings::add,
        )
        compose.runOnIdle {
            assertEquals("sip:alice@pbx.invalid;transport=tcp", session.dial.text)
            assertTrue(session.dial.imported)
        }
    }

    @Test fun viewIntentWithUnsupportedSchemeOrActionIsIgnored() {
        session.receiveIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/7000")), warnings::add)
        session.receiveIntent(Intent(Intent.ACTION_MAIN, Uri.parse("tel:7000")), warnings::add)
        compose.runOnIdle {
            assertEquals("", session.dial.text)
            assertTrue(warnings.isEmpty())
        }
    }

    @Test fun replacingExternalNumberWithManualTextClearsReview() {
        session.receiveIntent(Intent(Intent.ACTION_DIAL, Uri.parse("tel:7000")), warnings::add)
        render()
        compose.runOnIdle { assertTrue(session.dial.imported) }
        compose.onNode(hasSetTextAction()).performTextReplacement("8000P1")
        compose.runOnIdle { assertTrue(!session.dial.imported) }
        text(R.string.call).performClick()
        compose.runOnIdle { assertEquals(listOf("8000P1"), requests) }
        text(R.string.review_call).assertDoesNotExist()
    }

    @Test fun externalSipAddressKeepsParametersAndRequiresConfirmation() {
        val uri = "sip:p.w@pbx.invalid;transport=tcp"
        session.receiveIntent(Intent(Intent.ACTION_DIAL, Uri.parse(uri)), warnings::add)
        render()
        text(R.string.call).performClick()
        text(R.string.review_call).assertIsDisplayed()
        text(R.string.post_dial_warning).assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        dialogAction(R.string.call).performClick()
        compose.runOnIdle { assertEquals(listOf(uri), requests) }
    }

    @Test fun contactChoicePreservesOriginalDigitsAndDialsDirectly() {
        render()
        action(R.string.contacts).performClick()
        compose.onNodeWithText("8001").performClick()
        compose.runOnIdle {
            assertEquals("8001,3;4", session.dial.text)
            assertTrue(!session.dial.imported)
        }
        text(R.string.call).performClick()
        text(R.string.review_call).assertDoesNotExist()
        text(R.string.post_dial_warning).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("8001,3;4"), requests) }
    }

    @Test fun singleContactNumberDialsWithoutApproval() {
        render()
        compose.runOnIdle { session.importNumbers(listOf("8000P1"), warnings::add, review = false) }
        compose.runOnIdle { assertTrue(!session.dial.imported) }
        text(R.string.call).performClick()
        compose.runOnIdle { assertEquals(listOf("8000P1"), requests) }
        text(R.string.review_call).assertDoesNotExist()
    }

    @Test fun disabledSystemLineDoesNotCallEvenWhenRegistered() {
        phone = phone.copy(line = LineStatus.DISABLED)
        session.receiveIntent(Intent(Intent.ACTION_DIAL, Uri.parse("tel:7000%2C3%3B4%23")), warnings::add)
        render()
        text(R.string.call).performClick()
        text(R.string.line_disabled).assertIsDisplayed()
        text(R.string.registered).assertIsDisplayed()
        text(R.string.manage_line).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("7000,3;4#", session.dial.text)
            assertTrue(openedSystem)
            assertEquals(listOf(R.string.check_line), warnings)
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun settingsShowPermissionRecoveryAndBackgroundState() {
        render()
        action(R.string.settings).performClick()
        text(R.string.background_calls).performScrollTo().performClick()
        text(R.string.standby_on).performScrollTo().assertIsDisplayed()
        text(R.string.notifications_missing).performScrollTo().assertIsDisplayed()
        text(R.string.allow_notifications).performScrollTo().performClick()
        dialogAction(R.string.app_settings).assertIsDisplayed()
        dialogAction(R.string.cancel).performClick()
        compose.runOnIdle { assertTrue(phone.standby) }
    }

    @Test fun batteryRestrictionOffersBatterySettingsWhileStandbyIsOn() {
        session.granted = setOf(Access.MIC, Access.ALERT)
        batteryLimited = true
        phone = phone.copy(standby = true, running = true)
        render()
        action(R.string.settings).performClick()
        text(R.string.battery_hint).performScrollTo().assertIsDisplayed()
        text(R.string.battery_settings).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, batteryVisits) }
        batteryLimited = false
        phone = phone.copy(standby = false, running = false)
    }

    @Test fun channelsShowIndependentPreferencesAndLinkToTheirOwnSettings() {
        session.granted = setOf(Access.MIC, Access.ALERT)
        session.blockedChannels = setOf(STANDBY_CHANNEL)
        phone = phone.copy(standby = true, running = true)
        render()
        action(R.string.settings).performClick()
        text(R.string.channel_hidden).performScrollTo().assertIsDisplayed()
        text(R.string.allow_notifications).assertDoesNotExist()
        text(R.string.channel_settings).performScrollTo().performClick()
        text(R.string.runtime_channel).performScrollTo().assert(hasText(label(R.string.runtime_channel_off))).performClick()
        text(R.string.runtime_call_channel).performScrollTo().assert(hasText(label(R.string.runtime_channel_on))).performClick()
        compose.runOnIdle {
            assertEquals(listOf(STANDBY_CHANNEL, STANDBY_CHANNEL, CALL_CHANNEL), channelVisits)
            assertTrue(session.denied == null && phone.standby && phone.running)
            session.blockedChannels = setOf(CALL_CHANNEL)
        }
        text(R.string.channel_hidden).assertDoesNotExist()
        text(R.string.runtime_channel).assert(hasText(label(R.string.runtime_channel_on)))
        text(R.string.runtime_call_channel).assert(hasText(label(R.string.runtime_channel_off)))
    }

    @Test fun doNotDisturbIsSharedWithoutNotificationPermissionAndLeavesCallsAlone() {
        session.granted = setOf(Access.MIC)
        phone = phone.copy(standby = true, running = true, sim = SimActivity.OFFHOOK, calls = 1)
        render()
        text(R.string.runtime_dnd).assertIsOff().performClick()
        text(R.string.runtime_reply_busy).assertIsDisplayed()
        text(R.string.sim_active).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(phone.doNotDisturb && phone.standby && phone.running && phone.calls == 1)
            assertTrue(session.denied == null && Access.ALERT !in session.granted)
        }
        action(R.string.settings).performClick()
        text(R.string.runtime_dnd_detail).performScrollTo().assertIsDisplayed()
        text(R.string.runtime_dnd).assertIsOn().performClick()
        text(R.string.background_calls).performScrollTo().assertIsOn()
        action(R.string.back).performClick()
        text(R.string.runtime_dnd).assertIsOff()
        text(R.string.runtime_reply_busy).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(!phone.doNotDisturb && phone.standby && phone.running && phone.calls == 1)
            assertEquals(SimActivity.OFFHOOK, phone.sim)
            assertTrue(session.denied == null && requests.isEmpty())
        }
    }

    @Test fun lineNameAndSipDisplayNameAreIndependentOfTheLogin() {
        val account = checkNotNull(phone.account).copy(lineName = "Office", displayName = "Front desk",
            shortDescription = "Building A")
        phone = phone.copy(account = account)
        render()
        compose.onNodeWithText("Office").assertIsDisplayed()
        compose.onNodeWithText("fixture@pbx.invalid").assertIsDisplayed()
        action(R.string.settings).performClick()
        compose.onNodeWithText("Office").assertIsDisplayed()
        compose.onNodeWithText("fixture@pbx.invalid").assertIsDisplayed()
        compose.onNodeWithText("Front desk", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Building A").assertIsDisplayed()
        text(R.string.edit_account).performClick()
        compose.onNode(hasText(label(R.string.display_name)) and hasSetTextAction())
            .performScrollTo().performTextReplacement("Desk 2")
        compose.onNode(hasText(label(R.string.line_name)) and hasSetTextAction())
            .performScrollTo().performTextReplacement("Studio")
        compose.onNode(hasText(label(R.string.line_description)) and hasSetTextAction())
            .performScrollTo().performTextReplacement("Team line")
        text(R.string.save).performClick()
        compose.runOnIdle {
            assertEquals("Desk 2", saved?.displayName)
            assertEquals("Studio", saved?.lineName)
            assertEquals("Team line", saved?.shortDescription)
            assertEquals(account.username, saved?.username)
        }
    }

    @Test fun revokedMicrophoneCanBeRestoredWhileStandbyIsRequested() {
        phone = phone.copy(standby = true, running = false)
        render()
        action(R.string.settings).performClick()
        text(R.string.standby_needs_mic).performScrollTo().assertIsDisplayed()
        text(R.string.microphone).performScrollTo().performClick()
        dialogAction(R.string.app_settings).assertIsDisplayed()
        dialogAction(R.string.cancel).performClick()
        text(R.string.standby_restore_mic).performScrollTo().performClick()
        text(R.string.standby_on).performScrollTo().assertIsDisplayed()
        text(R.string.standby_needs_mic).assertDoesNotExist()
        compose.runOnIdle { assertTrue(phone.standby && phone.running) }
    }

    @Test fun unreadableAccountBlocksEditingAndProtectsPhoneInputUntilRetry() {
        val restored = phone
        phone = phone.copy(loadFailed = true, account = null)
        session.receiveIntent(Intent(Intent.ACTION_DIAL, Uri.parse("tel:7000")), warnings::add)
        render()
        text(R.string.account_unreadable).assertIsDisplayed()
        text(R.string.add_account).assertDoesNotExist()
        text(R.string.call).assertDoesNotExist()
        text(R.string.retry).performClick()
        compose.runOnIdle {
            assertEquals(1, loadRetries)
            assertEquals(0, profileRemovals)
            phone = restored
        }
        text(R.string.call).assertIsEnabled().performClick()
        text(R.string.review_call).assertIsDisplayed()
        dialogAction(R.string.cancel).performClick()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun clearingUnreadableAccountRequiresConfirmation() {
        phone = phone.copy(loadFailed = true, account = null)
        render()
        text(R.string.remove_account).performScrollTo().performClick()
        text(R.string.remove_unreadable_detail).assertIsDisplayed()
        dialogAction(R.string.cancel).performClick()
        compose.runOnIdle { assertTrue(profileRemovals == 0 && phone.loadFailed) }
        text(R.string.remove_account).performClick()
        dialogAction(R.string.remove).performClick()
        text(R.string.add_account).assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, profileRemovals) }
    }

    @Test fun passwordCannotBeCopiedAndSubscriptionIsIndependentOfMailbox() {
        render()
        action(R.string.settings).performClick()
        text(R.string.edit_account).performScrollTo().performClick()
        val password = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        password.performTextInput("fixture")
        password.performTextInputSelection(TextRange(0, 7))
        password.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
        password.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CutText))
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label(R.string.voicemail)))
        text(R.string.voicemail).performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label(R.string.mwi_target)))
        text(R.string.mwi_passive).assertIsNotEnabled()
        compose.onNode(hasText(label(R.string.mwi_target)) and hasSetTextAction()).performTextInput("box42")
        text(R.string.save).performClick()
        compose.runOnIdle {
            assertEquals("box42", saved?.mwiTarget)
            assertEquals("8000", saved?.voicemail)
            assertTrue(saved?.password == "fixture")
            assertTrue(session.credentials.sip.text.isEmpty())
        }
    }

    @Test fun secureEditorRequestsNoKeyboardLearning() {
        val flags = AtomicReference<Pair<Int, Int>>()
        val field = TextFieldState()
        compose.setContent {
            TeleSipTheme {
                // Read the configuration passed to Android without involving a real IME.
                InterceptPlatformTextInput(interceptor = { request, _ ->
                    val info = EditorInfo()
                    val connection = request.createInputConnection(info)
                    flags.set(info.inputType to info.imeOptions)
                    try {
                        awaitCancellation()
                    } finally {
                        connection.closeConnection()
                    }
                }) {
                    InterceptPlatformTextInput(privateKeyboard) {
                        Password(R.string.stun_password, field, error = false)
                    }
                }
            }
        }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).performClick()
        compose.waitUntil(timeoutMillis = 5000) { flags.get() != null }
        val (type, options) = flags.get()
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, type and InputType.TYPE_MASK_VARIATION)
        assertTrue(type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertTrue(options and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
    }

    @Test fun rejectedSubscriptionKeepsVoicemailDialingAvailable() {
        phone = phone.copy(mwiError = 405, voicemail = VoicemailState())
        val reason = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.mwi_error, 405)
        render()
        compose.onNodeWithContentDescription("${label(R.string.voicemail)} $reason").performClick()
        compose.runOnIdle { assertEquals(listOf("8000"), requests) }
        action(R.string.settings).performClick()
        compose.onNodeWithText(reason).performScrollTo().assertIsDisplayed()
        text(R.string.mwi_manual).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { phone = phone.copy(mwiError = null, voicemail = VoicemailState(false, 0)) }
        text(R.string.mwi_none).assertIsDisplayed()
        text(R.string.mwi_manual).assertDoesNotExist()
    }

    @Test fun voicemailPostDialDialsWithoutApproval() {
        phone = phone.copy(account = checkNotNull(phone.account).copy(voicemail = "8000P12W34#"))
        render()
        compose.onNodeWithContentDescription(label(R.string.voicemail), substring = true).performClick()
        compose.runOnIdle { assertEquals(listOf("8000P12W34#"), requests) }
        text(R.string.review_call).assertDoesNotExist()
        text(R.string.post_dial_warning).assertDoesNotExist()
    }

    @Test fun voicemailSavesPostDialSequence() {
        render()
        action(R.string.settings).performClick()
        text(R.string.edit_account).performScrollTo().performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label(R.string.voicemail)))
        text(R.string.voicemail).performClick()
        compose.onNode(hasText(label(R.string.mailbox_number)) and hasSetTextAction())
            .performScrollTo().performTextReplacement("8000P12W34#")
        text(R.string.save).performClick()
        compose.runOnIdle { assertEquals("8000P12W34#", saved?.voicemail) }
    }

    @Test fun tlsServerNotificationsHideTheSubscriptionUser() {
        val account = checkNotNull(phone.account).copy(transport = "tls", mwiTarget = "box42")
        phone = phone.copy(account = account)
        session.edit(account, mailbox = true)
        render()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(label(R.string.mwi_passive)))
        text(R.string.mwi_passive).assertIsEnabled().performClick()
        text(R.string.mwi_target).assertDoesNotExist()
        text(R.string.save).performClick()
        compose.runOnIdle {
            assertTrue(saved?.mwiPassive == true)
            assertEquals("", saved?.mwiTarget)
            assertEquals("8000", saved?.voicemail)
        }
    }

    @Test fun unverifiedTlsRequiresConfirmationAndDisablesOnlyPassiveVoicemail() {
        val account = checkNotNull(phone.account).copy(transport = "tls", mwiPassive = true)
        phone = phone.copy(account = account)
        session.edit(account)
        render()
        val toggle = text(R.string.ignore_tls_errors)
        toggle.performScrollTo().assertIsOff().performClick()
        text(R.string.ignore_tls_title).assertIsDisplayed()
        text(R.string.ignore_tls_risk).assertExists()
        text(R.string.ignore_tls_subscription).assertExists()
        dialogAction(R.string.cancel).performClick()
        toggle.assertIsOff()
        compose.runOnIdle { assertTrue(session.draft.mwiPassive && !session.draft.ignoreTlsErrors) }
        toggle.performClick()
        dialogAction(R.string.ignore_tls_confirm).performClick()
        toggle.assertIsOn()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(label(R.string.voicemail)))
        text(R.string.voicemail).performClick()
        list.performScrollToNode(hasText(label(R.string.mwi_passive)))
        text(R.string.mwi_passive).assertIsOff().assertIsNotEnabled()
        list.performScrollToNode(hasText(label(R.string.mwi_target)))
        compose.onNode(hasText(label(R.string.mwi_target)) and hasSetTextAction()).performTextInput("box42")
        text(R.string.save).performClick()
        compose.runOnIdle {
            val result = checkNotNull(saved)
            assertTrue(result.ignoreTlsErrors && result.mwi && !result.mwiPassive)
            assertEquals("box42", result.mwiTarget)
        }
    }

    @Test fun savedTlsExceptionIsVisibleAndCanBeRemovedImmediately() {
        phone = phone.copy(account = checkNotNull(phone.account).copy(transport = "tls", ignoreTlsErrors = true))
        render()
        text(R.string.tls_verification_off).assertIsDisplayed()
        action(R.string.settings).performClick()
        text(R.string.tls_verification_off).performScrollTo().assertIsDisplayed()
        text(R.string.edit_account).performScrollTo().performClick()
        text(R.string.ignore_tls_errors).performScrollTo().assertIsOn().performClick()
        text(R.string.ignore_tls_title).assertDoesNotExist()
        text(R.string.verify_tls).assertExists()
        text(R.string.save).performClick()
        compose.runOnIdle { assertTrue(saved?.ignoreTlsErrors == false) }
    }

    @Test fun editingAnySipEndpointFieldRevokesTheTlsException() {
        val account = checkNotNull(phone.account).copy(transport = "tls", ignoreTlsErrors = true)
        phone = phone.copy(account = account)
        session.edit(account)
        render()
        fun verifyEdit(field: Int, value: String) {
            compose.runOnIdle { assertTrue(session.draft.ignoreTlsErrors) }
            compose.onNode(hasText(label(field)) and hasSetTextAction()).performScrollTo().performTextReplacement(value)
            compose.runOnIdle {
                assertTrue(!session.draft.ignoreTlsErrors)
                session.draft = account
            }
        }
        verifyEdit(R.string.server, "other.invalid")
        verifyEdit(R.string.port, "5091")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(label(R.string.routing)))
        text(R.string.routing).performClick()
        verifyEdit(R.string.proxy, "sips:proxy.invalid")
        verifyEdit(R.string.route, "sips:edge.invalid;lr")
        list.performScrollToIndex(0)
        text(R.string.transport).performScrollTo().performClick()
        compose.onNodeWithText("TCP").performClick()
        text(R.string.ignore_tls_errors).assertDoesNotExist()
        compose.runOnIdle { assertTrue(!session.draft.ignoreTlsErrors) }
        text(R.string.transport).performScrollTo().performClick()
        compose.onNodeWithText("TLS").performClick()
        text(R.string.ignore_tls_errors).performScrollTo().assertIsOff()
    }
}
