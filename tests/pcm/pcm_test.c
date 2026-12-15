// Run the production encoder/decoder callbacks on synthetic PCM. No audio
// device, JNI, network, SIP server or user audio is involved in this test.
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

#include "../../engine-baresip/src/main/cpp/pcm.c"

#define CHECK(condition) do {                                                \
    if (!(condition)) {                                                       \
        fprintf(stderr, "PCM check failed at line %d: %s\n", __LINE__,       \
                #condition);                                                  \
        exit(EXIT_FAILURE);                                                   \
    }                                                                         \
} while (0)

// Only the small host-side substitutes below replace linked library calls.
// The compiler checks their declarations against the real re/baresip headers.
static struct list registry;
static struct aufilt *registered;

struct list *baresip_aufiltl(void) { return &registry; }
void aufilt_register(struct list *l, struct aufilt *af)
{
    CHECK(l == &registry && !registered);
    registered = af;
}
void aufilt_unregister(struct aufilt *af)
{
    CHECK(registered == af);
    registered = NULL;
}

void *mem_zalloc(size_t size, mem_destroy_h *destructor)
{
    CHECK(destructor == destroy);
    return calloc(1, size);
}

void list_init(struct list *l) { memset(l, 0, sizeof(*l)); }
struct le *list_head(const struct list *l) { return l->head; }
void list_append(struct list *l, struct le *node, void *data)
{
    node->data = data;
    node->list = l;
    node->prev = l->tail;
    if (l->tail) l->tail->next = node;
    else l->head = node;
    l->tail = node;
    l->cnt++;
}
void list_unlink(struct le *node)
{
    struct list *l = node->list;
    if (!l) return;
    if (node->prev) node->prev->next = node->next;
    else l->head = node->next;
    if (node->next) node->next->prev = node->prev;
    else l->tail = node->prev;
    l->cnt--;
    memset(node, 0, sizeof(*node));
}

static void release_filter(void *state)
{
    destroy(state);
    free(state);
}

// Measure the magnitude of a single Fourier component for the first channel.
static double amplitude(const int16_t *p, size_t n, unsigned step,
                        unsigned freq, unsigned sr)
{
    double i = 0, q = 0;
    for (size_t pos = 0; pos < n; ++pos) {
        double angle = 2 * M_PI * freq * pos / sr;
        i += cos(angle) * p[pos * step];
        q += sin(angle) * p[pos * step];
    }
    return hypot(i, q) * 2 / n;
}

static void check_pair(struct aufilt_enc_st *tx, struct aufilt_dec_st *rx,
                       struct audio *owner, unsigned key, unsigned sr, unsigned ch)
{
    static const char keypad[] = "123A456B789C*0#D";
    static const unsigned lo[4] = {697, 770, 852, 941};
    static const unsigned hi[4] = {1209, 1336, 1477, 1633};
    int16_t buf[9600] = {0}; // 100 ms at 48 kHz in stereo
    unsigned len = sr / 50;
    struct auframe frame = {
        .fmt = AUFMT_S16LE, .srate = sr, .sampc = len * ch, .ch = (uint8_t)ch
    };
    CHECK(ts_inband(owner, keypad[key]) == 0);
    for (unsigned p = 0; p < 5; ++p) {
        frame.sampv = buf + len * ch * p;
        CHECK(!registered->ench(tx, &frame));
        CHECK(!registered->dech(rx, &frame));
    }
    // Verify both selected frequencies, rejection of the other six, and
    // phase continuity over the five consecutive 20 ms audio callbacks.
    for (unsigned j = 0; j < 4; ++j) {
        double a = amplitude(buf, len * 5, ch, lo[j], sr);
        double b = amplitude(buf, len * 5, ch, hi[j], sr);
        CHECK(j == key / 4 ? a > 5800 : a < 500);
        CHECK(j == key % 4 ? b > 7300 : b < 500);
    }
    if (ch == 2)
        for (unsigned i = 0; i < len * 5; ++i) CHECK(buf[i * 2] == buf[i * 2 + 1]);

    CHECK(!ts_inband(owner, 0));
    memset(buf, 0, sizeof(buf));
    CHECK(!registered->ench(tx, &frame));
    for (unsigned i = 0; i < frame.sampc; ++i) CHECK(buf[i] == 0);
}

int main(void)
{
    // Opaque addresses identify the calls. Neither is ever dereferenced.
    int first, second;
    struct audio *one = (struct audio *)&first;
    struct audio *two = (struct audio *)&second;
    struct aufilt_enc_st *tx = NULL, *other = NULL;
    struct aufilt_dec_st *rx = NULL;
    static const unsigned srates[] = {8000, 16000, 48000};
    ts_filter_open();
    CHECK(registered);
    CHECK(!registered->encupdh(&tx, NULL, registered, NULL, one));
    CHECK(!registered->decupdh(&rx, NULL, registered, NULL, one));
    CHECK(!registered->encupdh(&other, NULL, registered, NULL, two));

    for (unsigned key = 0; key < 16; ++key)
        for (unsigned rate = 0; rate < 3; ++rate)
            for (unsigned ch = 1; ch <= 2; ++ch)
                check_pair(tx, rx, one, key, srates[rate], ch);

    CHECK(ts_non_silent(one, true) == 480);
    CHECK(ts_non_silent(one, false) == 480);
    CHECK(ts_non_silent(two, true) == 0);
    CHECK(ts_inband(one, 'Z') == EINVAL);
    CHECK(!ts_inband(one, '1'));
    int16_t samples[160] = {255, -255};
    struct auframe frame = {
        .fmt = AUFMT_S16LE, .srate = 8000, .sampc = 160, .sampv = samples, .ch = 1
    };
    CHECK(!registered->ench(other, &frame));
    CHECK(ts_non_silent(two, true) == 0);
    CHECK(samples[0] == 255 && samples[1] == -255);
    samples[12] = -256;
    CHECK(!registered->ench(other, &frame));
    CHECK(ts_non_silent(two, true) == 1);
    CHECK(ts_non_silent(one, true) == 480);
    release_filter(tx);
    release_filter(rx);
    CHECK(ts_inband(one, '1') == ENODEV);
    CHECK(!ts_inband(two, '1'));
    release_filter(other);
    CHECK(filters.cnt == 0);
    ts_filter_close();
    CHECK(!registered);

    puts("PASS: 96 DTMF combinations, 480 tx/rx frames, release, level threshold and call isolation");
    return EXIT_SUCCESS;
}
