package io.github.xrh0905.telesip.core

/** All entry points, including scheduled callbacks, must use the same dispatcher. */
interface Scheduler {
    fun now(): Long
    fun schedule(delayMs: Long, action: () -> Unit): () -> Unit
}

interface DialOutput {
    fun digit(key: Char?)
    fun next(key: Char)
    fun waiting(remaining: String?)
}

/**
 * A per-call sequencer. Only the main number belongs in Telecom extras.
 * Delays use a monotonic clock and freeze while held or without media.
 */
class PostDial(private var suffix: String, private val timer: Scheduler, private val out: DialOutput) {
    private enum class Step { NEXT, TONE, GAP, WAIT, DONE }
    private var step = Step.NEXT
    private var active = false
    private var ended = false
    private var manual = false
    private var deadline = 0L
    private var remaining = 0L
    private var cancelTask: (() -> Unit)? = null
    private var generation = 0

    private fun unschedule() {
        generation++
        cancelTask?.invoke()
        cancelTask = null
    }

    private fun later(delay: Long) {
        unschedule()
        remaining = delay
        if (!active || ended) return
        deadline = timer.now() + delay
        val tag = generation
        cancelTask = timer.schedule(delay) {
            if (tag == generation && active && !ended) {
                cancelTask = null
                advance()
            }
        }
    }

    fun setReady(ready: Boolean) {
        if (ended || ready == active) return
        active = ready
        if (ready) {
            if (step != Step.DONE && step != Step.WAIT) later(remaining)
        } else {
            if (cancelTask != null) remaining = (deadline - timer.now()).coerceAtLeast(0)
            unschedule()
            stopManual()
            if (step == Step.TONE) {
                out.digit(null)
                step = Step.GAP
                remaining = 100
            }
        }
    }

    private fun advance() {
        when (step) {
            Step.DONE, Step.WAIT -> return
            Step.TONE -> {
                out.digit(null)
                step = Step.GAP
                later(100)
                return
            }
            Step.WAIT -> { confirm(false); return }
            else -> Unit
        }
        val key = suffix.firstOrNull() ?: run { step = Step.DONE; return }
        suffix = suffix.drop(1)
        out.next(key)
        when (key) {
            'P' -> {
                step = Step.NEXT
                later(2000)
            }
            'W' -> {
                step = Step.WAIT
                out.waiting(suffix)
            }
            else -> {
                step = Step.TONE
                out.digit(key)
                later(120)
            }
        }
    }

    fun confirm(proceed: Boolean) {
        if (ended || step != Step.WAIT) return
        unschedule()
        step = if (proceed) Step.NEXT else Step.DONE
        if (!proceed) suffix = ""
        out.waiting(null)
        if (proceed) later(0)
    }

    fun manual(key: Char) {
        if (ended || key !in "0123456789*#ABCD") return
        cancelAuto()
        if (!active) return
        stopManual()
        manual = true
        out.digit(key)
    }

    fun stopManual() {
        if (manual) out.digit(null)
        manual = false
    }

    fun cancelAuto() {
        unschedule()
        if (step == Step.WAIT) out.waiting(null)
        if (step == Step.TONE) out.digit(null)
        suffix = ""
        step = Step.DONE
    }

    fun end() {
        ended = true
        cancelAuto()
        stopManual()
    }
}
