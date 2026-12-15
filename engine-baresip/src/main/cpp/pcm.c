#include "engine.h"

#include <errno.h>
#include <math.h>
#include <stdatomic.h>
#include <string.h>

// libbaresip creates and destroys filter instances on its event loop.
// Real-time callbacks operate only on their own instance. Do not call JNI,
// allocate, log or take a control-thread lock from either audio callback.
struct pcm_filter {
    union {
        struct aufilt_enc_st encoder;
        struct aufilt_dec_st decoder;
    };
    const struct audio *audio;
    struct le link;
    bool tx;
#ifdef TS_TEST_PCM
    atomic_uint non_silent;
#endif
    atomic_uint tone;
    unsigned playing;
    double low, high;
};

static struct list filters;
static const char keys[] = "123A456B789C*0#D";

static struct pcm_filter *find_filter(const struct audio *audio, bool tx)
{
    struct le *le;
    LIST_FOREACH(&filters, le) {
        struct pcm_filter *f = le->data;
        if (f->audio == audio && f->tx == tx) return f;
    }
    return NULL;
}

static void destroy(void *arg)
{
    struct pcm_filter *f = arg;
    list_unlink(f->tx ? &f->encoder.le : &f->decoder.le);
    list_unlink(&f->link);
}

static struct pcm_filter *allocate(const struct audio *audio, bool tx)
{
    struct pcm_filter *f = mem_zalloc(sizeof(*f), destroy);
    if (f) {
        f->audio = audio;
        f->tx = tx;
        atomic_init(&f->tone, 0);
#ifdef TS_TEST_PCM
        atomic_init(&f->non_silent, 0);
#endif
        list_append(&filters, &f->link, f);
    }
    return f;
}

static int encoder_setup(struct aufilt_enc_st **out, void **ctx,
                         const struct aufilt *filter, struct aufilt_prm *prm,
                         const struct audio *audio)
{
    (void)ctx;
    (void)filter;
    (void)prm;
    struct pcm_filter *f = allocate(audio, true);
    if (!f) return ENOMEM;
    *out = &f->encoder;
    return 0;
}

#ifdef TS_TEST_PCM
// Emulator-only assertions for a known test tone. Never used to infer connectivity.
static int decoder_setup(struct aufilt_dec_st **out, void **ctx,
                         const struct aufilt *filter, struct aufilt_prm *prm,
                         const struct audio *audio)
{
    (void)ctx;
    (void)filter;
    (void)prm;
    struct pcm_filter *f = allocate(audio, false);
    if (!f) return ENOMEM;
    *out = &f->decoder;
    return 0;
}

static void count_frame(struct pcm_filter *f, const struct auframe *af)
{
    if (!af->sampv || af->fmt != AUFMT_S16LE) return;
    const int16_t *samples = af->sampv;
    for (size_t i = 0; i < af->sampc; ++i) {
        if (samples[i] >= 256 || samples[i] <= -256) {
            atomic_fetch_add_explicit(&f->non_silent, 1, memory_order_relaxed);
            return;
        }
    }
}

static int decode(struct aufilt_dec_st *st, struct auframe *af)
{
    count_frame((struct pcm_filter *)st, af);
    return 0;
}
#endif

static int encode(struct aufilt_enc_st *st, struct auframe *af)
{
    static const unsigned rows[] = { 697, 770, 852, 941 };
    static const unsigned cols[] = { 1209, 1336, 1477, 1633 };
    struct pcm_filter *f = (struct pcm_filter *)st;
    unsigned tone = atomic_load_explicit(&f->tone, memory_order_relaxed);
    if (tone != f->playing) {
        f->playing = tone;
        f->low = f->high = 0;
    }
    if (tone && af->sampv && af->fmt == AUFMT_S16LE && af->srate && af->ch) {
        const double turn = 2.0 * M_PI;
        const double low = turn * rows[(tone - 1) / 4] / af->srate;
        const double high = turn * cols[(tone - 1) % 4] / af->srate;
        int16_t *samples = af->sampv;
        for (size_t i = 0; i < af->sampc;) {
            int16_t v = (int16_t)(6200 * sin(f->low) + 7800 * sin(f->high));
            for (unsigned ch = 0; ch < af->ch && i < af->sampc; ++ch)
                samples[i++] = v;
            f->low += low;
            f->high += high;
            if (f->low >= turn) f->low -= turn;
            if (f->high >= turn) f->high -= turn;
        }
    }
#ifdef TS_TEST_PCM
    count_frame(f, af);
#endif
    return 0;
}

int ts_inband(struct audio *audio, char key)
{
    struct pcm_filter *f = find_filter(audio, true);
    if (!f) return ENODEV;
    const char *digit = key ? strchr(keys, key) : NULL;
    if (key && !digit) return EINVAL;
    unsigned tone = digit ? (unsigned)(digit - keys) + 1 : 0;
    atomic_store_explicit(&f->tone, tone, memory_order_relaxed);
    return 0;
}

unsigned ts_non_silent(struct audio *audio, bool tx)
{
#ifdef TS_TEST_PCM
    struct pcm_filter *f = find_filter(audio, tx);
    return f ? atomic_load_explicit(&f->non_silent, memory_order_relaxed) : 0;
#else
    (void)audio;
    (void)tx;
    return 0;
#endif
}

static struct aufilt filter = {
    .name = "telesip",
    .encupdh = encoder_setup,
    .ench = encode,
#ifdef TS_TEST_PCM
    .decupdh = decoder_setup,
    .dech = decode
#endif
};

void ts_filter_open(void)
{
    list_init(&filters);
    aufilt_register(baresip_aufiltl(), &filter);
}

void ts_filter_close(void)
{
    aufilt_unregister(&filter);
}
