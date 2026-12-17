package io.github.xrh0905.telesip.core

import org.junit.Assert.*
import org.junit.Test
import java.util.PriorityQueue
import kotlin.random.Random

private class Timeline : Scheduler {
    private class Task(val at: Long, val action: () -> Unit)
    private var time = 0L
    private val tasks = PriorityQueue<Task>(compareBy { it.at })
    override fun now() = time
    override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
        val task = Task(time + delayMs, action)
        tasks.add(task)
        return { tasks.remove(task) }
    }
    fun advance(ms: Long) {
        val until = time + ms
        while (tasks.isNotEmpty() && tasks.peek().at <= until) {
            val task = tasks.remove()
            time = task.at
            task.action()
        }
        time = until
    }
}

private class Sink(val timer: Timeline) : DialOutput {
    val sent = mutableListOf<Pair<Long, Char?>>()
    var wait: String? = null
    override fun digit(key: Char?) { sent.add(timer.now() to key) }
    override fun waiting(remaining: String?) { wait = remaining }
    override fun next(key: Char) {}
    fun digits() = sent.mapNotNull { it.second }.joinToString("")
}

class CoreTest {
    private val time = Timeline()
    private val sink = Sink(time)
    private val account = Account(server = "pbx.invalid", username = "201")
    private fun call(sequence: String, output: Sink = sink, id: String = "1") =
        CallSession(id, false, PostDial(sequence, time, output)).apply { attach(); focus(true) }

    @Test fun telephoneParsing() {
        val target = parseDial("TEL:+1 (200)-404,p23;4#")
        assertEquals("+1200404", target.main)
        assertEquals("PP23W4#", target.postDial)
        assertEquals("sip:+1200404@pbx.invalid", target.address(account))
        assertEquals("sip:*80%23@pbx.invalid", parseDial("*80#").address(account))
        assertFalse(target.toString().contains("23"))
        assertEquals("WPW", parseDial("9wP;").postDial)
    }

    @Test fun sipParametersAreNotPostDial() {
        for (u in listOf("sip:pw@pbx.invalid;transport=tcp", "sips:100@[::1]:5061;user=phone", "sip:1;ext=23@pbx.invalid")) {
            val target = parseDial(u)
            assertTrue(target.isSip)
            assertEquals(u, target.main)
            assertEquals("", target.postDial)
        }
        assertEquals("sip:wp@pbx.invalid", parseDial("wp@pbx.invalid").main)
    }

    @Test fun rejectsUnsafeDialStrings() {
        listOf("", "P77", "1++", "12:34", "sip:@host", "sip:user:pw@host", "9;ext=32",
            "sip:x@host\r\nX:", "a@b?Replaces=x", "sip:100@host;%0D%0A").forEach {
            assertThrows(IllegalArgumentException::class.java) { parseDial(it) }
        }
    }

    @Test fun historyRedactsPostDialAndRejectsPrivatePlaceholders() {
        assertEquals("+1200404", historyNumber("tel:+1 (200)-404,P1234;4#"))
        assertEquals("123", historyNumber("123W345"))
        assertEquals("123", historyNumber("123;ext=1234"))
        assertEquals("sip:pw@pbx.invalid;transport=tcp", historyNumber("pw@pbx.invalid;transport=tcp"))
        for (value in listOf(null, "-1", "-2", "-3", "-1,123", "tel:-1", "anonymous", "sip:anonymous@anonymous.invalid",
            "sip:1;ext=23@pbx.invalid", "sip:u:pw@host")) {
            assertNull(historyNumber(value))
        }
    }

    @Test fun qualityPreservesUnavailableMetrics() {
        val sample = VoiceQuality.parse("G722,16000,8000,0,1250,46,5,-1")!!
        assertEquals("G.722", sample.codec)
        assertEquals(16000, sample.sampleRateHz)
        assertEquals(8000, sample.clockRateHz)
        assertEquals(0, sample.receiveLoss)
        assertEquals(1250, sample.sendLoss)
        assertEquals(46, sample.roundTripMs)
        assertNull(sample.sendJitterMs)
        assertNull(VoiceQuality.parse("-1,-1,-1,-1,-1,-1,-1,-1")?.roundTripMs)
        assertNull(VoiceQuality.parse("PCMA,8000,8000,11000,-1,-1,-1,-1")?.receiveLoss)
        assertNull(VoiceQuality.parse("caller,1,2,3,4,5,6,7"))
        assertNull(VoiceQuality.parse("PCMA,8000"))
    }

    @Test fun hdUsesAudioBandwidthAndNeverTheRtpClock() {
        val g722 = VoiceQuality.parse("G722,16000,8000,-1,-1,-1,-1,-1,-1,64000")!!
        assertTrue(g722.highDefinition)
        assertEquals(7, g722.bandwidthKhz)
        assertEquals(64000, g722.bitrateBps)
        for (law in listOf("PCMU", "PCMA")) {
            val narrow = VoiceQuality.parse("$law,8000,8000,-1,-1,-1,-1,-1,20,1234")!!
            assertFalse(narrow.highDefinition)
            assertNull(narrow.bandwidthKhz)
            assertEquals(64000, narrow.bitrateBps)
        }
        val opus = "opus,48000,48000,-1,-1,-1,-1,-1"
        for (khz in listOf(4, 6, 8, 12, 20)) {
            val sample = VoiceQuality.parse("$opus,$khz,31360")!!
            assertEquals(khz >= 8, sample.highDefinition)
            assertEquals(khz, sample.bandwidthKhz)
            assertEquals(31360, sample.bitrateBps)
        }
        for (suffix in listOf("", ",-1,-1", ",7,0", ",48,999999", ",0,bad")) {
            val unknown = VoiceQuality.parse(opus + suffix)!!
            assertFalse(unknown.highDefinition)
            assertNull(unknown.bandwidthKhz)
            assertNull(unknown.bitrateBps)
        }
        assertNull(VoiceQuality.parse("$opus,8"))
        assertNull(VoiceQuality.parse("$opus,8,32000,more"))
    }

    @Test fun configurationRoundTrip() {
        val cfg = account.copy(password = "a=b;!", port = "5061", transport = "tls", mwi = true, voicemail = "*98")
        assertNull(cfg.validate())
        assertEquals(cfg, Account.from(cfg.values()))
        assertFalse(cfg.toString().contains(cfg.password))
        assertEquals("port", cfg.copy(port = "65536").validate())
        val mailbox = cfg.copy(voicemail = "88P234W5#")
        assertNull(mailbox.validate())
        assertEquals(mailbox, Account.from(mailbox.values()))
        assertEquals("voicemail", cfg.copy(voicemail = "sip:@host").validate())
        assertEquals("proxy", cfg.copy(proxy = "sip:host\r\n").validate())
        assertEquals("server", cfg.copy(server = "bad host").validate())
        assertEquals("stunServer", cfg.copy(nat = "turn").validate())
        assertEquals("codecs", cfg.copy(codecs = "PCMA,PCMA").validate())
        assertEquals("[::1]:5061", cfg.copy(server = "::1").authority)
    }

    @Test fun videoAccountRoundTripDefaultsOffAndOldRecordsCompatible() {
        val cfg = account.copy(video = true)
        assertNull(cfg.validate())
        assertEquals(cfg, Account.from(cfg.values()))
        assertTrue(Account.from(cfg.values()).video)
        assertFalse(account.video)
        assertFalse(Account.from(account.values() - "video").video)
        assertFalse(Account.from(emptyMap()).video)
    }

    @Test fun videoStateSetupAndCameraGating() {
        val c = CallSession("v", false, PostDial("", time, Sink(time)))
        assertFalse(c.canSendVideo)
        assertTrue(c.setupVideo(2))
        assertEquals(2, c.videoState)
        c.attach()
        c.focus(true)
        c.establish()
        assertFalse(c.canSendVideo)
        assertTrue(c.setupVideo(3))
        assertTrue(c.canSendVideo)
        c.remoteHold(true)
        assertFalse(c.canSendVideo)
        c.remoteHold(false)
        assertTrue(c.canSendVideo)
        c.requestHold(true)
        assertFalse(c.canSendVideo)
    }

    @Test fun audioOnlyNegotiationLocksOutVideoUpgrades() {
        val c = call("")
        assertTrue(c.setupVideo(3))
        c.establish()
        assertTrue(c.canSendVideo)
        c.videoNegotiated(0)
        assertEquals(0, c.videoState)
        assertTrue(c.videoDowngraded)
        assertFalse(c.canSendVideo)
        assertFalse(c.setupVideo(3))
        c.videoNegotiated(3)
        assertEquals(0, c.videoState)
        assertTrue(c.videoDowngraded)
        assertFalse(c.canSendVideo)
        assertFalse(c.localVideoDowngrade())
    }

    @Test fun localAndRemoteVideoDowngradeArePermanent() {
        val local = call("", id = "a")
        assertTrue(local.setupVideo(3))
        assertFalse(local.localVideoDowngrade())
        local.establish()
        assertTrue(local.canSendVideo)
        assertTrue(local.localVideoDowngrade())
        assertEquals(0, local.videoState)
        assertTrue(local.videoDowngraded)
        assertFalse(local.canSendVideo)
        assertFalse(local.localVideoDowngrade())
        assertFalse(local.setupVideo(3))
        local.videoNegotiated(3)
        assertEquals(0, local.videoState)
        local.terminate()
        local.videoNegotiated(3)
        assertEquals(0, local.videoState)

        val remote = call("", id = "b")
        assertTrue(remote.setupVideo(3))
        remote.establish()
        assertTrue(remote.canSendVideo)
        remote.remoteVideoDowngrade()
        assertEquals(0, remote.videoState)
        assertTrue(remote.videoDowngraded)
        assertFalse(remote.canSendVideo)
        assertFalse(remote.localVideoDowngrade())
        assertFalse(remote.setupVideo(3))
        remote.terminate()
        remote.remoteVideoDowngrade()
        assertEquals(0, remote.videoState)
        assertTrue(remote.videoDowngraded)
    }

    @Test fun profileLabelsAreIndependentAndBackwardCompatible() {
        val fields = account.values() - setOf("displayName", "lineName", "shortDescription")
        assertEquals(account, Account.from(fields))
        val cfg = account.copy(displayName = "值班 \"A\" \\ Team", lineName = "北楼", shortDescription = "总机")
        assertNull(cfg.validate())
        assertEquals(cfg, Account.from(cfg.values()))
        assertFalse(cfg.toString().contains(cfg.lineName))
        assertEquals("displayName", cfg.copy(displayName = "Desk\r\nName").validate())
        assertEquals("displayName", cfg.copy(displayName = "desk\u2028next").validate())
        assertEquals("displayName", cfg.copy(displayName = "a\ud800").validate())
        assertNull(cfg.copy(displayName = "📞".repeat(128)).validate())
        assertEquals("displayName", cfg.copy(displayName = "a".repeat(129)).validate())
        assertEquals("lineName", cfg.copy(lineName = "a".repeat(41)).validate())
        assertEquals("shortDescription", cfg.copy(shortDescription = "a".repeat(81)).validate())
        assertEquals("lineName", cfg.copy(lineName = "\u202eDesk").validate())
        assertEquals("shortDescription", cfg.copy(shortDescription = "\tDesk").validate())
    }

    @Test fun untrustedCallerLabelsAreSingleLineAndBounded() {
        assertNull(callerLabel("\n \u200b\u2066"))
        assertEquals("Sales 2", callerLabel(" \u202eSales \n\t\u200e2 "))
        assertEquals("值班 \"Alice\"", callerLabel("值班 \"Alice\""))
        assertEquals("📞".repeat(80), callerLabel("📞".repeat(81)))
    }

    @Test fun mwiRobustness() {
        assertEquals(VoicemailState(true, 3), VoicemailState.parse("Messages-Waiting: YES\r\nVoice-Message:  3 / 1 (0/0)\r\n"))
        assertEquals(VoicemailState(true), VoicemailState.parse("messages-waiting: yes"))
        assertEquals(VoicemailState(true), VoicemailState.parse("Messages-Waiting: yes\nVoice-Message: invalid"))
        assertEquals(VoicemailState(false, 0), VoicemailState.parse("Messages-Waiting: no"))
        assertNull(VoicemailState.parse("Voice-Message: 0/2"))
        assertNull(VoicemailState.parse("Messages-Waiting: yes\nMessages-Waiting: no"))
    }

    @Test fun turnAndMwiValidation() {
        val turn = account.copy(nat = "turn", stunServer = "turns:turn.invalid:5349")
        assertEquals("stunUser", turn.validate())
        assertEquals("stunPassword", turn.copy(stunUser = "user").validate())
        assertNull(turn.copy(stunUser = "user", stunPassword = "test").validate())
        assertEquals("stunServer", turn.copy(nat = "ice").validate())
        assertEquals("stunServer", account.copy(nat = "stun", stunServer = "stun:host?transport=tcp").validate())
        val passive = account.copy(mwi = true, mwiPassive = true)
        assertEquals("mwiPassive", passive.validate())
        val config = passive.copy(transport = "tls")
        assertNull(config.validate())
        assertEquals(config, Account.from(config.values()))
        assertFalse(Account.from(account.values() - "mwiPassive").mwiPassive)
    }

    @Test fun tlsExceptionRequiresExplicitTlsAndNeverEnablesPassiveNotify() {
        val strict = account.copy(transport = "tls")
        assertFalse(Account.from(strict.values() - "ignoreTlsErrors").ignoreTlsErrors)
        assertFalse(strict.ignoreTlsErrors)
        val exception = strict.copy(ignoreTlsErrors = true, mwi = true)
        assertNull(exception.validate())
        assertEquals(exception, Account.from(exception.values()))
        assertEquals("ignoreTlsErrors", exception.copy(transport = "auto").validate())
        assertEquals("mwiPassive", exception.copy(mwiPassive = true).validate())
    }

    @Test fun twoPausesAndWait() {
        val c = call("PP23W4#")
        c.progress()
        time.advance(5000)
        c.establish()
        time.advance(5000)
        assertTrue(sink.sent.isEmpty())
        c.mediaReady()
        time.advance(3999)
        assertTrue(sink.sent.isEmpty())
        time.advance(500)
        assertEquals(14000L, sink.sent.first().first)
        assertEquals("23", sink.digits())
        assertEquals("4#", sink.wait)
        time.advance(5000)
        c.tones.confirm(true)
        time.advance(5000)
        assertEquals("234#", sink.digits())
    }

    @Test fun earlyMediaCannotSend() {
        val c = call("W44")
        c.progress()
        c.mediaReady()
        time.advance(100000)
        assertNull(sink.wait)
        c.tones.manual('5')
        assertTrue(sink.sent.isEmpty())
        c.establish()
        time.advance(60000)
        assertNull(sink.wait)
        c.tones.confirm(true)
        time.advance(50)
        assertTrue(sink.sent.isEmpty())
        assertTrue(c.canSend)
    }

    @Test fun holdFreezesRemainingTimeAndCallsAreIndependent() {
        val a = call("P1")
        val bSink = Sink(time)
        val b = call("P2", bSink, "2")
        listOf(a,b).forEach { it.establish(); it.mediaReady() }
        time.advance(700)
        assertEquals(true, a.requestHold(true))
        assertNull(a.requestHold(true))
        a.holdResult(true)
        time.advance(5000)
        assertEquals("2", bSink.digits())
        assertEquals("", sink.digits())
        assertEquals(false, a.requestHold(false))
        a.holdResult(false)
        time.advance(5000)
        assertEquals("", sink.digits())
        a.mediaReady()
        time.advance(1299)
        assertEquals("", sink.digits())
        time.advance(1)
        assertEquals("1", sink.digits())
        assertTrue(b.close())
        assertFalse(b.close())
        assertTrue(a.canSend)
    }

    @Test fun manualOverrideReleasesAutoTone() {
        val c = call("P123").apply { establish(); mediaReady() }
        time.advance(2050)
        c.tones.manual('*')
        time.advance(500)
        c.tones.stopManual()
        time.advance(5000)
        assertEquals(listOf('1', null, '*', null), sink.sent.map { it.second })
    }

    @Test fun consecutiveWaitAndCancellation() {
        val c = call("WW3").apply { establish(); mediaReady() }
        time.advance(1)
        assertEquals("W3", sink.wait)
        c.tones.confirm(true)
        time.advance(1)
        assertEquals("3", sink.wait)
        c.tones.confirm(false)
        c.tones.confirm(true)
        time.advance(10)
        assertEquals("", sink.digits())
        assertTrue(c.canSend)
    }

    @Test fun waitHasNoTimeoutAndFollowsCallLifecycle() {
        val c = call("W3").apply { establish(); mediaReady() }
        time.advance(1)
        assertEquals("3", sink.wait)
        time.advance(10 * 60_000)
        assertEquals("3", sink.wait)
        assertEquals("", sink.digits())
        c.remoteHold(true)
        time.advance(10 * 60_000)
        assertEquals("3", sink.wait)
        c.remoteHold(false)
        c.mediaReady()
        time.advance(10 * 60_000)
        assertEquals("3", sink.wait)
        c.tones.confirm(true)
        time.advance(1)
        assertEquals("3", sink.digits())
        assertNull(sink.wait)
    }

    @Test fun waitClearsOnManualKeyOrCallEnd() {
        val a = call("W3").apply { establish(); mediaReady() }
        time.advance(1)
        assertEquals("3", sink.wait)
        a.tones.manual('9')
        assertNull(sink.wait)
        assertEquals("9", sink.digits())
        val other = Sink(time)
        val b = call("W4", other, "2").apply { establish(); mediaReady() }
        time.advance(1)
        assertEquals("4", other.wait)
        assertTrue(b.terminate())
        assertNull(other.wait)
        time.advance(120_000)
        assertEquals("", other.digits())
    }

    @Test fun remoteHoldAndFocusLossStopTimers() {
        val c = call("P5").apply { establish(); mediaReady() }
        time.advance(100)
        c.remoteHold(true)
        c.focus(false)
        c.remoteHold(false)
        time.advance(3000)
        c.focus(true)
        c.mediaReady()
        time.advance(1900)
        assertEquals(5000L, sink.sent.first().first)
    }

    @Test fun cancelBeforeAnswerCannotResurrect() {
        val c = call("P1")
        assertTrue(c.terminate())
        assertFalse(c.establish())
        c.mediaReady()
        time.advance(20000)
        assertTrue(c.close())
        assertFalse(c.establish())
        assertTrue(sink.sent.isEmpty())
    }

    @Test fun serializedHoldAndFailureRollback() {
        val c = call("").apply { establish(); mediaReady() }
        assertEquals(true, c.requestHold(true))
        assertNull(c.requestHold(false))
        assertEquals(false, c.holdResult(true))
        assertTrue(c.localHold)
        c.holdResult(null)
        assertTrue(c.localHold)
        assertEquals(false, c.requestHold(false))
        c.holdResult(false)
        assertFalse(c.canSend)
        c.mediaReady()
        assertTrue(c.canSend)
    }

    @Test fun manualKeyDuringHoldCancelsFrozenSuffix() {
        val c = call("P123").apply { establish(); mediaReady() }
        c.remoteHold(true)
        c.tones.manual('4')
        c.remoteHold(false)
        c.mediaReady()
        time.advance(10_000)
        assertEquals("", sink.digits())
        assertTrue(c.canSend)
    }

    @Test fun staleMediaReadyCannotResumeHeldOrUnfocusedCall() {
        val c = call("P5").apply { establish(); mediaReady() }
        c.remoteHold(true)
        c.mediaReady()
        c.remoteHold(false)
        time.advance(3000)
        assertFalse(c.canSend)
        c.focus(false)
        c.mediaReady()
        c.focus(true)
        time.advance(3000)
        assertEquals("", sink.digits())
        c.mediaReady()
        time.advance(2000)
        assertEquals("5", sink.digits())
    }

    @Test fun lostPathFreezesPostDialUntilNewPacketsArrive() {
        val c = call("P5").apply { establish(); mediaReady() }
        var offers = 0
        val monitor = MediaRecovery(time, {}, { ++offers; true }, c::recovery) { fail("unexpected timeout") }
        monitor.watch(c.monitorMedia)
        time.advance(1000)
        monitor.network(false)
        c.mediaReady()
        monitor.flow("32,54,0")
        time.advance(3000)
        assertEquals(0, offers)
        monitor.network(true)
        time.advance(400)
        assertEquals(1, offers)
        monitor.flow("51,61,1")
        monitor.flow("60,70,1")
        assertFalse(c.canSend)
        monitor.result(200)
        monitor.flow("81,90,2")
        monitor.flow("90,90,2")
        assertFalse(c.canSend)
        time.advance(500)
        monitor.flow("90,102,2")
        assertTrue(c.canSend)
        time.advance(999)
        assertEquals("", sink.digits())
        time.advance(1)
        assertEquals("5", sink.digits())
    }

    @Test fun stalledReceiveNeedsProgressAfterAnswerAndEventuallyTimesOut() {
        var offers = 0
        var failures = 0
        val changes = mutableListOf<Boolean>()
        val monitor = MediaRecovery(time, {}, { ++offers; true }, { changes += it }, { failures++ })
        monitor.watch(true)
        repeat(60) {
            time.advance(1000)
            monitor.flow("$it,7,0")
            monitor.result(200)
            monitor.flow("-1,0,0")
            monitor.flow("bad")
        }
        assertEquals(listOf(true), changes)
        assertEquals(1, failures)
        assertTrue(offers in 2..5)
        time.advance(60_000)
        assertEquals(1, failures)
    }

    @Test fun sparseSilentRtpWithReportsDoesNotInterruptACall() {
        val monitor = MediaRecovery(time, {}, { fail("unexpected negotiation"); false },
            { fail("unexpected recovery") }, { fail("unexpected timeout") })
        monitor.watch(true)
        repeat(180) {
            time.advance(1000)
            monitor.flow("$it,${it / 12},${it / 5}")
        }
        assertFalse(monitor.recovering)
    }

    @Test fun controlReportsCannotHideBlockedAudioOrConfirmRecovery() {
        var offers = 0
        val monitor = MediaRecovery(time, {}, { ++offers; true }, {}, { fail("unexpected timeout") })
        monitor.watch(true)
        repeat(20) {
            time.advance(1000)
            monitor.flow("$it,20,${it / 3}")
            monitor.result(200)
        }
        assertTrue(offers > 0)
        assertTrue(monitor.recovering)
        monitor.flow("101,21,9")
        monitor.flow("103,23,9")
        assertFalse(monitor.recovering)
    }

    @Test fun heldCallDefersRecoveryAndCanReuseResumeOffer() {
        var offers = 0
        val monitor = MediaRecovery(time, {}, { ++offers; true }, {}, { fail("held call expired") })
        monitor.watch(true)
        monitor.watch(false)
        monitor.network(false)
        time.advance(60_000)
        monitor.network(true)
        time.advance(60_000)
        monitor.watch(true, resumed = true)
        monitor.flow("1,2,3")
        time.advance(500)
        monitor.flow("3,4,3")
        assertFalse(monitor.recovering)
        assertEquals(0, offers)
        monitor.close()
        monitor.network(true)
        time.advance(100_000)
        assertEquals(0, offers)
    }

    @Test fun repeatedNetworkCallbacksDoNotExtendTimeout() {
        var failures = 0
        val monitor = MediaRecovery(time, {}, { true }, {}, { failures++ })
        monitor.watch(true)
        repeat(460) {
            monitor.network(it % 2 == 0)
            time.advance(100)
        }
        assertEquals(1, failures)
    }

    @Test fun serverDelayAndAuthFailure() {
        val policy = RegistrationBackoff(Random(1))
        assertNull(policy.delayMillis(403, null))
        assertEquals(120_000L, policy.delayMillis(503, 120))
        repeat(50) { assertTrue(policy.delayMillis(408, null)!! in 1000L..300000L) }
        policy.reset()
        assertTrue(policy.delayMillis(408, null)!! in 1000L..2000L)
    }
}
