package org.telesip.probe;

import android.telecom.Connection;
import android.telecom.PhoneAccount;
import android.telecom.VideoProfile;

import java.util.ArrayList;
import java.util.List;

final class ProbeLines {
    static final class Line {
        final String id;
        final String label;
        final boolean video;

        Line(String id, String label, boolean video) {
            this.id = id;
            this.label = label;
            this.video = video;
        }
    }

    static final Line A = new Line("A", "Probe A 语音+视频", true);
    static final Line B = new Line("B", "Probe B 仅语音", false);
    static final Line[] ALL = {A, B};

    private static final int VOICE_CONNECTION_CAPS = Connection.CAPABILITY_SUPPORT_HOLD
        | Connection.CAPABILITY_HOLD
        | Connection.CAPABILITY_MUTE;

    private static final int KNOWN_PHONE_CAPS = PhoneAccount.CAPABILITY_CALL_PROVIDER
        | PhoneAccount.CAPABILITY_VIDEO_CALLING
        | PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING
        | PhoneAccount.CAPABILITY_VIDEO_CALLING_RELIES_ON_PRESENCE;

    private static final int KNOWN_CONNECTION_CAPS = VOICE_CONNECTION_CAPS
        | Connection.CAPABILITY_SUPPORTS_VT_LOCAL_RX
        | Connection.CAPABILITY_SUPPORTS_VT_LOCAL_TX
        | Connection.CAPABILITY_SUPPORTS_VT_REMOTE_RX
        | Connection.CAPABILITY_SUPPORTS_VT_REMOTE_TX
        | Connection.CAPABILITY_CAN_PAUSE_VIDEO
        | Connection.CAPABILITY_CANNOT_DOWNGRADE_VIDEO_TO_AUDIO;

    private ProbeLines() {}

    static Line get(String id) {
        return A.id.equals(id) ? A : B.id.equals(id) ? B : null;
    }

    static int accountCapabilities(Line line) {
        int caps = PhoneAccount.CAPABILITY_CALL_PROVIDER;
        if (line.video) {
            caps |= PhoneAccount.CAPABILITY_VIDEO_CALLING
                | PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING;
        }
        return caps;
    }

    static int connectionCapabilities(Line line) {
        if (!line.video) return VOICE_CONNECTION_CAPS;
        return VOICE_CONNECTION_CAPS
            | Connection.CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL
            | Connection.CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL;
    }

    static boolean isVideoState(int state) {
        return (state & (VideoProfile.STATE_TX_ENABLED | VideoProfile.STATE_RX_ENABLED)) != 0;
    }

    static boolean allowedVideoState(int state, boolean videoLine) {
        if (!videoLine) return state == VideoProfile.STATE_AUDIO_ONLY;
        // Paused and unknown bits are not advertised by this probe.
        int known = VideoProfile.STATE_TX_ENABLED | VideoProfile.STATE_RX_ENABLED;
        return state >= 0 && (state & ~known) == 0;
    }

    static String videoStateName(int state) {
        StringBuilder s = new StringBuilder();
        boolean tx = (state & VideoProfile.STATE_TX_ENABLED) != 0;
        boolean rx = (state & VideoProfile.STATE_RX_ENABLED) != 0;
        if (tx && rx) s.append("BIDIRECTIONAL");
        else if (rx) s.append("RX_ONLY");
        else if (tx) s.append("TX_ONLY");
        else s.append("AUDIO_ONLY");
        if ((state & VideoProfile.STATE_PAUSED) != 0) s.append("+PAUSED");
        int extra = state & ~(VideoProfile.STATE_TX_ENABLED | VideoProfile.STATE_RX_ENABLED
            | VideoProfile.STATE_PAUSED);
        if (extra != 0) s.append("+0x").append(Integer.toHexString(extra));
        return s.toString();
    }

    static String videoStateFull(int state) {
        return videoStateName(state) + "(" + state + ")";
    }

    static String phoneCaps(int caps) {
        List<String> names = new ArrayList<>();
        if ((caps & PhoneAccount.CAPABILITY_CALL_PROVIDER) != 0) names.add("CALL_PROVIDER");
        if ((caps & PhoneAccount.CAPABILITY_VIDEO_CALLING) != 0) names.add("VIDEO_CALLING");
        if ((caps & PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING) != 0) {
            names.add("SUPPORTS_VIDEO_CALLING");
        }
        if ((caps & PhoneAccount.CAPABILITY_VIDEO_CALLING_RELIES_ON_PRESENCE) != 0) {
            names.add("VIDEO_CALLING_RELIES_ON_PRESENCE");
        }
        appendExtra(names, caps & ~KNOWN_PHONE_CAPS);
        return join(names);
    }

    static String connCaps(int caps) {
        List<String> names = new ArrayList<>();
        if ((caps & Connection.CAPABILITY_SUPPORT_HOLD) != 0) names.add("SUPPORT_HOLD");
        if ((caps & Connection.CAPABILITY_HOLD) != 0) names.add("HOLD");
        if ((caps & Connection.CAPABILITY_MUTE) != 0) names.add("MUTE");
        appendVt(names, caps, Connection.CAPABILITY_SUPPORTS_VT_LOCAL_RX,
            Connection.CAPABILITY_SUPPORTS_VT_LOCAL_TX, "VT_LOCAL");
        appendVt(names, caps, Connection.CAPABILITY_SUPPORTS_VT_REMOTE_RX,
            Connection.CAPABILITY_SUPPORTS_VT_REMOTE_TX, "VT_REMOTE");
        if ((caps & Connection.CAPABILITY_CAN_PAUSE_VIDEO) != 0) names.add("CAN_PAUSE_VIDEO");
        if ((caps & Connection.CAPABILITY_CANNOT_DOWNGRADE_VIDEO_TO_AUDIO) != 0) {
            names.add("CANNOT_DOWNGRADE_VIDEO_TO_AUDIO");
        }
        appendExtra(names, caps & ~KNOWN_CONNECTION_CAPS);
        return join(names);
    }

    private static void appendVt(List<String> names, int caps, int rxBit, int txBit, String prefix) {
        boolean rx = (caps & rxBit) != 0;
        boolean tx = (caps & txBit) != 0;
        if (rx && tx) names.add(prefix + "_BIDIRECTIONAL");
        else if (rx) names.add(prefix + "_RX");
        else if (tx) names.add(prefix + "_TX");
    }

    private static void appendExtra(List<String> names, int extra) {
        if (extra != 0) names.add("EXTRA_0x" + Integer.toHexString(extra));
    }

    private static String join(List<String> names) {
        if (names.isEmpty()) return "NONE";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) s.append(',');
            s.append(names.get(i));
        }
        return s.toString();
    }

    static String modifyStatusName(int status) {
        switch (status) {
            case Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS: return "SUCCESS";
            case Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL: return "FAIL";
            case Connection.VideoProvider.SESSION_MODIFY_REQUEST_INVALID: return "INVALID";
            case Connection.VideoProvider.SESSION_MODIFY_REQUEST_TIMED_OUT: return "TIMED_OUT";
            case Connection.VideoProvider.SESSION_MODIFY_REQUEST_REJECTED_BY_REMOTE:
                return "REJECTED_BY_REMOTE";
            default: return "UNKNOWN_" + status;
        }
    }

    static String surfaceDesc(android.view.Surface surface) {
        if (surface == null) return "null";
        try {
            return surface.isValid() ? "valid" : "invalid";
        } catch (RuntimeException e) {
            return "check-failed(" + e.getClass().getSimpleName() + ")";
        }
    }
}
