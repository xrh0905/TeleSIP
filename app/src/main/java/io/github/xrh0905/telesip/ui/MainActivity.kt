package io.github.xrh0905.telesip.ui

import android.app.ActivityManager
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.CallLog
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsPickerSessionContract
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import io.github.xrh0905.telesip.LineStatus
import io.github.xrh0905.telesip.PhoneState
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.TeleSipApp
import io.github.xrh0905.telesip.core.Account
import io.github.xrh0905.telesip.core.historyNumber
import io.github.xrh0905.telesip.core.parseDial
import io.github.xrh0905.telesip.platform.readRecents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Page { HOME, RECENTS, SETTINGS, ACCOUNT }

// Survives rotations. Passwords, imported numbers, call confirmations and suffixes are never saved.
internal class UiSession : ViewModel() {
    var page by mutableStateOf(Page.HOME)
    var draft by mutableStateOf(Account())
    var credentials = Credentials(draft)
        private set
    var editingMailbox by mutableStateOf(false)
    var discardDraft by mutableStateOf(false)
    var removeAccount by mutableStateOf(false)
    private var previousPage = Page.HOME
    val dial = DialInput()
    var pickNumbers by mutableStateOf(emptyList<String>())
    var pickReview by mutableStateOf(false)
    var review by mutableStateOf<Request.Dial?>(null)
    var denied by mutableStateOf<Access?>(null)
    var granted by mutableStateOf(emptySet<Access>())
    var blockedChannels by mutableStateOf(emptySet<String>())
    var batteryLimited by mutableStateOf(false)
    var requesting: Request? = null
    var askedForAlerts = false

    fun edit(account: Account?, mailbox: Boolean = false) {
        previousPage = page
        editingMailbox = mailbox
        val initial = account ?: Account()
        credentials = Credentials(initial)
        draft = initial.copy(password = "", stunPassword = "")
        page = Page.ACCOUNT
    }

    fun closeEditor(saved: Boolean = false) {
        credentials.clear()
        draft = Account()
        discardDraft = false
        page = if (saved) Page.SETTINGS else previousPage
    }

    fun back(account: Account?) {
        when (page) {
            Page.ACCOUNT -> if (credentials.fill(draft) != (account ?: Account())) discardDraft = true else closeEditor()
            Page.RECENTS, Page.SETTINGS -> page = Page.HOME
            Page.HOME -> Unit
        }
    }

    fun previewRecent(number: String) {
        dial.load(historyNumber(number) ?: return)
        page = Page.HOME
    }

    fun receiveIntent(intent: Intent, warn: (Int) -> Unit) {
        if (intent.action != Intent.ACTION_DIAL && intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        // Preserve SIP parameter escaping, including an encoded '#' in a SIP user.
        val address = when (uri.scheme?.lowercase()) {
            "tel" -> Uri.decode(uri.toString().substringAfter(':'))
            "sip", "sips" -> uri.toString().let { if ('@' in it) it else Uri.decode(it) }
            else -> return
        }
        importNumbers(listOf(address), warn, review = true)
    }

    fun readContact(resolver: ContentResolver, uri: Uri, warn: (Int) -> Unit) {
        // A rotation during the provider query must not consume the picker result.
        viewModelScope.launch {
            val numbers = withContext(Dispatchers.IO) {
                // Use the original field. Normalized numbers can destroy pauses and waits.
                try {
                    resolver.query(uri, arrayOf(Phone.NUMBER), null, null, null)?.use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) {
                                val number = cursor.getString(0) ?: continue
                                if (number.isNotBlank() && number.length <= 1024) add(number)
                            }
                        }.distinct()
                    }.orEmpty()
                } catch (_: RuntimeException) {
                    emptyList()
                }
            }
            importNumbers(numbers, warn, review = false)
        }
    }

    fun importNumbers(numbers: List<String>, warn: (Int) -> Unit, review: Boolean) {
        val valid = numbers.filter { runCatching { parseDial(it) }.isSuccess }
        when {
            valid.isEmpty() -> warn(if (numbers.isEmpty()) R.string.no_number else R.string.invalid_number)
            valid.size == 1 && dial.text.isEmpty() && page == Page.HOME -> dial.load(valid.first(), review)
            else -> {
                pickNumbers = valid
                pickReview = review
            }
        }
    }

    fun prepareCall(
        state: PhoneState,
        warn: (Int) -> Unit,
        ready: (Request.Dial) -> Unit,
        mailbox: Boolean = false,
        video: Boolean = false,
    ) {
        if (!state.loaded || state.loadFailed) return
        val number = if (mailbox) state.account?.voicemail.orEmpty() else dial.text
        val target = runCatching { parseDial(number) }.getOrNull()
        val wantsVideo = video && !mailbox && state.account?.video == true
        val request = Request.Dial(number, fromKeypad = !mailbox, video = wantsVideo)
        when {
            state.account == null -> edit(null)
            state.line == LineStatus.DISABLED || state.line == LineStatus.UNAVAILABLE -> {
                page = Page.SETTINGS
                warn(R.string.check_line)
            }
            target == null -> warn(R.string.invalid_number)
            !mailbox && dial.imported -> review = request
            else -> ready(request)
        }
    }
}

class MainActivity : ComponentActivity() {
    private val ui by viewModels<UiSession>()
    private val controller get() = (application as TeleSipApp).controller

    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshAccess()
        ui.requesting?.let { request ->
            ui.requesting = null
            val denied = request.missing(controller.state.value, ui.granted).firstOrNull()
            if (denied != null) ui.denied = denied else perform(request)
        }
        controller.refresh()
    }

    private val pick = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data
        if (uri?.scheme != "content") {
            message(R.string.no_number)
            return@registerForActivityResult
        }
        val app = application
        ui.readContact(app.contentResolver, uri) {
            Toast.makeText(app, it, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) acceptIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.messages.collect { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
            }
        }
        setContent {
            TeleSipTheme {
                val state by controller.state.collectAsStateWithLifecycle()
                InterceptPlatformTextInput(privateKeyboard) { PhoneScreen(state) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        acceptIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        controller.monitorSim(true)
    }

    override fun onStop() {
        controller.monitorSim(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshAccess()
        controller.refresh()
        controller.ensureStandby()
    }

    private fun refreshAccess() {
        ui.granted = Access.granted(this)
        ui.blockedChannels = Access.blockedChannels(this)
        val power = getSystemService(PowerManager::class.java)
        val activity = getSystemService(ActivityManager::class.java)
        ui.batteryLimited = power?.isIgnoringBatteryOptimizations(packageName) != true ||
            activity?.isBackgroundRestricted == true
    }

    private fun acceptIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_DIAL && intent.action != Intent.ACTION_VIEW) return
        setIntent(Intent(this, MainActivity::class.java))
        ui.receiveIntent(intent, ::message)
    }

    private fun openContacts() {
        if (Build.VERSION.SDK_INT >= 37) {
            val intent = Intent(ContactsPickerSessionContract.ACTION_PICK_CONTACTS)
                .putStringArrayListExtra(
                    ContactsPickerSessionContract.EXTRA_PICK_CONTACTS_REQUESTED_DATA_FIELDS,
                    arrayListOf(Phone.CONTENT_ITEM_TYPE),
                )
            if (runCatching { pick.launch(intent) }.isSuccess) return
        }
        runCatching { pick.launch(Intent(Intent.ACTION_PICK).setType(Phone.CONTENT_TYPE)) }
            .onFailure { message(R.string.no_contacts) }
    }

    private fun request(request: Request) {
        if (ui.requesting != null) return
        val missing = request.missing(controller.state.value, ui.granted).toMutableSet()
        // Notification permission improves visibility but is not required for foreground services.
        if (request == Request.EnableStandby && !ui.askedForAlerts && Access.ALERT !in ui.granted) {
            missing.add(Access.ALERT)
        }
        if (missing.isEmpty()) {
            perform(request)
            return
        }
        if (Access.ALERT in missing) ui.askedForAlerts = true
        ui.requesting = request
        ask.launch(missing.mapNotNull { it.permission }.toTypedArray())
    }

    private fun perform(request: Request) {
        when (request) {
            is Request.Permission -> Unit
            Request.EnableStandby -> controller.setStandby(true)
            is Request.Dial -> {
                if (request.fromKeypad && request.number != ui.dial.text) return
                if (controller.dial(request.number, request.video) && request.fromKeypad) ui.dial.clear()
            }
        }
    }

    private fun message(@StringRes res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()

    private fun openPermissions() {
        val app = Uri.fromParts("package", packageName, null)
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)) }
            .onFailure { message(R.string.no_app_settings) }
    }

    private fun openChannelSettings(channel: String) {
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        runCatching { startActivity(intent) }.onFailure { openPermissions() }
    }

    private fun openBatterySettings() {
        val packageUri = Uri.fromParts("package", packageName, null)
        val exempt = getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        val direct = if (exempt) {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        } else {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        }
        if (runCatching { startActivity(direct); true }.getOrDefault(false)) return
        if (runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); true }.getOrDefault(false)) return
        openPermissions()
    }

    private fun openSystemRecents() {
        val intent = Intent(Intent.ACTION_VIEW).setType(CallLog.Calls.CONTENT_TYPE)
        runCatching { startActivity(intent) }.onFailure { message(R.string.no_system_history) }
    }

    private fun removeAccount() {
        controller.delete()
        ui.dial.clear()
        ui.pickNumbers = emptyList()
        ui.pickReview = false
        ui.review = null
        ui.page = Page.HOME
    }

    @Composable
    private fun PhoneScreen(state: PhoneState) {
        BackHandler(state.loaded && !state.loadFailed && ui.page != Page.HOME) { ui.back(state.account) }
        // Invalid and partially edited post-dial strings may contain PINs too.
        val sensitive = ui.page == Page.ACCOUNT || ui.page == Page.RECENTS ||
            ui.dial.text.isNotEmpty() || ui.pickNumbers.isNotEmpty()
        DisposableEffect(sensitive) {
            if (sensitive) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { if (sensitive) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                contentAlignment = Alignment.TopCenter,
            ) {
                AccountGate(state, onRetry = controller::retryLoad, onRemove = ::removeAccount) {
                    when (ui.page) {
                        Page.HOME -> Dialer(
                            state = state,
                            input = ui.dial,
                            onDoNotDisturb = { controller.setDoNotDisturb(it) },
                            onRecents = { ui.page = Page.RECENTS },
                            onSettings = { ui.page = Page.SETTINGS },
                            onAddAccount = { ui.edit(null) },
                            onContacts = ::openContacts,
                            onDial = { ui.prepareCall(controller.state.value, ::message, ::request) },
                            onVideoCall = {
                                ui.prepareCall(controller.state.value, ::message, ::request, video = true)
                            },
                            onMailbox = {
                                val account = state.account
                                when {
                                    account == null -> ui.edit(null)
                                    account.voicemail.isNotBlank() ->
                                        ui.prepareCall(controller.state.value, ::message, ::request, mailbox = true)
                                    state.calls > 0 -> message(R.string.edit_after_call)
                                    else -> ui.edit(account, mailbox = true)
                                }
                            },
                        )
                        Page.RECENTS -> RecentsPage(
                            allowed = Access.HISTORY in ui.granted,
                            onBack = { ui.back(state.account) },
                            onPermission = { request(Request.Permission(Access.HISTORY)) },
                            onAppSettings = ::openPermissions,
                            onSystemHistory = ::openSystemRecents,
                            onPreview = ui::previewRecent,
                            load = { limit -> readRecents(application, limit) },
                        )
                        Page.SETTINGS -> SettingsPage(
                            state = state,
                            access = ui.granted,
                            blockedChannels = ui.blockedChannels,
                            batteryLimited = ui.batteryLimited,
                            onDoNotDisturb = { controller.setDoNotDisturb(it) },
                            onBatterySettings = ::openBatterySettings,
                            onChannelSettings = ::openChannelSettings,
                            onBack = { ui.back(state.account) },
                            onAccount = { ui.edit(state.account) },
                            onRemove = { ui.removeAccount = true },
                            onStandby = { if (it) request(Request.EnableStandby) else controller.setStandby(false) },
                            onRetry = { controller.retry() },
                            onPhoneAccounts = { controller.openPhoneAccounts(this@MainActivity) },
                            onPermission = { request(Request.Permission(it)) },
                            onAppSettings = ::openPermissions,
                        )
                        Page.ACCOUNT -> AccountEditor(
                            account = ui.draft,
                            credentials = ui.credentials,
                            creating = state.account == null,
                            openMailbox = ui.editingMailbox,
                            onChange = { ui.draft = it },
                            onBack = { ui.back(state.account) },
                            onSave = { if (controller.save(it)) ui.closeEditor(saved = true) },
                        )
                    }
                }
            }
        }
        Prompts(
            state, ui,
            onPermissionSettings = ::openPermissions,
            onConfirmCall = { request(it) },
            onRemove = ::removeAccount,
        )
    }
}
