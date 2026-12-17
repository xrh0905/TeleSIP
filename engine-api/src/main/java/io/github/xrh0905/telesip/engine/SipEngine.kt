package io.github.xrh0905.telesip.engine

/** Events are delivered to the application's serial dispatcher, never to a UI directly. */
interface SipEngine {
    fun start(filesDir: String, config: Array<String>): Int
    fun submit(command: SipCommand): Int
}

/** Only the JNI adapter serializes commands. Avoid generated toString methods on sensitive payloads. */
sealed class SipCommand(val name: String, val id: String = "", val value: String = "") {
    object Retry : SipCommand("retry")
    object Unregister : SipCommand("unregister")
    object Stop : SipCommand("stop")
    class Network(link: String) : SipCommand("network", value = link)
    class Focus(granted: Boolean, ticket: String = "") : SipCommand("focus", ticket, bit(granted))
    class Dial(id: String, address: String, video: Boolean = false) :
        SipCommand("dial", id, (if (video) "1" else "0") + address)
    class Answer(id: String, videoState: Int = 0) : SipCommand("answer", id, (videoState and 3).toString())
    class VideoDowngrade(id: String) : SipCommand("videoDown", id)
    class Hangup(id: String) : SipCommand("hangup", id)
    class Reject(id: String, status: Int = 486) : SipCommand("reject", id, status.toString())
    class Deflect(id: String, address: String) : SipCommand("deflect", id, address)
    class Hold(id: String, held: Boolean) : SipCommand("hold", id, bit(held))
    class Mute(id: String, muted: Boolean) : SipCommand("mute", id, bit(muted))
    class Digit(id: String, key: Char?) : SipCommand("digit", id, key?.toString().orEmpty())
    class Stats(id: String) : SipCommand("stats", id)
    class Quality(id: String) : SipCommand("quality", id)
    class Flow(id: String) : SipCommand("flow", id)
    class Recover(id: String) : SipCommand("recover", id)
    class Diag(id: String) : SipCommand("diag", id)
}

private fun bit(flag: Boolean) = if (flag) "1" else "0"

enum class Signal(val wire: String) {
    READY("ready"),
    STOPPED("stopped"),
    ERROR("error"),
    REGISTERING("registering"),
    REGISTERED("registered"),
    FAILED("failed"),
    MWI("mwi"),
    MWI_CLOSED("mwiClosed"),
    MWI_PUSH("mwiPush"),
    MWI_ENABLED("mwiEnabled"),
    ACK_ROUTE("ackRoute"),
    BYE_ROUTE("byeRoute"),
    BYE_SENT("byeSent"),
    BYE_RESULT("byeResult"),
    INCOMING("incoming"),
    RINGING("ringing"),
    PROGRESS("progress"),
    ESTABLISHED("established"),
    MEDIA_READY("mediaReady"),
    FOCUS_RELEASED("focusReleased"),
    HELD("held"),
    RESUMED("resumed"),
    REMOTE_HELD("remoteHeld"),
    REMOTE_RESUMED("remoteResumed"),
    DTMF("dtmf"),
    STATS("stats"),
    QUALITY("quality"),
    AUDIO_DEBUG("audioDebug"),
    FLOW("flow"),
    RECOVERY("recovery"),
    VIDEO("video"),
    VIDEO_DOWNGRADE("videoDown"),
    REMOTE_VIDEO_DOWNGRADE("remoteVideoDown"),
    CLOSED("closed");

    companion object {
        private val byName = entries.associateBy(Signal::wire)
        fun decode(name: String): Signal? = byName[name]
    }
}

class SipEvent(val signal: Signal, val id: String, val code: Int, val value: String)
