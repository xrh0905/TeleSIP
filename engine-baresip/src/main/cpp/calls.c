#include "engine.h"
#include "android_video.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static struct ts_engine *active_engine;

static void emit(const struct ts_call *s, const char *name, int code, const char *value)
{
    ts_emit(s->engine->bridge, name, s->id, code, value);
}

static struct ts_call *find_id(struct ts_engine *e, const char *id)
{
    for (unsigned i = 0; i < TS_MAX_CALLS; ++i)
        if (e->calls[i].call && !strcmp(e->calls[i].id, id)) return &e->calls[i];
    return NULL;
}

// With call == NULL this returns a free slot.
static struct ts_call *find_call(struct ts_engine *e, const struct call *call)
{
    for (unsigned i = 0; i < TS_MAX_CALLS; ++i)
        if (e->calls[i].call == call) return &e->calls[i];
    return NULL;
}

static void make_id(char id[TS_ID_SIZE])
{
    uint8_t bytes[16];
    static const char hex[] = "0123456789abcdef";
    rand_bytes(bytes, sizeof(bytes));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    size_t pos = 0;
    for (size_t i = 0; i < sizeof(bytes); ++i) {
        if (i == 4 || i == 6 || i == 8 || i == 10) id[pos++] = '-';
        id[pos++] = hex[bytes[i] >> 4];
        id[pos++] = hex[bytes[i] & 15];
    }
    id[pos] = 0;
}

static bool may_transmit(const struct ts_call *s)
{
    return s->call && s->established && s->engine->focus && !s->local_hold &&
           !s->remote_hold && !s->hold_pending && !s->recovering &&
           !s->engine->stopping;
}

static int sdp_dir_to_video_state(enum sdp_dir dir)
{
    int state = 0;
    if (dir & SDP_SENDONLY) state |= TS_VIDEO_TX;
    if (dir & SDP_RECVONLY) state |= TS_VIDEO_RX;
    return state;
}

static enum sdp_dir video_state_to_dir(int state)
{
    switch (state & 3) {
    case TS_VIDEO_TX: return SDP_SENDONLY;
    case TS_VIDEO_RX: return SDP_RECVONLY;
    case TS_VIDEO_TX | TS_VIDEO_RX: return SDP_SENDRECV;
    default: return SDP_INACTIVE;
    }
}

static int negotiated_video_state(const struct call *call)
{
    struct video *video = call_video(call);
    if (!call || !video) return 0;
    struct stream *stream = video_strm(video);
    struct sdp_media *media = stream_sdpmedia(stream);
    if (!media || sdp_media_disabled(media) || !call_has_video(call)) return 0;
    return sdp_dir_to_video_state(sdp_media_dir(media));
}

static void update_video(struct ts_call *s)
{
    if (!s->call) return;
    struct video *video = call_video(s->call);
    if (!video) return;
    bool allowed = s->established && s->engine->focus && !s->local_hold &&
                   !s->remote_hold && !s->hold_pending && !s->recovering &&
                   !s->engine->stopping && s->video_state != 0;
    if (!allowed) {
        s->video_active = false;
        video_suspend(video, true);
        return;
    }
    video_suspend(video, false);
    int err = video_update(video, call_peeruri(s->call));
    if (err) emit(s, "error", -err, "video");
    if (!s->video_active) {
        s->video_active = true;
        if (s->video_state & TS_VIDEO_RX) video_request_keyframe(video);
    }
}

void ts_calls_attach_engine(struct ts_engine *e)
{
    active_engine = e;
}

const char *ts_call_id_for_video(const struct video *video)
{
    if (!active_engine || !video) return NULL;
    for (unsigned i = 0; i < TS_MAX_CALLS; ++i) {
        struct ts_call *s = &active_engine->calls[i];
        if (s->call && call_video(s->call) == video) return s->id;
    }
    return NULL;
}

void ts_calls_video_surface(struct ts_engine *e, const char *id, int kind,
                            void *window)
{
    struct ts_call *s = find_id(e, id);
    struct video *video = s && s->call ? call_video(s->call) : NULL;
    if (!s || !s->call) {
        if (window) ANativeWindow_release(window);
        return;
    }
    // Renderers look up the current window on every frame, so a surface
    // update does not need to interrupt the camera or encoded stream.
    ts_android_window_set(id, kind, window);
    if (!video) return;
    if (!s->video_active) update_video(s);
}

static int press(struct ts_call *s, char digit)
{
    struct audio *a = call_audio(s->call);
    const struct sdp_media *m = stream_sdpmedia(audio_strm(a));
    bool rtp = sdp_media_rformat(m, telev_rtpfmt) != NULL;
    s->digit_mode = s->engine->dtmf;
    if (s->digit_mode == TS_AUTO) s->digit_mode = rtp ? TS_RTP : TS_INFO;

    int err = 0;
    if (s->digit_mode == TS_RTP)
        err = rtp ? call_send_digit(s->call, digit) : ENOTSUP;
    else if (s->digit_mode == TS_INBAND)
        err = ts_inband(a, digit);
    if (err) return err;
    s->digit_started = tmr_jiffies();
    s->digit = digit;
    return 0;
}

static int release_digit(struct ts_call *s)
{
    char digit = s->digit;
    s->digit = 0;
    if (!digit) return 0;
    if (s->digit_mode == TS_RTP) return call_send_digit(s->call, KEYCODE_REL);
    if (s->digit_mode == TS_INBAND) return ts_inband(call_audio(s->call), 0);
    uint64_t ms = tmr_jiffies() - s->digit_started;
    if (ms < 80) ms = 80;
    if (ms > 6000) ms = 6000;
    return call_send_digit_info(s->call, digit, (uint32_t)ms);
}

static void cancel_digits(struct ts_call *s)
{
    tmr_cancel(&s->digit_timer);
    s->queued = 0;
    memset(s->digit_queue, 0, sizeof(s->digit_queue));
    if (s->digit && s->call) (void)release_digit(s);
}

// Some Telecom implementations report press and release in the same tick.
// Preserve a minimum pulse and gap without shortening a real long press.
static void run_digits(void *arg)
{
    struct ts_call *s = arg;
    if (!may_transmit(s) || !s->media_ready) {
        cancel_digits(s);
        return;
    }
    while (s->queued) {
        char next = s->digit_queue[0];
        if (s->digit) {
            uint64_t elapsed = tmr_jiffies() - s->digit_started;
            if (elapsed < 80) {
                tmr_start(&s->digit_timer, 80 - elapsed, run_digits, s);
                return;
            }
            int err = release_digit(s);
            if (err) emit(s, "error", -err, "digit");
            // Keep a second press in the queue even if release was omitted.
            if (!next) {
                --s->queued;
                memmove(s->digit_queue, s->digit_queue + 1, s->queued);
                s->digit_queue[s->queued] = 0;
            }
            tmr_start(&s->digit_timer, 60, run_digits, s);
            return;
        }
        --s->queued;
        memmove(s->digit_queue, s->digit_queue + 1, s->queued);
        s->digit_queue[s->queued] = 0;
        if (!next) continue;
        int err = press(s, next);
        if (err) emit(s, "error", -err, "digit");
    }
}

static int queue_digit(struct ts_call *s, const char *value)
{
    if (*value && (value[1] || !strchr("0123456789*#ABCD", *value))) return EINVAL;
    if (!may_transmit(s) || !s->media_ready) return *value ? EAGAIN : 0;
    if (s->queued == TS_DIGIT_QUEUE) {
        cancel_digits(s);
        return ENOBUFS;
    }
    s->digit_queue[s->queued++] = *value;
    if (!tmr_isrunning(&s->digit_timer)) run_digits(s);
    return 0;
}

static void check_media(void *arg)
{
    struct ts_call *s = arg;
    if (!may_transmit(s)) return;
    if (!audio_capture_ready(call_audio(s->call))) {
        // ICE or DTLS may complete after the dialog becomes established.
        tmr_start(&s->media_check, 100, check_media, s);
        return;
    }
    if (!s->media_ready) {
        s->media_ready = true;
        emit(s, "mediaReady", 0, NULL);
    }
}

static void update_audio(struct ts_call *s)
{
    struct audio *audio = call_audio(s->call);
    enum sdp_dir dir = SDP_INACTIVE;
    if (may_transmit(s)) dir = SDP_SENDRECV;
    else if (s->engine->focus && !s->local_hold && !s->hold_pending &&
             (s->early || s->remote_hold)) dir = SDP_RECVONLY;

    tmr_cancel(&s->media_check);
    if (dir != SDP_SENDRECV) {
        s->media_ready = false;
        cancel_digits(s);
    }
    audio_mute(audio, s->muted);
    int err = audio_allow_devices(audio, dir);
    if (err) emit(s, "error", -err, "media");
    else {
        if (dir == SDP_SENDRECV) check_media(s);
        // Early media and remote hold are receive-only for the microphone.
        // Send generated silence so NAT mappings and symmetric RTP can flow.
        int keep = audio_early_keepalive(audio,
            dir == SDP_RECVONLY && (s->early || s->remote_hold));
        if (keep) emit(s, "error", -keep, "media");
    }
}

static void hold_timeout(void *arg)
{
    struct ts_call *s = arg;
    if (!s->call || !s->hold_pending) return;
    emit(s, "error", -ETIMEDOUT, "hold");
    // Do not re-enable a microphone in a dialog with an unknown hold state.
    ua_hangup(s->engine->ua, s->call, 0, NULL);
}

static void hold_response(int err, const struct sip_msg *msg, void *arg)
{
    struct ts_call *s = arg;
    if (!s->call || !s->hold_pending) return;
    tmr_cancel(&s->hold_timeout);
    bool migrated = s->recovering_resume;
    s->recovering_resume = false;
    if (err && msg && msg->scode / 100 == 2) {
        // The peer accepted our offer but its answer or the ACK failed.
        // Keep both devices gated until close. Local rollback is unsafe.
        emit(s, "error", -err, "hold");
        ua_hangup(s->engine->ua, s->call, 0, NULL);
        return;
    }
    s->hold_pending = false;
    if (!err && msg && msg->scode / 100 == 2) {
        s->local_hold = s->requested_hold;
        if (migrated) s->network_changed = false;
        emit(s, s->local_hold ? "held" : "resumed", msg->scode, NULL);
    }
    else {
        (void)call_restore_hold(s->call, s->local_hold);
        emit(s, "error", err ? -err : msg ? msg->scode : -EPROTO, "hold");
    }
    update_audio(s);
    update_video(s);
}

static int request_hold(struct ts_call *s, bool hold)
{
    if (!s->established || s->hold_pending || s->recovering) return EBUSY;
    if (hold == s->local_hold) {
        emit(s, hold ? "held" : "resumed", 0, NULL);
        return 0;
    }
    s->requested_hold = hold;
    s->hold_pending = true;
    s->recovering_resume = !hold && s->network_changed;
    update_audio(s);
    update_video(s);
    int err = !s->engine->online ? ENETDOWN : s->recovering_resume ?
        call_recover_audio(s->call, true, hold_response, s) :
        call_request_hold(s->call, hold, hold_response, s);
    if (err) {
        s->recovering_resume = false;
        s->hold_pending = false;
        update_audio(s);
        update_video(s);
    }
    else if (s->hold_pending) tmr_start(&s->hold_timeout, 35000, hold_timeout, s);
    return err;
}

static void downgrade_response(int err, const struct sip_msg *msg, void *arg)
{
    struct ts_call *s = arg;
    if (!s->call || !s->video_downgrade_pending) return;
    tmr_cancel(&s->video_down_timeout);
    s->video_downgrade_pending = false;
    bool accepted = !err && msg && msg->scode / 100 == 2;
    if (err && msg && msg->scode / 100 == 2) {
        emit(s, "error", -err, "videoDown");
        ua_hangup(s->engine->ua, s->call, 0, NULL);
        return;
    }
    if (accepted) {
        call_disable_video(s->call);
        s->video_state = 0;
        emit(s, "videoDown", 0, NULL);
    }
    else {
        int code = err ? -err : msg ? msg->scode : -EPROTO;
        (void)call_restore_video_dir(s->call, s->video_prev_dir);
        s->video_state = negotiated_video_state(s->call);
        emit(s, "videoDown", code, NULL);
    }
    update_audio(s);
    update_video(s);
}

static void video_down_timeout(void *arg)
{
    struct ts_call *s = arg;
    if (!s->call || !s->video_downgrade_pending) return;
    call_cancel_video_dir(s->call);
    s->video_downgrade_pending = false;
    s->video_state = negotiated_video_state(s->call);
    emit(s, "videoDown", -ETIMEDOUT, NULL);
    update_audio(s);
    update_video(s);
}

static int request_video_down(struct ts_call *s)
{
    if (!s->call || !s->established || !call_video(s->call)) return EINVAL;
    if (s->video_state == 0) {
        emit(s, "videoDown", 0, NULL);
        return 0;
    }
    if (s->video_downgrade_pending || s->hold_pending || s->recovering ||
        s->local_hold || s->remote_hold)
        return EBUSY;
    if (!s->engine->online) return ENETDOWN;
    enum sdp_dir adir = SDP_SENDRECV, vdir = SDP_SENDRECV;
    call_get_media_estdir(s->call, &adir, &vdir);
    s->video_prev_dir = vdir;
    s->video_downgrade_pending = true;
    struct video *video = call_video(s->call);
    if (video) video_suspend(video, true);
    s->video_active = false;
    int err = call_request_video_dir(s->call, SDP_INACTIVE,
                                     downgrade_response, s);
    if (err) {
        s->video_downgrade_pending = false;
        update_video(s);
        return err;
    }
    tmr_start(&s->video_down_timeout, 35000, video_down_timeout, s);
    return 0;
}

static void recovery_response(int err, const struct sip_msg *msg, void *arg)
{
    struct ts_call *s = arg;
    if (!s->call || !s->recovering) return;
    tmr_cancel(&s->recovery_timeout);
    s->recovering = false;
    bool accepted = msg && msg->scode / 100 == 2;
    emit(s, "recovery", err ? -err : msg ? msg->scode : -EPROTO, NULL);
    if (err && accepted) {
        // A malformed accepted answer or a lost ACK leaves no safe SDP.
        ua_hangup(s->engine->ua, s->call, 0, NULL);
        return;
    }
    if (accepted) s->network_changed = false;
    update_audio(s);
    update_video(s);
}

static void recovery_timeout(void *arg)
{
    struct ts_call *s = arg;
    if (!s->call || !s->recovering) return;
    call_cancel_recovery(s->call);
    recovery_response(ETIMEDOUT, NULL, s);
}

static void recover(struct ts_call *s)
{
    int err = !s->engine->online ? ENETDOWN :
              s->recovering || s->hold_pending ? EBUSY :
              !may_transmit(s) ? EAGAIN : 0;
    if (err) {
        emit(s, "recovery", -err, NULL);
        return;
    }
    s->recovering = true;
    update_audio(s);
    update_video(s);
    emit(s, "recovery", 0, NULL);
    err = call_recover_audio(s->call, false, recovery_response, s);
    if (err) recovery_response(err, NULL, s);
    else if (s->recovering)
        tmr_start(&s->recovery_timeout, 15000, recovery_timeout, s);
}

void ts_calls_network_changed(struct ts_engine *e)
{
    for (unsigned i = 0; i < TS_MAX_CALLS; ++i) {
        struct ts_call *s = &e->calls[i];
        if (!s->call) continue;
        s->network_changed = true;
        if (s->video_downgrade_pending) {
            call_cancel_video_dir(s->call);
            s->video_downgrade_pending = false;
            s->video_state = negotiated_video_state(s->call);
            emit(s, "videoDown", -ENETRESET, NULL);
        }
        if (s->recovering || s->recovering_resume) {
            call_cancel_recovery(s->call);
            if (s->recovering) recovery_response(ENETRESET, NULL, s);
            else hold_response(ENETRESET, NULL, s);
        }
        update_audio(s);
        update_video(s);
    }
}

static void report_flow(struct ts_call *s)
{
    const struct stream *stream = audio_strm(call_audio(s->call));
    if (!stream) {
        emit(s, "flow", -EAGAIN, NULL);
        return;
    }
    uint32_t tx, rx, reports;
    stream_flow(stream, &tx, &rx, &reports);
    char value[48];
    snprintf(value, sizeof(value), "%u,%u,%u", tx, rx, reports);
    emit(s, "flow", 0, value);
}

// Keep these indices stable. Debug stats use their bits for common formats.
static const char *const codec_names[] = {"opus", "G722", "PCMA", "PCMU"};

static int codec_index(const struct aucodec *codec)
{
    if (!codec || !codec->name) return -1;
    for (size_t i = 0; i < RE_ARRAY_SIZE(codec_names); ++i)
        if (!str_casecmp(codec->name, codec_names[i])) return (int)i;
    return -1;
}

#ifdef TS_TEST_PCM
static int common_codecs(const struct stream *stream)
{
    const struct sdp_media *media = stream_sdpmedia(stream);
    if (!media || !sdp_media_rport(media)) return 0;
    int mask = 0;
    const struct le *le;
    LIST_FOREACH(sdp_media_format_lst(media, false), le) {
        const struct sdp_format *fmt = le->data;
        if (!fmt->sup || !fmt->data || fmt->pt < 0 || fmt->pt > 127) continue;
        // Static PTs can omit rtpmap. Trust only a matched local audio codec.
        int index = codec_index(fmt->data);
        if (index >= 0 && (!fmt->name || !str_casecmp(fmt->name, codec_names[index])))
            mask |= 1 << index;
    }
    return mask;
}
#endif

#ifdef TS_TEST_PCM
static int dump_audio(struct re_printf *pf, void *arg)
{
    return audio_debug(pf, arg);
}
#endif

static void report_stats(struct ts_call *s)
{
    struct audio *audio = call_audio(s->call);
    const struct stream *stream = audio_strm(audio);
    int code = 0;
#ifdef TS_TEST_PCM
    code = common_codecs(stream);
#endif
    char value[96];
    snprintf(value, sizeof(value), "%u,%u,%u,%u,%u,%u",
             stream_metric_get_tx_n_packets(stream),
             stream_metric_get_rx_n_packets(stream),
             stream_metric_get_tx_n_bytes(stream),
             stream_metric_get_rx_n_bytes(stream),
             ts_non_silent(audio, true), ts_non_silent(audio, false));
    emit(s, "stats", code, value);
}

static void report_quality(struct ts_call *s)
{
    // The event loop owns this call until BEVENT_CALL_CLOSED. Only copy
    // numeric measurements and known codec identifiers into the JNI event.
    const struct audio *audio = call_audio(s->call);
    const struct aucodec *tx = audio_codec(audio, true);
    const struct aucodec *ac = tx ? tx : audio_codec(audio, false);
    int index = codec_index(ac);
    const char *name = index >= 0 ? codec_names[index] : "-1";
    int bandwidth_khz = -1, payload_bps = -1;
    if (tx && index >= 0 && may_transmit(s) && s->media_ready)
        audio_encoder_metrics(audio, &bandwidth_khz, &payload_bps);

    bool active = s->established && !s->hold_pending && !s->local_hold && !s->remote_hold;
    struct rtcp_quality q;
    stream_quality(active && audio ? audio_strm(audio) : NULL, &q);
    char value[128];
    snprintf(value, sizeof(value), "%s,%d,%d,%d,%d,%d,%d,%d,%d,%d",
             name, ac && ac->srate ? (int)ac->srate : -1,
             ac && ac->crate ? (int)ac->crate : -1,
             q.rx_loss_bp, q.tx_loss_bp, q.rtt_ms, q.rx_jitter_ms, q.tx_jitter_ms,
             bandwidth_khz, payload_bps);
    bool secure = s->established && !s->recovering && audio &&
                  stream_srtp_confirmed(audio_strm(audio));
    emit(s, "quality", secure ? 1 : 0, value);
}

static bool target_uri(const char *uri)
{
    if (!uri || !*uri || strlen(uri) > 1024) return false;
    return (!strncmp(uri, "sip:", 4) || !strncmp(uri, "sips:", 5)) &&
           !strpbrk(uri, " \t\r\n<>\"\\");
}

static int deflect_call(struct ts_call *s, const char *uri)
{
    if (!s->call) return ENOENT;
    if (!s->engine->online) return ENETDOWN;
    if (s->established || call_state(s->call) != CALL_STATE_INCOMING) return EBUSY;
    if (!target_uri(uri)) return EINVAL;
    // RFC 3261 call deflection: reply 302 with the new Contact target while
    // the incoming dialog is still ringing. The caller retries there.
    ua_hangupf(s->engine->ua, s->call, 302, "Moved Temporarily",
               "Contact: <%s>\r\nContent-Length: 0\r\n\r\n", uri);
    return 0;
}

static int dial(struct ts_engine *e, const struct ts_command *cmd)
{
    if (!e->online) return ENETDOWN;
    if (!*cmd->id || find_id(e, cmd->id) || !cmd->value ||
        (cmd->value[0] != '0' && cmd->value[0] != '1')) return EINVAL;
    bool video = cmd->value[0] == '1';
    const char *uri = cmd->value + 1;
    if ((strncmp(uri, "sip:", 4) && strncmp(uri, "sips:", 5)) ||
        strpbrk(uri, " \r\n\t<>\"")) return EINVAL;
    if (video && !e->video) return ENOTSUP;
    struct ts_call *s = find_call(e, NULL);
    if (!s || uag_call_count() >= TS_MAX_CALLS) return EBUSY;
    struct call *call = NULL;
    int err = ua_connect(e->ua, &call, NULL, uri,
                         video ? VIDMODE_ON : VIDMODE_OFF);
    if (err) return err;
    if (video && !call_video(call)) {
        ua_hangup(e->ua, call, 0, NULL);
        return ENOTSUP;
    }
    s->engine = e;
    s->call = call;
    str_ncpy(s->id, cmd->id, sizeof(s->id));
    s->video_state = video ? (TS_VIDEO_TX | TS_VIDEO_RX) : 0;
    return 0;
}

static int answer_call(struct ts_call *s, const char *value)
{
    char *end = NULL;
    unsigned long parsed = strtoul(value, &end, 10);
    if (!*value || !end || *end || parsed > 3) return EINVAL;
    int state = (int)parsed;
    bool offered = call_video(s->call) && call_has_video(s->call);
    if (!s->engine->video || !offered) state = 0;
    if (state == 0) {
        int err = ua_answer(s->engine->ua, s->call, VIDMODE_OFF);
        if (!err) s->video_state = 0;
        return err;
    }
    enum sdp_dir adir = SDP_SENDRECV, oldv = SDP_INACTIVE;
    call_get_media_estdir(s->call, &adir, &oldv);
    enum sdp_dir vdir = video_state_to_dir(state);
    call_set_media_estdir(s->call, adir, vdir);
    call_set_video_ldir(s->call, vdir);
    int err = ua_answer(s->engine->ua, s->call, VIDMODE_ON);
    if (!err) s->video_state = negotiated_video_state(s->call);
    return err;
}

int ts_call_command(struct ts_engine *e, const struct ts_command *cmd)
{
    bool enable = !strcmp(cmd->value, "1");
    if (!strcmp(cmd->name, "focus")) {
        e->focus = enable;
        for (unsigned i = 0; i < TS_MAX_CALLS; ++i) {
            if (!e->calls[i].call) continue;
            update_audio(&e->calls[i]);
            update_video(&e->calls[i]);
        }
        if (!enable) ts_emit(e->bridge, "focusReleased", cmd->id, 0, NULL);
        return 0;
    }
    if (!strcmp(cmd->name, "dial")) return dial(e, cmd);
    struct ts_call *s = find_id(e, cmd->id);
    if (!strcmp(cmd->name, "recover")) {
        if (s) recover(s);
        else ts_emit(e->bridge, "recovery", cmd->id, -ENOENT, NULL);
        return 0;
    }
    if (!strcmp(cmd->name, "flow")) {
        if (s) report_flow(s);
        else ts_emit(e->bridge, "flow", cmd->id, -ENOENT, NULL);
        return 0;
    }
    if (!s) return ENOENT;

#ifdef TS_TEST_PCM
    if (!strcmp(cmd->name, "diag")) {
        char *text = NULL;
        if (!re_sdprintf(&text, "%H", dump_audio, call_audio(s->call)))
            emit(s, "audioDebug", 0, text);
        mem_deref(text);
        return 0;
    }
#endif
    if (!strcmp(cmd->name, "answer")) return answer_call(s, cmd->value);
    if (!strcmp(cmd->name, "deflect")) return deflect_call(s, cmd->value);
    if (!strcmp(cmd->name, "hold")) return request_hold(s, enable);
    if (!strcmp(cmd->name, "videoDown")) return request_video_down(s);
    if (!strcmp(cmd->name, "digit")) return queue_digit(s, cmd->value);
    if (!strcmp(cmd->name, "reject")) {
        unsigned long code = strtoul(cmd->value, NULL, 10);
        if (code < 400 || code > 699) code = 486;
        const char *reason = code == 603 ? "Decline" : code == 480 ?
            "Temporarily Unavailable" : "Busy Here";
        ua_hangup(e->ua, s->call, (uint16_t)code, reason);
    }
    else if (!strcmp(cmd->name, "hangup")) {
        cancel_digits(s);
        ua_hangup(e->ua, s->call, 0, NULL);
    }
    else if (!strcmp(cmd->name, "mute")) {
        s->muted = enable;
        audio_mute(call_audio(s->call), enable);
    }
    else if (!strcmp(cmd->name, "stats")) report_stats(s);
    else if (!strcmp(cmd->name, "quality")) report_quality(s);
    else return ENOTSUP;
    return 0;
}

static void incoming_invite(struct ts_engine *e, const struct sip_msg *msg)
{
    if (!msg) return;
    if (!e->standby || !e->registered || uag_find_msg(msg) != e->ua)
        (void)sip_treply(NULL, uag_sip(), msg, 480, "Temporarily Unavailable");
    else if (!find_call(e, NULL) || uag_call_count() >= TS_MAX_CALLS)
        (void)sip_treply(NULL, uag_sip(), msg, 486, "Busy Here");
    else
        // Create a ringing dialog only. 200 OK must wait for Telecom answer.
        (void)ua_accept(e->ua, msg);
}

enum { FROM_URI_BYTES = 1024, FROM_NAME_CHARS = 80 };

// Privacy may be repeated and one field may contain multiple directives.
static bool hide_identity(const struct sip_hdr *hdr, const struct sip_msg *msg, void *arg)
{
    (void)msg;
    (void)arg;
    struct pl token = {hdr->val.p, 0};
    for (size_t i = 0; i <= hdr->val.l; ++i) {
        if (i < hdr->val.l && !strchr(";, \t\r\n\"", hdr->val.p[i])) {
            ++token.l;
            continue;
        }
        if (token.l && (!pl_strcasecmp(&token, "id") || !pl_strcasecmp(&token, "user") ||
                        !pl_strcasecmp(&token, "header") || !pl_strcasecmp(&token, "full") ||
                        !pl_strcasecmp(&token, "name") || !pl_strcasecmp(&token, "uri")))
            return true;
        if (i < hdr->val.l) token.p = hdr->val.p + i + 1;
        token.l = 0;
    }
    return false;
}

static bool restricted_caller(const struct sip_msg *msg)
{
    if (!msg || sip_msg_hdr_count(msg, SIP_HDR_FROM) != 1 ||
        sip_msg_hdr_apply(msg, true, SIP_HDR_PRIVACY, hide_identity, NULL))
        return true;

    const struct sip_taddr *from = &msg->from;
    if (!pl_isset(&from->auri) || from->auri.l > FROM_URI_BYTES) return true;
    for (size_t i = 0; i < from->auri.l; ++i) {
        unsigned char c = (unsigned char)from->auri.p[i];
        if (c <= 0x20 || c == 0x7f) return true;
    }
    if (!pl_strcasecmp(&from->uri.host, "anonymous.invalid") ||
        !pl_strcasecmp(&from->uri.host, "anonymous.invalid.")) return true;

    // SIP userinfo may contain percent-encoded unreserved characters.
    char user[64] = "";
    if (pl_isset(&from->uri.user) && from->uri.user.l < sizeof(user))
        re_snprintf(user, sizeof(user), "%H", uri_user_unescape, &from->uri.user);
    return !str_casecmp(user, "anonymous") || !str_casecmp(user, "restricted") ||
           !str_casecmp(user, "withheld");
}

static size_t display_name(const struct sip_taddr *from, char *out)
{
    // Use the whole From prefix. The stack's dname can omit the first
    // words of an unquoted name and strips outer quotes before unescaping.
    if (!from->val.p || !from->auri.p || from->auri.p <= from->val.p ||
        from->auri.p[-1] != '<') return 0;
    const unsigned char *p = (const unsigned char *)from->val.p;
    const unsigned char *end = (const unsigned char *)from->auri.p - 1;
    while (p < end && *p <= ' ') ++p;
    while (end > p && end[-1] <= ' ') --end;
    bool quoted = p < end && *p == '"';
    if (quoted) {
        if (end - p < 2 || end[-1] != '"') return 0;
        ++p;
        --end;
    }

    size_t used = 0;
    for (unsigned chars = 0; p < end && chars < FROM_NAME_CHARS; ) {
        if (quoted && *p == '\\') {
            if (++p == end) return 0;
        }
        else if (*p == '"' || (!quoted && (*p == '<' || *p == '>'))) return 0;

        // Decode a single scalar to reject malformed UTF-8 and truncate
        // without cutting a multibyte character in half.
        const unsigned char *start = p;
        uint32_t cp = *p++;
        if (cp >= 0x80) {
            if (cp < 0xc2 || cp > 0xf4) return 0;
            unsigned extra = cp < 0xe0 ? 1 : cp < 0xf0 ? 2 : 3;
            cp &= 0x3f >> extra;
            for (unsigned j = 0; j < extra; ++j) {
                if (p == end || (*p & 0xc0) != 0x80) return 0;
                cp = (cp << 6) | (*p++ & 0x3f);
            }
            if ((extra == 2 && cp < 0x800) || (extra == 3 && cp < 0x10000) ||
                (cp >= 0xd800 && cp <= 0xdfff) || cp > 0x10ffff) return 0;
        }
        if (cp <= 0x20 || (cp >= 0x7f && cp <= 0x9f) ||
            cp == 0x061c || cp == 0x200b || cp == 0x200e || cp == 0x200f ||
            (cp >= 0x2028 && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069) ||
            cp == 0xfeff || cp == 0xfffd) {
            if (!used || out[used - 1] == ' ') continue;
            out[used++] = ' ';
        }
        else {
            memcpy(out + used, start, (size_t)(p - start));
            used += (size_t)(p - start);
        }
        ++chars;
    }
    return used && out[used - 1] == ' ' ? used - 1 : used;
}

static void report_incoming(struct ts_call *s)
{
    // Borrow the original INVITE while the dialog is ringing. This also
    // covers delayed ICE/STUN completion and two simultaneous callers.
    const struct sip_msg *msg = call_initial_invite(s->call);
    bool offered = call_video(s->call) && call_has_video(s->call);
    s->video_offer = offered;
    int flags = offered ? 2 : 0;
    if (restricted_caller(msg)) {
        emit(s, "incoming", flags | 1, NULL);
        return;
    }
    char value[FROM_URI_BYTES + 1 + 4 * FROM_NAME_CHARS + 1];
    size_t size = msg->from.auri.l;
    memcpy(value, msg->from.auri.p, size);
    size_t name = display_name(&msg->from, value + size + 1);
    if (name) {
        value[size++] = '\n';
        size += name;
    }
    value[size] = '\0';
    emit(s, "incoming", flags, value);
}

static void clear_call(struct ts_call *s)
{
    if (s->call) {
        audio_early_keepalive(call_audio(s->call), false);
        struct video *video = call_video(s->call);
        if (video) video_stop(video);
    }
    if (s->id[0]) ts_android_window_clear(s->id);
    tmr_cancel(&s->recovery_timeout);
    tmr_cancel(&s->digit_timer);
    tmr_cancel(&s->media_check);
    tmr_cancel(&s->hold_timeout);
    tmr_cancel(&s->video_down_timeout);
    memset(s, 0, sizeof(*s));
}

void ts_call_event(struct ts_engine *e, enum bevent_ev ev, struct bevent *event)
{
    if (ev == BEVENT_SIPSESS_CONN) {
        incoming_invite(e, bevent_get_msg(event));
        return;
    }
    struct call *call = bevent_get_call(event);
    if (!call) return;
    struct ts_call *s = find_call(e, call);
    if (ev == BEVENT_CALL_INCOMING && !s) {
        s = find_call(e, NULL);
        if (!s) return;
        s->engine = e;
        s->call = call;
        make_id(s->id);
        report_incoming(s);
        return;
    }
    if (!s) return;
    switch (ev) {
    case BEVENT_CALL_RINGING:
        emit(s, "ringing", 180, NULL);
        break;
    case BEVENT_CALL_PROGRESS:
        s->early = true;
        emit(s, "progress", 183, NULL);
        update_audio(s);
        update_video(s);
        break;
    case BEVENT_CALL_ESTABLISHED: {
        s->early = false;
        s->established = true;
        int state = negotiated_video_state(s->call);
        if (state == 0 && call_video(s->call)) call_disable_video(s->call);
        s->video_state = state;
        emit(s, "established", 200, NULL);
        emit(s, "video", state, NULL);
        update_audio(s);
        update_video(s);
        break;
    }
    case BEVENT_CALL_REMOTE_SDP: {
        const char *kind = bevent_get_text(event);
        if (s->established && kind && !strcmp(kind, "offer")) {
            const struct sdp_media *am =
                stream_sdpmedia(audio_strm(call_audio(s->call)));
            enum sdp_dir ardir = am ? sdp_media_rdir(am) : SDP_SENDRECV;
            bool audio_held = ardir == SDP_RECVONLY || ardir == SDP_INACTIVE;
            int state = negotiated_video_state(s->call);
            if (!s->video_downgrade_pending && !audio_held &&
                s->video_state != 0 && state == 0) {
                if (call_video(s->call)) call_disable_video(s->call);
                s->video_state = 0;
                emit(s, "remoteVideoDown", 0, NULL);
                update_audio(s);
                update_video(s);
            }
        }
        break;
    }
    case BEVENT_CALL_HOLD:
    case BEVENT_CALL_RESUME:
        s->remote_hold = ev == BEVENT_CALL_HOLD;
        emit(s, s->remote_hold ? "remoteHeld" : "remoteResumed", 0, NULL);
        update_audio(s);
        update_video(s);
        break;
    case BEVENT_CALL_DTMF_START:
        emit(s, "dtmf", 0, bevent_get_text(event));
        break;
    case BEVENT_CALL_DTMF_END:
        emit(s, "dtmf", 0, NULL);
        break;
    case BEVENT_AUDIO_ERROR:
        emit(s, "error", -EIO, "media");
        break;
    case BEVENT_CALL_CLOSED:
        if (s->video_downgrade_pending) {
            tmr_cancel(&s->video_down_timeout);
            s->video_downgrade_pending = false;
            emit(s, "videoDown", -ECANCELED, NULL);
        }
        if (s->recovering) emit(s, "recovery", -ECANCELED, NULL);
        emit(s, "closed", call_scode(call), NULL);
        clear_call(s);
        break;
    default:
        break;
    }
}

void ts_calls_close(struct ts_engine *e)
{
    for (unsigned i = 0; i < TS_MAX_CALLS; ++i) {
        struct ts_call *s = &e->calls[i];
        if (!s->call) continue;
        cancel_digits(s);
        ua_hangup(e->ua, s->call, 0, NULL);
        if (s->call) clear_call(s);
    }
}
