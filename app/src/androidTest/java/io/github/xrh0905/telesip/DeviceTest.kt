package io.github.xrh0905.telesip

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xrh0905.telesip.core.Account
import io.github.xrh0905.telesip.core.RegistrationState
import io.github.xrh0905.telesip.engine.SipCommand
import io.github.xrh0905.telesip.platform.AccountStore
import io.github.xrh0905.telesip.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
    private val byeResults = CopyOnWriteArrayList<Int>()
    private val closed = CopyOnWriteArrayList<Int>()
    private val failures = CopyOnWriteArrayList<Int>()
    private val expiry = CopyOnWriteArrayList<Int>()
    private val registrationTimes = CopyOnWriteArrayList<Long>()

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
                if (name == "registered") {
                    registrationTimes += SystemClock.elapsedRealtime()
                    expiry += code
                }
                if (name == "failed") failures += code
                if (name == "stats") statistics.add(counters.split(',').mapNotNull { it.toLongOrNull() })
                Log.i("TeleSIP.Test", "event=$name code=$code counters=$counters")
            }
        }
    }

    @Test fun openDialer() {
        launch()
        assertNotNull(controller.state.value)
    }

    @Test fun configureEmulator() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("provision") == "yes" && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val input = File(app.filesDir, "test-input")
        val json = try { JSONObject(input.readText()) } finally { input.delete() }
        val profile = Account.from(json.keys().asSequence().associateWith { json.getString(it) })
        assertNull(profile.validate())
        launch()
        val old = runBlocking { AccountStore(app).read() }
        main { assertTrue(controller.save(profile)) }
        await("encrypted profile") {
            state.account == profile && runBlocking { AccountStore(app).read()?.account == profile }
        }
        val record = checkNotNull(runBlocking { AccountStore(app).read() })
        if (old != null) assertEquals(old.id, record.id)
        // Shell script consumes only the random Android PhoneAccount identifier.
        File(app.filesDir, "test-handle").writeText(record.id)
        assertTrue(state.line in listOf(LineStatus.DISABLED, LineStatus.ENABLED))
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }

    @Test fun live() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("live") == "yes" && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val input = File(app.filesDir, "test-call")
        val target = if (input.isFile) try { input.readText().trim() } finally { input.delete() } else ""
        launch()
        assertEquals(LineStatus.ENABLED, state.line)
        val test = args.getString("scenario", "register")
        try {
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
            if (test in setOf("incoming", "decline", "locked", "recoveryIncoming")) {
                if (test == "locked") shell("input keyevent KEYCODE_SLEEP")
                await("arrival", 120) { events.any { it.first == "incoming" } && state.calls > 0 }
                SystemClock.sleep(2000)
                if (test == "decline") {
                    shell("input keyevent KEYCODE_ENDCALL")
                    await("declined") { state.calls == 0 }
                    assertFalse(events.any { it.first == "established" })
                    return
                }
                shell("input keyevent KEYCODE_CALL")
            } else if (test != "demand") {
                assertTrue(target.isNotBlank())
                main { assertTrue(controller.dial(target)) }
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
            await("established", 55) { events.any { it.first == "established" } || closed.isNotEmpty() }
            assertTrue("Call ended before answer: $closed", events.any { it.first == "established" })
            val id = events.first { it.first == "established" }.second
            await("media", 15) { events.any { it.first == "mediaReady" && it.second == id } }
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
                main { assertTrue(controller.dial(target)) }
                await("second dialog") { events.count { it.first == "established" } == 2 }
                val second = events.last { it.first == "established" }.second
                assertNotEquals(id, second)
                await("second media") { "mediaReady" to second in events }
                assertEquals(2, state.calls)
                if (test == "swap") {
                    await("only second post-dial ready") { state.waiting.keys == setOf(second) }
                }
                main {
                    val call = checkNotNull(controller.calls.connection(second))
                    call.onPlayDtmfTone('8')
                    call.onStopDtmfTone()
                }
                SystemClock.sleep(350)
                if (test == "swap") {
                    assertTrue(state.waiting.isEmpty())
                    main { checkNotNull(controller.calls.connection(second)).onHold() }
                    await("hold second") { "held" to second in events }
                    main { checkNotNull(controller.calls.connection(id)).onUnhold() }
                    await("first resumed") { "resumed" to id in events }
                    await("first ready again") { events.count { it == ("mediaReady" to id) } >= 2 }
                    await("first post-dial ready") { state.waiting.keys == setOf(id) }
                    main { checkNotNull(controller.calls.connection(id)).onPostDialContinue(true) }
                    await("first post-dial confirmed") { state.waiting.isEmpty() }
                    SystemClock.sleep(1000)
                    main {
                        checkNotNull(controller.calls.connection(second)).onDisconnect()
                        checkNotNull(controller.calls.connection(id)).onDisconnect()
                    }
                    await("both calls released") { state.calls == 0 && closed.size == 2 && byeResults.size == 2 }
                    assertTrue(byeResults.all { it in 200..299 })
                    assertTrue(state.waiting.isEmpty())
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
                await("wait", 15) { id in state.waiting }
                main { controller.postDial(id, true) }
                await("continue") { state.waiting.isEmpty() }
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
            main { assertTrue(controller.send(SipCommand.Stats(id))) }
            await("media counters") { statistics.isNotEmpty() }
            val counts = statistics.first()
            assertTrue("RTP in both directions", counts.size >= 2 && counts[0] > 0 && counts[1] > 0)
            if (test == "audio" || test == "echo") assertTrue("Non-silent decoded frames", counts.last() > 0)
            if (test == "echo") assertTrue("Encoded non-silent frames", counts[4] > 0)
            shell("input keyevent KEYCODE_ENDCALL")
            await("disconnect") { state.calls == 0 }
            if (test in setOf("bye", "demand", "echo")) {
                await("BYE response") { byeResults.isNotEmpty() }
                assertTrue("BYE failed: $byeResults", byeResults.any { it in 200..299 })
            }
            if (test == "demand") {
                await("on-demand release") { events.any { it.first == "stopped" } }
                assertFalse(state.standby || state.running)
            }
        } finally {
            if (test == "locked") shell("input keyevent KEYCODE_WAKEUP")
            if (state.calls > 0) shell("input keyevent KEYCODE_ENDCALL")
            main { controller.setStandby(false) }
            await("shutdown") { !state.running && state.calls == 0 }
            if (events.any { it.first == "ready" }) await("native release") {
                events.count { it.first == "stopped" } >= events.count { it.first == "ready" }
            }
        }
    }
}
