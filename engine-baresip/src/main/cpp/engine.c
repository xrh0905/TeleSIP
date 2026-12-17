#include "engine.h"
#include "android_video.h"

#include <errno.h>
#define DEBUG_MODULE "telesip"
#define DEBUG_LEVEL 0
#include <re_dbg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

// Configuration is assembled in memory. Only the trust anchors are read
// from disk. In particular, credentials never enter a URI or a config file.
static const char config[] =
    "call_hold_other_calls no\n"
    "call_accept no\n"
    "call_max_calls 2\n"
    "sip_verify_server yes\n"
    "filter_registrar udp,tcp,tls\n"
    "audio_player aaudio,default\n"
    "audio_source aaudio,default\n"
    "ausrc_channels 1\n"
    "auplay_channels 1\n"
    "opus_stereo no\n"
    "opus_sprop_stereo no\n"
    "opus_application voip\n"
    "opus_complexity 5\n"
    "opus_inbandfec yes\n"
    "audio_buffer 60-220\n"
    "audio_telev_multirate yes\n"
    "audio_jitter_buffer_type adaptive\n"
    "video_source android,nil\n"
    "video_display android,nil\n"
    "video_size 640x360\n"
    "video_fps 15\n"
    "video_bitrate 600000\n"
    "video_fullscreen no\n"
    "videnc_format yuv420p\n"
    "avcodec_h264enc libx264\n"
    "avcodec_h264dec h264\n"
    "avcodec_profile_level_id 42e01f\n"
    "dns_getaddrinfo yes\n";

static const char *option(char **options, const char *key)
{
    size_t n = strlen(key);
    for (size_t i = 0; options[i]; ++i) {
        if (strncmp(options[i], key, n) == 0 && options[i][n] == '=')
            return options[i] + n + 1;
    }
    return "";
}

static int configure(char **options)
{
    for (size_t i = 0; options[i]; ++i) {
        if (strpbrk(options[i], "\r\n")) return EINVAL;
    }
    int err = conf_configure_buf((const uint8_t *)config, sizeof(config) - 1);
    if (err) return err;
    struct config_sip *sip = &conf_config()->sip;
    const char *transport = option(options, "transport");
    const char *ca = option(options, "caFile");
    bool automatic = !*transport || !strcmp(transport, "auto");
    if (automatic || !strcmp(transport, "udp")) sip->transp = SIP_TRANSP_UDP;
    else if (!strcmp(transport, "tcp")) sip->transp = SIP_TRANSP_TCP;
    else if (!strcmp(transport, "tls")) sip->transp = SIP_TRANSP_TLS;
    else return EINVAL;

    // A fixed transport restricts both registration and dialog requests.
    // Never silently fall back to plain SIP if TLS verification fails.
    sip->transports = automatic ? (1u << SIP_TRANSP_UDP) |
        (1u << SIP_TRANSP_TCP) | (1u << SIP_TRANSP_TLS) : 1u << sip->transp;
    sip->verify_server = true;
    if (!*ca && ((sip->transports & (1u << SIP_TRANSP_TLS)) ||
        !strncmp(option(options, "stunServer"), "turns:", 6))) return EACCES;
    if (strlen(ca) >= sizeof(sip->cafile)) return ENAMETOOLONG;
    str_ncpy(sip->cafile, ca, sizeof(sip->cafile));
    return 0;
}

static int load_modules(struct ts_engine *e)
{
    const char *const modules[] = {
        "aaudio", "g711", "libg722", "opus", "avcodec", "vp8",
        "auconv", "auresamp", "srtp", "dtls_srtp", "ice", "stun", "turn"
    };
    for (size_t i = 0; i < RE_ARRAY_SIZE(modules); ++i) {
        int err = module_load(".", modules[i]);
        if (err) return err;
    }
    int err = ts_android_video_register();
    if (err) return err;
    // The module maintains SUBSCRIBE dialogs. The authenticated NOTIFY
    // handler lives in the UA and stays enabled in passive-only mode.
    return e->use_mwi && !e->passive_mwi ? module_load(".", "mwi") : 0;
}

static int set_audio_codecs(struct account *account, const char *names)
{
    // Baresip assumes 8000/1 for a bare name. Its account syntax uses
    // PCM rate/channels, distinct from the SDP clock and packet channels
    // (G722: 16000/1 vs 8000/1, mono Opus: 48000/1 vs 48000/2).
    const struct list *available = baresip_aucodecl();
    const struct aucodec *ordered[4];
    char input[32], qualified[96];
    size_t count = 0, used = 0;
    if (!*names || strlen(names) >= sizeof(input)) return EINVAL;
    str_ncpy(input, names, sizeof(input));
    char *cursor = input, *name;
    while ((name = strsep(&cursor, ",")) != NULL) {
        if (!*name || count == RE_ARRAY_SIZE(ordered)) return EINVAL;
        const struct aucodec *codec = aucodec_find(available, name, 0, 0);
        if (!codec) return ENOTSUP;
        for (size_t i = 0; i < count; ++i)
            if (ordered[i] == codec) return EINVAL;
        int n = snprintf(qualified + used, sizeof(qualified) - used, "%s%s/%u/%u",
                         count ? "," : "", codec->name,
                         (unsigned)codec->srate, (unsigned)codec->ch);
        if (n < 0 || (size_t)n >= sizeof(qualified) - used) return EOVERFLOW;
        used += (size_t)n;
        ordered[count++] = codec;
    }

    // The account parser silently drops unknown formats, and an empty
    // result falls back to every registered codec, including disabled ones.
    int err = account_set_audio_codecs(account, qualified);
    if (err) return err;
    const struct list *selected = account_aucodecl(account);
    if (selected == available) return ENOTSUP;
    const struct le *entry = list_head(selected);
    for (size_t i = 0; i < count; ++i) {
        if (!entry || entry->data != ordered[i]) return ENOTSUP;
        entry = entry->next;
    }
    return entry ? ENOTSUP : 0;
}

static int set_video_codecs(struct account *a, bool enabled)
{
    const struct list *available = baresip_vidcodecl();
    if (!enabled) {
        // An empty parameter disables video on the account. Passing NULL
        // would only clear the list and leave videoen set.
        int err = account_set_video_codecs(a, "");
        if (err) return err;
        return account_vidcodecl(a) == NULL ? 0 : ENOTSUP;
    }
    if (!vidcodec_find(available, "H264", NULL) ||
        !vidcodec_find(available, "VP8", NULL))
        return ENOTSUP;
    int err = account_set_video_codecs(a, "H264,VP8");
    if (err) return err;
    const struct list *selected = account_vidcodecl(a);
    if (!selected || selected == available) return ENOTSUP;
    bool h264 = false, vp8 = false;
    const struct le *le;
    LIST_FOREACH(selected, le) {
        const struct vidcodec *vc = le->data;
        if (!vc || !vc->name) continue;
        if (!str_casecmp(vc->name, "H264")) h264 = true;
        else if (!str_casecmp(vc->name, "VP8")) vp8 = true;
    }
    return h264 && vp8 ? 0 : ENOTSUP;
}

static int set_route(struct account *a, const char *uri, unsigned index)
{
    if (!*uri) return 0;
    if ((strncmp(uri, "sip:", 4) && strncmp(uri, "sips:", 5)) ||
        strpbrk(uri, "\t <>,\"")) return EINVAL;
    char *copy = strdup(uri);
    if (!copy) return ENOMEM;
    // sip_dialog_alloc appends its own loose routing parameter.
    char *param = strchr(copy, ';');
    while (param && *param) {
        if (!strncasecmp(param, ";lr", 3) && (!param[3] || param[3] == ';')) {
            memmove(param, param + 3, strlen(param + 3) + 1);
            continue;
        }
        param = strchr(param + 1, ';');
    }
    int err = account_set_outbound(a, copy, index);
    free(copy);
    return err;
}

static int set_nat(struct account *a, char **options)
{
    const char *nat = option(options, "nat");
    if (!*nat || !strcmp(nat, "none")) return 0;
    int err = account_set_medianat(a, nat);
    if (err) return err;
    const char *server = option(options, "stunServer");
    if (!*server) return !strcmp(nat, "ice") ? 0 : EINVAL;
    if (!strncmp(server, "turns:", 6) && !strchr(server, '?')) {
        char *uri = NULL;
        err = re_sdprintf(&uri, "%s?transport=tcp", server);
        if (!err) err = account_set_stun_uri(a, uri);
        mem_deref(uri);
    }
    else err = account_set_stun_uri(a, server);
    const char *user = option(options, "stunUser");
    const char *pass = option(options, "stunPassword");
    if (!err && *user) err = account_set_stun_user(a, user);
    if (!err && *pass) err = account_set_stun_pass(a, pass);
    return err;
}

// libre adds the surrounding quotes to From for REGISTER and INVITE.
// Escape quoted-pairs here. The account URI and Digest identity stay unchanged.
static int set_display_name(struct account *a, const char *name)
{
    if (!*name) return 0;
    if (strlen(name) > 512) return EINVAL;  // 128 Unicode code points
    char escaped[2 * 512 + 1];
    char *out = escaped;
    for (const char *p = name; *p; ++p) {
        if ((unsigned char)*p < 0x20 || *p == 0x7f) return EINVAL;
        if (*p == '"' || *p == '\\') *out++ = '\\';
        *out++ = *p;
    }
    *out = '\0';
    return account_set_display_name(a, escaped);
}

static void route_handler(bool ack, unsigned flags, void *arg)
{
    struct ts_engine *e = arg;
    ts_emit(e->bridge, ack ? "ackRoute" : "byeRoute", NULL, (int)flags, NULL);
}

static int create_account(struct ts_engine *e, char **options)
{
    const char *server = option(options, "server");
    const char *user = option(options, "username");
    const char *port = option(options, "port");
    const char *transport = option(options, "transport");
    const char *mailbox = option(options, "mwiTarget");
    const char *auth = option(options, "authId");
    const char *encryption = option(options, "encryption");
    const char *dtmf = option(options, "dtmf");
    const char *codecs = option(options, "codecs");
    const char *video = option(options, "video");
    bool video_enabled = true;
    if (*video) {
        if (!strcmp(video, "true")) video_enabled = true;
        else if (!strcmp(video, "false")) video_enabled = false;
        else return EINVAL;
    }
    e->video = video_enabled;
    const char *user_chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
                             "0123456789!~*'()+._-";
    if (!*user || !*server || strpbrk(server, "@; <>\t\"?/") ||
        user[strspn(user, user_chars)] || mailbox[strspn(mailbox, user_chars)] ||
        port[strspn(port, "0123456789")]) return EINVAL;
    if (!strcmp(dtmf, "rtp")) e->dtmf = TS_RTP;
    else if (!strcmp(dtmf, "info")) e->dtmf = TS_INFO;
    else if (!strcmp(dtmf, "inband")) e->dtmf = TS_INBAND;
    else if (*dtmf && strcmp(dtmf, "auto")) return EINVAL;

    bool bracket = *server != '[' && strchr(server, ':');
    bool fixed = *transport && strcmp(transport, "auto");
    char *aor = NULL;
    int err = re_sdprintf(&aor, "<sip:%s@%s%s%s%s%s%s%s>"
        ";regint=300;sipnat=rport%s%s",
        user, bracket ? "[" : "", server, bracket ? "]" : "",
        *port ? ":" : "", port, fixed ? ";transport=" : "", fixed ? transport : "",
        *mailbox ? ";extra=" : "", mailbox);
    if (!err) err = ua_alloc(&e->ua, aor);
    mem_deref(aor);
    if (err) return err;

    struct account *a = ua_account(e->ua);
    account_set_check_origin(a, true);
    account_set_sip_autoanswer(a, false);
    account_set_sip_autoredirect(a, false);
    err = set_display_name(a, option(options, "displayName"));
    if (!err) err = account_set_auth_user(a, *auth ? auth : user);
    if (!err) err = account_set_auth_pass(a, option(options, "password"));
    if (!err) err = set_route(a, option(options, "proxy"), 0);
    if (!err) err = set_route(a, option(options, "route"), 1);
    const char *proxy = option(options, "proxy");
    // Keep global CA checks enabled for every other SIP hop and for TURN.
    bool allow_tls_errors = !strcmp(transport, "tls") &&
                            !strcmp(option(options, "ignoreTlsErrors"), "true");
    if (!err) err = sip_set_outbound_hop(uag_sip(), *proxy ? proxy : account_aor(a),
                                         *proxy != 0, allow_tls_errors, route_handler, e);
    if (!err) err = account_set_mwi(a, e->use_mwi);
    if (!err) err = account_set_call_transfer(a, false);
    if (!err) err = account_set_dtmfmode(a, DTMFMODE_RTP_EVENT);
    if (!err) err = set_nat(a, options);
    if (!err && *encryption && strcmp(encryption, "none"))
        err = account_set_mediaenc(a, encryption);
    if (!err) err = set_audio_codecs(a, codecs);
    if (!err) err = set_video_codecs(a, video_enabled);
    if (!err) err = ua_update_account(e->ua);
    if (!err && !strcmp(option(options, "nat"), "ice"))
        ua_add_extension(e->ua, "ice");
    return err;
}

// Android supplies the default network's current interface, local addresses
// and DNS servers. Ignore secondary networks, VPN underlays and loopback.
static int set_network(struct ts_engine *e, const char *value)
{
    struct network *net = baresip_network();
    struct dnsc *dns = net_dnsc(net);
    e->online = false;
    dnsc_cache_flush(dns);
    int err = net_flush_addresses(net);
    if (err || !*value) return err;

    char *copy = strdup(value);
    if (!copy) return ENOMEM;
    char *cursor = copy;
    char *iface = strsep(&cursor, "|");
    char *addresses = strsep(&cursor, "|");
    char *ip;
    unsigned added = 0;
    while ((ip = strsep(&addresses, ",")) != NULL) {
        if (!*ip) continue;
        struct sa addr;
        err = sa_set_str(&addr, ip, 0);
        if (!err) err = net_add_address_ifname(net, &addr, iface);
        if (err) goto out;
        ++added;
    }
    struct sa ns[NET_MAX_NS];
    size_t count = 0;
    while (count < NET_MAX_NS && (ip = strsep(&cursor, ",")) != NULL) {
        if (!*ip) continue;
        if (!sa_set_str(&ns[count], ip, 53)) ++count;
    }
    err = net_use_nameserver(net, ns, count);
    if (!err) e->online = added > 0;
out:
    free(copy);
    return err;
}

static void stop_failed_registration(void *arg)
{
    struct ts_engine *e = arg;
    if (e->failed && !e->stopping) ua_stop_register(e->ua);
}

static void registration_failure(struct ts_engine *e, int code, unsigned retry)
{
    if (e->failed || e->stopping || !e->standby) return;
    e->registered = false;
    e->failed = true;
    // Leave the current REGISTER callback before destroying its client.
    // Kotlin alone schedules failed retries. Normal refresh stays in libre.
    tmr_start(&e->failure_timer, 0, stop_failed_registration, e);
    char delay[16] = "";
    if (retry) snprintf(delay, sizeof(delay), "%u", retry);
    ts_emit(e->bridge, "failed", NULL, code, delay);
}

static void register_if_needed(struct ts_engine *e)
{
    if (!e->online || !e->standby || e->failed || e->stopping) return;
    int err = ua_register(e->ua);
    if (err) registration_failure(e, -err, 0);
}

static void event_handler(enum bevent_ev ev, struct bevent *event, void *arg)
{
    struct ts_engine *e = arg;
    if (e->stopping && ev != BEVENT_CALL_CLOSED) return;
    const char *text = bevent_get_text(event);
    int code = 0;
    unsigned seconds = 0;
    switch (ev) {
    case BEVENT_REGISTERING:
        ts_emit(e->bridge, "registering", NULL, 0, NULL);
        break;
    case BEVENT_REGISTER_OK:
        if (!e->standby || e->failed) return;
        if (text) sscanf(text, "%d %u", &code, &seconds);
        if (!seconds) return;
        e->registered = true;
        ts_emit(e->bridge, "registered", NULL, (int)seconds, NULL);
        break;
    case BEVENT_REGISTER_FAIL:
        // Immediate errors are returned by ua_register, asynchronous ones
        // include the status and the optional parsed Retry-After delay.
        if (text && sscanf(text, "%d %u", &code, &seconds) == 2)
            registration_failure(e, code, seconds);
        break;
    case BEVENT_MWI_NOTIFY:
    case BEVENT_MWI_PUSH:
        if (e->standby && e->registered && e->use_mwi && text && *text)
            ts_emit(e->bridge, ev == BEVENT_MWI_PUSH ? "mwiPush" : "mwi",
                    NULL, 0, text);
        break;
    case BEVENT_MWI_CLOSED:
        if (e->standby && e->use_mwi)
            ts_emit(e->bridge, "mwiClosed", NULL, text ? atoi(text) : -ECANCELED, NULL);
        break;
    default:
        ts_call_event(e, ev, event);
    }
}

static void exit_handler(void *arg)
{
    (void)arg;
    re_cancel();
}

// A call may already be gone when the BYE transaction finishes. Do not
// retain a session pointer or send SIP headers to the application.
static void bye_handler(bool started, int code, void *arg)
{
    struct ts_engine *e = arg;
    if (started) ++e->pending_byes;
    else if (e->pending_byes) --e->pending_byes;
    ts_emit(e->bridge, started ? "byeSent" : "byeResult", NULL, code, NULL);
}

static void force_stop(void *arg)
{
    struct ts_engine *e = arg;
    while (e->pending_byes) bye_handler(false, -ETIMEDOUT, e);
    sipsess_set_bye_handler(uag_sipsess_sock(), NULL, NULL);
    ua_stop_all(true);
    re_cancel();
}

static int process_command(struct ts_engine *e, const struct ts_command *cmd)
{
    if (!strcmp(cmd->name, "stop")) {
        e->stopping = true;
        tmr_cancel(&e->failure_timer);
        ts_calls_close(e);
        tmr_start(&e->stop_timer, e->pending_byes ? 6000 : 1800, force_stop, e);
        ua_stop_all(false);
    }
    else if (!strcmp(cmd->name, "unregister")) {
        tmr_cancel(&e->failure_timer);
        e->standby = e->registered = false;
        ua_stop_register(e->ua);
    }
    else if (!strcmp(cmd->name, "retry")) {
        tmr_cancel(&e->failure_timer);
        if (e->failed) ua_stop_register(e->ua);
        e->standby = true;
        e->failed = false;
        register_if_needed(e);
    }
    else if (!strcmp(cmd->name, "surface")) {
        int kind = !strcmp(cmd->value, "0") ? TS_SURFACE_DISPLAY :
                   !strcmp(cmd->value, "1") ? TS_SURFACE_PREVIEW : -1;
        if (kind < 0) return EINVAL;
        bool present = false;
        ANativeWindow *window = ts_surface_store_take(cmd->id, kind, &present);
        if (!present) {
            if (window) ANativeWindow_release(window);
            return 0;
        }
        ts_calls_video_surface(e, cmd->id, kind, window);
    }
    else if (!strcmp(cmd->name, "network")) {
        e->registered = false;
        ts_calls_network_changed(e);
        ua_stop_register(e->ua);
        int err = set_network(e, cmd->value);
        // The stock re-INVITE only changes the session address. Recover
        // each eligible dialog explicitly after installing new transports.
        if (!err) err = uag_reset_transp(false, false);
        if (err) {
            registration_failure(e, -err, 0);
            return err;
        }
        register_if_needed(e);
    }
    else return ts_call_command(e, cmd);
    return 0;
}

static void read_commands(int flags, void *arg)
{
    struct ts_engine *e = arg;
    (void)flags;
    struct ts_command *head = ts_take_commands(e->bridge);
    for (struct ts_command *cmd = head; cmd && !e->stopping; cmd = cmd->next) {
        int err = process_command(e, cmd);
        if (err) ts_emit(e->bridge, "error", cmd->id, -err, cmd->name);
    }
    ts_commands_free(head);
}

int ts_run(struct ts_bridge *bridge, int wake_fd, const char *dir, char **options)
{
    struct ts_engine e = {
        .bridge = bridge,
        .standby = true,
        .use_mwi = !strcmp(option(options, "mwi"), "true"),
        .passive_mwi = !strcmp(option(options, "mwiPassive"), "true")
    };
    struct re_fhs *listener = NULL;
    int err = libre_init();
    if (err) return err;
    dbg_init(DBG_EMERG, DBG_NONE);
    log_enable_stdout(false);
    log_level_set(LEVEL_ERROR);
    err = conf_path_set(dir);
    if (!err) err = configure(options);
    if (err) goto close_config;

    err = re_thread_async_init(4);
    if (err) goto close_config;
    err = baresip_init(conf_config());
    if (!err) err = set_network(&e, option(options, "network"));
    if (!err) err = ua_init("TeleSIP", true, true, true);
    if (err) goto close_engine;
    uag_set_exit_handler(exit_handler, &e);
    sipsess_set_bye_handler(uag_sipsess_sock(), bye_handler, &e);
    uag_enable_sip_trace(false);
    err = bevent_register(event_handler, &e);
    if (!err) err = load_modules(&e);
    if (err) goto close_ua;
    ts_filter_open();
    err = create_account(&e, options);
    ts_clear_options(options);
    if (!err) err = fd_listen(&listener, wake_fd, FD_READ, read_commands, &e);
    if (!err) {
        ts_calls_attach_engine(&e);
        ts_emit(bridge, "ready", NULL, 0, NULL);
        if (e.use_mwi && account_mwi(ua_account(e.ua)))
            ts_emit(bridge, "mwiEnabled", NULL, e.passive_mwi ? 1 : 0, NULL);
        register_if_needed(&e);
        err = re_main(NULL);
    }

    fd_close(listener);
    tmr_cancel(&e.failure_timer);
    tmr_cancel(&e.stop_timer);
    if (!e.stopping) {
        e.stopping = true;
        ts_calls_close(&e);
    }
    ts_filter_close();
close_ua:
    if (err) ua_stop_all(true);
    sipsess_set_bye_handler(uag_sipsess_sock(), NULL, NULL);
    bevent_unregister(event_handler);
    uag_set_exit_handler(NULL, NULL);
    ua_close();
    module_app_unload();
    ts_android_video_unregister();
    ts_surface_store_clear();
close_engine:
    baresip_close();
    mod_close();
    re_thread_async_close();
close_config:
    ts_calls_attach_engine(NULL);
    ts_surface_store_clear();
    conf_close();
    libre_close();
    return err;
}
