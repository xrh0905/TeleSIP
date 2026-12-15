package io.github.xrh0905.telesip.engine

class NativeSip(private val sink: (SipEvent) -> Unit) : SipEngine {
    init { System.loadLibrary("telesip") }

    external override fun start(filesDir: String, config: Array<String>): Int
    private external fun command(name: String, id: String, value: String): Int
    override fun submit(command: SipCommand): Int = command(command.name, command.id, command.value)

    @Suppress("unused") // Called by JNI on the libre event thread.
    fun onEvent(name: String, id: String, code: Int, value: String) {
        sink(SipEvent(Signal.decode(name) ?: return, id, code, value))
    }
}
