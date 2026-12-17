package io.github.xrh0905.telesip

import android.content.Intent
import android.app.Notification
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.telecom.Connection
import android.telecom.PhoneAccount
import android.telecom.TelecomManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xrh0905.telesip.core.Account
import io.github.xrh0905.telesip.core.RegistrationState
import io.github.xrh0905.telesip.core.VoiceQuality
import io.github.xrh0905.telesip.engine.SipCommand
import io.github.xrh0905.telesip.platform.AccountStore
import io.github.xrh0905.telesip.platform.CallSource
import io.github.xrh0905.telesip.platform.SimActivity
import io.github.xrh0905.telesip.platform.SimMonitor
import io.github.xrh0905.telesip.platform.readRecents
import io.github.xrh0905.telesip.telecom.CallExtras
import io.github.xrh0905.telesip.telecom.PhoneLine
import io.github.xrh0905.telesip.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Live tests require explicit opt-in, an emulator, and an ephemeral private file. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as TeleSipApp
    private val controller get() = app.controller
    private val state get() = controller.state.value
    private val events = CopyOnWriteArrayList<Pair<String, String>>()
    private val statistics = CopyOnWriteArrayList<List<Long>>()
    private val audioDiag = CopyOnWriteArrayList<String>()
    private val byeResults = CopyOnWriteArrayList<Int>()
    private val closed = CopyOnWriteArrayList<Int>()
    private val failures = CopyOnWriteArrayList<Int>()
    private val expiry = CopyOnWriteArrayList<Int>()
    private val registrationTimes = CopyOnWriteArrayList<Long>()
    private val recoveredOffers = CopyOnWriteArrayList<String>()

    private fun main(action: () -> Unit) { inst.runOnMainSync(action) }

    private fun await(label: String, seconds: Int = 15, done: () -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + seconds * 1000L
        while (!done()) {
            if (SystemClock.elapsedRealtime() >= limit) fail("$label timed out. Line=" + state.line +
                ", registration=" + state.registration + ", calls=" + state.calls + ", error=" + state.error)
            SystemClock.sleep(150)
        }
    }

    private fun launch() {
        inst.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("profile") { state.loaded }
        main {
            controller.diagnostics = { name, id, code, counters ->
                events += name to id
                if (name == "byeResult") byeResults += code
                if (name == "closed") closed += code
                if (name == "recovery" && code in 200..299) recoveredOffers += id
                if (name == "registered") {
                    registrationTimes += SystemClock.elapsedRealtime()
                    expiry += code
                }
                if (name == "failed") failures += code
                if (name == "stats") statistics.add(counters.split(',').mapNotNull { it.toLongOrNull() })
                if (name == "audioDebug") audioDiag += counters
                Log.i("TeleSIP.Test", "event=$name code=$code counters=$counters")
            }
        }
    }

    @Test fun openDialer() {
        launch()
        assertNotNull(controller.state.value)
    }

    @Test fun reconcilePhoneAccounts() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("system") == "yes" &&
            Build.HARDWARE in listOf("ranchu", "goldfish"))
        if (Build.VERSION.SDK_INT < 35) return
        val stored = checkNotNull(runBlocking { AccountStore(app).read() })
        check(stored.account.server == "10.0.2.2" && stored.account.username == "lab")
        val tm = checkNotNull(app.getSystemService(TelecomManager::class.java))
        fun line(id: String) = PhoneLine(app, id, "Studio", "Reception", app.getColor(R.color.launcher_background))
        val current = line(stored.id)
        assertTrue(checkNotNull(tm.getPhoneAccount(current.handle)).isEnabled)
        val obsolete = line(UUID.randomUUID().toString())
        val unrelated = line("test-" + UUID.randomUUID())
        val telOnly = line(UUID.randomUUID().toString())
        try {
            // The application opens its store lazily. Seed Telecom before creating the controller.
            obsolete.register()
            unrelated.register()
            tm.registerPhoneAccount(PhoneAccount.builder(telOnly.handle, current.label)
                .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_TEL))
                .build())
            assertNotNull(tm.getPhoneAccount(obsolete.handle))
            launch()
            assertEquals(current.handle, controller.line?.handle)
            assertEquals(LineStatus.ENABLED, state.line)
            val remaining = tm.registeredPhoneAccounts.map { it.accountHandle }
            assertFalse(obsolete.handle in remaining)
            assertTrue(unrelated.handle in remaining)
            assertTrue(telOnly.handle in remaining)
            verifyLine()
        } finally {
            obsolete.unregister()
            unrelated.unregister()
            telOnly.unregister()
        }
    }

    @Test fun phoneLineVideoCapabilityDefaultsOffAndMigrates() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("system") == "yes" &&
            Build.HARDWARE in listOf("ranchu", "goldfish"))
        if (Build.VERSION.SDK_INT < 35) return
        val tm = checkNotNull(app.getSystemService(TelecomManager::class.java))
        val color = app.getColor(R.color.launcher_background)
        val id = UUID.randomUUID().toString()
        fun line(video: Boolean?) = if (video == null) {
            PhoneLine(app, id, "Studio", "Reception", color)
        } else {
            PhoneLine(app, id, "Studio", "Reception", color, video)
        }
        val videoCaps = PhoneAccount.CAPABILITY_VIDEO_CALLING or
            PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING
        val off = line(null)
        try {
            off.register()
            val before = checkNotNull(tm.getPhoneAccount(off.handle))
            assertEquals(0, before.capabilities and videoCaps)
            val on = line(true)
            on.ensureRegistered()
            val enabled = checkNotNull(tm.getPhoneAccount(on.handle))
            assertEquals(videoCaps, enabled.capabilities and videoCaps)
            val offAgain = line(null)
            offAgain.ensureRegistered()
            val disabled = checkNotNull(tm.getPhoneAccount(offAgain.handle))
            assertEquals(0, disabled.capabilities and videoCaps)
        } finally {
            off.unregister()
        }
    }

    @Test fun restrictedHistory() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("system") == "yes" && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val page = runBlocking { readRecents(app, 50) }
        assertTrue(page.unavailable)
        assertTrue(page.calls.isEmpty())
    }

    @Test fun cellularHistory() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("system") == "yes" && Build.HARDWARE in listOf("ranchu", "goldfish"))
        launch()
        val history = runBlocking { readRecents(app, 60) }
        assertFalse("Call log provider unavailable", history.unavailable)
        assertTrue("TeleSIP call not present", history.calls.any { it.source == CallSource.TELESIP })
        val changes = CopyOnWriteArrayList<SimActivity>()
        lateinit var monitor: SimMonitor
        val marker = File(app.filesDir, "test-sim-ready")
        main { monitor = SimMonitor(app) { changes += it }.also { it.visible(true) } }
        try {
            await("virtual cellular subscription") { changes.lastOrNull() == SimActivity.IDLE }
            marker.writeText("idle")
            await("virtual incoming SIM", 50) { SimActivity.RINGING in changes }
            // Telephony starts ringing before Telecom finishes screening the incoming call.
            val telecom = checkNotNull(app.getSystemService(android.telecom.TelecomManager::class.java))
            await("SIM visible to Telecom") { telecom.isInCall }
            shell("input keyevent KEYCODE_CALL")
            await("virtual SIM answered", 25) { SimActivity.OFFHOOK in changes }
            marker.writeText("connected")
            await("virtual SIM idle", 30) { changes.lastOrNull() == SimActivity.IDLE }
            await("both system and app history sources") {
                val recent = runBlocking { readRecents(app, 50) }
                recent.calls.any { it.source == CallSource.SIM } && recent.calls.any { it.source == CallSource.TELESIP }
            }
            val page = runBlocking { readRecents(app, 1) }
            assertEquals(1, page.calls.size)
            assertTrue(page.more)
        } finally {
            marker.delete()
            main { monitor.visible(false) }
        }
    }

    @Test fun configureEmulator() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("provision") == "yes" && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val input = File(app.filesDir, "test-input")
        val json = try { JSONObject(input.readText()) } finally { input.delete() }
        val profile = Account.from(json.keys().asSequence().associateWith { json.getString(it) })
        assertNull(profile.validate())
        launch()
        val old = runBlocking { AccountStore(app).read() }
        val enabled = state.line == LineStatus.ENABLED
        main { assertTrue(controller.save(profile)) }
        await("encrypted profile") {
            state.account == profile && runBlocking { AccountStore(app).read()?.account == profile }
        }
        val record = checkNotNull(runBlocking { AccountStore(app).read() })
        if (old != null) assertEquals(old.id, record.id)
        if (enabled) assertEquals(LineStatus.ENABLED, state.line)
        // Shell script consumes only the random Android PhoneAccount identifier.
        File(app.filesDir, "test-handle").writeText(record.id)
        assertTrue(state.line in listOf(LineStatus.DISABLED, LineStatus.ENABLED))
    }

    private fun verifyLine() {
        val line = checkNotNull(controller.line)
        val profile = checkNotNull(state.account)
        val tm = checkNotNull(app.getSystemService(TelecomManager::class.java))
        val registered = checkNotNull(tm.getPhoneAccount(line.handle))
        assertTrue(registered.isEnabled)
        val expected = if (profile.lineName.isEmpty()) "TeleSIP" else "TeleSIP · " + profile.lineName
        assertEquals(expected, registered.label.toString())
        assertEquals(profile.shortDescription.ifBlank { profile.lineName.ifBlank { expected } },
            registered.shortDescription.toString())
        assertEquals(app.getColor(R.color.launcher_background), registered.highlightColor)
        assertNotNull(registered.icon?.loadDrawable(app))
    }

    private fun verifyIncoming(id: String, test: String) {
        main {
            val c = checkNotNull(controller.calls.connection(id))
            assertEquals(checkNotNull(controller.line).label, checkNotNull(c.extras).getString(CallExtras.LINE))
            assertNull("Line identity belongs to PhoneAccount, not a ringing hint", c.statusHints)
            if (test == "anonymous") {
                assertEquals(TelecomManager.PRESENTATION_RESTRICTED, c.addressPresentation)
                assertEquals(TelecomManager.PRESENTATION_RESTRICTED, c.callerDisplayNamePresentation)
                assertNull(c.address)
                assertNull(c.callerDisplayName)
            } else {
                assertEquals(TelecomManager.PRESENTATION_ALLOWED, c.addressPresentation)
                assertEquals(if (test == "named") "4101" else "4104", c.address?.schemeSpecificPart)
                if (test == "named") {
                    assertEquals(TelecomManager.PRESENTATION_ALLOWED, c.callerDisplayNamePresentation)
                    assertEquals("值班 \"Alice\"", c.callerDisplayName)
                }
            }
        }
    }

    private fun verifyCodec(id: String, target: String) {
        val expected = when (target) {
            "9020", "9024" -> "PCMU"
            "9021", "9028" -> "PCMA"
            "9022", "9025", "9027", "9029", "9030" -> "Opus"
            "9023", "9026" -> "G.722"
            else -> error("Use a local codec fixture")
        }
        val android = when (expected) {
            "PCMU" -> Connection.AUDIO_CODEC_G711U
            "PCMA" -> Connection.AUDIO_CODEC_G711A
            "G.722" -> Connection.AUDIO_CODEC_G722
            else -> null
        }
        val hd = expected == "G.722" || expected == "Opus" && target != "9029"
        await("current encoder metrics") {
            var ready = false
            main {
                val extras = controller.calls.connection(id)?.extras
                ready = extras?.containsKey(Connection.EXTRA_AUDIO_CODEC_BITRATE_KBPS) == true &&
                    (expected != "Opus" || extras.containsKey(Connection.EXTRA_AUDIO_CODEC_BANDWIDTH_KHZ))
            }
            ready
        }
        main {
            val c = checkNotNull(controller.calls.connection(id))
            val extras = checkNotNull(c.extras)
            assertTrue(c.callerDisplayName.isNullOrEmpty())
            assertEquals("TeleSIP · Studio", extras.getString(CallExtras.LINE))
            assertEquals(expected, extras.getString(CallExtras.CODEC))
            assertNull("Line identity and codec stay out of StatusHints", c.statusHints)
            assertFalse(extras.containsKey(CallExtras.SRTP))
            assertEquals(hd, c.connectionProperties and Connection.PROPERTY_HIGH_DEF_AUDIO != 0)
            assertEquals(0, c.connectionCapabilities and (Connection.CAPABILITY_MERGE_CONFERENCE or
                Connection.CAPABILITY_MANAGE_CONFERENCE or Connection.CAPABILITY_ADD_PARTICIPANT))
            assertFalse(extras.containsKey(Connection.EXTRA_SIP_INVITE))
            val bandwidth = extras.getFloat(Connection.EXTRA_AUDIO_CODEC_BANDWIDTH_KHZ)
            val bitrate = extras.getFloat(Connection.EXTRA_AUDIO_CODEC_BITRATE_KBPS)
            if (android == null) {
                assertFalse(extras.containsKey(Connection.EXTRA_AUDIO_CODEC))
                assertTrue(bitrate > 0f && bitrate <= 510f)
                if (target == "9029") assertEquals(4f, bandwidth, 0f)
                else assertTrue(bandwidth in listOf(8f, 12f, 20f))
            } else {
                assertEquals(android, extras.getInt(Connection.EXTRA_AUDIO_CODEC))
                assertEquals(64f, bitrate, 0f)
                if (expected == "G.722") assertEquals(7f, bandwidth, 0f)
                else assertFalse(extras.containsKey(Connection.EXTRA_AUDIO_CODEC_BANDWIDTH_KHZ))
            }
            assertEquals(when (expected) {
                "G.722" -> 16000
                "Opus" -> 48000
                else -> 8000
            }, extras.getInt(CallExtras.SAMPLE_RATE_HZ))
            Log.i("TeleSIP.Test", "Verified codec=$expected HD=$hd bandwidth=$bandwidth kHz bitrate=$bitrate kbit/s")
        }
        if (target == "9029" || target == "9030") {
            val notices = checkNotNull(app.getSystemService(NotificationManager::class.java))
            await("current Opus details in call notification") {
                val text = notices.activeNotifications.firstOrNull { it.id == 702 }?.notification
                    ?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
                val lines = text.lines()
                lines.size == 3 && "Opus" in lines[0] && "48 kHz" in lines[0] &&
                    "HD" !in text && "kbit/s" !in lines[0] && "kbit/s" in lines[2]
            }
        }
    }

    private fun verifyHdHold(id: String) {
        val externalKey = "io.github.xrh0905.telesip.test.PRESERVE"
        main {
            val c = checkNotNull(controller.calls.connection(id))
            c.putExtras(android.os.Bundle().apply { putBoolean(externalKey, true) })
            c.onHold()
        }
        await("HD call on hold") { "held" to id in events }
        main {
            val c = checkNotNull(controller.calls.connection(id))
            assertEquals(Connection.STATE_HOLDING, c.state)
            assertEquals(0, c.connectionProperties and Connection.PROPERTY_HIGH_DEF_AUDIO)
            val extras = checkNotNull(c.extras)
            assertTrue(extras.getBoolean(externalKey))
            assertFalse(extras.containsKey(CallExtras.CODEC))
            assertFalse(extras.containsKey(Connection.EXTRA_AUDIO_CODEC_BANDWIDTH_KHZ))
            assertFalse(extras.containsKey(Connection.EXTRA_AUDIO_CODEC_BITRATE_KBPS))
            c.onUnhold()
        }
        await("HD call resumed") { "resumed" to id in events }
        verifyCodec(id, "9030")
        main { assertTrue(checkNotNull(controller.calls.connection(id)?.extras).getBoolean(externalKey)) }
    }

    private fun verifyStandbyActions() {
        val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
        fun action(label: Int): android.app.PendingIntent? {
            val standby = notifications.activeNotifications.firstOrNull { it.id == 701 }?.notification ?: return null
            assertEquals(STANDBY_CHANNEL, standby.channelId)
            return standby.actions?.singleOrNull { it.title == app.getString(label) }?.actionIntent
        }
        await("DND on action", 25) { action(R.string.runtime_dnd_on) != null }
        val enable = checkNotNull(action(R.string.runtime_dnd_on))
        enable.send()
        await("DND without unregistering") { state.doNotDisturb && action(R.string.runtime_dnd_off) != null }
        assertTrue(AccountStore(app).doNotDisturb)
        enable.send()
        SystemClock.sleep(300)
        assertTrue(state.doNotDisturb)
        checkNotNull(action(R.string.runtime_dnd_off)).send()
        await("DND off") { !state.doNotDisturb && action(R.string.runtime_dnd_on) != null }
        assertEquals(RegistrationState.REGISTERED, state.registration)
        assertEquals(1, expiry.size)
        main { controller.setStandby(false) }
        await("listener stopped") { !state.running && !state.standby }
        enable.send()
        SystemClock.sleep(1000)
        assertFalse(state.running || state.standby || state.doNotDisturb)
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }

    private fun onTransport(transport: Int): Boolean {
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(transport) == true
    }

    private fun enableWifi() {
        shell("svc wifi enable")
        if (!onTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            shell("cmd wifi connect-network AndroidWifi open")
            // Android can prefer mobile data indefinitely when the emulator cannot reach
            // its internet validation servers. Keep checking the app's real default route.
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (!onTransport(NetworkCapabilities.TRANSPORT_WIFI) && SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(100)
            if (!onTransport(NetworkCapabilities.TRANSPORT_WIFI)) shell("svc data disable")
        }
        await("AndroidWifi as default network", 35) { onTransport(NetworkCapabilities.TRANSPORT_WIFI) }
    }

    private fun counters(id: String): List<Long> {
        val before = statistics.size
        main { assertTrue(controller.send(SipCommand.Stats(id))) }
        await("packet snapshot", 4) { statistics.size > before }
        return statistics.last().also { assertEquals(6, it.size) }
    }

    private fun assertAudio(id: String) {
        // Both samples must be taken on the new path. Initial media cannot mask a stalled call.
        val start = counters(id)
        SystemClock.sleep(1200)
        val end = counters(id)
        val delta = listOf(0, 1, 5).map { end[it] - start[it] }
        assertTrue("Expected fresh TX, RX and decoded audio, got $delta", delta.all { it >= 12 })
        Log.i("TeleSIP.Test", "Audio verified tx/rx/nonSilent=$delta")
    }

    private fun changeNetwork(id: String, change: () -> Unit) {
        val count = recoveredOffers.count { it == id }
        val restored = events.count { it == ("reconnected" to id) }
        val start = SystemClock.elapsedRealtime()
        change()
        await("successful in-dialog re-INVITE", 28) { recoveredOffers.count { it == id } > count }
        await("audio recovery", 16) {
            events.count { it == ("reconnected" to id) } > restored &&
                !state.reconnecting && state.registration == RegistrationState.REGISTERED
        }
        Log.i("TeleSIP.Test", "Recovered in " + (SystemClock.elapsedRealtime() - start) + "ms")
        assertAudio(id)
        assertFalse("Unexpected call release", "closed" to id in events)
    }

    private fun switchToMobile() {
        shell("svc data enable")
        shell("svc wifi disable")
        await("default mobile network", 25) { onTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
    }

    private fun verifyHandover(id: String, scenario: String, target: String) {
        val heldPeer = scenario == "heldHandover"
        assertAudio(id)
        if (state.account?.encryption == "srtp-mand") {
            var confirmed = false
            await("authenticated SRTP metadata") {
                main { confirmed = controller.calls.connection(id)?.extras?.getBoolean(CallExtras.SRTP) == true }
                confirmed
            }
        }
        if (scenario == "rapidHandover") {
            switchToMobile()
            await("first unanswered re-INVITE") { "recovery" to id in events }
            SystemClock.sleep(800)
            assertTrue(state.reconnecting)
            assertFalse(id in recoveredOffers)
            changeNetwork(id, ::enableWifi)
            assertAudio(id)
        } else if (heldPeer) {
            main { checkNotNull(controller.calls.connection(id)).onHold() }
            await("first held") { "held" to id in events }
            main { assertTrue(controller.dial(target)) }
            await("second established") { events.count { it.first == "established" } == 2 }
            val second = events.last { it.first == "established" }.second
            await("second ready") { "mediaReady" to second in events }
            assertAudio(second)
            changeNetwork(second, ::switchToMobile)
            main {
                assertEquals(android.telecom.Connection.STATE_HOLDING, controller.calls.connection(id)?.state)
                checkNotNull(controller.calls.connection(second)).onDisconnect()
            }
            await("second released") { state.calls == 1 && "closed" to second in events }
            main { checkNotNull(controller.calls.connection(id)).onUnhold() }
            await("first reconnected", 30) { "resumed" to id in events && "reconnected" to id in events }
            assertAudio(id)
        } else {
            changeNetwork(id, ::switchToMobile)
            changeNetwork(id, ::enableWifi)
            changeNetwork(id) {
                shell("svc data disable")
                shell("svc wifi disable")
                await("temporary outage") { !state.network && state.reconnecting }
                SystemClock.sleep(4200)
                main {
                    val hint = controller.calls.connection(id)?.statusHints?.label
                    assertEquals(app.getString(R.string.media_reconnecting), hint)
                    val extras = checkNotNull(controller.calls.connection(id)?.extras)
                    assertTrue(extras.getBoolean(CallExtras.RECONNECTING))
                    assertFalse(extras.containsKey(CallExtras.CODEC))
                    assertFalse(extras.containsKey(CallExtras.SRTP))
                }
                assertEquals(1, state.calls)
                enableWifi()
            }
        }
        main { checkNotNull(controller.calls.connection(id)).onDisconnect() }
        val total = if (heldPeer) 2 else 1
        await("BYE confirmed on new network") { state.calls == 0 && byeResults.size == total }
        assertEquals(total, events.count { it.first == "established" })
        assertTrue(byeResults.all { it in 200..299 })
    }

    @Test fun live() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("live") == "yes" && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val input = File(app.filesDir, "test-call")
        val target = if (input.isFile) try { input.readText().trim() } finally { input.delete() } else ""
        launch()
        assertEquals(LineStatus.ENABLED, state.line)
        val test = args.getString("scenario", "register")
        val handover = test in setOf("handover", "heldHandover", "rapidHandover")
        val inbound = test in setOf("incoming", "decline", "locked", "recoveryIncoming", "quiet", "named", "anonymous", "deflect")
        try {
            if (test in setOf("codec", "quiet", "named", "anonymous", "actions")) verifyLine()
            if (test == "quiet" || test == "codec" && target == "9020") {
                main { controller.setDoNotDisturb(true) }
                assertTrue(state.doNotDisturb)
            }
            if (handover) {
                shell("svc data enable")
                enableWifi()
            }
            if (test == "demand") {
                assertFalse(state.running)
                main { assertTrue(controller.dial(target)) }
            } else main { controller.setStandby(true) }
            if (test == "reject") {
                await("expected registration rejection", 45) {
                    state.registration in setOf(RegistrationState.AUTH_FAILED, RegistrationState.FAILED, RegistrationState.RETRYING)
                }
                assertFalse(events.any { it.first == "registered" })
                return
            }
            if (test == "retryAfter") {
                await("temporary registration failure") {
                    failures.contains(503) && state.registration == RegistrationState.RETRYING
                }
                main { controller.retry() }
                SystemClock.sleep(3500)
                assertTrue(expiry.isEmpty())
            }
            await("registration", 45) { state.registration == RegistrationState.REGISTERED }
            if (test == "actions") {
                verifyStandbyActions()
                return
            }
            if (test == "retryAfter") return
            if (test == "restart") {
                repeat(3) {
                    main { controller.setStandby(false) }
                    await("release") { events.count { it.first == "stopped" } == it + 1 }
                    assertFalse(state.running)
                    main { controller.setStandby(true) }
                    await("restart") { state.registration == RegistrationState.REGISTERED }
                }
                return
            }
            if (test == "network" || test == "recoveryIncoming") {
                // This scenario uses a disposable emulator only. Restore both transports even on failure.
                try {
                    shell("svc wifi disable")
                    shell("svc data disable")
                    await("no network", 30) { state.registration == RegistrationState.NO_NETWORK && !state.network }
                } finally {
                    shell("svc data enable")
                    shell("svc wifi enable")
                }
                await("network recovery", 60) { state.network && state.registration == RegistrationState.REGISTERED }
                if (test == "network") return
            }
            if (test == "renew") {
                await("automatic renewal", 145) { events.count { it.first == "registered" } >= 2 }
                assertEquals(RegistrationState.REGISTERED, state.registration)
                return
            }
            if (test == "standby") {
                // The test process remains attached, with the activity in the background.
                // Record renewals without pinging the registrar or waking the screen.
                val lifetime = expiry.first()
                assertTrue(lifetime in 60..3600)
                shell("input keyevent KEYCODE_HOME")
                shell("input keyevent KEYCODE_SLEEP")
                try {
                    val start = SystemClock.elapsedRealtime()
                    while (SystemClock.elapsedRealtime() - start < (lifetime + 5L) * 1000L) {
                        SystemClock.sleep(5000)
                        assertTrue(state.running && state.standby)
                    }
                    assertTrue("Expected renewal before expiry", expiry.size >= 2)
                    assertTrue("Recovered after interruption: $failures", failures.isEmpty())
                    val interval = registrationTimes[1] - registrationTimes[0]
                    assertTrue("Unexpected refresh interval: $interval", interval in lifetime * 850L until lifetime * 1000L)
                    Log.i("TeleSIP.Test", "Continuous registration, refresh after " + interval + "ms")
                    assertEquals(RegistrationState.REGISTERED, state.registration)
                } finally {
                    shell("input keyevent KEYCODE_WAKEUP")
                    shell("wm dismiss-keyguard")
                }
                return
            }
            if (test == "mwi") {
                await("new voicemail") { state.voicemail.waiting == true && state.voicemail.count == 3 }
                await("cleared voicemail") { state.voicemail.waiting == false && state.voicemail.count == 0 }
                assertNull(state.mwiError)
                return
            }
            if (test == "mwiRefresh") {
                await("initial subscription") { state.voicemail.count == 3 }
                await("renewal after Digest challenge", 30) { state.voicemail.count == 5 }
                assertFalse(events.any { it.first == "mwiClosed" })
                assertEquals(1, expiry.size)
                return
            }
            if (test == "resubscribe") {
                await("subscription terminated", 20) { events.any { it.first == "mwiClosed" } }
                await("independent resubscription", 80) {
                    state.voicemail.count == 3 && state.mwiError == null
                }
                assertEquals("Resubscription must not require another REGISTER", 1, expiry.size)
                return
            }
            if (test == "register") {
                SystemClock.sleep(5000)
                Log.i("TeleSIP.Test", "MWI state known=" + (state.voicemail.waiting != null))
                return
            }
            if (test == "quiet") {
                await("first incoming request") { events.any { it.first == "incoming" } }
                await("automatic rejection") { closed.isNotEmpty() }
                assertEquals(0, state.calls)
                assertFalse(events.any { it.first == "telecomCreate" })
                assertTrue(state.running && state.standby && state.doNotDisturb)
                assertEquals(RegistrationState.REGISTERED, state.registration)
                main { controller.setDoNotDisturb(false) }
            }
            val alreadyClosed = closed.size
            if (inbound) {
                if (test == "locked") shell("input keyevent KEYCODE_SLEEP")
                await("arrival", 120) { events.any { it.first == "incoming" } && state.calls > 0 }
                SystemClock.sleep(2000)
                if (test == "named" || test == "quiet" || test == "anonymous") {
                    verifyIncoming(events.last { it.first == "incoming" }.second, test)
                }
                if (test == "decline") {
                    shell("input keyevent KEYCODE_ENDCALL")
                    await("declined") { state.calls == 0 }
                    assertFalse(events.any { it.first == "established" })
                    return
                }
                if (test == "deflect") {
                    val id = events.last { it.first == "incoming" }.second
                    main {
                        val c = checkNotNull(controller.calls.connection(id))
                        assertTrue(c.connectionCapabilities and Connection.CAPABILITY_SUPPORT_DEFLECT != 0)
                        c.onDeflect(Uri.parse("http://invalid"))
                        assertEquals(Connection.STATE_RINGING, c.state)
                        c.onDeflect(Uri.parse("tel:7001"))
                    }
                    await("deflected") { state.calls == 0 && closed.size > alreadyClosed }
                    assertFalse(events.any { it.first == "established" })
                    return
                }
                shell("input keyevent KEYCODE_CALL")
            } else if (test != "demand") {
                assertTrue(target.isNotBlank())
                main { assertTrue(controller.dial(target)) }
            }
            if (test == "early") {
                await("early media") { events.any { it.first == "progress" } }
                val early = events.first { it.first == "progress" }.second
                main { assertNull("Setup phases leave StatusHints to the dialer", controller.calls.connection(early)?.statusHints) }
                await("early media codec", 8) {
                    var codec: String? = null
                    main { codec = controller.calls.details(false).singleOrNull()?.quality?.codec }
                    codec == "PCMU"
                }
                main {
                    val extras = checkNotNull(controller.calls.connection(early)?.extras)
                    assertEquals("PCMU", extras.getString(CallExtras.CODEC))
                    assertEquals(Connection.AUDIO_CODEC_G711U, extras.getInt(Connection.EXTRA_AUDIO_CODEC))
                    assertEquals(8000, extras.getInt(CallExtras.SAMPLE_RATE_HZ))
                    assertFalse(extras.containsKey(CallExtras.RX_LOSS_BP))
                    assertFalse(extras.containsKey(CallExtras.TX_LOSS_BP))
                    assertFalse(extras.containsKey(CallExtras.RTT_MS))
                    assertFalse(extras.containsKey(CallExtras.RX_JITTER_MS))
                    assertFalse(extras.containsKey(CallExtras.TX_JITTER_MS))
                }
                val notices = checkNotNull(app.getSystemService(NotificationManager::class.java))
                await("early media notification", 10) {
                    val text = notices.activeNotifications.firstOrNull { it.id == 702 }?.notification
                        ?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
                    val lines = text.lines()
                    lines.size == 1 && lines[0].contains(app.getString(R.string.media_early)) &&
                        "PCMU" in text && "HD" !in text && "kbit/s" !in text
                }
                val earlyStart = counters(early)
                SystemClock.sleep(900)
                val earlyEnd = counters(early)
                assertTrue("Early media RTP in", earlyEnd[1] - earlyStart[1] >= 12)
                val diagBefore = audioDiag.size
                main { assertTrue(controller.send(SipCommand.Diag(early))) }
                await("early audio diagnostic") { audioDiag.size > diagBefore }
                val diag = audioDiag.last()
                Log.i("TeleSIP.Test", "earlyAudioDiag=$diag")
                assertTrue("Early media player missing: $diag", diag.contains("player: aaudio"))
            }
            if (test == "cancel" || test == "busy") {
                if (test == "cancel") {
                    await("ringing") { events.any { it.first == "ringing" } }
                    shell("input keyevent KEYCODE_ENDCALL")
                }
                await("call cleared") { closed.isNotEmpty() && state.calls == 0 }
                if (test == "busy") assertEquals(486, closed.last())
                assertFalse(events.any { it.first == "established" })
                return
            }
            await("established", 55) { events.any { it.first == "established" } || closed.size > alreadyClosed }
            assertTrue("Call ended before answer: $closed", events.any { it.first == "established" })
            val id = events.first { it.first == "established" }.second
            await("media", 15) { events.any { it.first == "mediaReady" && it.second == id } }
            if (test == "codec") {
                verifyCodec(id, target)
                if (target in setOf("9024", "9025", "9026")) {
                    var text: String
                    var attempts = 0
                    while (true) {
                        val before = audioDiag.size
                        main { assertTrue(controller.send(SipCommand.Diag(id))) }
                        await("audio diagnostic") { audioDiag.size > before }
                        text = audioDiag.last()
                        if (Regex("""aubuf: wish_sz=(\d+)""").findAll(text).count() == 2) break
                        check(++attempts < 10) { "Receive buffer did not start: $text" }
                        SystemClock.sleep(300)
                    }
                    val sizes = Regex("""aubuf: wish_sz=(\d+)""").findAll(text).map { it.groupValues[1].toInt() }.toList()
                    val (codec, rx) = when (target) {
                        "9024" -> "PCMU 8000Hz/1ch" to 960
                        "9026" -> "G722 16000Hz/1ch" to 1920
                        else -> "opus 48000Hz/1ch" to 5760
                    }
                    assertEquals("60 ms receive buffer at the negotiated rate", rx, sizes[1])
                    assertTrue("Unexpected negotiated encoder", text.contains("encode: $codec"))
                    val before = audioDiag.size
                    SystemClock.sleep(1000)
                    main { assertTrue(controller.send(SipCommand.Diag(id))) }
                    await("second audio diagnostic") { audioDiag.size > before }
                }
                if (target == "9030") verifyHdHold(id)
                if (target == "9020") {
                    main { controller.setDoNotDisturb(false); controller.setDoNotDisturb(true) }
                    assertTrue(state.doNotDisturb && state.calls == 1 && state.running)
                }
            }
            if (handover) {
                verifyHandover(id, test, target)
                return
            }
            if (test == "dropout" || test == "noMedia") {
                assertAudio(id)
                await("stalled RTP detected", 28) { "reconnecting" to id in events }
                await("recovery offer") { id in recoveredOffers }
                if (test == "noMedia") {
                    await("bounded disconnect", 55) { state.calls == 0 && byeResults.isNotEmpty() }
                    assertFalse("reconnected" to id in events)
                    assertEquals(200, byeResults.last())
                    return
                }
                await("recovered RTP") { "reconnected" to id in events && !state.reconnecting }
                assertAudio(id)
                assertEquals(1, events.count { it.first == "established" })
            }
            if (test == "quality") {
                var metrics: VoiceQuality? = null
                await("matching RTCP and RTP metrics", 35) {
                    main { metrics = controller.calls.details(false).singleOrNull()?.quality }
                    metrics?.let { it.roundTripMs != null && it.sendLoss == 1250 && it.sendJitterMs == 5 } == true
                }
                val report = checkNotNull(metrics)
                assertEquals("PCMU", report.codec)
                assertEquals(8000, report.clockRateHz)
                main {
                    val extras = checkNotNull(controller.calls.connection(id)?.extras)
                    assertEquals(1250, extras.getInt(CallExtras.TX_LOSS_BP))
                    assertEquals(5, extras.getInt(CallExtras.TX_JITTER_MS))
                    assertTrue(extras.containsKey(CallExtras.RTT_MS))
                }
                assertTrue("Expected simulated packet loss", (report.receiveLoss ?: -1) in 250..1000)
                val notices = checkNotNull(app.getSystemService(NotificationManager::class.java))
                var active: Notification? = null
                val loss = java.text.NumberFormat.getPercentInstance().apply { maximumFractionDigits = 2 }.format(0.125)
                await("RTCP notification") {
                    active = notices.activeNotifications.firstOrNull { it.id == 702 }?.notification
                    active?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.contains(loss) == true
                }
                val notification = checkNotNull(active)
                val detail = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
                val lines = detail.lines()
                assertEquals(3, lines.size)
                assertTrue(lines[0].contains("PCMU"))
                assertFalse(lines[0].contains("kbit/s"))
                assertFalse(detail.contains("HD"))
                assertTrue(lines[2].contains(app.getString(R.string.media_bitrate, 64.0)))
                assertTrue(detail.contains(loss))
                assertFalse(detail.contains(target))
                assertNotNull(notification.publicVersion)
                assertNotEquals(CALL_CHANNEL, STANDBY_CHANNEL)
                assertEquals(CALL_CHANNEL, notification.channelId)
                assertEquals(CALL_CHANNEL, notification.publicVersion.channelId)
                await("independent standby channel") {
                    notices.activeNotifications.any { it.id == 701 && it.notification.channelId == STANDBY_CHANNEL }
                }
                assertNull(notification.publicVersion.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
                Log.i("TeleSIP.Test", "Matched RTCP feedback, received loss and private notification")
            }
            if (test == "rtpClock") {
                SystemClock.sleep(500)
                fun pulse(duration: Long) {
                    main { checkNotNull(controller.calls.connection(id)).onPlayDtmfTone('8') }
                    SystemClock.sleep(duration)
                    main { checkNotNull(controller.calls.connection(id)).onStopDtmfTone() }
                }
                pulse(120)
                SystemClock.sleep(650)
                pulse(2050)
            }
            if (test in setOf("holdRefused", "holdInvalid")) {
                main { checkNotNull(controller.calls.connection(id)).onHold() }
                await("hold failed") { "error" to id in events || "closed" to id in events }
                assertFalse("held" to id in events)
                if (test == "holdInvalid") {
                    await("invalid answer disconnect") { state.calls == 0 }
                    return
                }
                await("local rollback") { events.count { it == ("mediaReady" to id) } == 2 }
                assertEquals(1, state.calls)
            }
            if (test in setOf("two", "swap")) {
                main { checkNotNull(controller.calls.connection(id)).onHold() }
                await("hold") { "held" to id in events }
                main {
                    val c = checkNotNull(controller.calls.connection(id))
                    assertEquals(app.getString(R.string.media_held), c.statusHints?.label?.toString())
                    assertFalse(checkNotNull(c.extras).containsKey(CallExtras.CODEC))
                    assertNull("Short status uses no alternate line icon", c.statusHints?.icon)
                }
                main { assertTrue(controller.dial(target)) }
                await("second dialog") { events.count { it.first == "established" } == 2 }
                val second = events.last { it.first == "established" }.second
                assertNotEquals(id, second)
                await("second media") { "mediaReady" to second in events }
                assertEquals(2, state.calls)
                if (test == "swap") {
                    await("only second post-dial ready") {
                        ("postDialWait" to second) in events && ("postDialWait" to id) !in events
                    }
                }
                main {
                    val call = checkNotNull(controller.calls.connection(second))
                    call.onPlayDtmfTone('8')
                    call.onStopDtmfTone()
                }
                SystemClock.sleep(350)
                if (test == "swap") {
                    assertTrue(("postDialClear" to second) in events)
                    main { checkNotNull(controller.calls.connection(second)).onHold() }
                    await("hold second") { "held" to second in events }
                    main { checkNotNull(controller.calls.connection(id)).onUnhold() }
                    await("first resumed") { "resumed" to id in events }
                    await("first ready again") { events.count { it == ("mediaReady" to id) } >= 2 }
                    await("first post-dial ready") { ("postDialWait" to id) in events }
                    main { checkNotNull(controller.calls.connection(id)).onPostDialContinue(true) }
                    await("first post-dial confirmed") { ("postDialClear" to id) in events }
                    SystemClock.sleep(1000)
                    main {
                        checkNotNull(controller.calls.connection(second)).onDisconnect()
                        checkNotNull(controller.calls.connection(id)).onDisconnect()
                    }
                    await("both calls released") { state.calls == 0 && closed.size == 2 && byeResults.size == 2 }
                    assertTrue(byeResults.all { it in 200..299 })
                    assertEquals(
                        events.count { it.first == "postDialWait" },
                        events.count { it.first == "postDialClear" },
                    )
                    return
                }
                main { checkNotNull(controller.calls.connection(second)).onDisconnect() }
                await("only second ended") { "closed" to second in events && state.calls == 1 }
                assertFalse("closed" to id in events)
                main { checkNotNull(controller.calls.connection(id)).onUnhold() }
                await("resumed") { "resumed" to id in events }
            }
            if (test == "stopDuringCall") {
                main { controller.setStandby(false) }
                await("stop") { !state.running && !state.standby && state.calls == 1 }
            }
            if (test == "postdial" || test == "early") {
                if (test == "early") assertTrue("progress" to id in events)
                await("wait", 15) { ("postDialWait" to id) in events }
                main { checkNotNull(controller.calls.connection(id)).onPostDialContinue(true) }
                await("continue") { ("postDialClear" to id) in events }
            }
            if (test == "keypad") {
                main {
                    val c = checkNotNull(controller.calls.connection(id))
                    c.onMuteStateChanged(true)
                    for (key in "234#") {
                        c.onPlayDtmfTone(key)
                        c.onStopDtmfTone()
                    }
                    c.onMuteStateChanged(false)
                }
                SystemClock.sleep(1000)
                main { checkNotNull(controller.calls.connection(id)).onPlayDtmfTone('8') }
                SystemClock.sleep(900)
                main { checkNotNull(controller.calls.connection(id)).onStopDtmfTone() }
            }
            SystemClock.sleep(4000)
            val counts = counters(id)
            if (test == "audio") main {
                val info = controller.calls.details(false).single()
                val c = checkNotNull(controller.calls.connection(id))
                val hd = c.connectionProperties and Connection.PROPERTY_HIGH_DEF_AUDIO != 0
                Log.i("TeleSIP.Test", "Codec=" + info.quality?.codec + " SRTP=" + info.srtp +
                    " HD=" + hd + " bandwidth=" + info.quality?.bandwidthKhz + " bitrate=" + info.quality?.bitrateBps)
            }
            assertTrue("RTP in both directions", counts.size >= 2 && counts[0] > 0 && counts[1] > 0)
            if (test == "audio" || test == "echo") assertTrue("Non-silent decoded frames", counts.last() > 0)
            if (test == "echo") assertTrue("Encoded non-silent frames", counts[4] > 0)
            shell("input keyevent KEYCODE_ENDCALL")
            await("disconnect") { state.calls == 0 }
            if (test in setOf("bye", "demand", "echo", "dropout")) {
                await("BYE response") { byeResults.isNotEmpty() }
                assertTrue("BYE failed: $byeResults", byeResults.any { it in 200..299 })
            }
            if (test == "demand") {
                await("on-demand release") { events.any { it.first == "stopped" } }
                assertFalse(state.standby || state.running)
            }
        } finally {
            if (handover) {
                shell("svc data enable")
                shell("svc wifi enable")
            }
            if (test == "locked") shell("input keyevent KEYCODE_WAKEUP")
            if (state.calls > 0) shell("input keyevent KEYCODE_ENDCALL")
            main {
                if (test == "codec" || test == "quiet" || test == "actions") controller.setDoNotDisturb(false)
                controller.setStandby(false)
            }
            await("shutdown") { !state.running && state.calls == 0 }
            if (events.any { it.first == "ready" }) await("native release") {
                events.count { it.first == "stopped" } >= events.count { it.first == "ready" }
            }
        }
    }
}
