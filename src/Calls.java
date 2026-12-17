package org.telesip.probe;

import android.net.Uri;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.view.Surface;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class Calls extends ConnectionService {
    private static final Set<Sim> live = new LinkedHashSet<>();
    private static final long RING_TIMEOUT_MS = 35_000;
    private static final long DIAL_TIMEOUT_MS = 120_000;
    private static final long ACTIVE_TIMEOUT_MS = 600_000;
    private static final long MODIFY_DELAY_MS = 300;
    private static final long REMOTE_TIMEOUT_MS = 15_000;

    static void endAll() {
        for (Sim s : new ArrayList<>(live)) s.finish(DisconnectCause.LOCAL, "stop");
    }

    static Uri number(String id) {
        return Uri.parse("tel:+1202555010" + ("A".equals(id) ? "1" : "2"));
    }

    static String command(String cmd) {
        Sim firstA = null;
        for (Sim s : new ArrayList<>(live)) {
            if (!s.line.video || s.ended) continue;
            if (s.getState() == Connection.STATE_ACTIVE) return s.command(cmd);
            if (firstA == null) firstA = s;
        }
        if (firstA != null) return firstA.command(cmd);
        return "无 A 线路通话";
    }

    static String summary() {
        List<Sim> copy = new ArrayList<>(live);
        if (copy.isEmpty()) return "活动通话 0";
        StringBuilder s = new StringBuilder("活动通话 " + copy.size());
        for (Sim sim : copy) {
            s.append("\n  ").append(sim.tag).append(sim.incoming ? "IN" : "OUT")
                .append(" state=").append(Connection.stateToString(sim.getState()))
                .append(" video=").append(ProbeLines.videoStateFull(sim.videoState))
                .append(" caps=").append(ProbeLines.connCaps(sim.getConnectionCapabilities()))
                .append(" provider=").append(sim.provider != null ? "yes" : "no")
                .append(" pipeline=").append(sim.pipeline != null ? "on" : "off")
                .append(" preview=").append(ProbeLines.surfaceDesc(sim.previewSurface))
                .append(" display=").append(ProbeLines.surfaceDesc(sim.displaySurface));
        }
        return s.toString();
    }

    @Override
    public Connection onCreateIncomingConnection(PhoneAccountHandle handle, ConnectionRequest request) {
        return create(request, true);
    }

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle handle, ConnectionRequest request) {
        return create(request, false);
    }

    @Override
    public void onCreateIncomingConnectionFailed(PhoneAccountHandle handle, ConnectionRequest request) {
        Main.log(this, lineName(request) + " IN FAILED video="
            + ProbeLines.videoStateFull(request.getVideoState()));
    }

    @Override
    public void onCreateOutgoingConnectionFailed(PhoneAccountHandle handle, ConnectionRequest request) {
        Main.log(this, lineName(request) + " OUT FAILED video="
            + ProbeLines.videoStateFull(request.getVideoState()));
    }

    private ProbeLines.Line line(ConnectionRequest request) {
        for (ProbeLines.Line line : ProbeLines.ALL) {
            if (Main.handle(this, line.id).equals(request.getAccountHandle())) return line;
        }
        return null;
    }

    private String lineName(ConnectionRequest request) {
        ProbeLines.Line line = line(request);
        return line == null ? "?" : line.id;
    }

    private Connection create(ConnectionRequest request, boolean incoming) {
        ProbeLines.Line line = line(request);
        Uri address = line == null ? null : incoming ? number(line.id) : request.getAddress();
        int requested = request.getVideoState();
        String direction = incoming ? "IN" : "OUT";
        if (line == null || address == null || (!incoming
                && !("tel".equals(address.getScheme()) || "sip".equals(address.getScheme())))) {
            Main.log(this, "拒绝未知账户或地址 video=" + ProbeLines.videoStateFull(requested));
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR));
        }
        if (!ProbeLines.allowedVideoState(requested, line.video)) {
            Main.log(this, line.id + " " + direction + " REJECT unsupported video="
                + ProbeLines.videoStateFull(requested) + " line="
                + (line.video ? "voice+video" : "voice-only"));
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR,
                "video unsupported on " + line.id));
        }
        Main.log(this, line.id + " " + direction + " create video="
            + ProbeLines.videoStateFull(requested) + " addr=" + address.getScheme());
        return new Sim(line, incoming, address, requested);
    }

    final class ProbeVideoProvider extends Connection.VideoProvider {
        private final Sim sim;

        ProbeVideoProvider(Sim sim) {
            this.sim = sim;
        }

        private void log(String message) {
            sim.providerEvent(message);
        }

        private void reportCameraCapabilities() {
            changeCameraCapabilities(new VideoProfile.CameraCapabilities(
                VideoPipeline.WIDTH, VideoPipeline.HEIGHT, false, 1f));
            log("cameraCapabilities -> " + VideoPipeline.WIDTH + "x" + VideoPipeline.HEIGHT
                + " zoom=1 maxZoom=1 (simulated)");
        }

        @Override
        public void onSetCamera(String cameraId) {
            log("setCamera " + (cameraId == null ? "null" : cameraId));
            if (!sim.ended && cameraId != null) reportCameraCapabilities();
        }

        @Override
        public void onSetPreviewSurface(Surface surface) {
            sim.onPreviewSurface(surface);
        }

        @Override
        public void onSetDisplaySurface(Surface surface) {
            sim.onDisplaySurface(surface);
        }

        @Override
        public void onSetDeviceOrientation(int rotation) {
            log("setDeviceOrientation " + rotation);
        }

        @Override
        public void onSetZoom(float value) {
            log("setZoom " + value);
        }

        @Override
        public void onSendSessionModifyRequest(VideoProfile fromProfile, VideoProfile toProfile) {
            log("onSendSessionModifyRequest from="
                + ProbeLines.videoStateFull(fromProfile.getVideoState()) + " to="
                + ProbeLines.videoStateFull(toProfile.getVideoState()));
            sim.onLocalModify(fromProfile, toProfile);
        }

        @Override
        public void onSendSessionModifyResponse(VideoProfile responseProfile) {
            log("onSendSessionModifyResponse response="
                + ProbeLines.videoStateFull(responseProfile.getVideoState()));
            sim.onRemoteResponse(responseProfile);
        }

        @Override
        public void onRequestCameraCapabilities() {
            log("requestCameraCapabilities");
            if (!sim.ended) reportCameraCapabilities();
        }

        @Override
        public void onRequestConnectionDataUsage() {
            long usage = sim.dataUsage();
            log("requestConnectionDataUsage");
            setCallDataUsage(usage);
            log("callDataUsage -> " + usage);
        }

        @Override
        public void onSetPauseImage(Uri uri) {
            log("setPauseImage " + (uri == null ? "null" : uri.getScheme()));
        }
    }

    final class Sim extends Connection {
        final ProbeLines.Line line;
        final boolean incoming;
        final Uri uri;
        final String tag;
        boolean ended;
        boolean destroyed;
        int videoState;
        ProbeVideoProvider provider;
        Surface previewSurface;
        Surface displaySurface;
        VideoPipeline pipeline;
        boolean waitingSurfacesLogged;
        long lastDataUsage;
        boolean localPending;
        boolean remotePending;
        int remoteTarget = -1;
        int modifyGeneration;
        Runnable pendingLocalReply;
        Runnable pendingRemoteTimeout;

        final Runnable connect = () -> {
            if (!ended && getState() == STATE_DIALING) activate("simulated answer");
        };
        final Runnable timeout = () -> {
            if (ended) return;
            if (getState() == STATE_RINGING) finish(DisconnectCause.MISSED, "missed");
            else finish(DisconnectCause.REMOTE, "timeout");
        };

        Sim(ProbeLines.Line line, boolean incoming, Uri uri, int initialVideo) {
            this.line = line;
            this.incoming = incoming;
            this.uri = uri;
            this.videoState = line.video ? initialVideo : VideoProfile.STATE_AUDIO_ONLY;
            tag = line.id + " #" + UUID.randomUUID().toString().substring(0, 8) + " ";
            live.add(this);
            setAddress(uri, TelecomManager.PRESENTATION_ALLOWED);
            setAudioModeIsVoip(true);
            setConnectionCapabilities(ProbeLines.connectionCapabilities(line));
            if (line.video) {
                provider = new ProbeVideoProvider(this);
                setVideoProvider(provider);
                setVideoState(videoState);
            }
            setInitializing();
            if (incoming) {
                setRinging();
            } else {
                setDialing();
                Main.ui.postDelayed(connect, 2000);
            }
            event((incoming ? "IN ringing " : "OUT dialing ") + uri.getScheme()
                + " video=" + ProbeLines.videoStateFull(videoState)
                + " caps=[" + ProbeLines.connCaps(getConnectionCapabilities()) + "]");
            Main.ui.postDelayed(timeout, incoming ? RING_TIMEOUT_MS : DIAL_TIMEOUT_MS);
        }

        void event(String message) {
            Main.log(Calls.this, tag + message);
        }

        void providerEvent(String message) {
            if (!ended) event("VP " + message);
        }

        long dataUsage() {
            return Math.max(lastDataUsage, pipeline != null ? pipeline.bytesOut() : 0L);
        }

        void activate(String why) {
            if (ended) return;
            Main.ui.removeCallbacks(timeout);
            Main.ui.postDelayed(timeout, ACTIVE_TIMEOUT_MS);
            setActive();
            updatePipeline("activate");
            event(why + " ACTIVE video=" + ProbeLines.videoStateFull(videoState));
        }

        boolean shouldRenderVideo() {
            return !ended && !destroyed && line.video
                && ProbeLines.isVideoState(videoState)
                && getState() == STATE_ACTIVE;
        }

        void applyVideoState(int state, String why) {
            if (ended) return;
            if (!line.video) {
                event("video state ignored on voice-only line: " + ProbeLines.videoStateFull(state));
                return;
            }
            if (!ProbeLines.allowedVideoState(state, line.video)) {
                event("video state rejected: " + ProbeLines.videoStateFull(state));
                return;
            }
            int old = videoState;
            videoState = state;
            setVideoState(state);
            updatePipeline("state:" + why);
            event("video " + ProbeLines.videoStateName(old) + " -> "
                + ProbeLines.videoStateFull(state) + " (" + why + ")");
        }

        void updatePipeline(String why) {
            if (!shouldRenderVideo()) {
                stopPipeline(why);
                return;
            }
            if (previewSurface == null && displaySurface == null) {
                if (!waitingSurfacesLogged) {
                    waitingSurfacesLogged = true;
                    event("VIDEO waiting for surfaces (" + why + ")");
                }
                return;
            }
            waitingSurfacesLogged = false;
            if (pipeline != null) return;
            event("VIDEO pipeline start preview=" + ProbeLines.surfaceDesc(previewSurface)
                + " display=" + ProbeLines.surfaceDesc(displaySurface) + " (" + why + ")");
            pipeline = new VideoPipeline(tag, Main.ui, this::pipelineLog, previewSurface, displaySurface);
            pipeline.start();
        }

        void stopPipeline(String why) {
            VideoPipeline old = pipeline;
            if (old == null) return;
            pipeline = null;
            lastDataUsage = Math.max(lastDataUsage, old.bytesOut());
            old.stop();
            waitingSurfacesLogged = false;
            event("VIDEO pipeline stop (" + why + ")");
        }

        void pipelineLog(String message) {
            if (!ended && !destroyed) event(message);
        }

        void onPreviewSurface(Surface surface) {
            if (ended) return;
            previewSurface = surface;
            event("VP previewSurface " + ProbeLines.surfaceDesc(surface));
            if (pipeline != null) {
                pipeline.setPreviewSurface(surface);
                if (previewSurface == null && displaySurface == null) stopPipeline("no surfaces");
            } else if (previewSurface != null || displaySurface != null) {
                updatePipeline("preview surface");
            } else {
                waitingSurfacesLogged = false;
            }
        }

        void onDisplaySurface(Surface surface) {
            if (ended) return;
            displaySurface = surface;
            event("VP displaySurface " + ProbeLines.surfaceDesc(surface));
            if (pipeline != null) {
                pipeline.setDisplaySurface(surface);
                if (previewSurface == null && displaySurface == null) stopPipeline("no surfaces");
            } else if (previewSurface != null || displaySurface != null) {
                updatePipeline("display surface");
            } else {
                waitingSurfacesLogged = false;
            }
        }

        void rejectModify(int status, VideoProfile requested, String why) {
            event("VP receiveSessionModifyResponse status="
                + ProbeLines.modifyStatusName(status) + " req="
                + ProbeLines.videoStateFull(requested.getVideoState()) + " resp="
                + ProbeLines.videoStateFull(videoState) + " (" + why + ")");
            if (provider != null) {
                provider.receiveSessionModifyResponse(status, requested, new VideoProfile(videoState));
            }
        }

        void onLocalModify(VideoProfile from, VideoProfile to) {
            if (ended) return;
            int target = to.getVideoState();
            event("LOCAL request from=" + ProbeLines.videoStateFull(from.getVideoState())
                + " to=" + ProbeLines.videoStateFull(target));
            if (!line.video || !ProbeLines.allowedVideoState(target, line.video)) {
                event("LOCAL reject unsupported target");
                rejectModify(Connection.VideoProvider.SESSION_MODIFY_REQUEST_INVALID, to,
                    "unsupported target");
                return;
            }
            if (getState() != STATE_ACTIVE) {
                event("LOCAL reject: call not active");
                rejectModify(Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL, to,
                    "call not active");
                return;
            }
            if (localPending || remotePending) {
                event("LOCAL reject: another modification is pending");
                rejectModify(Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL, to,
                    "negotiation busy");
                return;
            }
            localPending = true;
            final int generation = ++modifyGeneration;
            final VideoProfile requested = new VideoProfile(target);
            pendingLocalReply = () -> {
                pendingLocalReply = null;
                if (ended || generation != modifyGeneration || !localPending) return;
                localPending = false;
                event("LOCAL simulated peer accepted -> "
                    + ProbeLines.videoStateFull(target));
                if (provider != null) {
                    event("VP receiveSessionModifyResponse status=SUCCESS req="
                        + ProbeLines.videoStateFull(target) + " resp="
                        + ProbeLines.videoStateFull(target));
                    provider.receiveSessionModifyResponse(
                        Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS,
                        requested, requested);
                }
                applyVideoState(target, "local modify");
            };
            Main.ui.postDelayed(pendingLocalReply, MODIFY_DELAY_MS);
        }

        String simulateRemoteRequest(int target, String why) {
            if (ended) return "通话已结束";
            if (!line.video) return "B 线路仅语音，无视频能力";
            if (!ProbeLines.allowedVideoState(target, line.video)) {
                return "不支持的目标状态 " + ProbeLines.videoStateFull(target);
            }
            if (getState() != STATE_ACTIVE) {
                return "通话未接通（state=" + Connection.stateToString(getState()) + "）";
            }
            if (localPending || remotePending) return "已有视频协商进行中";
            remotePending = true;
            remoteTarget = target;
            final int generation = ++modifyGeneration;
            VideoProfile request = new VideoProfile(target);
            pendingRemoteTimeout = () -> {
                pendingRemoteTimeout = null;
                if (ended || generation != modifyGeneration || !remotePending) return;
                remotePending = false;
                event("REMOTE timeout: no InCallUI response within " + REMOTE_TIMEOUT_MS + "ms");
            };
            Main.ui.postDelayed(pendingRemoteTimeout, REMOTE_TIMEOUT_MS);
            event("REMOTE request -> " + ProbeLines.videoStateFull(target)
                + " (" + why + "), waiting for InCallUI sendSessionModifyResponse");
            if (provider != null) provider.receiveSessionModifyRequest(request);
            return "已模拟远端请求 " + ProbeLines.videoStateFull(target) + "，等待 InCallUI 响应";
        }

        void onRemoteResponse(VideoProfile response) {
            if (ended) return;
            int result = response.getVideoState();
            event("REMOTE InCallUI response " + ProbeLines.videoStateFull(result));
            if (!remotePending) {
                event("REMOTE ignored: no pending remote request");
                return;
            }
            if (pendingRemoteTimeout != null) {
                Main.ui.removeCallbacks(pendingRemoteTimeout);
                pendingRemoteTimeout = null;
            }
            remotePending = false;
            if (!line.video || !ProbeLines.allowedVideoState(result, line.video)) {
                event("REMOTE invalid response ignored");
                return;
            }
            if (result == remoteTarget) {
                event("REMOTE accepted by InCallUI");
            } else if (result == videoState) {
                event("REMOTE rejected by InCallUI (kept "
                    + ProbeLines.videoStateFull(videoState) + ")");
            } else {
                event("REMOTE InCallUI returned other state "
                    + ProbeLines.videoStateFull(result));
            }
            applyVideoState(result, "remote response");
        }

        String directState(int state) {
            if (ended) return "通话已结束";
            if (!line.video) return "B 线路仅语音";
            if (getState() != STATE_ACTIVE) {
                return "通话未接通（state=" + Connection.stateToString(getState()) + "）";
            }
            if (localPending || remotePending) return "已有视频协商进行中";
            applyVideoState(state, "direct setVideoState (diagnostic)");
            return "已直接设置视频状态 " + ProbeLines.videoStateFull(state) + "（无会话协商）";
        }

        String command(String cmd) {
            if (cmd == null) return "缺少 cmd";
            if (ended) return "通话已结束";
            switch (cmd) {
                case "remote_upgrade":
                    return simulateRemoteRequest(VideoProfile.STATE_BIDIRECTIONAL, "cmd");
                case "remote_downgrade":
                    return simulateRemoteRequest(VideoProfile.STATE_AUDIO_ONLY, "cmd");
                case "direct_upgrade":
                    return directState(VideoProfile.STATE_BIDIRECTIONAL);
                case "direct_downgrade":
                    return directState(VideoProfile.STATE_AUDIO_ONLY);
                default:
                    return "未知命令 " + cmd
                        + "（remote_upgrade/remote_downgrade/direct_upgrade/direct_downgrade）";
            }
        }

        void answer(int requested, String why) {
            if (ended || getState() != STATE_RINGING) return;
            int chosen = requested;
            if (!line.video || !ProbeLines.allowedVideoState(chosen, line.video)) {
                if (chosen != VideoProfile.STATE_AUDIO_ONLY) {
                    event("answer video unsupported " + ProbeLines.videoStateFull(chosen)
                        + " -> AUDIO_ONLY");
                }
                chosen = VideoProfile.STATE_AUDIO_ONLY;
            }
            if (line.video) applyVideoState(chosen, "answer");
            else event("answer AUDIO_ONLY");
            activate(why);
        }

        void finish(int cause, String why) {
            if (ended) return;
            ended = true;
            Main.ui.removeCallbacks(connect);
            Main.ui.removeCallbacks(timeout);
            if (pendingLocalReply != null) {
                Main.ui.removeCallbacks(pendingLocalReply);
                pendingLocalReply = null;
            }
            if (pendingRemoteTimeout != null) {
                Main.ui.removeCallbacks(pendingRemoteTimeout);
                pendingRemoteTimeout = null;
            }
            localPending = false;
            remotePending = false;
            stopPipeline("finish");
            previewSurface = null;
            displaySurface = null;
            if (provider != null) {
                try {
                    setVideoProvider(null);
                } catch (RuntimeException ignored) {
                }
                provider = null;
            }
            live.remove(this);
            setDisconnected(new DisconnectCause(cause));
            destroy();
            destroyed = true;
            event("END " + why + " cause=" + cause + " state=" + getState());
        }

        @Override
        public void onAnswer() {
            event("onAnswer() audio default");
            if (getState() == STATE_RINGING) answer(VideoProfile.STATE_AUDIO_ONLY, "answer");
        }

        @Override
        public void onAnswer(int videoState) {
            event("onAnswer video=" + ProbeLines.videoStateFull(videoState));
            if (getState() == STATE_RINGING) answer(videoState, "answer(video)");
        }

        @Override
        public void onReject() {
            finish(DisconnectCause.REJECTED, "reject");
        }

        @Override
        public void onReject(int reason) {
            onReject();
        }

        @Override
        public void onReject(String message) {
            onReject();
        }

        @Override
        public void onAbort() {
            finish(DisconnectCause.CANCELED, "abort");
        }

        @Override
        public void onDisconnect() {
            finish(DisconnectCause.LOCAL, "disconnect");
        }

        @Override
        public void onHold() {
            if (!ended && getState() == STATE_ACTIVE) {
                setOnHold();
                stopPipeline("hold");
                event("HOLD");
            }
        }

        @Override
        public void onUnhold() {
            if (getState() == STATE_HOLDING) activate("unhold");
        }

        @Override
        public void onSilence() {
            event("silence");
        }

        @Override
        public void onPlayDtmfTone(char c) {
            event("DTMF start");
        }

        @Override
        public void onStopDtmfTone() {
            event("DTMF stop");
        }

        @Override
        public void onMuteStateChanged(boolean muted) {
            event("mute=" + muted);
        }

        @Override
        public void onCallEndpointChanged(android.telecom.CallEndpoint endpoint) {
            event("endpoint=" + endpoint.getEndpointType());
        }

        @Override
        public void onAvailableCallEndpointsChanged(List<android.telecom.CallEndpoint> endpoints) {
            List<Integer> types = new ArrayList<>();
            for (android.telecom.CallEndpoint endpoint : endpoints) {
                types.add(endpoint.getEndpointType());
            }
            event("available=" + types);
        }

        @Override
        public void onCallAudioStateChanged(android.telecom.CallAudioState state) {
            event("legacy route=" + state.getRoute() + " mute=" + state.isMuted());
        }
    }
}
