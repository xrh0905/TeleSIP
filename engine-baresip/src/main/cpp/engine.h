#pragma once

#include "bridge.h"
#include <re.h>
#include <rem.h>
#include <baresip.h>

enum { TS_MAX_CALLS = 2, TS_DIGIT_QUEUE = 64 };

enum ts_dtmf { TS_AUTO, TS_RTP, TS_INFO, TS_INBAND };

struct ts_engine;

// Owned by the event loop. libbaresip owns the call itself. Drop our pointer
// synchronously in BEVENT_CALL_CLOSED, before the UA releases its reference.
struct ts_call {
    struct ts_engine *engine;
    struct call *call;
    char id[TS_ID_SIZE];
    bool early;
    bool established;
    bool media_ready;
    bool muted;
    bool local_hold;
    bool remote_hold;
    bool hold_pending;
    bool requested_hold;
    bool network_changed;
    bool recovering;
    bool recovering_resume;
    struct tmr recovery_timeout;
    struct tmr hold_timeout;
    struct tmr media_check;
    struct tmr digit_timer;
    char digit;
    enum ts_dtmf digit_mode;
    uint64_t digit_started;
    char digit_queue[TS_DIGIT_QUEUE];
    size_t queued;
};

struct ts_engine {
    struct ts_bridge *bridge;
    struct ua *ua;
    struct ts_call calls[TS_MAX_CALLS];
    enum ts_dtmf dtmf;
    struct tmr stop_timer;
    struct tmr failure_timer;
    unsigned pending_byes;
    bool online;
    bool standby;
    bool failed;
    bool registered;
    bool stopping;
    bool focus;
    bool use_mwi;
    bool passive_mwi;
};

int ts_call_command(struct ts_engine *e, const struct ts_command *cmd);
void ts_call_event(struct ts_engine *e, enum bevent_ev ev, struct bevent *event);
void ts_calls_close(struct ts_engine *e);
void ts_calls_network_changed(struct ts_engine *e);
void ts_filter_open(void);
void ts_filter_close(void);
int ts_inband(struct audio *audio, char key);
unsigned ts_non_silent(struct audio *audio, bool tx);
