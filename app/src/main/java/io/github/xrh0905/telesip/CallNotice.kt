package io.github.xrh0905.telesip

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import io.github.xrh0905.telesip.core.CallPhase
import io.github.xrh0905.telesip.core.VoiceQuality
import io.github.xrh0905.telesip.ui.MainActivity
import java.text.NumberFormat

/** The notification contains no contact, address, tone, or SIP identifier. */
internal data class CallDetail(
    val phase: CallPhase, val localHold: Boolean, val remoteHold: Boolean, val quality: VoiceQuality?,
    val reconnecting: Boolean,
    val srtp: Boolean = false,
    val videoState: Int = VideoProfile.STATE_AUDIO_ONLY,
    val videoDowngraded: Boolean = false,
)

internal fun Context.callNotice(calls: List<CallDetail>, publicNotice: Notification): Notification {
    val unknown = getString(R.string.media_unknown)
    val percent = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 2 }
    fun loss(bp: Int?) = bp?.let { percent.format(it / 10_000.0) } ?: unknown
    fun time(ms: Int?) = ms?.let { getString(R.string.media_ms, it) } ?: unknown
    fun summary(call: CallDetail): String {
        val state = when {
            call.localHold -> R.string.media_held
            call.remoteHold -> R.string.media_remote_hold
            call.reconnecting -> R.string.media_reconnecting
            call.phase == CallPhase.ACTIVE -> R.string.media_active
            call.phase == CallPhase.EARLY_MEDIA -> R.string.media_early
            call.phase == CallPhase.ANSWERING -> R.string.media_answer
            else -> R.string.media_dial
        }
        val q = call.quality
        val video = when {
            call.videoState == VideoProfile.STATE_BIDIRECTIONAL -> R.string.media_video_both
            call.videoState == VideoProfile.STATE_TX_ENABLED -> R.string.media_video_send
            call.videoState == VideoProfile.STATE_RX_ENABLED -> R.string.media_video_receive
            call.videoDowngraded -> R.string.media_video_audio_only
            else -> null
        }
        return listOfNotNull(
            getString(state), video?.let { getString(it) }, q?.codec,
            q?.sampleRateHz?.let { getString(R.string.media_rate, it / 1000) },
            if (call.srtp) "SRTP" else null,
        ).joinToString(" · ")
    }
    val text = calls.mapIndexed { i, call ->
        val label = summary(call)
        val prefix = if (calls.size == 1) label else getString(R.string.media_index, i + 1, label)
        val q = call.quality
        when {
            call.phase != CallPhase.ACTIVE || call.localHold || call.remoteHold || call.reconnecting -> prefix
            else -> prefix + "\n" +
                getString(R.string.media_metrics, loss(q?.receiveLoss), loss(q?.sendLoss),
                    time(q?.roundTripMs), time(q?.receiveJitterMs), time(q?.sendJitterMs),
                    q?.bitrateBps?.let { getString(R.string.media_bitrate, it / 1000.0) } ?: unknown)
        }
    }.joinToString("\n")
    val open = PendingIntent.getActivity(this, 702, Intent(this, ReturnToCallActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val headline = calls.joinToString("  |  ", transform = ::summary).ifBlank { getString(R.string.runtime_media) }
    return Notification.Builder(this, CALL_CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_call)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(headline)
        .setStyle(Notification.BigTextStyle().bigText(text.ifBlank { headline }))
        .setContentIntent(open)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setPublicVersion(publicNotice)
        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .build()
}

class ReturnToCallActivity : Activity() {
    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val controller = (application as TeleSipApp).controller
        val opened = controller.current.calls > 0 && controller.granted(Manifest.permission.READ_PHONE_STATE) &&
            runCatching { checkNotNull(getSystemService(TelecomManager::class.java)).showInCallScreen(false) }.isSuccess
        if (!opened) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}
